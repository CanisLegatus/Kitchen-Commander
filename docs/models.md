# Offline voice models

| Component | Shipped artifact | Origin and terms |
| --- | --- | --- |
| Runtime | Sherpa-ONNX 2.0.3 Android AAR | [Sherpa-ONNX](https://github.com/k2-fsa/sherpa-onnx/tree/v2.0.3), Apache-2.0. [ONNX Runtime](https://github.com/microsoft/onnxruntime) is MIT with third-party notices. |
| Russian ASR | Small Zipformer RU 2024-09-18, INT8 encoder/joiner and FP32 decoder | [Sherpa export](https://k2-fsa.github.io/sherpa/onnx/pretrained_models/offline-transducer/zipformer-transducer-models.html#sherpa-onnx-small-zipformer-ru-2024-09-18-russian), derived from [Vosk Small Russian](https://huggingface.co/alphacep/vosk-model-small-ru), Apache-2.0. |
| Voice activity | Silero VAD INT8 | [Silero VAD](https://github.com/snakers4/silero-vad), MIT, distributed by Sherpa-ONNX. |
| Russian speech | Piper VITS Dmitri Medium INT8, one male voice at 22.05 kHz | [Piper voices](https://huggingface.co/rhasspy/piper-voices), MIT. The [Sherpa release archive](https://github.com/k2-fsa/sherpa-onnx/releases/tag/tts-models) contains its own model card with dataset provenance and the CC0 statement. |

Zipformer fits a small ARM64 package and decodes the utterances collected by Silero. Activation checks the beginning of the recognized phrase, with a follow-up command window for wake-only phrases. This uses the same Russian model for both activation and command recognition. The MVP has no separate keyword model.

Sherpa-ONNX 2.x can synthesize Piper speech from IPA codepoints. The small checked-in pronunciation table is generated offline from eSpeak NG output, and a Kotlin letter-to-sound fallback handles missing words. The APK includes the generated IPA strings and voice model. The eSpeak executable, native library, and source dictionary are build-time tools and are absent from the APK. Uncommon words can sound less natural than words in the table.

Pinned download URLs and SHA-256 values live in [scripts/prepare-voice.sh](../scripts/prepare-voice.sh).
