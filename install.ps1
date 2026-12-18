# Installs zyn, the Zyn command, on Windows. In PowerShell:
#
#     irm https://raw.githubusercontent.com/Zynvie/zyn-lang/main/install.ps1 | iex
#
# It downloads the release for this computer from GitHub, checks it against the release's SHA256SUMS, puts zyn.exe in
# %USERPROFILE%\.zyn\bin ($env:ZYN_INSTALL to choose another folder) and adds that folder to your Path.
# $env:ZYN_INSTALL_VERSION picks a version (the newest otherwise); $env:ZYN_RELEASES can name another place laid out
# as GitHub's releases are.
$ErrorActionPreference = 'Stop'

$releases = if ($env:ZYN_RELEASES) { $env:ZYN_RELEASES.TrimEnd('/') } else { 'https://github.com/Zynvie/zyn-lang/releases' }
$dir = if ($env:ZYN_INSTALL) { $env:ZYN_INSTALL } else { Join-Path $HOME '.zyn\bin' }
$version = if ($env:ZYN_INSTALL_VERSION) { $env:ZYN_INSTALL_VERSION.TrimStart('v') } else { '' }

$arch = if ($env:PROCESSOR_ARCHITEW6432) { $env:PROCESSOR_ARCHITEW6432 } else { $env:PROCESSOR_ARCHITECTURE }
switch ($arch) {
    'AMD64' { $cpu = 'x86_64' }
    'ARM64' { $cpu = 'aarch64' }
    default { throw "There are no Zyn releases for $arch processors (they're for x86_64 and arm64)" }
}
$name = "zyn-windows-$cpu.zip"
$release = if ($version) { "$releases/download/v$version" } else { "$releases/latest/download" }

$work = Join-Path ([IO.Path]::GetTempPath()) ('zyn-install-' + [Guid]::NewGuid())
New-Item -ItemType Directory $work | Out-Null
try {
    Write-Host "Downloading zyn$(if ($version) { " $version" }) for windows-$cpu ..."
    # WebClient reads file: URLs too (for $env:ZYN_RELEASES)
    $client = New-Object Net.WebClient
    try { $client.DownloadFile("$release/$name", "$work\$name") }
    catch { throw "There's no $name at $release. The versions are at $releases" }
    $client.DownloadFile("$release/SHA256SUMS", "$work\SHA256SUMS")

    $expected = ''
    foreach ($line in Get-Content "$work\SHA256SUMS") {
        $parts = $line.Trim() -split '\s+'
        if ($parts.Count -eq 2 -and ($parts[1] -eq $name -or $parts[1] -eq "*$name")) { $expected = $parts[0].ToLower() }
    }
    $actual = (Get-FileHash "$work\$name" -Algorithm SHA256).Hash.ToLower()
    if (-not $expected -or $expected -ne $actual) { throw "The download isn't the file the release lists in SHA256SUMS" }

    Expand-Archive "$work\$name" -DestinationPath "$work\unpacked"
    if (-not (Test-Path "$work\unpacked\zyn.exe")) { throw "$name has no zyn.exe in it" }
    New-Item -ItemType Directory -Force $dir | Out-Null
    $exe = Join-Path $dir 'zyn.exe'
    # A running zyn.exe can't be overwritten, but it can be renamed
    if (Test-Path "$exe.old") { Remove-Item -Force "$exe.old" }
    if (Test-Path $exe) { Move-Item -Force $exe "$exe.old" }
    Move-Item "$work\unpacked\zyn.exe" $exe
}
finally {
    Remove-Item -Recurse -Force $work
}

Write-Host "Installed $(& $exe --version) in $exe"
$path = [Environment]::GetEnvironmentVariable('Path', 'User')
$parts = if ($path) { $path -split ';' } else { @() }
if ($parts -notcontains $dir) {
    [Environment]::SetEnvironmentVariable('Path', (@($dir) + $parts | Where-Object { $_ }) -join ';', 'User')
    Write-Host "Added $dir to your Path: open a new terminal to type zyn anywhere."
}
Write-Host ''
Write-Host 'Native builds need Zig: zyn downloads it the first time it needs it. Programs that use Java need a JDK 17+.'
