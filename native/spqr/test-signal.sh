#!/usr/bin/env bash
# Runs Signal's own tests on exactly the code Cargo.lock names, with the libraries it was tested with.
set -euo pipefail
cd "$(dirname "$0")"
source=$(sed -nE 's/^source = "git\+(https:[^?]+)\?tag=([^#]+)#([0-9a-f]{40})"$/\1 \2 \3/p' Cargo.lock | sort -u)
read -r url tag commit <<< "$source"
dir=target/signal
rm -rf "$dir"
git -c advice.detachedHead=false clone -q --depth 1 --branch "$tag" "$url" "$dir"
[[ "$(git -C "$dir" rev-parse HEAD)" == "$commit" ]] || { echo "$tag isn't $commit any more"; exit 1; }
cd "$dir"
cargo test --release --locked
