# Task Plan: Fix Illegal Null JSON-RPC Envelope Members on MCP `settings` Responses

## Goal

Fix `M7-02` (`FIX-40`, P1): ensure MCP HTTP responses for `settings` calls conform to JSON-RPC 2.0 (§5) and the `baseOutputSchema` contract:
- Success responses include `"result"` and omit `"error"`.
- JSON-RPC error responses include `"error"` and omit `"result"`.
- `structuredContent` omits `"errorCode"` when unset (`null`).
- `structuredContent.data` still preserves explicit JSON `null` setting values (for example `serverUrl: null`, `previousValue: null`).

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/McpLocalServer.kt`
- `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/McpResultMapper.kt`
- `idea/src/test/java/com/sickworm/intellij/jugg/ai/mcp/McpLocalServerTest.kt`
- `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneRuntimeTest.kt`

## Root Cause & Approach

1. **Root cause**:
   - `McpLocalServer` created `settingsGson = GsonBuilder().serializeNulls().create()` and serialized the entire `McpJsonRpcResponse` whenever `(request.params as? Map<*, *>)?.get("name") == "settings"`. Because `McpJsonRpcResponse` declares nullable `id`, `result`, and `error` fields, every `settings` HTTP response emitted both `"result"` and `"error": null` (and JSON-RPC errors with `params.name == "settings"` emitted `"result": null` alongside `"error"`), violating JSON-RPC 2.0 §5.
   - `McpResultMapper.toolSuccess` unconditionally put `"errorCode" to toolResult.errorCode` (`null` on success) into `structuredContent`. Regular `Gson()` hid this key for other tools, while `settingsGson` emitted `"errorCode": null` in violation of `McpToolSchemas.baseOutputSchema` (`errorCode` is optional `type = "string"`).
2. **Minimal fix**:
   - Register a `JsonSerializer<McpJsonRpcResponse>` on `settingsGson` that always writes `"jsonrpc"` and includes `"id"`, `"result"`, and `"error"` only when non-null, while delegating nested values to `context.serialize(...)` so explicit `JsonNull` values inside `structuredContent.data` remain preserved.
   - Restrict `includeNulls` in `McpLocalServer.handlePostRequest` to `tools/call` for `settings` when `response.error == null`.
   - Update `McpResultMapper.toolSuccess` to populate `"errorCode"` in `structuredContent` only when `toolResult.errorCode != null`.

## TDD Verification

### Phase A — RED (before production fix)

1. `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.ai.mcp.McpLocalServerTest' --no-daemon`
   - Failed (2/14):
     - `testSettingsSuccessResponseOmitsEnvelopeErrorAndNullErrorCodeWhilePreservingNullSettingValues`: `java.lang.AssertionError: JSON-RPC success response must not include error member` (`McpLocalServerTest.kt:408`)
     - `testSettingsJsonRpcErrorResponseOmitsEnvelopeResult`: `java.lang.AssertionError: JSON-RPC error response must not include result member` (`McpLocalServerTest.kt:507`)
2. `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest.daemon without projects preserves nullable settings over HTTP' --no-daemon`
   - Failed (1/1): `java.lang.AssertionError at StandaloneRuntimeTest.kt:72` (`assertFalse(response.has("error"))`).

### Phase B — GREEN (after production fix)

```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew \
  :idea:test --tests 'com.sickworm.intellij.jugg.ai.mcp.*' \
  :main:test --tests 'com.sickworm.intellij.jugg.ai.mcp.*' --tests 'com.sickworm.intellij.jugg.ide.bean.JuggSettingsEditorTest' \
  :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest' \
  :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin \
  --no-daemon
```

- Passed:
  - `:idea:test`: 16/16 passed (`McpLocalServerTest`: 14, `IdeaMcpRuntimeTest`: 2)
  - `:main:test`: 456/456 passed (39 test classes including `JuggSettingsEditorTest` and `ai.mcp.*`)
  - `:cmd_line:test`: 18/18 passed (`StandaloneRuntimeTest`)
  - `:main:compileKotlin`, `:idea:compileKotlin`, `:cmd_line:compileKotlin`: `BUILD SUCCESSFUL`

## Remaining Work

None. All scoped regressions and cross-module compilation checks pass.
