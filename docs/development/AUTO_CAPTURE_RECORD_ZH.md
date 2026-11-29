# BeeCount Android 原生自动记账开发与验收记录

- 文档状态：Phase 1 已完成（待确认后进入 Phase 2）
- 适用范围：当前 fork `Luyuan3014/BeeCount` 的 `main` 分支
- 指导规范：[DEV_GUIDE.md](../../DEV_GUIDE.md)
- Phase 0 审计基线：[AUDIT_NOTES.md](../../AUDIT_NOTES.md)

---

## 1. 阶段进度总览

| 阶段 | 内容 | 状态 | 门禁结果 | 记录日期 |
|---|---|---|---|---|
| Phase 0 | 仓库深度审计与工程隔离（`.custom` 包名 / Flutter 3.50 兼容） | 已完成 | Gate 0 通过 | 2026-11-28 |
| Phase 1 | 原生双通道采集层与去重总线 | 已完成 | Gate 1 通过 | 2026-11-28 |
| Phase 2 | 混合语义解析引擎（本地正则 + AI 慢车道） | 待执行 | - | - |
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