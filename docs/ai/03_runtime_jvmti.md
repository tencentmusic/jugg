# Runtime Agent and JVMTI Coordination

> Last verified: 2026-12-25
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope

Boundaries among Apply Changes, Jugg startup/dynamic JVMTI agents, compat runtime, native SO path injection, shared-library preservation, and Host state.

Entry points (`98_code_map.md`): `JuggDeployOrchestrator`, `JuggJvmtiAgentManager`, `AppAbiResolver`, `DirectHotReloadWriter`, `jvmti_agent/src/main/cpp/` (`native-lib.cpp`, `class_redefiner.cc`, `probe_manager.cc`, `instrumenter.cc`), `InstrumentationHooks`, `JvmtiProbeBridge`, `BreakpointProbeManager`, `BootstrapApplication`, `HotfixLoader`, `NativeLibraryPathInstaller`.

## 2. Agent and Availability State

- `/data/local/tmp/jugg/{AGENT_VERSION}`: global bundle; 4-file existence check per version, **not** byte digest.
- `code_cache/startup_agents`: startup `.so` files; Direct sandbox also copies app-readable `jugg-instruments.jar` (`run-as` uses global JAR).
- `.jugg_jvmti_available` vs `.jugg_jvmti_not_available`: available written after JVMTI/JNI acquisition **before** hooks (hook success not implied); not-available **wins** on conflict; absent flag = unknown.
- Compat policy: `JuggSettings.finalIsEnableCompatibleDeploymentMode` defaults `true`. Persisted compat device records differ from automatic pre-Android-11, ASUS (`ro.product.manufacturer`), and nonempty HarmonyOS (`hw_sc.build.platform.version`) selection (no manual Force record written).

## 3. Startup Push, ABI Resolution, and Dynamic Attach

- **Push & retry**: `JuggDeployOrchestrator` runs async `isNeedPushAgentAfterDeploy()` -> `JuggDeployTask` deploys first -> incremental calls `pushAgentToApps()` **after** deploy (first Apply Changes wipes `startup_agents`) -> restart loads agent -> Host polls `isHasJvmtiCompatIssue()` if pushed+restarted (unavailable records compat & retries; failed deploy may ask `DeployRetryHandler` for one compat retry).
  - Install skips push; Apply Changes needs Jugg + non-Jugg AS `.so` (`AsStartupAgentPusher` works without running process); Direct app sandbox prepares the agent itself.
- **Polling trap**: Polls every 100 ms up to 3s sleep (excluding ADB time) on the **actually launched package only** (`instrumentationTargetPackage` for androidTest; skips delayed/unknown targets and unrelated APKs). Timeout returns `false` ("no compat issue") and logs available—**not** native proof; verify restart, `code_cache`, and native logs (clear stale `code_cache` on conflict).
- **`AppAbiResolver` / `AppAbiCache`**: Resolves once per deploy: running process -> cache (serial, package, sorted APK path/size/mtime; failed query uncached) -> Manifest `use32bitAbi` -> unique ARM bitness across base/split APKs (mixed/no-ARM unknown) -> installed `primaryCpuAbi` (`dumpsys` only if local evidence indecisive) -> device primary ABI -> 64-bit default. Reused by Direct sandbox post-stop.
  - **ABI limit**: Only ARM 32/64-bit agents are packaged (**no x86/x86_64**; 32-bit uses `_alt.so`). Changed app ABI with same-version startup copy can require reinstall; Host must not drop normal SO artifacts for one process ABI.
- **`ComposeResourceRestartHelper`**: First ordinary full-res deploy with `assets/composeResources/**` on Android 15+/older AS agent waits briefly for both transform-cache entries then restarts twice (Direct/compat skip; timeout still restarts).
- **`Agent_OnAttach` split**: Absolute `dataDir` -> startup (writes flag, capabilities, bootstrap `jugg-instruments.jar`, hooks; missing optional class or single retransform warns without blocking others). `jugg_hot_reload:<requestDir>` -> dynamic attach (no flag rewrite or hook reinstall).
- **Breakpoint probe lazy attach (`jugg_probe_init`)**: `probe_manager.cc` requests only 4 capabilities (`can_generate_breakpoint_events`, `can_get_line_numbers`, `can_get_source_file_name`, `can_access_local_variables`), resolves `JvmtiProbeBridge` via shared `GetApplicationClassLoader` (App ClassLoader only; no `jugg-instruments.jar`), keeps its `jvmtiEnv*`, and disables `BREAKPOINT`/`CLASS_PREPARE` when empty. Host stages `.so` in `code_cache/jugg_probe/` (never `startup_agents/`; ARM only).
- **`DirectHotReloadWriter` dynamic attach**: Overlay commits first -> writes request-scoped DEX + result path -> `am attach-agent`:
  - `NEW` classes append as in-memory Dex to App ClassLoader; `MODIFIED` loaded classes pass `IsModifiableClass` + batched `RedefineClasses` (unloaded -> `CLASS_NOT_FOUND`, legacy `MISSING`).
  - Optional Android 11+ resource refresh precedes main-thread Activity recreation (`ActivityThread.mActivities`, window-root fallback; never reenters AS fullSwap/overlaySwap).
  - Terminal result decides live success vs restart (`UNMODIFIABLE`, timeout, refresh/recreation error -> restart on committed overlay). Empty/resource-only requests still require a terminal result.
- **Rootless compat startup**: `BootstrapApplication.attachBaseContext()` -> `HotfixLoader.init()` -> `RootlessCompatDeployImporter.importPending()` -> `isNeedEnableHotfix()` -> overlay install (private lock; validates package/protocol/request/digest/expected overlay ID/safe ZIP; commits new overlay ID last). Only `__JUGG_ROOTLESS_IMPORT__ OK <requestId>` commits Host cache (`03_deploy_system_app.md`).

## 4. Resource, Shared-Library, and Native Library Runtime

- **Compat transform bypass**: `.jugg_compat_deploy_enable` under `code_cache/.overlay/*/` skips all startup framework transforms (Java compat guards stay for old caches). No `ClassLoader#getResource()` hook installs, so compat APK-root classpath resources need full build/install.
- **`ApplyChangesOverlayPolicy`**: Tracks host base/split APK paths and strips host overlay from non-host `AssetManager` (e.g., WebView; skipped in compat). WebView `Already registered a list of actions in this process` -> inspect `resDir` & host-path classification first (pre-host-path `/data/app` test is weaker).
- **`ResourceOverlays`**: `.jugg_direct_resource_overlay` enables directory `ResourcesLoader` on host `Resources` only (Android 11+ live refresh; older/compat `resource.ap_` restart). `ResourcesLoader` error requests restart.
- **`FlutterAssetRefresh`**: Android 11+ non-compat only when app ClassLoader resolves `FlutterEngine`. `handleCreatePackageContextExit()` augments host-APK contexts only (leaves WebView/SDK intact); `createAssetManager*Exit()` schedules main-thread batch across `FlutterEngine.idToEngine` (incl. uncached): running Dart -> `FlutterJNI.updateJavaAssetManager()`, pre-Dart -> replace `DartExecutor.assetManager`.
  - Raw assets append last as native directory `ApkAssets` (`ResourcesProvider.loadFromDirectory(..., null)`, weak dedup; Java `AssetsProvider` can abort native workers without `JNIEnv`). Reflection uses app Context ClassLoader; precondition skip is silent; confirmed errors aggregate into one warn+Toast. Loaded data, Dart `rootBundle` caches, and `executeDartCallback()` (`DartCallback.androidAssetManager`) are outside this path.
- **Legacy Compose APK-root (`ClassLoader#getResource`)**: Host App ClassLoader + children check `code_cache/.overlay/base.apk/<name>` then confirmed ZIP entry in `resource.ap_` before original lookup (miss/error falls through). `hook in` proves entry only; `overlay hit` does not rule out `JarURLConnection`/caller cache (restart is reliable boundary).
- **`RuntimeSharedLibraries` (OPPO Android 16 WebView/Trichrome ICU fix)**: Tracks Android 11+ positive-cookie `addAssetPathAsSharedLibrary` calls on `AssetManager` containing host `ApplicationInfo.sourceDir` in first-add order (global APK/RRO membership != host ownership).
  - Before host `createAssetManager*` returns post-`ResourcesLoader`, restores only missing registered paths via original API (framework owns order; never reapply loaders; warn & continue on error; no guarantee of overlay-first same-path asset precedence).
  - Agent `1.0.88` dropped `ResourceDiagnostics`, ICU ZIP scans, and 7 diagnostic hooks; keeps only shared-library register/restore (debug log gated by `/data/local/tmp/jugg/log_debug` pre-startup; failures always warn; `1.0.87` snapshots not expected).
- **`NativeLibraryPathInstaller.install(base)`**: Runs in `BootstrapApplication` and `InstrumentationHooks` before business `loadLibrary` (independent of `HotfixLoader`). API >= 26 scans committed `.overlay/<apkName>/lib/<abi>` (`lib*.so` + overlay `id`) in base/split + process-ABI order, prepending `DexPathList.nativeLibraryDirectories`/`nativeLibraryPathElements`.
  - Legacy enabled dirs are lower priority; repeated calls strip prior injections; reflection error writes `.jugg_native_inject_failed`. Redirects App ClassLoader `findLibrary`/`System.loadLibrary` only—**not** absolute `System.load`, `dlopen`/`android_dlopen_ext`, or ELF `DT_NEEDED`; already-loaded SOs require restart.

## 5. Compat Runtime, Bundle Packaging, and Version Contract

- **`BootstrapApplication` / `BootstrapAppComponentFactory`**: Creates original `Application` from metadata before Providers start, exposes via `getApplicationContext()`, replaces Framework refs in `onCreate()` (API 29+ delegates `instantiateClassLoader()` pre-App). Post-substitution Activity lifecycle callbacks register on original `Application`; missing `LoadedApk#mApplication` replacement stops callbacks silently. Provider `getContext()` stays bootstrap Context.
- **`HotfixLoader` & `.need_fix_dex_path_list`**: Short-circuits API < 26; never permanently cache compat flag pre-init; resource-only compat skips App ClassLoader replacement (`DexPatchLoader` has no DEX); `AndroidNClassLoader` merges base+split only when split isolation is confidently disabled. `jugg_agent_setup.sh` never creates `.need_fix_dex_path_list` from HarmonyOS version (existing file may be `DexPathListFixer` self-detection).
- **Mandatory `agentVersion` bump & setup script**: Any native, Java runtime, setup-script, or bundle-input edit under `jvmti_agent/` **must** bump root `build.gradle` `agentVersion` in the same commit (`isAgentBundlePushed()` checks 4 filenames only). `setupAgent()` executes `code_cache/jugg_agent_setup.sh` directly (not via `sh <file>`), so it must keep `#!/system/bin/sh` (Android lacks `/bin/sh`) and LF endings.
- **ARM-only emulator trap (`JuggJvmtiAgentManagerHelper`)**: `jvmti_agent` bundles only `arm64-v8a`/`armeabi-v7a`; on `x86`/`x86_64` emulators no agent loads, `isJvmtiAvailable()` stays `null` yet times out logging available, and `ClassLoader#getResource`/runtime hooks silently never run.
- **Packaging & ABI**: ViewHierarchy/Dragonfly belong **only** in APK `jugg-runtime.jar` (never bootstrap `jugg-instruments.jar`), initialized via Context App ClassLoader (`buildAgentBundle.gradle` guards DEX defs).
  - `preprocess.sh` pins SHA Kotlin stdlib 2.0.0 in private namespace and normalizes dex2jar Java 8 classes missing `StackMapTable` after replacing old Kotlin & removing `dexlib2`. Host Compose ABI keeps `Function3` on `mapTree$default` and callback factory via source-only jarjar rules (`DragonflyRuntimeAbiTest`). Install newly Gradle-built APK after runtime updates.
- **AGP 7.3.1 / D8 3.3 pitfall**: Capturing anonymous classes in `jugg-runtime.jar` can emit unnamed synthetic constructor params breaking D8 3.3 desugaring; use Java lambdas and verify JAR with Build Tools 33.0.1 D8. JDK 21 vs 17 `:jvmti_agent:buildInstrumentJar`: `06_testing.md`.
- **Android 17 DEX v41 container (`reader.cc` / `writer.cc`)**: Boot-classpath multi-DEX containers use DEX v41 (`0x78` header) with container-relative offsets; `reader.cc` must adjust `image_ -= ContainerOff(); size_ = ContainerSize()`, and `writer.cc` must emit zeroed `data_{size,off}` + `SetContainer(0, file_size)` or Android 17+ startup retransform crashes.
- **`DexPatchLoader.installEmbeddedClassesOnly()` canonical path ordering**: Must insert embedded DEX **after** the last overlay DEX in `dexElements` using `File.getCanonicalPath()` (bridging `/data/data` vs `/data/user/0` symlinks); using `getAbsolutePath()` misses `overlayFilesDir` (`lastOverlayIndex = -1`) and prepends stale embedded DEX ahead of newer overlays.

## 6. Investigation Entry Points

| Symptom | First evidence and boundary |
|---|---|
| New plugin runs old agent | `agentVersion`, global dir, startup copy, loaded `jugg-instruments.jar` (dir != new bytes). |
| No agent / wrong bitness | `JuggJvmtiAgentManager`, `AppAbiResolver`/cache, `primaryCpuAbi`, startup `.so` name (install skips push). |
| JVMTI unavailable / inconclusive | Both flags, restart, `Agent_OnAttach` (available = acquisition only; timeout != native proof). |
| WebView / Activity res crash | Host vs non-host `resDir`, compat flag, `RuntimeSharedLibraries` restore, `resource.ap_` (hook != repair). |
| Lifecycle callbacks stop | `replaceApplication: no LoadedApk#mApplication replaced`, `Activity#getApplication()` identity. |
| Flutter / Compose APK-root old | Flutter: skip vs Engine error vs pre-Dart vs `rootBundle` cache. Compose: retransform, `hook in`/`overlay hit`, restart. |

Refute wrapper logs with raw flags, DEX/resource state, or native exceptions; scope conclusions to device, process, agent version, and deploy mode.

## 7. Related

Core transport & SO: `03_deploy_core.md` | System app & rootless: `03_deploy_system_app.md` | Run commit: `03_deploy_complete.md` | ViewHierarchy: `08_mcp_layout_verify_design.md`
