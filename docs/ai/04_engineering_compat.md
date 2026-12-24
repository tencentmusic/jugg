# Engineering: Compatibility and Standalone Runtime

> Last verified: 2026-12-24
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope and Entry Points

Covers Android Studio API isolation, Stub API verification, the IDE-free standalone runtime and Bundle lifecycle, cross-runtime locks, and IDE-free CI commands. Project-model facts belong in `04_engineering_project.md`; IDE task UI belongs in `04_engineering_ide.md`.

Entry points:
- Studio compat & session: `idea/.../deploy/run/AsDeployerCompat.kt`, `deploy_compat/interface/.../deploy/{api/DeployApiTypes.kt,run/IAsDeployerCompat.kt}`, `deploy_compat/v_*/.../deploy/run/`.
- Standalone & locks: `deploy_compat/standalone_deployer/`, `cmd_line/.../standalone/{JuggDaemon.kt,StandaloneProjectRegistry.kt,StandaloneProjectServices.kt,StandaloneRuntimeInstaller.kt}`, `cmd_line/standalone_bootstrap/.../StandaloneBootstrap.java`, `main/.../project/runtime/{TaskRunnerManager.kt,ExecutionLockManager.kt,JuggResourceManager.kt}`.
- IDE-free CI commands: `cmd_line/.../cmdline/{base/BuildGradleBaseCommand.kt,incremental/BuildIncrementalApkCommand.kt}`.

## 2. Android Studio Compatibility

- `[AsDeployerCompat]` Orders adapters newest → oldest (Stingray, Rabbit, Quail, Panda, Otter 2 FD, Narwhal FD, Narwhal, Meerkat, Iguana, Hedgehog, Giraffe, Chipmunk); picks exact match, highest for newer IDEs, or Chipmunk for older ones. Fallback retries only on `NoSuchMethodError`, `NoSuchFieldError`, `NoClassDefFoundError`, or `IncompatibleClassChangeError` (business errors propagate; total failure rethrows preferred error). `setAllowSelectDevice()` visits all adapters.
- `[IAsDeployerCompat.updateMinApi]` `JuggManager.initializeRuntime()` lowers minimum device API from 30 (Android 11) to 26 (Android 8) when compat deploy is enabled; device eligibility cannot be inferred from the Studio adapter alone.
- `[Quail startup reflection ban]` Quail removed root `com.android.tools.deployer.*`. Never reflect over every `IAsDeployerCompat` signature at startup—missing-type resolution breaks project open before fallback. Main IDE paths use Jugg-owned `IDevice`/APK/DEX/overlay/cache wrappers instead of old deployer types or `StudioFlags`. `IdeaDeviceAdbClient` owns `IDeviceAdb` transport outside compat; `IRuntimeDevice` identifies host runtime, `Apk.runtimeObject` is process-local.
- `[JuggInstallSession]` Creation binds the actual `IApplyChangesExecutor`. All later install, overlay, cache, swap, and debugger calls use that executor, and IDEA memory cache is keyed by executor identity. Disk `JuggDeploymentCacheStore` stores Jugg-owned paths/snapshots recreated by the bound executor; re-dispatching stateful calls through the preferred adapter mixes runtimes.
- `[Version-specific boundaries]`
  - Quail `AdbClient` requires application `AdbSession` (daemon, delta, full install); Quail 1 vs 4 skip-verification uses `AdbClient.getSkipVerificationOption()`, not `InstallOptions.Builder.setSkipVerification()`.
  - Rabbit changes `createAdbClient()` device param from `IDevice` to `DeviceHolder`.
  - Stingray Canary 1 & 2 share API build `263.7307.200`; from full build `263.7307.200.2631.16977666`, adapter resolves selected serial via application ADB session's connected-device tracker (≤ 5 s, IDE-classloader coroutines) and converts DEX changes to relocated `com.android.tools.deployer.DexClass`.
  - Meerkat–Quail use `DeployTargetContext`; any stopped/unresolved selected AVD returns no devices (no ADB-list fallback). Giraffe+ delegate Java debugger attach to Android Studio (`04_engineering_debug_attach.md`).
- `[SuggestRunConfiguration]` Identity and Gradle task path are distinct: reflect `GradleProjectPathKt.getGradleProjectPath(Module)` → Bumblebee `AndroidGradleUtil` → parse `module.name`. Identity separates composite builds while task paths keep literal segments like `:zxphone5.0`; never convert identity dots to colons.
- `[Marketplace Plugin Verifier]` Static bytecode references are checked **even inside `try/catch`**. Subscribe to Gradle Sync via reflected 3-arg `GradleSyncState.subscribe(...)` (class → interface migration) and keep `GradleSyncListenerWithRoot` out of published bytecode. Always inspect packaged bytecode when adapting moved API owners.
- `[Panda module paths]` Reflects `ExternalSystemApiUtil.getExternalProjectPath(Module)` (nonempty absolute) before Gradle DSL/content-root fallback because `GradleBuildModel.moduleRootDirectory` can misidentify source-set `main` or keep unresolved `settingsDir`.
- `[Quail/Rabbit pure KMP JVM modules]` Use confirmed `GRADLE` External System association + absolute path for minimal `IdeModuleInfo`; never guess SDK/Manifest/build dir, keep source-set names, and on read failure log debug and omit only that module.
- `[CopyEmbeddedDistributionPaths]` Reflects `IdeInfo.isAndroidStudio` at its dev-path assertion; failed reflection falls back to productCode `AI`, while an actual `false` stays `false`.

## 3. Supporting a New Android Studio Release and Stub API

### Supporting a new Android Studio release

1. Acquire the requested full build (or for a codename alone, latest official stable, else latest preview) from local installs, [official archive](https://developer.android.com/studio/archive), or [preview downloads](https://developer.android.com/studio/preview) for host arch; verify checksums (browser if CLI download fails). On macOS, mount DMG read-only, copy via `ditto` to a separate dir, then detach. Record release, channel, arch, source, API build, and full build.
2. Reproduce or diff failing members/owners with `javap` vs the prior build. Check the existing adapter first; if a new module is needed, register it in Gradle and `AsDeployerCompat`. Use a separate checkout for real JARs (`switch_api.sh real` is global) or a temporary Gradle config feeding the target module's distribution JARs + JBR compiler while keeping target bytecode and Stubs for older adapters.
3. Generate Stub from the real-API artifact, clean-build in Stub mode, run targeted tests, and package the plugin ZIP. Verify the ZIP bundles the adapter and record which modules used real inputs in Stub comparison.
4. Launch the target IDE with bundled JBR and isolated config/system/plugins/log dirs (replace entire test plugin dir from ZIP). Sync a small Android project, select emulator, verify load/adapter, run full build/install/launch, edit a visible method, verify incremental compile/deploy/app change, and keep both logs. Test the nearest supported build and both sides of any full-build threshold; note ABI-only checks and unverified runtime cases.

### Stub API acceptance

- `[Stub generation]` Compat modules build against `deploy_compat/stub_api/v_*/stubapi.jar`; `switch_api.sh real <jar-dir>` toggles real JARs via ignored `deploy_compat/local.properties`. Generator keeps binary signatures, Kotlin metadata, annotations, and inline constants without method bodies. Rabbit inputs require ASM Java 25 class-file support, while **emitted Stubs must stay Java 17**.
- `[verify_stub_api.sh]` Final acceptance runs `./deploy_compat/verify_stub_api.sh <real-api-jugg-repo>` from a Stub checkout against a separate real-JAR checkout. Review source diffs, then require `MATCH` for every compat module's clean-built class entries and normalized Android/IntelliJ bytecode references (including invocation opcodes). Compile success or stale JAR diffs do not suffice. Reports write to `build/stub-api-verify/`.

## 4. Standalone Runtime and Shared Resources

- `[standalone_deployer]` Pins Quail 1 protocol (`schema 1`, hash `c52d6b25`) compiled for Java 11 over ddmlib directly (not adblib). Host-neutral `DexClass` preserves D8 field-reinitialization state. Class-only optimistic swap avoids Activity restart; resource full swap refreshes `AssetManager/Resources` live with one Activity restart.
- `[JuggResourceManager]` Stages four-ABI installers + metadata atomically under `~/.jugg/resources/deployer/quail` under Global Resource Lock without runtime hash checks (Java/installer mismatches surface at daemon startup; breaking protocol changes need a new migration boundary). AAPT2 uses its own versioned path under `resources/`.
- `[StandaloneBundleInstallService]` `:cmd_line:standaloneBundle` is SHA-256 content-addressed (Java 11); IDEA's delta bundle omits JARs matching `jugg/lib`. `resolveBundle()` locates it via `(JuggHotUpdateBootstrap::class.java.classLoader as? PluginAwareClassLoader)?.pluginDescriptor` (never `PluginManagerCore.getPlugin` or old plugin IDs). Installer validates JDK 11+/Python 3.7+/hashes, publishes immutable files before atomic manifest switch, then stops old daemons.
- `[IDE JAVA_HOME propagation]` Probe `ModuleLayer.boot()` for `jdk.compiler` (not `ToolProvider.getSystemJavaCompiler()` alone): AS `PathClassLoader` bypasses `AppClassLoader` and hides `jdk.compiler` from `ToolProvider`.
- `[StandaloneBootstrap & managedBy]` `StandaloneBootstrap` compiles shared `JuggGlobalPathManager` for `.juggdir` before JAR load and retains active manifest on startup failure. IDEA refreshes installed standalone runtimes regardless of `managedBy` on startup/hot updates only when declared tooling is missing or the embedded bundle is strictly newer by version + `releaseBuildId` (never downgrades).
- `[Standalone env & ddmlib]` CLI resolves `JAVA_HOME/bin/java` → PATH `java`; SDK resolves `ANDROID_HOME`/`ANDROID_SDK_ROOT`/`sdk.dir`. `StandaloneDeviceManager` uses `initIfNeeded(false)` (so `deployArch` falls back to `dumpsys package` `primaryCpuAbi`) and closes via `AndroidDebugBridge.terminate()`—**never** `disconnectBridge()` (runs global `adb kill-server`).
- `[POSIX FD & WatchService]` Launcher raises POSIX soft FD limit toward `65536`; `WatchServiceFileChangeMonitor.registerNativeRecursive` retries bare `FILE_TREE` if sensitivity modifier throws `UnsupportedOperationException`, and `refreshChangedFiles()` calls `flushPendingChanges()` past 200 ms debounce.
- `[StandaloneProjectRegistry]` Starts with zero projects for global `version`/`list-projects`/`settings`. Projects register lazily on valid calls (canonical path dedup; `assembler.create()` runs outside `lifecycleLock` via per-key `CompletableFuture`; partial failure cleans loggers/scopes/watchers in reverse; failure → `PROJECT_NOT_INITIALIZED`).
- `[JuggDaemon startup log]` Redirects stdout/err to 50 MiB×2 rotating `standalone_startup.%g.log` (`manageLatestLinks=false`) so ADB storms never hijack `compile_latest.log`.
- `[Compat dispatcher & compileSdk DSL]` `AsDeployerCompatDispatcher` retries fallback adapters only when a `LinkageError` escapes—adapters like `ChipmunkAsDeployerCompat` must not swallow `Throwable` into null, and `getIdeModuleInfo` runs inside `ReadAction.compute`. For AGP 8+/Gradle 9 `compileSdk { ... }` (`CompileSdkBlockDslElement`), `PandaAsDeployerFeatureCompat` tries `toCompileSdkConfig()` first while `GradleVariableHelper` swallows `ClassCastException`.
- `[3-layer lock order]` Writes strictly obey: **logical task owner (`RuntimeTaskCoordinator`) → Project Runtime Lock (file lease, ref-counted within same runtime) → Global Resource Lock (synchronous leaf)**. Never acquire a project lock, wait on network/process/future, or invoke business code under Global Lock.
- `[Status, ownership switch & idle]` `status` probes non-blocking and returns a read-only snapshot if busy; runtime ownership change reloads Compile Context, history, APK/Git, and caches on next write. Default 4 h idle exit measures external MCP activity and defers on active jobs/writes/downloads.
- `[Windows tool setup]` Distinguish missing tools from start/probe/conversion errors with controlled paths/reasons/exit codes; suggest PATH changes only for confirmed missing tools (rsync/Cygwin retries in `05_utilities.md`).

## 5. IDE-Free CI Commands

- `[CmdLine / base_api isolation]` `CmdLine` uses `CmdPlatformApi` (never `IdeaPlatformApi`); `platform_compat/base_api` supplies minimal IntelliJ/log4j APIs with zero `com.android.*` dependencies.
- `[buildGradleBase / buildIncrementalApk]` `buildGradleBase` clears baseline, runs full Gradle build, and saves project/APK/classpath/history/DB/source-index state. `buildIncrementalApk` uses only caller-supplied `changedFiles` (never infers VCS diff): empty exports baseline APKs without dirtying; nonempty inputs must exist inside modeled modules (no build files).
- `[CI .dirty & skipSign]` `buildIncrementalApk` marks the baseline `.dirty` before compile (copy baseline for parallel runs). `skipSign=true` skips signing checks/signing/verify while still aligning and atomically replacing the APK—CI must sign and verify before distribution.
- `[CiProjectInfo / getChangedFiles]` `CiProjectInfo` restores included-build snapshots relative to manifest (duplicate roots keep primary backup; conflicting roots for same module fail). `getChangedFiles` reads baseline metadata without APK/ConstRef init, emitting per-repo full-build→HEAD ranges (`gitRoot` per file; unknown → type `Unknown`; missing external baseline commit fails).
- `[findNearestBaseCommit & CI ownership]` `findNearestBaseCommit` follows first parents. CI owns checkout, clean-tree policy, artifact storage, incremental eligibility, and Gradle fallback on failure (reference sample: `cmd_line/src/demo/jugg_ci/build.py`; see `03_deploy_const_ref.md#ci-baseline-index`).

## 6. Diagnostic Start Points

| Observation | Inspect first |
|---|---|
| Android Studio linkage error | `AsDeployerCompat` selected adapter, compat fallback logs, `deploy_compat/v_*` call site. |
| Compiles with Stub, fails in IDE | `verify_stub_api.sh` result and packaged bytecode owner/opcode references. |
| Standalone install/bootstrap fails | `standalone_load_manifest.json`, JAR order, SHA-256/JDK, `standalone_startup.log`, Quail hash. |
| MCP returns `PROJECT_NOT_INITIALIZED` | Request validation and `StandaloneProjectRegistry.initialize()` failure. |
| Status looks stale during build | Lock owner sidecar, busy read-only response, runtime-ownership recovery log. |
| CI incremental reports `.dirty` | Baseline copy was consumed; rerun from untouched `buildGradleBase` output. |

## 7. Related Documents

- `04_engineering_project.md`, `04_engineering_ide.md` — project snapshots and IDE host lifecycle.
- `05_utilities.md` — global root, locks, settings effects, and remote/Windows transport.
- `08_mcp_design.md`, `03_deploy_core.md`, `03_runtime_jvmti.md` — MCP and deployment runtime.
