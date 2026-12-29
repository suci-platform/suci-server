# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
# package.ps1: the body of package.cmd (see there). Writes the same files as package.sh, with LF line ends, so a folder made on Windows and one
# made on Linux are read the same way by the server.
param([string]$Source, [string]$Bin, [string]$Platform, [string]$Out, [string]$CmakeLine, [string]$NotPortable = "")
$ErrorActionPreference = "Stop"
$exe = if ($Platform -eq "win-x64") { "llama-server.exe" } else { "llama-server" }
$commit = (git -C $Source rev-parse HEAD).Trim()
$version = (git -C $Source describe --tags --exact-match 2>$null | Where-Object { $_ -like "v*" } | Select-Object -First 1)
if (-not $version) { $version = $commit }
New-Item -ItemType Directory -Force -Path $Out | Out-Null
$stage = Join-Path $Out ".stage"
if (Test-Path $stage) { Remove-Item -Recurse -Force $stage }
New-Item -ItemType Directory -Path $stage | Out-Null
Copy-Item (Join-Path $Bin $exe) $stage
Get-ChildItem $Bin -Filter *.dll | Copy-Item -Destination $stage
$zip = Join-Path $Out "llama-runtime.zip"
if (Test-Path $zip) { Remove-Item $zip }
Add-Type -AssemblyName System.IO.Compression.FileSystem
[System.IO.Compression.ZipFile]::CreateFromDirectory($stage, $zip)
function Lf([string]$text, [string]$path) { [System.IO.File]::WriteAllText($path, $text.Replace("`r`n", "`n"), (New-Object System.Text.UTF8Encoding($false))) }
$files = Get-ChildItem $stage | Sort-Object Name -CaseSensitive
$lines = @()
foreach ($f in $files) {
  $sha = (Get-FileHash -Algorithm SHA256 $f.FullName).Hash.ToLower()
  $lines += "    `"$($f.Name)`" : { `"size`" : $($f.Length), `"sha256`" : `"$sha`" }"
}
$portable = if ($NotPortable) { "  `"portable`" : false,`n  `"note`" : `"$NotPortable`",`n" } else { "  `"portable`" : true,`n" }
$json = "{`n  `"runtime`" : `"llama-server`",`n  `"version`" : `"$version`",`n  `"commit`" : `"$commit`",`n  `"platform`" : `"$Platform`",`n  `"executable`" : `"$exe`",`n" +
        $portable + "  `"files`" : {`n" + ($lines -join ",`n") + "`n  }`n}`n"
Lf $json (Join-Path $Out "runtime.json")
Copy-Item (Join-Path $Source "LICENSE") (Join-Path $Out "LICENSE")
$third = @("Third-party licences of llama.cpp's llama-server as Sūci ships it (commit $commit).", "")
foreach ($p in @("LICENSE", "licenses\LICENSE-jsonhpp", "vendor\cpp-httplib\LICENSE", "vendor\wuffs\LICENSE") + (Get-ChildItem (Join-Path $Source "vendor\hash") -Recurse -Filter "LICENSE*" | ForEach-Object { $_.FullName.Substring($Source.Length + 1) })) {
  $third += "------------------------------------------------------------------------------------------------------------------------------------"
  $third += $p; $third += ""
  $third += Get-Content -Raw (Join-Path $Source $p)
}
Lf ($third -join "`n") (Join-Path $Out "THIRD-PARTY.txt")
$zipSha = (Get-FileHash -Algorithm SHA256 $zip).Hash.ToLower()
$prov = @("runtime: llama.cpp llama-server $version (commit $commit), $Platform",
          "source: https://github.com/ggml-org/llama.cpp at commit $commit (licence MIT, LICENSE here; bundled third-party licences in THIRD-PARTY.txt)",
          "packaged: $((Get-Date).ToUniversalTime().ToString('yyyy-MM-dd')) on Windows",
          "cmake: $CmakeLine")
if ($NotPortable) { $prov += "NOT PORTABLE: $NotPortable" }
$prov += "llama-runtime.zip sha256: $zipSha"
$prov += "files: as runtime.json (each file's size and SHA-256 after unpacking)"
Lf (($prov -join "`n") + "`n") (Join-Path $Out "PROVENANCE.txt")
Remove-Item -Recurse -Force $stage
Write-Output "package.cmd: wrote $Out; now write its pieces.json:"
Write-Output "  bin\suci-model-cut.cmd $Out $Out --file llama-runtime.zip --sha256 $zipSha --model llama-server-$version-$Platform --revision $commit --source https://github.com/ggml-org/llama.cpp --licence MIT"
