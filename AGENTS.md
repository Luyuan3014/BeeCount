# Agent Instructions

## Localization

- When adding or changing source strings, update the corresponding Traditional Chinese entries (`app_zh_TW.arb`) in the same change.
- Add or change Korean (`app_ko.arb`) and Russian (`app_ru.arb`) translations only when the user explicitly asks.
- Default localization verification covers Simplified Chinese, Traditional Chinese, and English. Run Korean or Russian localization checks only when the user explicitly asks. This applies to automated tests, manual QA, and screenshots.
- These instructions apply to agent work. Follow the project's localization generator and fallback behavior for untranslated entries.

## Git Workflow

- Commit messages must follow the project's Conventional Commits format and use Chinese for the subject and body.
- Pull request titles and descriptions must use Chinese. PR titles must follow the same Conventional Commits format as commit messages.

## Local Device Data

- Never run Flutter integration tests against the user's installed app package. Flutter uninstalls the application when integration tests finish, deleting its local data.
- Device integration tests must use a separate application ID or bundle ID, verified from the built artifact before installation. Otherwise use unit/widget tests and normal app runs.
- Preserve a private backup of the device database, preferences and attachments before any operation that can reinstall, clear or replace the app. Do not print credentials or commit backups.

## Build Speed

- 日常改代码用 `.\scripts\dev-run.ps1` 热重载；不要每次改动都执行 `flutter build apk`。
- 需要可安装的 Debug APK 时用 `.\scripts\dev-build.ps1`（默认 arm64 单 ABI）；模拟器用 `-Abi x64`。
- 不要执行 `flutter clean`。需要清理时按 `docs/development/BUILD_PERFORMANCE_ZH.md` 做定向清理。
- `android/gradle.properties` 中的 `kotlin.incremental=false` 是本机 Kotlin 2.4.20/AGP 9.3.1 的兼容设置；即使火绒信任区已加、`in-process` 也仍报 `Could not close incremental caches`，不要移除。

## Delivery Workflow

处理 BeeCount 项目开发任务时，先读取 [开发流程](.agents/skills/beecount-delivery/SKILL.md) 并按任务授权分流。用户指定单独阶段时从对应 Skill 开始，实质 UI 改动先出 HTML。
