# Jugg AI instructions

## Language and coding requirements

- Write code comments in English; Chinese comments are not allowed. Write current maintainer documentation in English in `docs/ai/`, the sole current knowledge base. Respond in Chinese when the user communicates in Chinese.
- Use sentence case for English UI text (buttons, menus, dialogs, labels, messages); preserve proper names and acronyms (`Jugg`, `Gradle`, `Android Studio`, `APK`, `CLI`, `AI`), and keep action IDs, config keys, and protocol fields unchanged.
- Write new Wiki facts in the English root page first, then sync the `docs/wiki/zh/` mirror in the same task.
- Save new task plans and investigation records in `docs/task/YYYY-MM/` in the reviewer's/user's language; start non-English records with a concise English `Purpose / Decision / Impact` abstract.
- Keep changes minimal and scoped to the actual behavior owner (Occam's razor / YAGNI): avoid speculative abstractions, single-implementation interfaces, or unrelated refactoring in a bug fix.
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
- Stage exact paths (`git add -- <paths>`); never use `git add -A` or `git add .`. Unrelated modified or untracked files elsewhere do not block committing; skip committing and explain why only if unrelated staged changes or unrelated uncommitted edits exist in touched files.
- Write English commit titles as `[prefix][module] subject` (adjacent tags, each once, lowercase subject, no trailing period) describing the user scenario and observable outcome (`[bugfix]` usually `fix <problem> when/after/for <scenario>`). Add a body after a blank line only if the title cannot cover cause and implementation.
- Prefixes: `[bugfix]`, `[feature]`, `[optimize]` (observable improvement to already-correct behavior; not repo build optimization), `[refactor]`, `[docs]`, `[test]`, `[other]`.
- Modules (functional domain, not Gradle module): `[compile]`, `[native build]`, `[dependency incremental]`, `[kmp opt-in]`, `[hilt]`, `[project]`; `[deploy]`, `[system app]`, `[custom install]`; `[ide]`, `[settings]`, `[compat]`, `[mcp]`, `[cli]`, `[ci]`, `[agent]`, `[diagnostics]`; `[build]` (repo build/CI/packaging), `[release]`, `[test suite]`, `[wiki]`, `[docs]`, `[repo]`.
- Pull requests: follow [CONTRIBUTING.md](CONTRIBUTING.md) and `.github/PULL_REQUEST_TEMPLATE.md` (default target `main`, branch `<type>/<topic>`, include a `docs/task/YYYY-MM/` plan except release merges).

## Issues and runtime investigation

- GitHub Issue URLs (`https://github.com/{owner}/{repo}/issues/{number}`): run `python3 tools/fetch_github_issue.py <url>` first (pass tokens only via `GITHUB_TOKEN` env; fall back to Browser if it fails; never invent contents).
- Plugin runtime/compile/deploy failures: follow [09_plugin_runtime_debug.md](docs/ai/09_plugin_runtime_debug.md) and inspect the original incident logs (ASK AI snapshot or failure window from `{projectDir}/build/jugg/log/compile_latest.log`), not a later Run's latest log.

## Mandatory AI workflow

**Complete steps 1 and 2 before reading code or using Edit/Write tools** — even when the user names an external path (e.g. `AndroidStudioProjects/`), because build, dex, or `R` errors may involve Jugg incremental compilation. Commit verified changes per `Commit and PR conventions` before outputting the step 3 checklist.

1. **First read in a new session**: [00_overview.md](docs/ai/00_overview.md) and [99_index.md](docs/ai/99_index.md).
2. **Locate and verify**: find paths/owners in [98_code_map.md](docs/ai/98_code_map.md), read only the relevant topic from `99_index.md` (never the whole knowledge base), and verify API/behavior claims in source code.
3. **Execute and respond**: for read-only external Android investigations under [local-agent-investigation-guide.md](.agents/skills/issue-handler/references/local-agent-investigation-guide.md), use that guide's format; for all other tasks, end with this exact checklist (record the resulting commit hash/message or skip reason under `Commit`; list every doc read in steps 1–2 under `Basis`; omit meaningless `N/A` entries):
   ```text
   ### 📋 Task execution checklist
   - Basis: [documents actually read; key code, logs, or other location evidence]
   - Verification: [failure evidence; test-value judgment; test owner/layer or alternative verification; final result]
   - Documentation: [synchronized content and consistency checks / no functional or architectural change]
   - Commit: [commit hash + message / no changes produced]
   ```
4. **Update docs when needed**: after code changes, sync affected durable facts in `docs/ai/` (read [97_maintenance_manual.md](docs/ai/97_maintenance_manual.md) when editing `docs/ai/`; keep implementation-local reasons in English code comments) and affected user pages in [docs/wiki](docs/wiki).
