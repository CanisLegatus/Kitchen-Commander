# Build and verify

Install JDK 17, Python 3.12 with venv, Bash, curl, tar with bzip2, coreutils, unzip, binutils (for `readelf`), and Android SDK Platform 35 plus Build Tools 35.0.0. Set `ANDROID_HOME` or configure the SDK in Gradle. An NDK and CMake are optional because upstream supplies prebuilt Android libraries. The Gradle 8.10.2 wrapper checks the distribution's SHA-256.

```sh
./gradlew :shared:jvmTest :app:lintRelease :app:assembleRelease
scripts/verify-apk.sh app/build/outputs/apk/release/app-release.apk
```

The first build prepares and verifies the pinned Silero, Zipformer, Piper and RuBERT assets. The Python build environment, archive downloads and generated graphs stay under `.cache`. An existing Python environment with the pinned [export requirements](../scripts/neural/requirements.txt) can be selected with `KC_NEURAL_PYTHON`. The app works offline.

## Native inference smoke test

```sh
./gradlew :app:prepareVoice
python3 -m venv .cache/voice-venv
.cache/voice-venv/bin/pip install sherpa-onnx==2.0.3
KC_VOICE_PYTHON="$PWD/.cache/voice-venv/bin/python" ./gradlew :shared:jvmTest
```

The native test writes wave files and a JSON result to `.cache/voice`. It checks upstream recordings, and it uses the app's IPA frontend with the exact shipped model files to synthesize, segment, recognize and dispatch example commands. It measures Linux inference, distinct from real-time microphone capture and playback on Android.

Run the verified RuBERT export, compare Kotlin token IDs with Sentence Transformers and exercise the three command routes on the independent text corpus.

```sh
./gradlew :app:prepareNeural
KC_NEURAL_TEST=1 ./gradlew :shared:jvmTest
```

The model export writes a parity, accuracy and latency report to `.cache/rubert/output/model-report.json`. The JVM test writes the per-mode counts to its test report.

To test on an x86_64 emulator, run `./gradlew -PkcAbi=x86_64 :app:assembleDebug` and `python3 scripts/android-smoke.py app/build/outputs/apk/debug/app-debug.apk .cache/android-smoke`.

## Signing and release

Local builds without custom signing environment variables use the Android SDK debug key and are suitable for development. Set `KC_KEYSTORE`, `KC_STORE_PASSWORD`, `KC_KEY_ALIAS` and `KC_KEY_PASSWORD` to use a dedicated key. GitHub Actions uses the existing encrypted `KC_KEYSTORE_BASE64` and `KC_STORE_PASSWORD` secrets on main and version tags. The known release certificate SHA-256 is checked; do not generate a replacement key for routine updates. Pull requests use the development key and cannot publish. The First Contact signing certificate is self-signed for direct installation. Updates to an installed release need the same signing key.

Every push to main automatically builds a signed ARM64 APK and stores it with its SHA-256 as an Actions artifact. To publish, update version name/code and the matching `release-request.json` with `publish: true` in the same commit, or dispatch the reviewed request from main with the publish input enabled. The full real-model JVM, Android lint, signed ARM64 packaging, certificate and checksum checks must pass on the release SHA before Actions creates the tag and release. A separate device smoke runs on ordinary main pushes; explicit workflow dispatch with inject_audio enables virtual microphone testing (and optional soak). The release gate does not require the emulator virtual audio HAL, which returned zero PCM in CI; physical background voice reliability must be verified separately. A direct matching version tag also works. Ordinary commits do not publish; existing releases are never silently overwritten. Inspect signature output with `apksigner verify --print-certs`.
