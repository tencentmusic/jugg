# Shared Runtime Utilities

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope and Entry Points

Cross-module runtime invariants shared by compile, deploy, IDEA, standalone, and MCP.

Entry points under `main/src/main/java/com/sickworm/intellij/jugg/`:
- `project/runtime/` (paths, locks, cache reuse/snapshots, worktree profiles), `apk/`, `git/`, `platform/`, `server/`, `diagnostics/`.

## 2. Paths, Locks, and Settings Boundaries

- `[Lock hierarchy]` Strictly **Project Runtime Lock (cross-process file lease) → Global Resource Lock (`~/.jugg`, synchronous leaf)**. Under Global Lock, do bounded local I/O only: never acquire a Project Lock, wait on network/process/future, or invoke business callbacks; download/verify outside, then recheck and publish atomically.
- `[~/.juggdir 3-side sync]` `~/.juggdir` stores `juggdir: <absolute path>` (missing/malformed → `~/.jugg`, temp fallback if unwritable; error if neither writable). JVM callers & Java 11 `StandaloneBootstrap` share `JuggGlobalPathManager` source (with Kotlin deps); CLI/hooks share `jugg_paths.py`. Process-local `jugg.root.dir` is rejected by IDE migration. Cache/DB stay in `build/jugg`; logs/investigations use active global root.
- `[Settings effects & log shortcuts]` Revisioned global effects (`backupClasspathRevision`, `deviceCompatRevision`, `nativeSandboxRevision`) apply under project write lock before baseline recovery and ack in `build/jugg/settings_applied.json`. `build/jugg/log` and `compile_latest.log` are best-effort shortcuts whose absence never proves missing `compile_*.log` (`09_plugin_runtime_debug.md`).

## 3. Cache Reuse, Rollback, and Worktree Profiles

- `[CompileCacheCopier]` Relocates classpath to `build/jugg/classpath/root/`, remaps deployed artifacts by logical APK, strips signing creds, rejects sensitive args or consumed CI copies, checks SHA-256 across all artifacts, and runs nested Git removal checks under target lock right before replacement.
- `[CompileCacheSnapshotStore]` Slots key on `(branch, module, buildVariant, buildTarget, compileCommand)` with `quickStateKey`, immutable IDs, and active-use leases. Only explicit saves/IDE switch backups evict same-project ordinary snapshots (outgoing never evicts incoming); named snapshots count against both quotas and need explicit delete/replace; quota drops enforce on next save.
- `[Empty log & forced_recompile_paths.json]` Reverted compiled inputs leave stale bytecode despite clean Git diff (Git refresh includes staged edits); export adds live compiled paths to `deploy_history.db/forced_recompile_paths.json` until deploy/full build. Pending first-round log alone cannot certify inputs (runtime tracks ownership): live empty log + no staged files is safe, post-restart compiles cannot certify earlier rounds—refuse export without a live record.
- `[.cache_import_tx.json]` Import journal protects previous baseline, transient outputs, deploy indexes, settings receipt, and pending inputs (absent-path markers distinguish created vs restored paths). Startup recovery precedes dir checks; running Hosts recover interrupted imports under project write lock before settings/baseline reload, cleaning only that journal's transaction.
- `[WorktreeRunConfigurationMigrator]` Profiles live in `build/jugg/config/run_configurations/<UUID>.json` + `current_run_configuration.json` (atomic write, owner-only POSIX perms, `toString()` hides passwords). Fresh linked Git worktrees or `repo --reference` (`.repo/projects/<rel>.git`, `repo.reference`, `objects/info/alternates` same-repo) copy via `GitManager.listSiblingWorktrees()` (newest `full_build_info.json` → main → pointer) before `defaultCompileSettings`.
- `[run_configuration_init.json]` Persists non-secret init/adoption metadata under `.gradle/jugg/` so Gradle `clean` or user deletes never re-trigger migration; excluded from rsync push rules.
- `[Remote redaction & PTY]` `RemoteGradleCompileClient` logs full values only for `JAVA_HOME`/`ANDROID_HOME`/`ANDROID_SDK_ROOT`/`GRADLE_USER_HOME`. PTY shells disable echo pre-env (failure aborts); `RemoteUserCommand` omits bodies from persistent logs. Start/setup errors omit argv/env/auth; logging failure never alters outcome.

## 4. APK and Resource Publication

- `[ApkFileModifier.insertAndResign / ResourceApkModifier]` Rewrite same-dir temp file; atomically replace only after insert/zipalign/sign/verify pass (original intact on failure). Byte inserts keep JVM ≥ 14 `STORED`; only file-backed native entries stream-rewrite (inherits baseline compression, checks CRC, fails >4 GiB classic-ZIP or baseline-absent large entries). `ResourceApkModifier` closes ZipFS pre-publish.
- `[CustomApkSignScriptRunner]` Replaces signing only (no local `SigningConfig` needed) before common verify + replace. On macOS/Linux, literal `$1` receives the APK in place; else (and Windows) escaped absolute APK path appends. Default zipalign/apksigner escape args individually, retry `PlatformApi.allAvailableJavaHomes()`, and verify with winning `JAVA_HOME`.
- `[tmp/extracted_classes]` `CompileEffectAnalyzer` extracts dependency classes here; `DeployFileManager.init` clears only this child on baseline rebuild/recovery/CLI init (never on ordinary incremental rounds).

## 5. Backend, Hot Update, and Diagnostics Privacy

- `[Public vs internal servers.json]` `buildPluginInternal` packages `config/servers.json`; public `buildPlugin` omits it. `JuggServerChooser` lazily saves nonempty bundled rules to `JuggSettings.inheritedServerRulesJson` (migrated from `jugg.inheritedServerRulesJson`, blocked from defaults reflection). Precedence: Custom Server (`expiry -1`) → project `servers` (incl. empty) → bundled/inherited. Fresh public installs stay backend-free (`serverUrl` alone ≠ internal identity).
- `[Dual-Host reportRunFailure]` IDEA & standalone finalize Run failures via `JuggServer.reportRunFailure` (`SupervisorJob` child; never alters RunResult). `autoUploadFailureLogs` checks `autoUploadFailureLogsExcludeRegex` on final summary only (empty = allow; invalid regex fails closed), packs diagnostic bundle + 2 newest real `compile_*.log` from active Host dir (`standlone_cli/` for standalone; no aliases/logcat), and uploads async to backend (no retry/public fallback).
- `[Diagnostic redaction split]` Manual backend reports upload unredacted (`redaction=none`) to selected backend `/report_issue` (no confirm/public fallback). Public (`https://jugg.sickworm.com/report_issue`) & local-save bundles redact logs; public HTTPS rejects raw bundles, public domain cannot be raw backend, redirects disabled; project secrets always redact. Bind one target snapshot across prepare + upload.
- `[No-auto-upload raw scene redline]` `InvestigationSnapshotBuilder` writes raw local evidence under `<globalRoot>/investigations/<project>_<pathHash>/` (outside build/remote sync, 30-day cleanup). Strictly separate from upload bundles and **never uploaded automatically**; optional Issue handoff uses a public-safe prefilled URL with user review and no invented Report ID.
- `[standalone_load_manifest.json / managedBy / releaseBuildId]` `JuggHotUpdateManager` publishes immutable JARs under global lock (90-day GC) with separate IDEA/standalone manifests. Compatible updates switch active manifests; reinstall updates stage candidates untouched, activating standalone next startup only on exact `releaseBuildId` match. Standalone runtimes (any `managedBy`) auto-refresh only when strictly newer (version + `releaseBuildId`) or missing tooling.

## 6. Host, Git, and Remote Sync Boundaries

- `[PlatformApi ClassLoader redline]` `PlatformApi.impl` is Host-injected (`main` never calls IDEA APIs). On hot update, `PlatformApi`, its interface/impl, and direct Jugg descriptor types **must stay Host-loaded together** to avoid duplicate static state and loader-constraint errors. `IDeployTargetManager` isolates per-project devices in standalone.
- `[JGit Pack.loadedIdx & Worktree HEAD]` `GitManager` must close `Repository` on every path (`Git.wrap` does not close it); `PackedGitLimit` does not cap `Pack.loadedIdx` retention. `WorktreeFileRepository.resolveWorktreeHeadRef` must handle detached SHA-1 via `ObjectId.isId()` -> `ObjectIdRef.Unpeeled` across `exactRef`/`getRefs(ALL)`.
- `[FileLogger symlink & interrupt safety]` `deleteLegacyLogPath`/`copyLegacyLogPath` must check `Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)` so Standalone-created `build/jugg/log/standlone_cli` symlinks are never traversed/wiped. `NoLockRotatingFileHandler.publish()` uses `LinkedBlockingQueue.put()`, throwing `InterruptedException` on interrupted shutdown threads (e.g., `Aapt2DaemonInvoker.OutputReader`).
- `[Rsync transfer-root globs]` Fixed `.gradle`/`build` groups stay active; once customized, only saved patterns apply (empty = none). Patterns are **transfer-root globs, not gitignore**: `.git/` matches any depth, `/.git/` only transfer root (`;`/newline sep, `,` compat; reject `..`, quotes, Windows absolute paths).
- `[Remote $HOME]` Resolves transiently post-SSH (`""` → `$HOME/remote`, relative → under `$HOME`, explicit absolute skips lookup; missing/non-absolute `$HOME` fails explicitly without guessing/reauth; cleared on reconnect via `onRemoteSyncPathResolved`).
- `[Windows rsync & Cygwin]` `SyncFileCommand` uses `-av --delete`; only Windows omits `--copy-unsafe-links`, picks first absolute `PATH` `rsync.exe` + same-dir Cygwin `ssh`/`cygpath` (no fixed-dir/system-OpenSSH fallback), requires Linux/Darwin `uname`, chmods `gradlew` only on Windows full/dry-run, and prefers key auth over per-process askpass.
- `[Remote Expect & auth watchdog]` `buildExpectCommand` passes bash/password via `/usr/bin/env JUGG_EXPECT_COMMAND=... JUGG_EXPECT_PASSWORD=...` into Expect `$env(...)` (Tcl double quotes expand `$__jugg_exit`, breaking rsync). `RemoteCommandExecutor.execute` sets `allowInteractiveAuth=false` + `resetCanceled=false` under an `AtomicBoolean` watchdog so headless CLI/MCP never deadlocks or drops early cancel.
- `[AdbCliShellExecutor]` Bounds IDEA ADB CLI fallback with `waitFor(timeout)` + `destroyForcibly()` so wedged devices never stall async MCP deploy jobs.
- `[Remote bounded retries & BSD find]` Retry once (3 s, cancellable) **only** for `cygpath` `STATUS_SHARING_VIOLATION` (`0xC0000043`), retry classpath rsync exit 23 once **only** for explicit symlink `ENOENT` (never replay auth/network/cancel), and use BSD-safe `find .` in `FindOutputCommand`.

Related: `02_compile_core.md`, `03_deploy_core.md`, `03_deploy_system_app.md`, `04_engineering_project.md`, `04_engineering_ide.md`, `04_engineering_compat.md`, `08_mcp_design.md`, `09_plugin_runtime_debug.md`.
