# Wiki Architecture and Publication Boundaries

> Last verified: 2026-12-17
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope and Owners

`docs/wiki/` is the VitePress source root for Jugg's user documentation. This page records site routing, local verification, and publication constraints. Article content and English-first mirroring rules are in `10_wiki_authoring.md`.

| Boundary | Owner |
|---|---|
| Scripts and locked dependencies | `docs/wiki/package.json`, `docs/wiki/package-lock.json` |
| Routes, locales, assets, dev exclusion, analytics | `docs/wiki/.vitepress/config.mts`, `docs/wiki/.vitepress/theme/index.ts`, `docs/wiki/.vitepress/theme/NotFound.vue` |
| Mirror, link, nav, and built-route checks | `.agents/skills/wiki-writer/scripts/validate_wiki.py` |
| Rendered home-page regression | `docs/wiki/scripts/check-homepage-render.mjs` |
| Pages build and deployment | `.github/workflows/wiki-pages.yml` |
| Plugin download assets linked from Wiki | `.github/workflows/release.yml`, `.github/workflows/canary.yml`, `.github/workflows/dev.yml` |

## 2. Route and Content Model

English pages use root routes, and their Chinese mirrors use `/zh/`. After stripping `zh/`, Markdown path sets must match. `config.mts` defines separate English and Chinese navigation/sidebar trees that should preserve the same route hierarchy and order. `validate_wiki.py` compares route order after locale-prefix removal, checks configured routes and relative links, and can assert built routes or text when given expectation flags. A passing default validator establishes those structural checks, not translation equivalence of the prose. The site's `cleanUrls: true` means links use page routes without `.html`.

`config.mts` also treats historical `zh/articles/` content specially: bare HTML-like tokens are escaped and older relative image sources are normalized during Markdown rendering. This is scoped to Chinese historical articles; a generic Markdown change should not be inferred to share that behavior.

Development showcase pages live under `docs/wiki/dev/` and `docs/wiki/zh/dev/`. `JUGG_WIKI_DEV=true` or `vitepress dev` adds their nav/sidebar entries and disables production `srcExclude`; ordinary builds exclude `dev/**` and `zh/dev/**`. The demo pages carry `visibility: dev` frontmatter as an authoring convention, but the build gate is their path plus `config.mts`, not a frontmatter parser. Keep English/Chinese dev paths mirrored. An accidental `JUGG_WIKI_DEV=true` on a publication build can include those pages.

GA4's measurement ID appears in `config.mts`, `theme/index.ts`, and `theme/NotFound.vue`; if the ID changes, update all three owners. The head script initializes normal pages and sets `window.__juggGaConfigured`, skipping `404 | Jugg Wiki` so redirected 404 landings do not emit a 404 page view. `NotFound.vue` initializes GA4 if unconfigured and sends `page_not_found` only when `resolveRedirect()` returns `null`. The theme's client-side route callback skips the initial callback and redirectable 404 routes, then tracks later VitePress navigation.

## 3. Local and CI Verification

Run npm commands from `docs/wiki/` after `npm ci`. `npm run dev` serves source pages and includes the dev showcase. `npm run build` produces `.vitepress/dist/` with the default local base `/`; `npm run preview` serves that already-built output. `npm run check:homepage` performs a production build and then checks the rendered English/Chinese home-page assets and CSS assumptions. `JUGG_WIKI_DEV=true npm run build` is a development-only acceptance build, not a publication artifact.

For content or route changes, use `.agents/skills/wiki-writer/scripts/validate_wiki.py` from the repository root to check mirrors, navigation order, source links, and configured routes. Pass its `--expect-html-route`, `--expect-removed-route`, or `--expect-html-text` options after a build when checking a route migration; it does not build the site itself. A green VitePress build alone does not establish locale mirror or route-order consistency. A green validator alone does not establish that the home-page components rendered correctly, which is why CI runs `check:homepage`.

## 4. Publication and Download Boundaries

`wiki-pages.yml` runs on `main` when `docs/wiki/**` or the workflow changes, and supports manual dispatch. Its build job runs `npm ci` and `npm run check:homepage` under `docs/wiki/` with `JUGG_WIKI_BASE=/jugg/`, uploads `.vitepress/dist/`, and the dependent job deploys it through GitHub Pages. The configured public project-site path is `https://tencentmusic.github.io/jugg/`. Local builds intentionally use `/`; hardcoding `/jugg/` into VitePress config would break their asset URLs. For a publication check, inspect both Actions jobs and load root, `/zh/`, and one body route per language with assets under `/jugg/`.

Wiki installation links point to GitHub Release assets, not Pages or expiring Actions artifacts. Official `release.yml` builds a version tag only when its commit is reachable from `main` and its version matches `build.gradle`; rolling Canary and Dev tags are excluded. `canary.yml` publishes `canary-nightly` only when the triggered ref's HEAD differs from the published tag, replacing the fixed Canary ZIP/SHA-256 Release assets. Its workflow artifact has 14-day retention and is for build investigation; the Wiki's Canary link uses the stable Release asset URL. `canary.yml` is manual-only; `dev.yml` also runs on a daily schedule when the branch has unpublished commits and supports manual dispatch. Its rolling assets remain separate from Wiki deployment. The Dev workflow updates fixed `dev-latest` assets. A download-page change should preserve the distinction between official versioned releases and rolling prereleases and identify Canary as potentially unverified.

After successful Pages deployment, `submit-indexnow.mjs` validates the public key and submits added/changed/deleted Markdown routes, excluding dev routes. Manual dispatch or a new key submits all public routes. Project-site requests include `keyLocation` under `/jugg/`; HTTP 200/202 means accepted, not indexed. Only `SiteVerificationNotCompleted` gets one delayed 60-second submission retry; final failure remains visible although Pages already deployed. Use `INDEXNOW_ALL=true node docs/wiki/scripts/submit-indexnow.mjs --dry-run` locally without sending requests.

## 5. Diagnostic Start Points

| Observation | Inspect first |
|---|---|
| One locale route is missing | Mirror Markdown path, `config.mts` nav/sidebar pair, then `validate_wiki.py` output. |
| Local page works but Pages assets fail | `JUGG_WIKI_BASE`, generated `/jugg/assets/` references, and the workflow build artifact. |
| Dev showcase appears in production | `JUGG_WIKI_DEV` at build time and `srcExclude`; frontmatter alone does not exclude it. |
| Home page builds but a component displays as code | `check-homepage-render.mjs` and the built home-page page asset. |
| SPA navigation is absent from analytics | Theme route callback and GA ID in both config and theme. |
| Download link disappears after a workflow run | Verify it targets a Release asset and that the corresponding release workflow published the expected fixed filename. |

## 6. Related Documents

- `10_wiki_authoring.md` — article content, bilingual mirror, and writing rules.
- `97_maintenance_manual.md` — current knowledge-base maintenance and placement rules.

## 10. Crawl and AI index publication

public/robots.txt, public/llms.txt, public/install.sh, and public/install.ps1 copy unchanged to build root. Root hosting serves /robots.txt, /llms.txt, /install.sh, and /install.ps1; GitHub Pages project hosting serves them under /jugg/ (for example /jugg/install.sh and /jugg/install.ps1). Crawlers read only host-root robots, so a project copy cannot govern tencentmusic.github.io; host-root maintainers must merge rules without overriding other projects. Root backend hosting can use the file directly. Public docs/assets remain crawlable; dev paths cover root and /jugg prefixes and production srcExclude still removes dev pages.

llms.txt is a concise Markdown retrieval index with paired English/Chinese public HTML routes, product summary/boundaries and optional external entries. It is not access control, indexing/recommendation proof, or a copy of version/performance tables. rel=describedby follows JUGG_WIKI_BASE; index links align with existing GitHub Pages canonical/sitemap routes. Check paired order/meaning, real targets, root and /jugg builds.

IndexNow main pushes submit changed added/modified/deleted public Markdown URLs, excluding dev-only. New/replaced key or manual Pages run submits all public routes. Unreachable pre-push commit after rewritten history falls back to full submission. HTTP 200/202 means request acceptance, not search indexing. Backend publication uses a separate site/key.

The post-build `scripts/generate-redirects.mjs` emits redirect pages for `STATIC_REDIRECTS` in `scripts/redirect-rules.mjs` (including `zh/` mirrors of English shorthand rules) and preserves existing content. Both `theme/index.ts` and `NotFound.vue` call `resolveRedirect()` with the site base; trailing-slash stripping is gated by `stripTrailingSlash` (404 context only) because `theme/index.ts` also runs on valid HTTP 200 directory indexes. `transformHead` emits only the synchronous inline dynamic-redirect script from `buildInlineNotFoundRedirectScript()` for `pageData.isNotFound` (avoiding a 404 body flash before client JS loads and omitting bogus canonical/`hreflang` URLs). Verify redirect-rule invariants with `node --test docs/wiki/scripts/redirect-rules.test.mjs`. CI sets `JUGG_WIKI_BASE=/jugg/` for GitHub Pages.
