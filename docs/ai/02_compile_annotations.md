# Annotation Incremental Support: Integration Guide & Built-in Adapters

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope & Entry Points

Single source for `IJuggAptProcessor` integration, detection cost, APT/KAPT/KSP execution, publication lifecycle, and all built-in adapters (`Kuikly`, `ARouter`, `ButterKnife`). Reuse `SourceCompiler`, Kotlin/Java compile, D8/minify, and staging—never build a second compilation chain.

Entry points:
- `IJuggAptProcessor`, `JuggAptCompiler`, `ProcessorRegistration`, `GeneratedSourceCheckpoint` (`compiler/source/apt/`)
- `AptSourceAnalysis.facts()`, `AptSemanticResolver`, `AnnotationProcessorClasspath`, `AnnotationProcessorRunner.generate()` (`compiler/source/apt/`); `KspProcessorRunner` (`compiler/source/kotlin/`)
- Built-in adapters: `ARouterProcessorCompatibility`, `ButterKnifeJuggAptProcessor`, `compiler/source/apt/processors/`

| Adapter | Generation & Closure | Boundary |
|---|---|---|
| Kuikly Page | Appends missing routes to `KuiklyCoreEntry.kt` from current Kotlin files | No project KSP; deleting/renaming/editing existing routes needs Gradle |
| ARouter | Diffs annotation semantics vs business classes -> project APT/KAPT/KSP over full module | Full-module aggregation paid only on trigger; annotation-free edits never recover removed final annotation |
| ButterKnife | Runs official project APT/KAPT for candidates + affected same-module bound descendants | Parent facts from classpath; removal/rename or cross-module descendants need Gradle |

## 2. Detection Cost & Analysis Contract

- Integration discipline: verify actual processor version, runtime lookup, and Gradle wiring before coding; record output ownership (per-type/aggregate/append-only), source vs classpath facts, deletion/rename, JDK/options, and restart/cache rules. Never prebuild generic annotation DSLs, global dep graphs, or signature DBs.
- Detection funnel: cheap module config/dep/entry gate -> text filter -> `AptSourceAnalysis.facts()` -> lazy `AptSemanticResolver` diff (current source ahead of old classes) -> only then open JARs, build classpath, expand closure, or execute processors.
- `AptSourceAnalysis`: shared per module/round and invalidated after rewrite. Read-only Kotlin PSI strips header BOM and normalizes CRLF/CR to LF, keeping raw rewrite offsets and normalized syntax-error offsets. Lazy resolver results (including misses) cache within preparation only; shared facts are not a full symbol system.
- `APT summary` logging: `debug`/`trace` for skip/cost, `info` for exec/module/start/finally duration, `warn` for unexpected failures. Stage times are **inclusive, not additive**; counts expose avoided work without brittle wall-clock assertions.

## 3. Built-in Adapter Boundaries

### 3.1 ARouter (APT / KAPT / KSP)

- `ARouter` trigger & baseline diff: uses project `annotationProcessor`/`kapt`/`ksp` deps (never bundled; external `IJuggAptProcessor` with id `ARouter` overrides built-in—`02_compile_custom_ui.md`). Text filter -> `AptSourceAnalysis.facts()` confirms `Route`/`Autowired`/`Interceptor` (normal/star/qualified imports, Kotlin aliases) -> diffs annotation inputs, declaration identity, and inheritance vs business-class baseline pre-aggregation.
- `ARouter` skip & shrink rules: body/format/unrelated edits skip; ConstRef recompiles recheck semantics even with unchanged text. Annotation-free old identities and indirect users after unannotated parent/interface/type edits are not recovered (old output stays until Gradle); triggered runs that shrink generated class identity fail closed.
- `ARouterProcessorCompatibility`: discovers JSR 269 or KSP SPI—never artifact names (missing/ambiguous/incomplete providers, APT/KAPT+KSP mix, or multiple KSP JARs fail explicitly). Java accepts `AROUTER_MODULE_NAME`/`moduleName` (kapt overrides duplicate Java options); KSP accepts `AROUTER_MODULE_NAME`/`MODULE_NAME` without inventing APT options.
- `ARouterProcessorCompatibility` Fragment rewrite: selects Support ONLY for an unambiguous Support-only APK, else AndroidX (missing APK DB != class absence). Converts only a private processor copy (replacing both exec and auxiliary paths and verifying SPI/Fragment refs without editing project files).
- `KspProcessorRunner`: runs fresh full-module aggregation in temp output—KSP1 via `K2JVMCompilerIsolate` (Kotlin 2.x KSP1 stays classic frontend capped at 1.9); KSP2 via selected task's Analysis API runtime + `KSPJvmConfig`/`KotlinSymbolProcessing` in isolated classloader (preserves options/common sources; never uses stale Gradle output or embedded fallback; Moshi KSP excluded).
- `AnnotationProcessorRunner.generate()`: picks native KAPT for mixed modules and javac for pure Java (selected processors only; ordinary language compile keeps APT/KAPT off).

### 3.2 ButterKnife (APT / KAPT & R2)

- `ButterKnifeJuggAptProcessor` gate & detection: gates on resolved `butterknife-compiler` artifact names pre-read (zero candidate = zero classpath/inheritance/exec cost). Text + field/method annotation checks cover normal/star/qualified imports, Kotlin alias/use-site, and prior bindings (`Outer$Inner_ViewBinding` for last-binding removal; cross-file typealias excluded; method-body edits currently regenerate).
- `ButterKnifeJuggAptProcessor` execution: runs official project `ButterKnifeProcessor` via isolated javac `-proc:only` (`JAVA_HOME`/host `java.home`, JDK 9+ scoped exports, `-Xlint:-options`, ButterKnife-specific not shared runner) or isolated KAPT for Kotlin, passing only `butterknife.minSdk`/`debuggable` and logging start/finally duration at info.
- `ButterKnifeJuggAptProcessor` closure & output: reads binding parents from classpath and pulls only affected same-module bound descendant sources (cross-module bound descendants failing atomic commit stop the round). Publishes per-file under `incrementalDataDir/butterknife/<module>/<variant>/sources` keeping unrelated types; removed binding output, deletion/rename, or gen error fails closed (needs Gradle).
- R2 placeholders & reflection cache: R2 placeholders are compile-time constants only (preserve baseline names, add missing names, compile temp R2 with bindings so processor converts symbolic R refs; layout rename never rewrites annotations). Reflection lookup can cache absence—verify a first new ButterKnife binding after App restart.

## 4. Publication, IDE Mirrors, and Failure/Retry Boundaries

- `GeneratedSourceCheckpoint` lifecycle: generate to temp -> validate outputs & shrinkage -> publish compile-ready sources -> register generated changed files & invalidate rewritten snapshots -> compile business + generated together (keeping valid module/`baseDir` and appended business inputs in failure attribution) -> DEX/staging. Generation, compile, and deploy are NOT one transaction; never advance semantic baseline on generation alone.
- Ownership replacement rules: aggregate output replaces whole dir only after shrink check (ARouter; KSP compares package/class names independent of java/kotlin layout); per-type overwrites current files keeping unrelated types (ButterKnife; never whole-dir replace partial output); append-only keeps prior entries (Kuikly). Full Gradle clears incremental dirs and restores baseline.
- Best-effort IDE mirrors: overwrite current generated files without clearing shared dirs (APT/KAPT prefers existing generated roots else `ap_generated_sources/<variant>/out` or `source/kapt/<variant>`; KSP prefers existing module source roots keeping java/kotlin layout else `ksp/<variant>`). Mirror failure warns with module/dir/cause and keeps compile sources; runs pre-compile and proves neither compile nor deploy success.
- Failure & skip boundaries: no candidate emits no user-visible processor logs. ARouter detection/aggregate-input errors debug and skip this module round (may leave stale indices; identical retry may not regenerate—Gradle restores consistency); ButterKnife errors fail closed.
- Fail-closed & downstream retries: exec failure, missing output, shrink, or direct generated-language errors fail closed (`failClosed` + `ownsGeneratedFile()` stop no-JuggApt retry from masking them). After D8/deploy failure with unchanged business input, skip generation and retry downstream. Processor JAR/dep/option edits belong to project-model/full-build lifecycle (no in-place JAR watcher).

## 5. Verification & Related Documents

- Owners (`06_testing.md` test-value gate): `JuggAptCompilerTest`, `ARouterJuggAptProcessorTest`, `ButterKnifeJuggAptProcessorTest`, `ARouterKspCompileFlowTest`, IDEA `JuggCompilerTest` (verify no-candidate pass-through, real processor version/refs, closure, gen-then-compile recovery, deletion/rename; host staging != device E2E; refresh demo baselines before changed fixtures).
- Related: `02_compile_source.md`, `02_compile_custom_ui.md`, `06_testing.md`.
