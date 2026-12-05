# Fix malformed JSON handling in `JuggHookInstaller.relocateManagedPaths`

## Goal

Prevent a single JSONC (comments/trailing comma), UTF-8 BOM, or malformed agent configuration file from throwing an unhandled `JsonSyntaxException` in `JuggHookInstaller.relocateManagedPaths(...)`, aborting remaining agent hook relocations and blocking `JuggGlobalDirectoryMigration.cleanupPreviousRoot()` indefinitely.

## Scope

- Production fix:
  - `main/src/main/java/com/sickworm/intellij/jugg/ai/skills/JuggHookInstaller.kt`
- Regression tests:
  - `main/src/test/java/com/sickworm/intellij/jugg/ai/skills/JuggHookInstallerMultiAgentTest.kt`
  - `main/src/test/java/com/sickworm/intellij/jugg/project/runtime/JuggDirectoryMigrationTest.kt`

## Root Cause & Approach

- **Root Cause**: `JuggHookInstaller.relocateManagedPaths` iterated over every existing settings file across all supported AI agents and passed each file's raw contents directly to `JsonParser.parseString(...)` without checking whether the file referenced `oldRoot`, without stripping a leading UTF-8 BOM (`\uFEFF`), and without per-file fault isolation. Any single agent config containing a trailing comma, UTF-8 BOM, or invalid JSON aborted relocation for all remaining agents and threw out of `JuggGlobalDirectoryMigration.cleanupPreviousRoot()`, leaving the previous root and `.migration.properties` stuck on disk.
- **Minimal Fix**:
  1. Build needle strings from both the raw and JSON-escaped variants of each `old` replacement path (`skills/hooks` and `bin/jugg`) so paths containing shell/JSON-escaped characters (such as `$` or `\`) still match while unrelated agent config files are skipped before JSON parsing.
  2. Read files explicitly as UTF-8 and strip a leading UTF-8 BOM (`\uFEFF`) before needle checks and JSON parsing.
  3. Wrap each agent config file's relocation in `try { ... } catch (e: Exception)` that logs a warning via `JuggLogger.getGlobalLogger("JuggHookInstaller")` and continues processing remaining agent configs without modifying the unparseable file.
  4. Keep `relocateHookElement` traversing the full JSON tree rather than restricting to a `"hooks"` subtree, preserving compatibility with top-level command configs tested by `JuggDirectoryMigrationTest`.

## TDD Verification

### Red (before production fix)

Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test \
  --tests 'com.sickworm.intellij.jugg.ai.skills.JuggHookInstallerMultiAgentTest.relocateManagedPaths_*' \
  --tests 'com.sickworm.intellij.jugg.project.runtime.JuggDirectoryMigrationTest.cleanupPreviousRootSurvivesMalformedAgentConfigAndRelocatesBomConfig' \
  --no-daemon
```

Result: **3 tests completed, 3 failed** — all failed at `JuggHookInstaller.relocateManagedPaths(JuggHookInstaller.kt:40)` with `com.google.gson.JsonSyntaxException: com.google.gson.stream.MalformedJsonException: Expected name`.

### Green (after production fix)

Test command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test \
  --tests 'com.sickworm.intellij.jugg.ai.skills.*' \
  --tests 'com.sickworm.intellij.jugg.project.runtime.JuggDirectoryMigrationTest' \
  --no-daemon
```

Result: **45 tests completed, 0 failed, 0 skipped** (`BUILD SUCCESSFUL`).

Compile verification:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon
```

Result: `BUILD SUCCESSFUL`.

## Remaining Work

None.
