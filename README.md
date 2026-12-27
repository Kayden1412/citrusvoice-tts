# CitrusVoice

An Android system text-to-speech engine with per-app voice aliases, built **without Gradle** — plain Java + Android framework + ONNX Runtime Android.

English speech is synthesized fully on-device with [mesm-tts](https://github.com/mesmertech/mesm-tts) (Misaki G2P in pure Java, 24 kHz). Voice metadata is loaded from `assets/mesm/voices.json`; the built-in default is still Heart v2f-lite ONNX. Extra downloadable voices from the same public catalog can be switched in the app:

- Heart v2 ONNX int8 models (`v2f-lite`, `v2g`, `v2f`) and Phonon (`pv`) voices.
- Heart v2 fp32-compute ONNX twins (`onnx/heart/*_noint8.onnx`), labelled **ONNX fp32**.
- Heart v3/v4 `.pdn` bundles (`v4`, `v3`, `v2g_v3`), run by the bundled `assets/mesm/pdn/pdn.aot` (AOT-compiled from `pdn.wasm`) through a small native WAMR AOT runtime (`libpdnwasm.so`), labelled **pdn v3**. pdn v3 voices are marked unavailable (and never selected) if `libpdnwasm.so` or `pdn.aot` is missing; there is no interpreter or WebView fallback.

Japanese (`ja*`) requests use on-device [chibi-tts](https://huggingface.co/simulacra-inc/chibi-tts) + [chibi-yomi](https://huggingface.co/simulacra-inc/chibi-yomi) through a small Rust JNI library (`libchibi.so`, voice `chibi-ja`) when its models are downloaded; otherwise they fall back to an installed Android TTS engine. Other languages also fall back to the installed backend TTS engine (e.g. Google TTS).

## Build

```bash
bash build-apk.sh .
```

Output: `build/app.apk`. Requires the Android SDK build tools (`javac`, `aapt2`, `d8`, `apksigner`) and `~/android-sdk/android-36/android.jar`. No Gradle, Kotlin, AndroidX, or computer builds needed — it runs inside Buddy's Linux on the phone.

`libs/onnxruntime-classes.jar` is dexed into `classes.dex`; `jniLibs/arm64-v8a/*.so` are packaged uncompressed and 16 KiB page-aligned into `lib/arm64-v8a/`; `assets/mesm/` holds the G2P lexicon, tokenizer, voice catalog, built-in Heart v2f-lite model and the pdn v3 `pdn.aot` engine (with `pdn.wasm` kept as the source for rebuilding the AOT).

Bump `versionCode` in `app.properties` before installing an update.

Run the desktop pure-Java checks with `./test-g2p.sh` (G2P regressions plus `PdnModelCheck`: PDN1 header parsing, descriptor packing and error cases).

### pdn v3 runtime (`libpdnwasm.so` + `pdn.aot`)

`assets/mesm/pdn/pdn.wasm` (208,710 bytes, sha256 `365dd49e1199b20abb84dfafbc1239d1685d005fd6cac9c3ed8b2d3b8d25f609`) comes from `https://huggingface.co/mesmertech/mesm-tts/resolve/main/web/v3/engine/pdn.wasm`. It is compiled ahead of time with WAMR's `wamrc` into `assets/mesm/pdn/pdn.aot` (336,904 bytes, sha256 `b3bcd968bd5d6e535bc71c277ada611c6bc89203c43ff8ac91804583e920e793`), and executed natively by `jniLibs/arm64-v8a/libpdnwasm.so`, built from `native/pdn/` with [WAMR](https://github.com/bytecodealliance/wasm-micro-runtime) commit `e2666d712d07d3a156f040659eb1751d7f3f0ba6` (AOT-only, SIMD128, software bounds checks; no interpreter, JIT, pthread, WASI or libc builtins). One `wasm_exec_env_t` and all hot function handles are cached per engine instance; each window crosses JNI exactly once via `PdnV3Engine.nativeSynthWindow` (default int8Mode=2, q8Mask=0x7f, matching `pdn.mjs`/`paradee.mjs`).

To rebuild both binaries from WAMR 2.4.3 (LLVM **18.1.8** is required for correct AOT codegen of long windows; newer LLVM 22 miscompiles `pdn_dec_step` and traps on out-of-bounds memory access), on an arm64 Linux host:

```bash
git clone https://github.com/bytecodealliance/wasm-micro-runtime /tmp/wamr
git -C /tmp/wamr checkout e2666d712d07d3a156f040659eb1751d7f3f0ba6
apk add llvm18-dev cmake g++   # or install LLVM 18.1.8 + CMake from your distro
cmake -S /tmp/wamr/wamr-compiler -B /tmp/wamrc \
  -DWAMR_BUILD_WITH_CUSTOM_LLVM=1 -DLLVM_DIR=$(llvm-config-18 --cmakedir) \
  -DWAMR_BUILD_TARGET=AARCH64 -DWAMR_BUILD_SIMD=1
cmake --build /tmp/wamrc -j
/tmp/wamrc/wamrc --target=aarch64 --cpu=generic --opt-level=3 --bounds-checks=1 \
  -o assets/mesm/pdn/pdn.aot assets/mesm/pdn/pdn.wasm
```

Then build the AOT-only native runtime (Android NDK on x86_64, or musl-gcc on arm64):

```bash
export ANDROID_NDK_HOME=/path/to/android-ndk-r27c
cmake -S native/pdn -B build/pdnwasm \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=24 -DCMAKE_BUILD_TYPE=Release \
  -DWAMR_ROOT_DIR=/tmp/wamr -DWAMR_BUILD_PLATFORM=android -DWAMR_BUILD_TARGET=AARCH64
cmake --build build/pdnwasm -j
cp build/pdnwasm/libpdnwasm.so jniLibs/arm64-v8a/
```

Note: `pdn_rt.c` passes `PDN_WASM_HEAP_SIZE = 0` so WAMR does not insert an app heap into the linear memory — `pdn.wasm` owns its own bump allocator, and an inserted app heap corrupts engine scratch buffers once allocations cross 4 MiB on long windows. The `libpdnwasm.so` checked in here was built on an aarch64 machine where the NDK's x86_64 clang cannot run, using an aarch64 musl-gcc build of the same sources plus `pdn_shim.c` (an `__errno_location` shim) and bionic stub libraries only for their `DT_NEEDED` names; the NDK recipe above is the supported rebuild path on an x86_64 host. Without `libpdnwasm.so` or `pdn.aot`, `build-apk.sh` still builds and the app runs normally, but the three pdn v3 voices are shown as unavailable.

Performance: AOT is ~10–30x faster than the old WAMR interpreter (~0.015–0.07x RT on arm64 for 32 s of audio: v4 ≈ 0.45–0.65 s, v3 ≈ 0.7–1.0 s, v2g_v3 ≈ 1.5–2.2 s; init ≈ 40 ms). The status line after synthesis reports voice init ms, synth ms and the real-time factor alongside the built-in Heart v2f-lite ONNX model for comparison. The built-in Heart v2f-lite ONNX model remains the default; v4 is the lightest pdn v3 option.

### Japanese chibi-tts runtime (`libchibi.so`)

`native/chibi-jni/` is a small Rust `cdylib` JNI crate that calls the pure-Rust APIs of [simulacra-inc/chibi-runtime](https://github.com/simulacra-inc/chibi-runtime) pinned to commit `5108208f8384fe90f5bcc4cec58a6d9a9b08fb5d` (toolchain **Rust 1.95.0**, edition 2024; no `wasm-bindgen` or JS glue on non-`wasm32` targets). It loads `chibi-core::gguf::read`, `chibi_yomi::words::Words::parse`, `chibi_yomi::model::Model::read`, `chibi_yomi::layer1::layer1` and `chibi_tts::model::Model::synthesize`, catches Rust panics at every JNI boundary and keeps a thread-local last error. Java (`ChibiEngine.java`) NFKC-normalizes input and splits sentences like `chibi-runtime/js/frontend.js`, checking cancellation between sentences; peak limiting scales the whole clip to 0.99 when the model exceeds 1.0, and the real model `sample_rate` is read from `tts_model.config.sample_rate` (resampled to 24 kHz if needed).

`jniLibs/arm64-v8a/libchibi.so` is **not** built by `build-apk.sh` and Cargo is never needed on the phone. It is built in GitHub Actions (`.github/workflows/build-chibi.yml`, `workflow_dispatch` or on `native/chibi-jni/**` changes) for `aarch64-linux-android` with Android NDK r27c and:

```
RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384 -C target-feature=+neon"
cargo build --release --target aarch64-linux-android --manifest-path native/chibi-jni/Cargo.toml
```

The workflow strips the library, verifies with `llvm-readelf` that `DT_NEEDED` contains only `libc.so`/`libm.so`/`libdl.so`/`liblog.so` and that LOAD segments are 16 KiB aligned, uploads it as the `libchibi-arm64-v8a` artifact and commits it back to `main`. Without `libchibi.so`, the app still builds and all English voices work unchanged; the Japanese section in the model switcher shows the load error.

Models are **never bundled in the APK**. They are downloaded on demand by the app into `filesDir/mesm-models/chibi/` with SHA-256 verification, using the pinned Hugging Face revisions from `chibi-runtime/js/catalog.mjs`:

| File | Repository @ revision | Bytes | SHA-256 |
| --- | --- | --- | --- |
| `chibi-tts-int4.gguf` | `simulacra-inc/chibi-tts` @ `f1d97065f3bd87586e2af41aef24e9acc8569c95` | 3,100,096 | `1679d028b8a70e3fe5838b1b96be94ec3f97dd375dfd7122b038b9cdd1004fe2` |
| `chibi-yomi-int4.gguf` | `simulacra-inc/chibi-yomi` @ `d76d99c3c193db5bdd3086cb1723e80fb70749fd` | 6,764,960 | `a3257c28c7c8666c9918bcd59e9865098d94382af58bb515198816bade85a873` |
| `words.tsv` | `simulacra-inc/chibi-yomi` @ `d76d99c3c193db5bdd3086cb1723e80fb70749fd` | 193,974 | `81fe65501b38d1428b8b23b721163d4cd80a2add9789f30fa1b66f799c0e5c3e` |

Tap "Download Japanese models" in the app's model switcher; status after synthesis reports chibi init ms, synth ms and the real-time factor.

### Repository size / large binaries

`jniLibs/arm64-v8a/libonnxruntime.so` is ~19 MB. For a smaller git checkout, move it to Git LFS or fetch it from the official `onnxruntime-android` AAR in a setup script before running `build-apk.sh`.

## Install

Install `build/app.apk`, then enable **CitrusVoice** under Android Settings → Accessibility → Text-to-speech output → Preferred engine. Tap "Speak test phrase" in the app to test on-device synthesis.

## Per-app aliases

`assets/aliases_config.json` maps installed packages to a locale, voice, speed and effect id. `CitrusTtsService` resolves the calling app's UID to its packages and applies the matching alias; unmatched requests use the requested locale/voice or the active mesm-tts voice selected in the app.

## Licenses

- App source: Apache-2.0
- [mesm-tts](https://github.com/mesmertech/mesm-tts) G2P/lexicon, voices and `pdn.wasm`/`pdn.aot`: Apache-2.0 (Heart v2f-lite ONNX model included in `assets/mesm/`; downloadable voices are fetched from the public Hugging Face repo)
- [ONNX Runtime Android 1.21.0](https://github.com/microsoft/onnxruntime): MIT (`libs/`, `jniLibs/`)
- [WAMR](https://github.com/bytecodealliance/wasm-micro-runtime): Apache-2.0 with LLVM exception (`native/pdn/`, `jniLibs/arm64-v8a/libpdnwasm.so`, `assets/mesm/pdn/pdn.aot`)
- [chibi-runtime](https://github.com/simulacra-inc/chibi-runtime) (`chibi-core`, `chibi-tts`, `chibi-yomi`): Apache-2.0 (`native/chibi-jni/`, `jniLibs/arm64-v8a/libchibi.so`, downloadable chibi GGUF models)
