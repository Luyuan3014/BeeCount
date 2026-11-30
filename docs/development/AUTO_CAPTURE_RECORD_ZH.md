# BeeCount Android 原生自动记账开发与验收记录

- 文档状态：Phase 5 已完成（Gate 0–5 全阶段含 USB 真机实测通过）
- 适用范围：当前 fork `Luyuan3014/BeeCount` 的 `main` 分支
- 指导规范：[DEV_GUIDE.md](../../DEV_GUIDE.md)
- Phase 0 审计基线：[AUDIT_NOTES.md](../../AUDIT_NOTES.md)

---

## 1. 阶段进度总览

| 阶段 | 内容 | 状态 | 门禁结果 | 记录日期 |
|---|---|---|---|---|
| Phase 0 | 仓库深度审计与工程隔离（`.custom` 包名 / Flutter 3.50 兼容） | 已完成 | Gate 0 通过 | 2026-11-28 |
| Phase 1 | 原生双通道采集层与去重总线 | 已完成 | Gate 1 通过 | 2026-11-28 |
| Phase 2 | 混合语义解析引擎（本地正则 + AI 慢车道） | 已完成 | Gate 2 通过（含真机实测） | 2026-11-28 |
| Phase 3 | 原生极简悬浮窗（`WindowManager` 倒计时卡片） | 已完成 | Gate 3 通过（含真机实测） | 2026-11-29 |
| Phase 4 | 双模安全落库与 Riverpod 状态刷新 | 已完成 | Gate 4 通过（含真机实测） | 2026-11-29 |
| Phase 5 | 设置页权限看板与端到端联调 | 已完成 | Gate 5 通过（含真机实测） | 2026-11-29 |

---

## 2. Phase 0：仓库深度审计与工程隔离（已归档）

### 2.1 完成内容
- 完成 Drift 数据库（`schemaVersion = 37`）、AI 解析管线（`AiExtractionEngine`）与 Riverpod 状态刷新链路审计，结论沉淀于 [AUDIT_NOTES.md](../../AUDIT_NOTES.md)。
- 在 `android/app/build.gradle` 配置 `applicationIdSuffix ".custom"` 与 `appName = "蜜蜂记账 Pro"`，实现与官方版 `com.tntlikely.beecount` 并存隔离。
- 完成本机 Flutter `3.50.1` / Dart `3.14.0` / JDK `21` 构建适配（详见 [FLUTTER_UPGRADE_3.50_ZH.md](FLUTTER_UPGRADE_3.50_ZH.md)）。

### 2.2 Gate 0 实测记录
- `flutter analyze --no-pub lib test`：0 error（7 warning，831 info）。
- `flutter build apk --debug --flavor dev --no-pub`：成功产出 `app-dev-debug.apk`（包名 `com.tntlikely.beecount.custom`，应用名 `蜜蜂记账 Pro`）。
- `flutter build apk --release --flavor prod`：成功产出 `app-prod-release.apk`。

---

## 3. Phase 1：原生双通道采集层与去重总线

### 3.1 新增与修改文件清单

**新增文件（物理隔离在 `autocapture` 与独立资源文件中）**
- `android/app/src/main/kotlin/com/tntlikely/beecount/autocapture/capture/CaptureEventBus.kt`
  - 定义 `CaptureSource`、`RawPaymentEvent` 与 `SlidingWindowCaptureBus` / `CaptureEventBus`。
  - 维护 **15 秒内存滑动窗口**（`DEFAULT_WINDOW_MS = 15_000L`），使用确定性主金额提取 `extractPrimaryAmountCents()`（转换为整数分作为指纹 `amount:<cents>`），过滤同一笔消费在无障碍界面与通知栏之间重复触发。
  - 在可调试构建（`ApplicationInfo.FLAG_DEBUGGABLE`）或显式测试模式下自动开启 Logcat 日志（Tag：`BeeCountAutoCapture`），输出 `[CAPTURE]`、`[DEDUP]`、`[SKIP]` 与生命周期日志。
- `android/app/src/main/kotlin/com/tntlikely/beecount/autocapture/capture/PaymentAccessibilityService.kt`
  - 监听 `com.tencent.mm`、`com.eg.android.AlipayGphone`、`com.unionpay`、`com.sankuai.meituan`、`com.jingdong.app.mall`。
  - 使用 `Handler(Looper.getMainLooper())` 实现 **300ms 防抖**；递归遍历 `rootInActiveWindow`（深度上限 `32`、节点上限 `500`、跳过不可见节点与 `EditText`、`API < 33` 安全回收子节点）。
  - 仅在同时命中支付成功关键词（且排除失败/待支付文案）与有效主金额时向 `CaptureEventBus` 发送事件。
- `android/app/src/main/kotlin/com/tntlikely/beecount/autocapture/capture/PaymentNotificationService.kt`
  - 继承 `NotificationListenerService`，忽略自身包名、常驻通知（`FLAG_ONGOING_EVENT`）与分组摘要（`FLAG_GROUP_SUMMARY`），合并 `EXTRA_TITLE`、`EXTRA_BIG_TEXT`/`EXTRA_TEXT` 与 `EXTRA_SUB_TEXT`。
  - 覆盖微信支付、支付宝、云闪付、美团、京东以及银行/短信动账通知（含免密支付与自动扣款），过滤微信普通好友聊天、验证码、授信额度营销与账单汇总（`账单已出`）。
- `android/app/src/main/res/xml/accessibility_service_config.xml`
  - 配置监听事件类型、目标包名、视图检索能力与描述引用。
- `android/app/src/main/res/values/auto_capture_strings.xml`、`values-zh-rTW/auto_capture_strings.xml`、`values-en/auto_capture_strings.xml`
  - 以独立字符串文件提供简中/繁中/英文服务标签与说明，避免改动上游 `strings.xml`。
- `android/app/src/androidTest/kotlin/com/tntlikely/beecount/autocapture/CaptureLayerTest.kt`
  - 覆盖主金额提取抗干扰、15 秒跨包滑动窗口去重、双通道噪声过滤及测试模式真实 Logcat 输出验证。

**修改既有文件（仅 1 个）**
- `android/app/src/main/AndroidManifest.xml`
  - 新增 `android.permission.SYSTEM_ALERT_WINDOW` 权限声明（供 Phase 3 悬浮窗使用）。
  - 注册 `PaymentAccessibilityService`（`BIND_ACCESSIBILITY_SERVICE`）与 `PaymentNotificationService`（`BIND_NOTIFICATION_LISTENER_SERVICE`）。

### 3.2 Gate 1 验收实测记录
- `flutter analyze --no-pub lib test`：0 error（未新增任何 warning/info）。
- `flutter build apk --debug --flavor dev --no-pub`：编译通过，产出 `build/app/outputs/flutter-apk/app-dev-debug.apk`。
  - 经 `aapt2 dump badging` 与 `aapt2 dump xmltree` 核验：包名 `com.tntlikely.beecount.custom`，应用名 `蜜蜂记账 Pro`，`SYSTEM_ALERT_WINDOW` 与双服务声明正确合并、无冲突。
- `gradlew.bat :app:connectedDevDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.tntlikely.beecount.autocapture.CaptureLayerTest`（Pixel 9 Pro API 36 模拟器）：3/3 用例通过，Logcat 实测输出：
  - `I BeeCountAutoCapture: [CAPTURE] accepted source=ACCESSIBILITY pkg=com.tencent.mm amount=23.45 text="支付成功 麦当劳 ￥23.45"`
  - `I BeeCountAutoCapture: [DEDUP] dropped source=NOTIFICATION pkg=com.tencent.mm amount=23.45 ageMs=0 windowMs=15000`
  - `I BeeCountAutoCapture: [GATE1-TEST] verified capture & dedup pipeline`

### 3.3 边界与注意点
- Windows 本机环境同时存在 `FLUTTER_STORAGE_BASE_URL=https://storage.flutter-io.cn` 与代理时，`storage.flutter-io.cn` 拉取 Flutter Android 引擎依赖可能超时；临时切换为 `https://storage.googleapis.com` 后可正常完成编译与缓存。
- 本阶段未引入任何数据库或业务 UI 改动，等待开发者确认后进入 Phase 2（混合语义解析引擎）。
---

## 4. Phase 2：混合语义解析引擎（已完成）

### 4.1 完成内容
**新增独立文件**
- `android/app/src/main/kotlin/com/tntlikely/beecount/autocapture/parser/ParsedTransaction.kt`
  - 定义标准化解析模型：`type`、`amount`、`merchant`、`accountHint`、`categoryHint`、`note`、`confidence`。
- `android/app/src/main/kotlin/com/tntlikely/beecount/autocapture/parser/RegexTransactionParser.kt`
  - 实现微信支付凭证/通知、支付宝付款页/自动扣款/退款、云闪付及银行动账短信的规则提取与无障碍文本位置商户识别。
  - 内置高频消费关键词到分类词典（餐饮、交通、购物、日用、娱乐、医疗、通讯、住房、服饰、美容、数码、教育、运动、快递）及收入分类（退款、收红包、工资、报销、理财）。
  - 金额与商户均有效提取时设为 `confidence = 0.9f`，缺商户降为 `0.55f`。
- `android/app/src/main/kotlin/com/tntlikely/beecount/autocapture/AutoCaptureManager.kt`
  - 订阅 `CaptureEventBus` 事件流并注册 `com.tntlikely.beecount/auto_capture` `MethodChannel`；当 `confidence < 0.7f` 且 Flutter 引擎存活时调用 `parseRawPaymentText`，内置 3000ms 超时与主线程防死锁兜底，超时自动降级返回本地正则结果。
- `lib/features/auto_capture/auto_capture_channel.dart`
  - 复用 `AIProviderManager.isCapabilityConfigured(AICapabilityType.text)` 与 `aiBookkeeperProvider.extractTextBills(...)` 响应 `parseRawPaymentText`，带 3000ms 超时与异常降级保护。
- `android/app/src/test/kotlin/com/tntlikely/beecount/autocapture/ParserEngineUnitTest.kt`、`android/app/src/androidTest/kotlin/com/tntlikely/beecount/autocapture/ParserEngineTest.kt`、`test/features/auto_capture/auto_capture_channel_test.dart`
  - 覆盖微信/支付宝/云闪付/银行格式解析、AI 兜底与 3000ms 超时降级、以及 Dart 端 `AiBookkeeper` 桥接契约。

**修改既有文件（最小化入口挂载）**
- `android/app/src/main/kotlin/com/tntlikely/beecount/MainActivity.kt`：在 `configureFlutterEngine` / `cleanUpFlutterEngine` 中挂载与解绑 `AutoCaptureManager` 引擎桥接。
- `lib/main.dart`：在 Android 启动入口调用 `AutoCaptureChannel.setup(container)`。
- `android/app/src/main/kotlin/com/tntlikely/beecount/autocapture/capture/PaymentAccessibilityService.kt` 与 `PaymentNotificationService.kt`：连接时改调 `AutoCaptureManager.init(applicationContext)`，确保后台仅服务存活时即已订阅采集总线。

### 4.2 Gate 2 验收实测记录
- `flutter analyze --no-pub lib test`：0 error，新增文件 `lib/features/auto_capture` 与 `test/features/auto_capture` 为 0 issue。
- `flutter test --no-pub test/features/auto_capture/auto_capture_channel_test.dart`：5/5 用例通过。
- `.\gradlew.bat :app:testDevDebugUnitTest`：JVM 单测全部通过（微信/支付宝/云闪付/银行正则 + AI 合并 + 3000ms 超时降级）。
- `flutter build apk --debug --flavor dev --no-pub`：编译通过，产物包名保持 `com.tntlikely.beecount.custom`（`蜜蜂记账 Pro`）。
- 真机实测（设备 `NX741J`，序列号 `324753101270`，Android 16）：
  - `.\gradlew.bat :app:connectedDevDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.package=com.tntlikely.beecount.autocapture`：7/7 用例全部通过（`CaptureLayerTest` 3/3 + `ParserEngineTest` 4/4），0 失败、0 跳过。
  - Logcat（`log.tag.BeeCountAutoCapture=V`）实测捕获：
    - `I BeeCountAutoCapture: [PARSE] fallback=regex reason=engine_not_alive pkg=com.android.mms`
    - `I BeeCountAutoCapture: [PARSE] fallback=regex reason=ai_timeout_3000ms pkg=com.android.mms`
    - `I BeeCountAutoCapture: [PARSE] pkg=com.eg.android.AlipayGphone type=expense amount=56.78 merchant="麦当劳" category="餐饮" account="支付宝" confidence=0.9`
    - `I BeeCountAutoCapture: [GATE2-TEST] verified hybrid parser & timeout fallback`
  - 真机冷启动独立测试包 `com.tntlikely.beecount.custom`（与原版 `com.tntlikely.beecount` 共存），无崩溃日志且正常输出 `[PARSER] AutoCaptureManager initialized` 与 `[PARSER] FlutterEngine bridge attached`。

### 4.3 边界与注意点
- 真机设备开启「USB 安装」后可通过 `adb` / `connectedDevDebugAndroidTest` 正常安装测试包；该机型默认 `log.tag=S` 抑制普通日志，实测 Logcat 需显式执行 `adb shell setprop log.tag.BeeCountAutoCapture V`。
- 真机端尚未在 App UI 中配置在线 LLM Key 进行公网大模型 API 实呼（AI 桥接契约与 3000ms 超时降级已通过 `auto_capture_channel_test.dart`、`ParserEngineTest` 与 `ParserEngineUnitTest` 覆盖）。
- 本阶段未涉及悬浮窗渲染与数据库写入，已于 2026-11-29 经确认进入 Phase 3。

---

## 5. Phase 3：原生极简悬浮窗（`WindowManager` 倒计时卡片）

### 5.1 完成内容
**交互设计稿（本地忽略目录，不提交）**
- `.docs/design/auto_capture_overlay.html`：依据 `lib/styles/tokens.dart` 与 `lib/theme.dart` 蜜蜂金配色制作深/浅色交互原型。

**新增独立文件**
- `android/app/src/main/res/layout/overlay_auto_record.xml`
  - 原生顶部圆角悬浮卡片布局，包含分类徽章、商户名、可点击分类/账户胶囊、等宽数字金额与倒计时提示、横向滚动内嵌选择条、手动模式「丢弃 / 确认记账」操作栏以及底部 3dp 倒计时进度条。
- `android/app/src/main/kotlin/com/tntlikely/beecount/autocapture/overlay/AutoRecordOverlayManager.kt`
  - 绑定 `ApplicationContext` 持有 `WindowManager`，使用 `TYPE_APPLICATION_OVERLAY`（API 26+）与 `fitInsetsTypes = 0` / `layoutInDisplayCutoutMode` 定位在状态栏/刘海安全区下方 `10dp` 处，自动适配系统深浅色模式。
  - 实现 `3.5s`（`3500ms`）匀速倒计时确认；触摸卡片任意位置立即暂停倒计时并切换为手动确认模式。
  - 封装 `SwipeDismissContainer`（同时覆盖无子视图消费 `ACTION_DOWN` 与从胶囊滑动的场景，并以屏幕坐标计算 `VelocityTracker` 甩动速度），支持左右滑动丢弃或未达阈值回弹。
  - 点击分类/账户胶囊就地展开横向芯片条切换值；展示新事件前主动安全移除旧浮窗，杜绝重复叠加与 `WindowLeaked`。
- `android/app/src/test/kotlin/com/tntlikely/beecount/autocapture/OverlayHelperUnitTest.kt`、`android/app/src/androidTest/kotlin/com/tntlikely/beecount/autocapture/OverlayManagerTest.kt`
  - 覆盖金额符号格式化、缓存 JSON 安全解析、选项去重合并、滑动阈值判定、自动确认、触摸暂停、分类/账户切换、短距离回弹、滑动丢弃、深浅色与防叠加，以及授权 `SYSTEM_ALERT_WINDOW` 下的真实 `WindowManager` 挂载与移除。

**修改既有文件（仅既有 `autocapture` 模块与独立多语言资源）**
- `android/app/src/main/kotlin/com/tntlikely/beecount/autocapture/AutoCaptureManager.kt`：接入 `AutoRecordOverlayManager`、订阅采集总线自动弹窗、挂载 `triggerTestOverlay` / `dismissOverlay` / `hasOverlayPermission` `MethodChannel` 方法。
- `android/app/src/main/res/values/auto_capture_strings.xml`、`values-zh-rTW/auto_capture_strings.xml`、`values-en/auto_capture_strings.xml`：补充悬浮窗简中/繁中/英文文案。

### 5.2 Gate 3 验收实测记录
- `flutter analyze --no-pub lib test`：0 error（838 issues，均为既有 warning/info）；`lib/features/auto_capture` 与 `test/features/auto_capture` 为 0 issue。
- `flutter test --no-pub test/features/auto_capture/auto_capture_channel_test.dart`：5/5 用例通过。
- `.\gradlew.bat --offline --no-daemon :app:testDevDebugUnitTest`：JVM 单测全部通过（`OverlayHelperUnitTest` 5/5 + `ParserEngineUnitTest` 2/2）。
- `flutter build apk --debug --flavor dev --no-pub`：编译成功，产出 `build/app/outputs/flutter-apk/app-dev-debug.apk`（包名 `com.tntlikely.beecount.custom`）。
- Android 模拟器实测（`Pixel_9_Pro`，Android 16，已授权 `SYSTEM_ALERT_WINDOW`）：
  - `adb -s emulator-5554 shell am instrument -w -r -e package com.tntlikely.beecount.autocapture com.tntlikely.beecount.custom.test/androidx.test.runner.AndroidJUnitRunner`：**14/14 用例全部通过**（`CaptureLayerTest` 3/3 + `OverlayManagerTest` 7/7 + `ParserEngineTest` 4/4），0 失败、0 跳过。
  - Logcat（`BeeCountAutoCapture:V`）实测捕获真实 `WindowManager` 弹窗、`touch_card`/`tap_category` 暂停、分类/账户修改、`swipe_dismiss` 及 `manager_dismiss` 全流程日志。

### 5.3 USB 真机实测补充（`NX741J`）
- 设备：`NX741J`（序列号 `324753101270`，Android 16，USB 调试连接），已通过 `appops set com.tntlikely.beecount.custom SYSTEM_ALERT_WINDOW allow` 授权悬浮窗权限并设置 `log.tag.BeeCountAutoCapture=V`。
- 安装与运行：`.\gradlew.bat --no-daemon :app:installDevDebug :app:installDevDebugAndroidTest` 编译安装独立隔离包 `com.tntlikely.beecount.custom` 与测试包 `com.tntlikely.beecount.custom.test`（与原版 `com.tntlikely.beecount` 共存），执行 `adb -s 324753101270 shell am instrument -w -r -e package com.tntlikely.beecount.autocapture com.tntlikely.beecount.custom.test/androidx.test.runner.AndroidJUnitRunner`：**14/14 用例全部通过**（`CaptureLayerTest` 3/3 + `OverlayManagerTest` 7/7 + `ParserEngineTest` 4/4），0 失败、0 跳过。
- 真机 Logcat 与冷启动：`BeeCountAutoCapture` 捕获到真实 `WindowManager` 弹窗（`[OVERLAY] shown`）、触摸暂停（`touch_card`/`tap_category`）、分类/账户切换、自动/手动确认、滑动/主动移除（`swipe_dismiss`/`manager_dismiss`）及总线触发弹窗日志；冷启动 `com.tntlikely.beecount.custom/.MainActivity` 无崩溃并输出 `AutoCaptureManager initialized` 与 `FlutterEngine bridge attached`。
- 此前无线调试配对端口 `40739` 受阻问题已通过本次 USB 真机实测闭环；首次全包执行曾出现一次在 `ParserEngineTest` 处无响应超时，复跑 `ParserEngineTest` 单独用例（3.454s）及全包 14/14（8.6s）均稳定通过。

---

## 6. Phase 4：双模安全落库与 Riverpod 状态刷新

### 6.1 完成内容
**新增独立文件**
- `android/app/src/main/kotlin/com/tntlikely/beecount/autocapture/storage/NativeSqliteFallbackWriter.kt`
  - 当 Flutter 引擎未存活时，直接通过 `SQLiteDatabase.OPEN_READWRITE` 读写 `app_flutter/beecount.sqlite`（严格遵循 `schemaVersion = 37`，绝不自动新建空库，配置 `PRAGMA busy_timeout = 3000`）。
  - 兼容读取 `FlutterSharedPreferences` 中 `flutter.current_ledger_id`（`Long`/`Int` 安全读取）、`flutter.account_feature_enabled`、`flutter.default_expense_account_id` / `flutter.default_income_account_id`。
  - 严格按 `CategoryHierarchy.getUsableCategories` 筛选叶子分类并按名称/关键词/兜底匹配；按精确名称、银行卡尾号 `card_last_four`、模糊匹配、别名映射及默认账户解析资金账户，补齐 `sync_id`（UUID）、`currency_code`、`native_amount`（支持 `exchange_rate_overrides` / `exchange_rates` 折算）、Unix 秒级 `happened_at` 及 `exclude_from_stats/budget = 0`。
  - 实现落库层 **10 秒二次防重**（同 `ledger_id`、`type`、`amount`、`note`），并在启用云同步追踪（`tracks_cloud_changes`）时同步写入 `local_changes`，写成功后原子提交 `flutter.has_pending_native_writes = true`。
- `lib/features/auto_capture/auto_capture_repository.dart`
  - 封装前台 `commitTransaction`（校验、10 秒防重、叶子分类与账户/尾号匹配、`repo.addTransaction` 写入、`TxAuthorService.markCreatedC` 标记、刷新 `countsForLedgerProvider` / `statsRefreshProvider` / `budgetRefreshProvider` / `calendarRefreshProvider` / `PostProcessor.syncC`）。
  - 封装 `consumePendingNativeWritesIfNeeded`（`prefs.reload()` 核验并重置 `has_pending_native_writes`、显式调用 `db.notifyUpdates({TableUpdate.onTable(db.transactions, kind: UpdateKind.insert)})` 唤醒首页实时流并全量刷新 Riverpod 账本统计与缓存）。
  - 封装 `buildMetadataSnapshot`，导出当前账本可用叶子分类、非隐藏账户列表及云同步状态。
- `android/app/src/test/kotlin/com/tntlikely/beecount/autocapture/StorageHelperUnitTest.kt`、`android/app/src/androidTest/kotlin/com/tntlikely/beecount/autocapture/DualModePersistenceTest.kt`
  - 覆盖账户尾号/别名匹配、前台通道成功与失败/超时降级调度、`schemaVersion = 37` 真机 SQLite 写入、10 秒防重、缺库保护、`local_changes` 写入及 `getMetadataSnapshot` 缓存同步。

**修改既有文件（仅既有入口与 `autocapture` 模块）**
- `android/app/src/main/kotlin/com/tntlikely/beecount/autocapture/AutoCaptureManager.kt`：悬浮窗确认回调默认在后台工作线程执行双模落库调度（`commitAutoTransaction` 通道优先，未挂载/异常/超时自动降级 `NativeSqliteFallbackWriter`），并处理 Dart 推送的 `getMetadataSnapshot`。
- `lib/features/auto_capture/auto_capture_channel.dart`：新增 `commitAutoTransaction` 与 `getMetadataSnapshot` 通道处理器，提供 `onAppForeground()` / `syncMetadataOnPause()` 生命周期同步及桌面小组件刷新钩子。
- `lib/app.dart`：在 `BeeApp.initState` 首帧后、`AppLifecycleState.resumed` 与 `AppLifecycleState.paused` 接入前台脏标记消化、Riverpod/小组件刷新及分类/账户快照同步。
- `test/features/auto_capture/auto_capture_channel_test.dart`：新增前台落库、10 秒防重、Riverpod 统计刷新与后台脏标记恢复流刷新用例。
- `android/app/src/androidTest/kotlin/com/tntlikely/beecount/autocapture/OverlayManagerTest.kt`、`ParserEngineTest.kt`：补充测试夹具偏好与悬浮窗状态隔离，避免测试间相互污染。

### 6.2 Gate 4 验收实测记录
- `flutter analyze --no-pub lib/features/auto_capture test/features/auto_capture`：**0 issues**；`flutter analyze --no-pub lib test`：**0 error**（838 条既有 warning/info）。
- `flutter test --no-pub test/features/auto_capture/auto_capture_channel_test.dart`：**7/7 用例通过**。
- `.\gradlew.bat --offline --no-daemon --console=plain :app:testDevDebugUnitTest`（JDK 21）：**9/9 JVM 单测全部通过**（`OverlayHelperUnitTest` 5/5 + `ParserEngineUnitTest` 2/2 + `StorageHelperUnitTest` 2/2）。
- `flutter build apk --debug --flavor dev --no-pub`：编译成功，产出 `build/app/outputs/flutter-apk/app-dev-debug.apk`（`aapt2` 核验包名 `com.tntlikely.beecount.custom`，应用名 `蜜蜂记账 Pro`）。
- USB 真机实测（`NX741J`，序列号 `324753101270`，Android 16）：
  - `adb -s 324753101270 shell am instrument -w -r -e package com.tntlikely.beecount.autocapture com.tntlikely.beecount.custom.test/androidx.test.runner.AndroidJUnitRunner`：**18/18 用例全部通过**（`CaptureLayerTest` 3/3 + `DualModePersistenceTest` 4/4 + `OverlayManagerTest` 7/7 + `ParserEngineTest` 4/4），0 失败、0 跳过。
  - 真机实机验证 `com.tntlikely.beecount.custom`：冷启动、按 Home 进后台（`paused`）及回到前台（`resumed`）均实时触发 `[PERSIST] metadata_synced expense=101 income=40 accounts=0 tracksCloud=false committed=true` 并持久化到 `beecount_auto_capture_prefs.xml`。
  - 真机离线 SQLite 脏标记恢复实测：在保留隔离包私有备份前提下向真机 `beecount.sqlite` 写入一笔原生直写格式交易（`瑞幸咖啡 ¥18.50`）并置位 `flutter.has_pending_native_writes=true`，冷启动后确认脏标记自动重置为 `false`、`uiautomator` 实测首页已渲染 `"瑞幸咖啡"` 与 `"18.50"`，测试完毕已完整还原设备私有备份。
---

## 7. Phase 5：设置页权限看板与端到端联调

### 7.1 完成内容
**交互设计稿（本地忽略目录，不提交）**
- `.docs/design/auto_capture_settings.html`：依据 `lib/styles/tokens.dart` 与 `beecount_ui` 卡片样式制作深/浅色、320px 窄屏交互原型。

**新增独立文件**
- `android/app/src/main/kotlin/com/tntlikely/beecount/autocapture/AutoCaptureSettings.kt`
  - 实现四项权限实时检测（无障碍服务、通知读取权、悬浮窗权限、忽略电池优化）及系统设置页一键跳转（含 Android 13+ 应用信息页 `app_info` 与已豁免电池优化时的管理页回退）。
  - 管理 `beecount_auto_capture_prefs` 功能配置持久化（总开关 `master_enabled`、3.5 秒自动确认 `auto_confirm_enabled`、6 项监控应用与银行/短信动账来源 `monitored_packages_json`），复用 `OverlayPresentationHelper.parseCachedListOrNull` 解析与内存缓存，兼容纯 JVM 单测与 `.custom` 应用后缀。
- `lib/features/auto_capture/auto_capture_settings_page.dart`
  - 复用 `V4PageScaffold`、`BeePageHeader`、`BeePageBody`、`BeeSurface`、`BeeSectionLabel`、`BeeMenuRow`、`BeeStatusPill`、`BeeToggleRow`、`BeeCheckTile`、`BeeButton` 构建自动记账设置看板。
  - 在 Android 13+（`sdkInt >= 33`）顶部展示受限制设置提示卡与「打开应用信息」快捷按钮；监听 `AppLifecycleState.resumed` 在系统设置返回后自动刷新四项权限状态徽章；提供「模拟测试悬浮窗」按钮，校验悬浮窗权限后触发完整闭环并按自动/手动模式给出 Toast 提示。
- `android/app/src/test/kotlin/com/tntlikely/beecount/autocapture/SettingsHelperUnitTest.kt`、`android/app/src/androidTest/kotlin/com/tntlikely/beecount/autocapture/SettingsAndEndToEndTest.kt`、`test/features/auto_capture/auto_capture_settings_page_test.dart`
  - 覆盖设置解析/权限门控/组件名匹配 JVM 单测、真机偏好与端到端 `parse -> overlay -> persist` instrumented 用例，以及三语（简中/繁中/英文）+ 320px 深色 1.4x 缩放 Widget 回归测试。

**修改既有文件（仅 `autocapture` 模块、l10n 与轻量设置入口）**
- `android/app/src/main/kotlin/com/tntlikely/beecount/autocapture/AutoCaptureManager.kt`：挂载 `checkPermissions`、`openPermissionSetting`、`getSettings`、`updateSettings` MethodChannel 方法，支持 `simulatePipeline` 端到端解析并弹出悬浮窗，总线与模拟链路实时同步 `master_enabled` 与 `auto_confirm_enabled`。
- `android/app/src/main/kotlin/com/tntlikely/beecount/autocapture/capture/PaymentAccessibilityService.kt`、`PaymentNotificationService.kt`：接入 `AutoCaptureSettings.isCaptureAllowed` 按总开关与勾选来源实时过滤采集事件。
- `android/app/src/main/kotlin/com/tntlikely/beecount/autocapture/overlay/AutoRecordOverlayManager.kt`：抽出 `OverlayPresentationHelper.parseCachedListOrNull` 供配置解析共用。
- `lib/features/auto_capture/auto_capture_channel.dart`、`test/features/auto_capture/auto_capture_channel_test.dart`：封装权限检测、跳转设置、配置同步与模拟测试 Dart 通道方法及契约测试。
- `lib/pages/settings/smart_billing/bindings/smart_billing_entries.dart`：在 Android 端「智能记账」页挂载「自动记账（原生增强）」轻量入口。
- `lib/l10n/app_en.arb`、`app_zh.arb`、`app_zh_TW.arb` 及 `app_localizations*.dart`：补充设置页三语文案（通过 `flutter gen-l10n` 生成，二次执行无 diff）。

### 7.2 Gate 5 验收实测记录
- `flutter analyze --no-pub lib/features/auto_capture test/features/auto_capture lib/pages/settings/smart_billing/bindings/smart_billing_entries.dart`：**0 error、0 warning**（仅 3 条 Flutter 3.50 `material.dart` 弃用 info）；`flutter analyze --no-pub lib test`：**0 error**（840 条既有 warning/info）。
- `flutter test --no-pub test/features/auto_capture/ test/widgets/v4_smart_billing_page_test.dart test/widgets/v4_smart_billing_geometry_test.dart test/widgets/v4_smart_billing_gallery_test.dart test/pages/settings/smart_billing_attachment_settings_test.dart`：**24/24 用例通过**；`flutter test --no-pub test/widgets/v4_mine_page_test.dart`：**14/14 用例通过**。
- `.\gradlew.bat --offline --no-daemon --console=plain :app:testDevDebugUnitTest -Ptarget-platform=android-arm64`（JDK 21）：**12/12 JVM 单测通过**（`OverlayHelperUnitTest` 5 + `ParserEngineUnitTest` 2 + `StorageHelperUnitTest` 2 + `SettingsHelperUnitTest` 3）。
- `flutter build apk --debug --flavor dev --no-pub` 与 `flutter build apk --release --flavor prod --no-pub`：均构建成功（`app-prod-release.apk` 54.0 MB，`aapt2` 核验包名 `com.tntlikely.beecount.custom`，应用名 `蜜蜂记账 Pro`，`targetSdkVersion: 36`）。
- USB 真机实测（`NX741J`，序列号 `324753101270`，Android 16）：
  - `adb -s 324753101270 shell am instrument -w -r -e package com.tntlikely.beecount.autocapture com.tntlikely.beecount.custom.test/androidx.test.runner.AndroidJUnitRunner`：**21/21 用例全部通过**（`CaptureLayerTest` 3 + `DualModePersistenceTest` 4 + `OverlayManagerTest` 7 + `ParserEngineTest` 4 + `SettingsAndEndToEndTest` 3），0 失败、0 跳过。
  - 真机交互端到端走通：打开 `蜜蜂记账 Pro` → `我的` → `智能记账` → `自动记账（原生增强）`，验证四项权限状态实时显示（`悬浮窗权限：已开启`），点击「打开应用信息」成功拉起系统 `InstalledAppDetails` 并返回刷新；点击「模拟测试悬浮窗」后 Logcat 实测完整记录 `[PARSE]`（`瑞幸咖啡 18.5`）→ `[OVERLAY] shown` → 3.5 秒后 `[OVERLAY] confirmed mode=auto` → `[PERSIST] mode=flutter_channel`，切回「明细」首页实时渲染 `早餐 (瑞幸咖啡) -18.50`（`1笔`、`本月支出 ¥ 18.50`），测试完毕已通过私有备份完整还原设备数据。

---

## 8. 7.1 阶段：采集来源扩展与平台覆盖边界（含真机实测与截图）

### 8.1 实测环境与隔离核验
- **实测设备**：`NX741J`（USB 序列号 `324753101270`，Android 16，分辨率 `1216x2688`）。
- **包名隔离**：主包 `com.tntlikely.beecount.custom`（应用名 `蜜蜂记账 Pro`），仪器测试包 `com.tntlikely.beecount.custom.test`；正式包 `com.tntlikely.beecount` 全程未触碰。
- **备份与还原**：安装与真机测试前通过 `run-as com.tntlikely.beecount.custom` 对 `app_flutter/beecount.sqlite`（`278528` 字节）、`shared_prefs/` 与 `files/home_widget/` 制作会话外私有归档；测试结束后已收回临时 `RECEIVE_SMS` 权限并将设备数据精确还原至测试前状态（仅 App 独立本地验收，不涉及 Cloud 与双向同步）。

### 8.2 实测结果摘要
- **Android JVM 单元测试**（`.\gradlew.bat testDevDebugUnitTest --tests "com.tntlikely.beecount.autocapture.*"`）：**17/17 通过**（含 `CaptureRuleAndSmsUnitTest` 5 项新用例，0 失败 0 跳过）。
- **Android 真机仪器测试**（`adb -s 324753101270 shell am instrument -w -r -e package com.tntlikely.beecount.autocapture com.tntlikely.beecount.custom.test/androidx.test.runner.AndroidJUnitRunner`）：**21/21 用例全部通过**，耗时 `4.929s`。
- **Flutter 分析与测试**：`flutter analyze --no-pub --no-fatal-infos --no-fatal-warnings lib test` 0 error；`flutter test --no-pub test/features/auto_capture test/widgets/v4_smart_billing_page_test.dart test/widgets/v4_smart_billing_geometry_test.dart test/widgets/v4_smart_billing_gallery_test.dart` **26/26 通过**。
- **真机交互链路实测**：
  1. 「智能记账」页正确展示「自动记账（原生增强）」入口；设置页展示 5 项权限状态（含「银行短信广播（可选）」）。
  2. 点击「银行短信广播（可选）」成功弹出系统运行时权限弹窗（仅申请 `receive SMS`，不申请收件箱读取），授权后页面实时刷新为「已授权」。
  3. 滚动展示 7 项监控来源（含「银行短信广播」）与「自定义采集规则」区块；点击「添加采集规则」→ 选用「拼多多」快捷预设（`com.xunmeng.pinduoduo`、双通道、关键词与金额正则）→ 保存后规则实时渲染并落盘至 `beecount_auto_capture_prefs.xml`（`custom_capture_rules_json`）。
  4. 点击「模拟测试悬浮窗」后真机顶部弹出 `瑞幸咖啡 -¥18.50` 悬浮窗并完成 3.5 秒自动入账，Logcat 实测记录 `[PARSE]` → `[OVERLAY] shown` → `[OVERLAY] confirmed mode=auto` → `[PERSIST] mode=flutter_channel`。

### 8.3 关键页面真机截图留档
| 场景 | 截图文件 |
|---|---|
| 智能记账入口页 | [01_smart_billing_entry.png](screenshots/auto_capture_7_1/01_smart_billing_entry.png) |
| 自动记账 5 项权限状态页（含可选短信广播） | [02_auto_capture_permissions.png](screenshots/auto_capture_7_1/02_auto_capture_permissions.png) |
| 7 项来源、自定义采集规则空态与模拟测试按钮 | [03_auto_capture_sources_and_rules.png](screenshots/auto_capture_7_1/03_auto_capture_sources_and_rules.png) |
| 添加采集规则弹窗（拼多多预设已填充） | [04_custom_rule_dialog.png](screenshots/auto_capture_7_1/04_custom_rule_dialog.png) |
| 规则保存后的自定义采集规则列表 | [05_custom_rule_saved.png](screenshots/auto_capture_7_1/05_custom_rule_saved.png) |
| 真机顶部模拟消费悬浮窗实况（瑞幸咖啡 `-¥18.50`） | [06_simulated_overlay.png](screenshots/auto_capture_7_1/06_simulated_overlay.png) |

---

## 9. 7.2 阶段：悬浮窗全交互、转账、标签与跳转完整记账页（含真机实测与截图）

### 9.1 核心改造与模块协同
- **数据模型与解析层（Android 原生）**：`ParsedTransaction` 与 `RegexTransactionParser` 新增 `TYPE_TRANSFER`、`TRANSFER_CATEGORY`、`toAccountHint` 与 `tags`，补充转账/还款/提现/充值词典与出/入账户提取，并受 `smartBillingAutoTags`（`auto_tags_enabled`）与已同步 `knownTags` 控制。
- **悬浮窗全交互（`AutoRecordOverlayManager` / `overlay_auto_record.xml` / 多语言文案）**：
  - 顶部类型胶囊支持 `支出 / 收入 / 转账` 即时切换，切至 `transfer` 后隐藏分类、并排展示转出（`From:...`）/ 转入（`To:...`）账户且采用 `⇄` 徽标与无符号金额显示。
  - 新增标签多选芯片条（点击 `#标签` 打开后保持展开直至点击「完成」）。
  - 点击金额、商户或「编辑」展开内联输入面板，动态清除/恢复 `FLAG_NOT_FOCUSABLE` 拉起输入法，拒绝 `<= 0` 非法金额，应用后即时重绑金额与备注。
  - 新增「完整记账」动作，在不触发自动/手动确认入账的前提下关闭浮窗并发起定向 `beecount://new?...` 深链直达预填完整记账页。
- **双模落库与深链预填（Flutter + SQLite Fallback）**：
  - `AutoCaptureRepository`、`AutoCaptureChannel`、`NativeSqliteFallbackWriter`、`AppLinkService`、`pendingNewTransactionParamsProvider`、`main.dart` 与 `app.dart` 支持转账（带跨币种账户匹配守卫）、标签写入/重算刷新（含 `ledger_id = 0` 的云同步 `local_changes` 追踪）以及冷/热启动预填进入 `TransactionEditorPage`。

### 9.2 真机隔离实测与自动化验证摘要
- **实测设备与隔离**：`NX741J`（序列号 `324753101270`，Android 16 / SDK 36，分辨率 `1216x2688`），仅安装并测试隔离包 `com.tntlikely.beecount.custom` 与测试包 `com.tntlikely.beecount.custom.test`；实测前完成私有数据库与偏好备份，结束后完整恢复 `beecount.sqlite`（`278528` 字节）与 `shared_prefs` 至测试前基线，正式包 `com.tntlikely.beecount` 全程未触碰。
- **Android JVM 单元测试**（`.\gradlew.bat --offline --no-daemon :app:testDevDebugUnitTest --rerun-tasks --tests "com.tntlikely.beecount.autocapture.*"`）：**18/18 通过**（`CaptureRuleAndSmsUnitTest` 5 + `OverlayHelperUnitTest` 5 + `ParserEngineUnitTest` 3 + `SettingsHelperUnitTest` 3 + `StorageHelperUnitTest` 2，0 失败 0 跳过）。
- **Android 真机仪器测试**（`adb -s 324753101270 shell am instrument -w -e package com.tntlikely.beecount.autocapture com.tntlikely.beecount.custom.test/androidx.test.runner.AndroidJUnitRunner`）：**24/24 用例全部通过**，耗时 `5.285s`（`CaptureLayerTest` 3 + `DualModePersistenceTest` 5 + `OverlayManagerTest` 9 + `ParserEngineTest` 4 + `SettingsAndEndToEndTest` 3）。
- **Flutter 静态分析与单元测试**：
  - `flutter analyze --no-pub --no-fatal-infos --no-fatal-warnings lib test`：0 error（`lib/features/auto_capture`、`test/features/auto_capture`、`lib/services/platform/app_link_service.dart` 0 error / 0 warning）。
  - `flutter test --no-pub --reporter compact test/features/auto_capture test/widget/widget_spec_test.dart test/widgets/v4_transfer_flow_test.dart test/widgets/v4_transfer_inline_test.dart test/widgets/v4_smart_billing_page_test.dart test/widgets/v4_smart_billing_geometry_test.dart test/widgets/v4_smart_billing_gallery_test.dart`：**73/73 通过**。
- **真机端到端手势与深链实测链路**：
  1. 触发「模拟测试悬浮窗」展示 3.5 秒自动确认卡片并自动关联 `#瑞幸` 标签；Logcat 捕获 `[PARSE]` → `[OVERLAY] shown` → `[OVERLAY] confirmed mode=auto` → `[PERSIST] mode=flutter_channel`。
  2. 点击类型胶囊暂停倒计时并切换为 `Transfer`，分别将转出账户与转入账户切换为真实账户 `A` → `WeChat`；水平滑动芯片条打开多选标签并叠加 `#日常`（`tags=[瑞幸, 日常]`）。
  3. 点击「Edit」在真实系统输入法焦点下校验非法金额 `0` 报错（`Enter a valid amount > 0`），修改金额为 `6680` 与备注后「Apply」生效。
  4. 点击「Full Edit」通过 `beecount://new?type=transfer&amount=6680.00&...` 热跳直达 `TransactionEditorPage`（转账页签、账户、金额、备注与双标签完整预填），保存后首页明细实时展示 `A → WeChat 6,680.00` 且不影响本月支出统计。
  5. 额外验证了「悬浮窗内直接切换转账并点击 Save 立即入账」、「右滑手势丢弃（`swipe_dismiss`）」、「深色模式悬浮窗（`dark=true`）」与「强杀进程后的冷启动 `beecount://new?type=transfer...` 深链直达编辑页」。

### 9.3 7.2 阶段真机截图留档
| 场景 | 截图文件 |
|---|---|
| 模拟测试悬浮窗初始倒计时（自动关联 `#瑞幸`） | [01_overlay_initial.png](screenshots/auto_capture_7_2/01_overlay_initial.png) |
| 点击类型胶囊暂停并展开收支/转账切换与操作栏 | [02_overlay_type_picker.png](screenshots/auto_capture_7_2/02_overlay_type_picker.png) |
| 切换为转账模式并绑定转出/转入账户（`A` → `WeChat`） | [03_overlay_transfer_accounts.png](screenshots/auto_capture_7_2/03_overlay_transfer_accounts.png) |
| 多选标签芯片条（叠加 `#瑞幸` 与 `#日常`） | [04_overlay_tag_picker.png](screenshots/auto_capture_7_2/04_overlay_tag_picker.png) |
| 内联编辑焦点拉起输入法与非法金额 `0` 校验提示 | [05_overlay_inline_edit_validation.png](screenshots/auto_capture_7_2/05_overlay_inline_edit_validation.png) |
| 应用内联金额与备注修改后的转账悬浮窗状态 | [06_overlay_edited_transfer.png](screenshots/auto_capture_7_2/06_overlay_edited_transfer.png) |
| 「Full Edit」深链直达完整记账页并预填全部转账字段 | [07_full_editor_prefilled.png](screenshots/auto_capture_7_2/07_full_editor_prefilled.png) |
| 深色模式悬浮窗卡片渲染（`dark=true`） | [08_overlay_dark_mode.png](screenshots/auto_capture_7_2/08_overlay_dark_mode.png) |
| 入账后首页明细实况（转账与自动关联标签） | [09_home_after_transfer.png](screenshots/auto_capture_7_2/09_home_after_transfer.png) |
