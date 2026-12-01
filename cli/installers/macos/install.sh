#!/usr/bin/env bash
set -euo pipefail

# Installs `phonemic` CLI + launchd agent + CoreAudio AudioServerPlugIn bundle on macOS.
# Requires Administrator privileges (`sudo`) for /Library/Audio/Plug-Ins/HAL/.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
DRIVER_BUNDLE="/Library/Audio/Plug-Ins/HAL/PhoneMic.driver"

echo "Building PhoneMicDriver.bundle..."
BUILD_DIR="$(mktemp -d)"
mkdir -p "${BUILD_DIR}/PhoneMic.driver/Contents/MacOS"
cp "${SCRIPT_DIR}/PhoneMicDriver/Info.plist" "${BUILD_DIR}/PhoneMic.driver/Contents/Info.plist"
clang -shared -fPIC -arch arm64 -arch x86_64 \
  -framework CoreFoundation -framework CoreAudio \
  "${SCRIPT_DIR}/PhoneMicDriver/PhoneMicAudioPlugin.c" \
  -o "${BUILD_DIR}/PhoneMic.driver/Contents/MacOS/PhoneMicDriver"

echo "Installing CoreAudio HAL plugin to ${DRIVER_BUNDLE} (requires sudo)..."
sudo rm -rf "${DRIVER_BUNDLE}"
sudo cp -R "${BUILD_DIR}/PhoneMic.driver" "${DRIVER_BUNDLE}"
sudo chown -R root:wheel "${DRIVER_BUNDLE}"
sudo killall -9 coreaudiod || true

echo "Installing phonemic CLI and launchd agent..."
(cd "${REPO_ROOT}" && cargo build --release --package phonemic-cli)
sudo install -m 0755 "${REPO_ROOT}/target/release/phonemic" /usr/local/bin/phonemic

mkdir -p "${HOME}/Library/LaunchAgents"
cp "${REPO_ROOT}/services/macos/com.t273.phonemic.plist" "${HOME}/Library/LaunchAgents/"
launchctl unload "${HOME}/Library/LaunchAgents/com.t273.phonemic.plist" 2>/dev/null || true
launchctl load "${HOME}/Library/LaunchAgents/com.t273.phonemic.plist"

rm -rf "${BUILD_DIR}"
echo "PhoneMic Desktop macOS installation complete."
