# Plugin Runtime Investigation

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Evidence Levels and Counter-Evidence Gate

Start from the incident window, installed plugin/Studio/Android/Kotlin versions, project, device, and exact user action—never the surface error alone. Align Jugg logs, `idea.log`, device logs, process state, and thread dumps on the same clock. A `[ClassName]` tag identifies the log producer, not necessarily the component that caused the bad state; trace inputs and caller to the behavior owner.

| Evidence level | What it establishes |
|---|---|
| Raw stack, command output, DEX/APK, device process, thread dump, or source branch | A fact at that layer, provided time and version match. |
| UI/CLI summary, wrapper exception, aggregate deploy state, or a "success" log | The producer's classification; underlying cause and user outcome still need verification. |
| Root-cause and fix claim | An inference requiring raw evidence or verified producer logic. |

- `[Counter-evidence gate]` Before concluding, name at least one observable result that would weaken the leading explanation, check for it in the available scene, and account for conflicts. Scope claims to observed time, version, host, and layer—missing evidence justifies a narrower claim, never certainty. For code changes, reproduce first and follow `06_testing.md`.

## 2. Scene Collection Paths

IDEA logs live under `<globalRoot>/log/<project>_<pathHash>/`, standalone under its `standlone_cli/` subdir (`build/jugg/log` is a compatibility symlink; see `05_utilities.md` for rotation/symlink rules). Prefer preserved ASK AI copies and timestamped `compile_*.log` over mutable `compile_latest.log` shortcuts. `standalone_startup.log` overwrites on the next CLI daemon start; align both Runtime logs when ownership or locks matter.

| Scene evidence | Location / use |
|---|---|
| Compile/deploy logs | `<globalRoot>/log/<project>_<pathHash>/compile_*.log` & `standlone_cli/compile_*.log` (ms timestamps, Java levels, tags). |
| Compile input/output | `build/jugg/build/staging/` & `build/jugg/classpath/{root,apk,libraries}/` (capture before next Run overwrites staging). |
| Project & compile context | `build/jugg/database/project_infos.db/` & `compile_context.db/` (`complete_flag`, `module_builds.json`, `full_build_info.json`). |
| Deploy state | `build/jugg/database/deploy_history.db/`, `database/apk/`, deploy cache, device overlay, installed APK. |
| Host & lock state | `idea.log`, `threadDumps-freeze-*`, `jcmd <pid> Thread.print -l`, `build/jugg/runtime.lock.owner.json`, `~/.jugg/locks/global.lock`. |
| Gradle reader & remote | `{projectDir}/.gradle/jugg/`, `build/jugg/tmp/diff/`; preserve remote Kotlin/Gradle caches before any clean. |

- `[collect_jugg_scene]` Run `tools/collect_jugg_scene.command <projectDir>` before clean, reinstall, data clear, or another Run (`meta/adb_resolution.txt` records ADB selection; use `tools/collect_jugg_scene_prompt.md` if the user lacks this repo). Issue-report ZIPs are redacted/allowlisted bundles (`05_utilities.md`) and never replace an intact local scene.
- `[Standalone remote first hop]` Start at `build/jugg/log/standlone_cli/compile_latest.log` and correlate login, sync, Gradle, and fetch by `RemoteGradleCompileClient` command ID. `Standalone Runtime is non-interactive` means unavailable direct SSH credentials or interactive iFT auth; never ask for plaintext credentials or full env dumps.

## 3. Symptom Routing and Discriminating Evidence

| Symptom | First distinction | Owner / topic |
|---|---|---|
| IDE freeze or startup stall | Align `uiFreezeStarted` / `InvocationEvent has timed out`, Jugg logs, `idea.log`, EDT stacks. A log gap or ConstRef scan alone ≠ Jugg holding EDT. Check `waitCost=` / `Runtime lock contention` owner Runtime, PID, command, job ID, duration. | `IdeaFileChangeMonitor`, `FileChangeManager`, `TaskRunnerManager`; `04_engineering_ide.md`, `03_deploy_const_ref.md` |
| ConstRef cache exception at startup | Check DB rebuild and `fallback to no-op const-ref`. Init failure disables ConstRef for this process without blocking manager creation; later op failures stay local. | `ConstRefEngine`, `ConstRefCacheDatabase`; `03_deploy_const_ref.md` |
| Changes ignored or full Gradle fallback | Compare VFS/Git changed-file registration, `preprocessIncrementalCompile`, history, and compile command before deleting state. | `JuggCompilerHelper`, `DeployFileManager`; `02_compile_core.md` |
| `R` class exists, resource field absent | Verify field in `R$...` and javac/kotlinc classpath order; same-name `R.jar`s can shadow (`compile_r_class_jar` vs `compile_only_not_namespaced_r_class_jar`). | `BaseCompileContext.getGradleRFilePaths()`; `02_compile_source.md`, `04_engineering_project.md` |
| Kotlin `INTERNAL_ERROR` (`Could not find installation home path`) | Check incident compiler and `idea.home.path` for `bin/idea.properties`; preserve original exception when no valid IDE home exists. | `KotlinCompilerHostCompat.ensureIdeaHomePath()`; `02_compile_source.md` |
| Windows Gradle clean cannot delete `R.jar` | Identify handle-owning process first; if Studio holds it after Jugg javac, check `JavaCompilerInvoker` file-manager close. | `JavaCompilerInvoker`; `02_compile_source.md` |
| New Flutter asset ignored | Check pre-filter change detection, Git result, Flutter `inputFiles`/pubspec declarations, and `excludedDirs`. | `FileChangesHandler`, Gradle Flutter reader; `02_compile_core.md`, `04_engineering_project.md` |
| `not gradle compile yet` after upgrade | Inspect `complete_flag`, `module_builds.json` version, `full_build_info.json`, and recovery log; never invent a missing marker. | `CompileContextDb`; `04_engineering_project.md` |
| `Git check after compile is still running` | Debug notice: Run does not wait on unfinished Git follow-up; findings during compile trigger one same-Run recompile, late changes stay pending. | `GitChangesCompileChecker`, `JuggCompilerHelper`; `02_compile_core.md` |
| Slow APK DB initialization | Correlate `database all init finish, cost Xms` with APK size, isolated-parser logs, and `database/apk/` size. | APK parser/DB; `05_utilities.md` |
| `source_files.db` repeatedly rebuilds | Check `database/source_files.rebuild_at` validity/freshness (stamped only after completed rebuild + source-dir update) vs delete errors or cross-Runtime `SQLITE_BUSY`. | `SourceFileManager`, `SourceFileDatabaseSqLiteHelper` |
| Debug output exists, breakpoints fail | `WAITING` is attach readiness, not VM connection; require `Connected to the target VM`, active Debug window, and suspension. | `04_engineering_debug_attach.md` |
| Studio reports `NO_DEPLOYABLE_APP` while app runs | Compare `ideClientPids` + DDMLib logs vs device `pidof` + `run-as`; missing IDE Client does not rule out Direct Overlay; verify restart and `HOT_FIX` / `App restarted`. | `DeployStateManager`, `DirectOverlaySwapTransport`; `03_deploy_core.md` |
| Resource deploy OOM then ZipFS error | Compare APK rewrite heap/byte logs and temp ZipFS path; separate initial OOM from stale filesystem state on later Runs. | `ResourceApkModifier`; `03_deploy_core.md`, `05_utilities.md` |
| System app install/signature/privilege failure | Check device `codePath`, package flags, and certs; default `pm install` never installs into `/system`. | `03_deploy_system_app.md` |
| Windows command output garbles text | Preserve raw bytes before reading replacement chars as source; strict UTF-8/GBK decoding lives in output reader. | `ProcessOutputReader`; `04_engineering_compat.md` |

For Kotlin compiler plugins, shaded `JavaVersion`, worker close, and toolchain errors, route to `02_compile_source.md` with exact exception and logged args (never lump all `INTERNAL_ERROR`s together). For remote Gradle, verify synced source and dry-run inputs before blaming Kotlin.

## 4. Release Obfuscation DEX Discrimination

Verify active variant's actual `minifyEnabled` and matching mapping before blaming obfuscation (stale `outputs/mapping/<variant>/mapping.txt` never proves minify is on). Compare installed/baseline DEX against staging DEX and the actual receiver/reflected type (`02_compile_obfuscation.md`):

| Failure | Distinguishing DEX comparison |
|---|---|
| Annotation/reflection lookup failure | Annotation type descriptors on class/method/field; reflected method presence and visibility. |
| `NoClassDefFoundError` | Class refs in `const-class`, arrays, exception tables, and caller DEX instructions. |
| `IllegalAccessError` / `IncompatibleClassChangeError` | Member access flags, direct/virtual sections, and invocation opcode form. |
| `AbstractMethodError` | Receiver class, mapped signatures, interface default forwarding (`$-CC`/`$DefaultImpls`), D8 variant `minApi`, external superclass chain. |
| `NoSuchMethodError` in Kotlin facade/keep class | R8 synthesized entry name, parameter types, and identity-mapping coverage. |

Neither exception class nor absence of a symbol in one log proves a mapping gap—verify collection scope first.

### 4.7 Intermittent Kotlin IR Lowering (`copyValueParametersToStatic`)

- `[IR lowering triage]` On `BackendException: Exception during IR lowering` with `copyValueParametersToStatic` and `Dispatch receiver type A is not a subtype of B`, preserve remote `build/kotlin/<task>`, `build/tmp/kotlin-classes`, `.gradle/kotlin`, `.kotlin/errors`, and the failing `--info` command **before** any clean.
- `[Isolation ladder]` Verify real source/APK/DEX inheritance and remote-sync completeness first, then run in order: (1) retry exact command unchanged, (2) rerun with `-Pkotlin.incremental=false`, (3) module-level clean.
- `[Decision boundary]` Recovery only with incremental disabled points to corrupted Kotlin incremental state rather than a source-type or Jugg impact-analysis bug; persistent failure after clean or an invalid inheritance chain points elsewhere. Never auto-clean the whole project or broadly retry arbitrary IR errors.

## 5. Observable Verification Closeout

After a fix, verify both the failing path and an unaffected normal path at the actual outcome layer (process restart, VM connection, APK/DEX content, or compile/deploy completion)—a new log line alone is not user-visible proof (`06_testing.md`). Re-apply the counter-evidence gate before closing.

## 8. ROM API Classpath and Isolated Compiler Hang Diagnostics

- `[FrameworkJarDetector]` For ROM `cannot access` / `unresolved supertypes`, inspect `FrameworkJarDetector` compile-vs-runtime path diffs, detection candidates/hits/duration, and actual compiler classpath rather than the removed SDK-last retry; missing runtime metadata disables detection.
- `[KotlinCompilerProcessDiagnostics]` For isolated compiler timeouts/hangs, correlate PID phases, minute-2/4 CPU/output samples, `jcmd`/host stacks, and 10 s cleanup-stalled snapshots. `bytesRead > bytesForwarded` + host `Thread.join`/wait-output supports output-handoff blockage, whereas CPU growth alone proves neither health nor deadlock.
- `[Termination & stack scope]` Termination status is only a request outcome—compare `alive`/`knownDescendants`; unavailable or timed-out stack collection never proves absence of blockage (`02_compile_source.md`).
