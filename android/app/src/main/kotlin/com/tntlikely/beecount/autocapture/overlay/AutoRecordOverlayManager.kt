package com.tntlikely.beecount.autocapture.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.tntlikely.beecount.R
import com.tntlikely.beecount.autocapture.AutoCaptureSettings
import com.tntlikely.beecount.autocapture.capture.CaptureEventBus
import com.tntlikely.beecount.autocapture.capture.SlidingWindowCaptureBus
import com.tntlikely.beecount.autocapture.parser.ParsedTransaction
import com.tntlikely.beecount.autocapture.storage.NativeSqliteFallbackWriter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

enum class OverlayState {
    IDLE,
    COUNTDOWN,
    PAUSED_MANUAL,
    DISMISSING,
}

internal enum class PickerMode {
    NONE,
    TYPE,
    CATEGORY,
    ACCOUNT,
    TO_ACCOUNT,
    TAGS,
}

internal interface OverlayWindowHost {
    fun canDrawOverlays(context: Context): Boolean
    fun getTopSafeInsetPx(context: Context): Int
    fun getScreenWidthPx(context: Context): Int
    fun addView(view: View, params: WindowManager.LayoutParams)
    fun updateViewLayout(view: View, params: WindowManager.LayoutParams)
    fun removeView(view: View)
}

internal class RealWindowManagerHost(context: Context) : OverlayWindowHost {
    private val windowManager =
        context.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    override fun canDrawOverlays(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    }

    @Suppress("DEPRECATION")
    override fun getTopSafeInsetPx(context: Context): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return try {
                val insets = windowManager.currentWindowMetrics.windowInsets
                    .getInsetsIgnoringVisibility(
                        WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout(),
                    )
                insets.top
            } catch (_: Throwable) {
                fallbackStatusBarHeight(context)
            }
        }
        return fallbackStatusBarHeight(context)
    }

    @Suppress("DEPRECATION")
    override fun getScreenWidthPx(context: Context): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return try {
                windowManager.currentWindowMetrics.bounds.width()
            } catch (_: Throwable) {
                context.resources.displayMetrics.widthPixels
            }
        }
        return context.resources.displayMetrics.widthPixels
    }

    override fun addView(view: View, params: WindowManager.LayoutParams) {
        windowManager.addView(view, params)
    }

    override fun updateViewLayout(view: View, params: WindowManager.LayoutParams) {
        if (!view.isAttachedToWindow && view.parent == null) return
        windowManager.updateViewLayout(view, params)
    }

    override fun removeView(view: View) {
        if (!view.isAttachedToWindow && view.parent == null) return
        try {
            windowManager.removeViewImmediate(view)
        } catch (_: IllegalArgumentException) {
            // Already detached.
        } catch (_: Throwable) {
            // Ignore WindowManager teardown errors on service shutdown.
        }
    }

    private fun fallbackStatusBarHeight(context: Context): Int {
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) {
            context.resources.getDimensionPixelSize(resId)
        } else {
            (24f * context.resources.displayMetrics.density).roundToInt()
        }
    }
}

internal object OverlayPresentationHelper {
    private data class LocalizedTriplet(
        val zhHans: String,
        val zhHant: String,
        val en: String,
        val extraAliases: List<String> = emptyList(),
    ) {
        fun forLocale(locale: Locale): String = when {
            locale.language != "zh" -> en
            isTraditionalChinese(locale) -> zhHant
            else -> zhHans
        }

        fun matches(value: String): Boolean {
            val clean = value.trim()
            if (clean.isEmpty()) return false
            return clean.equals(zhHans, ignoreCase = true) ||
                clean.equals(zhHant, ignoreCase = true) ||
                clean.equals(en, ignoreCase = true) ||
                extraAliases.any { clean.equals(it, ignoreCase = true) }
        }

        fun allTermsLower(): Set<String> = buildSet {
            add(zhHans.lowercase(Locale.ROOT))
            add(zhHant.lowercase(Locale.ROOT))
            add(en.lowercase(Locale.ROOT))
            extraAliases.forEach { add(it.lowercase(Locale.ROOT)) }
        }
    }

    private val CATEGORY_TRANSLATIONS = listOf(
        LocalizedTriplet("餐饮", "餐飲", "Dining", listOf("food", "restaurant")),
        LocalizedTriplet("交通", "交通", "Transport"),
        LocalizedTriplet("购物", "購物", "Shopping"),
        LocalizedTriplet("日用", "日用", "Daily Goods", listOf("日用品", "daily")),
        LocalizedTriplet("娱乐", "娛樂", "Entertainment"),
        LocalizedTriplet("医疗", "醫療", "Medical"),
        LocalizedTriplet("通讯", "通訊", "Communication"),
        LocalizedTriplet("住房", "住房", "Housing"),
        LocalizedTriplet("服饰", "服飾", "Clothing", listOf("服装", "服裝")),
        LocalizedTriplet("美容", "美容", "Beauty"),
        LocalizedTriplet("数码", "數碼", "Digital"),
        LocalizedTriplet("教育", "教育", "Education"),
        LocalizedTriplet("运动", "運動", "Sports"),
        LocalizedTriplet("快递", "快遞", "Express"),
        LocalizedTriplet("其他", "其他", "Other", listOf("其它", "others", "misc")),
        LocalizedTriplet("退款", "退款", "Refund"),
        LocalizedTriplet("收红包", "收紅包", "Receive Red Packet", listOf("红包", "紅包")),
        LocalizedTriplet("工资", "工資", "Salary"),
        LocalizedTriplet("报销", "報銷", "Reimbursement"),
        LocalizedTriplet("理财", "理財", "Investment"),
        LocalizedTriplet("转账", "轉帳", "Transfer"),
    )

    private val ACCOUNT_TRANSLATIONS = listOf(
        LocalizedTriplet("微信", "微信", "WeChat", listOf("微信支付", "微信零钱", "微信錢包")),
        LocalizedTriplet("支付宝", "支付寶", "Alipay", listOf("支付宝余额", "支付寶餘額")),
        LocalizedTriplet("花呗", "花唄", "Huabei"),
        LocalizedTriplet("银行卡", "銀行卡", "Bank Card"),
        LocalizedTriplet("现金", "現金", "Cash"),
        LocalizedTriplet("云闪付", "雲閃付", "UnionPay"),
        LocalizedTriplet("信用卡", "信用卡", "Credit Card"),
        LocalizedTriplet("储蓄卡", "儲蓄卡", "Debit Card", listOf("借记卡", "借記卡")),
        LocalizedTriplet("美团", "美團", "Meituan"),
        LocalizedTriplet("京东", "京東", "JD"),
        LocalizedTriplet("白条", "白條", "Baitiao", listOf("京东白条", "京東白條")),
    )

    private val TAG_TRANSLATIONS = listOf(
        LocalizedTriplet("日常", "日常", "Daily"),
        LocalizedTriplet("外卖", "外賣", "Delivery"),
        LocalizedTriplet("网购", "網購", "Online Shopping"),
        LocalizedTriplet("出差", "出差", "Business Trip"),
        LocalizedTriplet("报销", "報銷", "Reimbursement"),
        LocalizedTriplet("瑞幸", "瑞幸", "Luckin"),
        LocalizedTriplet("星巴克", "星巴克", "Starbucks"),
        LocalizedTriplet("麦当劳", "麥當勞", "McDonald's"),
        LocalizedTriplet("肯德基", "肯德基", "KFC"),
        LocalizedTriplet("美团", "美團", "Meituan"),
        LocalizedTriplet("饿了么", "餓了麼", "Ele.me"),
        LocalizedTriplet("淘宝", "淘寶", "Taobao"),
        LocalizedTriplet("京东", "京東", "JD"),
        LocalizedTriplet("拼多多", "拼多多", "Pinduoduo"),
        LocalizedTriplet("旅游", "旅遊", "Travel"),
        LocalizedTriplet("已退款", "已退款", "Refunded"),
        LocalizedTriplet("自动扣款", "自動扣款", "Auto-Debit"),
    )

    val DEFAULT_EXPENSE_CATEGORIES = listOf(
        "餐饮", "交通", "购物", "日用", "娱乐", "医疗", "通讯",
        "住房", "服饰", "美容", "数码", "教育", "运动", "快递", "其他",
    )
    val DEFAULT_INCOME_CATEGORIES = listOf(
        "退款", "收红包", "工资", "报销", "理财", "其他",
    )
    val DEFAULT_ACCOUNTS = listOf(
        "微信", "支付宝", "花呗", "银行卡", "现金",
    )
    val DEFAULT_TAGS = listOf(
        "日常", "外卖", "网购", "出差", "报销",
    )

    fun defaultExpenseCategories(locale: Locale): List<String> = when {
        locale.language != "zh" -> listOf(
            "Dining", "Transport", "Shopping", "Daily Goods", "Entertainment",
            "Medical", "Communication", "Housing", "Clothing", "Beauty",
            "Digital", "Education", "Sports", "Express", "Other",
        )
        isTraditionalChinese(locale) -> listOf(
            "餐飲", "交通", "購物", "日用", "娛樂", "醫療", "通訊",
            "住房", "服飾", "美容", "數碼", "教育", "運動", "快遞", "其他",
        )
        else -> DEFAULT_EXPENSE_CATEGORIES
    }

    fun defaultIncomeCategories(locale: Locale): List<String> = when {
        locale.language != "zh" -> listOf(
            "Refund", "Receive Red Packet", "Salary", "Reimbursement", "Investment", "Other",
        )
        isTraditionalChinese(locale) -> listOf(
            "退款", "收紅包", "工資", "報銷", "理財", "其他",
        )
        else -> DEFAULT_INCOME_CATEGORIES
    }

    fun defaultAccounts(locale: Locale): List<String> = when {
        locale.language != "zh" -> listOf(
            "WeChat", "Alipay", "Huabei", "Bank Card", "Cash",
        )
        isTraditionalChinese(locale) -> listOf(
            "微信", "支付寶", "花唄", "銀行卡", "現金",
        )
        else -> DEFAULT_ACCOUNTS
    }

    fun defaultTags(locale: Locale): List<String> = when {
        locale.language != "zh" -> listOf(
            "Daily", "Delivery", "Online Shopping", "Business Trip", "Reimbursement",
        )
        isTraditionalChinese(locale) -> listOf(
            "日常", "外賣", "網購", "出差", "報銷",
        )
        else -> DEFAULT_TAGS
    }

    fun isTraditionalChinese(locale: Locale): Boolean {
        if (locale.language != "zh") return false
        val script = locale.script
        if (script.equals("Hant", ignoreCase = true)) return true
        if (script.equals("Hans", ignoreCase = true)) return false
        return locale.country.uppercase(Locale.ROOT) in setOf("TW", "HK", "MO")
    }

    fun resolveOverlayLocale(
        selectedLanguage: String?,
        selectedCountry: String?,
        systemLocales: List<Locale>,
    ): Locale {
        val lang = selectedLanguage?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val country = selectedCountry?.trim()?.uppercase(Locale.ROOT).orEmpty()
        if (lang.isNotEmpty()) {
            return when (lang) {
                "zh" -> if (country in setOf("TW", "HK", "MO")) Locale("zh", "TW") else Locale.SIMPLIFIED_CHINESE
                else -> Locale.ENGLISH
            }
        }
        val primary = systemLocales.firstOrNull() ?: Locale.getDefault()
        return if (primary.language == "zh") {
            if (isTraditionalChinese(primary)) Locale("zh", "TW") else Locale.SIMPLIFIED_CHINESE
        } else {
            Locale.ENGLISH
        }
    }

    @Suppress("DEPRECATION")
    fun resolveAppOverlayLocale(context: Context): Locale {
        val prefs = context.getSharedPreferences(
            NativeSqliteFallbackWriter.FLUTTER_PREFS_NAME,
            Context.MODE_PRIVATE,
        )
        val selectedLang = prefs.getString("flutter.selected_language", null)
        val selectedCountry = prefs.getString("flutter.selected_language_country", null)
        val config = context.resources.configuration
        val systemLocales = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val list = config.locales
            List(list.size()) { idx -> list[idx] }
        } else {
            listOf(config.locale ?: Locale.getDefault())
        }
        return resolveOverlayLocale(selectedLang, selectedCountry, systemLocales)
    }

    fun categorySynonyms(hint: String): Set<String> {
        val clean = hint.trim()
        if (clean.isEmpty()) return emptySet()
        return CATEGORY_TRANSLATIONS.firstOrNull { it.matches(clean) }?.allTermsLower().orEmpty()
    }

    fun isTransferCategory(value: String): Boolean {
        val clean = value.trim()
        return clean.equals(ParsedTransaction.TRANSFER_CATEGORY, ignoreCase = true) ||
            clean.equals("轉帳", ignoreCase = true) ||
            clean.equals("Transfer", ignoreCase = true)
    }

    fun localizeCategory(raw: String, cached: List<String>, locale: Locale): String =
        localizeValue(raw, cached, CATEGORY_TRANSLATIONS, locale)

    fun localizeAccount(raw: String, cached: List<String>, locale: Locale): String =
        localizeValue(raw, cached, ACCOUNT_TRANSLATIONS, locale)

    fun localizeTags(tags: List<String>, cached: List<String>, locale: Locale): List<String> =
        tags.mapNotNull { raw ->
            localizeValue(raw, cached, TAG_TRANSLATIONS, locale).takeIf { it.isNotBlank() }
        }.distinct()

    private fun localizeValue(
        raw: String,
        cached: List<String>,
        table: List<LocalizedTriplet>,
        locale: Locale,
    ): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return ""
        cached.firstOrNull { it.equals(clean, ignoreCase = true) }?.let { return it }
        val entry = table.firstOrNull { it.matches(clean) } ?: return clean
        cached.firstOrNull { entry.matches(it) }?.let { return it }
        return entry.forLocale(locale)
    }

    fun formatSignedAmount(type: String, amount: Double): String {
        val safeAmount = abs(amount)
        val sign = when (type) {
            ParsedTransaction.TYPE_INCOME -> "+"
            ParsedTransaction.TYPE_TRANSFER -> ""
            else -> "-"
        }
        return String.format(Locale.US, "%s¥%.2f", sign, safeAmount)
    }

    fun formatTagChipLabel(tags: List<String>, addLabel: String): String {
        return when (tags.size) {
            0 -> addLabel
            1 -> "#${tags[0]}"
            2 -> "#${tags[0]} #${tags[1]}"
            else -> "#${tags[0]} +${tags.size - 1}"
        }
    }

    fun categoryBadgeSymbol(category: String, type: String = ParsedTransaction.TYPE_EXPENSE): String {
        val lower = category.lowercase(Locale.ROOT)
        return when {
            type == ParsedTransaction.TYPE_TRANSFER ||
                lower.contains("转账") || lower.contains("轉帳") || lower.contains("transfer") -> "⇄"
            lower.contains("餐") || lower.contains("咖啡") || lower.contains("饮") || lower.contains("飲") ||
                lower.contains("dining") || lower.contains("food") || lower.contains("coffee") ||
                lower.contains("beverage") || lower.contains("snack") -> "☕"
            lower.contains("交通") || lower.contains("打车") || lower.contains("打車") ||
                lower.contains("出行") || lower.contains("地铁") || lower.contains("地鐵") ||
                lower.contains("transport") || lower.contains("taxi") || lower.contains("subway") -> "🚕"
            lower.contains("购物") || lower.contains("購物") || lower.contains("shopping") -> "🛍"
            lower.contains("日用") || lower.contains("daily") -> "🧻"
            lower.contains("娱乐") || lower.contains("娛樂") || lower.contains("电影") ||
                lower.contains("電影") || lower.contains("entertainment") || lower.contains("game") -> "🎬"
            lower.contains("医疗") || lower.contains("醫療") || lower.contains("medical") ||
                lower.contains("health") -> "💊"
            lower.contains("通讯") || lower.contains("通訊") || lower.contains("communication") -> "📱"
            lower.contains("住房") || lower.contains("housing") || lower.contains("home") ||
                lower.contains("utilities") -> "🏠"
            lower.contains("服饰") || lower.contains("服飾") || lower.contains("服装") ||
                lower.contains("clothing") -> "👕"
            lower.contains("美容") || lower.contains("beauty") -> "✨"
            lower.contains("数码") || lower.contains("數碼") || lower.contains("digital") -> "🎧"
            lower.contains("教育") || lower.contains("学习") || lower.contains("學習") ||
                lower.contains("education") || lower.contains("learning") || lower.contains("book") -> "📚"
            lower.contains("运动") || lower.contains("運動") || lower.contains("sports") -> "🏃"
            lower.contains("快递") || lower.contains("快遞") || lower.contains("express") ||
                lower.contains("delivery") -> "📦"
            lower.contains("退款") || lower.contains("refund") -> "↩"
            lower.contains("红包") || lower.contains("紅包") || lower.contains("red packet") -> "🧧"
            lower.contains("工资") || lower.contains("工資") || lower.contains("salary") ||
                lower.contains("bonus") -> "💼"
            lower.contains("报销") || lower.contains("報銷") || lower.contains("reimburse") -> "🧾"
            lower.contains("理财") || lower.contains("理財") || lower.contains("invest") ||
                lower.contains("interest") || lower.contains("stock") -> "📈"
            else -> "🐝"
        }
    }

    fun mergeOptions(
        current: String,
        cached: List<String>,
        defaults: List<String>,
    ): List<String> {
        val result = LinkedHashSet<String>()
        val trimmedCurrent = current.trim()
        if (trimmedCurrent.isNotEmpty()) {
            result.add(trimmedCurrent)
        }
        val base = if (cached.isNotEmpty()) cached else defaults
        base.forEach { item ->
            val clean = item.trim()
            if (clean.isNotEmpty()) result.add(clean)
        }
        if (result.isEmpty()) {
            defaults.forEach { result.add(it) }
        }
        return result.toList()
    }

    fun parseCachedList(rawJson: String?): List<String> =
        parseCachedListOrNull(rawJson).orEmpty()

    fun parseCachedListOrNull(rawJson: String?): List<String>? {
        val text = rawJson?.trim().orEmpty()
        if (!text.startsWith("[") || !text.endsWith("]")) return null
        val result = ArrayList<String>()
        var i = 1
        val end = text.length - 1
        while (i < end) {
            while (i < end && (text[i].isWhitespace() || text[i] == ',')) i++
            if (i >= end) break
            if (text[i] != '"') return null
            i++
            val sb = StringBuilder()
            var closed = false
            while (i < end) {
                val ch = text[i++]
                if (ch == '"') {
                    closed = true
                    break
                }
                if (ch == '\\' && i < end) {
                    val esc = text[i++]
                    when (esc) {
                        '"', '\\', '/' -> sb.append(esc)
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> if (i + 4 <= end) {
                            text.substring(i, i + 4).toIntOrNull(16)?.let { sb.append(it.toChar()) }
                            i += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(ch)
                }
            }
            if (!closed) return null
            val clean = sb.toString().trim()
            if (clean.isNotEmpty()) result.add(clean)
        }
        return result
    }

    fun shouldDismissOnSwipe(
        dxPx: Float,
        velocityXPxPerSec: Float,
        cardWidthPx: Int,
        flingThresholdPxPerSec: Float,
    ): Boolean {
        val distanceThreshold = (cardWidthPx * 0.35f).coerceAtLeast(1f)
        return abs(dxPx) >= distanceThreshold || abs(velocityXPxPerSec) >= flingThresholdPxPerSec
    }
}

private data class OverlayPalette(
    val isDark: Boolean,
    val cardBackground: Int,
    val cardBorder: Int,
    val badgeBackground: Int,
    val badgeBorder: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val chipBackground: Int,
    val chipBorder: Int,
    val chipText: Int,
    val activeChipBackground: Int,
    val activeChipBorder: Int,
    val activeChipText: Int,
    val divider: Int,
    val trackBackground: Int,
    val accentHoney: Int,
    val confirmText: Int,
    val expenseAmount: Int,
    val incomeAmount: Int,
    val transferAmount: Int,
    val inputBackground: Int,
    val errorText: Int,
) {
    companion object {
        fun forMode(isDark: Boolean): OverlayPalette {
            return if (isDark) {
                OverlayPalette(
                    isDark = true,
                    cardBackground = Color.parseColor("#1C1C1E"),
                    cardBorder = Color.parseColor("#3A3A3C"),
                    badgeBackground = Color.parseColor("#2D2610"),
                    badgeBorder = Color.parseColor("#59F8C91C"),
                    textPrimary = Color.WHITE,
                    textSecondary = Color.parseColor("#9CA3AF"),
                    chipBackground = Color.parseColor("#2C2C2E"),
                    chipBorder = Color.parseColor("#3A3A3C"),
                    chipText = Color.parseColor("#E5E7EB"),
                    activeChipBackground = Color.parseColor("#2D2610"),
                    activeChipBorder = Color.parseColor("#F8C91C"),
                    activeChipText = Color.parseColor("#FDE68A"),
                    divider = Color.parseColor("#1FFFFFFF"),
                    trackBackground = Color.parseColor("#2C2C2E"),
                    accentHoney = Color.parseColor("#F8C91C"),
                    confirmText = Color.parseColor("#1F1A00"),
                    expenseAmount = Color.parseColor("#F87171"),
                    incomeAmount = Color.parseColor("#34D399"),
                    transferAmount = Color.parseColor("#60A5FA"),
                    inputBackground = Color.parseColor("#252529"),
                    errorText = Color.parseColor("#F87171"),
                )
            } else {
                OverlayPalette(
                    isDark = false,
                    cardBackground = Color.WHITE,
                    cardBorder = Color.parseColor("#14111827"),
                    badgeBackground = Color.parseColor("#FFF8E1"),
                    badgeBorder = Color.parseColor("#59F8C91C"),
                    textPrimary = Color.parseColor("#111827"),
                    textSecondary = Color.parseColor("#6B7280"),
                    chipBackground = Color.parseColor("#F3F4F6"),
                    chipBorder = Color.parseColor("#E5E7EB"),
                    chipText = Color.parseColor("#374151"),
                    activeChipBackground = Color.parseColor("#FFF8E1"),
                    activeChipBorder = Color.parseColor("#F8C91C"),
                    activeChipText = Color.parseColor("#B45309"),
                    divider = Color.parseColor("#0F000000"),
                    trackBackground = Color.parseColor("#EEF0F3"),
                    accentHoney = Color.parseColor("#F8C91C"),
                    confirmText = Color.parseColor("#1F1A00"),
                    expenseAmount = Color.parseColor("#EF4444"),
                    incomeAmount = Color.parseColor("#22C55E"),
                    transferAmount = Color.parseColor("#2563EB"),
                    inputBackground = Color.parseColor("#F9FAFB"),
                    errorText = Color.parseColor("#EF4444"),
                )
            }
        }
    }
}

private class SwipeDismissContainer(
    context: Context,
    private val shouldIgnoreSwipeAt: (rawX: Float, rawY: Float) -> Boolean,
    private val onTouchDown: () -> Unit,
    private val onSwipeMove: (dxPx: Float) -> Unit,
    private val onSwipeRelease: (dxPx: Float, velocityXPxPerSec: Float) -> Unit,
    private val onBackPressed: () -> Boolean = { false },
) : FrameLayout(context) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downRawX = 0f
    private var downRawY = 0f
    private var draggingHorizontally = false
    private var velocityTracker: VelocityTracker? = null

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                draggingHorizontally = false
                recycleTracker()
                velocityTracker = VelocityTracker.obtain()
                addRawMovement(ev)
                onTouchDown()
            }
            MotionEvent.ACTION_MOVE -> {
                addRawMovement(ev)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                addRawMovement(ev)
                if (!draggingHorizontally) {
                    recycleTracker()
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_MOVE && checkStartHorizontalDrag(ev)) {
            return true
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_MOVE -> {
                // ViewGroup skips onInterceptTouchEvent when no child consumed ACTION_DOWN, so also detect drag here.
                if (checkStartHorizontalDrag(event)) {
                    onSwipeMove(event.rawX - downRawX)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val dx = event.rawX - downRawX
                val velocityX = velocityTracker?.let { tracker ->
                    tracker.computeCurrentVelocity(1000)
                    tracker.xVelocity
                } ?: 0f
                recycleTracker()
                if (draggingHorizontally) {
                    draggingHorizontally = false
                    onSwipeRelease(dx, velocityX)
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    private fun checkStartHorizontalDrag(ev: MotionEvent): Boolean {
        if (draggingHorizontally) return true
        if (shouldIgnoreSwipeAt(downRawX, downRawY)) {
            return false
        }
        val dx = abs(ev.rawX - downRawX)
        val dy = abs(ev.rawY - downRawY)
        if (dx > touchSlop && dx > dy * 1.1f) {
            draggingHorizontally = true
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }
        return false
    }

    private fun addRawMovement(ev: MotionEvent) {
        val tracker = velocityTracker ?: return
        // Use screen-space coordinates because moving WindowManager params.x keeps window-local ev.x nearly fixed.
        val rawCopy = MotionEvent.obtain(ev)
        rawCopy.setLocation(ev.rawX, ev.rawY)
        tracker.addMovement(rawCopy)
        rawCopy.recycle()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK &&
            event.action == KeyEvent.ACTION_UP &&
            onBackPressed()
        ) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun recycleTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }
}
class AutoRecordOverlayManager internal constructor(
    context: Context,
    private val windowHost: OverlayWindowHost,
    private val countdownDurationMs: Long = DEFAULT_COUNTDOWN_MS,
) {
    constructor(context: Context) : this(
        context = context,
        windowHost = RealWindowManagerHost(context),
        countdownDurationMs = DEFAULT_COUNTDOWN_MS,
    )

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val opToken = Any()

    @Volatile
    var state: OverlayState = OverlayState.IDLE
        private set

    @Volatile
    var currentTransaction: ParsedTransaction? = null
        private set

    @Volatile
    var autoConfirmEnabled: Boolean = true

    @Volatile
    var onConfirm: ((ParsedTransaction) -> Unit)? = null

    @Volatile
    var onDismiss: ((reason: String) -> Unit)? = null

    @Volatile
    var onOpenFullEditor: ((ParsedTransaction) -> Unit)? = null

    internal var nightModeOverride: Boolean? = null
    internal var localeOverride: Locale? = null

    private var sessionContext: Context = appContext
    private var sessionLocale: Locale = Locale.SIMPLIFIED_CHINESE
    private var activeSessionIsTest: Boolean = false
    private var activeContainer: SwipeDismissContainer? = null
    private var activeParams: WindowManager.LayoutParams? = null
    private var activeCardWidthPx: Int = 0
    private var activePalette: OverlayPalette = OverlayPalette.forMode(false)
    private var activePickerMode: PickerMode = PickerMode.NONE
    private var isInlineEditorOpen: Boolean = false
    private var activeSessionId: Long = 0L

    private var countdownStartUptimeMs: Long = 0L
    private var countdownRunnable: Runnable? = null
    private var swipeAnimator: ValueAnimator? = null

    private var cardRoot: LinearLayout? = null
    private var categoryBadge: TextView? = null
    private var merchantView: TextView? = null
    private var chipsScroll: HorizontalScrollView? = null
    private var typeChip: TextView? = null
    private var categoryChip: TextView? = null
    private var accountChip: TextView? = null
    private var toAccountChip: TextView? = null
    private var tagChip: TextView? = null
    private var amountView: TextView? = null
    private var statusHintView: TextView? = null
    private var pickerDivider: View? = null
    private var pickerScroll: HorizontalScrollView? = null
    private var pickerContainer: LinearLayout? = null
    private var editorDivider: View? = null
    private var editorPanel: LinearLayout? = null
    private var editAmountInput: EditText? = null
    private var editNoteInput: EditText? = null
    private var editorErrorView: TextView? = null
    private var editorSpacer: View? = null
    private var cancelEditBtn: TextView? = null
    private var applyEditBtn: TextView? = null
    private var manualDivider: View? = null
    private var manualActions: LinearLayout? = null
    private var editBtn: TextView? = null
    private var fullEditorBtn: TextView? = null
    private var discardBtn: TextView? = null
    private var confirmBtn: TextView? = null
    private var progressTrack: FrameLayout? = null
    private var progressFill: View? = null

    val isShowing: Boolean
        get() = activeContainer != null && state != OverlayState.IDLE

    val isShowingTestOverlay: Boolean
        get() = isShowing && activeSessionIsTest

    internal val activeViewForTesting: View?
        get() = activeContainer

    fun canDrawOverlays(): Boolean = windowHost.canDrawOverlays(appContext)

    fun show(transaction: ParsedTransaction, isTestOverlay: Boolean = false): Boolean {
        if (transaction.amount <= 0.0) {
            logOverlay("skipped reason=invalid_amount")
            return false
        }
        if (!windowHost.canDrawOverlays(appContext)) {
            logOverlay("skipped reason=missing_overlay_permission")
            return false
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            return showOnMainThread(transaction, isTestOverlay)
        }

        mainHandler.removeCallbacksAndMessages(opToken)
        mainHandler.postAtTime(
            { showOnMainThread(transaction, isTestOverlay) },
            opToken,
            SystemClock.uptimeMillis(),
        )
        return true
    }

    fun dismissIfTest(reason: String = "test_context_closed") {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.postAtTime(
                {
                    if (activeSessionIsTest) {
                        dismissInternal(reason, notifyDismiss = true)
                    }
                },
                opToken,
                SystemClock.uptimeMillis(),
            )
            return
        }
        if (activeSessionIsTest) {
            dismissInternal(reason, notifyDismiss = true)
        }
    }

    fun pauseCountdown(reason: String = "user_touch") {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.postAtTime(
                { pauseCountdown(reason) },
                opToken,
                SystemClock.uptimeMillis(),
            )
            return
        }
        if (state != OverlayState.COUNTDOWN) return
        stopCountdownLoop()
        state = OverlayState.PAUSED_MANUAL
        renderInteractionState()
        logOverlay("paused reason=$reason")
    }

    fun dismiss(reason: String = "manual_dismiss") {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.removeCallbacksAndMessages(opToken)
            mainHandler.postAtTime(
                { dismissInternal(reason, notifyDismiss = true) },
                opToken,
                SystemClock.uptimeMillis(),
            )
            return
        }
        dismissInternal(reason, notifyDismiss = true)
    }

    fun destroy() {
        mainHandler.removeCallbacksAndMessages(opToken)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dismissInternal(reason = "destroy", notifyDismiss = false)
            return
        }
        mainHandler.post { dismissInternal(reason = "destroy", notifyDismiss = false) }
    }

    private fun showOnMainThread(
        transaction: ParsedTransaction,
        isTestOverlay: Boolean = false,
    ): Boolean {
        if (!windowHost.canDrawOverlays(appContext)) {
            logOverlay("skipped reason=missing_overlay_permission")
            return false
        }

        // Prevent duplicate stacked overlay windows.
        if (activeContainer != null) {
            safeDetachActiveView()
        }

        sessionLocale = localeOverride ?: OverlayPresentationHelper.resolveAppOverlayLocale(appContext)
        sessionContext = createLocalizedContext(appContext, sessionLocale)
        val localizedTransaction = localizeTransactionForOverlay(transaction)

        activeSessionId += 1L
        val sessionId = activeSessionId
        activeSessionIsTest = isTestOverlay
        currentTransaction = localizedTransaction
        activePickerMode = PickerMode.NONE
        isInlineEditorOpen = false

        val isDark = nightModeOverride ?: isSystemNightMode()
        val palette = OverlayPalette.forMode(isDark)
        activePalette = palette

        val screenWidth = windowHost.getScreenWidthPx(appContext)
        val cardWidth = min(screenWidth - dp(24), dp(420)).coerceAtLeast(dp(260))
        activeCardWidthPx = cardWidth
        val topOffset = windowHost.getTopSafeInsetPx(appContext) + dp(10)

        val container = SwipeDismissContainer(
            context = sessionContext,
            shouldIgnoreSwipeAt = { rawX, rawY ->
                isTouchInsideView(pickerScroll, rawX, rawY) ||
                    isTouchInsideView(chipsScroll, rawX, rawY) ||
                    isTouchInsideView(editorPanel, rawX, rawY)
            },
            onTouchDown = { pauseCountdown("touch_card") },
            onSwipeMove = { dx -> handleSwipeMove(dx) },
            onSwipeRelease = { dx, velocityX -> handleSwipeRelease(dx, velocityX, sessionId) },
            onBackPressed = {
                if (sessionId != activeSessionId || state == OverlayState.DISMISSING) {
                    false
                } else if (isInlineEditorOpen) {
                    closeInlineEditor()
                    true
                } else if (activeSessionIsTest) {
                    dismissInternal("back_pressed", notifyDismiss = true)
                    true
                } else {
                    false
                }
            },
        )

        val inflated = LayoutInflater.from(sessionContext).inflate(
            R.layout.overlay_auto_record,
            container,
            false,
        )
        container.addView(
            inflated,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        bindViews(inflated)
        applyPalette(palette)
        bindTransactionViews(localizedTransaction)
        wireClickListeners(sessionId)

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            cardWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = topOffset
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
            }
        }

        try {
            windowHost.addView(container, params)
        } catch (t: Throwable) {
            clearBoundViews()
            state = OverlayState.IDLE
            currentTransaction = null
            activeSessionIsTest = false
            logOverlay("add_failed error=${t.javaClass.simpleName}")
            return false
        }

        activeContainer = container
        activeParams = params

        if (autoConfirmEnabled && countdownDurationMs > 0L) {
            state = OverlayState.COUNTDOWN
            renderInteractionState()
            startCountdownLoop(sessionId)
        } else {
            state = OverlayState.PAUSED_MANUAL
            renderInteractionState()
        }

        logOverlay(
            "shown dark=$isDark type=${transaction.type} amount=${transaction.amount} " +
                "merchant=\"${transaction.merchant}\" category=\"${transaction.categoryHint}\" " +
                "account=\"${transaction.accountHint}\" toAccount=\"${transaction.toAccountHint}\" " +
                "tags=${transaction.tags}",
        )
        return true
    }

    private fun bindViews(root: View) {
        cardRoot = root.findViewById(R.id.overlay_card_root)
        categoryBadge = root.findViewById(R.id.overlay_category_badge)
        merchantView = root.findViewById(R.id.overlay_merchant)
        chipsScroll = root.findViewById(R.id.overlay_chips_scroll)
        typeChip = root.findViewById(R.id.overlay_type_chip)
        categoryChip = root.findViewById(R.id.overlay_category_chip)
        accountChip = root.findViewById(R.id.overlay_account_chip)
        toAccountChip = root.findViewById(R.id.overlay_to_account_chip)
        tagChip = root.findViewById(R.id.overlay_tag_chip)
        amountView = root.findViewById(R.id.overlay_amount)
        statusHintView = root.findViewById(R.id.overlay_status_hint)
        pickerDivider = root.findViewById(R.id.overlay_picker_divider)
        pickerScroll = root.findViewById(R.id.overlay_picker_scroll)
        pickerContainer = root.findViewById(R.id.overlay_picker_container)
        editorDivider = root.findViewById(R.id.overlay_editor_divider)
        editorPanel = root.findViewById(R.id.overlay_editor_panel)
        editAmountInput = root.findViewById(R.id.overlay_edit_amount)
        editNoteInput = root.findViewById(R.id.overlay_edit_note)
        editorErrorView = root.findViewById(R.id.overlay_editor_error)
        editorSpacer = root.findViewById(R.id.overlay_editor_spacer)
        cancelEditBtn = root.findViewById(R.id.overlay_btn_cancel_edit)
        applyEditBtn = root.findViewById(R.id.overlay_btn_apply_edit)
        manualDivider = root.findViewById(R.id.overlay_manual_divider)
        manualActions = root.findViewById(R.id.overlay_manual_actions)
        editBtn = root.findViewById(R.id.overlay_btn_edit)
        fullEditorBtn = root.findViewById(R.id.overlay_btn_full_editor)
        discardBtn = root.findViewById(R.id.overlay_btn_discard)
        confirmBtn = root.findViewById(R.id.overlay_btn_confirm)
        progressTrack = root.findViewById(R.id.overlay_progress_track)
        progressFill = root.findViewById(R.id.overlay_progress_fill)
    }

    private fun clearBoundViews() {
        cardRoot = null
        categoryBadge = null
        merchantView = null
        chipsScroll = null
        typeChip = null
        categoryChip = null
        accountChip = null
        toAccountChip = null
        tagChip = null
        amountView = null
        statusHintView = null
        pickerDivider = null
        pickerScroll = null
        pickerContainer = null
        editorDivider = null
        editorPanel = null
        editAmountInput = null
        editNoteInput = null
        editorErrorView = null
        editorSpacer = null
        cancelEditBtn = null
        applyEditBtn = null
        manualDivider = null
        manualActions = null
        editBtn = null
        fullEditorBtn = null
        discardBtn = null
        confirmBtn = null
        progressTrack = null
        progressFill = null
    }
    private fun applyPalette(palette: OverlayPalette) {
        cardRoot?.apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(18f)
                setColor(palette.cardBackground)
                setStroke(dp(1), palette.cardBorder)
            }
            elevation = dpF(if (palette.isDark) 12f else 10f)
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
        }
        categoryBadge?.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(12f)
            setColor(palette.badgeBackground)
            setStroke(dp(1), palette.badgeBorder)
        }
        merchantView?.setTextColor(palette.textPrimary)
        statusHintView?.setTextColor(palette.textSecondary)
        pickerDivider?.setBackgroundColor(palette.divider)
        editorDivider?.setBackgroundColor(palette.divider)
        manualDivider?.setBackgroundColor(palette.divider)
        editorErrorView?.setTextColor(palette.errorText)

        fun makeInputDrawable() = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(10f)
            setColor(palette.inputBackground)
            setStroke(dp(1), palette.chipBorder)
        }
        editAmountInput?.apply {
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textSecondary)
            background = makeInputDrawable()
        }
        editNoteInput?.apply {
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textSecondary)
            background = makeInputDrawable()
        }

        listOf(editBtn, fullEditorBtn, discardBtn, cancelEditBtn).forEach { btn ->
            btn?.apply {
                setTextColor(palette.chipText)
                background = pillDrawable(palette.chipBackground, palette.chipBorder)
            }
        }
        listOf(confirmBtn, applyEditBtn).forEach { btn ->
            btn?.apply {
                setTextColor(palette.confirmText)
                background = pillDrawable(palette.accentHoney, palette.accentHoney)
            }
        }
        progressTrack?.setBackgroundColor(palette.trackBackground)
        progressFill?.setBackgroundColor(palette.accentHoney)
    }

    private fun bindTransactionViews(transaction: ParsedTransaction) {
        val isTransfer = transaction.type == ParsedTransaction.TYPE_TRANSFER
        val category = transaction.categoryHint.ifBlank { defaultCategoryLabel() }
        val account = transaction.accountHint.ifBlank { defaultAccountLabel() }
        val toAccount = transaction.toAccountHint.ifBlank {
            sessionContext.getString(R.string.auto_capture_overlay_to_account_unset)
        }
        val merchant = transaction.note.ifBlank { transaction.merchant }.ifBlank {
            if (isTransfer) {
                sessionContext.getString(R.string.auto_capture_overlay_type_transfer)
            } else {
                category
            }
        }

        categoryBadge?.text = OverlayPresentationHelper.categoryBadgeSymbol(category, transaction.type)
        merchantView?.text = merchant
        typeChip?.text = "${localizedTypeLabel(transaction.type)} ▾"

        categoryChip?.apply {
            visibility = if (isTransfer) View.GONE else View.VISIBLE
            text = "$category ▾"
        }
        accountChip?.text = if (isTransfer) {
            sessionContext.getString(R.string.auto_capture_overlay_from_prefix, account) + " ▾"
        } else {
            "$account ▾"
        }
        toAccountChip?.apply {
            visibility = if (isTransfer) View.VISIBLE else View.GONE
            text = sessionContext.getString(R.string.auto_capture_overlay_to_prefix, toAccount) + " ▾"
        }
        tagChip?.text = OverlayPresentationHelper.formatTagChipLabel(
            transaction.tags,
            sessionContext.getString(R.string.auto_capture_overlay_tag_add),
        )
        amountView?.apply {
            text = OverlayPresentationHelper.formatSignedAmount(transaction.type, transaction.amount)
            setTextColor(
                when (transaction.type) {
                    ParsedTransaction.TYPE_INCOME -> activePalette.incomeAmount
                    ParsedTransaction.TYPE_TRANSFER -> activePalette.transferAmount
                    else -> activePalette.expenseAmount
                },
            )
        }
        styleHeaderChips(transaction)
    }

    private fun styleHeaderChips(transaction: ParsedTransaction = currentTransaction ?: ParsedTransaction()) {
        styleHeaderChip(typeChip, activePickerMode == PickerMode.TYPE)
        styleHeaderChip(categoryChip, activePickerMode == PickerMode.CATEGORY)
        styleHeaderChip(accountChip, activePickerMode == PickerMode.ACCOUNT)
        styleHeaderChip(toAccountChip, activePickerMode == PickerMode.TO_ACCOUNT)
        styleHeaderChip(
            tagChip,
            activePickerMode == PickerMode.TAGS || transaction.tags.isNotEmpty(),
        )
    }

    private fun styleHeaderChip(chip: TextView?, selected: Boolean) {
        chip?.apply {
            setTextColor(if (selected) activePalette.activeChipText else activePalette.chipText)
            background = pillDrawable(
                if (selected) activePalette.activeChipBackground else activePalette.chipBackground,
                if (selected) activePalette.activeChipBorder else activePalette.chipBorder,
            )
        }
    }

    private fun wireClickListeners(sessionId: Long) {
        typeChip?.setOnClickListener { togglePicker(sessionId, PickerMode.TYPE, "tap_type") }
        categoryChip?.setOnClickListener { togglePicker(sessionId, PickerMode.CATEGORY, "tap_category") }
        accountChip?.setOnClickListener { togglePicker(sessionId, PickerMode.ACCOUNT, "tap_account") }
        toAccountChip?.setOnClickListener { togglePicker(sessionId, PickerMode.TO_ACCOUNT, "tap_to_account") }
        tagChip?.setOnClickListener { togglePicker(sessionId, PickerMode.TAGS, "tap_tags") }
        merchantView?.setOnClickListener {
            if (sessionId != activeSessionId || state == OverlayState.DISMISSING) return@setOnClickListener
            pauseCountdown("tap_merchant")
            openInlineEditor(focusAmount = false)
        }
        amountView?.setOnClickListener {
            if (sessionId != activeSessionId || state == OverlayState.DISMISSING) return@setOnClickListener
            pauseCountdown("tap_amount")
            openInlineEditor(focusAmount = true)
        }
        editBtn?.setOnClickListener {
            if (sessionId != activeSessionId || state == OverlayState.DISMISSING) return@setOnClickListener
            pauseCountdown("tap_edit")
            if (isInlineEditorOpen) closeInlineEditor() else openInlineEditor(focusAmount = true)
        }
        cancelEditBtn?.setOnClickListener {
            if (sessionId == activeSessionId && state != OverlayState.DISMISSING) closeInlineEditor()
        }
        applyEditBtn?.setOnClickListener {
            if (sessionId == activeSessionId && state != OverlayState.DISMISSING) applyInlineEditAndClose()
        }
        editNoteInput?.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE &&
                sessionId == activeSessionId &&
                state != OverlayState.DISMISSING
            ) {
                applyInlineEditAndClose()
                true
            } else {
                false
            }
        }
        fullEditorBtn?.setOnClickListener {
            if (sessionId != activeSessionId || state == OverlayState.DISMISSING) return@setOnClickListener
            if (isInlineEditorOpen && !applyInlineEditAndClose()) return@setOnClickListener
            openFullEditorInternal()
        }
        discardBtn?.setOnClickListener {
            if (sessionId == activeSessionId && state != OverlayState.DISMISSING) {
                dismissInternal(reason = "manual_discard", notifyDismiss = true)
            }
        }
        confirmBtn?.setOnClickListener {
            if (sessionId != activeSessionId || state == OverlayState.DISMISSING) return@setOnClickListener
            if (isInlineEditorOpen && !applyInlineEditAndClose()) return@setOnClickListener
            confirmInternal(mode = "manual")
        }
    }

    private fun togglePicker(sessionId: Long, mode: PickerMode, reason: String) {
        if (sessionId != activeSessionId || state == OverlayState.DISMISSING) return
        pauseCountdown(reason)
        if (isInlineEditorOpen) closeInlineEditor()
        activePickerMode = if (activePickerMode == mode) PickerMode.NONE else mode
        renderPickerStrip()
    }

    private fun openInlineEditor(focusAmount: Boolean) {
        val tx = currentTransaction ?: return
        activePickerMode = PickerMode.NONE
        renderPickerStrip()

        isInlineEditorOpen = true
        editAmountInput?.setText(String.format(Locale.US, "%.2f", abs(tx.amount)))
        editNoteInput?.setText(tx.note.ifBlank { tx.merchant })
        editorErrorView?.visibility = View.GONE
        editorSpacer?.visibility = View.VISIBLE
        editorDivider?.visibility = View.VISIBLE
        editorPanel?.visibility = View.VISIBLE

        setWindowFocusable(true)
        val target = if (focusAmount) editAmountInput else editNoteInput
        target?.let { field ->
            field.requestFocus()
            field.setSelection(field.text?.length ?: 0)
            field.post {
                val imm = appContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                try {
                    imm?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun closeInlineEditor() {
        hideKeyboardAndClearFocus()
        isInlineEditorOpen = false
        editorErrorView?.visibility = View.GONE
        editorSpacer?.visibility = View.VISIBLE
        editorDivider?.visibility = View.GONE
        editorPanel?.visibility = View.GONE
        setWindowFocusable(false)
    }

    private fun applyInlineEditAndClose(): Boolean {
        val current = currentTransaction ?: return false
        val rawAmount = editAmountInput?.text?.toString()?.trim().orEmpty()
        val parsedAmount = rawAmount.toDoubleOrNull()
        if (parsedAmount == null || !parsedAmount.isFinite() || parsedAmount <= 0.0) {
            editorErrorView?.visibility = View.VISIBLE
            editorSpacer?.visibility = View.GONE
            return false
        }

        val rawNote = editNoteInput?.text?.toString()?.trim().orEmpty()
        val updated = current.copy(
            amount = parsedAmount,
            merchant = rawNote,
            note = rawNote,
        )
        currentTransaction = updated
        closeInlineEditor()
        bindTransactionViews(updated)
        logOverlay("edited amount=${updated.amount} note=\"${updated.note}\"")
        return true
    }

    private fun setWindowFocusable(focusable: Boolean) {
        val container = activeContainer ?: return
        val params = activeParams ?: return
        val newFlags = if (focusable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        if (newFlags != params.flags) {
            params.flags = newFlags
            windowHost.updateViewLayout(container, params)
        }
    }

    private fun hideKeyboardAndClearFocus() {
        val focused = editAmountInput?.takeIf { it.hasFocus() }
            ?: editNoteInput?.takeIf { it.hasFocus() }
        val token = focused?.windowToken ?: activeContainer?.windowToken
        if (token != null) {
            try {
                val imm = appContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(token, 0)
            } catch (_: Throwable) {
            }
        }
        editAmountInput?.clearFocus()
        editNoteInput?.clearFocus()
    }

    private fun renderInteractionState() {
        val isCountdown = state == OverlayState.COUNTDOWN
        progressTrack?.visibility = if (isCountdown) View.VISIBLE else View.GONE
        manualDivider?.visibility = if (isCountdown) View.GONE else View.VISIBLE
        manualActions?.visibility = if (isCountdown) View.GONE else View.VISIBLE

        if (!isCountdown) {
            statusHintView?.text = sessionContext.getString(R.string.auto_capture_overlay_manual_short)
        }
        renderPickerStrip()
    }

    private fun renderPickerStrip() {
        styleHeaderChips()
        val container = pickerContainer ?: return
        val scroll = pickerScroll ?: return
        val divider = pickerDivider ?: return

        val previousScrollX = scroll.scrollX
        container.removeAllViews()
        if (activePickerMode == PickerMode.NONE) {
            divider.visibility = View.GONE
            scroll.visibility = View.GONE
            return
        }

        val tx = currentTransaction ?: return
        when (activePickerMode) {
            PickerMode.TYPE -> {
                val typeOptions = listOf(
                    ParsedTransaction.TYPE_EXPENSE to sessionContext.getString(R.string.auto_capture_overlay_type_expense),
                    ParsedTransaction.TYPE_INCOME to sessionContext.getString(R.string.auto_capture_overlay_type_income),
                    ParsedTransaction.TYPE_TRANSFER to sessionContext.getString(R.string.auto_capture_overlay_type_transfer),
                )
                typeOptions.forEachIndexed { index, (wireType, label) ->
                    addPickerPill(container, label, wireType == tx.type, if (index > 0) dp(6) else 0) {
                        applyTypeSelection(wireType)
                    }
                }
            }
            PickerMode.CATEGORY -> {
                val options = loadCategoryOptions(tx)
                val activeVal = tx.categoryHint.ifBlank { defaultCategoryLabel() }
                options.forEachIndexed { index, option ->
                    addPickerPill(container, option, option == activeVal, if (index > 0) dp(6) else 0) {
                        applyPickerSelection(option)
                    }
                }
            }
            PickerMode.ACCOUNT -> {
                val options = loadAccountOptions(tx.accountHint)
                val activeVal = tx.accountHint.ifBlank { defaultAccountLabel() }
                options.forEachIndexed { index, option ->
                    addPickerPill(container, option, option == activeVal, if (index > 0) dp(6) else 0) {
                        applyPickerSelection(option)
                    }
                }
            }
            PickerMode.TO_ACCOUNT -> {
                val options = loadAccountOptions(tx.toAccountHint).filterNot {
                    it.equals(tx.accountHint.trim(), ignoreCase = true)
                }
                val activeVal = tx.toAccountHint.trim()
                options.forEachIndexed { index, option ->
                    addPickerPill(container, option, option == activeVal, if (index > 0) dp(6) else 0) {
                        applyPickerSelection(option)
                    }
                }
            }
            PickerMode.TAGS -> {
                val options = loadTagOptions(tx)
                options.forEachIndexed { index, option ->
                    val isSelected = tx.tags.any { it.equals(option, ignoreCase = true) }
                    addPickerPill(container, "#$option", isSelected, if (index > 0) dp(6) else 0) {
                        toggleTagSelection(option)
                    }
                }
                addPickerPill(
                    container,
                    sessionContext.getString(R.string.auto_capture_overlay_tag_done),
                    true,
                    if (options.isNotEmpty()) dp(6) else 0,
                ) {
                    activePickerMode = PickerMode.NONE
                    renderPickerStrip()
                }
            }
            PickerMode.NONE -> Unit
        }

        divider.visibility = View.VISIBLE
        scroll.visibility = View.VISIBLE
        if (activePickerMode == PickerMode.TAGS) {
            scroll.post { scroll.scrollTo(previousScrollX, 0) }
        } else {
            scroll.scrollTo(0, 0)
        }
    }

    private fun addPickerPill(
        container: LinearLayout,
        label: String,
        selected: Boolean,
        marginStart: Int,
        onClick: () -> Unit,
    ) {
        val chip = TextView(sessionContext).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(11), dp(5), dp(11), dp(5))
            setTextColor(if (selected) activePalette.activeChipText else activePalette.chipText)
            background = pillDrawable(
                if (selected) activePalette.activeChipBackground else activePalette.chipBackground,
                if (selected) activePalette.activeChipBorder else activePalette.chipBorder,
            )
            setOnClickListener { onClick() }
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            this.marginStart = marginStart
        }
        container.addView(chip, lp)
    }

    private fun applyTypeSelection(nextType: String) {
        val current = currentTransaction ?: return
        val updated = if (nextType == ParsedTransaction.TYPE_TRANSFER) {
            val nextTo = if (current.toAccountHint.equals(current.accountHint, ignoreCase = true)) {
                ""
            } else {
                current.toAccountHint
            }
            current.copy(
                type = ParsedTransaction.TYPE_TRANSFER,
                categoryHint = transferCategoryLabel(),
                toAccountHint = nextTo,
            )
        } else {
            val nextCategory = resolveDefaultCategoryForType(nextType, current.categoryHint)
            current.copy(
                type = nextType,
                categoryHint = nextCategory,
                toAccountHint = "",
            )
        }
        currentTransaction = updated
        logOverlay("updated mode=type value=\"$nextType\"")
        activePickerMode = PickerMode.NONE
        bindTransactionViews(updated)
        renderPickerStrip()
    }

    private fun applyPickerSelection(selected: String) {
        val current = currentTransaction ?: return
        val updated = when (activePickerMode) {
            PickerMode.CATEGORY -> current.copy(categoryHint = selected)
            PickerMode.ACCOUNT -> {
                val clearedTo = if (current.type == ParsedTransaction.TYPE_TRANSFER &&
                    selected.equals(current.toAccountHint, ignoreCase = true)
                ) {
                    ""
                } else {
                    current.toAccountHint
                }
                current.copy(accountHint = selected, toAccountHint = clearedTo)
            }
            PickerMode.TO_ACCOUNT -> current.copy(toAccountHint = selected)
            else -> current
        }
        currentTransaction = updated
        logOverlay("updated mode=${activePickerMode.name.lowercase()} value=\"$selected\"")
        activePickerMode = PickerMode.NONE
        bindTransactionViews(updated)
        renderPickerStrip()
    }

    private fun toggleTagSelection(tagName: String) {
        val current = currentTransaction ?: return
        val nextTags = current.tags.toMutableList()
        val existingIdx = nextTags.indexOfFirst { it.equals(tagName, ignoreCase = true) }
        if (existingIdx >= 0) {
            nextTags.removeAt(existingIdx)
        } else {
            nextTags.add(tagName)
        }
        val updated = current.copy(tags = nextTags)
        currentTransaction = updated
        logOverlay("updated mode=tags value=$nextTags")
        bindTransactionViews(updated)
        renderPickerStrip()
    }

    private fun startCountdownLoop(sessionId: Long) {
        stopCountdownLoop()
        countdownStartUptimeMs = SystemClock.uptimeMillis()
        var lastTenths = -1

        progressFill?.apply {
            pivotX = 0f
            scaleX = 1f
        }

        val runnable = object : Runnable {
            override fun run() {
                if (sessionId != activeSessionId || state != OverlayState.COUNTDOWN) return

                val elapsed = (SystemClock.uptimeMillis() - countdownStartUptimeMs).coerceAtLeast(0L)
                val remainingMs = (countdownDurationMs - elapsed).coerceAtLeast(0L)
                val fraction = if (countdownDurationMs > 0L) {
                    (remainingMs.toFloat() / countdownDurationMs.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                }

                progressFill?.scaleX = fraction

                val tenths = ((remainingMs + 99L) / 100L).toInt()
                if (tenths != lastTenths) {
                    lastTenths = tenths
                    val secLabel = String.format(Locale.US, "%.1fs", tenths / 10f)
                    statusHintView?.text = sessionContext.getString(
                        R.string.auto_capture_overlay_countdown_fmt,
                        secLabel,
                    )
                }

                if (remainingMs <= 0L) {
                    confirmInternal(mode = "auto")
                    return
                }

                mainHandler.postDelayed(this, COUNTDOWN_FRAME_INTERVAL_MS)
            }
        }
        countdownRunnable = runnable
        runnable.run()
    }

    private fun stopCountdownLoop() {
        countdownRunnable?.let { mainHandler.removeCallbacks(it) }
        countdownRunnable = null
    }

    private fun handleSwipeMove(dxPx: Float) {
        val container = activeContainer ?: return
        val params = activeParams ?: return
        if (state == OverlayState.DISMISSING) return
        swipeAnimator?.cancel()
        swipeAnimator = null

        params.x = dxPx.roundToInt()
        windowHost.updateViewLayout(container, params)
        val width = activeCardWidthPx.coerceAtLeast(1)
        cardRoot?.alpha = (1f - abs(dxPx) / (width * 0.85f)).coerceIn(0.15f, 1f)
    }

    private fun handleSwipeRelease(dxPx: Float, velocityXPxPerSec: Float, sessionId: Long) {
        val container = activeContainer ?: return
        val params = activeParams ?: return
        if (sessionId != activeSessionId || state == OverlayState.DISMISSING) return

        val width = activeCardWidthPx.coerceAtLeast(1)
        val dismiss = OverlayPresentationHelper.shouldDismissOnSwipe(
            dxPx = dxPx,
            velocityXPxPerSec = velocityXPxPerSec,
            cardWidthPx = width,
            flingThresholdPxPerSec = dpF(SWIPE_FLING_VELOCITY_DP),
        )

        if (dismiss) {
            if (isInlineEditorOpen) {
                applyInlineEditQuietly()
            }
            state = OverlayState.DISMISSING
            hideKeyboardAndClearFocus()
            val direction = if (dxPx != 0f) {
                if (dxPx > 0f) 1 else -1
            } else if (velocityXPxPerSec >= 0f) {
                1
            } else {
                -1
            }
            val targetX = direction * (width + dp(48)).toFloat()
            animateWindowX(container, params, dxPx, targetX, durationMs = 160L) {
                if (sessionId == activeSessionId) {
                    confirmInternal(mode = "swipe", allowWhenDismissing = true)
                }
            }
        } else {
            animateWindowX(container, params, dxPx, 0f, durationMs = 180L) {
                if (sessionId == activeSessionId) {
                    cardRoot?.alpha = 1f
                }
            }
        }
    }

    private fun animateWindowX(
        container: View,
        params: WindowManager.LayoutParams,
        fromX: Float,
        toX: Float,
        durationMs: Long,
        onComplete: () -> Unit,
    ) {
        swipeAnimator?.cancel()
        val width = activeCardWidthPx.coerceAtLeast(1)
        var endedByCancel = false
        val animator = ValueAnimator.ofFloat(fromX, toX).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                if (activeContainer !== container) return@addUpdateListener
                val currentX = anim.animatedValue as Float
                params.x = currentX.roundToInt()
                windowHost.updateViewLayout(container, params)
                cardRoot?.alpha = (1f - abs(currentX) / (width * 0.85f)).coerceIn(0f, 1f)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    endedByCancel = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (swipeAnimator === animation) {
                        swipeAnimator = null
                    }
                    if (!endedByCancel) {
                        onComplete()
                    }
                }
            })
        }
        swipeAnimator = animator
        animator.start()
    }

    private fun applyInlineEditQuietly() {
        val current = currentTransaction ?: return
        val rawAmount = editAmountInput?.text?.toString()?.trim().orEmpty()
        val parsedAmount = rawAmount.toDoubleOrNull()
        val rawNote = editNoteInput?.text?.toString()?.trim().orEmpty()
        currentTransaction = if (parsedAmount != null && parsedAmount.isFinite() && parsedAmount > 0.0) {
            current.copy(amount = parsedAmount, merchant = rawNote, note = rawNote)
        } else {
            current
        }
    }

    private fun confirmInternal(mode: String, allowWhenDismissing: Boolean = false) {
        if (state == OverlayState.IDLE) return
        if (!allowWhenDismissing && state == OverlayState.DISMISSING) return
        val confirmedTx = currentTransaction
        state = OverlayState.DISMISSING
        safeDetachActiveView()
        state = OverlayState.IDLE
        currentTransaction = null

        if (confirmedTx != null) {
            logOverlay(
                "confirmed mode=$mode type=${confirmedTx.type} " +
                    "amount=${confirmedTx.amount} merchant=\"${confirmedTx.merchant}\" " +
                    "category=\"${confirmedTx.categoryHint}\" account=\"${confirmedTx.accountHint}\" " +
                    "toAccount=\"${confirmedTx.toAccountHint}\" tags=${confirmedTx.tags}",
            )
            onConfirm?.invoke(confirmedTx)
        }
    }

    private fun openFullEditorInternal() {
        if (state == OverlayState.DISMISSING || state == OverlayState.IDLE) return
        val draftTx = currentTransaction
        state = OverlayState.DISMISSING
        safeDetachActiveView()
        state = OverlayState.IDLE
        currentTransaction = null

        if (draftTx != null) {
            logOverlay(
                "full_editor type=${draftTx.type} amount=${draftTx.amount} " +
                    "merchant=\"${draftTx.merchant}\" category=\"${draftTx.categoryHint}\" " +
                    "account=\"${draftTx.accountHint}\" toAccount=\"${draftTx.toAccountHint}\" " +
                    "tags=${draftTx.tags}",
            )
            onOpenFullEditor?.invoke(draftTx)
        }
    }

    private fun dismissInternal(reason: String, notifyDismiss: Boolean) {
        if (state == OverlayState.IDLE && activeContainer == null) return
        state = OverlayState.DISMISSING
        safeDetachActiveView()
        state = OverlayState.IDLE
        currentTransaction = null
        logOverlay("dismissed reason=$reason")
        if (notifyDismiss) {
            onDismiss?.invoke(reason)
        }
    }

    private fun safeDetachActiveView() {
        stopCountdownLoop()
        swipeAnimator?.cancel()
        swipeAnimator = null
        hideKeyboardAndClearFocus()
        isInlineEditorOpen = false
        activeSessionIsTest = false
        val view = activeContainer
        activeContainer = null
        activeParams = null
        clearBoundViews()
        if (view != null) {
            windowHost.removeView(view)
        }
    }

    private fun isTouchInsideView(target: View?, rawX: Float, rawY: Float): Boolean {
        val view = target ?: return false
        if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) return false
        val location = IntArray(2)
        if (view.isAttachedToWindow) {
            view.getLocationOnScreen(location)
        } else {
            var x = 0
            var y = 0
            var cur: View? = view
            val root = activeContainer
            while (cur != null && cur !== root) {
                x += cur.left - cur.scrollX
                y += cur.top - cur.scrollY
                cur = cur.parent as? View
            }
            location[0] = x
            location[1] = y
        }
        val rect = Rect(
            location[0],
            location[1],
            location[0] + view.width,
            location[1] + view.height,
        )
        return rect.contains(rawX.roundToInt(), rawY.roundToInt())
    }

    private fun createLocalizedContext(base: Context, locale: Locale): Context {
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        return base.createConfigurationContext(config)
    }

    private fun localizeTransactionForOverlay(tx: ParsedTransaction): ParsedTransaction {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val isIncome = tx.type == ParsedTransaction.TYPE_INCOME
        val cachedCategories = OverlayPresentationHelper.parseCachedList(
            prefs.getString(if (isIncome) KEY_INCOME_CATEGORIES else KEY_EXPENSE_CATEGORIES, null),
        )
        val cachedAccounts = OverlayPresentationHelper.parseCachedList(
            prefs.getString(KEY_ACCOUNTS, null),
        )
        val cachedTags = AutoCaptureSettings.loadKnownTags(appContext)

        val nextCategory = if (tx.type == ParsedTransaction.TYPE_TRANSFER) {
            transferCategoryLabel()
        } else {
            OverlayPresentationHelper.localizeCategory(
                tx.categoryHint.ifBlank { defaultCategoryLabel() },
                cachedCategories,
                sessionLocale,
            )
        }
        val nextAccount = OverlayPresentationHelper.localizeAccount(
            tx.accountHint,
            cachedAccounts,
            sessionLocale,
        )
        val nextToAccount = OverlayPresentationHelper.localizeAccount(
            tx.toAccountHint,
            cachedAccounts,
            sessionLocale,
        )
        val nextTags = OverlayPresentationHelper.localizeTags(tx.tags, cachedTags, sessionLocale)
        return tx.copy(
            categoryHint = nextCategory,
            accountHint = nextAccount,
            toAccountHint = nextToAccount,
            tags = nextTags,
        )
    }

    private fun defaultAccountLabel(): String =
        sessionContext.getString(R.string.auto_capture_overlay_default_account)

    private fun defaultCategoryLabel(): String =
        sessionContext.getString(R.string.auto_capture_overlay_default_category)

    private fun transferCategoryLabel(): String =
        sessionContext.getString(R.string.auto_capture_overlay_transfer_category)

    private fun localizedTypeLabel(type: String): String = when (type) {
        ParsedTransaction.TYPE_INCOME -> sessionContext.getString(R.string.auto_capture_overlay_type_income)
        ParsedTransaction.TYPE_TRANSFER -> sessionContext.getString(R.string.auto_capture_overlay_type_transfer)
        else -> sessionContext.getString(R.string.auto_capture_overlay_type_expense)
    }

    private fun resolveDefaultCategoryForType(targetType: String, currentCategory: String): String {
        val isIncome = targetType == ParsedTransaction.TYPE_INCOME
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cached = OverlayPresentationHelper.parseCachedList(
            prefs.getString(if (isIncome) KEY_INCOME_CATEGORIES else KEY_EXPENSE_CATEGORIES, null),
        )
        val base = cached.ifEmpty {
            if (isIncome) OverlayPresentationHelper.defaultIncomeCategories(sessionLocale)
            else OverlayPresentationHelper.defaultExpenseCategories(sessionLocale)
        }
        val clean = currentCategory.trim()
        if (clean.isNotEmpty() && !OverlayPresentationHelper.isTransferCategory(clean)) {
            val localized = OverlayPresentationHelper.localizeCategory(clean, cached, sessionLocale)
            base.firstOrNull { it.equals(localized, ignoreCase = true) }?.let { return it }
        }
        return OverlayPresentationHelper.localizeCategory(
            defaultCategoryLabel(),
            cached,
            sessionLocale,
        )
    }

    private fun loadCategoryOptions(tx: ParsedTransaction): List<String> {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val isIncome = tx.type == ParsedTransaction.TYPE_INCOME
        val cached = OverlayPresentationHelper.parseCachedList(
            prefs.getString(
                if (isIncome) KEY_INCOME_CATEGORIES else KEY_EXPENSE_CATEGORIES,
                null,
            ),
        )
        val defaults = if (isIncome) {
            OverlayPresentationHelper.defaultIncomeCategories(sessionLocale)
        } else {
            OverlayPresentationHelper.defaultExpenseCategories(sessionLocale)
        }
        return OverlayPresentationHelper.mergeOptions(tx.categoryHint, cached, defaults)
    }

    private fun loadAccountOptions(currentHint: String): List<String> {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cached = OverlayPresentationHelper.parseCachedList(
            prefs.getString(KEY_ACCOUNTS, null),
        )
        return OverlayPresentationHelper.mergeOptions(
            currentHint,
            cached,
            OverlayPresentationHelper.defaultAccounts(sessionLocale),
        )
    }

    private fun loadTagOptions(tx: ParsedTransaction): List<String> {
        val known = AutoCaptureSettings.loadKnownTags(appContext)
        val merged = LinkedHashSet<String>()
        tx.tags.map { it.trim() }.filter { it.isNotEmpty() }.forEach { merged.add(it) }
        known.map { it.trim() }.filter { it.isNotEmpty() }.forEach { merged.add(it) }
        OverlayPresentationHelper.defaultTags(sessionLocale).forEach { merged.add(it) }
        return merged.toList()
    }

    private fun isSystemNightMode(): Boolean {
        val nightMask = appContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return nightMask == Configuration.UI_MODE_NIGHT_YES
    }

    private fun pillDrawable(fillColor: Int, strokeColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(999f)
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }
    }

    private fun dp(value: Int): Int {
        return (value * appContext.resources.displayMetrics.density).roundToInt()
    }

    private fun dpF(value: Float): Float {
        return value * appContext.resources.displayMetrics.density
    }

    private fun logOverlay(message: String) {
        if (!CaptureEventBus.testModeEnabled) return
        try {
            Log.i(SlidingWindowCaptureBus.TAG, "[OVERLAY] $message")
        } catch (_: RuntimeException) {
            // Allow JVM calls if Log is stubbed.
        }
    }

    companion object {
        const val DEFAULT_COUNTDOWN_MS = 3_500L
        const val PREFS_NAME = "beecount_auto_capture_prefs"
        const val KEY_EXPENSE_CATEGORIES = "expense_categories_json"
        const val KEY_INCOME_CATEGORIES = "income_categories_json"
        const val KEY_ACCOUNTS = "accounts_json"
        const val KEY_TAGS = "tags_json"

        private const val COUNTDOWN_FRAME_INTERVAL_MS = 16L
        private const val SWIPE_FLING_VELOCITY_DP = 700f
    }
}