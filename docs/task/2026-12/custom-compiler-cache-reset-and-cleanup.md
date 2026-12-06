# CustomCompilerManager Cached HTTP Reset and Cleanup Fix (FIX-17 / M2-05)

## Goal

Fix two `develop/4.0` regressions in `CustomCompilerManager`:
1. Prevent asynchronous `downloadCompilers()` from tearing down live loaded compilers, closing their `URLClassLoader` mid-compilation, and dropping local-path custom compiler JARs when HTTP JARs are already cached or fail MD5/download checks.
2. Ensure `clearLoadedCompilers()` and lifecycle transitions (`init()`, `close()`, JAR list updates) always close the child `URLClassLoader` and reset internal state even if a custom compiler's `Disposable.dispose()` throws.

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/compiler/custom/CustomCompilerManager.kt`
- `main/src/test/java/com/sickworm/intellij/jugg/project/runtime/ProjectCustomConfigurationFlowTest.kt`
- `docs/ai/02_compile_custom_ui.md`

## Root Cause & Approach

### Root Cause
1. In `CustomCompilerManager.downloadCompilers()`, any `http`-prefixed `CustomCompilerInfo` unconditionally set `isNeedReset = true` and called `resetCompilerJars()` even when `downloadCompiler()` returned early because the JAR was already cached on disk (or failed download / MD5 verification). `resetCompilerJars()` then unconditionally called `clearLoadedCompilers()` (disposing live `compilerScope` and closing `URLClassLoader` mid-compilation) and overwrote `customCompilerJars` with only `customCompilerDir/*.jar`, dropping any configured local-path JARs.
2. In `CustomCompilerManager.clearLoadedCompilers()`, `compilerScope?.let(Disposer::dispose)` ran before resetting `compilerScope`, `customCompilers`, `compilersInitialized`, and calling `closeClassLoader()`. Any exception thrown from a compiler's `dispose()` leaked the open `URLClassLoader` and left disposed compiler instances cached with `compilersInitialized = true`.

### Minimal Fix
- Change `downloadCompiler(customCompilerInfo)` to return `Boolean` (`true` only when a missing JAR is newly downloaded and passes MD5 verification) and set `isNeedReset = true` in `downloadCompilers()` only when `downloadCompiler(it)` returns `true`.
- In `resetCompilerJars()`, re-resolve `updatedJars = customCompilerConfigs.mapNotNull { updateCustomCompiler(it) }` (preserving both local-path and cached/downloaded HTTP JARs) and only invoke `clearLoadedCompilers()` and update `customCompilerJars` when `customCompilerJars != updatedJars`.
- In `clearLoadedCompilers()`, clear `compilerScope`, `customCompilers`, and `compilersInitialized` up front and wrap `scope?.let(Disposer::dispose)` in `try/finally` so `closeClassLoader()` always runs; in `closeClassLoader()`, clear `classLoader` before closing and contain auxiliary close exceptions locally via `logger.warn`.
- Wrap state transitions around `clearLoadedCompilers()` (`updateCustomCompilers`, `setCustomCompilerJars`, `resetCompilerJars`, `init`, `close`) in `try/finally` so manager state remains consistent when disposal throws.
- Synchronize `docs/ai/02_compile_custom_ui.md` with the updated reset and disposal behavior.

## TDD Verification

### Red (before production fix)
- Command:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
    ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.runtime.ProjectCustomConfigurationFlowTest' --no-daemon
  ```
- Result: 6 tests completed, 3 failed (all 3 new regression tests failed on expected root-cause assertions):
  - `cached http custom compiler refresh keeps live compiler classloader and local jar`: `AssertionError: Cached HTTP compiler must not be disposed mid-compile`
  - `missing http custom compiler download reloads only on valid download and preserves local jar`: `AssertionError: MD5-mismatched download must not dispose live compiler`
  - `disposing custom compiler failure still closes classloader and resets state`: `AssertionError: URLClassLoader must be closed even when Disposer.dispose() throws expected null, but was:<jar:file:.../throwing-dispose.jar!/throwing-dispose-marker.txt>`

### Green (after production fix)
- Command:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
    ./gradlew :main:test \
      --tests 'com.sickworm.intellij.jugg.project.runtime.ProjectCustomConfigurationFlowTest' \
      --tests 'com.sickworm.intellij.jugg.project.CustomConfigManagerTest' \
      :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon
  ```
- Result: `BUILD SUCCESSFUL` — `ProjectCustomConfigurationFlowTest` (6/6 passed), `CustomConfigManagerTest` (2/2 passed), and cross-module Kotlin compilation (`:main`, `:idea`, `:cmd_line`) all succeeded.

## Remaining Work

None. All scoped tests and cross-module compile checks pass.
