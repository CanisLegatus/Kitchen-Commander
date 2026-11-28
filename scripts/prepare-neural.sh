#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

revision=93769a3baad2b037e5c2e4312fccf6bcfe082bf1
root="$PWD/.cache/rubert"
source_dir="$root/source"
mkdir -p "$source_dir/1_Pooling" .cache/downloads
scratch=$(mktemp -d "$root/staging.XXXXXX")
trap 'rm -rf "$scratch"' EXIT
valid() { printf '%s  %s\n' "$1" "$2" | sha256sum --check --status; }
fetch() {
    local hash=$1 url=$2 dest=$3
    if ! valid "$hash" "$dest"; then
        curl -fL --retry 4 --retry-delay 2 "$url" -o "$scratch/download"
        valid "$hash" "$scratch/download"
        mv "$scratch/download" "$dest"
    fi
}
while read -r sha file; do
    fetch "$sha" "https://huggingface.co/sergeyzh/rubert-tiny-turbo/resolve/$revision/$file" "$source_dir/$file"
done < scripts/neural/source.sha256

ort=onnxruntime-android-1.28.0.aar
fetch f351a0638696f54b35184290dbc001d66daae17281ad0b548d2c70347d53b8a9 \
    "https://repo.maven.apache.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/1.28.0/$ort" ".cache/downloads/$ort"
mkdir -p "$scratch/runtime"
# The Sherpa AAR already ships libonnxruntime.so. Extract only the Java binding.
unzip -q ".cache/downloads/$ort" classes.jar 'jni/*/libonnxruntime4j_jni.so' -d "$scratch/runtime"

python=${KC_NEURAL_PYTHON:-"$root/env/bin/python"}
if [[ -z ${KC_NEURAL_PYTHON:-} ]]; then
    if [[ ! -x "$python" ]]; then python3 -m venv "$root/env"; fi
    requirements=$(sha256sum scripts/neural/requirements.txt)
    if [[ ! -f "$root/env/requirements.sha256" || $(cat "$root/env/requirements.sha256") != "$requirements" ]]; then
        "$python" -m pip install --index-url https://download.pytorch.org/whl/cpu torch==2.11.0
        "$python" -m pip install -r scripts/neural/requirements.txt
        printf '%s\n' "$requirements" > "$root/env/requirements.sha256"
    fi
fi
"$python" scripts/neural/bind-runtime.py "$scratch/runtime/jni"
"$python" scripts/neural/export.py "$source_dir" "$scratch/output" "$revision"
rm -rf "$root/runtime" "$root/output"
mv "$scratch/runtime" "$scratch/output" "$root/"
