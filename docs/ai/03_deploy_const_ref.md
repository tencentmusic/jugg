# Constant-Reference Impact Analysis

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope

ConstRef finds source files that must recompile after an inlinable Java/Kotlin constant changes. Covers edit-to-commit state, parser/schema boundaries, cross-worktree cache reuse, CI baseline indexing, and diagnostic limits. Structural class-reference propagation is in `03_deploy_data_generator.md`.

Entry points (full paths in `98_code_map.md`):
- Lifecycle & query handoff: `DeployFileManager`, `CompileEffectAnalyzer`, `DeployDataGenerator`, `ConstRefEffectProvider`, `ConstRefEngine`.
- Parsing & resolution: `ConstRefAnalyzer`, `JavaConstParser`, `KotlinConstParser`, `ConstRefChangeTracker`, `ConstRefImpactResolver`.
- Persistence & CI: `ConstRefCacheDatabase`, `RepoSharedFingerprintStore`, `CiConstRefBaseline`.

## 2. State Lifecycle and Call Chain

```text
DeployFileManager.addChangedFile(Java/Kotlin)
  -> ConstRefEngine marks current file editing and queues previous file
DeployFileManager.removeChangedFile(Java/Kotlin source-root path)
  -> ConstRefEngine clears pending/session/change state; schedules DB delete (NO caller recompile)
DeployFileManager.updateModuleInfos()
  -> registers source roots; schedules background FULL_SCAN after 10s startup delay
DeployFileManager.getRecompileFiles() -> CompileEffectAnalyzer -> DeployDataGenerator.buildDeployData(original paths)
  -> ConstRefEffectProvider.ensureReadyForRecompile(timeout 5s)
     flushes editing file; analyzes target paths on this wait, independent of FULL_SCAN
  -> ConstRefChangeTracker.peekDefinitionDiff() -> ConstRefImpactResolver queries DB candidates
  -> populates JuggDeployData.constRefEffectedSourcePaths (recursive rounds do NOT requery originals)
successful deploy -> DeployFileManager.commit() -> ConstRefEngine.acknowledgeEffectedFilesAfterDeployCommit()
```

- **Definition keys & removal asymmetry**: Key is `(fqClassName, constName)`. Changed keys require actual type/value/signature differences (whitespace ignored). Removing a constant or converting `const -> val` inside an analyzed file creates a removed key that retains old reference candidates; deleting the whole source file instead runs cleanup-only state/DB removal and emits no caller-recompile input.
- **Parser & visibility rules**:
  - `JavaConstParser`: Indexes inlinable `static final` fields plus implicitly `static final` interface/annotation fields without explicit modifiers. Ordinary nested classes still require explicit modifiers; private, non-final, non-static, and non-inlineable values are excluded.
  - `KotlinConstParser`: Serializes Kotlin PSI access; indexes top-level, object, companion, and nested `const val`. Named companions index both `Owner.CONST` and `Owner.Name.CONST` (including alias imports); recursive nested definitions preserve `Owner.Companion.Nested` or `Owner.Name.Nested`. Private `const val` is excluded (already in the first compile batch).
  - Reference candidates are syntax-only (comments/string literals ignored) and do not require the target definition to be scanned first. `ConstRefImpactResolver` matches owner/import/package forms conservatively (extra recompile beats missed inline constant).
- **Peek-vs-consume contract**: Impact lookup *peeks* changed/removed keys and records paths awaiting acknowledgment without consuming them. If compile or deploy fails, the diff stays pending for the next Run; only `DeployFileManager.commit()` after successful deploy clears it.
  - `constRefEffectedSourcePaths` is separate from structural `effectedSourceAndClassNodes`. ConstRef propagation routes recompiled ARouter consumers through semantic comparison even when source text is unchanged.
- **Readiness & degradation**: `awaitAnalysis()` clears stale completion timestamps, flushes the editing file, and waits on target paths independently of background `FULL_SCAN`. On timeout, it logs unready paths and still queries completed cache. Readiness or query exceptions warn and degrade ConstRef while main compile/deploy continues; an empty result therefore never proves zero constant references.

## 3. Cache, Schema, and Recovery Boundaries

- **Two-tier SQLite model (`ConstRefCacheDatabase`)**: Separates per-worktree `path + mtime -> checksum` baselines from repo-wide `path + checksum -> analysis` versions. Definitions and syntax candidates point to an analysis version; affected files are reconstructed only for locally existing paths.
- **Cross-worktree repo identity (`RepoSharedFingerprintStore`)**: Normalizes network Git origin (host, nondefault port, path; credentials and `.git` stripped) to unify clones and linked worktrees; falls back to common Git dir in IDE when no usable origin exists.
  - Queries span all registered repos, prefer each worktree's mapped checksum over newest analysis, and prune versions only when unreferenced. On constant revert (`A -> B -> A`), `touchFileAnalysis()` hits cache reuse—`analyzeFiles()` must read `previousMtimeChecksum` first and update `ConstRefChangeTracker` when reused definitions differ from prior snapshot (preserving unconsumed diffs when equal). An in-process LRU/TTL cache accelerates recent lookups independently.
- **Lazy init, corruption recovery & locking**: `ConstRefEngine` initializes DB/fingerprint runtime lazily from `JuggPathManager` paths. Failed initial setup disables ConstRef as a no-op for the process. For an initialized DB, recognized runtime corruption closes/rebuilds the DB and retries the operation once; if recovery fails, only that call degrades. Writes to the same DB path serialize across Projects in-process; reads do not take that lock.
- **Schema versions**: Changes to parser visibility or index semantics require a schema bump and full reparse (never reuse stale snapshots): v7 may miss implicit Java interface/annotation constants; v8 and earlier miss named-companion aliases/nested definitions; v10 rebuilds indices previously keyed by absolute repository path.
- **Throttling & cleanup**: Background full scan and file-change analysis may throttle, while pre-compile/on-demand paths default to zero delay. SQLite busy/locked delete cleanup uses bounded background retries with deduplicated requeue. Reschedule/release cancellation is not a runtime failure.

## 4. CI Baseline Index

- `CiConstRefBaseline`: Runs in parallel with baseline backup after Gradle completes, skipping build outputs and declared external generated roots.
- Seeding & atomic publish: Optionally seeds a temp DB from extracted `previousBaselineDir`, reuses analyses by content checksum, prunes stale versions, and publishes the closed DB atomically at `database/const_ref/const_ref_shared.db`. Missing/unreadable seed falls back to cold scan; failed scan discards partial index.
- CI identity & incremental use: Keyed by project-relative paths plus normalized origin when available (omits `RepoSharedFingerprintStore`). Incremental CI registers model roots and changed files before impact analysis and collects outputs from all rounds before DEX merge; missing/incompatible baseline index limits caller discovery.

## 5. Diagnostic Boundaries

| Observation | What it establishes | Next discriminating evidence |
|---|---|---|
| `constRefEffectedSourcePaths` is empty | No path returned by this query; readiness timeout, query error, or unchanged keys remain possible. | Original changed paths from `CompileEffectAnalyzer`, `ConstRefEngine` diff, readiness, candidate query. |
| `analysis not ready` / `awaitAnalysis timeout` | Target analysis missed the wait window; background full scan is not the compile gate. | `unreadyPathCount`, `pendingSourceDirCount`, target file timeline, completed-cache result. |
| `ConstRefEngine effected definition changes` shows `<missing> -> [type:value]` | Old baseline was absent; log cannot prove this Run changed the constant. | Prior DB/schema version, save/delete timeline, actual old/new source. |
| Same source recompiles on next Run | Prior failed compile/deploy may have preserved the unacknowledged diff. | Confirm whether `DeployFileManager.commit()` and acknowledgment ran after deploy. |
| `const -> val` or in-file removal misses callers | Removed-key lookup may be incomplete (distinct from cleanup-only whole-file delete). | `ConstRefChangeTracker` removed keys, candidate rows, source-root classification. |
| IDE stalls during ConstRef | ConstRef log alone does not identify the blocking owner. | Align `compile_latest.log`, `idea.log`/freeze dump, and `ConstRefEngine` timeline (`09_plugin_runtime_debug.md`). |

For cache misses or slow cold scans, inspect `ConstRefEngine checksum resolve stats`, `RepoSharedFingerprintStore`, and the per-worktree `mtime` map. Missing log lines are evidence only after verifying the log window collected.

## 6. Related Documents

- Class-reference propagation: `03_deploy_data_generator.md`
- Compile/deploy orchestration: `02_compile_core.md`, `03_deploy_core.md`
- Verification ownership (`JavaConstParserTest`, `ConstRefIntegrationTest`, `ConstRefCacheDatabaseTest`): `06_testing.md`
- Runtime investigation: `09_plugin_runtime_debug.md`
