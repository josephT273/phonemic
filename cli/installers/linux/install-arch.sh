#!/usr/bin/env bash
set -euo pipefail

# PhoneMic Desktop installer for Arch Linux
# Installs the compiled `phonemic` binary into ~/.local/bin and sets up the
# systemd --user service without overwriting existing audio defaults.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
BIN_SRC="${REPO_ROOT}/target/release/phonemic"
BIN_DST="${HOME}/.local/bin/phonemic"

if ! command -v pactl >/dev/null 2>&1 || ! command -v pw-cli >/dev/null 2>&1; then
  echo "Warning: PipeWire / pipewire-pulse tools not found."
  echo "On Arch Linux, install: sudo pacman -S pipewire pipewire-pulse wireplumber"
fi

if [[ ! -x "${BIN_SRC}" ]]; then
  echo "Building phonemic in release mode..."
  (cd "${REPO_ROOT}" && cargo build --release --package phonemic-cli)
fi

mkdir -p "${HOME}/.local/bin"
install -m 0755 "${BIN_SRC}" "${BIN_DST}"

"${BIN_DST}" service install
echo "Installed ${BIN_DST}. Start with: systemctl --user start phonemic.service"
