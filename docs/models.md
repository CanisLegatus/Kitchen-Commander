# Offline voice models

| Component | Shipped artifact | Origin and terms |
| --- | --- | --- |
| Runtime | Sherpa-ONNX 2.0.3 Android AAR | [Sherpa-ONNX](https://github.com/k2-fsa/sherpa-onnx/tree/v2.0.3), Apache-2.0. [ONNX Runtime](https://github.com/microsoft/onnxruntime) is MIT with third-party notices. |
| Russian ASR | Small Zipformer RU 2024-09-18, INT8 encoder/joiner and FP32 decoder | [Sherpa export](https://k2-fsa.github.io/sherpa/onnx/pretrained_models/offline-transducer/zipformer-transducer-models.html#sherpa-onnx-small-zipformer-ru-2024-09-18-russian), derived from [Vosk Small Russian](https://huggingface.co/alphacep/vosk-model-small-ru), Apache-2.0. |
| Voice activity | Silero VAD INT8 | [Silero VAD](https://github.com/snakers4/silero-vad), MIT, distributed by Sherpa-ONNX. |
| Russian speech | Piper VITS Dmitri and Denis Medium INT8, two selectable voices at 22.05 kHz | [Piper voices](https://huggingface.co/rhasspy/piper-voices), MIT. The pinned [Sherpa archives](https://github.com/k2-fsa/sherpa-onnx/releases/tag/tts-models) each include a model card documenting training provenance and the CC0 dataset. |

Zipformer decodes utterances collected by Silero using modified beam search. Per-utterance hotwords include the current activation phrase, active timer names and expected recipe replies. The checked-in `app/src/main/assets/voice/ru-bpe.vocab` is the text export of the pinned Zipformer archive's `bpe.model` for Sherpa's BPE encoder. To regenerate it for a model update, use SentencePiece 0.2.1 and export each ID in vocabulary order as its UTF-8 piece, a space, and its score to nine significant digits. Activation also uses the transcript and opens a follow-up window for wake-only phrases.

Sherpa-ONNX 2.x can synthesize Piper speech from IPA codepoints. The checked-in pronunciation table is generated offline from eSpeak NG output, and a Kotlin letter-to-sound fallback handles missing words. The APK includes the IPA strings and both voice models. The eSpeak executable, native library, and source dictionary are build-time tools and are absent from the APK. Uncommon words can sound less natural than words in the table.

Pinned download URLs and SHA-256 values live in [scripts/prepare-voice.sh](../scripts/prepare-voice.sh).
