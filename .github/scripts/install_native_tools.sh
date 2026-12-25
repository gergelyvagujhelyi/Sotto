#!/usr/bin/env bash
# What building native/spqr needs on GitHub's Ubuntu: protoc, the Rust that rust-toolchain.toml names, the NDK.
set -euo pipefail
cd "$(dirname "$0")/../../native/spqr"
sudo apt-get update -q
sudo apt-get install -yq protobuf-compiler
rustup toolchain install
ndk=29.0.14206865
if [[ ! -d "$ANDROID_HOME/ndk/$ndk" ]]; then
  (yes || true) | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --install "ndk;$ndk" > /dev/null
fi
