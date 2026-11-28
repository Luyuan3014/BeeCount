# Flutter 3.50.1 升级开发文档

- 文档状态：升级完成（2026-11-28，iOS 与全量测试待后续验证）
- 适用范围：当前 fork `Luyuan3014/BeeCount` 的 `main` 分支
- 目标版本：Flutter 3.50.1 stable / Dart 3.14.0
- 升级前基线：`827c85e`（已提交本地 Flutter 3.38.4 适配与自动记账开发文档）

## 1. 背景与目标

当前仓库 Fork 自 `TNT-Likely/BeeCount`，上游仍固定 Flutter 3.27.3。本 fork 不再保留 Android 6 / API 23 兼容，因此直接升级到当前最新 stable，避免继续维护 3.27/3.38 两套旧工具链。

升级目标：

1. 本机与 CI 统一使用 Flutter 3.50.1 / Dart 3.14.0。
2. 保持账务、同步、AI、皮肤、桌面小组件等现有功能行为不变。
3. 更新依赖、Android 构建链、本地化生成物、CI 与发布文档。
4. 建立可重复的升级验收记录，失败时可回退到基线提交。

非目标：

- 不新增业务功能。
- 不继续兼容 Android 6（`minSdk` 统一为 24）。
- 不向 `TNT-Likely/BeeCount` 提交工具链升级 PR；本 fork 独立维护。

## 2. 版本与环境基线

| 项目 | 升级前 | 升级后目标 |
|---|---|---|
| Flutter | 本机 3.38.4 / 上游 3.27.3 | 3.50.1 |
| Dart | 3.10.3 / 3.6.1 | 3.14.0 |
| Android minSdk | 本地 24 / 上游 APK 23 | 24 |
| Android compileSdk / targetSdk | 36 / 36 | 36 / 36 |
| AGP / Gradle / Kotlin | 8.12.1 / 8.13 / 2.2.0 | 9.3.1 / 9.5.0 / 2.4.20（已调整） |
| JDK | 21 | 21 |
| Android SDK | 36.1.0 | 36.1.0 |
| NDK | 27.0.12077973 | 28.2.13676358（已调整） |
| 本地化 | Flutter 3.38.4 生成 | 用 3.50.1 重新生成 |

环境说明：

- Windows 本机负责 Android、Web、Windows 桌面验证。
- iOS 必须在 macOS CI 或 macOS 真机上验证，Windows 不能代替。
- 本机 `PUB_HOSTED_URL` 与 `FLUTTER_STORAGE_BASE_URL` 指向国内镜像；生成提交用 `pubspec.lock` 时临时使用 `https://pub.dev`，避免把镜像地址写进仓库。
- 首次构建前执行一次 `flutter doctor --android-licenses`。

## 3. 升级前检查点

已完成的本地提交（升级前基线）：

- `f16509b` `chore(android): 隔离本地调试包并适配新构建环境`
- `ffa2151` `chore(l10n): 适配 Flutter 3.38 本地化生成器`
- `6bb4ba9` `chore(deps): 适配 Flutter 3.38.4 依赖与主题 API`
- `827c85e` `docs: 增加自动记账开发指导与 Phase 0 审计笔记`

升级前必须确认：

- [x] `git status` 干净，没有未提交的业务改动（升级前基线）。
- [x] `pubspec.lock` 与 `pubspec.yaml` 已提交。
- [x] 当前 APK 可构建（至少 `flutter build apk --debug --flavor dev`）。
- [x] 记录当前 `flutter --version` 与 `flutter doctor -v` 输出到升级记录。

## 4. 主要风险与处置

### 4.1 Android 最低版本

Flutter 3.35 起默认 `minSdk 24`。本 fork 已决定放弃 Android 6：
- `android/app/build.gradle` 保持 `minSdk = 24`。
- 同步修改 README 平台说明，不再承诺 Android 6.0 APK。
- 如果后续必须恢复 API 23，只能回退到 Flutter 3.32.x，不能使用 3.50.x。

### 4.2 依赖与代码生成

3.27 → 3.50 跨 8 个 stable minor，预计会升级：
- `intl` 0.19 → 0.20.2；
- `analyzer` / `build_runner` / `drift_dev` / `build` 等代码生成链；
- `home_widget` 0.9.2 → 0.9.3+（3.50 下不再受 3.38.1 限制）；
- 其余插件的传递依赖。

处置：
- 用 `flutter pub upgrade` 生成新锁文件；
- 用 `dart fix --dry-run` 评估自动修复，再执行 `dart fix --apply`；
- 如 `drift` 生成文件受 codegen 影响，执行 `dart run build_runner build --delete-conflicting-outputs` 并审查 diff；
- 不手工编辑 `pubspec.lock`。

### 4.3 Flutter API 与弃用

3.38 下全仓库有约 908 条 info/warning，多数是 3.32 后新增的弃用提示（例如 `hasFlag` → `flagsCollection`、`Color.value` → `toARGB32`）。3.50 下部分会升级为编译错误。

处置：
- 以 `flutter analyze` 的 error 为准，不追求一次性清零所有 info；
- 只修编译错误和与本次升级直接相关的弃用；
- 业务行为改动单独提交，禁止借升级顺手重构。

### 4.4 本地化生成物

`lib/l10n/app_localizations*.dart` 是生成文件，不同 Flutter 版本格式不同。

处置：
- 只改 `lib/l10n/*.arb`；
- 用 3.50.1 执行 `flutter gen-l10n`；
- 提交生成物前再跑一次，确认无二次 diff；
- 按项目规则同步 `app_zh_TW.arb`；韩语/俄语只在明确要求时验证。

### 4.5 Android / iOS 原生构建

- Android：AGP 8.12.1、Gradle 8.13、Kotlin 2.2.0 先保持；若 3.50 要求更高版本，再升级并记录。
- iOS：Flutter 3.50 的 Impeller、Xcode 工程与 CocoaPods 版本需要 macOS 验证；iOS 内购（StoreKit）必须单独过一遍。
- 桌面小组件、通知、分享、图片裁剪等原生插件需要至少一次真机/模拟器冒烟。

### 4.6 视觉与截图基线

`tool/v4/original_skin_renderer` 当前明确依赖 Flutter 3.27.3 生成视觉基线。升级后：
- 不要求该工具继续用 3.27.3 生成新基线；
- 先确认其是否仍需要保留；如需保留，单独评估并更新其 README；
- 运行时 UI 以 Android 模拟器截图和现有 widget 测试为准，不把旧基线差异当成业务回归。

### 4.7 CI 与发版流水线

需要同步修改：
- `.github/workflows/ai-eval.yml`
- `.github/workflows/beta-release.yml`
- `.github/workflows/cloud-sync-baseline.yml`
- `.github/workflows/release.yml`
- `.github/PULL_REQUEST_TEMPLATE.md`
- `tool/release/README.md`
- `README.md` / `README_EN.md` 的 Flutter 徽章与平台要求
- `qa/cloud_sync/README.md`、`test/ai_eval/README.md` 等开发说明

建议新增 `.fvmrc` 并让 CI 从版本文件读取 Flutter 版本，避免再次出现“本地 3.38、CI 3.27”的漂移。

## 5. 实施步骤

### Phase 0：文档与基线（本文件）

- [x] 提交升级前本地改动
- [x] 编写本升级文档
- [x] 记录基线版本与构建结果

### Phase 1：安装并切换 Flutter 3.50.1

```powershell
# 方式 A：升级现有 SDK（本机当前使用）
flutter upgrade
flutter --version   # 必须显示 3.50.1 / Dart 3.14.0

# 方式 B：FVM（推荐长期使用）
dart pub global activate fvm
fvm install 3.50.1
fvm use 3.50.1
fvm flutter --version
```

- [x] `flutter --version` 为 3.50.1
- [x] `flutter doctor -v` 无新增阻断项（仅有既有 adb/licenses 提示）

### Phase 2：依赖解析

```powershell
$env:PUB_HOSTED_URL = 'https://pub.dev'
flutter pub get
flutter pub upgrade
```

- [x] `pubspec.lock` 的 `sdks` 为 Dart >=3.14 / Flutter >=3.47（依赖决定；`.fvmrc` 固定 3.50.1）
- [x] hosted 包 URL 为 `pub.dev`
- [x] `pubspec.yaml` 的 `intl` 约束与 3.50 兼容

### Phase 3：代码迁移

```powershell
dart fix --dry-run
dart fix --apply
flutter analyze
```

- [x] `flutter analyze --no-pub lib test` 0 error（7 warnings / 831 info）
- [x] 记录 warning/info 数量，与升级前基线对比
- [x] 不修改业务逻辑，除非编译必须

### Phase 4：本地化与代码生成

```powershell
flutter gen-l10n
# 如 drift/build_runner 生成文件受影响：
dart run build_runner build --delete-conflicting-outputs
```

- [x] 第二次 `flutter gen-l10n` 无 diff
- [x] `lib/l10n/app_localizations*.dart` 与 `.arb` 一致
- [x] 代码生成 diff 已审查

### Phase 5：Android 构建与冒烟

```powershell
flutter build apk --debug --flavor dev
```

- [x] Debug APK 构建成功（`app-dev-debug.apk`，minSdk 24 / targetSdk 36）
- [ ] 安装到隔离模拟器/设备，包名仍为 `com.tntlikely.beecount.custom`
- [ ] 首页、记账、账本切换、设置、同步入口冒烟通过

### Phase 6：测试

```powershell
flutter test
```

- [ ] 全量测试通过，记录 passed/skipped/failed
- [ ] 失败项逐个定位；不允许用 skip 掩盖升级回归

### Phase 7：文档与 CI 收尾

- [x] 4 个 workflow 全部改为 3.50.1
- [x] `.fvmrc` 已添加（3.50.1）
- [x] README / CONTRIBUTING / PR 模板更新
- [x] `tool/release/README.md` 更新
- [x] `AUDIT_NOTES.md` 的 3.38.4 描述更新为 3.50.1

### Phase 8：最终验收

```powershell
flutter --version
flutter analyze
flutter test
flutter build apk --debug --flavor dev
git status --short
```

- [ ] 所有命令通过
- [x] 工作区干净（升级提交后）
- [x] 升级提交按逻辑拆分，提交信息为中文 Conventional Commits

## 6. 回滚方案

若升级无法在合理时间内通过：

```powershell
# 回到升级前基线（仅本地、未推送时）
git reset --hard 827c85e

# Flutter SDK 回到 3.38.4
git -C D:\Tools\FlutterSDK\flutter checkout 3.38.4
flutter --version
```

若已推送，使用 `git revert` 生成回滚提交，不强制改写远程历史。

## 7. 升级记录

| 日期 | 阶段 | 结果 | 备注 |
|---|---|---|---|
| 2026-11-28 | Phase 0 | 完成 | 已提交升级前基线 `827c85e`，并创建本文件 |
| 2026-11-28 | Phase 1 | 完成 | Flutter 3.50.1 / Dart 3.14.0 / DevTools 2.61.0 |
| 2026-11-28 | Phase 2 | 完成 | `flutter pub get` 更新 235 个依赖；lock 使用 pub.dev |
| 2026-11-28 | Phase 3 | 完成 | `flutter analyze --no-pub lib test`：0 error / 7 warning / 831 info |
| 2026-11-28 | Phase 4 | 完成 | 3.50.1 重新生成 l10n，二次生成无 diff |
| 2026-11-28 | Phase 5 | 完成 | Debug + Release APK 构建成功；Pixel 9 Pro 模拟器已安装并启动 onboarding |
| 2026-11-28 | Phase 6 | 部分通过 | 2869 passed / 5 skipped / 9 failed；详见第 8 节 |
| 2026-11-28 | Phase 7 | 完成 | CI、README、CONTRIBUTING、release 与本地化文档已更新 |
| 2026-11-28 | Phase 8 | 部分完成 | 静态检查、Android Debug/Release 构建通过；测试与 iOS 待后续 |

## 8. 验收结论

- 最终 Flutter / Dart 版本：Flutter 3.50.1 / Dart 3.14.0
- `flutter analyze --no-pub lib test`：0 error，7 warning，831 info
- `flutter test`：2869 passed / 5 skipped / 9 failed。剩余失败集中在：
  - `test/agent/tools/local_agent_tool_gateway_test.dart` 的本地日历分组（当前机器时区差异）；
  - `test/widgets/v4_cloud_configuration_test.dart` 的 MockClient 连接测试（2 项）；
  - `test/widgets/v4_home_binding_test.dart` 的键盘高度测试（1 项）；
  - `test/widgets/v4_line_icon_assets_test.dart` 的图标资产白名单（1 项）；
  - `test/widgets/v4_maintenance_test.dart` 的 4 项并行运行失败（该文件单独运行 48 项全部通过）。
- Android 构建：`flutter build apk --debug --flavor dev --no-pub` 成功；`flutter build apk --release --flavor prod` 成功（`app-prod-release.apk` 53.8 MB）；包名 `com.tntlikely.beecount.custom`，minSdk 24，targetSdk 36。
- Android 冒烟：Pixel 9 Pro 模拟器安装 Debug APK，App 正常启动到语言选择 onboarding，无崩溃日志。
- iOS 验证：未在 Windows 本机执行，必须在 macOS CI/真机验证 Xcode 26.3、CocoaPods 1.16.2 与 StoreKit。
- 已知遗留问题：
  - Flutter 3.50 将 `package:flutter/material.dart` 标记为弃用，迁移到 `material_ui` 是后续独立任务；
  - 全量测试剩余 9 项主要是 Windows 时区、MockClient 时序、并行测试隔离和图标资产白名单问题；
  - Flutter 3.50 对 Kotlin Gradle Plugin 的迁移警告（插件侧尚未全部支持 Built-in Kotlin），当前构建仍可通过；Release 构建需 JDK 21。