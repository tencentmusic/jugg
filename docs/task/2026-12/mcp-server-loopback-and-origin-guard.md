# Restrict MCP local HTTP server to loopback and enforce Host/Origin validation

## Goal

Close the `M7-01` (P0) vulnerability where `McpLocalServer` binds to wildcard (`0.0.0.0` / `::`) and reflects arbitrary `Origin` headers without validating `Host` or `Origin`. In `develop/4.0`, the global `settings` MCP tool (`serverUrl` with `confirm=true`) escalates this exposure to zero-project LAN and drive-by-browser remote code execution via automatic hot-update JAR loading.

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/McpLocalServer.kt`
- `idea/src/test/java/com/sickworm/intellij/jugg/ai/mcp/McpLocalServerTest.kt`
- `docs/task/2026-12/mcp-server-loopback-and-origin-guard.md`

Intended `SettingsMcpToolAction` behavior (`confirm=true` for trusted local CLI/agent callers) is preserved unchanged.

## Root Cause & Approach

### Root Cause
1. `McpLocalServer.start` called `HttpServer.create(InetSocketAddress(port), 0)`, binding all network interfaces (`0.0.0.0` / `::`) instead of loopback only.
2. `McpRequestHandler` performed no `Host` or `Origin` validation and unconditionally reflected any request `Origin` header (or fell back to `*`) in `Access-Control-Allow-Origin` for both `POST` and `OPTIONS` responses.

### Minimal Fix
1. Bind `HttpServer` strictly to `InetSocketAddress(InetAddress.getLoopbackAddress(), port)` and expose read-only `McpLocalServer.getAddress()`. Before binding a candidate port, run a short loopback TCP connect probe (`PORT_PROBE_TIMEOUT_MS = 100`) so `SO_REUSEADDR` on BSD/macOS cannot silently shadow a legacy wildcard listener occupying the same port.
2. Validate `Host` (reject duplicate, blank, or non-loopback hosts, preventing DNS rebinding) and `Origin` (when present, reject duplicate headers, `null`, malformed authorities, non-`http`/`https` schemes, and non-loopback hosts) before refreshing external activity or dispatching HTTP methods. Return HTTP `403` with a JSON-RPC `InvalidRequest` error and no CORS headers.
3. Emit `Access-Control-Allow-Origin` (plus `Access-Control-Allow-Methods`, `Access-Control-Allow-Headers`, `Access-Control-Max-Age`, and `Vary: Origin`) only when a validated loopback `Origin` header is present (`http`/`https` with exact host `localhost`, `127.0.0.1`, or `[::1]` and optional valid port `1..65535`). Omit `Access-Control-Allow-Origin` when no `Origin` header is sent (never fall back to `*`).

## TDD Verification

### Red (before modifying `McpLocalServer.kt`)
Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.ai.mcp.McpLocalServerTest' --no-daemon
```
Observed failures (`16 tests completed, 4 failed`):
- `testServerBindsOnlyToLoopback`: `java.net.BindException: Address already in use` (wildcard binding occupied non-loopback interface port)
- `testRejectsNonLoopbackOriginWithoutInvokingMcp`: `java.lang.AssertionError: POST with Origin 'https://evil.example' must be rejected expected:<403> but was:<200>`
- `testRejectsNonLoopbackHostWithoutInvokingMcp`: `java.lang.AssertionError: POST with Host 'evil.example:12321' must be rejected expected:<403> but was:<200>`
- `testAllowsLocalRequestsWithoutOriginAndReflectsOnlyValidatedLoopbackOrigins`: `java.lang.AssertionError: Requests without Origin must not receive wildcard CORS headers expected null, but was:<*>`

### Green (after fix)
Commands:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.ai.mcp.McpLocalServerTest' --no-daemon

JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.ai.mcp.*Test' \
            :idea:test --tests 'com.sickworm.intellij.jugg.ai.mcp.*Test' \
            :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest' \
            :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon
```
Observed results:
- `McpLocalServerTest`: `16/16` passed
- `:main:test` (`ai.mcp.*Test`): `443/443` passed
- `:idea:test` (`ai.mcp.*Test`): `18/18` passed
- `:cmd_line:test` (`StandaloneRuntimeTest`): `18/18` passed
- `:main:compileKotlin`, `:idea:compileKotlin`, `:cmd_line:compileKotlin`: `BUILD SUCCESSFUL`

## Remaining Work

None. All scoped security guards and regression tests are complete and passing.
