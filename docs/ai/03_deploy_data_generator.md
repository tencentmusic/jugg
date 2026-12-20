# Deployment Data and Class-Effect Analysis

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope

Tracks compiled outputs into `JuggDeployData`: class deploy classification, structural effect propagation, release/minify bytecode compensation, resource completion, APK-baseline indexing, and D8 baseline desugar preparation. Device transport/recovery is in `03_deploy_core.md`; constant-reference analysis in `03_deploy_const_ref.md`.

Entry points (full paths in `98_code_map.md`):
- Assembly & analysis: `DeployDataGenerator`, `CompileEffectAnalyzer`, `ClassNodeComparator`, `DexFileNodeCollector`.
- Persistence & release: `DeployDataDatabase`, `DeployDataDatabaseSqLiteHelper`, `EffectedClassNode`, `InlineMethodDetector`.
- APK parsing: `ApkParserProcessLauncher`, `ApkParserProcess`.

## 2. Deploy Data Proposal and Commit Boundary

```text
compile outputs -> DeployItem -> DeployDataGenerator.buildDeployData()
  -> parse changed Dex; look up old class nodes in deployed history first, then APK baseline
  -> ClassNodeComparator classifies classes and extracts reference-impact signals
  -> DeployDataDatabase queries direct callers and subclass/generic propagation
  -> release/minify: adds R8-removed and inlined callers for bytecode compensation
  -> ConstRefEffectProvider independently queries original changed source paths
  -> assembles classes, affected nodes, overlays, updateApkFiles, and targetApkPaths
successful deploy -> DeployFileManager.commit() -> DeployDataGenerator.commitDeployedData()
```

- **Proposal vs commit**: `buildDeployData()` is a proposal, never committed state. On a second or later incremental run, the incremental-deployment index takes precedence over the APK SQLite baseline so comparisons do not run against stale classes. Failed deployment must not advance the database or consume pending ConstRef diffs.
- **`isNeedCheckRecompile=false`**: Skips both structural impact and ConstRef queries when planning deploy data without another recompilation pass.

| `JuggDeployData` output | Semantics |
|---|---|
| `newClasses` | Absent from old APK/deployed history; loaded via new-class overlay, not JVMTI redefine. |
| `hotReloadModifiedClasses` | Existing class with redefinable structure; sent as `modifiedClasses`. |
| `hotFixModifiedClasses` | Existing class with structural change, multi-Dex, or library-Dex ownership; loaded after restart. |
| `effectedSourceAndClassNodes` | Source recompilation or release bytecode compensation from reference/mapping analysis. |
| `constRefEffectedSourcePaths` | Independent source impact from inlined constants (`03_deploy_const_ref.md`). |
| `overlays` / `isFullRes` | Resource/asset overlays; warm-up or first resource deploy completes baseline resource entries. |
| `updateApkFiles` | Manifest plus paired `resources.arsc` (when present) and non-hot-update native libs; requires APK rewrite. |

Hot reload and hot fix may share an overlay channel but have distinct runtime semantics; device deployers may further escalate to compat or `HOT_FIX` (`03_deploy_core.md`). Plain overlays never enter `updateApkFiles`.

## 3. Class-Effect Propagation and Module Scoping

```text
DeployDataDatabaseSqLiteHelper.getEffectedClassNodes()
  -> resolve changed owners to historical class IDs
  -> traverse subclasses for non-static changed virtual methods (retaining all methods for direct callers)
  -> query method_refs / field_refs for direct callers
  -> recurse subclasses for new abstract methods or changed hierarchy
  -> propagate class-level generic changes to subclass declarations and direct member callers
  -> map affected class IDs to source paths as EffectedClassNode(SOURCE)
```

- `ClassNodeComparator` signals: Extracts four signals from old/new declarations—affected method refs, deleted or generic-changed field refs, hierarchy/new-abstract effects, and changed class-level generic signature.
  - Member identity stays erased `(owner, name, descriptor)` while old/new generic signatures compare separately, preserving DEX matching while recompiling direct callers with changed generic constraints. Method-body-only edits emit no method-ref effect; `R$...` subclasses skip method/field propagation.
- **Static-method traversal filter**: Applies *only* to initial subclass traversal. Static methods still enter direct-reference lookup, and legacy `MISS_ACCESS` methods remain traversal-eligible. Letting a changed `$r8$lambda$` or static method seed subclass traversal cascades recompilation across an entire hierarchy. Overridden virtual methods terminate inherited propagation along that branch.
- **Generic signature boundary**: Class-level generics propagate to subclass declarations and direct member callers (a source-only generic constraint without a DEX member ref is invisible to the index). Member-level generic changes route to direct method/field lookup, not whole-class generic propagation; `DexFileNodeCollector` must retain `dalvik.annotation.Signature` on members for this.
- **Release / minify compensation**: `getEffectedClassNodesForMinify()` tags incremental refs to R8/ProGuard-removed classes or members as `MINIFY_MEMBER_REMOVED`; `InlineMethodDetector` tags callers with previously inlined copies as `INLINE_IMPL_CHANGE`.
  - Both drive `DexMinifyCompiler` bytecode compensation; `SOURCE` overrides `INLINE_IMPL_CHANGE` on merge because recompilation is stronger. Recursive affected-source rounds skip inline detection and do not resend original paths to ConstRef.
  - `InlineMethodDetector.findInlineEffectedClasses()` must convert dotted names from `ClassObfuscator.findInvocationsOf()` to `classSigName` descriptors before deduplicating. `IncrementalDeployDataDatabase.init()` and `commitDeployedData()` must share `indexParsedDex()` so `subclassRefs` survives restart.
- **Multi-module source narrowing (`CompileEffectAnalyzer` + `SourceFileManager`)**: Resolves bare filename collisions across flavor/region modules first by module scope, then by declared `package` header with directory-path fallback (retaining all owners of a shared source root):
  - `DexCompiler` / `DexMinifyCompiler` attach `relativeModule` to staged DEX outputs (merging compiled-file fallback modules whenever any trigger class is unmapped).
  - `CmdLineContextManager` calls `DeployFileManager.updateModuleInfos(..., initializeConstRefScan = false)` for CI parity with IDEA/Standalone.
  - `IncrementalCompilerHelper` supplies active APK root modules: prefers `upward(triggerModules) ∩ activeModules`, falls back to `activeModules` then Gradle-merged modules (`gradleModuleName != null`), and silently drops unmerged IDE-only modules when Gradle metadata exists. Multi-round deduplication stays in `ContinueCompileEffectFilter`.

## 4. APK Baseline, Resources, and D8 Desugar Handoff

- `ApkParserProcessLauncher`: Runs ordinary APK baseline parsing in a child JVM (current threshold: 0 MB) to keep parsing heaps out of the IDE. On launch, classpath, or execution failure it warns and falls back to in-process parsing; a child failure therefore does not prove a missing index.
- Incremental baseline refresh: `lastModified` is a fast precheck; entry checksums decide actual changes. Small Dex diffs update only changed entries, whereas >3 changed Dex entries or >= 20% of existing Dex entries rebuild that app's baseline (performance policy, not a deploy decision). SQLite DBs scope by `applicationId` (multiple APKs of one app share a helper; obsolete app DBs are cleaned only after the new init round finishes).
- Resource completion & `ResourceApkGenerator`: `addFullRes()` fills baseline entries on warm-up or first resource overlay, so a tiny resource edit can legitimately yield a full resource overlay. `ResourceApkGenerator` must scope both changed/history inputs and `addFullRes()` outputs by `belongsTo(originApkPath)` (changed first, dedup by name) so split/test `resources.arsc` never overwrites base `resource.ap_`. Manifest's paired `resources.arsc` enters `updateApkFiles` only when present.
- D8 installed-baseline desugaring handoff: `ClassPreparation` carries parsed program classes through transformation; `DeployDataGenerator.getDesugarInfo()` finds baseline default interfaces; `CompileEffectAnalyzer` completes external superclass chains from headers.
  - Omitting an inherited superclass implementation can make D8 synthesize a bridge to an interface default method and bypass the baseline override. Classes already in the program set are not recopied, boot-classpath types are excluded, and transformed `Hilt_*` superclasses enter the required classpath. MinApi and core-library rewriting belong to `02_compile_source.md`.

## 5. Diagnostic Boundaries

| Observation | What it establishes | Next discriminating evidence |
|---|---|---|
| Small edit yields extensive `effectedSource` | Reference index propagated impact; initiating edge unknown. | Changed method access, subclass seed, `$r8$lambda$`, then direct refs. |
| Direct caller keeps old generic behavior | Unchanged DEX descriptor does not rule out changed source generics. | `DexFileNodeCollector` member `Signature`, comparator output, direct method/field refs. |
| Class generic change yields no affected source | SQL result cannot prove absence of source generic dependency. | Class-level signature signal, subclass chain, direct DEX member refs (source-only constraints may be invisible). |
| Release change runs old inlined logic or hits removed member | Ordinary source propagation may be insufficient. | Mapping, `InlineMethodDetector`, minify-removal query, and `EffectedType`. |
| `Isolated process parsing failed` | Child JVM failed; in-process fallback may still populate index. | `ApkParserProcessLauncher` classpath/Java home, child output, fallback completion. |
| New constant value does not recompile callers | Structural `effectedSource` excludes inlined constants. | `constRefEffectedSourcePaths` and `03_deploy_const_ref.md`. |

## 6. Related Documents

- Device deployment & recovery: `03_deploy_core.md`, `03_deploy_complete.md`
- Constant-reference impact: `03_deploy_const_ref.md`
- Source compilation & D8 desugaring: `02_compile_source.md`
- Verification ownership (`DeployDataGeneratorTest`): `06_testing.md`
