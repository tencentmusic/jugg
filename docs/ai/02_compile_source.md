# Compilation System: Source Compilation Chain (Java/Kotlin/Dex)

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope & Entry Points

Follows Java/Kotlin/class inputs through generated sources, Kotlin/Java compile, D8, Hilt rewriting, and optional DEX remapping. Resource, DataBinding, obfuscation, and annotation adapters: `02_compile_resource.md`, `02_compile_databinding.md`, `02_compile_obfuscation.md`, `02_compile_annotations.md`.

Entry points:
- `SourceCompiler.doModuleCompile()`, `prepareSourceCompile()`, `compileDexOutputs()` (`compiler/source/`)
- `KotlinCompiler`, `KotlinCompilerInvoker`, `K2JVMCompilerIsolate`, `KotlinComplementaryFilesCache` (`compiler/source/kotlin/`); `JavaCompiler`, `JavaCompilerInvoker` (`compiler/source/`)
- `BaseCompileContext.getGradleRFilePaths()`, `findIncludedBuildTargetRFiles()` (`compiler/context/`); `FrameworkJarDetector`
- `DexCompiler`, `TransformerCompiler`, `DexFileMaker`, `ClassPreparation` (`compiler/source/`, `compiler/`)

## 2. Stage and State Handoffs

Handoff: `JuggCompiler` (module-grouped, preserving androidTest identity) -> `SourceCompiler.prepareSourceCompile()` (JuggApt + `SourceDataBindingProcessor`) -> `KotlinCompiler` -> `JavaCompiler` -> `DexCompiler` (`ClassPreparation` -> `TransformerCompiler` -> D8) -> `DexMinifyCompiler` (`tempCompileDir/un_minify`) -> staging (`apkPath` + `targetApkPaths`).

- `SourceCompiler`: registers JuggApt generated files pre-compile so failures never drop them from pending inputs; normal JuggApt exceptions warn while `failClosed`/`ownsGeneratedFile()` stop the round. Retries once without JuggApt ONLY on a direct diagnostic for this run's JuggApt file.
- `SourceCompiler` language merge: Kotlin failure skips Java inputs; merging Kotlin/Java results must retain `prepareSourceCompile()`'s `compileTask` parent (including generated Kotlin) for `CompileTask.plus` identity.
- Baseline class sync: successful Java copies task outputs to module Java baseline dir; non-KAPT Kotlin writes to module Kotlin baseline dir and copies to task output so downstream modules and `ClassFileLookupHelper` see this round via `allClassPath`.
- `ClassPreparation`: run-scoped only (never in `CompileFile.extraInfo` or deploy history); `DexCompiler` parses once, `TransformerCompiler` updates in-place, desugaring/D8 consume it. Changed Java 11 nest members pull available host/mates from the new JAR into D8 to avoid missing-nest-mate errors.
- `IncrementalCompilerHelper.mergeDex()`: invoked by `DeployDataPlanner.mergeDex()`; retains union of input `targetApkPaths` plus an `apkPath` anchor.
- Deletion/rename boundary: emits no class-removal input; installed classes stay loadable directly or reflectively until a full Gradle APK replaces them.

## 3. Kotlin, KMP, and Java Platform Constraints

### 3.1 Kotlin Identity, Classpath, and KMP

- `KotlinCompilerInvoker` identity: `-module-name` uses `ModuleInfo.kotlinModuleName` (fallback Gradle project/variant) for `internal` JVM names; `-Xfriend-paths` grants same-module access (androidTest adds only direct same-root main owner matching `ownerVariant + AndroidTest`, keeping test baseline friends and excluding unrelated deps); `-Xjava-source-roots` exposes current Java before javac.
- `BaseCompileContext` Kotlin & R classpath: Kotlin baseline picks newest existing Built-in Kotlin > KMP Android > legacy Kotlin dir (ties in that order; none -> legacy; full-build sync covers all three). R providers put temp classes first, then <= 1 explicit Gradle R per module (APK owners including synthetic androidTest -> aggregate R; other Android/lib -> module compile R; Java lib -> none; mtime within each set only).
- `BaseCompileContext.findIncludedBuildTargetRFiles()`: for recognized included-build modules (merged Gradle snapshot origins; single-snapshot CLI keeps ordinary order), prepends inferred target APK and main-build feature/base R so independent R IDs never shadow host APK IDs.
- `KotlinComplementaryFilesCache`: `ModuleInfo.kotlinCommonSourceDirs` (not dir name `commonMain`) activates KMP. For ordinary source with `expect`/`actual`, `KotlinCompiler` resolves a same-root Android owner and loads canonical-path complementary files from Gradle's incremental cache (missing/ambiguous/corrupt cache leaves inputs unchanged).
- KMP tracker & K2/1.9: only successful in-process *project* Kotlin compiles write tracker edges back (KSP-only, retries, isolated JVM cannot; write-back failure keeps output). Compose expect/actual uses typed `commonSourceFiles` (`02_compile_resource.md`).
- K2 fragments & Kotlin 1.9 view: K2 fragment args come only from selected Android task's `multiplatformStructure`; Kotlin 1.9 may use a temp baseline view excluding dirty closure outputs via cache edges (classpath + friend path only, never official output dir).
- Kotlin plugin & opt-in args: uses first nonempty Gradle-resolved plugin option set walking module -> parent (keeping repeats; `-P` only when project plugin loads); Kotlin 2.x `compilerOptions.optIn` merges as `-opt-in=` at project-info load.
- Kotlin plugin retries: `unsupported plugin option` drops only that plugin ID's Gradle args (cached by toolchain + original args); `required plugin option not present` disables identified plugin for later calls only; user free args are untouched.
- `KmModuleMergerForCompilation`: uses `kotlin-metadata-jvm` 2.4.10 across Kotlin 1.3–2.4 (1.3 uses 1.1.16 with different pre-1.4 flags), preserving exact read version including patch. Keeps original bytes on first read and restores only unreadable files with warning (never writes empty default-version index; cannot merge new top-level decls into it; existing empty indices need Gradle).

### 3.2 Generated Sources, Android Javac, ROM API, and Host/Process Isolation

- `GeneratedSourcePaths`: replaces only roots containing zero-byte Java with per-round filtered copies outside the generated tree (preserving relative paths/other files, never editing originals); scan/copy/cleanup failure warns and keeps original root.
- `JavaCompilerInvoker` Android platform: isolates APIs only for non-JavaLibrary inputs with `android.jar` (`source <= 8`: `PLATFORM_CLASS_PATH` even with higher target; `source >= 9`: `--system none` + ZIP filesystem `MODULE_PATH` on `core-for-system-modules.jar` as `java.base`, explicit jar provider closed with file manager; adds `-XDstringConcat=inline`).
- `JavaCompilerInvoker` `-sourcepath`: always pass `-sourcepath` when `aptSourcePaths` is nonempty even when `!isEnableApt`; omitting it lets `javac` implicitly compile stale `BindingImpl.java` from `-classpath` and break unrelated builds.
- `JavaCompilerInvoker` old SDK & fallback: allocate a fresh `StandardJavaFileManager` per compile and close it with `jar:` `FileSystem`s in `finally` (`closeCompilerResources()`)—reusing leaks JAR handles on Windows, locking `R.jar` and breaking `clean`. Old SDK uses `android.jar` + `core-lambda-stubs`; platform prep failure warns, closes resources, and uses a fresh host-JDK file manager without `--system none` (ordinary source errors never retry platform).
- `KotlinCompilerInvoker` retry & classpath isolation: keep tentative retry state (`tryDisablePlugins`, `tryDisableProjectPluginOptionId`, `tryProperJvmTarget`) separate from committed state (commit only on `ExitCode.OK`, always `clearRetryState()`). Strip `kotlin-scripting-*` JARs from compiler classpath and `-Xplugin` (`ScriptingCompilerConfigurationComponentRegistrar` `ClassCastException`); Kotlin 2.0+ merges `defaultCompilerClasspath` into `kotlinPlugins`.
- `KotlinCompiler.resolveInvocationOwner()`: unconditionally maps non-Android KMP virtual modules (`commonMain`) to their unique same-root Android owner on every `doModuleCompile()` (not only `expect/actual`), preventing missing cross-module classpaths.
- `FrameworkJarDetector`: runs at context creation/model update on compile-only paths of modules with nonempty runtime deps (skipped without runtime metadata). Detects SDK 37.2 top-level packages in dirs/ZIPs (warns locally on ZIP error) and moves only already-present entries before SDK on source classpath and Java bootstrap/platform views. No Kotlin SDK-last retry exists.
- `KotlinCompilerHostCompat`: presets shaded `JavaVersion.parse` only after probe fails. On host JDK >= 25, project Kotlin defaults to isolated JVM (in-process recreate cannot fix host conflicts) and adds `-no-jdk` with `android.jar`.
- Isolated JVM retry & IDE home: complete `DescriptorLoadingContext.close` + `DelegatingFileSystem.close` retries once in isolated JVM keyed by compiler classpath (UTF-8 argfile; launcher classpath separate). `ensureIdeaHomePath()` keeps valid `bin/idea.properties` dir or validates `PathManager.getHomePath()` (forwarded to child JVM; never invents IDE home in Standalone).
- `KotlinCompilerOutputParser`: defers output while capturing diagnostics/artifacts; `printDiagnostics()` prints deduplicated real diagnostics including `Caused by` (no greedy tag regex on untagged KAPT lines). Successful retry hides first-attempt errors; failed retry restores them with no outputs; runner warnings drop empty knock-ons.
- `KotlinCompilerProcessDiagnostics`: keeps the 5-min compiler timeout and untimed output-thread join (diagnostics do not fix hangs); see `09_plugin_runtime_debug.md` for minute-2/4 CPU/output, `jcmd Thread.print`, and 10s cleanup-stalled interpretation.

## 4. D8 Baseline, Hilt, and External R8

- `DexCompiler` / `getDexMinApi()`: D8 `minApi` uses target APK owner's effective `minSdk` (including flavors), falling back to app module then 21 (`DexMinifyCompiler` resolves `_jugg_fix` against app module). Fallback 21 can over-desugar and emit absent `$-CC`; `isEnableDesugared` only observes baseline `$-CC`/`$DefaultImpls`.
- Desugaring context: `CompileEffectAnalyzer` and APK/deploy DB supply baseline default interfaces as temp D8 classpath, plus staged companion DEX (`$-CC.dex`, `$DefaultImpls.dex`) from this run pre-commit. `desugar.json` is sought only when APK already has `j$.*` (missing config warns and continues).
- `TransformerCompiler` (Hilt): rewrites `@AndroidEntryPoint`/`@HiltAndroidApp` against existing generated `Hilt_*` superclasses and Receiver markers (Hilt 2.41–2.60.1; not APT/KAPT/KSP). Missing generated output fails explicitly; injection/binding/constructor/graph edits need full Gradle.
- `DexFileMaker` external R8: `GradleProjectInfoReaderManager` resolves project AGP R8 (unwrapping Gradle instrumentation cache); `DexFileMaker` isolates/caches by canonical path and falls back to bundled R8 on load/API/exec failure (including old AGP D8 NPE on null `MethodParameters` names in newer host JDK anonymous classes; bundled exception is final).
- `DexFileMaker.dex` case-insensitive FS & global synthetics: on macOS APFS, classes differing only in case overwrite one `.class` and trigger D8 duplicate-descriptor failure identically to Gradle—never dedup D8 inputs. Local `d8 --file-per-class` lacks global-synthetics state and can reassign `$$ExternalSyntheticBackport` signatures; never filter it from effect propagation or unmodified callers crash with `NoSuchMethodError`.
- Annotation adapters (`JuggAptCompiler`, `ButterKnifeJuggAptProcessor`, `ARouter`): see `02_compile_annotations.md`.

## 5. Diagnostic Boundaries

| Observation | Proves | Does NOT prove | Next check |
|---|---|---|---|
| JuggApt warning + source error | Processor warned | JuggApt caused failure / retry runs | `SourceCompiler` direct diagnostics on this run's JuggApt file |
| Many Java failures after Kotlin fails | Kotlin failed first; Java skipped | Independent Java errors | First Kotlin diagnostic, `compileLanguageStages()` |
| Kotlin `internal` missing / cross-module cast | Possible module-identity mismatch | Syntax error | `-module-name`, `-Xfriend-paths`, `-d`, `.kotlin_module` |
| New R field missing though `R$...` resolves | Older same-name R provider won | R generation failed | `getGradleRFilePaths()` vs first supplying JAR in `-classpath` |
| Included-build inlines wrong res ID | New DEX and APK res tables disagree | Included build failed | `findIncludedBuildTargetRFiles()`, snapshot origins, DEX vs APK |
| D8 missing nest mate / default-method crash | D8 or desugaring context mismatch | Source compile failed | New JAR nest entries, `minApi`, `$-CC`/`$DefaultImpls`, `j$.*`, `desugar.json` |
| Shaded `JavaVersion.parse` fails on new JDK | Host JDK conflicts with project Kotlin | In-process retry recovers | `KotlinCompilerHostCompat` probe, `-no-jdk` log, JDK vs Kotlin |
| `DescriptorLoadingContext.close` + `DelegatingFileSystem.close` | Complete signature for isolated retry | Partial stack qualifies | `KotlinCompilerOutputParser` signature, toolchain fallback log |
| Kotlin `cannot access` / `unresolved supertypes` (ROM) | ROM superclass shadowed or missing | SDK-last retry exists | `FrameworkJarDetector` compile/runtime diff, detected paths, `-classpath` |

## 6. Related Documents

- Control, resource, binding, obfuscation, annotations: `02_compile_core.md`, `02_compile_resource.md`, `02_compile_databinding.md`, `02_compile_obfuscation.md`, `02_compile_annotations.md`
- Hang diagnostics & verification: `09_plugin_runtime_debug.md`, `06_testing.md`
