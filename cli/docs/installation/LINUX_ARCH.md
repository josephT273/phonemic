# Installing PhoneMic Desktop on Arch Linux

## Prerequisites

Install PipeWire, PipeWire-Pulse compatibility, and WirePlumber:

```bash
sudo pacman -S pipewire pipewire-pulse wireplumber rust
systemctl --user enable --now pipewire pipewire-pulse wireplumber
```

## Build & Install

```bash
cd phonemic
cargo build --release --package phonemic-cli
./installers/linux/install-arch.sh
```

## Verify Virtual Microphone

```bash
phonemic diagnostics
phonemic start
phonemic audio devices
```

`PhoneMic Virtual Microphone` (`phonemic_virtual_mic`) appears in `pactl list short sources`, WirePlumber, OBS, Discord, and browsers without replacing your existing default microphone unless you run `phonemic audio source phonemic_virtual_mic` or set `set_as_default_source = true` in `~/.config/phonemic/config.toml`.

## Current Environment Verification Note

Compilation, protocol, security, discovery, transport, and Opus audio pipeline unit/integration tests have been executed on Linux x86_64. Live PipeWire/WirePlumber node creation must be tested on an Arch Linux desktop session with `pipewire-pulse` running.
