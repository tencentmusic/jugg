# Compilation System: Resource and Asset Chain

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope & Entry Points

Follows Android `res/`, assets, Compose Multiplatform resources, and external AAR R namespaces to staging. Manifest, DataBinding, obfuscation, and native `aapt2-inclink`: `02_compile_manifest.md`, `02_compile_databinding.md`, `02_compile_obfuscation.md`, `02_compile_aapt2_inclink.md`, `02_compile_aapt2_build.md`.

Entry points:
- `ResourceOverlayCompiler.doApkCompile()`, `filterResources()`; `ResourceCompiler.doModuleCompile()`, `aapt2Compile()` (`compiler/overlay/`)
- `ArscCompiler.doApkCompile()`, `loadTable()`, `incLinkCompile()`; `AssetOverlayCompiler`; `RDexForSubmoduleCompiler` (`compiler/overlay/`)
- `ComposeResourceCompiler`, `ComposeResourceGeneratorBridge` (`compiler/compose/`); native C++ at `aapt2-inclink/source/cmd/IncLink.cpp`

## 2. Cross-Stage Data Handoffs

| Producer -> Consumer | Contract |
|---|---|
| `FileChangesHandler` -> `ResourceOverlayCompiler` | `Resource` may be file or dir (dirs expand pre-link); `.flat` outputs from distinct roots stay distinct into `ArscCompiler`. |
| `DataBindingGenBaseClassesCompiler` -> `ResourceCompiler` -> `SourceCompiler` | Split XML replaces layout pre-aapt2; generated Java/Kotlin routes to `SourceCompiler` (mapper runs later). |
| `ResourceCompiler` -> `ArscCompiler` | `.flat` files are link inputs only; `ArscCompiler` emits APK-scoped `resources.arsc`/res and `R.java`. |
| `DependencyDiffResultHelper` -> `RDexForSubmoduleCompiler` | External AAR R namespace (`android-symbol-with-package-name`, fallback AAR Manifest `package`) travels with input; missing fails explicitly. |
| `ComposeResourceCompiler` -> `JuggCompiler` -> `AssetOverlayCompiler` | Modern Compose emits `Asset` (`assets/`); legacy keeps APK-root `ClasspathResource`. Neither enters Android `res/`/aapt2. |
| `DeployFileStateTracker` -> `DeployDataPlanner` | Only compiled Compose-resource inputs kept for device retry (not warm-up or ordinary `assets/**`) set `isComposeResourceCompiled` -> process restart. |

## 3. Android Resource Link, Test APK Isolation, and Tool Preparation

- `BaseCompiler.splitApkAndCompile()`: runs per `ApkFileUnit` preserving `CompileOutput.apkPath` (tables, package IDs, manifests, feature deps differ across APKs). When base `resources.arsc` changes, feature links also get this Run's base `.flat` files to align IDs.
- `ResourceOverlayCompiler.filterResources()`: strips root `Manifest.java`, unchanged root `AndroidManifest.xml` (avoids APK repackaging), and aapt2-generated extra configs only when an explicit override XML would be overwritten.
- `ArscCompiler.doApkCompile()` / `loadTable()`: packs deployed `resources.arsc` + current Manifest into a temp APK (else Gradle baseline APK), attaches best-effort `StyleableFileGenerator` (from R.jar/R.class) and `ResGuardMappingFileGenerator`, loads into a fresh per-APK daemon (cached only on success), and discards failed/dead invokers.
- `ArscCompiler` protocol & state: daemon liveness and loaded table are distinct states (`loadTable failed` / `no cache data found`); arguments pass one protocol line per list element (never split space-containing paths).
- `ArscCompiler.incLinkCompile()`: passes `--override-styles-instead-of-overlaying` so `<style>` edits replace matching `(config, product)` entries rather than merging stale/duplicate items from binary baseline styles whose `key.name` lacks matching framework/local names. Native changes require rebuilding prebuilts (`02_compile_aapt2_inclink.md`, `02_compile_aapt2_build.md`).
- Deletion/rename boundary: `inclink` adds/overwrites only (never removes IDs); deleting/renaming `res/`, `assets/`, or Compose emits no removal overlay and keeps prior content until full Gradle (removing a high-API attr may rely on compat `layout-v22`). Deletion alone never forces fallback.
- Multi-root DataBinding handoff: `ResourceCompiler` batches all changed layout roots per module for one `DataBindingGenBaseClassesCompiler` call pre-`.flat` so `DataBindingArgsManager.reset()` does not wipe earlier roots (`02_compile_databinding.md`).
- Library Test APK isolation: library Test APK and main APK can both lack split names, so Manifest/`R.java`/link/temp-resource outputs use APK-unique keys and separate dirs through `JuggCompiler` (keeping relative path and `apkPath`). Test styleables use aggregate `R.jar` of androidTest module matching `applicationId` (missing omits only it); without `R.jar`, prefer module namespace for `R.class` before Manifest package.
- Bundled `aapt2-inclink(.exe)` cache: stored under `resources/tools/{darwin,linux,windows}/<EMBEDDED_AAPT2_VERSION>/aapt2-inclink(.exe)` (old dirs not auto-cleaned; bump `EMBEDDED_AAPT2_VERSION` on update). First call per classloader reuses existing executable (or restores exec bit) without overwriting to avoid Windows `AccessDeniedException` across parallel IDEs.
- Bundled extraction race: if missing, extracts to same-dir `.tmp`, sets executable, and moves via `REPLACE_EXISTING` (reusing target on lost race). Warm-up `loadTable` prepares if APK exists, else first use.

## 4. Compose Multiplatform Resources & External AAR R Namespace

- `ComposeResourceGeneratorBridge`: chooses generator by Gradle task API shape, not Kotlin/Compose version allowlist. Snapshots keep detected-but-unsupported roots + reason so edits fail visibly instead of silently skipping when `composeResourceInfo` is null. Legacy: string/drawable/font; modern: string/string-array/plurals/drawable/font + Res class/content-hash (`files/` copies raw without typed accessor).
- `ComposeResourceCompiler`: accessor generation scans all configured roots (absent disk root = empty so first added resource works); overlays emit changed files only. Modern values -> CVR and drawable/font/`files/` -> `assets/`; legacy `values/`/`drawable/` MUST keep APK-root paths (`ClasspathResource`). Modern expect/actual compiles in one Kotlin call with explicit `commonSourceFiles`.
- Compose IDE sync, KMP & restart: syncing generated Kotlin to `ModuleBuildPathInfo.composeResourceGeneratedSourcePath` (build-dir derived, filtered by `FileChangesHandler`) is best-effort IDE indexing only. Same-root virtual KMP modules invoke Android owner (`androidMain` stays platform-only). Compose/`AssetManager` caches across Activity restarts, requiring process restart. No deletion/full source-set graph exists.
- `RDexForSubmoduleCompiler` & main `R$styleable.dex`: prefers `module.namespace` over Manifest, skips main package, and filters shared staging strictly to `R*.dex` (excluding DataBinding DEX); `JuggCompiler` appends `rJavaResultOutputs` directly to preserve main `R$styleable.dex`.
- `RDexForSubmoduleCompiler` (AAR R): clones this Run's host main `R*.dex` into deduplicated external namespaces (excluding app main package, anchored on base APK); backfilling `LibraryDependency.rPackageName` on old snapshots is not a dep CRC change (`aapt2-inclink` emits `R.java` only on added resources).
- `RJavaFixer.fixIfNeeded()`: splits `R.java` inner classes with > `30000` `int` fields into chained superclasses (`id extends id1`, ...) in-place with no per-file state (`ArscCompiler` reuses one instance); `DexPackageRenamer` and `StyleableFileGenerator` rely on this layout.

## 5. Diagnostic Boundaries

| Observation | Proves | Does NOT prove | Next check |
|---|---|---|---|
| `aapt2 compile failed` | `.flat` compile failed or output absent | Link or baseline table failed | `aapt2Compile()` root, `compile --legacy`, `.flat` |
| `aapt2 link failed` | APK-specific overlay link failed | Load, table, or input caused it | `loadTable()` / `incLinkCompile()` for same APK/invoker |
| `multiply apk load not supported` | aapt2 parsed > 1 positional APK arg | Multiple APKs loaded intentionally | Caller arg list (no splitting space-containing paths) |
| Wrong feature ID / missing styleable | Feature/base table or styleables mismatched | Daemon crashed | Base `.flat`s in feature link; `--styleables`, R.jar/R.class |
| Release XML references old names | Mapping missing or incomplete | Daemon liveness validates mapping | Generated ResGuard mapping and `--load` args |
| All Compose res share same Kotlin error | `mapGeneratedCompileFailure()` copied generated Kotlin diagnostic | Error line is in resource file | Generated Kotlin + raw error -> key/source-set |
| Deleted `res/` or asset remains | Incremental overlay emits no removal | Link failed | Confirm deleted path and baseline/overlay contents |
| `NoSuchFieldError` after AAR res change | Runtime R lacks field | Namespace producer failed | `r_package_name` on input, host `R*.dex`, staged external `R*.dex` |
| `Can not resolve R package name for external dependencies` | Symbol artifact and AAR Manifest `package` both absent | Transient link glitch | Symbol artifact / AAR Manifest; refresh full Gradle |

## 6. Related Documents

- Native inclink & builds: `02_compile_aapt2_inclink.md`, `02_compile_aapt2_build.md`
- Control, Manifest, Binding, obfuscation, deploy & logs: `02_compile_core.md`, `02_compile_manifest.md`, `02_compile_databinding.md`, `02_compile_obfuscation.md`, `03_deploy_core.md`, `09_plugin_runtime_debug.md`, `06_testing.md`
