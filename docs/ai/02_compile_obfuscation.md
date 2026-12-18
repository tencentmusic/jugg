# Compilation System: Release Obfuscation

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope & Entry Points

Explains how incremental DEX preserves an installed minified APK's names, how inline effects produce `_jugg_fix` bridges, and what release runtime errors prove. Source/D8: `02_compile_source.md`; minify effects: `03_deploy_data_generator.md`.

Entry points:
- `SourceCompiler.compileDexOutputs()` (`compiler/source/`); `CompileEffectAnalyzer.getMinifyInfo()` (`deploy/`)
- `DexMinifyCompiler.initIfNeeded()`, `preObfuscateForMinifyInfo()`, `generateJuggFixClasses()` (`compiler/obfuscation/`)
- `DexObfuscator.obfuscateWithInlineRedirect()`, `renameDexClassDeclaration()`, `R8MappingReader`, `R8UsageReader`; `GradleApplicationInjector`
- Unused path: `ClassMinifyCompiler`/`ClassObfuscator` have no production call site—follow `SourceCompiler` -> `DexMinifyCompiler`.

## 2. Cross-Stage Flow and State Boundaries

Handoff: `minifyEnabled == true` -> D8 (`temp/un_minify`) -> `DexMinifyCompiler.initIfNeeded()` (`mapping.txt`) -> `preObfuscateForMinifyInfo()` -> `MinifyInfo` + original `.class` -> `generateJuggFixClasses()` (`usage.txt` rewrite -> D8 -> remap -> `renameDexClassDeclaration()` to `<obf>_jugg_fix`) -> `obfuscateWithInlineRedirect()` -> staging.

- `ICompileContext.isMinified` & `mapping.txt`: `isMinified` is true only for explicit `ModuleInfo.minifyEnabled == true` (stale `mapping.txt` never enables minify; disabled minify skips this stage). When enabled, missing `build/outputs/mapping/<variant>/mapping.txt` warns and fails before DEX remapping.
- `GradleApplicationInjector`: injects `build/jugg/proguard-rules.pro` for minified build types to keep `Application`/`AppComponentFactory` subclasses and suppress R8 warnings for Dragonfly Kotlin refs, `org.jetbrains.annotations.NotNull`/`Nullable`, and optional `androidx.compose.runtime.tooling.CompositionGroup` (omitted in Java-only apps). Suppressed warnings never prove incremental DEX remapping is valid.
- `preObfuscateForMinifyInfo()`: deploy DB stores APK obfuscated names while D8 emits original names; failed temp remap falls back to original DEX for that query, so "missing class" requires checking both temp input and DB names.
- `R8UsageReader` (`usage.txt`): optional; affects only `_jugg_fix` input methods (exact signature preferred; name-only only when both usage and bytecode have one method of that name; recorded fields ignored here). Missing/unreadable file warns and disables bridge rewrite only, without stopping ordinary remapping.
- `DexMinifyCompiler.initIfNeeded()`: cache `DexObfuscator` and `R8UsageReader` by `fileCacheKey()` (`path + lastModified + length`), not path/init-flag alone; otherwise rebuilding and overwriting `mapping.txt`/`usage.txt` reuses stale mappings.
- `_jugg_fix` bridge & partial failure: `renameDexClassDeclaration()` keeps code-body refs to original obfuscated class while renaming its declaration and stripping fields/`<clinit>` (not a second initialized copy). Bridge generation catches errors and can emit fewer files while ordinary DEX continues, yet `MinifyInfo` still drives redirects—`Generated N _jugg_fix DEX files` never proves every redirect target exists.
- `Obfuscated:` log: debug summary of processed DEX only (unremapped DEX copies verbatim); never proves every definition or ref was remapped.

## 3. Diagnostic Boundaries

| Observation | Proves | Does NOT prove | Next check |
|---|---|---|---|
| Annotation / reflection lookup fails | Runtime descriptor/name mismatch | Which visitor step failed | Staged annotation `DexType`/nested values vs APK DEX and `mapping.txt` |
| `NoClassDefFoundError` | Unresolved type ref in staged DEX | Mapping file absent | Class literal/array/proto/invoke-custom/exception/type op in `dexdump -a` vs APK |
| `IllegalAccessError` / `IncompatibleClassChangeError` | Access widening or invoke opcode mismatch vs `-allowaccessmodification` | Source visibility invalid | Access flags and same-class non-ctor direct->virtual invoke in staged vs APK DEX |
| `AbstractMethodError` on new class / lambda | Unmapped declaration missed interface/superclass rename | Superclass mapping absent | Implemented method names vs mapped hierarchy in `mapping.txt` |
| `NoSuchMethodError` on Kotlin facade / kept class | Proto or synthesized/identity mapping collision | Method stripped | DEX proto vs normalized mapping (identity must not override real renames) and APK |

Confirm selected variant and loaded `mapping.txt` first, then compare staged vs APK DEX (`dexdump -a`), keeping exact exception and descriptor.

## 4. Related Documents

- Source/D8, minify effects & runtime logs: `02_compile_source.md`, `03_deploy_data_generator.md`, `09_plugin_runtime_debug.md`
