---
title: Remote diagnosis
description: Explains when to run a non-interactive remote diagnostic command in the configured remote project directory without exposing SSH credentials.
status: active
tags:
  - capability
  - tools
  - diagnosis
---

# Remote diagnosis

Remote diagnosis executes one non-interactive shell command in the configured remote project directory when local logs and Jugg CLI results are insufficient to locate a problem. It runs through Jugg's configured SSH session without exposing SSH credentials, and works on both Android Studio and standalone runtimes. It is not the default debugging entry point and is used only when remote build environment context is needed.

## Applicable scenarios

| Scenario | Current support | Behavior |
|---|---|---|
| A remote Gradle build fails and CLI logs remain insufficient to identify the cause | Supported | Uses `remote-command` to inspect the remote project directory without exposing SSH credentials |
| Repeated `compile` / `deploy` repair attempts still fail and `gradle-build` also lacks enough information | Supported | Explains the command and reason, obtains explicit user approval, then runs `remote-command --confirm true` |
| Regular local compilation error | Not supported / not preferred | Local projects are rejected before confirmation; read `detail`, `compile_latest.log`, and status fields first |
| Execute a remote command automatically without user authorization | Not supported | Calling without `--confirm true` returns `CONFIRMATION_REQUIRED`; agents must never auto-confirm |

## Command format

```text
jugg remote-command --command "ls -la build/outputs" --reason "deploy fails after retries and gradle-build detail is insufficient"
jugg remote-command --command "ls -la build/outputs" --reason "deploy fails after retries and gradle-build detail is insufficient" --confirm true
```

Both `--command` and `--reason` are required, and optional `--timeout-seconds` accepts `5..600` (default `120`). The caller should first collect locally visible evidence such as the command's `detail`, log paths, `status`, device state, and failure stage. Without `--confirm true`, Jugg returns `CONFIRMATION_REQUIRED` with the sanitized target (`user@ip:port`), remote project path, command, and reason. Ask the user for explicit approval before re-running with `--confirm true`.

## Agent escalation flow

```text
compile / deploy fails
  -> Read detail and the complete logs
  -> Fix determinable problems and retry
  -> Try gradle-build if it still fails
  -> Remote build or environment information remains insufficient
  -> Propose exact command and reason and wait for explicit user authorization
  -> Run remote-command with --confirm true only after user approval
```

Remote diagnosis supplements environment evidence that cannot be seen locally. It does not bypass existing Jugg compilation, deployment, and log decisions, and configured SSH passwords are redacted from captured output.

## Using the output

Output returned by `remote-command` includes the exit code, sanitized target, remote project path, and bounded stdout/stderr detail (with a log artifact when truncated) to continue troubleshooting. It does not mean the problem has been fixed and does not replace the terminal result of a build command.

## Related pages

- [Build and deployment](./cli-build-deploy.md)
- [Runtime and devices](./cli-runtime-device.md)
- [Jugg CLI](./cli.md)
