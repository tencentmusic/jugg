# Compilation System: Incremental Manifest Merge

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope & Entry Points

Explains how a changed Android Manifest becomes an APK-scoped overlay, representable patch edits, and library Test APK baseline isolation. Resource linking: `02_compile_resource.md`.

Entry points:
- `AndroidManifestCompiler.doApkCompile()`, `AndroidManifestMerger.merge()`, `ManifestDiffer.diff()`, `ManifestNodeMatcher` (`compiler/manifest/`)
- `ResourceOverlayCompiler.filterResources()` (`compiler/overlay/ResourceOverlayCompiler.kt`)

## 2. Baselines, Cache Ownership, and Patch Boundaries

- `AndroidManifestCompiler` baseline selection: prefers Jugg's prior merged manifest cache, else the owning module's newest existing AGP `ModuleBuildPathInfo.mergedManifest` candidate (missing baseline fails compile; checking only Gradle's file misidentifies active baseline after earlier increments). Non-empty diff persists the APK cache and emits APK-scoped `Res` for AAPT2 link; `filterResources()` drops unchanged root manifest.
- Library Test APK cache isolation: main APK uses `tempModule/res/AndroidManifest.xml`; library Test APK uses an APK-unique cache and its matching androidTest module's complete Manifest (`packaged_manifests/<variant>`, synced in remote baselines)—never main App Manifest (missing test baseline fails explicitly and requests full Gradle).
- Library main Manifest fan-out: plain library main Manifest edits can patch both owning main APK and self-targeting library Test APK, keeping each package/application/instrumentation identity; App main Manifest never enters library test.
- Old counterpart & placeholders: Gradle modules diff against `getLastBuildAndroidManifest()` (warned fallback to module merged manifest); temp-module libraries use `oldManifest` (unchanged CRC skips). App/dynamic-feature/test manifests use target APK `applicationId`; libraries keep explicit `applicationId` placeholder else target APK value; Gradle namespace supplies relative `android:name` package context.
- `AndroidManifestMerger` / `ManifestDiffer` boundary: final merged manifest lacks context for `tools:replace`, source-set priority, or ownership of existing baseline declarations—patching only adds new declarations and updates supported attributes (never reruns `ManifestMerger2`). Empty diff emits no output.
- Unsupported edits (no-op / excluded): deleted nodes/attrs, `tools:node="remove"`, and other `tools:*` attrs produce no patch (can succeed with no output while old declarations stay—needs full Gradle). Root `package`, root version attrs, `<uses-sdk>`, and updates to application `android:name` are excluded.

## 3. Diagnostic Boundaries

| Observation | Proves | Does NOT prove | Next check |
|---|---|---|---|
| No `AndroidManifest.xml` overlay after edit | No deployable patch emitted | Manifest was ignored | CRC, old/new diff, excluded attrs/directives, `filterResources()` |
| Removed declaration remains registered | Incremental patch did not delete it | Baseline owner of declaration | Full Gradle merge and its merged manifest |
| `Compile AndroidManifest.xml failed` | Manifest stage failed | Baseline, parse, diff, or write failed | Logged exception, selected baseline path, raw XML, old counterpart |
| AAPT2 link fails after manifest compile | Link rejected combined inputs | Patched XML valid for resource table | AAPT2 diagnostics and patched XML from `AndroidManifestCompiler` |

## 4. Related Documents

- Resource, control flow & testing: `02_compile_resource.md`, `02_compile_core.md`, `06_testing.md`
