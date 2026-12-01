#!/usr/bin/env bash
set -euo pipefail

if command -v phonemic >/dev/null 2>&1; then
  phonemic stop || true
  phonemic service uninstall || true
fi

rm -f "${HOME}/.local/bin/phonemic"
rm -f "${HOME}/.config/systemd/user/phonemic.service"
systemctl --user daemon-reload || true
echo "PhoneMic Desktop removed from user space. Config preserved in ~/.config/phonemic/"
