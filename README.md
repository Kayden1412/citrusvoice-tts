# CitrusVoice

An Android system text-to-speech engine with per-app voice aliases, built **without Gradle** — plain Java + Android framework + ONNX Runtime Android.

English speech is synthesized fully on-device with [mesm-tts](https://github.com/mesmertech/mesm-tts) (Misaki G2P in pure Java, 24 kHz). Voice metadata is loaded from `assets/mesm/voices.json`; the built-in default is still Heart v2f-lite ONNX. Extra downloadable voices from the same public catalog can be switched in the app:

- Heart v2 ONNX int8 models (`v2f-lite`, `v2g`, `v2f`) and Phonon (`pv`) voices.
- Heart v2 fp32-compute ONNX twins (`onnx/heart/*_noint8.onnx`), labelled **ONNX fp32**.
- Heart v3/v4 `.pdn` bundles (`v4`, `v3`, `v2g_v3`), run by the bundled `assets/mesm/pdn/pdn.wasm` engine through a small native WAMR runtime (`libpdnwasm.so`), labelled **pdn v3**. pdn v3 voices are marked unavailable (and never selected) if `libpdnwasm.so` is not present in the APK; there is no WebView fallback.

Other languages fall back to an installed Android TTS engine (e.g. Google TTS).

## Build

```bash
bash build-apk.sh .
```

Output: `build/app.apk`. Requires the Android SDK build tools (`javac`, `aapt2`, `d8`, `apksigner`) and `~/android-sdk/android-36/android.jar`. No Gradle, Kotlin, AndroidX, or computer builds needed — it runs inside Buddy's Linux on the phone.

`libs/onnxruntime-classes.jar` is dexed into `classes.dex`; `jniLibs/arm64-v8a/*.so` are packaged uncompressed and 16 KiB page-aligned into `lib/arm64-v8a/`; `assets/mesm/` holds the G2P lexicon, tokenizer, voice catalog, built-in Heart v2f-lite model and the pdn v3 `pdn.wasm` engine.

Bump `versionCode` in `app.properties` before installing an update.

Run the desktop pure-Java checks with `./test-g2p.sh` (G2P regressions plus `PdnModelCheck`: PDN1 header parsing, descriptor packing and error cases).

### pdn v3 runtime (`libpdnwasm.so`)

`assets/mesm/pdn/pdn.wasm` (208,710 bytes, sha256 `365dd49e1199b20abb84dfafbc1239d1685d005fd6cac9c3ed8b2d3b8d25f609`) comes from `https://huggingface.co/mesmertech/mesm-tts/resolve/main/web/v3/engine/pdn.wasm`. It is executed natively by `jniLibs/arm64-v8a/libpdnwasm.so`, built from the C sources in `native/pdn/` with [WAMR](https://github.com/bytecodealliance/wasm-micro-runtime) (fast interpreter + SIMD128 via SIMDe; no JIT/AOT, pthread, WASI or libc builtins). To rebuild it, use an Android NDK on a Linux x86_64 host:

```bash
git clone https://github.com/bytecodealliance/wasm-micro-runtime /tmp/wamr
git -C /tmp/wamr checkout e2666d712d07d3a156f040659eb1751d7f3f0ba6   # tested revision
export ANDROID_NDK_HOME=/path/to/android-ndk-r27c
cmake -S native/pdn -B build/pdnwasm \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=24 -DCMAKE_BUILD_TYPE=Release \
  -DWAMR_ROOT_DIR=/tmp/wamr -DWAMR_BUILD_PLATFORM=android -DWAMR_BUILD_TARGET=AARCH64
cmake --build build/pdnwasm -j
cp build/pdnwasm/libpdnwasm.so jniLibs/arm64-v8a/
```

WAMR's CMake fetches SIMDe (MIT) during configure, or pass `-DFETCHCONTENT_SOURCE_DIR_SIMDE=/path/to/simde` for an offline build. Without `libpdnwasm.so`, `build-apk.sh` still builds and the app runs normally, but the three pdn v3 voices are shown as unavailable. The `libpdnwasm.so` checked in here was built on an aarch64 machine where the NDK's x86_64 clang cannot run, using an aarch64 musl-gcc build of the same sources plus `pdn_shim.c` (an `__errno_location` shim) and bionic stub libraries only for their `DT_NEEDED` names; the NDK recipe above is the supported rebuild path on an x86_64 host.

Performance note: WAMR's interpreter is correct but much slower than a browser's V8 on these graphs. On the test phone, the built-in test phrase with Heart v4 produced 6.8 s of audio in about 11 s; standalone timings were about 0.6 s per 0.8 s of v4 audio, 1 s per 0.8 s of v3 and 3 s per 1.1 s of v2g_v3 on the same aarch64 CPU. The built-in Heart v2f-lite ONNX model remains the default; v4 is the lightest pdn v3 option.

### Repository size / large binaries

`jniLibs/arm64-v8a/libonnxruntime.so` is ~19 MB. For a smaller git checkout, move it to Git LFS or fetch it from the official `onnxruntime-android` AAR in a setup script before running `build-apk.sh`.

## Install

Install `build/app.apk`, then enable **CitrusVoice** under Android Settings → Accessibility → Text-to-speech output → Preferred engine. Tap "Speak test phrase" in the app to test on-device synthesis.

## Per-app aliases

`assets/aliases_config.json` maps installed packages to a locale, voice, speed and effect id. `CitrusTtsService` resolves the calling app's UID to its packages and applies the matching alias; unmatched requests use the requested locale/voice or the active mesm-tts voice selected in the app.

## Licenses

- App source: Apache-2.0
- [mesm-tts](https://github.com/mesmertech/mesm-tts) G2P/lexicon, voices and `pdn.wasm`: Apache-2.0 (Heart v2f-lite ONNX model included in `assets/mesm/`; downloadable voices are fetched from the public Hugging Face repo)
- [ONNX Runtime Android 1.21.0](https://github.com/microsoft/onnxruntime): MIT (`libs/`, `jniLibs/`)
- [WAMR](https://github.com/bytecodealliance/wasm-micro-runtime): Apache-2.0 with LLVM exception (`native/pdn/`, `jniLibs/arm64-v8a/libpdnwasm.so`)
- [SIMDe](https://github.com/simd-everywhere/simde): MIT (compiled into `libpdnwasm.so` for SIMD128 emulation)
