$ErrorActionPreference = "Stop"

# Official GitHub one-line installer for Jugg standalone CLI and Agent Skills (Windows PowerShell).
# Usage:
#   irm https://tencentmusic.github.io/jugg/install.ps1 | iex
#   $env:JUGG_INSTALL_SKILLS="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex
#   $env:JUGG_CHANNEL="canary"; $env:JUGG_INSTALL_SKILLS="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex

# Ensure TLS 1.2 is enabled on Windows PowerShell 5.1 before making HTTPS requests to GitHub.
try {
    [System.Net.ServicePointManager]::SecurityProtocol = [System.Net.ServicePointManager]::SecurityProtocol -bor [System.Net.SecurityProtocolType]::Tls12
} catch {
}

$GitHubBase = if ($env:JUGG_GITHUB_BASE) { $env:JUGG_GITHUB_BASE.TrimEnd('/') } else { "https://github.com" }
$GitHubRepo = if ($env:JUGG_GITHUB_REPO) { $env:JUGG_GITHUB_REPO } else { "tencentmusic/jugg" }
$Channel = if ($env:JUGG_CHANNEL) { $env:JUGG_CHANNEL } else { "auto" }
$Version = if ($env:JUGG_VERSION) { $env:JUGG_VERSION } else { "" }
$DownloadUrl = if ($env:JUGG_DOWNLOAD_URL) { $env:JUGG_DOWNLOAD_URL } else { "" }
$ExplicitSha256Url = [bool]$env:JUGG_SHA256_URL
$Sha256Url = if ($env:JUGG_SHA256_URL) { $env:JUGG_SHA256_URL } else { "" }
$ManagedBy = if ($env:JUGG_MANAGED_BY) { $env:JUGG_MANAGED_BY } else { "" }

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
        { $_ -in @("auto", "stable") } {
            $latestTag = Resolve-LatestTag "$GitHubBase/$GitHubRepo/releases/latest"
            if ($latestTag) {
                $cleanVersion = $latestTag -replace '^v', ''
                if (Test-CliSupportedVersion $cleanVersion) {
                    $DownloadUrl = "$GitHubBase/$GitHubRepo/releases/download/$latestTag/jugg-$cleanVersion-release.zip"
                    if (-not $ExplicitSha256Url) {
                        $Sha256Url = "$DownloadUrl.sha256"
                    }
                    $JuggLabel = $cleanVersion
                    $JuggChannelLabel = "release"
                } elseif ($Channel -eq "auto") {
                    Write-Host "Latest stable release $latestTag does not include standalone CLI (requires 4.0+); falling back to canary-nightly."
                    $DownloadUrl = "$GitHubBase/$GitHubRepo/releases/download/canary-nightly/jugg-canary-nightly.zip"
                    if (-not $ExplicitSha256Url) {
                        $Sha256Url = "$DownloadUrl.sha256"
                    }
                    $JuggLabel = "canary-nightly"
                    $JuggChannelLabel = "canary"
                } else {
                    throw "jugg-cli: latest stable release $latestTag does not include standalone CLI (requires 4.0+). Re-run with `$env:JUGG_CHANNEL='canary' or 'dev'."
                }
            } elseif ($Channel -eq "auto") {
                Write-Host "Could not resolve latest stable release; falling back to canary-nightly."
                $DownloadUrl = "$GitHubBase/$GitHubRepo/releases/download/canary-nightly/jugg-canary-nightly.zip"
                if (-not $ExplicitSha256Url) {
                    $Sha256Url = "$DownloadUrl.sha256"
                }
                $JuggLabel = "canary-nightly"
                $JuggChannelLabel = "canary"
            } else {
                throw "jugg-cli: failed to resolve latest stable release from $GitHubBase/$GitHubRepo/releases/latest."
            }
        }
        "canary" {
            $DownloadUrl = "$GitHubBase/$GitHubRepo/releases/download/canary-nightly/jugg-canary-nightly.zip"
            if (-not $ExplicitSha256Url) {
                $Sha256Url = "$DownloadUrl.sha256"
            }
            $JuggLabel = "canary-nightly"
            $JuggChannelLabel = "canary"
        }
        "dev" {
            $DownloadUrl = "$GitHubBase/$GitHubRepo/releases/download/dev-latest/jugg-dev.zip"
            if (-not $ExplicitSha256Url) {
                $Sha256Url = "$DownloadUrl.sha256"
            }
            $JuggLabel = "dev-latest"
            $JuggChannelLabel = "dev"
        }
        default {
            throw "jugg-cli: unsupported channel '$Channel' (expected auto, stable, canary, or dev)."
        }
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
    $normalizedJuggBin = $juggBin.TrimEnd('\')
    if (Test-Path (Join-Path $juggBin "jugg.cmd")) {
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
    }

    Write-Host "Jugg CLI $resolvedVersion installed successfully."
    if ($env:JUGG_INSTALL_SKILLS -eq "1" -and (Test-Path (Join-Path $juggBin "jugg.cmd"))) {
        Write-Host "Installing Jugg skills and agent hooks..."
        $skillArgs = @()
        if ($env:JUGG_INSTALL_SKILLS_ARGS) {
            $skillArgs = @($env:JUGG_INSTALL_SKILLS_ARGS -split '\s+' | Where-Object { $_ -ne "" })
        }
        & (Join-Path $juggBin "jugg.cmd") install-skills @skillArgs
        if ($LASTEXITCODE -ne 0) {
            throw "jugg install-skills exited with code $LASTEXITCODE."
        }
    } else {
        Write-Host "Next step: run 'jugg install-skills' to configure AI agent skills and hooks."
    }
} finally {
    $ProgressPreference = $prevProgressPreference
    Remove-Item -Path $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
}
