# BeeCount Phase 0 仓库深度审计与工程隔离笔记 (AUDIT_NOTES.md)

> 审计基准：当前工作区源码（Drift `schemaVersion = 37`，Flutter `3.50.1` / Dart `3.14.0`）。
> 约束遵守：零数据库表结构变更，零 Dart 业务逻辑改动。

---

## 1. Drift / SQLite 数据库审计（Phase 4 直写与落库契约）

### 1.1 数据库文件路径与运行时环境
- **文件名**：`beecount.sqlite`（定义于 `lib/data/db.dart:1427`）。
- **父目录来源**：`getApplicationDocumentsDirectory()`（`lib/data/db.dart:1426`）。
- **Android 实际物理路径**：经 `path_provider_android-2.3.1`（`lib/src/path_provider_android_real.dart:31-41`）核实，Android 端调用 `_applicationContext.getDir('flutter', Context.MODE_PRIVATE)`，对应路径为：
  - `/data/user/0/com.tntlikely.beecount.custom/app_flutter/beecount.sqlite`
  - 原生 Kotlin 定位方式：`File(context.getDir("flutter", Context.MODE_PRIVATE), "beecount.sqlite")`（切勿使用 `context.filesDir` 或 `context.getDatabasePath(...)`，两者路径均不同）。
- **Schema 版本**：`schemaVersion => 37`（`lib/data/db.dart:535`）。
- **编码与精度规则**（项目根目录无 `build.yaml`，经 `drift-2.34.4/lib/src/runtime/types/mapping.dart` 与 `lib/data/db.g.dart` 核实）：
  - **时间戳 (`DateTimeColumn`)**：`storeDateTimesAsText = false`，以 **Unix 秒级整型时间戳 (`INTEGER`)** 存储（即 `millisecondsSinceEpoch ~/ 1000`）。已通过 `lib/data/repositories/local/local_ledger_repository.dart:57` 的 SQL `julianday(MIN(happened_at), 'unixepoch', 'localtime')` 二次印证。
  - **布尔值 (`BoolColumn`)**：以 **`INTEGER` (`0` / `1`)** 存储，带 `CHECK ("col" IN (0, 1))` 约束。
  - **金额 (`RealColumn`)**：以 **`REAL` (`double`)** 存储，单位为**主货币单位浮点数（如 `18.50`）**，**始终为正数**；收支方向完全由 `type` 字段区分。

---

### 1.2 核心表结构明细（源自 `lib/data/db.dart` 与 `lib/data/db.g.dart`）

#### A. `transactions`（交易表）
| 列名 (SQL) | SQLite 类型 | 可空 | 默认值 | 说明与写入要求 |
|---|---|---|---|---|
| `id` | `INTEGER` | NOT NULL | `PRIMARY KEY AUTOINCREMENT` | 自增主键 |
| `ledger_id` | `INTEGER` | NOT NULL | — | 所属账本 ID（无外键硬约束） |
| `type` | `TEXT` | NOT NULL | — | 枚举字符串：`'expense'` \| `'income'` \| `'transfer'` |
| `amount` | `REAL` | NOT NULL | — | 交易原币种金额（**正数**） |
| `category_id` | `INTEGER` | NULL | `NULL` | 分类 ID；`'transfer'` 时可为 `NULL` |
| `account_id` | `INTEGER` | NULL | `NULL` | 资金账户 ID（支出/收入账户，或转账转出账户） |
| `to_account_id` | `INTEGER` | NULL | `NULL` | 转账转入账户 ID（仅 `'transfer'` 使用） |
| `happened_at` | `INTEGER` | NOT NULL | `currentDateAndTime` | 发生时间，**Unix 秒级时间戳** |
| `note` | `TEXT` | NULL | `NULL` | 备注 / 商户名 |
| `recurring_id` | `INTEGER` | NULL | `NULL` | 关联周期记账模板 ID（自动记账填 `NULL`） |
| `sync_id` | `TEXT` | NULL | `NULL` | UUID v4 字符串（建索引 `idx_transactions_sync_id`，写入时应生成） |
| `created_by_user_id` | `TEXT` | NULL | `NULL` | 共享账本创建人（单人账本 `NULL`） |
| `last_edited_by_user_id` | `TEXT` | NULL | `NULL` | 共享账本最后编辑人（单人账本 `NULL`） |
| `category_sync_id_override` | `TEXT` | NULL | `NULL` | 共享账本 Editor 分类同步 ID 覆写（单人账本 `NULL`） |
| `account_sync_id_override` | `TEXT` | NULL | `NULL` | 共享账本 Editor 账户同步 ID 覆写（单人账本 `NULL`） |
| `to_account_sync_id_override` | `TEXT` | NULL | `NULL` | 共享账本 Editor 转入账户同步 ID 覆写（单人账本 `NULL`） |
| `tag_sync_ids_override` | `TEXT` | NULL | `NULL` | 共享账本标签覆写 JSON（单人账本 `NULL`） |
| `exclude_from_stats` | `INTEGER` | NOT NULL | `0` | `CHECK (IN (0, 1))`，不计入收支统计标记 |
| `exclude_from_budget` | `INTEGER` | NOT NULL | `0` | `CHECK (IN (0, 1))`，不计入预算标记 |
| `currency_code` | `TEXT` | NULL | `NULL` | v30 交易币种 ISO 大写（如 `'CNY'`；有账户时随账户币种，无账户时随账本本位币） |
| `native_amount` | `REAL` | NULL | `NULL` | v30 折算到账本本位币金额（同币种时等于 `amount`） |

> **写入重要契约（核自 `local_repository.dart:406-445` 与 `local_account_repository.dart:248-294`）**：
> 1. 账户余额计算逻辑：`initial_balance + SUM(income.amount) - SUM(expense.amount) - SUM(transfer_out.amount) + SUM(transfer_in.amount)`（**不**过滤 `exclude_from_stats`，且对共享账本排除）。
> 2. 前台通过 `repositoryProvider.addTransaction(...)` 写入时会自动补齐 `sync_id`（UUID v4）、`currency_code`、`native_amount`，并在启用云同步时自动登记 `local_changes`（`entity_type='transaction', action='create'`）。
> 3. **后台 SQLite 直写兜底 (`NativeSqliteFallbackWriter`)** 插入 `transactions` 时：务必补齐 `sync_id`（`UUID.randomUUID().toString()`）、`currency_code`（优先账户 `currency`，否则账本 `currency` 默认 `'CNY'`）、`native_amount`（同币种填 `amount`）、`exclude_from_stats = 0`、`exclude_from_budget = 0`、`happened_at = System.currentTimeMillis() / 1000L`；并先查询最近 10 秒内同 `ledger_id`、同 `amount`、同 `note` 是否已存在记录以二次防重。

#### B. `accounts`（账户表）
| 列名 (SQL) | SQLite 类型 | 可空 | 默认值 | 说明 |
|---|---|---|---|---|
| `id` | `INTEGER` | NOT NULL | `PRIMARY KEY AUTOINCREMENT` | 主键 |
| `ledger_id` | `INTEGER` | NOT NULL | — | 历史保留字段（`v1.15.0` 起账户已升为 user-global，查询不过滤 `ledger_id`） |
| `name` | `TEXT` | NOT NULL | — | 账户名称（全局唯一，如“微信零钱”、“支付宝”、“招商银行”） |
| `type` | `TEXT` | NOT NULL | `'cash'` | 账户类型（如 `cash` / `debit_card` / `credit_card` / `alipay` / `wechat` 等） |
| `currency` | `TEXT` | NOT NULL | `'CNY'` | 账户币种 ISO 代码 |
| `initial_balance` | `REAL` | NOT NULL | `0.0` | 期初余额 |
| `created_at` | `INTEGER` | NULL | `NULL` | Unix 秒级时间戳 |
| `updated_at` | `INTEGER` | NULL | `NULL` | Unix 秒级时间戳 |
| `sort_order` | `INTEGER` | NOT NULL | `0` | 排序序号（升序） |
| `credit_limit` | `REAL` | NULL | `NULL` | 信用额度 |
| `billing_day` | `INTEGER` | NULL | `NULL` | 账单日 (1-28) |
| `payment_due_day` | `INTEGER` | NULL | `NULL` | 还款日 (1-28) |
| `bank_name` | `TEXT` | NULL | `NULL` | 开户行 |
| `card_last_four` | `TEXT` | NULL | `NULL` | 银行卡后四位（可用于云闪付/银行通知匹配） |
| `note` | `TEXT` | NULL | `NULL` | 备注 |
| `sync_id` | `TEXT` | NULL | `NULL` | UUID |
| `hidden` | `INTEGER` | NOT NULL | `0` | `CHECK (IN (0, 1))`；自动记账选择列表应过滤 `hidden = 0` |

#### C. `categories`（分类表）
| 列名 (SQL) | SQLite 类型 | 可空 | 默认值 | 说明 |
|---|---|---|---|---|
| `id` | `INTEGER` | NOT NULL | `PRIMARY KEY AUTOINCREMENT` | 主键 |
| `name` | `TEXT` | NOT NULL | — | 分类名（`(name, kind)` 联合唯一） |
| `kind` | `TEXT` | NOT NULL | — | `'expense'` \| `'income'` |
| `icon` | `TEXT` | NULL | `NULL` | Material 图标标识 |
| `sort_order` | `INTEGER` | NOT NULL | `0` | 排序序号（升序） |
| `parent_id` | `INTEGER` | NULL | `NULL` | 父分类 ID，`NULL` 表示一级分类 |
| `level` | `INTEGER` | NOT NULL | `1` | 层级：`1`=一级，`2`=二级 |
| `icon_type` | `TEXT` | NOT NULL | `'material'` | `'material'` \| `'custom'` \| `'community'` |
| `custom_icon_path` | `TEXT` | NULL | `NULL` | 自定义图标本地路径 |
| `community_icon_id` | `TEXT` | NULL | `NULL` | 社区图标 ID |
| `sync_id` | `TEXT` | NULL | `NULL` | UUID |

> **可用分类筛选规则（核自 `lib/data/category_node.dart:81-104`）**：`CategoryHierarchy.getUsableCategories` 只选择**未被任何分类作为 `parent_id` 引用的叶子分类**，按 `sort_order` 升序排列。

#### D. `ledgers`（账本表）
| 列名 (SQL) | SQLite 类型 | 可空 | 默认值 | 说明 |
|---|---|---|---|---|
| `id` | `INTEGER` | NOT NULL | `PRIMARY KEY AUTOINCREMENT` | 主键（默认首账本通常为 `1`） |
| `name` | `TEXT` | NOT NULL | — | 账本名称 |
| `currency` | `TEXT` | NOT NULL | `'CNY'` | 账本本位币 |
| `type` | `TEXT` | NOT NULL | `'personal'` | `'personal'` \| `'shared'` |
| `created_at` | `INTEGER` | NOT NULL | `currentDateAndTime` | Unix 秒级时间戳 |
| `sync_id` | `TEXT` | NULL | `NULL` | UUID / external_id |
| `my_role` | `TEXT` | NOT NULL | `'owner'` | `'owner'` \| `'editor'` |
| `member_count` | `INTEGER` | NOT NULL | `1` | 成员数 |
| `is_shared` | `INTEGER` | NOT NULL | `0` | `CHECK (IN (0, 1))` |
| `owner_user_id` | `TEXT` | NULL | `NULL` | 共享账本 Owner ID |
| `month_start_day` | `INTEGER` | NOT NULL | `1` | 每月统计起始日 (1-28) |

#### E. `local_changes`（增量同步表，供云同步一致性参考）
- 若用户在开启 BeeCount Cloud 后由原生直写落库，涉及 `local_changes` 表：`entity_type` (`'transaction'`), `entity_id`, `entity_sync_id`, `ledger_id`, `action` (`'create'`), `operation_id` (UUID), `write_micros` (微秒时间戳), `created_at` (Unix 秒级时间戳), `pushed_at` (`NULL`)。

---

### 1.3 `SharedPreferences` 存储契约（原生与 Dart 互通关键点）
- 经 `shared_preferences-2.5.5` 与 `shared_preferences_android-2.4.23` 源码核实，全库所有调用均使用 `SharedPreferences.getInstance()`（Legacy 通道），而非 `SharedPreferencesAsync`：
  - **Android XML 文件名**：`"FlutterSharedPreferences"`（`context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)`）。
  - **Key 前缀约束**：Dart 侧读写 key `foo` 时，原生 XML 中实际存储的键名为 **`"flutter.foo"`**（`static String _prefix = 'flutter.'`）。
  - **关键业务键名**：
    - 当前选中账本 ID：Dart `current_ledger_id` ↔ Android `"flutter.current_ledger_id"`（`Long/Int`，默认 `1`，参见 `lib/providers/database_providers.dart:73-86`）。
    - Phase 4 后台直写脏标记：Dart `has_pending_native_writes` ↔ Android `"flutter.has_pending_native_writes"`（`Boolean`）。

---

## 2. 现有 AI 解析体系与 Riverpod 状态管理审计

### 2.1 AI 服务与账单提取架构（OpenAI 兼容接口复用）
- **配置与多服务商管理**：
  - `AIProviderManager`（`lib/ai/providers/ai_provider_manager.dart`）：持久化管理多个 `AIServiceProviderConfig`（含 `baseUrl`、`apiKey`、`textModel`、`visionModel`、`audioModel`、`isBuiltIn`）及 `AICapabilityBinding`；通过 `AIProviderManager.getProviderForCapability(AICapabilityType.text)` 获取当前文本模型配置，`isCapabilityConfigured(AICapabilityType.text)` 检查可用性。
  - `AIConfigNotifier` / `aiConfigProvider`（`lib/providers/ai_config_providers.dart`）：管理全局 AI 配置（`enabled`、`useVision`、`strategy`）。
- **底层请求执行**：
  - `AIProviderFactory.chat(...)`（`lib/ai/providers/ai_provider_factory.dart:50`）：自动路由内置智谱（`_chatZhipu`）或标准 OpenAI 兼容端点（`_chatOpenAI`，基于 `Dio` 请求 `${config.baseUrl}/chat/completions`，`connectTimeout`/`receiveTimeout` 默认为 `60s`）。
- **文本账单结构化提取引擎**：
  - `AiExtractionContext.forLedger(repository: repo, ledgerId: ledgerId)`（`lib/ai/core/ai_extraction_context.dart`）：自动加载当前可用分类列表（含名称与 `kind`）、同币种可用账户列表及用户自定义 Prompt。
  - `DefaultAiExtractionEngine.extractFromText(text, context, billGuard: ...)`（`lib/ai/core/ai_extraction_engine.dart:68`）：结合 `PromptBuilder` + `AIProviderFactory.chat` + `JsonResponseParser` 输出 `List<BillInfo>`。
  - `AiBookkeeper.extractTextBills(text: ..., ledgerId: ...)`（`lib/services/ai/ai_bookkeeper.dart:59`）：Layer 2 统一应用门面，由 `aiBookkeeperProvider` 提供（`lib/providers/ai_chat_providers.dart:36`）。
  - `BillInfo`（`lib/ai/core/bill_info.dart`）：包含 `amount` (`double?`, 兼容负数/千分位清洗)、`time` (`DateTime?`)、`note` (`String?`)、`category` (`String?`)、`type` (`BillType?`: `expense`/`income`/`transfer`)、`account` / `fromAccount` / `toAccount` (`String?`)、`currency` (`String?`)、`confidence` (`double`)。
  - **Phase 2 接入提示**：
    - `DefaultAiExtractionEngine.extractFromText` 仅校验模型服务商配置有效（`getProviderForCapability(text)`），不强制受限 `aiConfigProvider.enabled`；建议在 Dart 桥接层先校验 `isCapabilityConfigured(AICapabilityType.text)`，再调用 `aiBookkeeperProvider.extractTextBills(...)` 并使用 `.timeout(const Duration(milliseconds: 3000))` 保证严格 3 秒超时降级。
    - `PromptBuilder` 输出的 `BillInfo.amount` 在部分模型下可能带负号（示例 `{"amount":-50}`），桥接映射返回原生层前必须取 `.abs()`，再配合 `type` (`'expense' | 'income'`) 落库。

### 2.2 Riverpod Provider 命名规范与刷新机制
- **命名规范**：
  - 基础服务与单值：`camelCase + Provider`（如 `databaseProvider`、`repositoryProvider`、`currentLedgerIdProvider`、`aiBookkeeperProvider`）。
  - 流式监听：`*StreamProvider`（如 `currentLedgerProvider`、`ledgersStreamProvider`、`allAccountsStreamProvider`、`accountsStreamProvider`）。
  - 状态刷新脉冲：`*RefreshProvider`（`StateProvider<int>`，通过 `.notifier.state++` 触发下游重算，如 `statsRefreshProvider`、`budgetRefreshProvider`、`syncGenerationProvider`、`syncStatusRefreshProvider`、`ledgerListRefreshProvider`）。
- **核心账务与 UI 刷新清单**（核自 `lib/providers/database_providers.dart`、`lib/providers/statistics_providers.dart`、`lib/providers/budget_providers.dart`、`lib/pages/main/home/bindings/home_transaction_feed.dart`、`lib/data/repositories/local/local_transaction_repository.dart:1715-1745`）：
  - **流水列表（关键发现）**：首页 `HomeTransactionFeed` 订阅 `repository.transactionsWithCategoryAll(ledgerId)`，底层由 `_AllTransactionWatch` 监听 `db.tableUpdates(TableUpdateQuery.onAllTables({db.transactions, db.categories, db.accounts, ...}))`。
    - 前台通过 `repository.addTransaction(...)` 写入时，Drift 会自动派发 `transactions` 表更新事件。
    - **后台原生 SQLite 直写兜底后恢复前台时**，仅仅 `statsRefreshProvider++` **不会**刷新 Drift 的 `.watch()` 流与首页流水！必须在检测到 `has_pending_native_writes == true` 时显式调用：
      1. `ref.read(databaseProvider).notifyUpdates({TableUpdate.onTable(db.transactions)})`（触发所有交易表 `Stream` 与 `_AllTransactionWatch` 重读）；
      2. `ref.read(statsRefreshProvider.notifier).state++`（刷新 `countsForLedgerProvider`、`countsAllProvider`、`currentBalanceProvider`、`monthlyTotalsProvider`、`accountStatsProvider`、`allAccountStatsProvider`、`netWorthBreakdownProvider` 等全部统计与账户余额）；
      3. `ref.read(budgetRefreshProvider.notifier).state++`（刷新预算使用进度）；
      4. `ref.invalidate(countsForLedgerProvider(ledgerId))` 与小组件刷新（`_updateWidget()`）。
- **应用生命周期监听入口**：
  - `lib/app.dart:710` `_BeeCountAppState.didChangeAppLifecycleState(AppLifecycleState state)` 中的 `AppLifecycleState.resumed` 分支是 Phase 4 同步元数据快照 (`getMetadataSnapshot`) 与消化 `has_pending_native_writes` 脏标记的标准挂载点。
- **原生 MethodChannel 与设置入口参考**：
  - `android/app/src/main/kotlin/com/tntlikely/beecount/MainActivity.kt:162` `configureFlutterEngine(flutterEngine: FlutterEngine)` 是注册 `com.tntlikely.beecount/auto_capture` 的入口。
  - `lib/pages/settings/smart_billing/bindings/smart_billing_entries.dart` 与 `lib/pages/settings/automation_page.dart` 使用 `BeeSurface` + `BeeMenuRow` 卡片风格，可直接作为“自动记账（原生增强）”入口挂载点。

---

## 3. 工程隔离与环境兼容验证结果

### 3.1 包名与应用名称隔离（`android/app/build.gradle`）
- `defaultConfig` 已配置：`applicationId = "com.tntlikely.beecount"`、`applicationIdSuffix ".custom"`、`manifestPlaceholders += [appName: "蜜蜂记账 Pro"]`。
- 移除 `productFlavors.dev` 的 `.dev` 后缀与 `buildTypes.debug` 的 `.debug` 后缀及 `@string/app_name_test` 覆写，保证 Debug 与 Release 均使用统一独立包名 `com.tntlikely.beecount.custom` 与名称 `蜜蜂记账 Pro`。
- 因上游 `build.gradle` 定义了 `flavorDimensions += ["env"]`（`dev` / `prod`），`flutter build apk` 需显式传 `--flavor dev`（Debug）或 `--flavor prod`（Release）。
- 已核对 `build/app/outputs/logs/manifest-merger-dev-debug-report.txt`，所有 `FileProvider`、`share_plus`、`image_picker_android`、`open_filex`、`workmanager` `android:authorities` 及通知广播 Action 均已自动隔离为 `com.tntlikely.beecount.custom.*`，与官方包 `com.tntlikely.beecount` 并存无 Provider 冲突。

### 3.2 本机 Flutter 3.50.1 构建适配项（零业务逻辑改动）
本机默认 SDK 已升级为 Flutter `3.50.1` / Dart `3.14.0` / JDK `21`（升级前为 Flutter 3.38.4 / Dart 3.10.3，原仓锁定 3.27.3 / Dart 3.6.1）。为使 `flutter analyze` 与 `flutter build apk --debug --flavor dev` 在本机零报错通过，做了以下构建兼容调整：
1. `pubspec.yaml` / `pubspec.lock`：`environment.sdk` 提升到 `^3.14.0`，`intl` 改为 `^0.20.2`；依赖锁按 Flutter 3.50.1 重新解析。
2. `android/settings.gradle` / `android/gradle/wrapper/gradle-wrapper.properties`：按 Flutter 3.50 模板升级到 AGP `9.3.1`、Kotlin `2.4.20`、Gradle `9.5.0`。
3. `android/app/build.gradle`：`minSdk = 24`、`compileSdk/targetSdk = 36`、NDK `28.2.13676358`；保留 `.custom` 包名与“蜜蜂记账 Pro”名称。
4. `lib/theme.dart:94`：保留 `CardThemeData(` 写法，适配新版 Material Theme 类型签名。
5. `l10n.yaml`：移除已废弃的 `synthetic-package`，用 Flutter 3.50.1 重新生成 l10n（生成物与 3.38 基本一致）。
6. `analysis_options.yaml`：排除 `build/`、`android/`、`ios/` 的生成目录。
7. `android/gradle.properties`：保留 `kotlin.incremental=false`；Flutter migrator 追加 `android.builtInKotlin=false` / `android.newDsl=false`。

### 3.3 Gate 0 验证命令与实测结果
- `flutter --version`：**Flutter 3.50.1 / Dart 3.14.0**。
- `flutter analyze --no-pub lib test`：**0 error**（仅 7 条既有 warning；全仓 info 不计入门禁）。
- `flutter build apk --debug --flavor dev --no-pub`：**构建成功**，产出 `build/app/outputs/flutter-apk/app-dev-debug.apk`。
- `flutter build apk --release --flavor prod`：**构建成功**，产出 `build/app/outputs/flutter-apk/app-prod-release.apk`（53.8 MB，使用 JDK 21）。
- `aapt2 dump badging` 实测输出：
  - `package: name='com.tntlikely.beecount.custom' versionCode='1' versionName='0.0.1-debug' compileSdkVersion='36'`
  - `minSdkVersion:'24'`
  - `targetSdkVersion:'36'`
  - `application-label:'蜜蜂记账 Pro'`
