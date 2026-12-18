# AI Knowledge-Base Maintenance Manual

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Purpose and Placement Gate

`docs/ai/` is not a prose retelling of code. Keep only information that passes at least one test:
1. **Cross-file navigation**: core entry classes, state owners, or main failure-recovery first hops.
2. **Cross-file contracts & state handoffs**: flows spanning multiple files/modules/Hosts/processes, non-reorderable steps, or state persisted across runs.
3. **Hidden constraints & external realities**: AS/Gradle/JDK/OS/AOSP quirks, negative design boundaries ("never do X"), known pitfalls where AI repeatedly misdiagnoses, or diagnostic evidence boundaries.

Placement decision (apply in order):
- **Enforce in code/tests/scripts first**: if types, assertions, or static checks can prevent a mistake, prefer code over prose.
- **Single-file local reason -> English code comment**: if the reason is confined to one file and non-obvious, comment beside the owning code; if the code is already clear, omit prose altogether.
- **Cross-file / external / diagnostic rule -> `docs/ai/` once**: state each constraint once in its primary topic page and link elsewhere instead of duplicating.

Remove or compress: redundant `§2 Core Source Index` tables duplicating `98_code_map.md`, single-file ASCII flowcharts or `when`/if-else paraphrases, parameter/constant/test-name dumps readable in one file, and date-framed history ("since 2026-XX").

## 2. Structure, Anchors, and Static Budgets

- Put durable constraints and pitfalls in crisp 1–2 sentence bullets starting with an exact ASCII code anchor (``- `[ClassOrSymbol]` ...``) so `rg -in` hits them directly.
- Show actual caller-to-callee order in call chains; label conceptual output order separately as data flow. Include only cross-file/stage/state transitions.
- **Run `python3 tools/check_ai_docs.py` after editing `docs/ai/`**. Budgets enforced automatically:
  - English-only (zero Chinese characters in `docs/ai/*.md`).
  - Token budgets (`o200k_base`): `00_overview.md <= 800`, `99_index.md <= 1,800`, `98_code_map.md <= 2,800`, `97_maintenance_manual.md <= 1,800`, topic docs `<= 3,400`.
  - Max single line length `<= 520` chars (no prose walls packed into table cells).
  - No duplicate `## ` headings within a file; every topic file indexed in `99_index.md`.

## 3. Diagnostic Boundaries and Counter-Evidence Gate

For aggregated user-visible errors, logs, or states, record cross-version interpretation boundaries rather than one historical incident narrative:

| Observation | What it proves | What it does NOT prove | Next discriminating evidence |
|---|---|---|---|
| Wrapper error or aggregated state | The classification made by its producer | An unobserved lower-level root cause | Producer code, raw input, lower-level state, or stack trace |

- Distinguish raw evidence, derived state, and conclusions. "Absent from log" proves nothing unless collection and search scope are verified.
- Investigation topics require a minimal **counter-evidence check**: state the leading hypothesis, observable evidence that would refute it, conflicting signals already seen, and the applicability boundary. If direct evidence is missing, report confirmed facts, inference chain, and missing evidence.

## 4. Safe Update & Rewrite Process

1. Verify every affected claim against current code before editing; keep unverified claims with uncertainty noted rather than silently deleting them.
2. Before removing or compressing existing content, account for every distinct fact and useful method-level first hop: retained here, already covered in a named `docs/ai/` page, moved to an English code comment, or disproved by code. Audit diagnostic meanings and verification prerequisites separately from navigation entries.
3. Sync `99_index.md` / `98_code_map.md` / `AGENTS.md` inline map if a topic, entry class, or boundary changes.
4. Verify with `python3 tools/check_ai_docs.py` and `git diff --check`.

## 5. Integrating Documentation From Another Branch

Before merging a branch into `develop/4.0` (and again after resolving merges), run:
`python3 tools/check_english_first_diff.py --base <base-commit> --head <candidate-tip> --report /tmp/jugg-language-review.md`

- Review every reported row against **both** branches and current code. Promote verified durable facts into the matching English `docs/ai/` topic; do not overwrite a branch's unique new facts with an older translation.
- For bilingual Wiki pages, edit the English root first and sync `docs/wiki/zh/` in the same integration.
- New non-English `docs/task/YYYY-MM/` records keep the reviewer's language and start with a concise English `Purpose / Decision / Impact` abstract; archived `docs/task/` and `docs/superpowers/` records are historical evidence, not current authority.
- Mark unimplemented proposals or claims lacking current code evidence as unresolved rather than normative.
