# Preserve explicit `-PpluginVersion` in standalone bundle and runtime metadata

## Goal

Ensure an explicit `-PpluginVersion=...` Gradle property (used by Canary and Dev release workflows) propagates consistently to `rootProject.pluginVersion`, the standalone runtime `META-INF/JUGG_PLUGIN_INFO.MF`, the standalone bundle archive and `standalone_bundle_manifest.json` (`targetVersion` and `releaseChannel`), and the embedded standalone bundle packaged inside the IDEA plugin ZIP.

## Scope

- `build.gradle`: honor an explicit non-blank `pluginVersion` Gradle property before falling back to the Git-branch version string.
- `cmd_line/cmdline-distribution.gradle`: derive `releaseChannel` from the resolved version (`SNAPSHOT` -> `snapshot`, `-canary` -> `canary`, `-dev` -> `dev`, otherwise `stable`).
- `idea/build.gradle`: read `version` from `rootProject.pluginVersion` as a single source of truth, and verify in `verifyEmbeddedStandaloneBundle` that the embedded bundle filename, `manifest.targetVersion`, and `manifest.releaseChannel` match the IDEA plugin version.
- `cmd_line/build.gradle` and `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/CmdLineDistributionArchitectureTest.kt`: forward explicit `-PpluginVersion` into `:cmd_line:test` and assert bundle filename, manifest `targetVersion` / `releaseChannel`, and packaged runtime `META-INF/JUGG_PLUGIN_INFO.MF` consistency.

## Root Cause & Approach

In Gradle 7.3.3, `-PpluginVersion=...` sets the `pluginVersion` extra property on `rootProject` and every subproject before build scripts evaluate. Root `build.gradle` unconditionally computed `pluginVersionArg = "${versionName}-${gitBranchPrefix}"` and assigned `ext { pluginVersion = pluginVersionArg }`, clobbering `rootProject.pluginVersion`. Because `:cmd_line:generateRuntimeInfo`, `:cmd_line:prepareStandaloneBundle`, and `:cmd_line:standaloneBundle` read `rootProject.pluginVersion`, Canary and Dev builds stamped the embedded standalone bundle and runtime metadata with the branch fallback version and `releaseChannel: "snapshot"` (or `"stable"` on `main`) instead of the requested Canary/Dev version and channel.

Minimal fix:
1. Resolve `explicitPluginVersion = findProperty('pluginVersion')?.toString()?.trim()` in root `build.gradle` and fall back to `"${versionName}-${gitBranchPrefix}"` only when absent or blank.
2. Map `releaseChannel` in `cmd_line/cmdline-distribution.gradle` checking `SNAPSHOT` first (so branch names containing `-dev`/`-canary` remain `snapshot`), then `-canary` -> `canary`, `-dev` -> `dev`, else `stable`.
3. Set `idea/build.gradle` `version rootProject.pluginVersion` and enforce bundle filename, `targetVersion`, and `releaseChannel` checks in `verifyEmbeddedStandaloneBundle`.

## TDD Verification

- **RED** (before production fix):
  - Command:
    `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.CmdLineDistributionArchitectureTest' -PpluginVersion=4.0.6-canary.20261205.1 --no-daemon`
  - Result: 4 tests completed, 1 failed — `CmdLineDistributionArchitectureTest > standalone bundle and runtime metadata preserve version and release channel FAILED`: `org.junit.ComparisonFailure: expected:<4.0.6-[canary.20261205.1]> but was:<4.0.6-[bugfix_preserve-plugin-version-in-standalone-bundle-SNAPSHOT]>` (with `releaseChannel: "snapshot"`).
- **GREEN** (after production fix):
  - Canary override: `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.CmdLineDistributionArchitectureTest' -PpluginVersion=4.0.6-canary.20261205.1 --no-daemon` -> PASS (4/4; `targetVersion: "4.0.6-canary.20261205.1"`, `releaseChannel: "canary"`).
  - Default (no `-PpluginVersion`) + adjacent owner: `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.CmdLineDistributionArchitectureTest' --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest' --no-daemon` -> PASS.
  - Dev & release overrides: `-PpluginVersion=4.0.6-dev.20261205.1` (`releaseChannel: "dev"`) and `-PpluginVersion=4.0.6-release` (`releaseChannel: "stable"`) on `CmdLineDistributionArchitectureTest` -> PASS.
  - Full IDEA plugin packaging + verification: `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:buildPlugin -PpluginVersion=4.0.6-canary.20261205.1 --no-daemon` -> PASS (`:idea:verifyEmbeddedStandaloneBundle` and `:idea:verifyThirdPartyCompliance` passed; inspected `jugg-4.0.6-canary.20261205.1.zip` confirming `jugg/standalone/jugg-standalone-4.0.6-canary.20261205.1.zip`, `targetVersion: 4.0.6-canary.20261205.1`, `releaseChannel: canary`, and standalone `JUGG_PLUGIN_INFO.MF` `Version: 4.0.6-canary.20261205.1`).
  - Guard negative check: `:idea:verifyEmbeddedStandaloneBundle -PpluginVersion=4.0.6-dev.20261205.1 --no-daemon` against the Canary ZIP failed with `Embedded standalone Bundle entry (jugg/standalone/jugg-standalone-4.0.6-canary.20261205.1.zip) does not match plugin version (4.0.6-dev.20261205.1)`.

## Remaining Work

None.
