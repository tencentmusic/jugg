# Wiki Architecture and Publication Boundaries

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope and Owners

`docs/wiki/` is the VitePress source root for Jugg user documentation. This page owns route mirrors, dev-only gating, local/CI verification, Pages publication, crawl/redirect behavior, and download-asset link contracts. For authoring and translation rules, see `10_wiki_authoring.md`.

| Boundary | Owner |
|---|---|
| Scripts & locked dependencies | `docs/wiki/package.json`, `docs/wiki/package-lock.json` |
| Routes, locales, dev gate, analytics | `docs/wiki/.vitepress/config.mts`, `theme/index.ts`, `theme/NotFound.vue` |
| Mirror, link, nav & built-route checks | `.agents/skills/wiki-writer/scripts/validate_wiki.py` |
| Homepage render, redirects, IndexNow | `docs/wiki/scripts/` (`check-homepage-render.mjs`, `generate-redirects.mjs`, `redirect-rules.mjs`, `redirect-rules.test.mjs`, `submit-indexnow.mjs`) |
| Pages deploy & linked Release assets | `.github/workflows/` (`wiki-pages.yml`, `release.yml`, `canary.yml`, `dev.yml`) |

## 2. Route, Gating, Analytics, and Redirect Invariants

- `[EN root / zh/ mirror]` English pages live at root routes and Chinese mirrors under `/zh/`. Stripped Markdown path sets and `config.mts` nav/sidebar trees must match in hierarchy and order (`cleanUrls: true` omits `.html`).
- `[zh/articles/]` `config.mts` escapes bare HTML-like tokens and normalizes legacy relative image sources **only** for historical `zh/articles/`; generic Markdown pages do not share this transform.
- `[Dev-only gating]` `docs/wiki/dev/` and `docs/wiki/zh/dev/` are excluded from production by path-based `srcExclude` in `config.mts`—**not** by `visibility: dev` frontmatter. `vitepress dev` or `JUGG_WIKI_DEV=true` includes them; never set `JUGG_WIKI_DEV=true` on publication builds. Keep EN/ZH dev paths mirrored.
- `[GA4 measurement ID]` Hardcoded in **three** files (`config.mts`, `theme/index.ts`, `theme/NotFound.vue`); update all three together. Head script sets `window.__juggGaConfigured` and skips `404 | Jugg Wiki`; `NotFound.vue` initializes GA4 if unconfigured and sends `page_not_found` only when `resolveRedirect()` returns `null`; theme callback skips initial load and redirectable 404s.
- `[Static & dynamic redirects]` Post-build `generate-redirects.mjs` emits `STATIC_REDIRECTS` from `redirect-rules.mjs` (including `zh/` mirrors of EN shorthand rules) without overwriting existing pages. Both `theme/index.ts` and `NotFound.vue` call `resolveRedirect()` with site base; `stripTrailingSlash` applies to 404 context only so HTTP 200 directory indexes stay intact.
- `[Inline 404 redirect]` `transformHead` injects synchronous `buildInlineNotFoundRedirectScript()` only for `pageData.isNotFound`, preventing a 404 flash before client JS loads and omitting bogus canonical/`hreflang` tags.

## 3. Local and CI Verification Commands

Run npm commands in `docs/wiki/` after `npm ci`, and Python/node checks from repo root:

| Check | Command | What it proves (and does not prove) |
|---|---|---|
| Local dev server | `npm run dev` | Live preview including `dev/` showcase. |
| Production build & preview | `npm run build`, `npm run preview` | Builds `.vitepress/dist/` with base `/`; does **not** prove mirror/order parity. |
| Homepage regression | `npm run check:homepage` | Production build + EN/ZH homepage asset/CSS checks (run in CI). |
| Dev acceptance build | `JUGG_WIKI_DEV=true npm run build` | Dev-only build check; never publish this output. |
| Mirror & link validator | `python3 .agents/skills/wiki-writer/scripts/validate_wiki.py` | Checks EN/ZH path mirrors, nav/sidebar order, configured routes, and relative links (add `--expect-html-route`, `--expect-removed-route`, `--expect-html-text` after a build). Does **not** build, verify homepage render, or judge translation accuracy. |
| Redirect invariants | `node --test docs/wiki/scripts/redirect-rules.test.mjs` | Verifies static/dynamic redirect rules. |
| IndexNow dry run | `INDEXNOW_ALL=true node docs/wiki/scripts/submit-indexnow.mjs --dry-run` | Verifies IndexNow payload without sending requests. |

## 4. Publication, Crawl/AI Index, and Release-Asset Links

- `[wiki-pages.yml]` Triggers on `main` (`docs/wiki/**` or workflow changes) + manual dispatch. Runs `npm ci` + `npm run check:homepage` with `JUGG_WIKI_BASE=/jugg/`, deploys `.vitepress/dist/` to `https://tencentmusic.github.io/jugg/`. Never hardcode `/jugg/` into `config.mts` (breaks local `/` builds). Verify both Actions jobs and load `/jugg/`, `/jugg/zh/`, and one body route per locale.
- `[Release-asset download contract]` Wiki install links must target **GitHub Release assets**, never Pages or expiring Actions artifacts:
  - `release.yml`: builds official version tags reachable from `main` matching `build.gradle` (excludes rolling tags).
  - `canary.yml` (manual-only): updates fixed `canary-nightly` ZIP/SHA-256 Release assets when HEAD differs (14-day workflow artifact is debug-only; mark Canary as potentially unverified).
  - `dev.yml` (daily schedule + manual): updates fixed `dev-latest` assets separately from Wiki deployment.
- `[public/ crawl & AI files]` `public/robots.txt`, `llms.txt`, `install.sh`, and `install.ps1` copy unchanged to build root (`/` locally, `/jugg/` on GitHub Pages). Crawlers read host-root `/robots.txt` only, so a project copy cannot govern `tencentmusic.github.io`. `llms.txt` is a concise EN/ZH paired retrieval index (`rel=describedby` follows `JUGG_WIKI_BASE`; not access control or version/perf table copy).
- `[submit-indexnow.mjs]` Runs after Pages deploy: submits added/modified/deleted public Markdown routes (excluding dev). Manual dispatch, new/replaced key, or unreachable pre-push commit submits all public routes. Includes `keyLocation` under `/jugg/`; HTTP 200/202 means accepted (not indexed); only `SiteVerificationNotCompleted` retries once after 60s; failure stays visible while Pages stays live. Backend hosting uses a separate site/key.

## 5. Diagnostic Start Points

| Observation | Inspect first |
|---|---|
| Missing locale route or order mismatch | EN/ZH Markdown paths, `config.mts` nav/sidebar pair, `validate_wiki.py`. |
| Local works but Pages assets 404 | `JUGG_WIKI_BASE=/jugg/`, built `/jugg/assets/` URLs, workflow artifact. |
| Dev showcase leaks into production | Build-time `JUGG_WIKI_DEV` and `config.mts` `srcExclude` (not frontmatter). |
| Homepage component renders as raw text | `check-homepage-render.mjs` and built homepage asset. |
| SPA navigation missing in GA4 | `theme/index.ts` route callback and GA ID across all 3 owners. |
| Download link breaks after workflow run | Confirm target is a Release asset and workflow published the fixed filename. |

## 6. Related Documents

- `10_wiki_authoring.md` — user-facing authoring, English-first mirror, and terminology rules.
- `97_maintenance_manual.md` — maintainer knowledge-base placement rules.
