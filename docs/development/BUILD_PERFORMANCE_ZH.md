# BeeCount 本机构建提速记录（2026-11-29）

## 结论：之前为什么慢

1. **Flutter 镜像下载卡死（最主要）**
   - 环境变量 `FLUTTER_STORAGE_BASE_URL=https://storage.flutter-io.cn`。
   - 实测同一条 `arm64_v8a_debug` 引擎包：官方 `storage.googleapis.com` 约 **4.6 MB/s**；镜像下载到 24.8 MB 后 **10 分钟没有任何进展**。
   - Gradle 一直卡在 `assembleDevDebug`，看起来像“编译阻塞”，实际是在等下载。
2. **每次 Debug 都打全部 ABI**
   - 未设置 `BEECOUNT_APK_ABI` 时，`flutter build apk --debug --flavor dev` 会产出 arm64-v8a、armeabi-v7a、x86_64 和 universal 四个包，`outputs` 目录重复占用约 1.3 GB。
   - Debug 引擎本身包含约 384 MB 的 `libflutter.so` 和 264 MB 的 Vulkan validation layer，多 ABI 打包会把这些内容反复复制。
3. **Kotlin 增量编译被关闭**
   - `kotlin.incremental=false` 是之前为了绕过 Kotlin 2.4.20 + AGP 9.3.1 的
     `Could not close incremental caches` 报错而保留的。开启后 13 个插件模块会全部报错，
     本机暂时不能改成 `true`。2026-11-29 已把相关目录加入火绒信任区后复测，仍稳定复现，确认不是杀软锁文件，而是 Kotlin/Gradle 组合的兼容问题。
4. **Gradle 没有并行和构建缓存**
   - `org.gradle.parallel`、`org.gradle.caching` 均未开启。
5. **缓存和临时文件长期堆积**
   - Gradle home 一度 **17.9 GB**，其中 `caches/8.13` 5.3 GB、`caches/9.5.0/transforms` 6.7 GB；
   - `.gradle/.tmp` 里有 **745.6 MB** 下载失败的残片；
   - 项目 `build/` 3.1 GB、`.dart_tool/` 1.4 GB，含多份旧 `flutter_build` 缓存。

## 已做的调整

- `android/gradle.properties`
  - `-Xmx6G -XX:MaxMetaspaceSize=2G -XX:ReservedCodeCacheSize=512m -XX:+UseParallelGC`
  - `android.enableJetifier=false`（全部依赖已是 AndroidX）
  - `org.gradle.parallel=true`
  - `org.gradle.caching=true`
  - 保留 `kotlin.incremental=false`，并注明原因。
- 新增 `scripts/dev-build.ps1`
  - 自动使用官方 Flutter 存储源和 pub.dev；
  - 按 `-Abi` 设置 `BEECOUNT_APK_ABI`（arm64-v8a / x86_64 / armeabi-v7a），只打一个目标 ABI 的 Debug APK；
  - 模拟器用 `-Abi x64`。
- 新增 `scripts/dev-run.ps1`
  - 日常调试直接热重载，不走完整 APK 打包。
- 定向清理了约 **10 GB** 过期缓存/产物：Gradle 8.13 缓存与发行版、旧 Flutter 引擎包、
  745 MB 下载残片、旧 `flutter_build` 缓存、重复 APK、旧 Dart SDK 等。

## 以后怎么用

```powershell
# 日常改代码：启动一次，之后按 r 热重载（最快）
.\scripts\dev-run.ps1

# 需要可安装的 Debug APK（真机 arm64）
.\scripts\dev-build.ps1

# 需要 x86_64 模拟器包
.\scripts\dev-build.ps1 -Abi x64

# 只跑相关单测，不构建 APK
flutter test test/<相关文件>.dart
```

## 实测

| 场景 | 优化前 | 优化后 |
| --- | --- | --- |
| 增量 Debug 构建 | 卡死 10 分钟以上（镜像下载） | 热构建 **15-18 秒** |
| 改一行 Dart 后完整 Debug APK | 2 分钟以上 | **约 46 秒** |
| 清理后首次冷构建 | - | 约 3.5 分钟（一次性） |
| Debug APK 数量 | 4 个 + universal，最大 155 MB | 1 个目标 ABI，arm64 约 127 MB |

> 热重载仍是最快的调试方式；`flutter build apk` 每次都会重新编译 Dart kernel，
> 不适合每改一行就跑一次。

## 火绒信任区（已完成）

已把以下目录加入 **火绒 → 防护中心 → 信任区**：

- `D:\Project\from-github\BeeCount`
- `D:\Tools\.gradle`
- `D:\Tools\FlutterSDK`
- `D:\Tools\Android\Sdk`
- `D:\Tools\JDK21`
- `C:\Users\LUYUAN\AppData\Local\Pub\Cache`

这能减少文件扫描和锁竞争，但复测证明它不能修复上面的 Kotlin 增量缓存 bug。
`kotlin.incremental=false` 仍需保留。

## 注意

- **不要随手 `flutter clean`**：会清掉 `build/` 和 `.dart_tool/`，下一次全量构建 3 分钟起步。
  确实需要清理时，按本文的“缓存和临时文件”清单做定向删除。
- Release 构建仍使用原来的多 ABI 逻辑，不受 `scripts/dev-build.ps1` 影响。
- `kotlin.incremental=false` 在本机是兼容性设置，不要直接删；除非先给火绒加信任区并重新验证。