# BeeCount Android 原生自动记账开发与验收记录

- 文档状态：Phase 2 已完成（待确认后进入 Phase 3）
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
| Phase 3 | 原生极简悬浮窗（`WindowManager` 倒计时卡片） | 待执行 | - | - |
| Phase 4 | 双模安全落库与 Riverpod 状态刷新 | 待执行 | - | - |
| Phase 5 | 设置页权限看板与端到端联调 | 待执行 | - | - |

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
- 本阶段未涉及悬浮窗渲染与数据库写入，等待开发者确认后进入 Phase 3（原生极简悬浮窗）。