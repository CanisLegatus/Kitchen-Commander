#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

downloads="$PWD/.cache/downloads"
voice="$PWD/.cache/voice"
mkdir -p "$downloads"
scratch=$(mktemp -d "$PWD/.cache/voice-staging.XXXXXX")
trap 'rm -rf "$scratch"' EXIT

fetch() {
    local tag=$1 filename=$2 hash=$3 path
    path="$downloads/$filename"
    if ! printf '%s  %s\n' "$hash" "$path" | sha256sum --check --status; then
        curl -fL --retry 3 --retry-delay 2             "https://github.com/k2-fsa/sherpa-onnx/releases/download/$tag/$filename"             -o "$scratch/$filename"
        printf '%s  %s\n' "$hash" "$scratch/$filename" | sha256sum --check
        mv "$scratch/$filename" "$path"
    fi
}

asr=sherpa-onnx-small-zipformer-ru-2024-09-18
tts=vits-piper-ru_RU-dmitri-medium-int8
denis=vits-piper-ru_RU-denis-medium-int8
fetch v2.0.3 sherpa-onnx-2.0.3.aar 4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50
fetch asr-models "$asr.tar.bz2" f766cea7df7e7204a5eac9edfba2d05e7546523a88e803f4a110b1865358d51a
fetch asr-models silero_vad.int8.onnx c36d490aff5ab924ca6c7aeec4d8f6bd3d22db6fa17611b9c5b17eae58ac3a20
fetch tts-models "$tts.tar.bz2" 7636793307f634ce54c6e65528a91a61683114f1a6635a08caf64ba6c54e6a63
fetch tts-models "$denis.tar.bz2" d710e29eb7854c42461d16d65d3cef753cc559639ca75806edc75ba71f23af66

out="$scratch/output"
assets="$out/assets/voice"
mkdir -p "$assets/asr" "$assets/tts/denis"
tar -xf "$downloads/$asr.tar.bz2" -C "$scratch" -- "$asr/encoder.int8.onnx" "$asr/decoder.onnx" \
    "$asr/joiner.int8.onnx" "$asr/tokens.txt" "$asr/test_wavs"
tar -xf "$downloads/$tts.tar.bz2" -C "$scratch" -- "$tts/ru_RU-dmitri-medium.onnx" "$tts/tokens.txt" "$tts/MODEL_CARD"
tar -xf "$downloads/$denis.tar.bz2" -C "$scratch" -- "$denis/ru_RU-denis-medium.onnx" "$denis/tokens.txt" "$denis/MODEL_CARD"
cp "$downloads/sherpa-onnx-2.0.3.aar" "$out/sherpa.aar"
mv "$scratch/$asr/encoder.int8.onnx" "$assets/asr/encoder.onnx"
mv "$scratch/$asr/decoder.onnx" "$assets/asr/decoder.onnx"
mv "$scratch/$asr/joiner.int8.onnx" "$assets/asr/joiner.onnx"
mv "$scratch/$asr/tokens.txt" "$assets/asr/tokens.txt"
mv "$scratch/$asr/test_wavs" "$out/asr-test-wavs"
mv "$scratch/$tts/ru_RU-dmitri-medium.onnx" "$assets/tts/dmitri.onnx"
mv "$scratch/$tts/tokens.txt" "$assets/tts/tokens.txt"
mv "$scratch/$tts/MODEL_CARD" "$assets/tts/MODEL_CARD"
mv "$scratch/$denis/ru_RU-denis-medium.onnx" "$assets/tts/denis/denis.onnx"
mv "$scratch/$denis/tokens.txt" "$scratch/$denis/MODEL_CARD" "$assets/tts/denis/"
cp "$downloads/silero_vad.int8.onnx" "$assets/silero.onnx"

mkdir -p "$voice"
rm -rf "$voice/assets" "$voice/asr-test-wavs"
mv "$out"/assets "$out"/asr-test-wavs "$out"/sherpa.aar "$voice/"
