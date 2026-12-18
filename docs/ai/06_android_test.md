# Android Instrumentation Tests

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope

Covers app and library `androidTest` execution: build scope, synthetic test modules, APK identity and ownership, library Test APK backfill, deploy-vs-test commit separation, instrumentation parsing, and logcat attribution. Verification policy and targeted test commands live in `06_testing.md`.

Entry points (full paths in `98_code_map.md`):
- Build & model: `BuildTarget`, `JuggCompilerHelper`, `GradleProjectInfoReader`, `IdeaProjectModelSource`, `ModulePathMergePolicy`, `KotlinCompilerInvoker`.
- APK identity & backfill: `ApkInfoReader`, `AndroidTestTargetResolver`, `AndroidTestApkSelector`, `LibraryTestApkBackfillHelper`, `LibraryTestApkBuildHistory`, `ModuleApkBelongsUtils`, `AndroidTestPackageDeployPolicy`.
- Run & results: `JuggAndroidTestRunConfiguration`, `JuggAndroidTestLineMarkerContributor`, `JuggConfigurationRunner`, `StandaloneConfigurationRunner`, `TestLauncher`, `InstrumentationSmRunnerBridge`, `AndroidTestLogAttributor`.

## 2. Build Scope, Synthetic Modules, and Classpath

- **`BuildTarget.ANDROID_TEST` vs `AndroidTestRunSpec`**: `BuildTarget.ANDROID_TEST` compiles app + androidTest sources, whereas `AndroidTestRunSpec` requests instrumentation **for this Run**. An App Run with `enableAndroidTest` maintains both baselines while still launching the app when `runSpec == null`.
  - No-change direct-deploy requires **both** `ANDROID_TEST` and nonnull `runSpec` (target alone never turns an App Run into a test run). Changing target or missing `full_build_info.json` forces a full Gradle build so cross-scope outputs are not reused.
- **Full-build init script & history replay**: Prepends same-variant `assemble<Variant>AndroidTest` and passes `-Pjugg.buildTarget=ANDROID_TEST`. Requires app APK + app Test APK; missing optional library Test APKs do not fail the build.
  - App Test APK path derives from actual app output path (with module build-dir fallback) without rewriting Run config. Recent library backfill history replays up to 3 same-variant tasks from the last 30 days on `ANDROID_TEST` full builds (`APP` builds skip them).
- **Synthetic `.androidTest` `ModuleInfo`**: Emitted only for `ANDROID_TEST` with its own source roots and `<ownerVariant>AndroidTest` build paths. `ModuleInfo.isAndroidTestModule` requires a valid `instrumentationTargetPackage` (the `.androidTest` suffix is only a candidate).
  - Under `APP`, IDE and Gradle test modules are excluded; under `ANDROID_TEST`, IDE candidates supply early source roots while nonempty Gradle fields win (IDE data must supply valid test & target package IDs; saved Test APK manifests do not backfill missing model fields).
- **Local target-switch compensation**: On the first **local** target switch after a successful full build, `JuggCompilerHelper` merges a `localFetch` model for the new target before deploy (not performed for remote compile).
- **Classpath & Kotlin `internal` friend visibility**:
  - Test-variant aggregate `R.jar` precedes owner `R.jar` on source classpath (resolves full-build test resources; incremental androidTest resources and `androidTestAnnotationProcessor`/`androidTestKapt` remain unsupported).
  - `KotlinCompilerInvoker` preserves test-baseline friend paths and grants `internal` visibility **only** to the direct same-module-root main owner whose variant matches `${ownerVariant}AndroidTest`; other dependency modules stay ordinary classpath (`KotlinAndroidTestInternalCompileTest`).
  - Zero-change reruns skip Kotlin/D8 and proceed to deploy while still carrying any pending staged outputs.

## 3. APK Identity, Ownership, Backfill, and Commit Separation

- **`ApkInfoReader`**: Identifies Test APKs solely from manifest `<instrumentation>` metadata (`instrumentationTargetPackage` sets `isTestApk=true`, `instrumentationRunner` supplies default runner). Paths and filenames are never identity evidence.
- **`AndroidTestTargetResolver`**: Requires `sourcePath` to be an existing file under exactly one androidTest source root, mapping deterministically to one Test APK. Absent `sourcePath` picks the first Test APK (only when ambiguity is acceptable); missing or ambiguous matches fail explicitly.
- **APK ownership (`getAllBelongsApk()` / `targetApkPaths`)**: Other-targeting app androidTest belongs to the target app's runtime APK; self-targeting library test (`applicationId == instrumentationTargetPackage`) belongs to its own Test APK; ordinary library code can belong to both (`getBelongsApk()` is the legacy single-APK view).
- **`LibraryTestApkBackfillHelper` (shared in `main`)**: Runs only for source-anchored self-targeting library runs missing a Test APK (never app-style other-targeting Test APKs). Builds `:<module>:assemble<Variant>AndroidTest`, validates against `sourcePath`, writes history (task/time/output pattern—does **not** prove install succeeded), installs full APK, and updates APK lists + overlay history.
  - **Diagnostic & backfill traps**: the balloon reads `Library Test APK missing. Run Gradle compile once to build the test APK.` even though this branch auto-builds. `LibraryTestApkBackfillHelper.createBackfillOptions()` must set `isCleanupFetchedApks=false` (`BuildTarget.APP`), or backfill prunes fetched main app APKs (`FileNotFoundException`). `inferLibraryTestApkHistoryBuildVariant()` infers history variant by longest app-task `variant.camelCompat` and returns `null` on ambiguity (fail-closed).
- **Package scoping & install order**: `JuggDeployData.groupByApplicationId()` applies `ApkInstallOrder.sortedForInstall()` (app before Test APKs) and `filterForApks()` scopes payload per package for **transport only** (never commit scoped data). Base APK and self-targeting library Test APK use normal install/swap; an other-targeting Test APK may install, but non-INSTALL swaps for its package warn and skip (test code rides app runtime).
- **Separate deploy-vs-test commit boundary**: `am instrument` runs after Jugg deployment. If an assertion, abort, or command fails post-deploy, staging files, history, and overlay IDs **remain committed** so a rerun does not recompile or reinstall solely because the test failed.

## 4. Entry Points, CLI/MCP, and SM Test Runner UI

- **IDE entry (`JuggAndroidTestRunConfiguration`, `JuggAndroidTestLineMarkerContributor`)**: Gutter detects JUnit 4/5 tests under androidTest roots, validates class/method pre-deploy, and notifies if Android Test is disabled instead of mutating App Run config.
  - `AndroidTestRunSpec` flows through `JuggManager` -> `JuggConfigurationRunner` -> `JuggRunningTask` -> `DeployOptions` (null for ordinary App Run). Rerun-failed `testFilters` override class/method without rewriting config and preserve runner/extra args. `InstrumentCommandBuilder` invokes `am instrument -w -r`.
- **CLI / Agent (`TestLauncher`, `LibraryTestApkBackfillHelper`, `AndroidTestLogAttributor` shared by IDEA & Standalone)**: Requires `jugg status` `data.enabledAndroidTest=true` (persisted full-build baseline uses `ANDROID_TEST`); otherwise MCP returns `INVALID_PARAMS`. `sourcePath` anchors Jugg runs; once APKs are refreshed, broader regressions can use plain `adb shell am instrument`.
- **SM Test Runner (`InstrumentationSmRunnerBridge`)**: Single bridge per run across devices (single device -> direct test nodes; multi-device -> device suites + matrix). Compile/deploy `info`/`warn` stay in Run output; Test Results shows instrumentation events + method logcat (class/suite nodes carry no method logcat; device details retain raw instrumentation + logcat).
  - For a missing tree, verify `JuggAndroidTestConsoleProperties.TEST_FRAMEWORK_NAME` matches `SMTestRunnerConnectionUtil.createAndAttachConsole()` in `JuggConfigurationRunner`.

## 5. Instrumentation Execution and Logcat Attribution

- **`TestLauncher` & `InstrumentationOutputParser`**: Runs devices serially; nonzero exit, `INSTRUMENTATION_ABORTED`, test failure/error/assumption failure, or device exception fails the run. Parser opens a method once both class and test statuses arrive (does not wait for status code 1; does not parse logcat).
- **Device-clock logcat capture**: Captures `logcat -T <device-run-start> -v threadtime` using the **device** clock (`date '+%m-%d %H:%M:%S.000'`; host clock fallback only if read fails, since skew can omit logs) and logs `Capturing logcat since ...`. Per-method output caps at 10,000 UTF-8 bytes (instrumentation failure stack is excluded from this cap).
- **Attribution precedence (`AndroidTestLogAttributor`)**:
  1. Complete AndroidX `TestRunner: started/finished` markers + PID (captures pre-protocol logs too).
  2. Parser method lifecycle window filtered by exact target/test package PID (`pidof`, then `ps -A`).
  3. Lifecycle time window alone if PID lookup fails.
  Unowned logcat stays at device level (no tag/message/timestamp guessing). Attributed logs survive abort/device failure within the byte cap. Distinguish missing method logs from missing device logs by checking capture start, `TestRunner` markers, lifecycle events, and PID resolution.

## 6. Capability Limits and Related Documents

- **Unsupported**: Incremental androidTest resources, `androidTestAnnotationProcessor`/`androidTestKapt`, app-style missing-Test-APK backfill, Debug executor, and persistent in-process instrumentation harness.
- **Related**: Verification rules & targeted test commands (`06_testing.md`), core multi-APK deploy (`03_deploy_core.md`), E2E `test_instrument.py` (`06_e2e_testing.md`).
