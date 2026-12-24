#!/bin/sh
set -eu

# Official GitHub one-line installer for Jugg standalone CLI, Agent Skills, and IDE plugin.
# Usage:
#   curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh
#   curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills
#   curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills --install-ide
#   curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --channel canary --install-skills
#   curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --version 4.0.7

print_usage() {
  cat <<'EOF'
Usage: install.sh [options] [--install-skills [install-skills args...]]

Options:
  --channel <stable|canary|dev>       Release channel (default: stable).
  --version <ver>                     Install a specific 4.0+ release version (e.g. 4.0.8).
  --managed-by=<owner>                Pass installer ownership metadata to standalone install.sh.
  --install-skills [args...]          Run 'jugg install-skills' after installing CLI; remaining
                                      non-installer arguments are forwarded to 'jugg install-skills'.
  --install-ide                       Also install the Jugg plugin into detected Android Studio
                                      installation(s) using the downloaded release archive.
  --ide-dir <path>                    Explicit IDE plugins directory or IDE installation path
                                      (repeatable; implies --install-ide).
  --include-idea                      Also include detected IntelliJ IDEA installations when
                                      auto-discovering IDEs for --install-ide.
  -h, --help                          Show this help message.

Environment variables:
  JUGG_CHANNEL, JUGG_VERSION, JUGG_INSTALL_SKILLS=1, JUGG_INSTALL_IDE=1,
  JUGG_IDE_DIR, JUGG_INCLUDE_IDEA=1, JUGG_MANAGED_BY,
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
  CHANNEL="${JUGG_CHANNEL:-stable}"
  VERSION="${JUGG_VERSION:-}"
  DOWNLOAD_URL="${JUGG_DOWNLOAD_URL:-}"
  EXPLICIT_SHA256_URL=0
  SHA256_URL="${JUGG_SHA256_URL:-}"
  if [ -n "$SHA256_URL" ]; then
    EXPLICIT_SHA256_URL=1
  fi
  INSTALL_SKILLS="${JUGG_INSTALL_SKILLS:-0}"
  INSTALL_IDE="${JUGG_INSTALL_IDE:-0}"
  IDE_DIRS="${JUGG_IDE_DIR:-}"
  if [ -n "$IDE_DIRS" ]; then
    INSTALL_IDE=1
  fi
  INCLUDE_IDEA="${JUGG_INCLUDE_IDEA:-0}"
  MANAGED_BY_ARG=""
  if [ -n "${JUGG_MANAGED_BY:-}" ]; then
    MANAGED_BY_ARG="--managed-by=${JUGG_MANAGED_BY}"
  fi

  REMAINING_COUNT="$#"
  while [ "$REMAINING_COUNT" -gt 0 ]; do
    arg="$1"
    shift
    REMAINING_COUNT=$((REMAINING_COUNT - 1))
    case "$arg" in
      --install-skills)
        INSTALL_SKILLS=1
        ;;
      --install-ide)
        INSTALL_IDE=1
        ;;
      --include-idea)
        INCLUDE_IDEA=1
        ;;
      --ide-dir)
        if [ "$REMAINING_COUNT" -lt 1 ]; then
          echo "jugg-cli: --ide-dir requires a path." >&2
          exit 2
        fi
        INSTALL_IDE=1
        IDE_DIRS="${IDE_DIRS:+${IDE_DIRS}:}$1"
        shift
        REMAINING_COUNT=$((REMAINING_COUNT - 1))
        ;;
      --ide-dir=*)
        INSTALL_IDE=1
        IDE_DIRS="${IDE_DIRS:+${IDE_DIRS}:}${arg#--ide-dir=}"
        ;;
      --channel)
        if [ "$REMAINING_COUNT" -lt 1 ]; then
          echo "jugg-cli: --channel requires a value (stable|canary|dev)." >&2
          exit 2
        fi
        CHANNEL="$1"
        shift
        REMAINING_COUNT=$((REMAINING_COUNT - 1))
        ;;
      --channel=*)
        CHANNEL="${arg#--channel=}"
        ;;
      --version)
        if [ "$REMAINING_COUNT" -lt 1 ]; then
          echo "jugg-cli: --version requires a value (e.g. 4.0.7)." >&2
          exit 2
        fi
        VERSION="$1"
        shift
        REMAINING_COUNT=$((REMAINING_COUNT - 1))
        ;;
      --version=*)
        VERSION="${arg#--version=}"
        ;;
      --managed-by=*)
        MANAGED_BY_ARG="$arg"
        ;;
      -h|--help)
        print_usage
        exit 0
        ;;
      *)
        set -- "$@" "$arg"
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
      stable)
        LATEST_URL="${GITHUB_BASE}/${GITHUB_REPO}/releases/latest"
        if ! LATEST_TAG="$(resolve_latest_tag "$LATEST_URL")"; then
          echo "jugg-cli: failed to resolve latest stable release from ${LATEST_URL}." >&2
          exit 1
        fi
        CLEAN_VERSION="${LATEST_TAG#v}"
        if ! is_cli_supported_version "$CLEAN_VERSION"; then
          echo "jugg-cli: latest stable release ${LATEST_TAG} does not include standalone CLI (requires 4.0+). Re-run with --channel canary or --channel dev." >&2
          exit 1
        fi
        DOWNLOAD_URL="${GITHUB_BASE}/${GITHUB_REPO}/releases/download/${LATEST_TAG}/jugg-${CLEAN_VERSION}-release.zip"
        JUGG_LABEL="$CLEAN_VERSION"
        JUGG_CHANNEL_LABEL="release"
        ;;
      canary)
        DOWNLOAD_URL="${GITHUB_BASE}/${GITHUB_REPO}/releases/download/canary-nightly/jugg-canary-nightly.zip"
        JUGG_LABEL="canary-nightly"
        JUGG_CHANNEL_LABEL="canary"
        ;;
      dev)
        DOWNLOAD_URL="${GITHUB_BASE}/${GITHUB_REPO}/releases/download/dev-latest/jugg-dev.zip"
        JUGG_LABEL="dev-latest"
        JUGG_CHANNEL_LABEL="dev"
        ;;
      *)
        echo "jugg-cli: unsupported channel '$CHANNEL' (expected stable, canary, or dev)." >&2
        exit 2
        ;;
    esac
    if [ "$EXPLICIT_SHA256_URL" = "0" ]; then
      SHA256_URL="${DOWNLOAD_URL}.sha256"
    fi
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

  if [ "$INSTALL_IDE" = "1" ]; then
    INSTALL_IDE_PY="$TMP_DIR/install_ide_plugin.py"
    cat <<'PYEOF' > "$INSTALL_IDE_PY"
import glob
import io
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

LEGACY_PLUGIN_ID = "com.sickworm.intellij.jugg"


def parse_build_tuple(raw):
    if not raw:
        return None
    cleaned = str(raw).strip()
    if "-" in cleaned:
        cleaned = cleaned.split("-", 1)[1]
    parts = []
    for token in cleaned.split("."):
        m = re.match(r"^(\d+)", token)
        if not m:
            break
        parts.append(int(m.group(1)))
    return tuple(parts) if parts else None


def is_build_compatible(build_number, since_build):
    actual = parse_build_tuple(build_number)
    minimum = parse_build_tuple(since_build)
    if not actual or not minimum:
        return True
    length = max(len(actual), len(minimum))
    actual_padded = actual + (0,) * (length - len(actual))
    minimum_padded = minimum + (0,) * (length - len(minimum))
    return actual_padded >= minimum_padded


def read_plugin_meta_from_zip(zip_path):
    plugin_id = "com.sickworm.jugg"
    since_build = "211.7628.21"
    with zipfile.ZipFile(zip_path, "r") as outer:
        for name in outer.namelist():
            if not (name.startswith("jugg/lib/") and name.endswith(".jar")):
                continue
            try:
                with zipfile.ZipFile(io.BytesIO(outer.read(name)), "r") as jar:
                    if "META-INF/plugin.xml" not in jar.namelist():
                        continue
                    root = ET.fromstring(jar.read("META-INF/plugin.xml"))
                    id_elem = root.find("id")
                    if id_elem is not None and id_elem.text and id_elem.text.strip():
                        plugin_id = id_elem.text.strip()
                    ver_elem = root.find("idea-version")
                    if ver_elem is not None and ver_elem.attrib.get("since-build"):
                        since_build = ver_elem.attrib["since-build"].strip()
                    break
            except Exception:
                continue
    return plugin_id, since_build


def read_plugin_id_from_dir(plugin_dir):
    lib_dir = os.path.join(plugin_dir, "lib")
    if not os.path.isdir(lib_dir):
        return None
    for entry in sorted(os.listdir(lib_dir)):
        if not entry.endswith(".jar"):
            continue
        jar_path = os.path.join(lib_dir, entry)
        try:
            with zipfile.ZipFile(jar_path, "r") as jar:
                if "META-INF/plugin.xml" not in jar.namelist():
                    continue
                root = ET.fromstring(jar.read("META-INF/plugin.xml"))
                id_elem = root.find("id")
                if id_elem is not None and id_elem.text and id_elem.text.strip():
                    return id_elem.text.strip()
        except Exception:
            continue
    return None


def is_pid_alive(pid):
    if pid <= 0:
        return False
    try:
        os.kill(pid, 0)
        return True
    except PermissionError:
        return True
    except OSError:
        return False


def read_pid_file(path):
    if not path or not os.path.isfile(path):
        return None
    try:
        content = open(path, "r", encoding="utf-8", errors="ignore").read().strip()
        m = re.match(r"^(\d+)$", content)
        return int(m.group(1)) if m else -1
    except OSError:
        return None


def is_unix_socket_active(path):
    if not path or not os.path.exists(path):
        return False
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    sock.settimeout(0.2)
    try:
        sock.connect(path)
        return True
    except OSError:
        return False
    finally:
        try:
            sock.close()
        except OSError:
            pass


def is_ide_running(config_dir, system_dir):
    saw_dead_pid = False
    for candidate in (
        os.path.join(config_dir, ".lock") if config_dir else None,
        os.path.join(system_dir, ".pid") if system_dir else None,
    ):
        pid = read_pid_file(candidate)
        if pid is None:
            continue
        if pid > 0:
            if is_pid_alive(pid):
                return True
            saw_dead_pid = True
        elif pid == -1 and system_dir and is_unix_socket_active(os.path.join(system_dir, ".port")):
            return True
    if not saw_dead_pid and system_dir and is_unix_socket_active(os.path.join(system_dir, ".port")):
        return True
    return False


def resolve_platform_dirs(home, vendor, data_dir):
    if sys.platform == "darwin":
        config_dir = os.path.join(home, "Library", "Application Support", vendor, data_dir)
        plugins_dir = os.path.join(config_dir, "plugins")
        system_dir = os.path.join(home, "Library", "Caches", vendor, data_dir)
        return config_dir, plugins_dir, system_dir
    xdg_config = os.environ.get("XDG_CONFIG_HOME") or os.path.join(home, ".config")
    xdg_data = os.environ.get("XDG_DATA_HOME") or os.path.join(home, ".local", "share")
    xdg_cache = os.environ.get("XDG_CACHE_HOME") or os.path.join(home, ".cache")
    config_dir = os.path.join(xdg_config, vendor, data_dir)
    plugins_dir = os.path.join(xdg_data, vendor, data_dir)
    system_dir = os.path.join(xdg_cache, vendor, data_dir)
    return config_dir, plugins_dir, system_dir


def expand_ide_path(raw_path, home):
    value = raw_path.strip().strip('"').strip("'")
    value = value.replace("${user.home}", home)
    return os.path.expanduser(value)


def read_custom_plugins_path(home, config_dir, app_root):
    if config_dir:
        props_file = os.path.join(config_dir, "idea.properties")
        if os.path.isfile(props_file):
            try:
                with open(props_file, "r", encoding="utf-8", errors="ignore") as f:
                    for line in f:
                        stripped = line.strip()
                        if not stripped or stripped.startswith("#") or stripped.startswith("!"):
                            continue
                        m = re.match(r"^idea\.plugins\.path\s*[=:]\s*(.+)$", stripped)
                        if m:
                            return expand_ide_path(m.group(1), home)
            except OSError:
                pass
    vmoptions_candidates = []
    if config_dir and os.path.isdir(config_dir):
        vmoptions_candidates.extend(sorted(glob.glob(os.path.join(config_dir, "*.vmoptions"))))
    if app_root:
        vmoptions_candidates.append(app_root.rstrip("/") + ".vmoptions")
    for vm_file in vmoptions_candidates:
        if not os.path.isfile(vm_file):
            continue
        try:
            with open(vm_file, "r", encoding="utf-8", errors="ignore") as f:
                for line in f:
                    stripped = line.strip()
                    if stripped.startswith("-Didea.plugins.path="):
                        return expand_ide_path(stripped.split("=", 1)[1], home)
        except OSError:
            continue
    return None


def find_product_info_json(base_path):
    for rel in (
        "product-info.json",
        os.path.join("Contents", "Resources", "product-info.json"),
        os.path.join("Resources", "product-info.json"),
    ):
        candidate = os.path.join(base_path, rel)
        if os.path.isfile(candidate):
            return candidate
    return None


def build_target_from_product_info(home, product_info_path, allowed_codes=None):
    try:
        with open(product_info_path, "r", encoding="utf-8") as f:
            info = json.load(f)
    except Exception:
        return None
    product_code = str(info.get("productCode") or "").strip()
    if allowed_codes is not None and product_code not in allowed_codes:
        return None
    data_dir = str(info.get("dataDirectoryName") or "").strip()
    if not data_dir:
        return None
    vendor = str(info.get("productVendor") or "").strip()
    if not vendor:
        vendor = "Google" if product_code == "AI" else "JetBrains"
    config_dir, default_plugins_dir, system_dir = resolve_platform_dirs(home, vendor, data_dir)
    app_root = os.path.dirname(product_info_path)
    if os.path.basename(app_root) == "Resources" and os.path.basename(os.path.dirname(app_root)) == "Contents":
        app_root = os.path.dirname(os.path.dirname(app_root))
    custom_plugins = read_custom_plugins_path(home, config_dir, app_root)
    plugins_dir = custom_plugins or default_plugins_dir
    display_name = str(info.get("name") or product_code or "IDE").strip()
    return {
        "name": "%s (%s)" % (display_name, data_dir),
        "data_dir": data_dir,
        "build_number": str(info.get("buildNumber") or "").strip() or None,
        "config_dir": config_dir,
        "plugins_dir": os.path.abspath(plugins_dir),
        "system_dir": system_dir,
        "has_config": os.path.isdir(config_dir),
    }


def resolve_explicit_target(home, raw_path):
    expanded = os.path.abspath(os.path.expanduser(raw_path.strip()))
    product_info = find_product_info_json(expanded)
    if product_info:
        target = build_target_from_product_info(home, product_info, allowed_codes=None)
        if target is not None:
            return target
    if os.path.basename(expanded) == "plugins":
        config_dir = os.path.dirname(expanded)
        plugins_dir = expanded
    else:
        config_dir = expanded
        plugins_dir = expanded
    data_dir = os.path.basename(config_dir) or expanded
    return {
        "name": data_dir,
        "data_dir": data_dir,
        "build_number": None,
        "config_dir": config_dir,
        "plugins_dir": plugins_dir,
        "system_dir": None,
        "has_config": os.path.isdir(config_dir),
    }


def scan_toolbox_product_infos(root_dir, max_depth=5):
    found = []
    if not os.path.isdir(root_dir):
        return found
    base_depth = root_dir.rstrip(os.sep).count(os.sep)
    for current, dirs, files in os.walk(root_dir):
        depth = current.rstrip(os.sep).count(os.sep) - base_depth
        if "product-info.json" in files:
            found.append(os.path.join(current, "product-info.json"))
            dirs[:] = []
            continue
        if depth >= max_depth:
            dirs[:] = []
    return found


def discover_running_product_infos():
    found = []
    try:
        proc = subprocess.run(
            ["ps", "-eo", "args="],
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            timeout=5,
        )
        if proc.returncode != 0:
            return found
        for line in proc.stdout.splitlines():
            if "Android Studio" not in line and "IntelliJ IDEA" not in line and "/studio" not in line and "/idea" not in line:
                continue
            app_match = re.search(r"(/[^\"'\r\n]+?\.app)/Contents/", line)
            if app_match:
                pi = find_product_info_json(app_match.group(1))
                if pi:
                    found.append(pi)
                continue
            bin_match = re.search(r"^(/[^\"'\r\n]+)/bin/(?:studio|idea)(?:\.sh)?(?:\s|$)", line.strip())
            if bin_match:
                pi = find_product_info_json(bin_match.group(1))
                if pi:
                    found.append(pi)
    except Exception:
        pass
    return found


def discover_ide_targets(home, include_idea):
    allowed_codes = {"AI"}
    if include_idea:
        allowed_codes.update({"IC", "IU"})

    product_info_paths = []
    if sys.platform == "darwin":
        for pattern in (
            "/Applications/*.app",
            os.path.join(home, "Applications", "*.app"),
            os.path.join(home, "Applications", "*", "*.app"),
        ):
            for app in sorted(glob.glob(pattern)):
                pi = find_product_info_json(app)
                if pi:
                    product_info_paths.append(pi)
        product_info_paths.extend(
            scan_toolbox_product_infos(
                os.path.join(home, "Library", "Application Support", "JetBrains", "Toolbox", "apps")
            )
        )
    else:
        for pattern in (
            "/opt/*",
            "/usr/local/*",
            os.path.join(home, "android-studio*"),
            os.path.join(home, "Applications", "*"),
        ):
            for candidate in sorted(glob.glob(pattern)):
                if os.path.isdir(candidate):
                    pi = find_product_info_json(candidate)
                    if pi:
                        product_info_paths.append(pi)
        xdg_data = os.environ.get("XDG_DATA_HOME") or os.path.join(home, ".local", "share")
        product_info_paths.extend(
            scan_toolbox_product_infos(os.path.join(xdg_data, "JetBrains", "Toolbox", "apps"))
        )

    product_info_paths.extend(discover_running_product_infos())

    targets_by_plugins_dir = {}
    for pi in product_info_paths:
        target = build_target_from_product_info(home, pi, allowed_codes=allowed_codes)
        if target is None:
            continue
        key = os.path.normcase(os.path.realpath(target["plugins_dir"]))
        if key not in targets_by_plugins_dir:
            targets_by_plugins_dir[key] = target

    targets = list(targets_by_plugins_dir.values())
    active_targets = [t for t in targets if t["has_config"]]
    if active_targets:
        return active_targets
    if targets:
        return targets

    # Fallback: IDE binary lives in a custom directory, inspect initialized user config directories.
    fallback_specs = [("Google", "AndroidStudio*")]
    if include_idea:
        fallback_specs.extend([("JetBrains", "IntelliJIdea*"), ("JetBrains", "IdeaIC*")])
    fallback_targets = []
    for vendor, pattern in fallback_specs:
        if sys.platform == "darwin":
            base_dir = os.path.join(home, "Library", "Application Support", vendor)
        else:
            xdg_config = os.environ.get("XDG_CONFIG_HOME") or os.path.join(home, ".config")
            base_dir = os.path.join(xdg_config, vendor)
        candidates = []
        for cfg in glob.glob(os.path.join(base_dir, pattern)):
            if not os.path.isdir(cfg):
                continue
            if not (
                os.path.isdir(os.path.join(cfg, "options"))
                or os.path.isdir(os.path.join(cfg, "plugins"))
                or os.path.isfile(os.path.join(cfg, "disabled_plugins.txt"))
            ):
                continue
            try:
                mtime = os.path.getmtime(cfg)
            except OSError:
                mtime = 0
            candidates.append((mtime, cfg))
        if candidates:
            candidates.sort(key=lambda item: item[0], reverse=True)
            _, latest_cfg = candidates[0]
            data_dir = os.path.basename(latest_cfg)
            config_dir, default_plugins_dir, system_dir = resolve_platform_dirs(home, vendor, data_dir)
            plugins_dir = read_custom_plugins_path(home, config_dir, None) or default_plugins_dir
            fallback_targets.append(
                {
                    "name": data_dir,
                    "data_dir": data_dir,
                    "build_number": None,
                    "config_dir": config_dir,
                    "plugins_dir": os.path.abspath(plugins_dir),
                    "system_dir": system_dir,
                    "has_config": True,
                }
            )
    return fallback_targets


def safe_extract_jugg(plugin_zip_path, staging_dir):
    real_staging = os.path.realpath(staging_dir)
    with zipfile.ZipFile(plugin_zip_path, "r") as zf:
        jugg_infos = [info for info in zf.infolist() if info.filename == "jugg" or info.filename.startswith("jugg/")]
        if not jugg_infos:
            raise RuntimeError("Plugin archive does not contain a 'jugg/' directory.")
        for info in jugg_infos:
            rel = info.filename
            if rel.startswith("/") or "\\" in rel:
                raise RuntimeError("Unsafe archive entry path: %s" % rel)
            parts = [p for p in rel.split("/") if p]
            if any(p in (".", "..") for p in parts):
                raise RuntimeError("Unsafe archive entry traversal: %s" % rel)
            dest = os.path.realpath(os.path.join(real_staging, *parts))
            if dest != real_staging and not dest.startswith(real_staging + os.sep):
                raise RuntimeError("Archive entry escapes staging directory: %s" % rel)
            if info.is_dir():
                os.makedirs(dest, exist_ok=True)
            else:
                os.makedirs(os.path.dirname(dest), exist_ok=True)
                with zf.open(info, "r") as src, open(dest, "wb") as out:
                    shutil.copyfileobj(src, out)
                unix_mode = (info.external_attr >> 16) & 0o777
                if unix_mode:
                    os.chmod(dest, unix_mode)
    extracted = os.path.join(staging_dir, "jugg")
    if not os.path.isdir(extracted):
        raise RuntimeError("Extracted plugin archive missing 'jugg/' directory.")
    return extracted


def is_plugin_disabled(config_dir, plugin_id):
    if not config_dir:
        return False
    disabled_file = os.path.join(config_dir, "disabled_plugins.txt")
    if not os.path.isfile(disabled_file):
        return False
    try:
        with open(disabled_file, "r", encoding="utf-8", errors="ignore") as f:
            return any(line.strip() == plugin_id for line in f)
    except OSError:
        return False


def save_plugin_zip_copy(plugin_zip_path, home, resolved_version):
    downloads_dir = os.path.join(home, ".jugg", "downloads")
    os.makedirs(downloads_dir, exist_ok=True)
    safe_ver = re.sub(r"[^A-Za-z0-9._-]", "_", resolved_version or "latest")
    dst = os.path.join(downloads_dir, "jugg-%s.zip" % safe_ver)
    tmp_dst = "%s.tmp.%d" % (dst, os.getpid())
    shutil.copy2(plugin_zip_path, tmp_dst)
    os.replace(tmp_dst, dst)
    return dst


def main():
    plugin_zip_path = sys.argv[1]
    resolved_version = sys.argv[2]
    ide_dirs_raw = sys.argv[3]
    include_idea = sys.argv[4] == "1"
    home = os.environ.get("HOME") or os.path.expanduser("~")

    plugin_id, since_build = read_plugin_meta_from_zip(plugin_zip_path)

    if ide_dirs_raw:
        targets = [
            resolve_explicit_target(home, p)
            for p in ide_dirs_raw.split(os.pathsep)
            if p.strip()
        ]
    else:
        targets = discover_ide_targets(home, include_idea)

    print("IDE plugin installation summary (Jugg %s):" % resolved_version)
    if not targets:
        print("  - No compatible Android Studio installation detected; skipped IDE plugin installation (CLI is ready to use without an IDE).")
        return

    any_restart_needed = False
    saved_zip_path = None
    for target in targets:
        name = target["name"]
        plugins_dir = target["plugins_dir"]
        config_dir = target["config_dir"]
        system_dir = target["system_dir"]
        build_number = target["build_number"]

        if build_number and not is_build_compatible(build_number, since_build):
            print("  - %s: skipped (incompatible IDE build %s; requires >= %s)" % (name, build_number, since_build))
            continue

        running = is_ide_running(config_dir, system_dir)
        target_jugg_dir = os.path.join(plugins_dir, "jugg")
        exists = os.path.exists(target_jugg_dir)

        if exists and running:
            if saved_zip_path is None:
                saved_zip_path = save_plugin_zip_copy(plugin_zip_path, home, resolved_version)
            print(
                "  - %s: skipped (IDE is currently running with an existing Jugg plugin) -> close IDE and re-run installer, or install from disk: %s"
                % (name, saved_zip_path)
            )
            continue

        os.makedirs(plugins_dir, exist_ok=True)
        staging_dir = os.path.join(plugins_dir, ".jugg-install-tmp-%d" % os.getpid())
        backup_dir = os.path.join(plugins_dir, ".jugg-backup-%d" % os.getpid())
        shutil.rmtree(staging_dir, ignore_errors=True)
        shutil.rmtree(backup_dir, ignore_errors=True)
        try:
            os.makedirs(staging_dir, exist_ok=True)
            staged_jugg = safe_extract_jugg(plugin_zip_path, staging_dir)
            if exists:
                os.rename(target_jugg_dir, backup_dir)
                try:
                    os.rename(staged_jugg, target_jugg_dir)
                except Exception:
                    if not os.path.exists(target_jugg_dir) and os.path.exists(backup_dir):
                        os.rename(backup_dir, target_jugg_dir)
                    raise
                shutil.rmtree(backup_dir, ignore_errors=True)
                action = "updated"
            else:
                os.rename(staged_jugg, target_jugg_dir)
                action = "installed"
        finally:
            shutil.rmtree(staging_dir, ignore_errors=True)

        if running:
            any_restart_needed = True
            status_note = "IDE is currently running; restart required"
        else:
            status_note = "ready on next IDE launch"
        print("  - %s: %s -> %s [%s]" % (name, action, target_jugg_dir, status_note))

        if is_plugin_disabled(config_dir, plugin_id):
            print(
                "    Warning: %s is listed in %s; enable Jugg in Settings -> Plugins after restarting IDE."
                % (plugin_id, os.path.join(config_dir, "disabled_plugins.txt"))
            )

        if os.path.isdir(plugins_dir):
            for entry in os.listdir(plugins_dir):
                if entry == "jugg" or entry.startswith("."):
                    continue
                other_dir = os.path.join(plugins_dir, entry)
                if os.path.isdir(other_dir) and read_plugin_id_from_dir(other_dir) == LEGACY_PLUGIN_ID:
                    print(
                        "    Warning: incompatible legacy Jugg plugin (%s) found at %s; uninstall it in Settings -> Plugins."
                        % (LEGACY_PLUGIN_ID, other_dir)
                    )

    if any_restart_needed:
        print("Restart running Android Studio instance(s) for the Jugg plugin to take effect.")


if __name__ == "__main__":
    main()
PYEOF
    echo "Installing Jugg IDE plugin ${RESOLVED_VERSION}..."
    "$PYTHON_CMD" "$INSTALL_IDE_PY" "$PLUGIN_ZIP" "$RESOLVED_VERSION" "$IDE_DIRS" "$INCLUDE_IDEA"
  fi
}

main "$@"
