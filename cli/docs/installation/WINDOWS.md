# Windows 10 & Windows 11 Virtual Microphone Integration

## Important Platform Constraint

CPAL and WASAPI client APIs cannot register a new system-wide microphone device on Windows. Exposing **PhoneMic Virtual Microphone** to Discord, OBS, Zoom, and browsers requires a kernel-mode WaveRT / Kernel Streaming (KS) virtual audio driver (`phonemicva.sys`) installed via `installers/windows/PhoneMicVirtualAudio.inf`.

## Driver Signing & Administrator Requirements

- **Production Windows 10/11**: Kernel drivers (`phonemicva.sys`) must be EV code-signed and/or attested via Microsoft Hardware Dev Center (WHQL) before Windows loads them with Secure Boot enabled.
- **Development / Testing**: Enable test-signing (`bcdedit /set testsigning on`) with an Administrator PowerShell prompt and sign the driver catalog (`phonemicva.cat`) using a test certificate.
- **Installation**: Run `installers/windows/install.ps1` from an elevated Administrator PowerShell session.
- **Support Status**: Windows architecture, shared-memory ring header (`PMW1`), INF blueprint, and SCM service scripts are implemented; real hardware/VM driver testing on Windows 10/11 is required before claiming production Windows support.
