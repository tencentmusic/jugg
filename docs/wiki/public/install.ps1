$ErrorActionPreference = "Stop"

# Official GitHub one-line installer for Jugg standalone CLI, Agent Skills, and IDE plugin (Windows PowerShell).
# Usage:
#   irm https://tencentmusic.github.io/jugg/install.ps1 | iex
#   $env:JUGG_INSTALL_SKILLS="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex
#   $env:JUGG_INSTALL_SKILLS="1"; $env:JUGG_INSTALL_IDE="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex
#   $env:JUGG_CHANNEL="canary"; $env:JUGG_INSTALL_SKILLS="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex

# Ensure TLS 1.2 is enabled on Windows PowerShell 5.1 before making HTTPS requests to GitHub.
try {
    [System.Net.ServicePointManager]::SecurityProtocol = [System.Net.ServicePointManager]::SecurityProtocol -bor [System.Net.SecurityProtocolType]::Tls12
} catch {
}

$GitHubBase = if ($env:JUGG_GITHUB_BASE) { $env:JUGG_GITHUB_BASE.TrimEnd('/') } else { "https://github.com" }
$GitHubRepo = if ($env:JUGG_GITHUB_REPO) { $env:JUGG_GITHUB_REPO } else { "tencentmusic/jugg" }
$Channel = if ($env:JUGG_CHANNEL) { $env:JUGG_CHANNEL } else { "stable" }
$Version = if ($env:JUGG_VERSION) { $env:JUGG_VERSION } else { "" }
$DownloadUrl = if ($env:JUGG_DOWNLOAD_URL) { $env:JUGG_DOWNLOAD_URL } else { "" }
$ExplicitSha256Url = [bool]$env:JUGG_SHA256_URL
$Sha256Url = if ($env:JUGG_SHA256_URL) { $env:JUGG_SHA256_URL } else { "" }
$ManagedBy = if ($env:JUGG_MANAGED_BY) { $env:JUGG_MANAGED_BY } else { "" }
$IdeDirs = if ($env:JUGG_IDE_DIR) { $env:JUGG_IDE_DIR } else { "" }
$InstallIde = ($env:JUGG_INSTALL_IDE -eq "1") -or [bool]$IdeDirs
$IncludeIdea = if ($env:JUGG_INCLUDE_IDEA -eq "1") { "1" } else { "0" }

function Invoke-ProbeQuietly([string]$Command, [string[]]$PrefixArgs, [string[]]$ProbeArgs) {
    $prevEap = $ErrorActionPreference
    $hasNativePref = $null -ne (Get-Variable -Name PSNativeCommandUseErrorActionPreference -ErrorAction SilentlyContinue)
    if ($hasNativePref) {
        $prevNativePref = $PSNativeCommandUseErrorActionPreference
        $PSNativeCommandUseErrorActionPreference = $false
    }
    $ErrorActionPreference = "Continue"
    try {
        & $Command @PrefixArgs @ProbeArgs *> $null
        return ($LASTEXITCODE -eq 0)
    } catch {
        return $false
    } finally {
        $ErrorActionPreference = $prevEap
        if ($hasNativePref) {
            $PSNativeCommandUseErrorActionPreference = $prevNativePref
        }
    }
}

function Find-Python {
    foreach ($candidate in @(@("python", @()), @("python3", @()), @("py", @("-3")))) {
        $cmd = $candidate[0]
        $prefixArgs = $candidate[1]
        $cmdInfo = Get-Command $cmd -ErrorAction SilentlyContinue | Where-Object {
            -not $_.Source -or ($_.Source -notlike "*\WindowsApps\*")
        } | Select-Object -First 1
        if ($null -eq $cmdInfo) {
            continue
        }
        $exePath = if ($cmdInfo.Source) { $cmdInfo.Source } else { $cmd }
        if (Invoke-ProbeQuietly $exePath $prefixArgs @("-c", "import sys; sys.exit(0 if sys.version_info >= (3, 7) else 1)")) {
            return ,@($exePath, $prefixArgs)
        }
    }
    return $null
}

function Find-Java {
    $javaExe = $null
    if ($env:JAVA_HOME) {
        $candidate = Join-Path $env:JAVA_HOME "bin\java.exe"
        if (Test-Path $candidate) {
            $javaExe = $candidate
        }
    }
    if (-not $javaExe) {
        $cmdInfo = Get-Command java -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($cmdInfo) {
            $javaExe = if ($cmdInfo.Source) { $cmdInfo.Source } else { "java" }
        }
    }
    if (-not $javaExe) {
        return $null
    }
    if (Invoke-ProbeQuietly $javaExe @() @("-version")) {
        return $javaExe
    }
    return $null
}

function Test-CliSupportedVersion([string]$Ver) {
    $clean = $Ver -replace '^v', ''
    $majorText = ($clean -split '-')[0]
    $majorText = ($majorText -split '\.')[0]
    $major = 0
    if ([int]::TryParse($majorText, [ref]$major)) {
        return $major -ge 4
    }
    return $false
}

function Get-ReleaseTagFromUrl([string]$RawUrl) {
    if (-not $RawUrl) {
        return $null
    }
    $cleanUrl = $RawUrl.Split('?')[0].Split('#')[0].TrimEnd('/')
    $marker = "/releases/tag/"
    $idx = $cleanUrl.IndexOf($marker, [System.StringComparison]::OrdinalIgnoreCase)
    if ($idx -lt 0) {
        return $null
    }
    $tag = $cleanUrl.Substring($idx + $marker.Length)
    if (-not $tag -or $tag.Contains('/') -or $tag -eq "latest" -or $tag -eq "releases") {
        return $null
    }
    return $tag
}

function Resolve-LatestTag([string]$LatestUrl) {
    try {
        $req = [System.Net.HttpWebRequest]::Create($LatestUrl)
        $req.Method = "HEAD"
        $req.AllowAutoRedirect = $true
        $req.Timeout = 30000
        $req.UserAgent = "jugg-cli-installer"
        $resp = $req.GetResponse()
        try {
            return Get-ReleaseTagFromUrl $resp.ResponseUri.AbsoluteUri
        } finally {
            $resp.Close()
        }
    } catch {
        return $null
    }
}

function Test-UrlExists([string]$Url) {
    try {
        $req = [System.Net.HttpWebRequest]::Create($Url)
        $req.Method = "HEAD"
        $req.AllowAutoRedirect = $true
        $req.Timeout = 30000
        $req.UserAgent = "jugg-cli-installer"
        $resp = $req.GetResponse()
        $resp.Close()
        return $true
    } catch {
        return $false
    }
}

$pythonInfo = Find-Python
if ($null -eq $pythonInfo) {
    throw "jugg-cli: Python 3.7+ is required."
}
$pythonCmd = $pythonInfo[0]
$pythonPrefixArgs = $pythonInfo[1]

$javaExe = Find-Java
if (-not $javaExe) {
    throw "jugg-cli: JDK 11+ is required. Set JAVA_HOME or add java to PATH."
}

$JuggLabel = ""
$JuggChannelLabel = ""

if ($DownloadUrl) {
    $JuggLabel = "custom"
    $JuggChannelLabel = "custom"
} elseif ($Version) {
    $cleanVersion = $Version -replace '^v', ''
    if (-not (Test-CliSupportedVersion $cleanVersion)) {
        throw "jugg-cli: version '$Version' does not include standalone CLI (requires 4.0+)."
    }
    $primaryTag = $Version
    $fallbackTag = if ($Version -eq $cleanVersion) { "v$cleanVersion" } else { $cleanVersion }
    $primaryUrl = "$GitHubBase/$GitHubRepo/releases/download/$primaryTag/jugg-$cleanVersion-release.zip"
    $fallbackUrl = "$GitHubBase/$GitHubRepo/releases/download/$fallbackTag/jugg-$cleanVersion-release.zip"
    if (Test-UrlExists $primaryUrl) {
        $DownloadUrl = $primaryUrl
    } elseif (Test-UrlExists $fallbackUrl) {
        $DownloadUrl = $fallbackUrl
    } else {
        throw "jugg-cli: release asset for version '$Version' not found at $primaryUrl or $fallbackUrl."
    }
    if (-not $ExplicitSha256Url) {
        $Sha256Url = "$DownloadUrl.sha256"
    }
    $JuggLabel = $cleanVersion
    $JuggChannelLabel = "release"
} else {
    switch ($Channel) {
        "stable" {
            $latestTag = Resolve-LatestTag "$GitHubBase/$GitHubRepo/releases/latest"
            if (-not $latestTag) {
                throw "jugg-cli: failed to resolve latest stable release from $GitHubBase/$GitHubRepo/releases/latest."
            }
            $cleanVersion = $latestTag -replace '^v', ''
            if (-not (Test-CliSupportedVersion $cleanVersion)) {
                throw "jugg-cli: latest stable release $latestTag does not include standalone CLI (requires 4.0+). Re-run with `$env:JUGG_CHANNEL='canary' or 'dev'."
            }
            $DownloadUrl = "$GitHubBase/$GitHubRepo/releases/download/$latestTag/jugg-$cleanVersion-release.zip"
            $JuggLabel = $cleanVersion
            $JuggChannelLabel = "release"
        }
        "canary" {
            $DownloadUrl = "$GitHubBase/$GitHubRepo/releases/download/canary-nightly/jugg-canary-nightly.zip"
            $JuggLabel = "canary-nightly"
            $JuggChannelLabel = "canary"
        }
        "dev" {
            $DownloadUrl = "$GitHubBase/$GitHubRepo/releases/download/dev-latest/jugg-dev.zip"
            $JuggLabel = "dev-latest"
            $JuggChannelLabel = "dev"
        }
        default {
            throw "jugg-cli: unsupported channel '$Channel' (expected stable, canary, or dev)."
        }
    }
    if (-not $ExplicitSha256Url) {
        $Sha256Url = "$DownloadUrl.sha256"
    }
}

$tmpDir = Join-Path ([System.IO.Path]::GetTempPath()) ("jugg-cli-install-" + [System.Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $tmpDir -Force | Out-Null
$prevProgressPreference = $ProgressPreference
$ProgressPreference = "SilentlyContinue"

try {
    $pluginZip = Join-Path $tmpDir "jugg-plugin.zip"
    $sha256File = Join-Path $tmpDir "jugg-plugin.zip.sha256"
    $bundleDir = Join-Path $tmpDir "bundle"
    $restorePy = Join-Path $tmpDir "restore_bundle.py"

    Write-Host "Downloading Jugg $JuggLabel ($JuggChannelLabel)..."
    Invoke-WebRequest -Uri $DownloadUrl -OutFile $pluginZip -UseBasicParsing -UserAgent "jugg-cli-installer"

    if ($Sha256Url) {
        $hasChecksum = $false
        $isNotFound = $false
        try {
            Invoke-WebRequest -Uri $Sha256Url -OutFile $sha256File -UseBasicParsing -UserAgent "jugg-cli-installer"
            $hasChecksum = $true
        } catch {
            $statusCode = $null
            if ($_.Exception.Response) {
                try {
                    $statusCode = [int]$_.Exception.Response.StatusCode
                } catch {
                    $statusCode = $null
                }
            }
            if ($statusCode -eq 404) {
                $isNotFound = $true
            }
        }
        if ($hasChecksum) {
            Write-Host "Verifying SHA-256 checksum..."
            $rawSha = Get-Content -Path $sha256File -Raw -ErrorAction SilentlyContinue
            $shaContent = if ($null -ne $rawSha) { $rawSha.Trim() } else { "" }
            if ($shaContent -notmatch '^([0-9a-fA-F]{64})\b') {
                throw "jugg-cli: invalid SHA-256 checksum file."
            }
            $expectedHash = $Matches[1].ToLowerInvariant()
            $actualHash = (Get-FileHash -Path $pluginZip -Algorithm SHA256).Hash.ToLowerInvariant()
            if ($actualHash -ne $expectedHash) {
                throw "jugg-cli: SHA-256 checksum mismatch (expected $expectedHash, got $actualHash)."
            }
        } elseif ($ExplicitSha256Url) {
            throw "jugg-cli: failed to download required SHA-256 checksum from $Sha256Url."
        } elseif ($isNotFound) {
            Write-Warning "SHA-256 checksum file not found at $Sha256Url; skipping checksum verification."
        } else {
            throw "jugg-cli: failed to fetch SHA-256 checksum from $Sha256Url."
        }
    }

    @'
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
'@ | Set-Content -Path $restorePy -Encoding UTF8

    Write-Host "Extracting standalone CLI bundle..."
    New-Item -ItemType Directory -Path $bundleDir -Force | Out-Null
    $resolvedVersion = (& $pythonCmd @pythonPrefixArgs $restorePy $pluginZip $bundleDir | Select-Object -Last 1)
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to extract standalone CLI bundle."
    }
    if (-not $resolvedVersion) {
        $resolvedVersion = $JuggLabel
    }

    Write-Host "Installing Jugg CLI $resolvedVersion..."
    $installArgs = @()
    if ($ManagedBy) {
        $installArgs += "--managed-by=$ManagedBy"
    }
    & (Join-Path $bundleDir "install.cmd") @installArgs
    if ($LASTEXITCODE -ne 0) {
        throw "Jugg standalone installer exited with code $LASTEXITCODE."
    }

    $juggBin = Join-Path $env:USERPROFILE ".jugg\bin"
    $juggCmd = Join-Path $juggBin "jugg.cmd"
    if (-not (Test-Path $juggCmd)) {
        throw "jugg-cli: installation finished without creating $juggCmd."
    }

    $normalizedJuggBin = $juggBin.TrimEnd('\')
    $userPath = [Environment]::GetEnvironmentVariable("Path", "User")
    $entries = if ($userPath) { @($userPath.Split(';') | Where-Object { $_ -ne "" }) } else { @() }
    if (-not ($entries | Where-Object { $_.TrimEnd('\') -ieq $normalizedJuggBin })) {
        $trimmedUserPath = if ($userPath) { $userPath.TrimEnd(';') } else { "" }
        $newPath = if ($trimmedUserPath) { "$trimmedUserPath;$juggBin" } else { $juggBin }
        [Environment]::SetEnvironmentVariable("Path", $newPath, "User")
        Write-Host "Added $juggBin to your User PATH. Restart your terminal to use 'jugg'."
    }
    $currentEntries = if ($env:Path) { @($env:Path.Split(';') | Where-Object { $_ -ne "" }) } else { @() }
    if (-not ($currentEntries | Where-Object { $_.TrimEnd('\') -ieq $normalizedJuggBin })) {
        $env:Path = if ($env:Path) { "$juggBin;$env:Path" } else { $juggBin }
    }

    Write-Host "Jugg CLI $resolvedVersion installed successfully."
    if ($env:JUGG_INSTALL_SKILLS -eq "1") {
        Write-Host "Installing Jugg skills and agent hooks..."
        $skillArgs = @()
        if ($env:JUGG_INSTALL_SKILLS_ARGS) {
            $skillArgs = @($env:JUGG_INSTALL_SKILLS_ARGS -split '\s+' | Where-Object { $_ -ne "" })
        }
        & $juggCmd install-skills @skillArgs
        if ($LASTEXITCODE -ne 0) {
            throw "jugg install-skills exited with code $LASTEXITCODE."
        }
    } else {
        Write-Host "Next step: run 'jugg install-skills' to configure AI agent skills and hooks."
    }

    if ($InstallIde) {
        $installIdePy = Join-Path $tmpDir "install_ide_plugin.py"
        @'
import ctypes
import glob
import io
import json
import os
import re
import shutil
import sys
import xml.etree.ElementTree as ET
import zipfile

LEGACY_PLUGIN_ID = "com.sickworm.intellij.jugg"
PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
STILL_ACTIVE = 259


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
        kernel32 = ctypes.windll.kernel32
        handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, int(pid))
        if not handle:
            return False
        try:
            exit_code = ctypes.c_ulong()
            if kernel32.GetExitCodeProcess(handle, ctypes.byref(exit_code)):
                return exit_code.value == STILL_ACTIVE
            return True
        finally:
            kernel32.CloseHandle(handle)
    except Exception:
        return False


def read_pid_file(path):
    if not path or not os.path.isfile(path):
        return None
    try:
        with open(path, "r", encoding="utf-8", errors="ignore") as f:
            content = f.read().strip()
        m = re.match(r"^(\d+)$", content)
        return int(m.group(1)) if m else -1
    except OSError:
        return None


def is_ide_running(config_dir, system_dir):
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
        elif pid == -1 and candidate and candidate.endswith(".lock"):
            try:
                with open(candidate, "ab"):
                    pass
            except OSError:
                return True
    return False


def resolve_platform_dirs(home, vendor, data_dir):
    appdata = os.environ.get("APPDATA") or os.path.join(home, "AppData", "Roaming")
    localappdata = os.environ.get("LOCALAPPDATA") or os.path.join(home, "AppData", "Local")
    config_dir = os.path.join(appdata, vendor, data_dir)
    plugins_dir = os.path.join(config_dir, "plugins")
    system_dir = os.path.join(localappdata, vendor, data_dir)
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
        vmoptions_candidates.append(app_root.rstrip("\\/") + ".vmoptions")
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
    candidate = os.path.join(base_path, "product-info.json")
    return candidate if os.path.isfile(candidate) else None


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
    plugins_dir = read_custom_plugins_path(home, config_dir, app_root) or default_plugins_dir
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
    if os.path.basename(expanded).lower() == "plugins":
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
    base_depth = root_dir.rstrip("\\/").count(os.sep)
    for current, dirs, files in os.walk(root_dir):
        depth = current.rstrip("\\/").count(os.sep) - base_depth
        if "product-info.json" in files:
            found.append(os.path.join(current, "product-info.json"))
            dirs[:] = []
            continue
        if depth >= max_depth:
            dirs[:] = []
    return found


def discover_ide_targets(home, include_idea):
    allowed_codes = {"AI"}
    if include_idea:
        allowed_codes.update({"IC", "IU"})

    program_files = os.environ.get("ProgramFiles") or r"C:\Program Files"
    localappdata = os.environ.get("LOCALAPPDATA") or os.path.join(home, "AppData", "Local")
    appdata = os.environ.get("APPDATA") or os.path.join(home, "AppData", "Roaming")

    search_patterns = [
        os.path.join(program_files, "Android", "*"),
        os.path.join(localappdata, "Programs", "*"),
    ]
    if include_idea:
        search_patterns.append(os.path.join(program_files, "JetBrains", "*"))

    product_info_paths = []
    for pattern in search_patterns:
        for candidate in sorted(glob.glob(pattern)):
            if os.path.isdir(candidate):
                pi = find_product_info_json(candidate)
                if pi:
                    product_info_paths.append(pi)

    product_info_paths.extend(
        scan_toolbox_product_infos(os.path.join(localappdata, "JetBrains", "Toolbox", "apps"))
    )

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

    fallback_specs = [("Google", "AndroidStudio*")]
    if include_idea:
        fallback_specs.extend([("JetBrains", "IntelliJIdea*"), ("JetBrains", "IdeaIC*")])
    fallback_targets = []
    for vendor, pattern in fallback_specs:
        base_dir = os.path.join(appdata, vendor)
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
    home = os.environ.get("USERPROFILE") or os.path.expanduser("~")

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
'@ | Set-Content -Path $installIdePy -Encoding UTF8

        Write-Host "Installing Jugg IDE plugin $resolvedVersion..."
        & $pythonCmd @pythonPrefixArgs $installIdePy $pluginZip $resolvedVersion $IdeDirs $IncludeIdea
        if ($LASTEXITCODE -ne 0) {
            throw "Jugg IDE plugin installation exited with code $LASTEXITCODE."
        }
    }
} finally {
    $ProgressPreference = $prevProgressPreference
    Remove-Item -Path $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
}
