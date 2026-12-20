# Compilation System: DataBinding / ViewBinding

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope & Entry Points

Owns resource-to-source ViewBinding/DataBinding handoff, multi-root batching, setter-store/mapper/BR state, and failure boundaries. Resource linking and language compile: `02_compile_resource.md`, `02_compile_source.md`.

Entry points:
- `DataBindingGenBaseClassesCompiler.doModuleCompile()`, `DataBindingArgsManager.isUseDataBinding()`, `reset()` (`compiler/databinding/`)
- `SourceDataBindingProcessor.processDataBindingMapper()` (`compiler/source/`); `DataBindingGenMapperCompiler.runAnnotationProcessor()`, `mergeLibraryBr()`, `mergeAppBr()` (`compiler/databinding/`)
- `DataBindingSetterStoreCache`, `DataBindingClasspathHelper`, `LayoutIncludeAnalyzer`, `LegacyViewBindingLookup` (`compiler/databinding/`)

## 2. State and Stage Handoffs

Handoff: `ResourceCompiler` -> `DataBindingGenBaseClassesCompiler` (backup Gradle layout info; emit layout info + stripped XML + source/trigger) -> `SourceCompiler.prepareSourceCompile()` -> `SourceDataBindingProcessor` (optional isolated Kotlin adapter KAPT) -> `DataBindingGenMapperCompiler` (Java APT -> adapter store merge -> mapper/holder + BR).

| State / Output | Producer -> Consumer | Contract |
|---|---|---|
| `tempDataBindingLayoutXmlDir` | Resource -> Mapper | Shared temp module workspace; Mapper must never reset it. `<include>` expansion reads prior Gradle/Jugg layout-info too. |
| Source & stripped XML | Resource -> Source / Overlay | ViewBinding classes + DataBinding trigger enter `SourceCompiler`; stripped XML (`ResXml`) must reach overlay (Java alone is incomplete). |
| Gradle layout-info backup | Resource -> later full Gradle | `reset()` backs up Gradle dir; `copyToGradleDir()` adds current layout info so deleting a newly added layout won't break later Gradle. |
| Setter-store cache | Gradle / processor -> Mapper | Valid only while Gradle module store keeps same hash; published post-success. Next run prefers valid merged store, then Gradle store. |
| Mapper & BR baselines | Prior build & deployed dex -> Java | Mapper numbering counts same-package incremental mapper dex. BR merges keep existing IDs and append new fields; missing prior Gradle BR fails. |

## 3. Cross-File Constraints and Pitfalls

- `ResourceCompiler` multi-root batching: combines this module round's changed layouts across roots for one `DataBindingGenBaseClassesCompiler` call (`DataBindingArgsManager.reset()` is module-scoped and per-root calls wipe earlier layout-info/source). Identical relative paths (including qualifier dir) keep last root override; sources/trigger return once while each root's stripped XML compiles separately.
- `DataBindingArgsManager`: AGP paths vary; checks KAPT before Java APT for mapper/BR (missing-file errors retain KAPT path and never prove KAPT ran). `isUseDataBinding()` can infer enablement from Gradle KAPT output when project model omits it, yet nonempty changed XML still requires >= 1 `<layout` file (plain ViewBinding never triggers Mapper).
- `incrementalBaseClassOutDir`: when no trigger is generated (including mixed DataBinding/ViewBinding modules), ViewBinding Java MUST also write to `incrementalBaseClassOutDir`, since Kotlin compiles before Java and reads it (else stale bindings). `DataBindingInfo` only triggers the processor; it is not a mapper or BR.
- `SourceDataBindingProcessor`: Mapper always starts with Java APT (`isFallbackApt = true`; legacy KAPT-to-APT flags remain unused). On Mapper APT failure with Kotlin source, compiles Kotlin classes and retries Mapper once (retry never proves Mapper ran KAPT); final Mapper APT failure is intentionally **fail-open** (`SourceCompiler` warns and continues with `SourceCompilePreparation.origin()` so XML-only layout edits unaffected by Mapper/BR still compile and deploy).
- Isolated Kotlin adapter KAPT: runs only for changed Kotlin adapter decls (`androidx.databinding`/`android.databinding` + Kotlin aliases, excluding comments, lookalikes, `Bindable`), using an empty layout-info dir and excluding Jugg's DataBinding generated Java roots (old Mapper/BR/DataBindingComponent collide). Java adapters run in Mapper APT; adapter-only runs stop without mapper/BR.
- `DataBindingSetterStoreCache`: Mapper APT merges valid stores from current module + direct project deps (independent Gradle fallback each) + AAR `data-binding/*-setter_store.json`, copying each into a separate subdir (recursive scan would overwrite same-named files). Replaces decls for types present in the current store; cannot infer removed/renamed types or full removal (needs full Gradle).
- `DataBindingClasspathHelper` & bundled compiler: excludes unrelated processors (Mapper failure never proves another project processor ran). Bundled compiler is 7.4.2; isolated adapter KAPT runs project `K2JVMCompiler` in a child JVM from `JAVA_HOME` (or host JVM) with `jdk.compiler` exports/opens on Java 9+.
- `LegacyViewBindingLookup`: bundled generator emits `ViewBindings.findChildViewById`; checks `ICompileContext.containsApkClass("Landroidx/viewbinding/ViewBindings;")` (not AGP version) and rewrites to `rootView.findViewById` when absent.
- `LayoutIncludeAnalyzer.findLayoutInfoInDirs()`: match only `"$layoutName-layout.xml"` or `"$layoutName-layout-*.xml"` (never bare `startsWith(layoutName)`), deduplicate dirs, and probe both backup and Gradle layout-info dirs on dependency modules for `<merge>` layouts.

## 4. Diagnostic Boundaries

| Observation | Proves | Does NOT prove | Next check |
|---|---|---|---|
| Mapper skipped despite layout info | Module check rejected DataBinding | Project model enabled DataBinding | `isUseDataBinding()`, serialized `useDataBinding` |
| Duplicate classes in adapter-only KAPT | Old generated Java entered KAPT roots | Adapter source is duplicate | KAPT Java roots, store publication (compiled Kotlin != published) |
| Missing setter / wrong param after edit | Mapper lacked usable declaration | Which store was missing | Current/dep/AAR stores, baseline hash, store publication |
| Missing `DataBinderMapperImpl.java` at KAPT path | Candidate baseline absent there | Current Mapper ran KAPT | Java APT `ap_generated_sources` and `runAnnotationProcessor apt output` |
| Missing BR field or changed ID | Generated and merged BR disagree | Which BR baseline was used | Gradle BR vs incremental BR at `mergeLibraryBr()` / `mergeAppBr()` |
| `<include>` referrer not regenerated | Dependency expansion missed referrer | Changed layout failed parse | `LayoutIncludeAnalyzer`, shared layout-info dir + Gradle backup |

## 5. Related Documents

- Resource, source, project model & testing: `02_compile_resource.md`, `02_compile_source.md`, `04_engineering_project.md`, `06_testing.md`
