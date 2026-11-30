# BeeCount Android 原生无障碍自动记账开发指导书 (DEV_GUIDE.md)

> 本机构建统一使用 `.\scripts\dev-build.ps1`（默认 arm64 单 ABI），构建环境与提速说明见 [BUILD_PERFORMANCE_ZH.md](docs/development/BUILD_PERFORMANCE_ZH.md)。

## 1. 项目定位与核心目标

本项目基于开源跨平台记账应用 `TNT-Likely/BeeCount` 进行本地化增量开发。
**核心目标**：在**完全保留原版 Flutter 精致 UI 与本地 Drift (SQLite) 账务体系**的前提下，为 Android 端补齐**零服务器、免 Root 的全自动记账闭环**——通过原生无障碍服务与通知栏监听实时捕获消费信息，经本地正则与现有大模型接口结构化解析后，弹出原生极简悬浮窗进行倒计时自动确认并安全落库。

---

## 2. Agent 开发红线（最高优先级约束）

在编写任何代码前，AI 编程助手必须严格遵守以下五条架构红线，严禁擅自偏离：

1. **零数据库破坏原则**：严禁修改 `BeeCount` 现有的 Drift 数据库表结构（不增删字段、不修改主外键关系、不触发数据库 Schema 版本升级），确保随时可无损导入/导出官方备份数据。
2. **代码物理隔离原则**：
   - 所有新增 Android 原生代码必须集中放在独立子包：`android/app/src/main/kotlin/com/tntlikely/beecount/autocapture/`。
   - 所有新增 Dart 胶水代码与设置页面必须集中放在：`lib/features/auto_capture/`。
   - 对原仓库已有文件的修改（如 `MainActivity.kt`、`AndroidManifest.xml`、设置页路由入口）必须控制在最小范围，方便日后 `git merge upstream/main` 同步上游 UI 更新。
3. **分阶段门禁开发（Phased Gating）**：严格按照第 5 节的 `Phase 0` 至 `Phase 5` 顺序推进。**每次只允许执行一个 Phase**；每个阶段代码编写完成后，必须自行运行 `flutter analyze` 和 `.\scripts\dev-build.ps1` 验证编译零报错，并输出阶段总结后停止，等待开发者确认再进入下一阶段。
4. **生命周期与防泄漏底线**：原生悬浮窗必须绑定 `ApplicationContext` 持有 `WindowManager`，关闭时必须做视图挂载状态检查并安全移除；无障碍节点树遍历必须做严格判空，防止异常退出导致服务崩溃。
5. **不硬编码猜测 Schema**：任何涉及数据库字段名、时间戳精度（秒级/毫秒级）、金额存储格式（浮点数/整数分）的逻辑，必须严格以 `Phase 0` 审计出的实际源码为准。

---

## 3. 端到端系统架构与数据流

```text
+-----------------------------------------------------------------------+
|                        Android 系统底层数据源                           |
|  [支付成功界面 (微信/支付宝/云闪付/美团)]    [系统通知栏 (免密/自动续费)]   |
+-------------------+-----------------------------------+---------------+
                    | (AccessibilityEvent)              | (StatusBarNotification)
                    v                                   v
+-----------------------------------------------------------------------+
|  层 1：原生双通道采集层 (Kotlin - autocapture/capture)                 |
|  - PaymentAccessibilityService (300ms防抖 + 递归提取可见文本快照)      |
|  - PaymentNotificationService  (过滤动账通知标题与正文)                 |
|  - CaptureEventBus             (15秒滑动窗口去重，同金额指纹防双记)      |
+-----------------------------------+-----------------------------------+
                                    | RawPaymentEvent
                                    v
+-----------------------------------------------------------------------+
|  层 2：混合语义解析层 (Kotlin + Dart Bridge - autocapture/parser)      |
|  1. 本地快车道：RegexTransactionParser (<50ms 正则提取金额/商户/账户)   |
|  2. AI 慢车道：置信度 < 0.7 且引擎存活时，通过 MethodChannel 调用       |
|     BeeCount 现有 LLM 服务返回结构化 JSON（超时 3s 自动降级）            |
+-----------------------------------+-----------------------------------+
                                    | ParsedTransaction
                                    v
+-----------------------------------------------------------------------+
|  层 3：原生交互悬浮窗 (Kotlin WindowManager - autocapture/overlay)     |
|  - 顶部浮现极简卡片：[分类图标] 商户名 | 金额 | 账户                    |
|  - 支持点击快捷切换分类/账户、左右滑动快捷确认记账（丢弃走按钮）         |
|  - 3.5秒自动确认倒计时进度条（用户触摸卡片立即暂停倒计时转为手动确认）    |
+-----------------------------------+-----------------------------------+
                                    | 确认入账 (Commit)
                    +---------------+---------------+
                    | (Flutter引擎存活)             | (App已被后台清理)
                    v                               v
+-----------------------------------+   +-------------------------------+
|  层 4A：前台通道落库 (Dart)        |   |  层 4B：原生 SQLite 直写兜底   |
|  - MethodChannel -> Drift DAO     |   |  - NativeSqliteFallbackWriter |
|  - ref.invalidate 实时刷新 UI     |   |  - 写入 SharedPreferences 脏标记|
+-----------------------------------+   +-------------------------------+
```

---

## 4. 目录结构与核心契约

### 4.1 标准化文件树

```text
android/app/src/main/
├── kotlin/com/tntlikely/beecount/autocapture/
│   ├── AutoCaptureManager.kt                  # 模块总控与 MethodChannel 注册入口
│   ├── capture/
│   │   ├── CaptureEventBus.kt                 # 15秒金额指纹滑动窗口去重总线
│   │   ├── PaymentAccessibilityService.kt     # 无障碍窗口监听与节点树纯文本提取
│   │   └── PaymentNotificationService.kt      # NotificationListenerService 动账监听
│   ├── parser/
│   │   ├── ParsedTransaction.kt               # 标准化交易数据模型
│   │   └── RegexTransactionParser.kt          # 本地正则解析与关键词分类映射引擎
│   ├── overlay/
│   │   └── AutoRecordOverlayManager.kt        # WindowManager 悬浮窗与倒计时状态机
│   └── storage/
│       └── NativeSqliteFallbackWriter.kt      # App 后台被杀时的 SQLite 直写器
└── res/
    ├── layout/
    │   └── overlay_auto_record.xml            # 原生悬浮窗卡片布局（支持深浅色）
    └── xml/
        └── accessibility_service_config.xml   # 无障碍服务声明配置

lib/features/auto_capture/
├── auto_capture_channel.dart                  # MethodChannel 双向通信桥接
├── auto_capture_repository.dart               # 对接 Drift 数据库读写与大模型解析复用
└── auto_capture_settings_page.dart            # 自动记账权限看板与模拟测试页面
```

### 4.2 MethodChannel 通信契约

- **Channel 名称**：`com.tntlikely.beecount/auto_capture`
- **方法定义**：
  1. `parseRawPaymentText` (Kotlin -> Dart)：传入 `{"rawText": String, "packageName": String}`；Dart 调用现有 AI 服务返回 `{"type": String, "amount": double, "merchant": String, "categoryName": String, "accountName": String, "note": String}`。
  2. `commitAutoTransaction` (Kotlin -> Dart)：传入确认后的交易 Map，Dart 写入 Drift 数据库并刷新 Riverpod 状态，返回 `bool` 表示写入是否成功。
  3. `getMetadataSnapshot` (Kotlin -> Dart)：Dart 启动时同步当前账本的可用分类列表与账户列表给原生层缓存（存入 `SharedPreferences`），供悬浮窗下拉选择与原生直写使用。
  4. `checkPermissions` / `openPermissionSetting` / `triggerTestOverlay` (Dart -> Kotlin)：供设置页面检测权限状态、跳转系统设置页以及触发模拟测试悬浮窗。

---

## 5. 分阶段开发路线图与验收标准

### Phase 0：仓库深度审计与工程隔离（只读分析 + 包名配置）
- **开发任务**：
  1. 扫描 `lib/` 下的 Drift 数据库定义文件，明确 `transactions`、`accounts`、`categories`、`ledgers` 表的准确表名、列名、数据类型（金额单位、时间戳精度）以及 SQLite 数据库文件路径。
  2. 扫描 `lib/` 下现有的 AI 识别（OpenAI 兼容接口调用）实现类与 Riverpod Provider 命名规范。
  3. 在 `android/app/build.gradle`（或 `.gradle.kts`）中配置 `applicationIdSuffix ".custom"`，并将应用名称修改为 `蜜蜂记账 Pro`（或 `BeeCount Auto`），确保与官方原版共存。
  4. 将上述审计发现整理写入根目录 `AUDIT_NOTES.md`。
- **阶段验收门禁（Gate 0）**：
  - 生成完整的 `AUDIT_NOTES.md`，未改动任何 Dart 业务逻辑。
  - 执行 `.\scripts\dev-build.ps1` 成功产出包名为 `*.custom` 的 APK。

### Phase 1：原生双通道采集层与去重总线
- **开发任务**：
  1. 实现 `CaptureEventBus.kt`：维护 15 秒内存滑动窗口，提取文本中的数值金额作为核心指纹，过滤同一笔消费先后触发无障碍界面与通知栏推送导致的重复事件。
  2. 实现 `PaymentAccessibilityService.kt`：监听 `com.tencent.mm`、`com.eg.android.AlipayGphone`、`com.unionpay`、`com.sankuai.meituan`、`com.jingdong.app.mall`。增加 300ms 防抖，递归遍历 `rootInActiveWindow` 过滤空节点，提取可见文字；仅当同时包含支付成功关键词与有效金额时发送事件。
  3. 实现 `PaymentNotificationService.kt`：监听微信支付、支付宝、云闪付及银行动账通知，捕获免密支付与后台代扣。
  4. 配置 `accessibility_service_config.xml` 并在 `AndroidManifest.xml` 中注册双服务及 `SYSTEM_ALERT_WINDOW` 权限。
- **阶段验收门禁（Gate 1）**：
  - `.\scripts\dev-build.ps1` 编译通过，无权限声明冲突。
  - Logcat 在测试模式下能正常打印采集与去重日志。

### Phase 2：混合语义解析引擎
- **开发任务**：
  1. 定义 `ParsedTransaction.kt`，包含 `type`、`amount`、`merchant`、`accountHint`、`categoryHint`、`note`、`confidence` 字段。
  2. 实现 `RegexTransactionParser.kt`：针对微信支付凭证/通知、支付宝付款成功页/通知、云闪付通知编写正则提取规则，并内置高频消费关键词到分类的映射词典。提取完整时设 `confidence = 0.9f`。
  3. 在 `AutoCaptureManager.kt` 与 `auto_capture_channel.dart` 中打通 `parseRawPaymentText`：当 `confidence < 0.7f` 且 Flutter 引擎存活时调用现有 LLM 接口兜底；设置 3000ms 超时保护，超时自动降级返回本地正则结果。
- **阶段验收门禁（Gate 2）**：
  - 编写针对微信、支付宝、云闪付典型文本的解析验证测试，金额与商户提取准确率达标，`flutter analyze` 无警告。

### Phase 3：原生极简悬浮窗（WindowManager 倒计时卡片）
- **开发任务**：
  1. 编写 `overlay_auto_record.xml` 与 `AutoRecordOverlayManager.kt`，使用 `TYPE_APPLICATION_OVERLAY` 在顶部安全区下方展示圆角卡片，自动适配系统深色/浅色主题。
  2. 实现交互逻辑：展示分类（点击切换）、金额、商户名、账户（点击切换）；内置 3.5 秒自动确认进度条，用户触摸卡片任何区域立即停止倒计时转为手动确认；支持左右滑动手势直接取消丢弃。
  3. 严格管理 `WindowManager` 生命周期，防止重复弹窗叠加或 `WindowLeaked` 异常。
- **阶段验收门禁（Gate 3）**：
  - 可通过测试方法在屏幕上正常拉起悬浮窗，倒计时动画流畅，触摸暂停与滑动关闭交互正常，无崩溃或内存泄漏。

### Phase 4：双模安全落库与 Riverpod 状态刷新
- **开发任务**：
  1. **前台通道**：完善 `auto_capture_repository.dart`，接收 `commitAutoTransaction` 后将数据写入 Drift 数据库，并调用 `ref.invalidate` 刷新账单流水列表、首页统计与账户余额。
  2. **后台直写兜底**：严格依据 `Phase 0` 的 `AUDIT_NOTES.md`，实现 `NativeSqliteFallbackWriter.kt`。当 Flutter 引擎未运行时，直接操作本地 SQLite 数据库插入记录，并在 `SharedPreferences` 中写入 `has_pending_native_writes = true`。
  3. **冷启动/恢复同步**：在 Dart 根组件监听 `AppLifecycleState.resumed`，检测到脏标记为 `true` 时重置标记并全量刷新 Riverpod 账本数据；同时每次进入前台调用 `getMetadataSnapshot` 同步最新的分类和账户列表到原生缓存。
- **阶段验收门禁（Gate 4）**：
  - App 在前台存活状态与彻底划掉后台进程状态下，确认悬浮窗后重新打开 App，均能看到准确入账的交易明细与更新后的统计数据。

### Phase 5：设置页权限看板与端到端联调
- **开发任务**：
  1. 实现 `auto_capture_settings_page.dart`，复用 BeeCount 原有卡片样式，在设置页增加“自动记账（原生增强）”入口。
  2. 实现四项权限实时检测与一键跳转（无障碍服务、通知读取权、悬浮窗权限、忽略电池优化），在 `AppLifecycleState.resumed` 时自动刷新状态徽章。
  3. 提供功能开关（总开关、3.5 秒自动确认开关、监控应用勾选列表）以及**“模拟测试悬浮窗”**按钮（点击模拟发送一条“瑞幸咖啡 ¥18.50”的支付事件，走完解析 -> 悬浮窗 -> 落库全流程）。
- **阶段验收门禁（Gate 5）**：
  - 点击“模拟测试悬浮窗”可完整走通端到端流程并入账；`flutter build apk --release --flavor prod`（或 debug）最终构建通过。

---

## 6. 关键边界条件与防偏移检查清单

Agent 在开发过程中每次自检必须核对以下四项：

- [ ] **银行 App 防截屏 (`FLAG_SECURE`) 规避**：切勿尝试在原生层调用 `MediaProjection` 截屏识别银行 App，系统底层保护会导致纯黑画面；银行卡消费完全依赖 `PaymentNotificationService` 捕获云闪付或银行通知。
- [ ] **二次防重保障**：除 `CaptureEventBus` 的 15 秒内存去重外，在落库层也应检查最近 10 秒内是否存在“相同金额 + 相同商户”的记录，防止服务重启导致的边界重复写入。
- [ ] **权限受限提示**：在设置页顶部增加简短提示卡片，引导 Android 13+ 侧载用户前往“系统设置 -> 应用信息 -> 右上角三点 -> 允许受限制的设置”后开启无障碍与通知权限。
- [ ] **上游合并友好性**：检查 `git status`，确认对原仓库现有文件的改动不超过 5 个文件且均为轻量级入口挂载。

---

## 7. 尚未覆盖与功能边界（Phase 5 完成基线与后续完善方向）

> Phase 0–5（Gate 0–5）已按上述路线图完成闭环并归档于 [AUTO_CAPTURE_RECORD_ZH.md](docs/development/AUTO_CAPTURE_RECORD_ZH.md)。以下记录当前实现的已知边界与未覆盖项，作为后续阶段继续开发完善的基准。

### 7.1 采集来源与平台覆盖边界（已于 7.1 阶段完善）
- **[已解决] 动态无障碍监听与自定义规则**：已移除 `accessibility_service_config.xml` 硬编码 `packageNames`，`PaymentAccessibilityService` 按已勾选内置来源与启用中的 `CustomCaptureRule` 动态同步 `serviceInfo.packageNames`；设置页新增「自定义采集规则」管理（快捷预设 + 自定义包名、监听通道、关键词、金额/商户正则、默认账户及启停/编辑/删除）。
- **[已解决] UI 改版兜底加固**：`SlidingWindowCaptureBus.normalizeSplitAmountText` 预合并跨行拆分的 `¥\n18\n.50` 等金额节点，扩充支付完成变体词与模板过滤词；并支持通过自定义规则为现有包名补充新版关键词与正则。
- **[已解决] 银行/短信动账扩展**：扩充通知栏内置银行包名/特征词并支持通配（`*`）规则兜底；新增可选 `RECEIVE_SMS` 广播接收器 `SmsTransactionReceiver`（仅实时监听新到动账短信广播，不读取历史收件箱），经 `CaptureEventBus` 15 秒窗口统一去重。
- **[已解决平台入口] iOS 入口与沙盒边界说明**：`smart_billing_entries.dart` 已在 iOS 同步展示「自动记账（快捷指令）」入口；受苹果系统沙盒限制，iOS 仍无跨 App 无障碍读屏与通知拦截能力，页面明确说明边界并提供 Apple Pay「交易」/银行短信「信息」自动化模板（`beecount://auto-billing?text=`）、截图 `AppIntents` 及 URL Scheme 指南入口。

### 7.2 悬浮窗交互与交易类型边界（已于 7.2 阶段完善）
- **[已解决] 悬浮窗全交互与完整记账页跳转**：`AutoRecordOverlayManager` 新增交易类型胶囊切换（`支出 / 收入 / 转账`）、点击金额/商户或「编辑」按钮展开内联编辑区（临时清除 `WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE` 呼起系统输入法，校验 `amount > 0` 后应用）、多选标签芯片条，以及「完整记账」按钮——释放浮窗而不提前入账，并按包名定向拉起 `beecount://new?type=...&amount=...&note=...&category=...&account=...&to_account=...&tags=...` 直达预填的 `TransactionEditorPage`（含冷/热启动参数透传），按应用内语言自适应简/繁/英悬浮窗与默认类别账户映射，支持左右滑动快捷确认记账，并在模拟测试悬浮窗未保存退出页面或退至后台时自动关闭。
- **[已解决] 转账识别与标签双模持久化**：`ParsedTransaction`、`RegexTransactionParser`、AI 慢车道及 `AutoCaptureChannel` / `AutoCaptureRepository` / `NativeSqliteFallbackWriter` 已完整支持 `transfer`（含 `toAccountHint` -> `to_account_id`、`转账` 分类及跨币种防误绑守卫）与标签多选/自动提取（受 `smartBillingAutoTags` 门控，落库写入 `tags`、`transaction_tags` 并在开启云同步追踪时记录 `ledger_id = 0` 的 `tag` 变更）。

### 7.3 后台直写与在线 AI 兜底边界
- **离线直写无 AI 与作者标记**：当 App 进程被杀或 Flutter 引擎未存活时，AI 慢车道不可用（自动退回本地正则 `RegexTransactionParser`）；且 `NativeSqliteFallbackWriter` 按 `Schema v37` 写入 `transactions` / `local_changes` 时不会填充共享账本作者字段（`created_by_user_id` / `last_edited_by_user_id`），需依赖后续云端同步回填。

### 7.4 真实场景验收与分发合规边界
- **实盘与在线 AI 实呼待补测**：Gate 0–5 验收主要基于合成测试文本与设置页「模拟测试悬浮窗」（`瑞幸咖啡 ¥18.50`），尚未在真机配置公网大模型 Key 实呼验证 AI 兜底链路，也尚未记录微信/支付宝/银行真实消费弹窗与后台杀进程冷写的实盘回归验收。
- **隔离包名与渠道门控**：`android/app/build.gradle` 当前仍保留 `applicationIdSuffix ".custom"`（应用名 `蜜蜂记账 Pro`）；且 `smart_billing_entries.dart` 仅判断 `policy.android` 而未按 `googlePlay` 隐藏入口，若面向 Google Play 分发需先补充渠道门控并评估无障碍权限政策合规性。

### 7.5 后续完善优先项（Phase 6+ 建议）
1. **实盘回归与 AI 调优**：在真机实测微信/支付宝/云闪付/银行真实消费与退款场景（含后台杀进程直写），补齐线上 LLM Key 实呼压测与正则词典补充。
2. ~~**悬浮窗交互补全**~~（7.2 已完成）：支持收支/转账类型切换、金额/备注原位编辑、标签多选自动关联与「完整记账」深链跳转完整编辑器。
3. ~~**规则可扩展性**~~（7.1 已完成）：支持设置页自定义包名、关键词/正则规则、可选短信广播与 iOS 快捷指令入口。
4. **发布与同步收敛**：按分发目标整理包名后缀与 `googlePlay` 入口门控；按需评估是否在原生直写层补齐共享账本作者标记。