# `phonemic` CLI Reference

All commands support `--json` for automation and `--config-dir <PATH>` for isolated profiles.

## Service Management
- `phonemic start [--foreground] [--allow-pairing]`
- `phonemic stop`
- `phonemic restart`
- `phonemic service install | uninstall | status`

## Device & Pairing Management
- `phonemic discover [--timeout-secs 3]`
- `phonemic devices`
- `phonemic pair [--address <IP:PORT>]`
- `phonemic connect <IP:PORT>`
- `phonemic disconnect`
- `phonemic forget <DEVICE_UUID>`

## Transport Management
- `phonemic transport list`
- `phonemic transport usb | wifi | bluetooth | auto`

## Audio & Virtual Microphone Management
- `phonemic audio status`
- `phonemic audio devices`
- `phonemic audio source <SOURCE_NAME>`
- `phonemic audio mute | unmute`
- `phonemic audio volume <0..200>`

## Diagnostics & Shell Completions
- `phonemic status`
- `phonemic logs [--lines 50]`
- `phonemic diagnostics`
- `phonemic test-audio`
- `phonemic completions <bash|zsh|fish|powershell>`
