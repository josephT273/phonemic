# macOS CoreAudio Integration & Notarization

## Important Platform Constraint

CPAL alone cannot create a virtual microphone on macOS. Exposing **PhoneMic Virtual Microphone** in macOS System Settings, FaceTime, Zoom, Discord, OBS, and browsers requires a CoreAudio `AudioServerPlugIn` bundle installed at `/Library/Audio/Plug-Ins/HAL/PhoneMic.driver`.

## Code Signing, Notarization & Permissions

- `coreaudiod` enforces Hardened Runtime and valid code signatures (`codesign --timestamp --options runtime`) on HAL plugins on modern macOS releases.
- Distribute releases notarized via `xcrun notarytool`.
- Installing into `/Library/Audio/Plug-Ins/HAL/` requires `sudo` (`installers/macos/install.sh`) followed by `sudo killall -9 coreaudiod`.
- Applications capturing from `PhoneMic Virtual Microphone` must still be granted Microphone privacy permission (TCC) by the user in System Settings -> Privacy & Security.
- **Support Status**: CoreAudio `AudioServerPlugIn` skeleton, POSIX SHM ring contract (`/phonemic_audio_shm`), and `launchd` plist are provided; live validation on macOS hardware is required before claiming production macOS support.
