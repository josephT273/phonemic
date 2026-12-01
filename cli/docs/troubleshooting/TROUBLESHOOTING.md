# Troubleshooting PhoneMic Desktop

## 1. `PipeWire / PulseAudio backend is not running`
- Verify user services on Arch Linux: `systemctl --user status pipewire pipewire-pulse wireplumber`
- Confirm compatibility layer: `pactl info | grep "Server Name"` (should show `PulseAudio (on PipeWire ...)`).

## 2. Virtual Microphone Not Appearing in Browser/Discord
- Run `phonemic status` and `phonemic audio devices`.
- Confirm `phonemic_virtual_mic` is listed and not suspended.
- Do not overwrite your default mic unless intended; select `PhoneMic Virtual Microphone` inside the target app's input selector.

## 3. USB Connection Without ADB
- Enable **USB Tethering** on Android (or USB gadget RNDIS/CDC-NCM networking).
- Run `phonemic transport list` to confirm the USB network interface (`usb0`, `enp*u*`) is detected.
- Only enable `allow_adb_usb_fallback = true` in `config.toml` if your carrier blocks USB tethering.

## 4. Bluetooth Limitations
- Standard Bluetooth HFP/HSP hands-free profiles operate at low telephony bandwidth (8/16 kHz mSBC) and are controlled by the OS Bluetooth audio stack.
- PhoneMic's Bluetooth mode uses **custom RFCOMM SPP data framing** only when a compatible BlueZ/RFCOMM adapter is available, and exhibits higher jitter than USB or Wi-Fi.
