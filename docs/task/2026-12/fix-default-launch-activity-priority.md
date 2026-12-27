# Respect `intent-filter` Priority and `<activity-alias>` Name When Launching Default Activity

**Purpose**: Fix app launch silently failing after install or hot-fix restart (console reports `App launched.` / `App restarted.` while nothing launches on the device) when an APK contains lower-priority launcher `<activity-alias>` entries or unexported target activities.
**Decision**: Decode `INT_DEC`/`INT_HEX` attributes in `BinaryXmlParser`, parse `<intent-filter android:priority>` in `NodeActivity`/`IntentFilter`, filter startable exported launchers and select by highest priority using `qualifiedName` in `DefaultApkActivityLocator`, and warn on `am start` failures in `AdbCmdHelper`.
**Impact**: Default launch activity resolution matches Android `PackageManager` priority semantics and launches `<activity-alias>` via its exported alias component name instead of an unexported `targetActivity`, while surfacing `am start` errors via `logger.warn`.

## Trigger Conditions

Either of the following manifest setups triggers the failure when Jugg launches or restarts the app via `AdbCmdHelper.startDefaultApp`:
1. The APK declares multiple `MAIN` + `LAUNCHER` entries where an auxiliary debug `<activity-alias>` (e.g. `android:priority="-1000"`) appears earlier in the merged `AndroidManifest.xml` than the real main launcher activity (`priority=0`).
2. A launcher `<activity-alias android:exported="true">` points to a `<activity android:exported="false">` target activity (a common pattern for debug-only launcher entries).

## Root Cause

1. `BinaryXmlParser.createXmlNode()` only decoded `INT_BOOLEAN` from `typedValue()` and read `attribute.rawValue()` for all other types. For compiled binary XML integer attributes (`INT_DEC`/`INT_HEX`, such as `android:priority="-1000"`), `rawValue()` is empty so the priority value was dropped.
2. `NodeActivity.parseIntentFilter()` did not read `priority`, and `DefaultApkActivityLocator.computeDefaultActivity()` did not filter `exported == false` or sort by `intent-filter` priority, picking the first launcher node in manifest order.
3. `DefaultApkActivityLocator.computeDefaultActivity()` returned `realActivityQname` (`targetActivity`) instead of `qualifiedName` (the alias name). Running `adb shell am start -S -n <pkg>/<targetActivity>` against an `exported="false"` activity fails in AMS with `SecurityException: Permission Denial`.
4. `AdbCmdHelper.startApp()` ignored the `am start` command output, so `JuggRunningTask` still printed `App launched.` / `App restarted.` despite the launch failure.

## Changes

- `main/.../apk/manifest/BinaryXmlParser.java`: Decode `INT_DEC` and `INT_HEX` attribute values via `Integer.toString(typeValue.data())`.
- `main/.../apk/manifest/IntentFilter.java` & `NodeActivity.java`: Store and parse integer `priority` (default `0`) on `<intent-filter>`.
- `main/.../apk/DefaultApkActivityLocator.kt`: Filter startable (`isEnabled && exported == true && !qualifiedName.isNullOrEmpty()`) launcher nodes, rank by highest matching `MAIN + LAUNCHER/LEANBACK_LAUNCHER` filter priority (preserving `CATEGORY_DEFAULT` tie-breaking), and return `qualifiedName`.
- `main/.../deploy/AdbCmdHelper.kt`: Inspect `am start` output for `Error:` / `Error type` / `SecurityException` / `Exception occurred` and log via `logger.warn`.
- `main/.../apk/DefaultApkActivityLocatorTest.kt`: Add L1 tests for priority precedence, `<activity-alias>` `qualifiedName`, and `exported="false"` filtering.

## Verification

- `./gradlew :main:test --tests "com.sickworm.intellij.jugg.apk.DefaultApkActivityLocatorTest" --tests "com.sickworm.intellij.jugg.deploy.AdbCmdHelperTest" :idea:compileKotlin --rerun-tasks` (JDK 17, BUILD SUCCESSFUL)
- `git diff --check` (clean)
