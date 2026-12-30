# Jugg AI instructions

## Language and coding requirements

- Write code comments in English; Chinese comments are not allowed. Write current maintainer documentation in English in `docs/ai/`, the sole current knowledge base. Respond in Chinese when the user communicates in Chinese.
- Use sentence case for English UI text (buttons, menus, dialogs, labels, messages); preserve proper names and acronyms (`Jugg`, `Gradle`, `Android Studio`, `APK`, `CLI`, `AI`), and keep action IDs, config keys, and protocol fields unchanged.
- Write new Wiki facts in the English root page first, then sync the `docs/wiki/zh/` mirror in the same task.
- Save new task plans and investigation records in `docs/task/YYYY-MM/` in the reviewer's/user's language; start non-English records with a concise English `Purpose / Decision / Impact` abstract. (Skip creating `docs/task/` for trivial single-file fixes.)
- Keep changes minimal and owned in one place (Occam's razor / YAGNI): avoid speculative abstractions for hypothetical callers, single-implementation interfaces, or unrelated refactoring, but when IDE UI and CLI/MCP (IDEA or Standalone) expose the same capability, consolidate precondition checks, locks, and core execution into one concrete owner in `main/` and keep `idea/` UI, `cmd_line/` wiring, and MCP actions as thin adapters.
- Prefer incremental capability: evaluate local adaptation and invalidation before falling back a module or flow to Gradle; recommend automatic Gradle fallback only when no minimum valid incremental result is possible, stating the failure boundary and scope.
- Follow best-effort and explicit compatibility: contain auxiliary failures locally while preserving the main flow and final exception (never swallow errors or fabricate success); retry only known recoverable errors at most once; gate compatibility logic with explicit triggers and read old data compatibly when deterministic.
- Prefix interface names with `I` and name default implementations without `I` (`IDeployHistoryManager` / `DeployHistoryManager`). In Kotlin, prefer non-null types and optional parameters over new overloads (only declare defaults that some caller omits).
- Use `JuggLogger`: never use `error`; `warn` = unexpected user-visible failure, `info` = key user-visible flow, `debug` = log-file diagnostics, `trace` = switch-gated high-frequency logs. Wrap long log calls only at `+`, indent continuation lines 8 spaces relative to the call, and keep the exception on the last message line:
  ```kotlin
  logger.warn("message bla bla bla" +
          "details", exception)
  ```

## Testing and verification

- [06_testing.md](docs/ai/06_testing.md) is the sole authority for verification evidence, test-value gate, L0–L3 layers, TDD, and test ownership; read it before adding or changing tests.
- Never run unfiltered `:main:test` or `:idea:test`; use targeted `--tests` or `./gradlew :idea:compileKotlin`.
- Obtain failure evidence first and apply the test-value gate before adding automated tests. Never add test-only `provider`/`supplier`/`factory`/`override` lambdas or seams to production code.

## Commit and PR conventions

- After passing required verification, commit only the current task's changes by default before finishing your reply unless asked not to; never commit unverified or failing changes.
- Commit only the current task's exact paths while preserving unrelated modified, untracked, and staged files elsewhere (never sweep in or unstage other files, and never use blanket staging). Unrelated changes in other files—including staged ones—do not block committing; verify the resulting commit contains only this task's files. Skip committing and explain why only if unrelated edits exist in the same touched files.
- Write English commit titles as `[prefix][module] subject` (adjacent tags, each once, lowercase subject, no trailing period) describing the user scenario and observable outcome (`[bugfix]` usually `fix <problem> when/after/for <scenario>`). Add a body after a blank line only if the title cannot cover cause and implementation.
- Prefixes: `[bugfix]`, `[feature]`, `[optimize]` (observable improvement to already-correct behavior; not repo build optimization), `[refactor]`, `[docs]`, `[test]`, `[other]`.
- Modules (functional domain, not Gradle module): `[compile]`, `[native build]`, `[dependency incremental]`, `[kmp opt-in]`, `[hilt]`, `[project]`; `[deploy]`, `[system app]`, `[custom install]`; `[ide]`, `[settings]`, `[compat]`, `[mcp]`, `[cli]`, `[ci]`, `[agent]`, `[diagnostics]`; `[build]` (repo build/CI/packaging), `[release]`, `[test suite]`, `[wiki]`, `[docs]`, `[repo]`.
- Pull requests: follow [CONTRIBUTING.md](CONTRIBUTING.md) and `.github/PULL_REQUEST_TEMPLATE.md` (default target `main`, branch `<type>/<topic>`, include a `docs/task/YYYY-MM/` plan except release merges).

## Issues and runtime investigation

- GitHub Issue URLs (`https://github.com/{owner}/{repo}/issues/{number}`): run `python3 tools/fetch_github_issue.py <url>` first (pass tokens only via `GITHUB_TOKEN` env; fall back to Browser if it fails; never invent contents).
- GitHub Actions / PR / Commit URLs: prefer local `gh` CLI (e.g., `gh run view --log`, `gh api`, `gh pr view`) when available; fall back to Browser if unavailable or it fails.
- Plugin runtime/compile/deploy failures: follow [09_plugin_runtime_debug.md](docs/ai/09_plugin_runtime_debug.md) and inspect the original incident logs (ASK AI snapshot or failure window from `{projectDir}/build/jugg/log/compile_latest.log`), not a later Run's latest log.

## Knowledge-base routing (inline map & tiered reading)

Use tiered reading to avoid loading unneeded documentation while still catching cross-file traps:

- **Tier 1 (localized edit)**: for single-file fixes, UI copy tweaks, or already-located logic not crossing module/Host/cache/lock boundaries, inspect source directly; run `rg -in "<symbol>" docs/ai/` if you hit an unfamiliar constraint or error.
- **Tier 2 (cross-module, core domain, tests, or debugging)**: read ONLY the 1–2 relevant `docs/ai/*.md` pages below before editing or diagnosing — even when the user names an external Android project path, because build/DEX/`R` errors often involve Jugg incremental compilation. Verify all claims in code (code takes precedence). Open [99_index.md](docs/ai/99_index.md) or [98_code_map.md](docs/ai/98_code_map.md) only when the inline map below is insufficient.

| Domain | Read (`docs/ai/`) | Primary owners & hard boundary |
|---|---|---|
| Compile core / fallback / Flutter-C++ | `02_compile_core.md` | `JuggCompilerHelper`, `JuggCompiler`, `ExternalBuildCompiler` (source error fails Run; `needFallback` can be device state) |
| Java / Kotlin / KMP / D8 / Hilt / APT | `02_compile_source.md`, `02_compile_annotations.md` | `SourceCompiler`, `KotlinCompilerInvoker`, `DexCompiler`, `FrameworkJarDetector`, `JuggAptCompiler` |
| Resources / AAPT2 / DataBinding / Manifest / R8 | `02_compile_resource.md`, `02_compile_aapt2_{inclink,build}.md`, `02_compile_{databinding,manifest,obfuscation,custom_ui}.md` | `ResourceOverlayCompiler`, `DexMinifyCompiler` (Compose skips AAPT2; `ClassMinifyCompiler` unused) |
| Deploy / Direct Overlay / Native SO / System App | `03_deploy_core.md`, `03_deploy_{complete,system_app}.md`, `03_runtime_jvmti.md` | `JuggDeployerHelper`, `DeployStateRecover`, `NativeSandboxWriter`, `jvmti_agent/` (only success advances history; delete != remove overlay; ARM-only JVMTI) |
| ConstRef & Effect Analysis | `03_deploy_const_ref.md`, `03_deploy_data_generator.md` | `ConstRefEngine` (best-effort, never blocks compile), `DeployDataGenerator` |
| Project Model & Gradle Reader | `04_engineering_project.md` | `GradleProjectInfoReader`, `JuggProjectInfoMerger` (merged info is memory-only; `gradle/script` must pass Kotlin DSL 1.x & `allWarningsAsErrors`; Groovy 4 drops boxed `is*()`) |
| IDE Lifecycle, RunConfig & Debug | `04_engineering_ide.md`, `04_engineering_debug_attach.md` | `JuggManager`, `JuggRunningTask`, `IdeaCliRunConfigurationManager`, `JuggLoader` (ClassLoader boundary) |
| AS Compat, Stubs, Standalone & CI | `04_engineering_compat.md` | `deploy_compat/`, `StandaloneProjectRegistry`, `cmdline/ci/` (**CLI != CI**: never read CI to infer CLI or generalize CI-only bugs into shared readers) |
| Shared Paths, Locks, Cache Copy & Hot Update | `05_utilities.md` | `JuggPathManager`, `ExecutionLockManager` (strict leaf `global.lock`), `CompileCacheCopier`, `JuggHotUpdateManager`, `JuggServer` |
| Testing, E2E & AndroidTest | `06_testing.md`, `06_e2e_testing.md`, `06_android_test.md` | Sole testing authority; `tools/e2e/run_e2e.py`, `IdeE2eServer`, `TestLauncher` |
| MCP & `jugg` CLI / UI Verify | `08_mcp_design.md`, `08_mcp_tools_list.md`, `08_cli_tools_list.md`, `08_mcp_layout_verify_design.md` | `McpToolRegistry` (check process `tools/list`, not source existence; no `uiautomator` fallback) |
| Runtime Investigation | `09_plugin_runtime_debug.md` | Original incident logs + counter-evidence gate before conclusions |
| Wiki & AI Docs Maintenance | `10_wiki_{architecture,authoring}.md`, `97_maintenance_manual.md` | `validate_wiki.py`, `tools/check_ai_docs.py` |

## Response & documentation workflow

1. **Execute and respond**: commit verified changes per `Commit and PR conventions` before finishing. For read-only external Android investigations under [local-agent-investigation-guide.md](.agents/skills/issue-handler/references/local-agent-investigation-guide.md), use that guide's format; for all other tasks, end with this exact checklist (list every `docs/ai/` doc actually read under `Basis`; omit meaningless `N/A` entries):
   ```text
   ### 📋 Task execution checklist
   - Basis: [documents actually read; key code, logs, or other location evidence]
   - Verification: [failure evidence; test-value judgment; test owner/layer or alternative verification; final result]
   - Documentation: [synchronized content and consistency checks / no functional or architectural change]
   - Commit: [commit hash + message / no changes produced]
   ```
2. **Update docs when needed**: after code changes, sync affected durable facts in `docs/ai/` (follow [97_maintenance_manual.md](docs/ai/97_maintenance_manual.md) and run `python3 tools/check_ai_docs.py`; keep single-file reasons in English code comments) and affected user pages in [docs/wiki](docs/wiki).
