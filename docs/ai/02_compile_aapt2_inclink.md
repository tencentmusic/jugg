# AAPT2 Native Incremental Linker

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope, Provenance, and Entry Points

Owns the C++ incremental-link algorithm, daemon state, and native diagnostics under `aapt2-inclink/source/` (all native paths below are relative to it). Edit `aapt2-inclink/source/` directly; standalone builds read it directly while Gradle packages prebuilts in `aapt2-inclink/src/main/resources/tools/`. Jugg caller & host builds: `02_compile_resource.md`, `02_compile_aapt2_build.md`.

Entry points:
- `Main.cpp` (`MainCommand`, `DaemonCommand::Action()`); `cmd/IncLink.cpp` / `IncLink.h` (`IncLinkCommand::Action()`, `IncLinker`—`#include`s `cmd/Link.cpp` and privately inherits `Linker`)
- `cmd/Link.cpp` (`LinkContext`, `MergePath()`, `WriteApk()`, `ResourceFileFlattener::Flatten()`); `link/TableMerger.cpp` (`MergeFile()`, `IsMergedFile()`)
- `compile/IdAssigner.cpp`, `link/ReferenceLinker.cpp`, `link/XmlCompatVersioner.cpp`, `ResourceTable.cpp` (`AddResourceMangledKeepOriginalIfCollision()`)

- Provenance: import `6361ca80c` records AOSP `a707013b78cea3586fdadf9a2f04932e823d7504` (Android release label unestablished); subtree imports through `b5b59b2ac` (Android 14 `Android.bp` compat only, not new upstream baseline). Inspect history without prefix: `git show <commit> -- cmd/IncLink.cpp`.
- Design priority: APK loading was historically ~4–5x faster than replaying all `.flat` files (unrecorded dataset) and preserves assigned IDs without `--emit-ids`/`--stable-ids`. Design is near-stable: avoid rare-case compat changes that add latency or regression risk.

## 2. Process State and Daemon Contract

| State | Lifetime & Cross-Invocation Meaning |
|---|---|
| `_cacheIncLink` | Single process-global cache (not APK-keyed); initialized by successful `--load` and reused across calls. |
| `final_table_`, Manifest, symbols | Retained across increments; baseline IDs stay fixed while new entries get IDs via `IdAssigner`. Manifest is replaceable. |
| `LinkContext` | Retains load-time package, SDK, and symbols; `updateContextOnInc()` refreshes diagnostics only. |
| `LinkOptions` | Replaced per incremental call; updating options never reruns load init. |
| `table_merger_` | Recreated per `IncLinkAdv()`; merged-file membership selects this invocation's emitted files. |

- `DaemonCommand::Action()`: prints `Ready` to stdout, reads command + one arg per line terminated by an empty line, writes `Error` (on nonzero) and `Done` to stderr.
- `inclink --load`: takes exactly one positional APK (`-I` supplies deps such as a feature's base APK); `-o` and `--manifest` are required parser flags ignored for I/O on load (Jugg passes placeholders). Jugg owns one daemon per APK path.

## 3. Algorithm, Mutation, and Compatibility Constraints

- `IncLinker::LoadFromApk()`: clones APK Manifest, derives package, loads `-I` symbols, copies table entries/IDs/visibility into `final_table_` string pool, adds binary APK dep symbols, imports styleables, exports Manifest symbols, prepends `final_table_` as symbol source. Without `--no-resource-removal`, load strips resources lacking default configs (distinct from incremental deletion, which has no protocol).
- Feature APK tables (`fb05994ae`): `<appPkg>.<splitName>` tables restore compilation package and feature package ID on load; `WriteApk()` rewrites output package and restores the in-memory name afterward.
- `IncLinker::IncLinkAdv()` selective merge: merges current inputs via `MergePath(input, true)` (overlay addition on) and records supplied destination `ResourceConfigValue`s (including in-place style merges returning keep-original; config/product isolated; recreated per call).
- `ReferenceLinker` retained-value rule: validates only selected values + load-time styleables; untouched binary baseline values keep compiled IDs/items unvalidated, while current inputs referencing absent baseline targets still fail (selection keys on containing value, not target ID). Ordinary `link` links the full table.
- `ResourceFileFlattener::Flatten()` (`84ee7999a`, `a5fbab9eb`): emits the **accumulated resource table** plus **only current-invocation files** selected via `TableMerger::IsMergedFile()` (backing file + current merged source path); APK-loaded file refs remain for lookup without replaying historical bytes.
- Manifest replacement (`35a087668`): replaces retained Manifest only when `--manifest` opens and XML parses/processes cleanly (open error reuses prior Manifest; parse/process error fails). `WriteApk()` always writes Manifest; Jugg filters unchanged output.
- R-generation gate: compares per-type entry counts pre/post merge (`5aa0b8bf8`; config changes/value edits do not trigger). `--force-generate-java` bypasses the count gate only when a Java or text-symbol output path is requested (`94ba66c8c`).
- Dirty-table & cache-failure boundary: `IncLinkAdv()` mutates `final_table_` before `IdAssigner`/`ReferenceLinker` without rollback; `IncLinkCommand::Action()` deletes old `_cacheIncLink` pre-reload without nulling on load failure. Jugg's `ArscCompiler` must discard and recreate the daemon on load failure or empty link output.
- `processStyleableFile()` (`c655e3cfd`, `7a5dc3273`, `1d0fd7c3c`, `c85dde759`): load-time `name:attr1,attr2` creates public styleables (including empty); local attrs resolve with empty package, external attrs (`android_layout_gravity`) split at first `_`; missing attrs warn and skip, shifting array indices without failing load.
- `processResGuardMappingFile()` (`911da7b12`, `caa40509f`, `93314bfef`): load-time `type:original:obfuscated` indexed as `(type, obfuscated) -> original` (no package key); restores entry names (keeping IDs) and named refs in refs/attrs/styles/styleables/arrays/plurals. Both styleables and mapping are load-time only (increment paths never rebuild `final_table_`; open errors warn and omit).
- `XmlCompatVersioner::Process()` (`4fcc2f32c`, `72d36996f`): when an existing `layout-v22` matches an edited default layout's non-SDK qualifiers, `ResourceFileFlattener` forces v22 regeneration (unless an explicit matching v22 file is in this merge), inserting via `AddResourceMangledKeepOriginalIfCollision()`.

## 4. Diagnostic Producers

| Diagnostic | Producer and Condition |
|---|---|
| `no cache data found, run with --load first` | `IncLinkCommand::Action()`: `_cacheIncLink == NULL` on incremental call. |
| `multiply apk load not supported` | `LoadFromApk()`: positional input count not 0 or 1 (`0` -> `no apk provided`). |
| `failed parsing input` | `IncLinkAdv()`: `MergePath(input, true)` failed (details emitted in merge). |
| `failed assigning IDs` | `IncLinkAdv()`: `IdAssigner::Consume()` failed. |
| `failed linking references` | `IncLinkAdv()`: `ReferenceLinker::Consume()` failed. |
| `Unable to find attr ..., ignore attr` | `processStyleableFile()`: local/external attr missed; attr skipped. |
| `isRJavaChange true` / `false` | `IncLinkAdv()` count-gate result pre-ID/ref link (`--force-generate-java` separate). |

## 5. Verification & Related Documents

- Native tests: `aapt2_link_tests` (`ReferenceLinker_test.cpp`, `TableMerger_test.cpp`, `Link_test.cpp`, `XmlCompatVersioner_test.cpp`) and `scripts/test_retained_resources.py` (daemon load, increments, reload, patched binary baseline).
- Build, caller & policy: `02_compile_aapt2_build.md` (local builds never update Gradle prebuilts), `02_compile_resource.md`, `09_plugin_runtime_debug.md`, `06_testing.md`.
