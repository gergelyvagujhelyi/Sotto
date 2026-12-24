# The post-quantum ratchet library

[Signal's Sparse Post-Quantum Ratchet](https://github.com/signalapp/SparsePostQuantumRatchet) v1.7.1, unchanged,
behind the few calls Sotto needs. The app's sessions use it; the design and what comes next are in
[docs/post-quantum-ratchet.md](../../docs/post-quantum-ratchet.md).

- `src/ratchet.rs`: several of Signal's messages ("pieces") with each of Sotto's. `src/lib.rs`: the JNI border.
  `src/wipe.rs`: wipes memory as it's freed, which Signal's code doesn't do itself.
- `java/`: the Java side.
- Signal's code is AGPL-3.0-only, so this library is too. Sotto's GPL-3.0 allows combining them (its section 13).

The app's Gradle build runs `build-android.sh` for the APK (arm64-v8a and armeabi-v7a, so no x86 emulators) and
`build-host.sh` for the unit tests.

Needs [Rust](https://rustup.rs) (`rust-toolchain.toml` names the version) and `protoc`:

```
./check.sh                                   # the tests, in Rust and through Java
./test-signal.sh                             # Signal's own tests, on the pinned code
ANDROID_NDK_HOME=... ./build-android.sh      # target/jniLibs/<abi>/libsotto_spqr.so
cargo run --release --example recovery -- 300   # how soon a copied phone is shut out
cargo run --release --example late -- 200       # how late a message may come
cargo run --release --example speed             # time and size; for a phone, build with --target and run over adb
```
