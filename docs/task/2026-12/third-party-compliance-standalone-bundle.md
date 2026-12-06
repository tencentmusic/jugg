# Third-Party Compliance Coverage for Standalone Bundle and Plugin Distribution

## Goal

Ensure every third-party JAR, modified upstream source closure, and prebuilt native binary redistributed inside both the IDEA plugin (`jugg/lib/`) and its embedded standalone bundle (`jugg/standalone/jugg-standalone-*.zip`) is accurately recorded in `third_party/components.csv`, `THIRD_PARTY_NOTICES.md`, `third_party/MODIFICATIONS.md`, `third_party/INTEGRATION.md`, and `third_party/sbom/jugg-third-party.spdx.json`, and enforce packaged-JAR compliance coverage automatically during verification. Also restore the overwritten notes on row 94 (`JDOM 2.0.6`).

## Scope

- `third_party/components.csv`: append 22 verified component rows (#109–#130) covering `standalone_deployer` (modified Android Studio Quail 1 deployer source, 4 ABI prebuilt native `installer` binaries, `deploy_java_proto.jar`, `studio-proto.jar`), Android Tools `31.3.2` / `31.0.2`, Guava `33.4.8-jre` stack, `protobuf-java:3.22.3`, `org.jetbrains:annotations:23.0.0`, `commons-compress:1.20`, `httpcore:4.4.15`, and Kotlin `2.4.10` (`kotlin-metadata-jvm`, `kotlin-stdlib`); preserve SPDX IDs 001–108; update distribution notes for the 4 R8-overlap standalone JARs (`kxml2`, `commons-logging`, `httpclient`, `httpmime`), Kotlin `1.9.23` stdlib bootstrap, retired versions, and restore row 94 (`JDOM 2.0.6`) notes.
- `third_party/INTEGRATION.md`, `third_party/README.md`, `docs/ai/06_testing.md`: update distribution boundary to include `jugg/standalone/jugg-standalone-*.zip`, update Checker Qual 3.5.0 historical note, and reflect the 130-component inventory and JAR coverage verification.
- `tools/generate_third_party_compliance.rb`: replace hardcoded 108-row equality check with a minimum-row check (`>= 108`) and regenerate `THIRD_PARTY_NOTICES.md`, `third_party/MODIFICATIONS.md`, and `third_party/sbom/jugg-third-party.spdx.json`.
- `idea/build.gradle` (`verifyThirdPartyCompliance`): parse packaged `components.csv`, verify dynamic consistency with the SPDX SBOM (`packages`, `documentDescribes`, `documentNamespace` SHA-256) and `MODIFICATIONS.md`, verify row 94 JDOM notes and `INTEGRATION.md` standalone boundary, and verify every non-Jugg JAR in `jugg/lib/` and embedded `jugg/standalone/jugg-standalone-*.zip` is covered by an active `components.csv` entry alongside the Quail deployer source and native installer entries.
- `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/CmdLineDistributionArchitectureTest.kt`: add L1 contract test ensuring every standalone bundle third-party JAR, Quail deployer/installer attribution, R8-overlap standalone notes, row 94 JDOM notes, SBOM count, and `INTEGRATION.md` boundary remain in sync.

## Root Cause & Approach

Embedding `:cmd_line:standaloneBundle` (which includes `:deploy_compat:standalone_deployer`) inside the IDEA plugin ZIP introduced newly redistributed third-party JARs, modified Apache-2.0 Android Studio Quail 1 deployer classes, and 4 prebuilt Android native `installer` binaries, while `main` also upgraded `kotlin-metadata-jvm`/`kotlin-stdlib` to `2.4.10`. Because `tools/generate_third_party_compliance.rb` and `:idea:verifyThirdPartyCompliance` only asserted a hardcoded count of 108 rows without inspecting packaged JARs in `jugg/lib/` or `jugg/standalone/jugg-standalone-*.zip`, the missing components went undetected. Additionally, merge `c3d0852f1` overwrote row 94 (`JDOM 2.0.6`, embedded in Kotlin compiler 1.9.23) with row 108's Jetifier Processor notes.

Every new component's license, copyright, POM/license reference, and download URL was verified directly from local Gradle cache artifacts (`~/.gradle/caches/modules-2/files-2.1/`), Maven Central / Google Maven POMs, `deploy_compat/standalone_deployer/` notices and binaries, and AOSP upstream headers. Existing rows 1–108 remain in place so SPDX identifiers `SPDXRef-Package-001`..`108` do not shift.

## TDD Verification

- **RED (before updating inventory/artifacts)**:
  - `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.CmdLineDistributionArchitectureTest' --no-daemon`
    - Failed with `AssertionError: Standalone bundle third-party JARs missing from third_party/components.csv: [annotations-23.0.0.jar, annotations-31.3.2.jar, common-31.3.2.jar, commons-compress-1.20.jar, ddmlib-31.3.2.jar, deploy_java_proto.jar, dvlib-31.0.2.jar, error_prone_annotations-2.36.0.jar, failureaccess-1.0.3.jar, guava-33.4.8-jre.jar, httpcore-4.4.15.jar, j2objc-annotations-3.0.0.jar, jspecify-1.0.0.jar, kotlin-metadata-jvm-2.4.10.jar, kotlin-stdlib-2.4.10.jar, layoutlib-api-31.0.2.jar, listenablefuture-9999.0-empty-to-avoid-conflict-with-guava.jar, protobuf-java-3.22.3.jar, sdklib-31.0.2.jar, studio-proto.jar]`.
  - `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:verifyThirdPartyCompliance --no-daemon`
    - Failed with `Invalid notes for Kotlin-embedded JDOM 2.0.6 entry: Distributed as an unmodified, unrelocated Jetifier Processor dependency alongside the version embedded in Kotlin compiler.`
- **GREEN (after updating inventory, docs, generator, and regenerating notices/SBOM)**:
  - `ruby tools/generate_third_party_compliance.rb` -> succeeded (130 components, updated `THIRD_PARTY_NOTICES.md`, `third_party/MODIFICATIONS.md`, `third_party/sbom/jugg-third-party.spdx.json`).
  - `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.CmdLineDistributionArchitectureTest' :idea:buildPlugin :idea:verifyThirdPartyCompliance --no-daemon` -> `BUILD SUCCESSFUL` (`CmdLineDistributionArchitectureTest` 4/4 passed; `:idea:buildPlugin`, `:idea:verifyThirdPartyCompliance`, and `:idea:verifyEmbeddedStandaloneBundle` all passed; packaged `jugg/third_party/` compressed size 136,048 bytes <= 262,144-byte cap).
  - `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :deploy_compat:standalone_deployer:test --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneDeployerArchitectureTest' --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneDeployerResourceTest' :idea:compileKotlin :cmd_line:compileKotlin :cmd_line:compileTestKotlin --no-daemon` -> `BUILD SUCCESSFUL`.

## Pre-merge review follow-up

### Defect

Pre-merge review caught a Windows portability regression in `:idea:verifyThirdPartyCompliance` (`idea/build.gradle`): `expectedNamespace` hashed raw bytes of `jugg/third_party/components.csv` from the packaged plugin ZIP without normalizing `\r\n` to `\n`, `tools/generate_third_party_compliance.rb` hashed `File.read` without explicit CRLF normalization (relying on platform text mode), and `.gitattributes` did not pin `third_party/components.csv` to LF. On Windows with default `core.autocrlf=true`, `components.csv` is checked out and packaged with CRLF (`\r\n`), producing SHA-256 `359d3046...` instead of the SPDX SBOM LF SHA-256 `d6e6d1e5...` and failing `:idea:buildPlugin`. Pre-merge review also noted that `juggOwnedJarPatterns` used `v_[a-z_]+` instead of `v_[a-z0-9_]+`.

### Minimal fix

- `idea/build.gradle`: normalize `\r\n` -> `\n` on packaged `jugg/third_party/components.csv` before CSV parsing and `expectedNamespace` SHA-256 computation, include `expectedNamespace` in mismatch diagnostics, and allow digits in `^v_[a-z0-9_]+-[0-9a-f]+\.jar$`.
- `tools/generate_third_party_compliance.rb`: read `third_party/components.csv` with `File.binread` and normalize `\r\n` -> `\n` before hashing so macOS, Linux, and Windows always produce the exact same LF SHA-256.
- `.gitattributes`: pin `third_party/components.csv text eol=lf` for fresh cross-platform checkouts.
- `tools/test_generate_third_party_compliance.py` & `CmdLineDistributionArchitectureTest.kt`: add automated L1 regression coverage verifying CRLF/LF invariance for `generate_third_party_compliance.rb` and SPDX `documentNamespace` LF-normalized SHA-256 consistency.

### Red -> Green verification

- **RED**:
  - `python3 -m unittest -v tools.test_generate_third_party_compliance` -> failed 2/2 (`documentNamespace` hash `359d3046...` for CRLF input vs expected LF hash `d6e6d1e5...`).
  - Rewrote `jugg/third_party/components.csv` inside the built plugin ZIP to CRLF (`131` `\r` bytes) and ran `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:verifyThirdPartyCompliance --no-daemon` -> failed at `idea/build.gradle:424` with `Invalid SPDX SBOM: packages=130, expected=130, namespace=https://tencentmusic.github.io/jugg/?spdx=third-party-components-d6e6d1e55482ac0ff159ef751fcbf466d1148a0ed6bfe9bd3d6eacb4110cbfb5`.
- **GREEN**:
  - Re-ran `:idea:verifyThirdPartyCompliance --no-daemon` against the same CRLF-packaged plugin ZIP (`131` `\r` bytes) -> `BUILD SUCCESSFUL`.
  - `ruby tools/generate_third_party_compliance.rb` -> zero diff on `THIRD_PARTY_NOTICES.md`, `third_party/MODIFICATIONS.md`, and `third_party/sbom/jugg-third-party.spdx.json`.
  - `python3 -m unittest -v tools.test_generate_third_party_compliance tools.test_generate_release_notes` -> `Ran 21 tests ... OK`, and `git check-attr eol -- third_party/components.csv` -> `eol: lf`.
  - `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.CmdLineDistributionArchitectureTest' :idea:buildPlugin :idea:verifyThirdPartyCompliance :deploy_compat:standalone_deployer:test --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneDeployerArchitectureTest' --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneDeployerResourceTest' :idea:compileKotlin :cmd_line:compileKotlin :cmd_line:compileTestKotlin --no-daemon` -> `BUILD SUCCESSFUL` (`CmdLineDistributionArchitectureTest` 4/4 passed).

## Remaining Work

None.
