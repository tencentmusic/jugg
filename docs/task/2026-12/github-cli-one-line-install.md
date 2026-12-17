# GitHub One-Line CLI Installer & Agent-First Documentation

**Purpose**: Enable IDE-free one-line installation of Jugg standalone CLI and AI Agent Skills directly from GitHub Pages (`install.sh` / `install.ps1`) and GitHub Releases, and update README and Wiki pages for an Agent-First onboarding flow.

**Decision**:
- Host `docs/wiki/public/install.sh` and `docs/wiki/public/install.ps1` via existing GitHub Pages deployment (`https://tencentmusic.github.io/jugg/install.sh` and `install.ps1`).
- Reuse existing IDE plugin ZIP assets on GitHub Releases (restoring embedded `jugg/standalone/jugg-standalone-*.zip` with SHA-256 shared JARs from `jugg/lib/`) to avoid duplicate large artifacts in CI.
- Resolve `releases/latest` via HTTP 302 redirect (zero GitHub REST API calls, avoiding anonymous 60 req/h rate limits). Default `--channel auto` selects the latest `4.0+` stable release when available, and falls back to `canary-nightly` while `releases/latest` is `< 4.0`.
- Extend `.github/workflows/release.yml` to publish `.sha256` checksums alongside release ZIPs so all channels support checksum verification.
- Promote standalone CLI & Agent Skills one-line installation and a copy-paste Agent prompt to the primary onboarding path across `README.md`, `README.zh-CN.md`, and mirrored English/Chinese Wiki pages.

**Impact**:
- Users and AI coding agents can install Jugg CLI + skills/hooks in one command without installing Android Studio or depending on an internal backend.
- Existing IDE plugin installation and release workflows remain fully backward compatible.

---

## 实现与改动清单

1. **安装脚本与校验**
   - `docs/wiki/public/install.sh`：POSIX 安装脚本，支持 `--channel auto|stable|canary|dev`、`--version`、`--install-skills [args...]`、`--managed-by=...` 以及 `JUGG_GITHUB_BASE` 镜像前缀。
   - `docs/wiki/public/install.ps1`：Windows PowerShell 对等安装脚本，支持环境变量驱动通道/版本/skills 安装与 User PATH 配置。
   - `tools/test_install_cli_scripts.py`：包含 `sh -n` 语法校验及本地 mock HTTP server 端到端单测（覆盖 302 tag 解析、`<4.0` 自动回退 Canary、`4.0+` 优先选中、`--channel stable` 严格失败、`--version` 兼容 `v` 前缀及拒绝旧版、SHA-256 校验失败拦截、`--install-skills` 参数透传）。
   - `.github/workflows/release.yml`：为正式版发布包生成并上传 `.sha256` 校验文件。
2. **README 与 Wiki Agent-First 升级**
   - `README.md` / `README.zh-CN.md`
   - `docs/wiki/index.md` & `docs/wiki/zh/index.md`
   - `docs/wiki/onboarding/index.md` & `docs/wiki/zh/onboarding/index.md`
   - `docs/wiki/onboarding/installation.md` & `docs/wiki/zh/onboarding/installation.md`
   - `docs/wiki/guide/cli.md` & `docs/wiki/zh/guide/cli.md`
   - `docs/wiki/capabilities/tools/agent-skills.md` & `docs/wiki/zh/capabilities/tools/agent-skills.md`
   - `docs/ai/10_wiki_architecture.md`（同步 `public/install.sh` 和 `public/install.ps1` 静态发布路径说明）
