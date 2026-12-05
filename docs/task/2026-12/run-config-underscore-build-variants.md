# Fix underscore build variant matching in run configuration synchronization

## Goal

Restore automatic Jugg run configuration creation, shared CLI profile identity resolution, and Active Build Variant switching for Android projects whose AGP product flavors or build types contain underscores (`_`), such as `cn_storeDebug`, `pro_v2Release`, and `app_v2Release`.

## Scope

- Production code:
  - `idea/src/main/java/com/sickworm/intellij/jugg/project/runtime/IdeaCliRunConfigurationManager.kt` (`generatedCommand`)
  - `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/CliRunConfiguration.kt` (`generatedIdentity`)
- Tests:
  - `main/src/test/java/com/sickworm/intellij/jugg/project/runtime/CliRunConfigurationTest.kt` (L1)
  - `idea/src/test/java/com/sickworm/intellij/jugg/project/runtime/IdeaCliRunConfigurationFlowTest.kt` (L2)

## Root Cause & Approach

- **Root Cause**: Both `IdeaCliRunConfigurationManager.generatedCommand()` and `CliRunConfigurationGenerator.generatedIdentity()` matched the variant suffix of `./gradlew :<modulePath>:assemble<Variant>` using `([A-Z][A-Za-z0-9]*)`, which rejects `_`. As a result, valid AGP variants containing underscores were dropped by `toSuggestedTarget()` during `ensureConfiguration()` and `reconcileActiveBuildVariants()`, treated as custom commands by `selectActiveVariant()` (breaking Active Build Variant switching), and rejected by `resolveBuildIdentity()` (returning `null` or falling back to an unrelated application module).
- **Minimal Fix**: Expand only the variant character class from `[A-Za-z0-9]*` to `[A-Za-z0-9_]*` in both regexes. Preserve the required `:modulePath` segment, the leading uppercase variant character (`[A-Z]`), and strict single-task anchoring against whitespace, extra Gradle flags, and shell metacharacters.

## TDD Verification

### Red (before production fix)

- Command 1:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationTest' --no-daemon
  ```
  - Result: **18 tests completed, 1 failed**
  - Failure: `CliRunConfigurationTest > build identity resolves generated commands with underscore variants FAILED` (`java.lang.AssertionError: expected:<(feature_home, cn_storeDebug)> but was:<(app, debug)>` at `CliRunConfigurationTest.kt:334`).
- Command 2:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.project.runtime.IdeaCliRunConfigurationFlowTest' --no-daemon
  ```
  - Result: **35 tests completed, 2 failed**
  - Failures:
    - `IdeaCliRunConfigurationFlowTest > startup creates suggestion configuration for underscore build variants FAILED` (`java.lang.AssertionError` at `IdeaCliRunConfigurationFlowTest.kt:760`)
    - `IdeaCliRunConfigurationFlowTest > active variant reconciliation switches between underscore build variants FAILED` (`java.lang.AssertionError` at `IdeaCliRunConfigurationFlowTest.kt:792`)

### Green (after production fix)

- Command:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew \
    :main:test --tests 'com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationTest' \
    :idea:test --tests 'com.sickworm.intellij.jugg.project.runtime.IdeaCliRunConfigurationFlowTest' --tests 'com.sickworm.intellij.jugg.manager.JuggManagerRunConfigurationSyncTest' \
    :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon
  ```
- Result: **BUILD SUCCESSFUL**
  - `CliRunConfigurationTest`: 18/18 passed
  - `IdeaCliRunConfigurationFlowTest`: 35/35 passed
  - `JuggManagerRunConfigurationSyncTest`: 5/5 passed
  - `:main:compileKotlin`, `:idea:compileKotlin`, `:cmd_line:compileKotlin`: passed

## Remaining Work

None.
