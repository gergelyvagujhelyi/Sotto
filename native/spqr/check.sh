#!/usr/bin/env bash
# Tests the ratchet in Rust, then through its JNI border with this computer's Java (17 or newer).
set -euo pipefail
cd "$(dirname "$0")"
cargo test --release --locked
cargo build --release --locked --lib
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
javac -Xlint:all -Werror -d "$out" java/com/sotto/spqr/Spqr.java check/CheckBorder.java
java -Xcheck:jni -Djava.library.path=target/release -cp "$out" CheckBorder | tee "$out/log"
# -Xcheck:jni only prints what it finds wrong.
if grep -qE 'WARNING|FATAL' "$out/log"; then echo "The JVM found fault with the JNI calls"; exit 1; fi
