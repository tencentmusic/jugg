# Tighten `JuggHookInstaller.isManagedJuggCommand` matching (FIX-43 / M8-01)

## Goal

Prevent `JuggHookInstaller` from overwriting or deleting unrelated user hooks whose command paths happen to contain `/skills/hooks/`, while still recognizing and updating genuine Jugg-managed hooks (legacy `.jugg` paths, active custom `JuggGlobalPathManager.hooksDir` paths, and relocated custom Jugg root paths).

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/ai/skills/JuggHookInstaller.kt`
- `main/src/test/java/com/sickworm/intellij/jugg/ai/skills/JuggHookInstallerMultiAgentTest.kt`
- `docs/task/2026-12/hook-installer-managed-command-matching.md`

## Root Cause & Approach

Commit `74d66c10e` (`[feature][settings] allow moving global storage with automatic migration`) broadened `JuggHookInstaller.isManagedJuggCommand()` from `contains(".jugg")` to `contains(".jugg") || contains("/skills/hooks/")` so hooks installed under a relocated custom global root would still be recognized. However, matching bare `/skills/hooks/` causes `NestedEventHooksAdapter`, `FlatEventHooksAdapter`, and `NamedEventHooksAdapter` to treat unrelated user hooks (such as `python3 /Users/me/my-other-tool/skills/hooks/lint.py` or `bash /opt/company/skills/hooks/check.sh`) as Jugg-managed, overwriting the first match and deleting subsequent or wildcard-matcher entries during `installForClients`.

The fix tightens `isManagedJuggCommand()` to match only:
1. Legacy `.jugg` paths (`contains(".jugg")`), preserving `main` compatibility.
2. Active Jugg hooks directory prefixes derived from `JuggGlobalPathManager.hooksDir` (`path`, `absolutePath`, `canonicalPath`, both slash-normalized and shell-escaped via `hookPath`, with trailing `/`).
3. Relocated Jugg hook script invocations matching `[/\\]skills[/\\]hooks[/\\](start|stop|edit|command)\.py["']?\s+--client\s+["']?(?:codex|claude|gemini|codebuddy|cursor|antigravity)["']?(?:\s|$)`.

## TDD Verification

### Red (before production fix)

Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.ai.skills.JuggHookInstallerMultiAgentTest.installForClients_shouldPreserveUnrelatedSkillsHooksAcrossAllConfigStyles' --no-daemon
```

Failure:
```text
com.sickworm.intellij.jugg.ai.skills.JuggHookInstallerMultiAgentTest > installForClients_shouldPreserveUnrelatedSkillsHooksAcrossAllConfigStyles FAILED
    java.lang.AssertionError at JuggHookInstallerMultiAgentTest.kt:610
```
(`unrelatedLint` was overwritten by Jugg's `start.py` command in `.claude/settings.json` because its path contained `/skills/hooks/`.)

### Green (after production fix)

Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.ai.skills.*' \
  --tests 'com.sickworm.intellij.jugg.project.runtime.JuggDirectoryMigrationTest' \
  :idea:test --tests 'com.sickworm.intellij.jugg.ide.logic.JuggHookInstallerTest' \
  :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon
```

Result:
- `:main:test`: 44 tests passed, 0 failed, 0 skipped (`JuggHookInstallerMultiAgentTest` 12/12, `InstallAgentsTest` 10/10, `WindowsUserPathHelperTest` 6/6, `JuggCliAutoUpdaterIdleStandaloneTest` 5/5, `CodexPermissionRuleInstallerTest` 4/4, `JuggDirectoryMigrationTest` 4/4, `JuggHookInstallerBackupCleanupTest` 2/2, `JuggHookPathCompatibilityTest` 1/1).
- `:idea:test`: 9 tests passed, 0 failed, 0 skipped (`JuggHookInstallerTest` 9/9).
- `:main:compileKotlin`, `:idea:compileKotlin`, `:cmd_line:compileKotlin`: `BUILD SUCCESSFUL`.

## Remaining Work

None.
