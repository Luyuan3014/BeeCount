package com.tntlikely.beecount.autocapture.parser

import com.tntlikely.beecount.autocapture.CustomCaptureRule
import com.tntlikely.beecount.autocapture.capture.CaptureEventBus
import com.tntlikely.beecount.autocapture.capture.SlidingWindowCaptureBus

object RegexTransactionParser {

    const val CONFIDENCE_COMPLETE = 0.9f
    const val CONFIDENCE_PARTIAL = 0.55f
    const val CONFIDENCE_NONE = 0.15f

    private val INCOME_PATTERN = Regex(
        "(?:退款成功|退款到账|已退款|已退回|退回|收到.{0,16}(?:转账|收款|红包)|向(?:你|您)转账|微信收款|二维码收款|收款到账|收款金额|已存入|存入余额|入账|到账|工资|薪资|报销到账|转入\\s*[0-9]|received|refund|salary)",
        RegexOption.IGNORE_CASE,
    )
    private val EXPENSE_STRONG_PATTERN = Regex(
        "(?:付款给|支付给|收款方|收款商户|收款人|商户名称|商家名称|实付款|实付|消费|支出|扣款|自动扣款|免密支付|代扣|快捷支付|POS消费|银联消费|paid|payment)",
        RegexOption.IGNORE_CASE,
    )
    private val REFUND_PATTERN = Regex("(?:退款|退回|退货|返现|refund)", RegexOption.IGNORE_CASE)
    private val EXPLICIT_TRANSFER_FROM_TO_REGEX = Regex(
        "从\\s*([^，。；;\\n]{2,20}?)\\s*(?:转出|转账|转|划转|充值|提现)\\s*[¥￥$]?\\s*[0-9,.]+\\s*元?\\s*(?:到|至|转入|进入)\\s*([^，。；;\\n]{2,20})",
    )
    private val WALLET_MOVE_REGEX = Regex(
        "(微信零钱|零钱通|零钱|余额宝|余利宝|支付宝余额|支付宝|账户余额|储蓄卡|借记卡|银行卡|[\\u4e00-\\u9fa5]{2,8}银行(?:[\\u4e00-\\u9fa5]{0,4}卡)?(?:[（(]?(?:尾号)?\\d{4}[)）]?)?)\\s*(?:充值|转入|转出|提现)(?:到|至)?\\s*(微信零钱|零钱通|零钱|余额宝|余利宝|支付宝余额|支付宝|账户余额|储蓄卡|借记卡|银行卡|[\\u4e00-\\u9fa5]{2,8}银行(?:[\\u4e00-\\u9fa5]{0,4}卡)?(?:[（(]?(?:尾号)?\\d{4}[)）]?)?)",
    )
    private val WITHDRAW_TO_REGEX = Regex(
        "提现(?:成功|到账)?[^\\n]{0,20}?(?:到账银行卡|到账|至|到)\\s*([^\\s，。；;\\n]{2,24})",
    )
    private val CREDIT_REPAYMENT_REGEX = Regex(
        "(?:([^\\s，。；;\\n]{2,16}?信用卡|花呗|京东白条|白条)\\s*(?:自动)?还款|(?:信用卡|花呗|京东白条|白条)\\s*(?:自动)?还款|还款(?:成功|到账)?\\s*(?:至|到)\\s*([^\\s，。；;\\n]{2,24}))",
    )
    private val FUND_IN_OUT_REGEX = Regex(
        "(?:从\\s*([^\\s，。；;\\n]{2,20}?)\\s*)?转入\\s*(余额宝|零钱通|余利宝)|(余额宝|零钱通|余利宝)\\s*转出(?:到|至)?\\s*([^\\s，。；;\\n]{2,20})?",
    )
    private val WALLET_TOPUP_REGEX = Regex("(?:微信零钱|零钱|支付宝|账户余额)\\s*充值")
    private val SELF_TRANSFER_REGEX = Regex("(?:本人账户互转|同名账户互转|本人卡互转|跨行转入本人账户)")
    private val ACCOUNT_TARGET_HINT_REGEX = Regex(
        "(?:微信零钱|零钱通|零钱|余额宝|余利宝|支付宝|花呗|京东白条|白条|储蓄卡|借记卡|信用卡|银行卡|[\\u4e00-\\u9fa5]{2,8}银行)",
    )

    private val LABELED_MERCHANT_KEYS = listOf(
        "收款方",
        "收款商户",
        "商户全称",
        "商户名称",
        "商家名称",
        "收款商家",
        "消费商户",
        "交易商户",
        "扣款商户",
        "扣款项目",
        "商品说明",
        "商品名称",
        "交易对象",
        "对方账户",
        "付款给",
        "收款人",
        "商户",
    )
    private val LABELED_INCOME_KEYS = listOf("来自", "付款方", "对方账户", "转账人")
    private val LABELED_ACCOUNT_KEYS = listOf(
        "付款方式",
        "支付方式",
        "扣款方式",
        "扣款账户",
        "支付账户",
        "付款账户",
        "转出账户",
        "交易卡号",
    )
    private val LABELED_TO_ACCOUNT_KEYS = listOf(
        "转入账户",
        "收款账户",
        "到账账户",
        "到账银行卡",
        "收款卡号",
        "转至",
        "转入",
    )

    private val SAME_LINE_MERCHANT_REGEX = Regex(
        "(?:${LABELED_MERCHANT_KEYS.joinToString("|")})(?!(?:单号|订单号|编号))\\s*[:：]\\s*([^\\n]+)",
    )
    private val SAME_LINE_INCOME_REGEX = Regex(
        "(?:${LABELED_INCOME_KEYS.joinToString("|")})\\s*[:：]\\s*([^\\n]+)",
    )
    private val SAME_LINE_ACCOUNT_REGEX = Regex(
        "(?:${LABELED_ACCOUNT_KEYS.joinToString("|")})\\s*[:：]\\s*([^\\n]+)",
    )
    private val SAME_LINE_TO_ACCOUNT_REGEX = Regex(
        "(?:${LABELED_TO_ACCOUNT_KEYS.joinToString("|")})\\s*[:：]\\s*([^\\n]+)",
    )

    private val SENTENCE_TO_MERCHANT_REGEX = Regex(
        "(?:你|您)?(?:已)?(?:成功)?向\\s*([^\\s，。；;!！\\n]{1,30}?)\\s*(?:付款|支付|转账)",
    )
    private val SENTENCE_GIVE_MERCHANT_REGEX = Regex(
        "(?:你|您)?(?:已)?(?:成功)?(?:付款|支付|转账|免密支付)\\s*(?:[¥￥$]?\\s*[0-9,.]+\\s*元?)?\\s*给\\s*([^\\s，。；;!！\\n]{1,30})",
    )
    private val SENTENCE_AT_MERCHANT_REGEX = Regex(
        "(?:在|于)\\s*(?:(?:[0-9]{4}年)?[0-9]{1,2}月[0-9]{1,2}日(?:[0-9]{1,2}:[0-9]{2})?(?:在|于)?)?([^\\s，。；;!！\\n]{2,30}?)\\s*(?:平台)?(?:消费|支出|付款|支付|下单)",
    )
    private val PAREN_MERCHANT_REGEX = Regex(
        "(?:快捷支付|网银消费|POS消费|银联消费)\\s*[（(]([^)）\\n]{2,30})[)）]",
    )
    private val AUTO_DEDUCT_COLON_REGEX = Regex(
        "(?:自动扣款|免密支付|代扣)\\s*[:：]\\s*([^\\n0-9¥￥$]{2,28}?)(?:\\s+[¥￥$]?[0-9]|$)",
    )
    private val USED_FOR_REGEX = Regex(
        "用于\\s*([^\\s，。；;\\n]{2,24}?)(?:消费|付款|扣款)?(?:\\s|[0-9,.]+元|[，。；;]|$)",
    )
    private val ENGLISH_PAID_TO_REGEX = Regex(
        "(?:paid|payment(?:\\s+of)?)\\s*[¥￥$]?\\s*[0-9,.]+\\s*(?:to|at)\\s+([^\\n,.!?]{2,32})",
        RegexOption.IGNORE_CASE,
    )
    private val ENGLISH_RECEIVED_FROM_REGEX = Regex(
        "received\\s*[¥￥$]?\\s*[0-9,.]+\\s*from\\s+([^\\n,.!?]{2,32})",
        RegexOption.IGNORE_CASE,
    )
    private val INCOME_FROM_TRANSFER_REGEX = Regex(
        "([^\\s，。；;\\n]{1,20}?)\\s*向(?:你|您)转账",
    )
    private val INCOME_RECEIVED_REGEX = Regex(
        "收到\\s*([^\\s，。；;\\n]{1,20}?)\\s*(?:的)?(?:转账|红包|付款)",
    )
    private val INCOME_REFUND_REGEX = Regex(
        "([^\\s，。；;\\n]{2,24}?)[ \\t]*退款[ \\t]*(?:[¥￥$]?[ \\t]*[0-9,.]+[ \\t]*元?)",
    )

    private val BANK_BRACKET_TAIL_REGEX = Regex(
        "【([^】]{2,12}银行)】[^\\n]*?尾号\\s*(\\d{4})\\s*(信用卡|储蓄卡|借记卡)?",
    )
    private val BANK_INLINE_TAIL_REGEX = Regex(
        "([\\u4e00-\\u9fa5]{2,8}银行)\\s*(信用卡|储蓄卡|借记卡|银行卡)?\\s*[（(]?\\s*(?:尾号)?\\s*(\\d{4})\\s*[)）]?",
    )
    private val TAIL_CARD_REGEX = Regex(
        "尾号\\s*(\\d{4})\\s*(?:的)?\\s*([\\u4e00-\\u9fa5]{0,8}(?:信用卡|储蓄卡|借记卡|银行卡))",
    )
    private val BANK_BRACKET_ONLY_REGEX = Regex("【([^】]{2,12}银行)】")
    private val BANK_NAME_ONLY_REGEX = Regex("([\\u4e00-\\u9fa5]{2,8}银行)")

    private val AMOUNT_LINE_REGEX = Regex(
        "^[¥￥$\\-+\\s]*[0-9]{1,3}(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?\\s*元?$",
    )
    private val DATE_TIME_LINE_REGEX = Regex(
        "^(?:\\d{4}[-/.年])?\\d{1,2}[-/.月]\\d{1,2}日?(?:\\s+\\d{1,2}:\\d{2}(?::\\d{2})?)?$|^\\d{1,2}:\\d{2}(?::\\d{2})?$",
    )
    private val LONG_DIGITS_REGEX = Regex("\\d{6,}")
    private val DISCOUNT_OR_CARD_LINE_REGEX = Regex(
        "(?:可用余额|账户余额|余额|可用额度|已优惠|优惠|立减|满减|折扣|积分|尾号|订单号|交易单号|商户单号|流水号|信用卡|储蓄卡|借记卡|银行卡)",
    )
    private val INLINE_MONEY_REGEX = Regex("(?:[¥￥$]\\s*\\d|\\d+(?:\\.\\d{1,2})?\\s*元)")
    private val SUMMARY_ACTION_REGEX = Regex("(?:消费|支出|付款|支付|扣款|收款|入账|到账|转账|退款)")
    private val LEADING_DATE_IN_MERCHANT_REGEX = Regex(
        "^(?:\\d{4}年)?\\d{1,2}月\\d{1,2}日(?:\\d{1,2}:\\d{2})?(?:在|于)?",
    )

    private val UI_BOILERPLATE_LINES = setOf(
        "支付成功",
        "付款成功",
        "交易成功",
        "收款成功",
        "退款成功",
        "退款到账",
        "已支付",
        "支付完成",
        "免密支付成功",
        "自动扣款成功",
        "扣款成功",
        "消费成功",
        "付款已成功",
        "已付款",
        "支付已完成",
        "付款完成",
        "交易完成",
        "扣款完成",
        "扣费成功",
        "Payment successful",
        "Paid successfully",
        "订单已完成支付",
        "完成",
        "确定",
        "取消",
        "关闭",
        "返回",
        "查看详情",
        "账单详情",
        "电子凭证",
        "支付凭证",
        "微信支付",
        "微信支付凭证",
        "微信收款助手",
        "支付宝",
        "支付宝通知",
        "云闪付",
        "云闪付交易提醒",
        "美团",
        "美团支付",
        "京东",
        "京东支付",
        "付款方式",
        "支付方式",
        "扣款方式",
        "扣款账户",
        "支付金额",
        "实付金额",
        "实付款",
        "付款金额",
        "订单金额",
        "交易金额",
        "更多服务",
        "摇一摇",
        "鼓励一下",
        "商家优惠",
        "客服",
        "花呗",
        "零钱",
        "微信零钱",
        "零钱通",
        "余额宝",
        "白条",
        "京东白条",
        "银行卡",
        "信用卡",
        "储蓄卡",
        "借记卡",
        "更换",
        "默认",
    )

    private val GENERIC_MERCHANT_PLACEHOLDERS = setOf(
        "商户",
        "商家",
        "收款方",
        "对方",
        "未知",
        "未知商户",
        "商户名称",
        "订单",
        "消费",
        "付款",
        "支付",
        "扣款",
    )

    private val WALLET_HINTS = listOf(
        "花呗",
        "余额宝",
        "零钱通",
        "京东白条",
        "白条",
        "亲情卡",
    )

    private val EXPENSE_CATEGORY_RULES: List<Pair<String, List<String>>> = listOf(
        "餐饮" to listOf(
            "瑞幸", "luckin", "星巴克", "starbucks", "麦当劳", "肯德基", "kfc",
            "汉堡王", "必胜客", "德克士", "喜茶", "奈雪", "蜜雪冰城", "霸王茶姬",
            "茶百道", "古茗", "一点点", "coco", "海底捞", "西贝", "美团外卖",
            "饿了么", "外卖", "餐厅", "饭店", "美食", "火锅", "烧烤", "快餐",
            "小吃", "早餐", "午餐", "晚餐", "食堂", "咖啡", "奶茶", "饮品",
            "面馆", "拉面", "米粉", "饺子", "包子", "蛋糕", "面包", "烘焙",
            "沙县", "黄焖鸡", "麻辣烫", "便利蜂", "餐饮", "茶饮",
        ),
        "交通" to listOf(
            "滴滴", "高德打车", "曹操出行", "t3出行", "哈啰", "青桔", "单车",
            "地铁", "公交", "一卡通", "出租车", "网约车", "加油", "中石化",
            "中石油", "壳牌", "停车", "过路费", "高速", "etc", "12306",
            "铁路", "火车票", "高铁", "机票", "航空", "南航", "东航", "国航",
            "携程", "飞猪", "去哪儿", "充电桩", "特来电", "交通", "出行",
        ),
        "购物" to listOf(
            "淘宝", "天猫", "京东", "拼多多", "唯品会", "苏宁", "小红书商城",
            "抖音商城", "得物", "闲鱼", "山姆", "盒马", "沃尔玛", "家乐福",
            "永辉", "大润发", "华润万家", "胖东来", "物美", "超市", "便利店",
            "7-11", "711", "全家", "罗森", "百货", "商场", "万达广场",
            "银泰", "屈臣氏", "名创优品", "购物",
        ),
        "日用" to listOf(
            "日用品", "生活用品", "牙膏", "牙刷", "洗发水", "沐浴露", "洗衣液",
            "纸巾", "抽纸", "卫生纸", "毛巾", "垃圾袋", "日用",
        ),
        "娱乐" to listOf(
            "电影", "影院", "猫眼", "淘票票", "万达影城", "cgv", "ktv",
            "酒吧", "剧本杀", "密室", "游乐场", "迪士尼", "环球影城",
            "腾讯视频", "爱奇艺", "优酷", "芒果tv", "哔哩哔哩", "b站",
            "网易云音乐", "qq音乐", "百度网盘", "icloud", "会员", "steam",
            "任天堂", "王者荣耀", "原神", "游戏", "演唱会", "大麦", "娱乐",
        ),
        "医疗" to listOf(
            "医院", "门诊", "挂号", "体检", "药店", "药房", "大药房",
            "诊所", "口腔", "牙科", "眼科", "医保", "医疗", "看病",
            "买药", "叮当快药",
        ),
        "通讯" to listOf(
            "话费", "流量", "宽带", "中国移动", "中国联通", "中国电信",
            "广电", "手机费", "通讯",
        ),
        "住房" to listOf(
            "房租", "租金", "物业", "物业费", "水费", "电费", "燃气费",
            "煤气", "供暖", "暖气费", "房贷", "自如", "贝壳", "链家",
            "国家电网", "南方电网", "水电煤", "住房",
        ),
        "服饰" to listOf(
            "优衣库", "zara", "h&m", "耐克", "nike", "阿迪达斯", "adidas",
            "李宁", "安踏", "迪卡侬", "服装", "服饰", "衣服", "裤子",
            "裙子", "鞋子", "外套",
        ),
        "美容" to listOf(
            "理发", "美发", "造型", "美容", "护肤", "化妆品", "丝芙兰",
            "美甲", "按摩", "足浴", "spa",
        ),
        "数码" to listOf(
            "apple store", "华为商城", "小米商城", "小米之家", "oppo",
            "vivo", "大疆", "电脑", "手机", "耳机", "键盘", "数码",
        ),
        "教育" to listOf(
            "学费", "培训", "课程", "书店", "当当", "教材", "考试",
            "报名费", "图书馆", "新东方", "教育", "学习",
        ),
        "运动" to listOf(
            "健身", "健身房", "乐刻", "瑜伽", "游泳", "羽毛球", "篮球",
            "足球", "keep", "运动",
        ),
        "快递" to listOf(
            "顺丰", "菜鸟", "中通", "圆通", "申通", "韵达", "极兔",
            "ems", "邮政", "丰巢", "快递", "寄件",
        ),
    )

    private val INCOME_CATEGORY_RULES: List<Pair<String, List<String>>> = listOf(
        "退款" to listOf("退款", "退回", "退货", "返现"),
        "收红包" to listOf("红包"),
        "工资" to listOf("工资", "薪资", "薪酬", "绩效", "奖金"),
        "报销" to listOf("报销"),
        "理财" to listOf("利息", "分红", "收益", "理财"),
    )

    private val TAG_KEYWORD_RULES: List<Pair<String, List<String>>> = listOf(
        "瑞幸" to listOf("瑞幸", "luckin"),
        "星巴克" to listOf("星巴克", "starbucks"),
        "麦当劳" to listOf("麦当劳", "mcdonald"),
        "肯德基" to listOf("肯德基", "kfc"),
        "美团" to listOf("美团"),
        "饿了么" to listOf("饿了么"),
        "淘宝" to listOf("淘宝", "天猫"),
        "京东" to listOf("京东"),
        "拼多多" to listOf("拼多多"),
        "盒马" to listOf("盒马"),
        "山姆" to listOf("山姆"),
        "Costco" to listOf("costco"),
        "外卖" to listOf("外卖"),
        "网购" to listOf("网购", "商城", "旗舰店"),
        "出差" to listOf("出差", "差旅", "高铁", "火车票", "机票"),
        "旅游" to listOf("旅游", "景点", "酒店", "民宿"),
        "报销" to listOf("报销"),
        "已退款" to listOf("退款成功", "已退款", "退款到账"),
        "自动扣款" to listOf("自动扣款", "免密支付", "代扣"),
    )

    fun parse(
        rawText: String,
        packageName: String = "",
        title: String? = null,
        customRules: List<CustomCaptureRule> = emptyList(),
        knownTags: List<String> = emptyList(),
        autoTagsEnabled: Boolean = true,
    ): ParsedTransaction {
        val rawCombined = buildCombinedText(rawText, title)
        if (rawCombined.isBlank()) {
            return ParsedTransaction(confidence = CONFIDENCE_NONE)
        }
        val combinedText = SlidingWindowCaptureBus.normalizeSplitAmountText(rawCombined)

        val lines = combinedText
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val matchingRules = customRules.filter { it.enabled && it.matchesPackage(packageName) }
        val type = detectType(combinedText)
        val amountCents = CustomCaptureRule.extractAmountCents(combinedText, matchingRules)
            ?: CaptureEventBus.extractPrimaryAmountCents(combinedText)
        val amount = amountCents?.let { it / 100.0 } ?: 0.0
        val parsedAccount = extractAccountHint(combinedText, lines, packageName)
        val ruleAccount = matchingRules.firstNotNullOfOrNull {
            it.accountHint.trim().ifBlank { null }
        }.orEmpty()
        val transferAccounts = if (type == ParsedTransaction.TYPE_TRANSFER) {
            extractTransferAccounts(combinedText, lines, packageName, parsedAccount.ifBlank { ruleAccount })
        } else {
            null
        }
        val accountHint = transferAccounts?.first?.ifBlank { null }
            ?: parsedAccount.ifBlank { ruleAccount }
        val toAccountHint = transferAccounts?.second.orEmpty()
        val customMerchant = CustomCaptureRule.extractMerchant(combinedText, matchingRules)?.let { extracted ->
            cleanMerchant(extracted).ifBlank { extracted }
        }
        val merchant = if (type == ParsedTransaction.TYPE_TRANSFER) {
            customMerchant ?: buildTransferLabel(combinedText, accountHint, toAccountHint)
        } else {
            customMerchant ?: extractMerchant(combinedText, lines, type)
        }
        val categoryHint = if (type == ParsedTransaction.TYPE_TRANSFER) {
            ParsedTransaction.TRANSFER_CATEGORY
        } else {
            resolveCategoryHint(type, merchant, combinedText)
        }
        val note = merchant.ifBlank { title?.trim().orEmpty().take(20) }
        val tags = extractTags(
            merchant = merchant,
            fullText = combinedText,
            knownTags = knownTags,
            autoTagsEnabled = autoTagsEnabled,
        )

        val confidence = when {
            amountCents == null || amountCents <= 0L -> CONFIDENCE_NONE
            type == ParsedTransaction.TYPE_TRANSFER &&
                accountHint.isNotBlank() &&
                toAccountHint.isNotBlank() -> CONFIDENCE_COMPLETE
            merchant.isNotBlank() && merchant !in GENERIC_MERCHANT_PLACEHOLDERS -> CONFIDENCE_COMPLETE
            else -> CONFIDENCE_PARTIAL
        }

        return ParsedTransaction(
            type = type,
            amount = amount,
            merchant = merchant,
            accountHint = accountHint,
            toAccountHint = toAccountHint,
            categoryHint = categoryHint,
            note = note,
            tags = tags,
            confidence = confidence,
        )
    }

    internal fun detectType(text: String): String {
        if (REFUND_PATTERN.containsMatchIn(text)) {
            return ParsedTransaction.TYPE_INCOME
        }
        if (isInternalTransfer(text)) {
            return ParsedTransaction.TYPE_TRANSFER
        }
        val hasIncome = INCOME_PATTERN.containsMatchIn(text)
        val hasStrongExpense = EXPENSE_STRONG_PATTERN.containsMatchIn(text)
        return if (hasIncome && !hasStrongExpense) {
            ParsedTransaction.TYPE_INCOME
        } else {
            ParsedTransaction.TYPE_EXPENSE
        }
    }

    private fun isInternalTransfer(text: String): Boolean {
        EXPLICIT_TRANSFER_FROM_TO_REGEX.find(text)?.let { match ->
            val from = match.groupValues[1]
            val to = match.groupValues[2]
            if (ACCOUNT_TARGET_HINT_REGEX.containsMatchIn(from) ||
                ACCOUNT_TARGET_HINT_REGEX.containsMatchIn(to)
            ) {
                return true
            }
        }
        if (WALLET_MOVE_REGEX.containsMatchIn(text)) return true
        if (WITHDRAW_TO_REGEX.containsMatchIn(text)) return true
        if (CREDIT_REPAYMENT_REGEX.containsMatchIn(text)) return true
        if (FUND_IN_OUT_REGEX.containsMatchIn(text)) return true
        if (WALLET_TOPUP_REGEX.containsMatchIn(text)) return true
        if (SELF_TRANSFER_REGEX.containsMatchIn(text)) return true
        if ((text.contains("转账") || text.contains("转出") || text.contains("划转")) &&
            SAME_LINE_TO_ACCOUNT_REGEX.containsMatchIn(text)
        ) {
            return true
        }
        return false
    }

    internal fun extractTransferAccounts(
        text: String,
        lines: List<String>,
        packageName: String,
        fallbackFrom: String,
    ): Pair<String, String> {
        var from = ""
        var to = ""

        EXPLICIT_TRANSFER_FROM_TO_REGEX.find(text)?.let { m ->
            from = cleanAccountLabel(m.groupValues[1], packageName)
            to = cleanAccountLabel(m.groupValues[2], packageName)
        }

        if (from.isEmpty() && to.isEmpty()) {
            WALLET_MOVE_REGEX.find(text)?.let { m ->
                from = cleanAccountLabel(m.groupValues[1], packageName)
                to = cleanAccountLabel(m.groupValues[2], packageName)
            }
        }

        if (from.isEmpty() && to.isEmpty()) {
            FUND_IN_OUT_REGEX.find(text)?.let { m ->
                val inFrom = m.groupValues[1]
                val inFund = m.groupValues[2]
                val outFund = m.groupValues[3]
                val outTo = m.groupValues[4]
                if (inFund.isNotEmpty()) {
                    from = cleanAccountLabel(inFrom, packageName).ifEmpty { fallbackFrom }
                    to = cleanAccountLabel(inFund, packageName)
                } else if (outFund.isNotEmpty()) {
                    from = cleanAccountLabel(outFund, packageName)
                    to = cleanAccountLabel(outTo, packageName).ifEmpty {
                        packageDefaultAccount(packageName)
                    }
                }
            }
        }

        if (to.isEmpty()) {
            WITHDRAW_TO_REGEX.find(text)?.let { m ->
                to = cleanAccountLabel(m.groupValues[1], packageName)
            }
        }

        if (to.isEmpty()) {
            CREDIT_REPAYMENT_REGEX.find(text)?.let { m ->
                val target = m.groupValues[1].ifBlank { m.groupValues[2] }
                to = cleanAccountLabel(target, packageName).ifEmpty {
                    when {
                        text.contains("花呗") -> "花呗"
                        text.contains("白条") -> "白条"
                        else -> "信用卡"
                    }
                }
            }
        }

        if (to.isEmpty() && WALLET_TOPUP_REGEX.containsMatchIn(text)) {
            to = when {
                text.contains("零钱") -> "微信"
                text.contains("支付宝") -> "支付宝"
                else -> packageDefaultAccount(packageName)
            }
        }

        if (to.isEmpty()) {
            to = extractLabeledValue(text, lines, SAME_LINE_TO_ACCOUNT_REGEX, LABELED_TO_ACCOUNT_KEYS)
                ?.let { cleanAccountLabel(it, packageName) }
                .orEmpty()
        }

        val pkgDefault = packageDefaultAccount(packageName)
        val candidateFrom = when {
            from.isNotBlank() -> from
            fallbackFrom.isNotBlank() && !fallbackFrom.equals(to, ignoreCase = true) -> fallbackFrom
            pkgDefault.isNotBlank() && !pkgDefault.equals(to, ignoreCase = true) -> pkgDefault
            else -> ""
        }
        val resolvedTo = if (to.equals(candidateFrom, ignoreCase = true)) "" else to
        return candidateFrom to resolvedTo
    }

    private fun packageDefaultAccount(packageName: String): String = when (packageName) {
        "com.tencent.mm" -> "微信"
        "com.eg.android.AlipayGphone" -> "支付宝"
        "com.unionpay" -> "云闪付"
        "com.sankuai.meituan" -> "美团"
        "com.jingdong.app.mall" -> "京东"
        else -> ""
    }

    private fun buildTransferLabel(
        text: String,
        fromAccount: String,
        toAccount: String,
    ): String {
        if (fromAccount.isNotBlank() && toAccount.isNotBlank()) {
            return "$fromAccount → $toAccount"
        }
        return when {
            text.contains("还款") -> "信用卡还款"
            text.contains("提现") -> "余额提现"
            text.contains("充值") -> "账户充值"
            else -> "账户转账"
        }
    }

    internal fun extractTags(
        merchant: String,
        fullText: String,
        knownTags: List<String> = emptyList(),
        autoTagsEnabled: Boolean = true,
    ): List<String> {
        if (!autoTagsEnabled) return emptyList()
        val result = LinkedHashSet<String>()
        val probe = "$merchant\n$fullText".lowercase()

        for (tag in knownTags.sortedByDescending { it.length }) {
            val clean = tag.trim()
            if (clean.length < 2) continue
            if (probe.contains(clean.lowercase())) {
                result.add(clean)
                if (result.size >= 3) return result.toList()
            }
        }

        for ((tagName, keywords) in TAG_KEYWORD_RULES) {
            if (keywords.any { probe.contains(it.lowercase()) }) {
                result.add(tagName)
                if (result.size >= 3) return result.toList()
            }
        }
        return result.toList()
    }

    internal fun extractAccountHint(
        text: String,
        lines: List<String>,
        packageName: String,
    ): String {
        extractLabeledValue(text, lines, SAME_LINE_ACCOUNT_REGEX, LABELED_ACCOUNT_KEYS)?.let { raw ->
            val cleaned = cleanAccountLabel(raw, packageName)
            if (cleaned.isNotEmpty()) return cleaned
        }

        BANK_BRACKET_TAIL_REGEX.find(text)?.let { m ->
            val bank = m.groupValues[1].trim()
            val tail = m.groupValues[2].trim()
            val cardType = m.groupValues[3].trim()
            return buildBankHint(bank, cardType, tail)
        }

        BANK_INLINE_TAIL_REGEX.find(text)?.let { m ->
            val bank = m.groupValues[1].trim()
            val cardType = m.groupValues[2].trim()
            val tail = m.groupValues[3].trim()
            return buildBankHint(bank, cardType, tail)
        }

        TAIL_CARD_REGEX.find(text)?.let { m ->
            val tail = m.groupValues[1].trim()
            val cardType = m.groupValues[2].trim()
            if (cardType.isNotEmpty()) return "$cardType($tail)"
        }

        for (wallet in WALLET_HINTS) {
            if (text.contains(wallet)) {
                return if (wallet == "京东白条") "白条" else wallet
            }
        }

        if (text.contains("微信零钱")) {
            return "微信"
        }

        BANK_BRACKET_ONLY_REGEX.find(text)?.let { return it.groupValues[1].trim() }
        BANK_NAME_ONLY_REGEX.find(text)?.let { return it.groupValues[1].trim() }

        return when (packageName) {
            "com.tencent.mm" -> "微信"
            "com.eg.android.AlipayGphone" -> "支付宝"
            "com.unionpay" -> "云闪付"
            "com.sankuai.meituan" -> "美团"
            "com.jingdong.app.mall" -> "京东"
            else -> when {
                text.contains("信用卡") || text.contains("credit card", ignoreCase = true) -> "信用卡"
                text.contains("储蓄卡") || text.contains("借记卡") || text.contains("银行卡") ||
                    text.contains("debit card", ignoreCase = true) || text.contains("bank card", ignoreCase = true) -> "银行卡"
                text.contains("微信") || text.contains("wechat", ignoreCase = true) -> "微信"
                text.contains("支付宝") || text.contains("alipay", ignoreCase = true) -> "支付宝"
                text.contains("云闪付") || text.contains("unionpay", ignoreCase = true) -> "云闪付"
                else -> ""
            }
        }
    }

    internal fun extractMerchant(
        text: String,
        lines: List<String>,
        type: String,
    ): String {
        if (type == ParsedTransaction.TYPE_INCOME) {
            extractLabeledValue(text, lines, SAME_LINE_INCOME_REGEX, LABELED_INCOME_KEYS)?.let {
                val cleaned = cleanMerchant(it)
                if (cleaned.isNotEmpty()) return cleaned
            }
            INCOME_FROM_TRANSFER_REGEX.find(text)?.let {
                val cleaned = cleanMerchant(it.groupValues[1])
                if (cleaned.isNotEmpty()) return cleaned
            }
            INCOME_RECEIVED_REGEX.find(text)?.let {
                val cleaned = cleanMerchant(it.groupValues[1])
                if (cleaned.isNotEmpty()) return cleaned
            }
            INCOME_REFUND_REGEX.findAll(text).forEach {
                val raw = it.groupValues[1].trim()
                if (!raw.endsWith("已") && !raw.endsWith("订单") && !raw.endsWith("通知")) {
                    val cleaned = cleanMerchant(raw)
                    if (cleaned.isNotEmpty()) return cleaned
                }
            }
            ENGLISH_RECEIVED_FROM_REGEX.find(text)?.let {
                val cleaned = cleanMerchant(it.groupValues[1])
                if (cleaned.isNotEmpty()) return cleaned
            }
        }

        extractLabeledValue(text, lines, SAME_LINE_MERCHANT_REGEX, LABELED_MERCHANT_KEYS)?.let {
            val cleaned = cleanMerchant(it)
            if (cleaned.isNotEmpty()) return cleaned
        }

        val sentencePatterns = listOf(
            SENTENCE_TO_MERCHANT_REGEX,
            SENTENCE_GIVE_MERCHANT_REGEX,
            PAREN_MERCHANT_REGEX,
            AUTO_DEDUCT_COLON_REGEX,
            SENTENCE_AT_MERCHANT_REGEX,
            USED_FOR_REGEX,
            ENGLISH_PAID_TO_REGEX,
        )
        for (pattern in sentencePatterns) {
            for (match in pattern.findAll(text)) {
                val cleaned = cleanMerchant(match.groupValues[1])
                if (cleaned.isNotEmpty()) return cleaned
            }
        }

        return extractPositionalMerchant(lines)
    }

    internal fun resolveCategoryHint(
        type: String,
        merchant: String,
        fullText: String,
    ): String {
        val rules = if (type == ParsedTransaction.TYPE_INCOME) {
            INCOME_CATEGORY_RULES
        } else {
            EXPENSE_CATEGORY_RULES
        }

        val merchantLower = merchant.lowercase()
        if (merchantLower.isNotEmpty()) {
            for ((category, keywords) in rules) {
                if (keywords.any { merchantLower.contains(it.lowercase()) }) {
                    return category
                }
            }
        }

        val textLower = fullText.lowercase()
        for ((category, keywords) in rules) {
            if (keywords.any { textLower.contains(it.lowercase()) }) {
                return category
            }
        }

        return ParsedTransaction.DEFAULT_CATEGORY
    }

    private fun buildCombinedText(rawText: String, title: String?): String {
        val normalizedBody = rawText.replace("\r\n", "\n").trim()
        val normalizedTitle = title?.replace("\r\n", "\n")?.trim().orEmpty()
        if (normalizedTitle.isEmpty()) return normalizedBody
        if (normalizedBody.isEmpty()) return normalizedTitle
        return if (normalizedBody.startsWith(normalizedTitle)) {
            normalizedBody
        } else {
            "$normalizedTitle\n$normalizedBody"
        }
    }

    private fun extractLabeledValue(
        text: String,
        lines: List<String>,
        sameLineRegex: Regex,
        labelKeys: List<String>,
    ): String? {
        sameLineRegex.find(text)?.let { match ->
            val value = match.groupValues[1].trim()
            if (value.isNotEmpty() && !isLabelOnlyLine(value)) {
                return value
            }
        }

        for (index in 0 until lines.size - 1) {
            val line = lines[index].trimEnd(':', '：', ' ')
            if (labelKeys.any { line == it }) {
                val next = lines[index + 1].trim()
                if (next.isNotEmpty() &&
                    !isLabelOnlyLine(next) &&
                    !AMOUNT_LINE_REGEX.matches(next) &&
                    next !in UI_BOILERPLATE_LINES
                ) {
                    return next
                }
            }
        }
        return null
    }

    private fun isLabelOnlyLine(value: String): Boolean {
        val trimmed = value.trim().trimEnd(':', '：')
        return trimmed in LABELED_MERCHANT_KEYS ||
            trimmed in LABELED_INCOME_KEYS ||
            trimmed in LABELED_ACCOUNT_KEYS ||
            trimmed in LABELED_TO_ACCOUNT_KEYS
    }

    private fun extractPositionalMerchant(lines: List<String>): String {
        val candidates = mutableListOf<Pair<Int, String>>()
        for ((index, rawLine) in lines.withIndex()) {
            if (isBoilerplateOrNonMerchantLine(rawLine)) continue
            val cleaned = cleanMerchant(rawLine)
            if (cleaned.isNotEmpty()) {
                candidates.add(index to cleaned)
            }
        }
        if (candidates.isEmpty()) return ""

        val amountLineIndex = lines.indexOfFirst {
            AMOUNT_LINE_REGEX.matches(it) || it.contains('¥') || it.contains('￥')
        }
        if (amountLineIndex >= 0) {
            val nearest = candidates.minByOrNull { kotlin.math.abs(it.first - amountLineIndex) }
            if (nearest != null) return nearest.second
        }
        return candidates.first().second
    }

    private fun isBoilerplateOrNonMerchantLine(line: String): Boolean {
        val trimmed = line.trim()
        if (trimmed.length < 2 || trimmed.length > 35) return true
        if (trimmed in UI_BOILERPLATE_LINES) return true
        if (isLabelOnlyLine(trimmed)) return true
        if (AMOUNT_LINE_REGEX.matches(trimmed)) return true
        if (DATE_TIME_LINE_REGEX.matches(trimmed)) return true
        if (LONG_DIGITS_REGEX.containsMatchIn(trimmed)) return true
        if (DISCOUNT_OR_CARD_LINE_REGEX.containsMatchIn(trimmed)) return true
        if (trimmed.startsWith("¥") || trimmed.startsWith("￥") || trimmed.startsWith("$")) return true
        if (trimmed.startsWith("【") && trimmed.contains("】")) return true
        if (INLINE_MONEY_REGEX.containsMatchIn(trimmed)) return true
        if (SUMMARY_ACTION_REGEX.containsMatchIn(trimmed) &&
            (trimmed.contains("微信") || trimmed.contains("支付宝") || trimmed.contains("云闪付") || trimmed.contains("银联") || trimmed.any { it.isDigit() })
        ) {
            return true
        }
        if (trimmed.contains("****")) return true
        return false
    }

    private fun cleanMerchant(raw: String): String {
        val value = raw.trim()
            .replace(LEADING_DATE_IN_MERCHANT_REGEX, "")
            .trim(' ', '\t', '"', '\'', '“', '”', '‘', '’', ':', '：', ',', '，', '.', '。', ';', '；', '>', '》')
        if (value.isEmpty() || value.length < 2 || value.length > 32) return ""
        if (value in UI_BOILERPLATE_LINES || value in GENERIC_MERCHANT_PLACEHOLDERS) return ""
        if (AMOUNT_LINE_REGEX.matches(value) || DATE_TIME_LINE_REGEX.matches(value)) return ""
        if (LONG_DIGITS_REGEX.containsMatchIn(value)) return ""
        if (DISCOUNT_OR_CARD_LINE_REGEX.containsMatchIn(value) && value.contains("银行")) return ""
        return value
    }

    private fun cleanAccountLabel(raw: String, packageName: String): String {
        val cleaned = raw.trim().trimEnd('>', ' ').replace("(默认)", "").replace("（默认）", "").trim()
        if (cleaned.isEmpty()) return ""
        if (cleaned == "零钱" || cleaned == "微信零钱") return "微信"
        if (cleaned == "支付宝余额" || (cleaned == "账户余额" && packageName == "com.eg.android.AlipayGphone")) return "支付宝"
        if (cleaned == "京东白条") return "白条"
        BANK_INLINE_TAIL_REGEX.find(cleaned)?.let { m ->
            return buildBankHint(m.groupValues[1], m.groupValues[2], m.groupValues[3])
        }
        return cleaned.take(24)
    }

    private fun buildBankHint(bank: String, cardType: String, tail: String): String {
        val normalizedType = if (cardType == "银行卡") "" else cardType
        return if (tail.isNotEmpty()) {
            "$bank$normalizedType($tail)"
        } else {
            "$bank$normalizedType"
        }
    }
}
