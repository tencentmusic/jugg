# Preserve Embedded Standalone Bundle Across Compatible Hot Updates

## Goal

Prevent `IdeaHotUpdateCoordinator.installPlugin` from wiping `plugins/jugg/standalone/jugg-standalone-*.zip` on IDE restart when `updateResult.standaloneBundleCandidate == null`, while keeping the preserved embedded standalone bundle 100% restorable against the updated `plugins/jugg/lib/*.jar`.

## Scope

- `idea/src/main/java/com/sickworm/intellij/jugg/ide/logic/StandaloneEmbeddedBundle.kt`
- `idea/src/main/java/com/sickworm/intellij/jugg/server/IdeaHotUpdateCoordinator.kt`
- `idea/src/test/java/com/sickworm/intellij/jugg/ide/logic/StandaloneEmbeddedBundleTest.kt`
- `idea/src/test/java/com/sickworm/intellij/jugg/server/IdeaHotUpdateCoordinatorTest.kt`

Out of scope:
- `downloadAndInstallUpdate` / `checkUpdates()` reinstall failure UI handling (`M6-09` Sub-claim 2, pre-existing on `main`).
- Reinstall candidate `createDeltaBundle` exception propagation (`M6-09` Sub-claim 3).

## Root Cause & Approach

1. `JuggHotUpdateManager.prepareUpdate` always sets `standaloneBundleCandidate = null` for compatible hot updates (`isNeedReinstall == false`) and for reinstall updates without `standaloneBundleFileInfo`.
2. `IdeaHotUpdateCoordinator.installPlugin` unconditionally builds a plugin ZIP containing only `jugg/lib/*.jar` when `standaloneBundleCandidate == null` and schedules `PluginInstaller.installAfterRestart`. On the next IDE restart, IntelliJ replaces `plugins/jugg/` with that ZIP, permanently deleting `plugins/jugg/standalone/jugg-standalone-*.zip` so subsequent `StandaloneBundleInstallService.install()` / `installIfNeeded()` calls fail with `Jugg standalone Bundle is missing`.
3. Raw-copying the old `jugg-standalone-*.zip` is also broken because the embedded bundle is a SHA-256 delta trimmed against the *old* `plugins/jugg/lib/*.jar`; any updated JAR in the new `jugg/lib/` breaks `StandaloneEmbeddedBundle.restoreSharedJars`.
4. Minimal fix:
   - Add `StandaloneEmbeddedBundle.recreateDeltaBundle(sourceBundle, sourcePluginLibDir, targetSharedJarFiles, targetBundle)` to rebuild an existing embedded bundle against the new plugin JAR set: JARs matching new `jugg/lib/` hashes are omitted, JARs still present and required are verified and copied, and previously omitted JARs whose hashes no longer match the new `jugg/lib/` are restored from `sourcePluginLibDir` with SHA-256 verification.
   - Extract `IdeaHotUpdateCoordinator.buildPluginInstallZip` to reuse `createDeltaBundle` when `standaloneBundleCandidate != null`, or locate and re-delta the existing `pluginPath/standalone/jugg-standalone-*.zip` via `recreateDeltaBundle` when `standaloneBundleCandidate == null`.
   - When `standaloneBundleCandidate == null` and an existing embedded bundle cannot be reconstructed, fail closed inside `installPlugin` (delete partial ZIP, log the error, and return `false`) rather than scheduling a destructive `installAfterRestart` that wipes `plugins/jugg/standalone/`.

## TDD Verification

### Red (before production fix)

Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.server.IdeaHotUpdateCoordinatorTest' --no-daemon
```

Result (`5 tests completed, 3 failed`):
- `compatible hot update preserves and re-deltas existing embedded standalone bundle when shared jars change`: `AssertionError: expected:<[jugg-standalone-4.0.0.zip]> but was:<[]>`
- `consecutive compatible hot updates keep embedded standalone bundle restorable`: `AssertionError: Expected value to be true.`
- `compatible hot update fails instead of wiping embedded bundle when old shared jar is unavailable`: `AssertionError: Expected an exception of class java.lang.IllegalStateException to be thrown, but was completed successfully.`

### Green (after production fix)

Commands:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.server.IdeaHotUpdateCoordinatorTest' --tests 'com.sickworm.intellij.jugg.ide.logic.StandaloneEmbeddedBundleTest' --tests 'com.sickworm.intellij.jugg.ide.logic.StandaloneBundleInstallServiceTest' --tests 'com.sickworm.intellij.jugg.ide.logic.MarketplaceCompatibilityArchitectureTest' :main:test --tests 'com.sickworm.intellij.jugg.server.JuggHotUpdateManagerTest' :idea:compileKotlin :main:compileKotlin :cmd_line:compileKotlin --no-daemon
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.loader.JuggHotUpdateBootstrapTest' --tests 'com.sickworm.intellij.jugg.loader.JuggHotUpdateClassLoaderArchitectureTest' --no-daemon
```

Result:
- `IdeaHotUpdateCoordinatorTest`: 5/5 passed
- `StandaloneEmbeddedBundleTest`: 4/4 passed
- `StandaloneBundleInstallServiceTest`: 6/6 passed
- `MarketplaceCompatibilityArchitectureTest`: 1/1 passed
- `JuggHotUpdateManagerTest`: 13/13 passed
- `JuggHotUpdateBootstrapTest` & `JuggHotUpdateClassLoaderArchitectureTest`: all passed
- `:idea:compileKotlin`, `:main:compileKotlin`, `:cmd_line:compileKotlin`: BUILD SUCCESSFUL

## Remaining Work

None.
