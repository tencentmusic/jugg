# aapt2-inclink 版本目录隔离与按需释放方案

## 背景与问题

Windows 上同时运行多个 Android Studio 进程（或残留 `aapt2-inclink.exe` 进程）时，`~/.jugg/resources/tools/windows/aapt2-inclink.exe` 会被正在运行的 `aapt2 daemon` 占用。新启动的 IDE 首次执行 `Aapt2DaemonInvoker.getEmbeddedAapt2()` 时，`Files.move(temporary, target, REPLACE_EXISTING)` 抛出 `AccessDeniedException`，导致 `JuggCompiler` 初始化失败并降级全量 Gradle 构建。

同时，当两个 Android Studio 进程携带不同版本的内置 `aapt2-inclink` 时，共用固定路径还存在跨版本相互覆盖问题。

## 已确认方案

1. **按内置版本常量分目录隔离（保持进程名稳定）**：
   - 在 `Aapt2DaemonInvoker` 中维护内置 `EMBEDDED_AAPT2_VERSION` 常量（当前 `"2.19.16"`，后续更新内置二进制时同步升级）。
   - 本地释放路径调整为 `~/.jugg/resources/tools/{darwin,linux,windows}/<version>/aapt2-inclink(.exe)`，保留固定 basename 以兼容安全软件进程白名单，同时彻底隔离不同版本。
2. **已存在即复用，无需覆盖与 SHA-256 校验**：
   - 目标文件已存在且具备执行权限（`isRegularFile && (canExecute || setExecutable(true))`）时直接返回，不再重复写入或覆盖，从根本上避免 Windows 多 IDE 占用冲突。
   - 仅在首次释放时写同目录 `.tmp` 临时文件 -> `setExecutable(true)` -> `Files.move(temporary, target, REPLACE_EXISTING)`；若双 IDE 并发首次释放导致 `move` 抛 `IOException` 但目标已就绪则直接复用；`finally` 清理 `.tmp` 为 best-effort。
3. **不自动清理历史版本目录**：
   - 单平台体积仅 4–7 MB 且更新频率低，不执行跨进程自动清理，避免误删其他 IDE 进程已缓存但尚未启动 daemon 的版本目录。

## 实施范围

- `main/src/main/java/com/sickworm/intellij/jugg/aapt2/Aapt2DaemonInvoker.kt`
- `main/src/test/java/com/sickworm/intellij/jugg/aapt2/EmbeddedAapt2Test.kt`
- `docs/ai_knowledge/02_compile_resource.md` §4.2
- Wiki 无需修改（无新增用户操作或配置项，进程文件名保持不变）。

## 验证结果

- 失败证据：用户报告 `9ded76cf` 现场日志中，`Aapt2DaemonInvoker` 覆盖被占用的 `aapt2-inclink.exe` 抛出 `AccessDeniedException`。
- L1 owner `EmbeddedAapt2Test` 通过：
  - 独立 JVM 首次释放至 `<version>/aapt2-inclink(.exe)`，校验稳定进程名、内容完整、具备执行权限，且历史版本目录不被清理。
  - 独立 JVM 再次启动时直接复用已有文件，不触发覆盖（文件 `lastModifiedTime` 保持不变）。
- `./gradlew :idea:compileKotlin` 与 `git diff --check` 通过。
- 未完成验证：Windows 真机双 IDE 进程并发占用 `aapt2-inclink.exe` 实测（当前开发机为 macOS）。
