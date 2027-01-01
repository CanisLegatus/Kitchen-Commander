#!/usr/bin/env bash
set -euo pipefail
apk=${1:?Usage: verify-apk.sh path/to/apk}
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
tools="$sdk/build-tools/35.0.0"
test -x "$tools/apksigner"
signature=$("$tools/apksigner" verify --verbose --print-certs "$apk")
printf '%s\n' "$signature"
if [[ -n ${KC_EXPECTED_CERT_SHA256:-} ]]; then
    actual=$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' <<< "$signature" | tr '[:upper:]' '[:lower:]')
    test "$actual" = "$(tr '[:upper:]' '[:lower:]' <<< "$KC_EXPECTED_CERT_SHA256")"
fi
"$tools/zipalign" -c -P 16 4 "$apk"
badging=$("$tools/aapt2" dump badging "$apk")
grep -F "package: name='io.github.canislegatus.kitchencommander'" <<< "$badging"
grep -Fx "native-code: 'arm64-v8a' " <<< "$badging" || grep -Ex "native-code: 'arm64-v8a'[[:space:]]*" <<< "$badging"
if grep -q "uses-permission: name='android.permission.INTERNET'" <<< "$badging"; then
    echo "Unexpected Internet permission" >&2
    exit 1
fi
archive=$(unzip -Z1 "$apk")
test "$(grep -xc 'lib/arm64-v8a/libonnxruntime\.so' <<< "$archive")" -eq 1
for item in lib/arm64-v8a/libonnxruntime.so lib/arm64-v8a/libonnxruntime4j_jni.so lib/arm64-v8a/libsherpa-onnx-jni.so \
  assets/neural/intent.onnx assets/neural/vocab.txt assets/neural/model.properties \
  assets/neural/prototypes.tsv assets/neural/directions.tsv assets/licenses/RuBERT-tiny-turbo.txt \
  assets/voice/asr/encoder.onnx assets/voice/asr/decoder.onnx assets/voice/asr/joiner.onnx assets/voice/asr/tokens.txt \
  assets/voice/silero.onnx assets/voice/tts/dmitri.onnx assets/voice/tts/tokens.txt \
  assets/voice/tts/denis/denis.onnx assets/voice/tts/denis/tokens.txt assets/voice/tts/denis/MODEL_CARD \
  assets/voice/ru-bpe.vocab assets/voice/ru-ipa.tsv; do
    grep -Fx "$item" <<< "$archive"
done

# Verify that Android's dynamic linker can match every versioned ONNX import.
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
unzip -q "$apk" 'lib/arm64-v8a/*.so' -d "$scratch"
# ZIP alignment alone does not establish native ELF page-size compatibility.
for elf in "$scratch"/lib/arm64-v8a/*.so; do
    alignments=$(readelf -lW "$elf" | awk '/^[[:space:]]*LOAD[[:space:]]/{print $NF}')
    test -n "$alignments"
    while IFS= read -r alignment; do
        if (( alignment < 16384 )); then
            echo "ELF not 16 KiB aligned: $elf ($alignment)" >&2
            exit 1
        fi
    done <<< "$alignments"
done
native="$scratch/lib/arm64-v8a"
imports=$(readelf --dyn-syms --wide "$native/libonnxruntime4j_jni.so" |
    awk '$7 == "UND" && $8 ~ /^Ort.*@VERS_/ {print $8}' | sort)
exports=$(readelf --dyn-syms --wide "$native/libonnxruntime.so" |
    awk '$7 != "UND" && $8 ~ /^Ort.*@@VERS_/ {gsub("@@", "@", $8); print $8}' | sort)
test "$(wc -l <<< "$imports")" -eq 3
test -z "$(comm -23 <(printf '%s\n' "$imports") <(printf '%s\n' "$exports"))"
printf '%s\n' "$imports"
