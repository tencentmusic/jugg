# Hot-Update Transitive Bridge ClassLoader Pinning Fix

## Goal

Prevent JVM `LinkageError` and `ClassCastException` under IDEA hot update when hot-updated classes implement or invoke host-pinned bridge contracts (`IPlatformApi`, `IDeviceAdb`, `McpJsonRpcResponse`, `IJuggManagerCaller`, `AndroidTestRunSpec`).

## Scope

- `idea/src/ide_entry/java/com/sickworm/intellij/jugg/loader/JuggLoader.kt`
- `idea/src/test/java/com/sickworm/intellij/jugg/loader/JuggHotUpdateClassLoaderArchitectureTest.kt`
- `idea/src/test/java/com/sickworm/intellij/jugg/server/HotUpdateBridgeChildCaller.kt`

## Root Cause & Approach

### Root Cause
1. `JuggLoader.hostPlatformBridgeClassNames` walked only one hop of `IPlatformApi::class.java.methods` return and parameter types (`RuntimeInfo`, `IDeviceAdb`, `McpJsonRpcRequest`, `McpJsonRpcResponse`) and did not follow transitive contract types, generic type arguments, supertypes, constructors, fields, or enclosing/nested classes.
2. Under parent-last `JuggPriorityURLClassLoader`, hot-update JARs (`interface-*.jar`, `main-*.jar`, `kotlin-stdlib-*.jar`) loaded duplicate `Class` definitions for transitive contract types while host-pinned bridge classes resolved them from `originClassLoader`:
   - `IDeviceAdb.getDeployArch(String): Deploy.Arch` (`com.sickworm.intellij.jugg.deploy.api.Deploy$Arch`, `Deploy`, `kotlin.enums.EnumEntries`)
   - `IDeviceAdb.execAdbShellCmdStreaming(...)` (`kotlin.jvm.functions.Function0`, `kotlin.Function`, `kotlin.Unit`)
   - `McpJsonRpcResponse.error` (`com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcError`)
   - `AndroidTestRunSpec.testFilters` / `extraArgs` (`com.sickworm.intellij.jugg.deploy.instrument.TestFilter`, `kotlin.Pair`)
3. `JuggLoader` matched `canNotHotUpdateClass` with raw `className.startsWith(it)`, which could accidentally pin unrelated sibling classes sharing a name prefix (e.g., `McpJsonRpcErrorResponse` matching `McpJsonRpcError`, or `kotlin.jvm.functions.Function10` matching `Function1`).

### Minimal Fix
- Replace the 1-hop reflection loop in `JuggLoader.kt` with a BFS transitive closure (`collectHostBridgeClassNames`) starting from host bridge roots (`PlatformApi`, `IPlatformApi`, `IdeaPlatformApi`, `IJuggManagerCaller`, `IJuggManagerCreator`, `AndroidTestRunSpec`, `JuggGlobalPathManager`, `JuggProcessLease`).
- Traverse `com.sickworm.intellij.jugg.*` and `kotlin.*` types across public/protected methods, constructors, non-synthetic fields, exception types, generic type arguments/wildcards/bounds (cycle-safe for F-bounded generics such as `Enum<E extends Enum<E>>`), supertypes/interfaces, and enclosing/nested classes, without pinning hot-updatable business classes.
- Extract `JuggLoader.shouldUseOriginClassLoader(className)` and tighten pinned-class matching to `className == it || className.startsWith("$it\$")`.

## TDD Verification

### Phase A — Red (Before Production Fix)
Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.loader.JuggHotUpdateClassLoaderArchitectureTest' --no-daemon
```
Observed failure (5 tests completed, 3 failed):
- `platform bridge stays in host classloader`: `AssertionError: Transitive platform bridge contract types are not host loaded: [com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcError, com.sickworm.intellij.jugg.deploy.api.Deploy, com.sickworm.intellij.jugg.deploy.api.Deploy$Arch, com.sickworm.intellij.jugg.deploy.instrument.TestFilter, kotlin.Function, kotlin.Pair, kotlin.Unit, kotlin.enums.EnumEntries, kotlin.jvm.functions.Function0, kotlin.jvm.internal.markers.KMappedMarker]`
- `child runtime links IDeviceAdb transitive types without LinkageError`: `java.lang.LinkageError: loader constraint violation: loader com.sickworm.intellij.jugg.loader.JuggPriorityURLClassLoader wants to load interface kotlin.jvm.functions.Function0`
- `child runtime links McpJsonRpcError and TestFilter without LinkageError`: `java.lang.LinkageError: loader constraint violation: when resolving method 'void com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcResponse.<init>(...)' ... have different Class objects for the type com/sickworm/intellij/jugg/ai/mcp/McpJsonRpcError`

### Phase B — Green (After Production Fix)
Commands:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :idea:test \
  --tests 'com.sickworm.intellij.jugg.loader.JuggHotUpdateClassLoaderArchitectureTest' \
  --tests 'com.sickworm.intellij.jugg.loader.JuggHotUpdateBootstrapTest' \
  :idea:compileKotlin --no-daemon

JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :idea:test \
  --tests 'com.sickworm.intellij.jugg.ide.logic.MarketplaceCompatibilityArchitectureTest' \
  :idea:compileKotlin --no-daemon
```
Observed result:
- `JuggHotUpdateClassLoaderArchitectureTest`: 5/5 passed (0 failed, 0 skipped)
- `JuggHotUpdateBootstrapTest`: 2/2 passed (0 failed, 0 skipped)
- `MarketplaceCompatibilityArchitectureTest`: passed
- `:idea:compileKotlin`: passed

## Remaining Work

- Optional follow-up after merging review PRs: update wording in `docs/ai/05_utilities.md` and `docs/ai/98_code_map.md` from "direct Jugg descriptor types" to "transitive Jugg/Kotlin bridge contract types".
