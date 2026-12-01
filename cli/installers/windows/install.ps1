#Requires -RunAsAdministrator
param(
    [string]$DriverPackageInf = "$PSScriptRoot\PhoneMicVirtualAudio.inf",
    [string]$BinarySource = "$PSScriptRoot\..\..\target\release\phonemic.exe"
)

$InstallDir = "$env:ProgramFiles\PhoneMic"
New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null

if (Test-Path $BinarySource) {
    Copy-Item -Force $BinarySource "$InstallDir\phonemic.exe"
} else {
    Write-Warning "phonemic.exe not found at $BinarySource. Build first with: cargo build --release --package phonemic-cli"
}

$DriverSys = Join-Path (Split-Path $DriverPackageInf) "phonemicva.sys"
if (Test-Path $DriverSys) {
    pnputil.exe /add-driver $DriverPackageInf /install
} else {
    Write-Warning "Signed kernel driver binary phonemicva.sys is not bundled in source-only checkout."
    Write-Warning "See docs/installation/WINDOWS.md for WDK compilation, EV/WHQL signing, and driver installation."
}

& "$PSScriptRoot\..\..\services\windows\phonemic-service.ps1" -Action install -BinaryPath "$InstallDir\phonemic.exe"
