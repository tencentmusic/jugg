#!/bin/sh
set -eu

# Official GitHub one-line installer for Jugg standalone CLI and Agent Skills.
# Usage:
#   curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh
#   curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills
#   curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --channel canary --install-skills
#   curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --version 4.0.7

print_usage() {
  cat <<'EOF'
Usage: install.sh [options] [--install-skills [install-skills args...]]

Options:
  --channel <auto|stable|canary|dev>  Release channel (default: auto).
                                      'auto' prefers the latest 4.0+ stable release and
                                      falls back to canary-nightly while latest is < 4.0.
  --version <ver>                     Install a specific 4.0+ release version (e.g. 4.0.7).
  --managed-by=<owner>                Pass installer ownership metadata to standalone install.sh.
  --install-skills [args...]          Run 'jugg install-skills' after installing CLI; remaining
                                      arguments are forwarded to 'jugg install-skills'.
  -h, --help                          Show this help message.

Environment variables:
  JUGG_CHANNEL, JUGG_VERSION, JUGG_INSTALL_SKILLS=1, JUGG_MANAGED_BY,
  JUGG_GITHUB_BASE (mirror prefix), JUGG_GITHUB_REPO, JUGG_DOWNLOAD_URL, JUGG_SHA256_URL
EOF
}

find_python() {
  for candidate in python3 python; do
    if command -v "$candidate" >/dev/null 2>&1; then
      if "$candidate" -c 'import sys; sys.exit(0 if sys.version_info >= (3, 7) else 1)' >/dev/null 2>&1; then
        echo "$candidate"
        return 0
      fi
    fi
  done
  return 1
}

find_java() {
  if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    java_cmd="$JAVA_HOME/bin/java"
  elif command -v java >/dev/null 2>&1; then
    java_cmd="java"
  else
    return 1
  fi
  if "$java_cmd" -version >/dev/null 2>&1; then
    echo "$java_cmd"
    return 0
  fi
  return 1
}

is_cli_supported_version() {
  ver="${1#v}"
  major="${ver%%-*}"
  major="${major%%.*}"
  case "$major" in
    ''|*[!0-9]*) return 1 ;;
    *) [ "$major" -ge 4 ] ;;
  esac
}

extract_release_tag_from_url() {
  raw_url="${1%%\?*}"
  raw_url="${raw_url%%\#*}"
  raw_url="${raw_url%/}"
  case "$raw_url" in
    *"/releases/tag/"*)
      tag="${raw_url#*"/releases/tag/"}"
      ;;
    *)
      return 1
      ;;
  esac
  case "$tag" in
    ''|*/*|latest|releases)
      return 1
      ;;
  esac
  echo "$tag"
}

resolve_latest_tag() {
  latest_url="$1"
  effective_url=""
  if [ "$HTTP_CLIENT" = "curl" ]; then
    effective_url="$(curl -fsSLI -A "jugg-cli-installer" -o /dev/null -w '%{url_effective}' "$latest_url" 2>/dev/null || true)"
  else
    effective_url="$("$PYTHON_CMD" - "$latest_url" <<'PYEOF' 2>/dev/null || true
import sys, urllib.request
req = urllib.request.Request(
    sys.argv[1],
    method="HEAD",
    headers={"User-Agent": "jugg-cli-installer"},
)
try:
    with urllib.request.urlopen(req, timeout=30) as resp:
        print(resp.geturl())
except Exception:
    sys.exit(1)
PYEOF
)"
  fi
  extract_release_tag_from_url "$effective_url"
}

url_exists() {
  if [ "$HTTP_CLIENT" = "curl" ]; then
    curl -fsSLI -A "jugg-cli-installer" -o /dev/null "$1" >/dev/null 2>&1
  else
    wget -q --spider "$1" >/dev/null 2>&1
  fi
}

download_file() {
  src_url="$1"
  dst_path="$2"
  show_progress="${3:-0}"
  if [ "$HTTP_CLIENT" = "curl" ]; then
    if [ "$show_progress" = "1" ] && [ -t 2 ]; then
      curl -fSL -A "jugg-cli-installer" --progress-bar "$src_url" -o "$dst_path"
    else
      curl -fsSL -A "jugg-cli-installer" "$src_url" -o "$dst_path"
    fi
  else
    if [ "$show_progress" = "1" ] && [ -t 2 ] && wget --help 2>&1 | grep -q -- "--show-progress"; then
      wget -q --show-progress -O "$dst_path" "$src_url"
    else
      wget -q -O "$dst_path" "$src_url"
    fi
  fi
}

# Downloads checksum file and returns: 0 = downloaded, 44 = HTTP 404 (not found), 1 = other failure.
download_checksum_file() {
  src_url="$1"
  dst_path="$2"
  if [ "$HTTP_CLIENT" = "curl" ]; then
    http_code="$(curl -sSL -A "jugg-cli-installer" -o "$dst_path" -w '%{http_code}' "$src_url" 2>/dev/null || echo "000")"
    case "$http_code" in
      200) return 0 ;;
      404) rm -f "$dst_path"; return 44 ;;
      *) rm -f "$dst_path"; return 1 ;;
    esac
  else
    status="$("$PYTHON_CMD" - "$src_url" "$dst_path" <<'PYEOF'
import sys, urllib.error, urllib.request
src, dst = sys.argv[1], sys.argv[2]
req = urllib.request.Request(src, headers={"User-Agent": "jugg-cli-installer"})
try:
    with urllib.request.urlopen(req, timeout=30) as resp:
        with open(dst, "wb") as out:
            out.write(resp.read())
    print("200")
except urllib.error.HTTPError as e:
    print(str(e.code))
except Exception:
    print("000")
PYEOF
)"
    case "$status" in
      200) return 0 ;;
      404) rm -f "$dst_path"; return 44 ;;
      *) rm -f "$dst_path"; return 1 ;;
    esac
  fi
}

main() {
  GITHUB_BASE="${JUGG_GITHUB_BASE:-https://github.com}"
  GITHUB_BASE="${GITHUB_BASE%/}"
  GITHUB_REPO="${JUGG_GITHUB_REPO:-tencentmusic/jugg}"
  CHANNEL="${JUGG_CHANNEL:-auto}"
  VERSION="${JUGG_VERSION:-}"
  DOWNLOAD_URL="${JUGG_DOWNLOAD_URL:-}"
  EXPLICIT_SHA256_URL=0
  SHA256_URL="${JUGG_SHA256_URL:-}"
  if [ -n "$SHA256_URL" ]; then
    EXPLICIT_SHA256_URL=1
  fi
  INSTALL_SKILLS="${JUGG_INSTALL_SKILLS:-0}"
  MANAGED_BY_ARG=""
  if [ -n "${JUGG_MANAGED_BY:-}" ]; then
    MANAGED_BY_ARG="--managed-by=${JUGG_MANAGED_BY}"
  fi

  while [ "$#" -gt 0 ]; do
    case "$1" in
      --install-skills)
        INSTALL_SKILLS=1
        shift
        break
        ;;
      --channel)
        if [ "$#" -lt 2 ]; then
          echo "jugg-cli: --channel requires a value (auto|stable|canary|dev)." >&2
          exit 2
        fi
        CHANNEL="$2"
        shift 2
        ;;
      --channel=*)
        CHANNEL="${1#--channel=}"
        shift
        ;;
      --version)
        if [ "$#" -lt 2 ]; then
          echo "jugg-cli: --version requires a value (e.g. 4.0.7)." >&2
          exit 2
        fi
        VERSION="$2"
        shift 2
        ;;
      --version=*)
        VERSION="${1#--version=}"
        shift
        ;;
      --managed-by=*)
        MANAGED_BY_ARG="$1"
        shift
        ;;
      -h|--help)
        print_usage
        exit 0
        ;;
      *)
        break
        ;;
    esac
  done

  if ! PYTHON_CMD="$(find_python)"; then
    echo "jugg-cli: Python 3.7+ is required." >&2
    exit 1
  fi

  if ! find_java >/dev/null 2>&1; then
    echo "jugg-cli: JDK 11+ is required. Set JAVA_HOME or add java to PATH." >&2
    exit 1
  fi

  if command -v curl >/dev/null 2>&1; then
    HTTP_CLIENT="curl"
  elif command -v wget >/dev/null 2>&1; then
    HTTP_CLIENT="wget"
  else
    echo "jugg-cli: curl or wget is required." >&2
    exit 1
  fi

  JUGG_LABEL=""
  JUGG_CHANNEL_LABEL=""

  if [ -n "$DOWNLOAD_URL" ]; then
    JUGG_LABEL="custom"
    JUGG_CHANNEL_LABEL="custom"
  elif [ -n "$VERSION" ]; then
    CLEAN_VERSION="${VERSION#v}"
    if ! is_cli_supported_version "$CLEAN_VERSION"; then
      echo "jugg-cli: version '$VERSION' does not include standalone CLI (requires 4.0+)." >&2
      exit 1
    fi
    PRIMARY_TAG="$VERSION"
    if [ "$VERSION" = "$CLEAN_VERSION" ]; then
      FALLBACK_TAG="v${CLEAN_VERSION}"
    else
      FALLBACK_TAG="$CLEAN_VERSION"
    fi
    PRIMARY_URL="${GITHUB_BASE}/${GITHUB_REPO}/releases/download/${PRIMARY_TAG}/jugg-${CLEAN_VERSION}-release.zip"
    FALLBACK_URL="${GITHUB_BASE}/${GITHUB_REPO}/releases/download/${FALLBACK_TAG}/jugg-${CLEAN_VERSION}-release.zip"
    if url_exists "$PRIMARY_URL"; then
      DOWNLOAD_URL="$PRIMARY_URL"
    elif url_exists "$FALLBACK_URL"; then
      DOWNLOAD_URL="$FALLBACK_URL"
    else
      echo "jugg-cli: release asset for version '$VERSION' not found at $PRIMARY_URL or $FALLBACK_URL." >&2
      exit 1
    fi
    if [ "$EXPLICIT_SHA256_URL" = "0" ]; then
      SHA256_URL="${DOWNLOAD_URL}.sha256"
    fi
    JUGG_LABEL="$CLEAN_VERSION"
    JUGG_CHANNEL_LABEL="release"
  else
    case "$CHANNEL" in
      auto|stable)
        LATEST_URL="${GITHUB_BASE}/${GITHUB_REPO}/releases/latest"
        if LATEST_TAG="$(resolve_latest_tag "$LATEST_URL")"; then
          CLEAN_VERSION="${LATEST_TAG#v}"
          if is_cli_supported_version "$CLEAN_VERSION"; then
            DOWNLOAD_URL="${GITHUB_BASE}/${GITHUB_REPO}/releases/download/${LATEST_TAG}/jugg-${CLEAN_VERSION}-release.zip"
            if [ "$EXPLICIT_SHA256_URL" = "0" ]; then
              SHA256_URL="${DOWNLOAD_URL}.sha256"
            fi
            JUGG_LABEL="$CLEAN_VERSION"
            JUGG_CHANNEL_LABEL="release"
          elif [ "$CHANNEL" = "auto" ]; then
            echo "Latest stable release ${LATEST_TAG} does not include standalone CLI (requires 4.0+); falling back to canary-nightly."
            DOWNLOAD_URL="${GITHUB_BASE}/${GITHUB_REPO}/releases/download/canary-nightly/jugg-canary-nightly.zip"
            if [ "$EXPLICIT_SHA256_URL" = "0" ]; then
              SHA256_URL="${DOWNLOAD_URL}.sha256"
            fi
            JUGG_LABEL="canary-nightly"
            JUGG_CHANNEL_LABEL="canary"
          else
            echo "jugg-cli: latest stable release ${LATEST_TAG} does not include standalone CLI (requires 4.0+). Re-run with --channel canary or --channel dev." >&2
            exit 1
          fi
        else
          if [ "$CHANNEL" = "auto" ]; then
            echo "Could not resolve latest stable release; falling back to canary-nightly."
            DOWNLOAD_URL="${GITHUB_BASE}/${GITHUB_REPO}/releases/download/canary-nightly/jugg-canary-nightly.zip"
            if [ "$EXPLICIT_SHA256_URL" = "0" ]; then
              SHA256_URL="${DOWNLOAD_URL}.sha256"
            fi
            JUGG_LABEL="canary-nightly"
            JUGG_CHANNEL_LABEL="canary"
          else
            echo "jugg-cli: failed to resolve latest stable release from ${LATEST_URL}." >&2
            exit 1
          fi
        fi
        ;;
      canary)
        DOWNLOAD_URL="${GITHUB_BASE}/${GITHUB_REPO}/releases/download/canary-nightly/jugg-canary-nightly.zip"
        if [ "$EXPLICIT_SHA256_URL" = "0" ]; then
          SHA256_URL="${DOWNLOAD_URL}.sha256"
        fi
        JUGG_LABEL="canary-nightly"
        JUGG_CHANNEL_LABEL="canary"
        ;;
      dev)
        DOWNLOAD_URL="${GITHUB_BASE}/${GITHUB_REPO}/releases/download/dev-latest/jugg-dev.zip"
        if [ "$EXPLICIT_SHA256_URL" = "0" ]; then
          SHA256_URL="${DOWNLOAD_URL}.sha256"
        fi
        JUGG_LABEL="dev-latest"
        JUGG_CHANNEL_LABEL="dev"
        ;;
      *)
        echo "jugg-cli: unsupported channel '$CHANNEL' (expected auto, stable, canary, or dev)." >&2
        exit 2
        ;;
    esac
  fi

  TMP_ROOT="${TMPDIR:-/tmp}"
  TMP_ROOT="${TMP_ROOT%/}"
  TMP_DIR="$(mktemp -d "${TMP_ROOT}/jugg-cli-install.XXXXXX")"
  cleanup() {
    rm -rf "$TMP_DIR"
  }
  trap cleanup EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM

  PLUGIN_ZIP="$TMP_DIR/jugg-plugin.zip"
  SHA256_FILE="$TMP_DIR/jugg-plugin.zip.sha256"
  BUNDLE_DIR="$TMP_DIR/bundle"
  RESTORE_PY="$TMP_DIR/restore_bundle.py"

  echo "Downloading Jugg ${JUGG_LABEL} (${JUGG_CHANNEL_LABEL})..."
  download_file "$DOWNLOAD_URL" "$PLUGIN_ZIP" 1

  if [ -n "$SHA256_URL" ]; then
    set +e
    download_checksum_file "$SHA256_URL" "$SHA256_FILE"
    sha_rc=$?
    set -e
    if [ "$sha_rc" -eq 0 ]; then
      echo "Verifying SHA-256 checksum..."
      "$PYTHON_CMD" - "$PLUGIN_ZIP" "$SHA256_FILE" <<'PYEOF'
import hashlib, re, sys

zip_path, sha_path = sys.argv[1], sys.argv[2]
with open(sha_path, "r", encoding="utf-8") as f:
    content = f.read().strip()
match = re.match(r"^([0-9a-fA-F]{64})\b", content)
if not match:
    sys.stderr.write("jugg-cli: invalid SHA-256 checksum file.\n")
    sys.exit(1)
expected = match.group(1).lower()
digest = hashlib.sha256()
with open(zip_path, "rb") as f:
    while True:
        chunk = f.read(1024 * 1024)
        if not chunk:
            break
        digest.update(chunk)
actual = digest.hexdigest().lower()
if actual != expected:
    sys.stderr.write(
        "jugg-cli: SHA-256 checksum mismatch (expected %s, got %s).\n" % (expected, actual)
    )
    sys.exit(1)
PYEOF
    elif [ "$EXPLICIT_SHA256_URL" = "1" ]; then
      echo "jugg-cli: failed to download required SHA-256 checksum from $SHA256_URL." >&2
      exit 1
    elif [ "$sha_rc" -eq 44 ]; then
      echo "Warning: SHA-256 checksum file not found at $SHA256_URL; skipping checksum verification." >&2
    else
      echo "jugg-cli: failed to fetch SHA-256 checksum from $SHA256_URL." >&2
      exit 1
    fi
  fi

  cat <<'PYEOF' > "$RESTORE_PY"
import hashlib
import io
import json
import os
import sys
import zipfile

plugin_zip_path, bundle_dir = sys.argv[1], sys.argv[2]

with zipfile.ZipFile(plugin_zip_path, "r") as outer:
    standalone_entries = [
        name for name in outer.namelist()
        if name.startswith("jugg/standalone/jugg-standalone-") and name.endswith(".zip")
    ]
    if not standalone_entries:
        sys.stderr.write("Error: embedded standalone bundle not found in plugin archive.\n")
        sys.exit(1)

    bundle_bytes = outer.read(standalone_entries[0])
    with zipfile.ZipFile(io.BytesIO(bundle_bytes), "r") as inner:
        inner.extractall(bundle_dir)

    manifest_path = os.path.join(bundle_dir, "standalone_bundle_manifest.json")
    with open(manifest_path, "r", encoding="utf-8") as f:
        manifest = json.load(f)

    missing = {}
    for prefix, names, hashes in [
        ("jars", manifest.get("jarFileNames", []), manifest.get("jarSha256", {})),
        ("bootstrap", manifest.get("bootstrapFileNames", []), manifest.get("bootstrapSha256", {})),
    ]:
        for name in names:
            target = os.path.join(bundle_dir, prefix, name)
            if not os.path.isfile(target):
                missing.setdefault(hashes[name], []).append(target)

    if missing:
        for info in outer.infolist():
            if not (info.filename.startswith("jugg/lib/") and info.filename.endswith(".jar")):
                continue
            data = outer.read(info)
            digest = hashlib.sha256(data).hexdigest()
            targets = missing.pop(digest, None)
            if targets is not None:
                for target in targets:
                    os.makedirs(os.path.dirname(target), exist_ok=True)
                    with open(target, "wb") as out:
                        out.write(data)
            if not missing:
                break

    if missing:
        remaining = sum(len(targets) for targets in missing.values())
        sys.stderr.write("Error: failed to restore %d standalone JAR(s) from jugg/lib.\n" % remaining)
        sys.exit(1)

    target_version = manifest.get("targetVersion")
    if target_version:
        print(target_version)
PYEOF

  echo "Extracting standalone CLI bundle..."
  mkdir -p "$BUNDLE_DIR"
  RESOLVED_VERSION="$("$PYTHON_CMD" "$RESTORE_PY" "$PLUGIN_ZIP" "$BUNDLE_DIR")"
  if [ -z "$RESOLVED_VERSION" ]; then
    RESOLVED_VERSION="$JUGG_LABEL"
  fi
  chmod +x "$BUNDLE_DIR/install.sh"

  echo "Installing Jugg CLI ${RESOLVED_VERSION}..."
  if [ -n "${HOME:-}" ]; then
    INSTALL_JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:+${JAVA_TOOL_OPTIONS} }-Duser.home=${HOME}"
  else
    INSTALL_JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-}"
  fi
  if [ -n "$MANAGED_BY_ARG" ]; then
    JAVA_TOOL_OPTIONS="$INSTALL_JAVA_TOOL_OPTIONS" sh "$BUNDLE_DIR/install.sh" "$MANAGED_BY_ARG"
  elif [ "$INSTALL_SKILLS" = "1" ]; then
    JAVA_TOOL_OPTIONS="$INSTALL_JAVA_TOOL_OPTIONS" sh "$BUNDLE_DIR/install.sh"
  else
    JAVA_TOOL_OPTIONS="$INSTALL_JAVA_TOOL_OPTIONS" sh "$BUNDLE_DIR/install.sh" "$@"
  fi

  JUGG_BIN="$HOME/.jugg/bin/jugg"
  if [ ! -x "$JUGG_BIN" ]; then
    echo "jugg-cli: installation finished without creating executable $JUGG_BIN." >&2
    exit 1
  fi

  mkdir -p "$HOME/.local/bin"
  if [ -d "$HOME/.local/bin/jugg" ] && [ ! -L "$HOME/.local/bin/jugg" ]; then
    rm -rf "$HOME/.local/bin/jugg"
  fi
  ln -sf "$JUGG_BIN" "$HOME/.local/bin/jugg"
  echo "Linked $HOME/.local/bin/jugg -> $JUGG_BIN"
  case ":${PATH:-}:" in
    *":$HOME/.local/bin:"*) ;;
    *)
      echo "Add ~/.local/bin to your PATH to run 'jugg' directly:"
      echo '  export PATH="$HOME/.local/bin:$PATH"'
      ;;
  esac

  echo "Jugg CLI ${RESOLVED_VERSION} installed successfully."
  if [ "$INSTALL_SKILLS" = "1" ]; then
    echo "Installing Jugg skills and agent hooks..."
    JAVA_TOOL_OPTIONS="$INSTALL_JAVA_TOOL_OPTIONS" "$JUGG_BIN" install-skills "$@"
  else
    echo "Next step: run 'jugg install-skills' to configure AI agent skills and hooks."
  fi
}

main "$@"
