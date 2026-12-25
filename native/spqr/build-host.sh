#!/usr/bin/env bash
# Builds the library for this computer's Java (the app's unit tests) into the given directory.
set -euo pipefail
cd "$(dirname "$0")"
cargo build --release --locked --lib
mkdir -p "$1"
for f in target/release/libsotto_spqr.{so,dylib}; do
  if [[ -f $f ]]; then cp "$f" "$1/"; fi
done
