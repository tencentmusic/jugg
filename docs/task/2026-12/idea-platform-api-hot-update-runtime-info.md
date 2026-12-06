# Read Active Hot-Update Runtime Info in `IdeaPlatformApi` (`FIX-35` / `M6-04`)

## Goal
Ensure host-pinned `IdeaPlatformApi.getRuntimeInfo()` reports the `Version` and `Compile-Timestamp` from the active hot-update classloader's `META-INF/JUGG_PLUGIN_INFO.MF` (with graceful fallback to the embedded plugin manifest) instead of caching the embedded `originClassLoader` manifest.

## Scope
- `main/src/main/java/com/sickworm/intellij/jugg/runtime/PluginInfoReader.kt`: add `ClassLoader`- and `Manifest`-parameterized `readManifest`, `getPluginVersion`, and `getPluginCompileTimestamp` helpers while preserving zero-arg lazy APIs.
- `idea/src/ide_entry/java/com/sickworm/intellij/jugg/loader/JuggLoader.kt`: track the active runtime classloader (`@Volatile private var activeClassLoader`), expose `JuggLoader.getClassLoader()`, and reset to `originClassLoader` on embedded fallback.
- `idea/src/main/java/com/sickworm/intellij/jugg/ide/logic/IdeaPlatformApi.kt`: keep `IdeaPlatformApi` host-pinned in `originClassLoader` (preserving `JuggHotUpdateClassLoaderArchitectureTest`) while resolving `RuntimeInfo` from `JuggLoader.getClassLoader()` (cached per active `ClassLoader` instance, falling back to `IdeaPlatformApi::class.java.classLoader` if the child classloader lacks a non-empty manifest).
- Regression tests:
  - `main/src/test/java/com/sickworm/intellij/jugg/runtime/PluginInfoReaderTest.kt` (L1)
  - `idea/src/test/java/com/sickworm/intellij/jugg/ide/logic/IdeaPlatformApiTest.kt` (L2)
  - `idea/src/test/java/com/sickworm/intellij/jugg/loader/JuggHotUpdateClassLoaderArchitectureTest.kt` + `idea/src/test/java/com/sickworm/intellij/jugg/server/HotUpdateRuntimeInfoChildCaller.kt` (L2 dual-classloader contract)

## Root Cause & Approach
Commit `86f8fe39d` pinned `IdeaPlatformApi`, `PlatformApi`, and `IPlatformApi` to `originClassLoader` via `JuggLoader.hostPlatformBridgeClassNames` so `McpLocalServer` and hot-updated runtimes share one platform bridge. Because `IdeaPlatformApi.runtimeInfoValue` lazily invoked `PluginInfoReader.getPluginVersion()` and `PluginInfoReader.getPluginCompileTimestamp()`, those calls resolved `PluginInfoReader` inside `originClassLoader` and permanently cached the embedded plugin manifest. After a compatible hot update, `JuggServer.version`, `SettingsMcpToolAction`, `VersionMcpToolAction`, telemetry, and runtime locks continued seeing the stale embedded version and build time.

Fixing this cleanly without unpinning `IdeaPlatformApi` or introducing cross-classloader constructor mismatches:
1. `PluginInfoReader` reads `META-INF/JUGG_PLUGIN_INFO.MF` from an explicit `ClassLoader` (`readManifest`, `getPluginVersion`, `getPluginCompileTimestamp`).
2. `JuggLoader` records the active classloader on hot-update/embedded activation and embedded fallback, exposing `JuggLoader.getClassLoader()`.
3. `IdeaPlatformApi.getRuntimeInfo()` reads the manifest from `JuggLoader.getClassLoader()` (falling back to `IdeaPlatformApi::class.java.classLoader` when absent/empty) and caches the computed `RuntimeInfo` keyed by active `ClassLoader` identity so reloads immediately refresh without per-call JAR I/O.

## TDD Verification
- **RED (unmodified production code)**:
  - Command: `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.loader.JuggHotUpdateClassLoaderArchitectureTest' --no-daemon`
  - Failure: `host-pinned IdeaPlatformApi returns hot-updated runtime version and buildTime FAILED` with `org.junit.ComparisonFailure: expected:<4.0.[99]> but was:<4.0.[6-bugfix_idea-platform-api-hot-update-runtime-info-SNAPSHOT]>` (child `PluginInfoReader` read `4.0.99`, while host-pinned `IdeaPlatformApi.getRuntimeInfo()` returned the stale embedded version).
- **GREEN (after minimal fix)**:
  - Command: `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.runtime.PluginInfoReaderTest' --tests 'com.sickworm.intellij.jugg.ai.mcp.actions.VersionMcpToolActionTest' :idea:test --tests 'com.sickworm.intellij.jugg.loader.JuggHotUpdateClassLoaderArchitectureTest' --tests 'com.sickworm.intellij.jugg.loader.JuggHotUpdateBootstrapTest' --tests 'com.sickworm.intellij.jugg.ide.logic.IdeaPlatformApiTest' --tests 'com.sickworm.intellij.jugg.deploy.run.applychanges.JuggDeployerInstallTest' :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest' :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon`
  - Result: `BUILD SUCCESSFUL` — 61 tests passed (0 failed, 0 skipped) across `PluginInfoReaderTest` (2), `VersionMcpToolActionTest` (6), `JuggHotUpdateClassLoaderArchitectureTest` (4), `JuggHotUpdateBootstrapTest` (2), `IdeaPlatformApiTest` (3), `JuggDeployerInstallTest` (26), and `StandaloneRuntimeTest` (18), plus `:main`, `:idea`, and `:cmd_line` Kotlin compilation.

## Remaining Work
- None. Note that because `IdeaPlatformApi.kt` and `JuggLoader.kt` are host-loaded (`REINSTALL_FILES` / `REINSTALL_PREFIXES`), the release shipping this fix requires a plugin reinstall so the updated host bridge takes effect for subsequent compatible hot updates.
