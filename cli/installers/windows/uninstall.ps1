#Requires -RunAsAdministrator
& "$PSScriptRoot\..\..\services\windows\phonemic-service.ps1" -Action uninstall

$oemInf = pnputil.exe /enum-drivers | Select-String -Pattern "PhoneMicVirtualAudio.inf" -Context 2,0
if ($oemInf) {
    Write-Host "Remove PhoneMic driver via: pnputil.exe /delete-driver <oemXX.inf> /uninstall /force"
}

$InstallDir = "$env:ProgramFiles\PhoneMic"
if (Test-Path $InstallDir) {
    Remove-Item -Recurse -Force $InstallDir
}
Write-Host "PhoneMic Desktop uninstalled."
