# Jugg at a Glance

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

Jugg is an Android Studio plugin and standalone runtime that reuses a Gradle-built baseline for incremental compilation and deployment where supported. Full Gradle builds establish or replace that baseline.

| Boundary | Directory | Responsibility |
|---|---|---|
| IDE Host | `idea/src/ide_entry/`, `idea/src/main/` | Stable plugin entry, lifecycle, Run/Debug/UI, AS adapters, and IDEA MCP Host. |
| Shared runtime | `main/src/main/` | Project model, compile/deploy state, Gradle clients, MCP protocol/actions, utilities. |
| Studio deploy adapters | `deploy_compat/` | Version-specific Apply Changes and debugger compat; includes `standalone_deployer`. |
| IDE-free Host | `cmd_line/`, `platform_compat/base_api/` | Standalone daemon/CLI, Bundle bootstrap, CI commands, and minimal IDEA-free stubs. |
| App runtime | `jvmti_agent/` | Startup agent, compat loader, ViewHierarchy LocalSocket server, runtime update hooks. |
| Extensions & native tools | `custom_compilers/`, `aapt2-inclink/` | SPI compiler examples, AAPT2 incremental-link C++ source, and prebuilt binaries. |

```text
IDE Run or Standalone request
  -> shared JuggCompilerHelper chooses incremental work or a full Gradle build
  -> JuggCompiler stages changed classes, resources, assets, and APK outputs
  -> JuggDeployerHelper selects install or incremental transport per target
  -> ONLY successful deployment advances cache, overlay, and history state
```

## Non-Obvious System Boundaries

- `[JuggRunningTask]` owns IDE Run across compilation, per-device deployment, and fallback; Standalone exposes only the capabilities registered in its current MCP runtime.
- `[McpToolRegistry]` Source existence of an MCP action does not make it callable on a given Host: inspect that process's `tools/list`.
- `[JuggCompilerHelper]` Missing baseline, unsupported input, or explicit Force Gradle can trigger a full Gradle build; an ordinary incremental source error fails the current Run instead. `needFallback=true` can also come from device state, not only compile baseline issues.
- `[Overlay]` Deleting a source or resource file does not automatically remove old installed content through an incremental overlay.
- `[SystemApp]` Default installer never places an APK in `/system`; project install/signing scripts own `/system` placement and rewritten APK signing. See `03_deploy_system_app.md`.
