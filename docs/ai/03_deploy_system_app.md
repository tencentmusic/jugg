# System-App Deployment and App Sandbox Access

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope

Separates initial `/system` placement, custom APK install/sign scripts during a Jugg Run, and incremental deployment to apps whose sandbox rejects Android Studio `run-as`. Jugg has no built-in system-partition installer or priv-app allowlist writer. Ordinary install/overlay mechanics are in `03_deploy_core.md`; startup agent and rootless import ordering are in `03_runtime_jvmti.md`.

Entry points (full paths in `98_code_map.md`):
- Install & sign scripts: `JuggDeployer.install()`, `CustomApkInstallScriptRunner`, `CustomApkSignScriptRunner`, `ApkFileModifier.insertAndResign()`.
- Direct & rootless sandbox: `AppSandboxExecutor`, `DirectAppSandboxDeployTransport`, `RootlessCompatDeployStaging` / `RootlessCompatImportConfirmer`, `RootlessCompatDeployImporter`.

## 2. Package Identity and Initial Placement Prerequisites

| Placement | Expected identity | Privileged permission condition |
|---|---|---|
| `/system/app/<name>/<name>.apk` | `FLAG_SYSTEM`; no `PRIVILEGED` private flag | Signature permission still requires declaring platform certificate. |
| `/system/priv-app/<name>/<name>.apk` | `FLAG_SYSTEM` and `PRIVILEGED` | `signature\|privileged` permission can use matching `/system/etc/permissions/privapp-permissions-*.xml`. |
| `/system/app` + `sharedUserId="android.uid.system"` | UID 1000 only if cert matches platform shared user | Matching platform cert can grant signature permissions without priv-app placement. |

- **`dumpsys package <pkg>`**: Authoritative source for `codePath`, `flags`, `privateFlags`, permission grants, and UID. `FLAG_SYSTEM` proves system-partition identity, not privileged permission; a `sharedUserId` certificate mismatch can block package scanning completely.
- **`UPDATED_SYSTEM_APP`**: Same-signature `pm install -r` keeps the `/system` baseline plus an active `/data/app` update layer (`effective codePath` shifts to `/data/app` while `FLAG_SYSTEM` remains). Check flags before assuming third-party conversion. `adb uninstall` removes only the `/data` update layer; replacing the `/system` baseline requires removing the update layer, replacing the system APK, and rebooting/rescanning.
- **Initial placement prerequisites**: Requires writable-system boot, `adb root`, `disable-verity` (reboot first if requested), remount, APK push, allowlist XML, SELinux restore, and reboot before judging PackageManager (a remount error proves a missing mount prerequisite, not a Jugg compile failure).
  - Google APIs and AOSP `default` emulator platform certs differ (subject match is insufficient). When Java 17 `jarsigner` rejects AOSP platform test keys, sign with Android SDK `apksigner` (`platform.pk8` + `platform.x509.pem`). `testOnly` debug APKs may scan without launching from launcher; hidden API stubs / `framework.jar` affect compilation only.

## 3. Custom Install and Signing Script Contracts

```text
Initial /system placement (external or project install script) -> reboot/rescan
  -> Jugg install/reinstall: custom install script (ordinary apps) OR AS default installer
     -> verify package presence & device APK checksum -> clear old .overlay/.jugg_native_stage -> cache
  -> incremental classes/res/assets -> overlay transport
  -> Manifest / non-hot-update native / EMBEDDED -> ApkFileModifier.insertAndResign()
     (custom sign script OR local keystore) -> apksigner verify -> atomic replace -> install
```

- **Default installer boundary**: Never pushes into `/system`. Updating an existing system app requires a matching signature; `INSTALL_FAILED_UPDATE_INCOMPATIBLE` proves signature mismatch, not an unwritable `/system` partition.
- **`CustomApkInstallScriptRunner` (IDEA Host, ordinary apps only; androidTest uses default installer)**:
  - Executes locally at project root (even after remote compile), once per selected APK/device; all commands for an `applicationId` finish before shared checksum/cache verification. User scripts own split-install sessions, remount, allowlist, and reboot (must wait until ADB and PackageManager are ready).
  - Shell & env: Bash on macOS/Linux (does not load shell startup files) or `cmd.exe` on Windows; inherits configured JDK/SDK/IDE env with SDK `platform-tools` prepended to `PATH`; injects **no** APK/serial/applicationId env vars.
  - Arguments: On macOS/Linux, a complete literal `$1` or `$2` (`$10` is not `$1`; no quote/escape/comment parsing; legacy nested `bash -c` relying on auto-suffix is incompatible) passes positional `$1` (abs APK path) and `$2` (device serial) with no suffix; otherwise appends both safely escaped. Windows always appends and rejects values containing `%` or `!`.
  - Verification & failure: Must exist on device with matching APK checksum; nonzero exit, cancellation, ADB loss, missing package, or checksum mismatch fails immediately with **no** retry or Gradle fallback (subsequent deploy retries/reinstalls after a verified install may rerun the script). Unavailable sandbox skips only extra overlay cleanup.
- **`CustomApkSignScriptRunner` / `ApkFileModifier.insertAndResign()`**:
  - Recognizes only complete literal `$1` on macOS/Linux (not `$2`/`$10`), otherwise appends aligned temp APK path; Windows always appends. Script must overwrite the temp APK in place.
  - Mandatory `apksigner verify` gates atomic replacement of the original APK. Script failure **never** falls back to local keystore; custom signing requires no valid local `SigningConfig`.
  - Scope: Covers local incremental APK rewrites (Manifest/native updates, `EMBEDDED` APK, and shared IDEA/CLI `export-apk` via `IncrementalApkExporter`). Does **not** sign full Gradle builds or IDE-free CI (`BuildIncrementalApkCommand`); multi-device runs may invoke signing repeatedly (recovery installs an already-signed APK).
- **UI & log hygiene**: Script bodies are redacted from safe logs; output and cancellation use the Run interaction channel. Install/sign switches retain a native `ContextHelpLabel` question-mark button even when disabled (expanding only input on enable) with default theme styling and explicit authored line breaks (no global `HelpTooltip.maxWidth` mutation).

## 4. Incremental Sandbox Access and Rootless Compat Import

```text
AppSandboxExecutor probe (rollback-safe run-as + UID 10000..19999 + code_cache SELinux match)
  -> compatible: Android Studio official Apply Changes transport
  -> incompatible + shell/root adbd/su reaches dataDir (with owner & SELinux repair):
     DirectAppSandboxDeployTransport (live new DEX / JVMTI redefine / Android 11+ host res; restart on error)
  -> incompatible + no sandbox privilege:
     RootlessCompatDeployStaging -> external files -> app startup RootlessCompatDeployImporter
     -> Host confirms __JUGG_ROOTLESS_IMPORT__ OK <requestId> -> commit cache/history/files
```

- `AppSandboxExecutor`: Package flags, UID alone, or a single `run-as` error string cannot replace the live rollback-safe capability probe. Resolved sandbox mode stays fixed for the run; Direct transport takes over *after* installation and never makes an app a system app. Manifest edits still use APK rewrite/sign/install; native libs use SO hot update on API >= 26 when enabled, else APK rewrite (`03_deploy_core.md`).
- `RootlessCompatDeployStaging` / `RootlessCompatDeployImporter`:
  - Applies only to compat payloads when ordinary shell, root `adbd`, and noninteractive `su` cannot enter the sandbox. Non-compat payloads trigger one compat redeploy (`DeployStateRecover` ignores that signal on empty recovery dry payloads); empty compat payloads cannot be staged.
  - Stages `payload.zip`, metadata, and `ready` marker last under `/sdcard/Android/data/<package>/files/jugg/rootless-compat/<requestId>/` (readable via external-files access even when SELinux blocks `/data/local/tmp`).
  - Importer requires an already-injected Jugg compat runtime; validates package, request, digest, and expected overlay ID, then writes the new private overlay ID last (reobserving that request's committed `nextOverlayId` is idempotent success; another ID is state mismatch).
  - `JuggDeployOrchestrator` waits up to 30s for `__JUGG_ROOTLESS_IMPORT__ OK <requestId>`. Restart, `am start` exit 0, missing log, timeout, or `FAILED` **never** commit Host cache/history. This branch neither prepares nor attaches a JVMTI agent.

## 5. Diagnostic Boundaries

| Observation | What it proves | What it does not prove | Next discriminating evidence |
|---|---|---|---|
| Default install succeeds | Package installer accepted APK. | Initial `/system` placement. | `dumpsys package`: baseline `codePath`, `SYSTEM`, `PRIVILEGED`. |
| Custom script succeeds | Package exists and installed checksum matches input. | System/privileged identity. | `dumpsys package` identity and permission grants. |
| `FLAG_SYSTEM`, permission denied | System identity. | Priv-app status or allowlist match. | `privateFlags`, allowlist XML, PackageManager logs, cert. |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | Existing package and update have incompatible signatures. | Incremental compiler failure. | Compare installed vs output certificate digests. |
| `/data/app` `codePath` after update | Active data update layer. | Loss of system identity. | `UPDATED_SYSTEM_APP`, `SYSTEM`, `PRIVILEGED` flags. |
| Direct sandbox unavailable | Host cannot perform required private write. | Initial placement failure. | Sandbox probes, package identity, rootless import result. |

Before concluding Jugg cannot update a system app, distinguish first placement from same-signature update; before concluding an app is privileged, verify `privateFlags` and actual grant.

## 6. Related Documents

- Install, overlays, SELinux/MCS & Direct bounds: `03_deploy_core.md`
- Startup agent & rootless import ordering: `03_runtime_jvmti.md`
- Run-level state commit: `03_deploy_complete.md`
