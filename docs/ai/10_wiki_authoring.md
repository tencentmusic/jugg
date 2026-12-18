# Wiki Article Authoring

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

English pages under `docs/wiki/` are the content source; `docs/wiki/zh/` is a strict Chinese mirror. For site routing, builds, and publication, see `10_wiki_architecture.md`.

## 1. Audience and Page Roles

Wiki pages address ordinary Android developers using observable terms (Gradle tasks, APK/DEX/resources, Jugg settings, logs, UI, fallback, restart, reinstall). **Never include source indexes, internal package/class/method names, or maintainer-only debugging steps** (those belong in `docs/ai/`). `docs/wiki/dev/elements-demo.md` is a syntax reference only, never a template for official pages.

| Directory | Reader question | Primary content |
|---|---|---|
| `concepts/` | Why does this mechanism exist and how does Jugg keep it correct? | Cause, minimal working model, Jugg mechanism, state/timing, costs, boundaries (no support matrix or how-to steps). |
| `capabilities/` | Is this change supported and what happens? | Scope, trigger -> visible result, prerequisites, fallback/degradation (link to `concepts/` instead of repeating mechanism). |
| `guide/` | What should I do now? | Ordered operation, decision, and recovery steps. |
| `troubleshooting/` | Where should I look next for this symptom? | Observable evidence and first discriminating action (log keyword, setting, result—not a source file). |

## 2. Content, Link, and Markdown Rules

- `[Cross-directory links]` Link matching `guide/`, `concepts/`, and `capabilities/` pages bidirectionally (full triangle when all three exist); directory homepages provide cross-directory entry points. Overview-to-child or background links need no reverse link. Verify reverse links and resolved paths after edits.
- `[Standalone & clear subjects]` Put a standalone opening paragraph between H1 and the first H2; child pages must stand alone without reading their parent. When stating Jugg reuses/replaces/bypasses/takes over a mechanism, name the mechanism, original owner, and Jugg's decision/fallback; repeat concrete actors when subjects switch. Use content-specific headings.
- `[Unsupported vs ignored vs processed]` Distinguish **unsupported** (fails or falls back), **ignored** (leaves old state; for ignored deletions state what remains and what was skipped before suggesting a full build—suggesting a full build does not prove auto-fallback), and **processed** (needs restart/reinstall). State variant, device, toolchain, and timing prerequisites; cite measured costs only with evidence.
- `[Frontmatter]` Official pages use `title`, `description`, `status` (`draft`/`active`/`deprecated`), and `tags`. `status`, `tags`, and dev `visibility: dev` are editorial metadata, **not** publication gates (`config.mts` `srcExclude` controls exclusion). Preserve titles/H1 unless intentionally renaming or fixing a role mismatch.
- `[VitePress 1.6.4 Markdown]` One H1 per page, meaningful image alt text, inline code for commands/config/artifacts/log keywords/flags, and `[[toc]]` only on long pages. Avoid replacing searchable text/tables/code with screenshots; keep raw HTML rare and verify mobile rendering.
- `[GitHub Alerts]` Use only `NOTE`, `TIP`, `IMPORTANT`, `WARNING`, `CAUTION`. Put custom titles on the marker line (`> [!WARNING] Cache consistency`); bold text on the next line renders as body text, not a title.

## 3. English-First Mirror and Terminology

- `[Mirror parity]` Stripped of `zh/`, English and Chinese Markdown paths must match identically, including `dev/`. Add, delete, move, or rename both locales in the same diff. Edit English facts/structure/links first, then translate Chinese from the reviewed English source (purely linguistic fixes with unchanged facts/routes/links may touch one locale).
- `[Structural fidelity]` Mirror page type, section order, table rows, alerts, code blocks, nav/sidebar route order, and Related pages. Translate `title`, `description`, H1, prose, and nav labels; keep `status`, `tags`, `visibility`, commands, flags, paths, config values, log keywords, and literal UI strings identical.
- `[Style & glossary]` Use American English, sentence case for EN headings, and `docs/wiki/reference/glossary.md` + `docs/wiki/zh/reference/glossary.md`. Chinese prose must never add, drop, reorder, or weaken an English fact. Glossary column exception: EN uses `Term / Meaning`; ZH uses `Chinese term / English term / meaning` (`-` if no Chinese term) with identical entry sets, order, and meaning.

## 4. Verification Before Finishing

1. Compare English against current code/product behavior, then review the Chinese mirror against English (frontmatter, headings, tables, alerts, links, and boundaries).
2. Run checks:
   - Repo root: `python3 .agents/skills/wiki-writer/scripts/validate_wiki.py` (checks path mirrors, configured routes, nav/sidebar order, relative links; does **not** verify translation accuracy).
   - `docs/wiki/`: `npm run build`, `npm run check:homepage` (homepage changes), and `JUGG_WIKI_DEV=true npm run build` (dev showcase changes).

## 5. Related Documents

- `10_wiki_architecture.md` — route mirrors, dev gating, local preview, and GitHub Pages publication.
- `97_maintenance_manual.md` — maintainer knowledge-base placement rules.
