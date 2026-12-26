# CitrusVoice

An Android system text-to-speech engine with per-app voice aliases, built **without Gradle** — plain Java + Android framework + ONNX Runtime Android.

English speech is synthesized fully on-device with [mesm-tts](https://github.com/mesmertech/mesm-tts) (Misaki G2P in pure Java + the bundled Heart v2f-lite ONNX model, 24 kHz). Voice metadata is loaded from `assets/mesm/voices.json`; additional Heart v2 ONNX models and Phonon voices from the same public catalog can be downloaded and switched in the app. Heart v3/v4 exist only as `.pdn` web bundles, not ONNX. Other languages fall back to an installed Android TTS engine (e.g. Google TTS).

## Build

```bash
bash build-apk.sh .
```

Output: `build/app.apk`. Requires the Android SDK build tools (`javac`, `aapt2`, `d8`, `apksigner`) and `~/android-sdk/android-36/android.jar`. No Gradle, Kotlin, AndroidX, or computer builds needed — it runs inside Buddy's Linux on the phone.

`libs/onnxruntime-classes.jar` is dexed into `classes.dex`; `jniLibs/arm64-v8a/*.so` are packaged uncompressed and 16 KiB page-aligned into `lib/arm64-v8a/`; `assets/mesm/` holds the G2P lexicon, tokenizer, voice catalog and built-in Heart v2f-lite model.

Bump `versionCode` in `app.properties` before installing an update.

### Repository size / large binaries

`jniLibs/arm64-v8a/libonnxruntime.so` is ~19 MB. For a smaller git checkout, move it to Git LFS or fetch it from the official `onnxruntime-android` AAR in a setup script before running `build-apk.sh`.

## Install

Install `build/app.apk`, then enable **CitrusVoice** under Android Settings → Accessibility → Text-to-speech output → Preferred engine. Tap "Speak test phrase" in the app to test on-device synthesis.

## Per-app aliases

`assets/aliases_config.json` maps installed packages to a locale, voice, speed and effect id. `CitrusTtsService` resolves the calling app's UID to its packages and applies the matching alias; unmatched requests use the requested locale/voice or the active mesm-tts voice selected in the app.

## Licenses

- App source: Apache-2.0
- [mesm-tts](https://github.com/mesmertech/mesm-tts) G2P/lexicon and voices: Apache-2.0 (Heart v2f-lite ONNX model included in `assets/mesm/`)
- [ONNX Runtime Android 1.21.0](https://github.com/microsoft/onnxruntime): MIT (`libs/`, `jniLibs/`)
