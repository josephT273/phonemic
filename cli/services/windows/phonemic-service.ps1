#Requires -RunAsAdministrator
param(
    [ValidateSet("install", "uninstall", "status")]
    [string]$Action = "status",
    [string]$BinaryPath = "$env:ProgramFiles\PhoneMic\phonemic.exe"
)

$ServiceName = "PhoneMicDesktop"

switch ($Action) {
    "install" {
        if (-not (Test-Path $BinaryPath)) {
            Write-Error "phonemic.exe not found at $BinaryPath"
            exit 1
        }
        sc.exe create $ServiceName binPath= "`"$BinaryPath`" run-daemon" start= auto DisplayName= "PhoneMic Desktop Receiver"
        sc.exe description $ServiceName "Receives encrypted PhoneMic Android audio and feeds PhoneMic Virtual Microphone."
        sc.exe failure $ServiceName reset= 60 actions= restart/3000/restart/5000/restart/10000
        sc.exe start $ServiceName
    }
    "uninstall" {
        sc.exe stop $ServiceName | Out-Null
        sc.exe delete $ServiceName
    }
    "status" {
        sc.exe query $ServiceName
    }
}
