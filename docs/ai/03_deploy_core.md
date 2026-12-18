# Deployment System: Core Deployment Mechanisms

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope

Device deploy lifecycle: payload classification, multi-APK scoping, install/swap, recovery, retries, Direct transports, and Native SO deploy (`deploy_compat/interface`: `04_engineering_compat.md`).

Entry points (`98_code_map.md`): `JuggDeployerHelper`, `JuggDeployOrchestrator`, `DeployFileManager`, `DeployDataPlanner`, `DeployStateRecover`, `DeployRetryHandler`, `AppSandboxExecutor`, `DirectOverlayWriter`, `NativeSandboxWriter`.

## 2. Payload Classification, Restart Rules, and Checkpoints

- `DeployType` precedence: `EMBEDDED` (rewrite+install) > `INSTALL` (base install) > `WARM_UP` (dry) > `COMPAT_HOT_FIX` (compat res APK) > `HOT_FIX` (`isNeedRestartApp`) > `HOT_RELOAD` (Apply Changes; nonempty still recreates Activity). Non-debuggable incremental switches to `EMBEDDED` first.
- `JuggDeployData.hasArtifactsRequiringAppRestart()` (top-level extension in `ArtifactRestartPolicy.kt`): sets `isNeedRestartApp=true` for hot-fix classes, nonempty overlay-only work, APK-root overlays, current Compose resources (nonempty), current Flutter JIT assets, native SO overlays, reinstall replay, or ARouter registration indices (incl. post-filter/replay).
  - APK-root = final path outside `res/**`, `assets/**`, `resources.arsc` (may over-restart unfamiliar classpath paths or miss `res/**`-like names).
  - Compose asset paths come from Gradle `packagingDir` (no fixed prefix); rely on compile-origin marker, not `assets/composeResources/`.
  - ARouter business classes/Autowired helpers alone do not restart; semantic cache hit does not prove no registration index.
- `isNeedRestartActivity`: true for non-warm-up nonempty payloads without restart -> `HOT_RELOAD` does **not** promise Activity preservation.
- `DeployDataPlanner` transient signals (survive retry; absent on warm-up/install): Compose origin from current compiled-file type; Flutter JIT only from current Flutter `Asset` staging (`assets/flutter_assets/kernel_blob.bin`, `vm_snapshot_data`, `isolate_snapshot_data`) before full-res adds baseline. Profile/Release AOT updates `libapp.so` via APK replacement.
- `FlutterJitCacheInvalidator`: overlays never update APK `lastUpdateTime`; Flutter gates `app_flutter` extraction on `res_timestamp-*`. Post-slice, `JuggDeployOrchestrator` deletes matching ordinary `res_timestamp-*` under `app_flutter`, then restarts. Missing timestamp succeeds; sandbox/verify error fails pre-commit (reconciled next run via overlay-ID recovery).

### Multi-APK Scoping, Staging, and Cache

- `JuggDeployData.filterForApks()`: **transport-only**. `DeployFileManager.commit()`, retry state, and `DeployHistoryManager` must use full `JuggDeployData`.
- Deploy key `(targetApk, relativePath)`: app/androidTest `resources.arsc` coexist; staging shadows same-target history; scoped staging Dex replaces unscoped history Dex at same path. `targetApkPaths` is real target set (`apkPath` is legacy anchor).
- Library Test APK backfill: self-targeting library Test APK backfill runs pre-replay; merge new overlay IDs into `lastDeployOverlayIds` immediately or next swap mismatches.
- Dependency-rollback Dex cleanup: pre-deploy post-dependency change, `JuggDeployOrchestrator` deletes device library Dex for rolled-back versions or reverted classes absent from payload; error warns and continues.
- androidTest launch failure: if `am instrument` fails post-deploy, `JuggDeployerHelper` still commits deploy state on the last target before returning launch failure.
- `JuggDeploymentService` / `JuggDeploymentCacheStore`: `<projectDir>/build/jugg/database/deploy_cache.db` (project-locked, atomic replace); memory cache invalidates on owner/generation/executor change.
  - Missing/incompatible cache triggers recovery, never invents a baseline. Missing APK throws `FileNotFoundException` from disk/memory cache (probe -> unavailable; full swap -> overlay mismatch -> reinstall); other parse errors stay intact. History, cache, and device overlay ID must agree; base install expects empty device ID despite cache storing base-install ID.

## 3. Install, Slicing, and Resource Boundaries

- Flow (`JuggDeployerHelper.deploy(isInstall)`): `install` stops app -> `JuggDeployTask` (by `applicationId`) -> `JuggDeployer.install` -> cache -> overlay IDs; `incremental` -> `getDeployData` -> Test APK backfill -> `updateApkFiles` (rewrite/sign/install) -> `DeployStateRecover` -> `JuggDeployOrchestrator` -> last device commits full data. Custom scripts: `03_deploy_system_app.md`.
- `JuggInstallSession` downgrade: `LaunchContextFactory.create()` binds `CompileUiHandler.confirmDeployPrompt()`. CLI/MCP auto-authorizes uninstall+reinstall (wipes data); IDE offers Allow downgrade (`adb install -d`, debuggable only, retries once and skips re-asking once enabled) / Uninstall+reinstall / Cancel; rejected retry never commits cache.
- `JuggDeployOrchestrator` slicing: official Apply Changes slices large work (nonfinal slices never recreate Activity; only first slice checks prior ID; later-slice error clears `code_cache/.overlay`). Direct transports send one batch; official redefiner attaches only without restart; Debug restarts pre-attach. First Compose overlay on Android 15/older IDE runs `ComposeResourceRestartHelper` (restarts twice).
- App-private overlay vs System UI / RemoteViews / WebView: overlays are app-private and never replace installed APKs. System UI, launcher, and `RemoteViews` resolve IDs from installed APK paths without app loaders—new notification/widget/shortcut IDs fail, existing retain old values (use baseline/`EMBEDDED`).
- `CompatDeployHelper`: compat res APK + enable flag for API < 30, ASUS, recorded compat device, or nonempty HarmonyOS `hw_sc.build.platform.version` (auto ASUS/HarmonyOS not persisted as Force). Staging + history Dex > `MAX_DEPLOYED_DEX_COUNT` (1000) tries Dex merge; error continues unmerged.

## 4. Recovery and Retry Contracts

- `DeployStateRecover` + `DirectOverlayStateChecker`: `MATCHED` keeps baseline, `MISMATCHED` (incl. missing cache) reinstalls, `UNKNOWN` tries dry deploy. Reinstall calls `resetAfterReinstall()` and flags replay restart; Direct recovery may defer launch until replay.
- `exceptOverlayIds`: checks history vs cache (detects same package across projects/devices), then cache vs device. Same-run retry/replay skips history-vs-cache (device ID advanced) while keeping cache-vs-device. Direct failure disables Direct Overlay during recovery/redeploy.
- Key `DeployRetryHandler.tryRetry()` & `CompatDeployHelper` constraints:
  - **OOM** (`OutOfMemoryError`, heap-space, GC-overhead): clears compat res-APK cache, stops retry/fallback in same IDE process. **DELTA `not found`**: waits for ADB, retries once in `FULL` mode. **`AdbLogWrapper.realErrorMessage`**: check before blaming wrapper; custom install scripts never auto-retry.
  - **`DeployRetryHandler` escalation**: `JuggDeployerHelper` stops on `retryReason == reason` (unwrapping `InterruptedByTimeoutException` to depth 16); stuck JVMTI retries must pass `JVMTI_STUCK_RETRY_REASON` so `timeOutRetryTimes` (0..3) escalates; match both `app restart` and `application restart`.
  - **`CompatDeployHelper` & `AdbCmdHelper`**: `CompatDeployRecord` treats null/empty `applications` as whole-device force compat—`clearCompatDeviceRecord()` must delete the record on last app (never write `emptyList()`). `startDefaultApp()` falls back strictly default launch -> `HOME` -> `am force-stop` (never arbitrary first Activity or silent return).

## 5. Direct Transport Boundaries

- **Official Apply Changes**: passes sandbox probe + Direct Overlay off; Deployer owns swap/redefine, orchestrator owns slicing/restart/recovery/commit.
- **Ordinary Direct Overlay**: device not ready or forced retry (Android 8+, cache, startup agent, matching ID); replaces overlay write only, always `needsRestart=true` (even foreground); clean `SKIPPED` may fall through to Apply Changes.
- **Direct app sandbox**: Android 8+ when `run-as`/UID/SELinux probe returns `INCOMPATIBLE` (independent of Direct switch/IDE readiness). Commits overlay, then optional dynamic attach: new in-memory Dex, JVMTI redefine (1 descriptor/Dex), Android 11+ host-APK `ResourcesLoader` only (not WebView/other pkgs), single main-process PID checked against known PIDs (recreates surviving incl. background Activities).
  - Structural edits, Android 8–10/APK-root/Compose res, or recoverable runtime errors restart on committed overlay; single batch + V4 terminal result; recovery/reinstall owns baseline repair.
- **Rootless compat import**: Direct sandbox selected, but shell/root `adbd`/noninteractive `su` fail -> external-files staging (`03_deploy_system_app.md`); Host commits only on matching `requestId` import success.
- **`AppSandboxExecutor` & SELinux/MCS**: official probe checks rollback-safe write, UID `10000..19999`, `code_cache` SELinux match; one mode shared by overlay writer, startup agent, dynamic agent. Direct privilege modes repair dynamic MCS on app dir and label executable `.so` (static `app_data_file:s0` blocks `platform_app` JVMTI exec); repair output isolated from command output.
- **`code_cache/.jugg_direct_resource_overlay`**: written during Direct startup-agent prep; required on cold start for `InstrumentationHooks`/`ResourceOverlays` host-APK loading.
- **`DirectOverlayWriter.write()`**: verifies expected device ID pre-mutation, writes files, writes new ID last (pre-mutation error -> `SKIPPED`; post-mutation or missing old ID -> `FAILED_DIRTY`, **must not** fall back/claim rollback). Android 14+ W^X `chmod 0444` DEX requires targeted `rm -f` before `unzip -oq` (`writeLock` serializes temp-ZIP cleanup).
- **`DirectOverlayWriteRequestBuilder` & `IdeaDeviceAdb`**: `build()` must dedup paths across `newClasses`/`modifiedClasses`/`fileOverlays` before zipping (`ZipException: duplicate entry` forces fallback). `execAdbShellScriptNoFallback()` uses a 300s no-output timeout (not 5s) + heartbeats; `execAdbShellCmdStreaming()` buffers raw bytes to `\n`/`flush()` before UTF-8 decode.
- **`isDeviceReadyDeploy=false` (Eel / older IDE)**: Studio lacks deployable client (`ideClientPids` = IDE/DDMLib, not `pidof`), **not** absent process. Older IDEs may report `NO_DEPLOYABLE_APP` with foreground app; ordinary Direct Overlay restarts and promotes `HOT_RELOAD` to `HOT_FIX` (Direct sandbox can preserve process).

## 6. Native Library (SO) Incremental Deployment and Recovery

- **`JuggDeployData.nativeLibraryOverlays`**: independent of resources/`isFullRes`; affects `isEmpty`, restart (SO always restarts), APK filtering; final slice only.
- **Size & transport**: SO hot update on + API >= 26 -> ordinary SOs join APK-scoped overlays; `DeployItem.shouldUseFileBackedNativeLib()` routes >= 256 MiB (`268,435,456` bytes) via `.jugg_big_so_checksum` overlay (APK/checksum + prior ID), then `NativeSandboxWriter` publishes to `code_cache/.overlay/<apkName>/lib/<abi>/` post-swap. Off or API < 26 -> `updateApkFiles` (APK rewrite/sign/install).
- **Commit & rollback redlines**: only full success commits cache/history. Post-swap error uses overlay-ID recovery; **transfer/publish failure never falls back to APK**. In `NativeSandboxWriter.publish()`, POSIX `set -e` ignores mid-chain `&&` failures so trailing `echo "__JUGG_NATIVE_OVERLAY__ OK"` still prints and corrupts history—end every mutation step with `|| exit 1`. Publish error restores old files; runtime reads only committed overlay dirs with `id`.
- **`NativeLibraryDelta` baseline prohibition**: created per device round (never in `JuggDeployData`/`NativeSandboxWriteRequest`); lazily indexes deployed snapshots from `DeployHistoryManager`/`CompileContextDb` by `(apkPath, entryName)` once/round. **Never** use staging as old content, add a baseline DB, extract old SO from APK, or pull from device. Device SHA-256 must match local old snapshot pre-patch.
- **Patcher sandbox & fallback cap**: HDiffPatch caches under `/data/local/tmp/jugg/hdiffpatch/`, copies to `.jugg_native_stage/<sessionId>/hpatchz`, `chmod 700`, probes & runs there (**shell exec != `run-as` exec**), streams pending output, verifies SHA-256.
  - **At most one** full-transfer fallback (after deleting partial pending) for missing/mismatched baseline, unexecutable tool, non-shrinking patch, or recoverable encode/decode/checksum failure; **never** on cancel, ADB error, device I/O, or no-space.
- **`CompileContextDb` & reinstall**: saves native snapshots per APK. Reinstall replays historical SOs only with SO hot update on (staging overrides history); custom install cleanup removes `.overlay` + `.jugg_native_stage` when accessible.

## 7. Investigation Boundaries

| Observation | Establishes | Next discriminating evidence |
|---|---|---|
| `Deploy state not match, start reinstalling app...` | Recovery rejected checkpoint; source unknown. | `DeployStateRecover.tryDryDeploy()`, cache, `DirectOverlayStateChecker.checkRecover()`, device ID. |
| `OVERLAY_ID_MISMATCH` | Optimistic swap rejected checkpoint; writer unknown. | `exceptOverlayIds`, cache SHA/base flag, device ID. |
| `NO_DEPLOYABLE_APP` + foreground app | IDE client discovery failed, not process/sandbox. | `ideClientPids` vs `pidof`, `run-as` probe, `idea.log`. |
| Direct write failure | `SKIPPED` vs `FAILED_DIRTY` opposite fallback safety. | `DirectOverlayWriter` marker/output pre-fallback. |
| Flutter Debug edit runs old code | New overlay coexists with old `app_flutter`. | `flutterJitRuntimeFiles`, timestamp invalidation, restart, ID. |
| Multi-APK / androidTest wrong APK | Possible legacy single-APK scoping. | `targetApkPaths`, `groupByApplicationId()`, deploy keys. |

## 8. Related

Run: `03_deploy_complete.md` | Effect analysis: `03_deploy_data_generator.md` | JVMTI: `03_runtime_jvmti.md` | System app: `03_deploy_system_app.md` | Testing: `06_testing.md`
