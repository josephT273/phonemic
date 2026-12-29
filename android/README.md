# PhoneMic (Android)

Turn your Android phone into a low-latency, encrypted wired or wireless microphone for your computer (`phonemic` desktop receiver) over USB, local Wi-Fi, or Bluetooth SPP.

## Build & Installation

### Build Debug & Release APKs
```bash
cd android
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
```
Outputs are placed in `app/build/outputs/apk/debug/` and `app/build/outputs/apk/release/`.

### Run Automated Tests
```bash
cd android
./gradlew testDebugUnitTest
```
This executes unit, protocol compatibility, cryptography, audio DSP/buffer, simulated-receiver integration, and Robolectric service/permission/Compose UI tests across all modules.

## Quick Setup
1. Start the `phonemic` desktop receiver on your computer.
2. Connect via **USB** (USB Tethering / RNDIS or AOA mode, no ADB needed) or **Wi-Fi** (same LAN or mobile hotspot).
3. Open **PhoneMic**, open **Computers**, select your computer (or use **Manual IP connection**), and confirm the six-digit pairing code when the dialog appears.
4. Return to **Microphone** and tap **Start Microphone**.

The app has three main sections: **Microphone**, **Computers** and **Settings**. Microphone settings and the advanced/troubleshooting diagnostics live one level down from Settings.
