# Offline models

| Component | Shipped artifact | Origin and terms |
| --- | --- | --- |
| Runtime | Sherpa-ONNX 2.0.3 Android AAR | [Sherpa-ONNX](https://github.com/k2-fsa/sherpa-onnx/tree/v2.0.3), Apache-2.0. [ONNX Runtime](https://github.com/microsoft/onnxruntime) is MIT with third-party notices. |
| Russian ASR | Small Zipformer RU 2024-09-18, INT8 encoder/joiner and FP32 decoder | [Sherpa export](https://k2-fsa.github.io/sherpa/onnx/pretrained_models/offline-transducer/zipformer-transducer-models.html#sherpa-onnx-small-zipformer-ru-2024-09-18-russian), derived from [Vosk Small Russian](https://huggingface.co/alphacep/vosk-model-small-ru), Apache-2.0. |
| Voice activity | Silero VAD INT8 | [Silero VAD](https://github.com/snakers4/silero-vad), MIT, distributed by Sherpa-ONNX. |
| Russian speech | Piper VITS Dmitri and Denis Medium INT8, two selectable voices at 22.05 kHz | [Piper voices](https://huggingface.co/rhasspy/piper-voices), MIT. The pinned [Sherpa archives](https://github.com/k2-fsa/sherpa-onnx/releases/tag/tts-models) each include a model card documenting training provenance and the CC0 dataset. |
| Semantic intent | RuBERT-tiny-turbo, 312-dimensional embeddings, INT8 ONNX | [Sergey Zh](https://huggingface.co/sergeyzh/rubert-tiny-turbo/tree/93769a3baad2b037e5c2e4312fccf6bcfe082bf1), MIT, based on [RuBERT-tiny2](https://huggingface.co/cointegrated/rubert-tiny2). |

Zipformer decodes utterances collected by Silero using modified beam search. Per-utterance hotwords include the current activation phrase, active timer names and expected recipe replies. The checked-in `app/src/main/assets/voice/ru-bpe.vocab` is the text export of the pinned Zipformer archive's `bpe.model` for Sherpa's BPE encoder. To regenerate it for a model update, use SentencePiece 0.2.1 and export each ID in vocabulary order as its UTF-8 piece, a space, and its score to nine significant digits. Activation also uses the transcript and opens a follow-up window for wake-only phrases.

Sherpa-ONNX 2.x can synthesize Piper speech from IPA codepoints. The checked-in pronunciation table is generated offline from eSpeak NG output, and a Kotlin letter-to-sound fallback handles missing words. The APK includes the IPA strings and both voice models. The eSpeak executable, native library, and source dictionary are build-time tools and are absent from the APK. Uncommon words can sound less natural than words in the table.

Pinned download URLs and SHA-256 values live in [scripts/prepare-voice.sh](../scripts/prepare-voice.sh).


The RuBERT source revision is `93769a3baad2b037e5c2e4312fccf6bcfe082bf1`. The pinned download manifest verifies every upstream file, including the Sentence Transformers configuration and WordPiece vocabulary. The FP32 safetensors SHA-256 is `92ef89061050e29f478b5037430789109fece437a938fe1c4ab686828441d107`. The generated ONNX graph SHA-256 is `1f50551688085d5c45e7f89cee465c669827e37c707d2c58b9e38319b347f9f4`. [Source checksums](../scripts/neural/source.sha256).

Run `./gradlew :app:prepareNeural` to fetch the pinned files and verify the export. It creates a local CPU-only Python environment and writes its outputs to `.cache/rubert/output`. ONNX preserves the attention mask, CLS pooling and L2 normalization specified by the original model. The export caps commands at 64 WordPiece tokens, checks dynamic and padded shapes against Sentence Transformers, quantizes the vocabulary table to signed INT8 per row, and uses dynamic INT8 weights for constant matrix multiplications. The application bundles the vocabulary, precomputed INT8 reference embeddings and calibrated scoring tables. [Export code](../scripts/neural/export.py).

The Android build uses the 1.28.0 ONNX Runtime Java/JNI binding with the 1.28.2 native library shipped by Sherpa. The preparation script extracts the binding and updates the ELF version requirement shared by its three native imports to match Sherpa. Both releases expose ONNX C API 28. APK verification checks that the binding's imports and the runtime's exports match. The package contains one `libonnxruntime.so` per ABI. The APK includes the model and ONNX Runtime license notices. [Preparation script](../scripts/prepare-neural.sh).
