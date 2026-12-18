# Compilation System: Custom Compilers and Host Interaction

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope & Entry Points

Owns custom compiler SPI, JAR/classloader lifecycle, `BaseCompiler` hook insertion, and the `CompileUiHandler` boundary across IDEA, Standalone, and CI hosts. Built-in stage order: `02_compile_core.md`; built-in APT/KAPT/KSP adapters: `02_compile_annotations.md`.

Entry points:
- `ProjectCustomConfigManager` (`project/runtime/`); `CustomCompilerManager.updateCustomCompilers()`, `ICompilerCreator.create()` (`compiler/custom/`)
- `BaseCompiler.compile()`, `CompileOrder` (`compiler/`); `ProcessorRegistration` (`compiler/source/apt/`)
- `CompileUiHandler.confirmDeployPrompt()` (`compiler/`); `JuggCompileUiHandler` (`idea/...`); `StandaloneCompileUiHandler` (`cmd_line/...`)

## 2. Custom Compiler Lifecycle and Stage Insertion

- `CustomCompilerManager` JAR reload: resolves local/project-relative or cached remote JARs (`CustomCompilerInfo` filename/path/MD5) and downloads missing remote JARs asynchronously. Reloads (disposing old `Disposable` scope and closing child `URLClassLoader` in `finally`) ONLY when the MD5-verified resolved JAR list changes; missing remote JARs omit that compiler until download completes on a later run.
- Config clearing & CI input: `updateCustomCompilers(null)` retains prior state, but `ProjectCustomConfigManager` passes `config.customCompilers.orEmpty()`, so an absent list clears compilers. CI `BuildIncrementalApkCommand` supplies `customCompilerJars` directly (`04_engineering_compat.md` §5).
- Classloader & SPI contract: child `URLClassLoader` uses Jugg's classloader as parent so SPI JARs share host API types (`META-INF/services/com.sickworm.intellij.jugg.compiler.custom.ICompilerCreator`; examples in `custom_compilers`); `BaseCompileContext.customCompilers` loads lazily. IDEA server updates run under project write lock; `finally` disposal prevents loader leaks.
- `BaseCompiler.compile()` & `CompileOrder`: insertion ranges belong to each *built-in compiler instance* (`beforeCompileOrderRange`/`afterCompileOrderRange`), not global `CompileOrder` constants. Before hooks filter downstream inputs via `consumeFiles()` and add outputs; built-in runs only if accumulated result succeeded; each after hook receives the SAME accumulated outputs as `CompileFile` (not chained).
- Hook failure containment: a before-hook failure/exception halts remaining before hooks and suppresses built-in and after work; an after-hook failure/exception halts remaining after hooks and marks the result failed (emitting debug diagnostics + user warnings).
- `ProcessorRegistration`: built-in `ARouter` registers without a custom JAR; loading an external `IJuggAptProcessor` with id `ARouter` suppresses the built-in instance (recompile extensions against 4-arg `process()`; removing it must keep other custom compilers). Built-in adapter rules live in `02_compile_annotations.md`.

## 3. Host Interaction Boundary (`CompileUiHandler`)

- `CompileUiHandler` roles: owns fallback/change prompts, progress, cancellation, Gradle output parsing, and `testEventSinkFactory` (`06_android_test.md`). `JuggCompileUiHandler` drives IDE dialogs/Run UI (RPC skips dialogs); `StandaloneCompileUiHandler` is noninteractive; `CompileUiHandler.DEFAULT` is a no-UI fallback for specific noninteractive/test paths (never assume for normal IDE Runs).
- `CompileUiHandler.confirmDeployPrompt()`: owns complete install confirmation returning `JuggInstallSession.PromptAction` (IDEA: dialogs/RPC uninstall; Standalone: auto-authorize uninstall; `DEFAULT`: `CANCEL`). Deployment hosts define no second confirmation policy (`03_deploy_core.md` owns session retry).
- Excessive-change policy across hosts: both shared compiler helpers always query `CompileUiHandler`. Only IDEA checks `isConfirmFallbackWhenTooManyChanges` (disabled or RPC -> `FALLBACK`; interactive enabled -> dialog). `DEFAULT` and Standalone return `FALLBACK`; CI `BuildIncrementalApkCommand` delegates `DEFAULT` and overrides only this choice to `CONTINUE` without mutating global thresholds.

## 4. Diagnostic Boundaries

| Observation | Proves | Does NOT prove | Next check |
|---|---|---|---|
| Configured custom compiler absent | Compiler not loaded this Run | SPI class is broken | Effective config, JAR list & MD5, async download, `META-INF/services` |
| Hook ran at wrong stage | Hook `order` matched another range | `CompileOrder` constant failed | Target built-in stage's `beforeCompileOrderRange` / `afterCompileOrderRange` |
| Custom compiler threw / failed | Hook failed and halted its phase | Built-in stage also ran | `BaseCompiler` warning, debug stack, built-in suppression |
| Prompt / cancel differs by entry | Host `CompileUiHandler` differs | Shared compile logic diverged | Concrete `CompileUiHandler`, `isRpcMode`, active process/status holder |

## 5. Related Documents

- Built-in annotation adapters: `02_compile_annotations.md`
- Built-in orchestration, CI, config & IDE: `02_compile_core.md`, `04_engineering_compat.md`, `04_engineering_project.md`, `04_engineering_ide.md`
