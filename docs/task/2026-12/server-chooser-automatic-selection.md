# Server Chooser Automatic Selection Fix (`M1-09` / `FIX-14`)

## Goal

Fix `JuggServerChooser.automaticSettings` and its `JuggSettingsEditor` commit path so returning from a custom server to automatic server selection:
1. Updates `JuggServerChooser.selectedServerUrl` immediately after `JuggSettings.commit(...)` succeeds, preventing `availableServerUrl` from returning `null` and `issueReportDestination` from falling back to `IssueReportDestination.Public` for 24 hours.
2. Resolves inherited default server rules (`JuggSettings.inheritedServerRulesJson` via `loadDefaultServers`) when `serverRules` has not been loaded yet, while remembering bundled defaults on internal builds after commit without triggering a spurious snapshot mismatch.
3. Preserves the existing intended behavior where clearing a custom server with no reachable candidates retains the stored `serverUrl` with `serverExpireTimeMill = 0L` (while clearing any stale `selectedServerUrl`).

## Scope

- Production code:
  - `main/src/main/java/com/sickworm/intellij/jugg/server/JuggServerChooser.kt`
  - `main/src/main/java/com/sickworm/intellij/jugg/ide/bean/JuggSettingsEditor.kt`
- Regression tests:
  - `idea/src/test/java/com/sickworm/intellij/jugg/server/JuggServerChooserTest.kt`
  - `main/src/test/java/com/sickworm/intellij/jugg/ide/bean/JuggSettingsEditorTest.kt`

## Root Cause & Approach

### Root Cause
1. When clearing `serverUrl` via `JuggServerChooser.setCustomServer(...)` or `JuggSettingsEditor.reset("serverUrl")`, `JuggSettingsEditor.edit(...)` called `serverChooser.automaticSettings(snapshot)` and persisted `serverUrl` plus a 24-hour `serverExpireTimeMill`, but never updated `JuggServerChooser.selectedServerUrl`. Because `availableServerUrl` and `issueReportDestination` require `isSetCustomServer || url == selectedServerUrl`, the chooser treated the newly selected automatic server as unavailable (`null` / `IssueReportDestination.Public`) until the 24-hour TTL expired or the IDE restarted. Conversely, if a stale `selectedServerUrl` matched the retained URL when no candidate was available, it stayed erroneously active.
2. `JuggServerChooser.automaticSettings(snapshot)` fell back to `getEmbeddedServers()` instead of `loadDefaultServers()`, ignoring `JuggSettings.inheritedServerRulesJson` on public builds upgraded from internal builds whenever `serverRules` was not yet populated (for example in fresh `JuggSettingsEditor()` / CLI resets or before `updateServer(...)`).

### Minimal Fix
- Return a structured `JuggServerChooser.AutomaticSelection` (selected URL, settings updates map, and any bundled defaults to persist) from `JuggServerChooser.automaticSettings(snapshot)` using `serverRules ?: loadDefaultServers(snapshot, persistBundled = false, embeddedServers = embeddedServers)`. Reading inherited rules from `snapshot` and deferring bundled-rule persistence until after commit avoids modifying `settings.json` between `JuggSettings.snapshot()` and `JuggSettings.commit(updates, snapshot)`.
- Add `JuggServerChooser.onAutomaticServerCommitted(selection)` and invoke it in `JuggSettingsEditor.edit(...)` right after `JuggSettings.commit(...)` succeeds for automatic `serverUrl` resets, updating `selectedServerUrl` (to the selected URL or `null` when none matched) and persisting bundled defaults if needed.
- Retain `snapshot["serverUrl"] ?: JsonNull.INSTANCE` and `serverExpireTimeMill = 0L` when no automatic server is selected, keeping `JuggSettingsEditorTest`'s no-candidate retention contract intact.

## TDD Verification

### Phase A — RED (before production edits)
Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew \
  :main:test --tests 'com.sickworm.intellij.jugg.ide.bean.JuggSettingsEditorTest' \
  :idea:test --tests 'com.sickworm.intellij.jugg.server.JuggServerChooserTest' \
  --continue --no-daemon --info
```
Observed failures (6 expected RED assertions):
- `JuggSettingsEditorTest > reset immediately selects an available automatic server and returns its actual URL`: `AssertionError: expected:<https://automatic.example> but was:<null>`
- `JuggSettingsEditorTest > default editor reset uses inherited default server rules`: `ComparisonFailure: expected:<https://[inherited].example> but was:<https://[custom].example>`
- `JuggServerChooserTest > clearing custom server restores inherited defaults in a public build`: `AssertionError: expected:<https://internal.example.com> but was:<null>`
- `JuggServerChooserTest > clearing custom server without prior update uses inherited defaults and updates selected server`: `ComparisonFailure: expected:<https://[internal].example.com> but was:<https://[custom].example.com>`
- `JuggServerChooserTest > clearing custom server with no candidates clears stale automatic selection without dropping stored url`: `AssertionError: expected:<null> but was:<https://auto.example.com>`
- `JuggServerChooserTest > clearing custom server on fresh internal build selects and remembers bundled defaults`: `AssertionError: expected:<https://internal.example.com> but was:<null>`

### Phase B — GREEN (after production edits)
Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew \
  :main:test --tests 'com.sickworm.intellij.jugg.ide.bean.JuggSettingsEditorTest' \
  --tests 'com.sickworm.intellij.jugg.project.runtime.JuggSettingsTest' \
  --tests 'com.sickworm.intellij.jugg.project.runtime.JsonRuntimeSettingsRepositoryTest' \
  :idea:test --tests 'com.sickworm.intellij.jugg.server.JuggServerChooserTest' \
  --tests 'com.sickworm.intellij.jugg.server.JuggServerTest' \
  --tests 'com.sickworm.intellij.jugg.ide.ui.ProjectDefaultSettingsApplierTest' \
  :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon
```
Result: `BUILD SUCCESSFUL` — all 57 targeted tests passed (`JuggSettingsEditorTest`: 14/14, `JuggSettingsTest`: 6/6, `JsonRuntimeSettingsRepositoryTest`: 4/4, `JuggServerChooserTest`: 17/17, `JuggServerTest`: 3/3, `ProjectDefaultSettingsApplierTest`: 13/13) and cross-module Kotlin compilation succeeded.

## Remaining Work

None. All regression assertions and cross-module compilation checks pass.
