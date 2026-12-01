#!/usr/bin/env bash
set -euo pipefail

launchctl unload "${HOME}/Library/LaunchAgents/com.t273.phonemic.plist" 2>/dev/null || true
rm -f "${HOME}/Library/LaunchAgents/com.t273.phonemic.plist"
sudo rm -f /usr/local/bin/phonemic
sudo rm -rf /Library/Audio/Plug-Ins/HAL/PhoneMic.driver
sudo killall -9 coreaudiod || true
echo "PhoneMic Desktop removed from macOS."
