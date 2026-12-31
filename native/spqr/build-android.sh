#!/usr/bin/env bash
# Builds the library for the phones the app supports, into <abi>/libsotto_spqr.so in the given directory,
# or else in target/jniLibs.
# Needs Rust (rust-toolchain.toml names the version), protoc, and ANDROID_NDK_HOME.
set -euo pipefail
cd "$(dirname "$0")"
bin=$(echo "${ANDROID_NDK_HOME:?}"/toolchains/llvm/prebuilt/*/bin)
api=26 # at most the app's minSdk; a library built for an older Android runs on newer ones
out=${1:-target/jniLibs}

# No path of the computer it was built on ends up in the library.
flags="--remap-path-prefix=${CARGO_HOME:-$HOME/.cargo}=/cargo --remap-path-prefix=$PWD=/spqr"
flags+=" --remap-path-prefix=$(rustc --print sysroot)=/rust"
# Phones with 16 KB memory pages load only libraries aligned to them.
flags+=" -Clink-arg=-Wl,-z,max-page-size=16384"

build() { # Rust's name, the NDK's, Android's
  local upper; upper=$(tr 'a-z-' 'A-Z_' <<< "$1")
  env "CARGO_TARGET_${upper}_LINKER=$bin/$2$api-clang" "CARGO_TARGET_${upper}_RUSTFLAGS=$flags" \
    cargo build --release --locked --lib --target "$1"
  mkdir -p "$out/$3"
  cp "target/$1/release/libsotto_spqr.so" "$out/$3/"
  # Only Android's own libraries, and only the four functions Java calls.
  "$bin/llvm-readelf" -d "$out/$3/libsotto_spqr.so" | grep NEEDED
  exports=$("$bin/llvm-nm" -D --defined-only "$out/$3/libsotto_spqr.so" | awk '{print $3}' | sort | tr '\n' ' ')
  want="Java_com_sotto_spqr_Spqr_nativeReceive Java_com_sotto_spqr_Spqr_nativeSend Java_com_sotto_spqr_Spqr_nativeStart Java_com_sotto_spqr_Spqr_nativeStatus "
  [[ "$exports" == "$want" ]] || { echo "Unexpected exports: $exports"; exit 1; }
}
build aarch64-linux-android aarch64-linux-android arm64-v8a
build armv7-linux-androideabi armv7a-linux-androideabi armeabi-v7a
if grep -rqaF -e "$HOME" "$out"; then echo "A path of this computer is in the library"; exit 1; fi
wc -c "$out"/*/libsotto_spqr.so
