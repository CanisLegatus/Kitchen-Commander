#!/usr/bin/env python3
"""Run the release model files through Sherpa-ONNX on local WAV audio."""
import array
import json
import pathlib
import sys
import time
import wave

import sherpa_onnx as sherpa

root = pathlib.Path(sys.argv[1])
assets = root / "assets" / "voice"
samples_dir = root / "smoke-audio"
samples_dir.mkdir(exist_ok=True)
phrases = json.load(sys.stdin)
started = time.perf_counter()
asr = sherpa.OfflineRecognizer.from_transducer(
    encoder=str(assets / "asr/encoder.onnx"),
    decoder=str(assets / "asr/decoder.onnx"),
    joiner=str(assets / "asr/joiner.onnx"),
    tokens=str(assets / "asr/tokens.txt"),
    num_threads=2,
)
tts = sherpa.OfflineTts(sherpa.OfflineTtsConfig(model=sherpa.OfflineTtsModelConfig(
    vits=sherpa.OfflineTtsVitsModelConfig(
        model=str(assets / "tts/dmitri.onnx"),
        tokens=str(assets / "tts/tokens.txt"),
        # Keep synthetic fixtures repeatable across smoke test runs.
        noise_scale=0.0, noise_scale_w=0.0,
    ),
    num_threads=2,
)))
model_load_ms = round((time.perf_counter() - started) * 1000)
vad_config = sherpa.VadModelConfig(silero_vad=sherpa.SileroVadModelConfig(
    model=str(assets / "silero.onnx"), threshold=0.5, min_silence_duration=0.43,
    min_speech_duration=0.12, max_speech_duration=12,
))

def load_wav(path):
    with wave.open(str(path), "rb") as source:
        assert source.getnchannels() == 1 and source.getsampwidth() == 2, path
        raw = array.array("h", source.readframes(source.getnframes()))
        if sys.byteorder != "little":
            raw.byteswap()
        rate = source.getframerate()
        if rate == 16000:
            return [value / 32768 for value in raw]
        # Linearly resample clean PCM fixtures to the 16 kHz capture rate.
        output = []
        for i in range(int((len(raw) - 1) * 16000 / rate)):
            position = i * rate / 16000
            left = int(position)
            fraction = position - left
            output.append((raw[left] * (1 - fraction) + raw[left + 1] * fraction) / 32768)
        return output

def decode(path):
    pcm = [0.0] * 3200 + load_wav(path) + [0.0] * 16000
    vad = sherpa.VoiceActivityDetector(vad_config)
    decoded = []
    for start in range(0, len(pcm) - 511, 512):
        vad.accept_waveform(pcm[start:start + 512])
        while not vad.empty():
            segment = vad.front
            lead = pcm[max(0, segment.start - 1600):segment.start]
            stream = asr.create_stream()
            tail = [0.0] * 1920 if len(segment.samples) < 16000 else []
            stream.accept_waveform(16000, lead + list(segment.samples) + tail)
            asr.decode_stream(stream)
            decoded.append(stream.result.text)
            vad.pop()
    return " ".join(part for part in decoded if part).strip()

result = {"sherpa": "2.0.3", "load_ms": model_load_ms, "upstream": [], "commands": []}
for path in sorted((root / "asr-test-wavs").glob("*.wav")):
    began = time.perf_counter()
    transcript = decode(path)
    result["upstream"].append({
        "file": path.name, "transcript": transcript, "decode_ms": round((time.perf_counter() - began) * 1000),
    })
assert any(any("а" <= char.lower() <= "я" for char in item["transcript"]) for item in result["upstream"])
for index, (text, phonemes) in enumerate(phrases.items()):
    generation = sherpa.GenerationConfig()
    generation.speed = 1.05
    generation.phoneme_codepoints = phonemes
    began = time.perf_counter()
    audio = tts.generate(text, generation)
    synthesis_ms = round((time.perf_counter() - began) * 1000)
    path = samples_dir / f"sample-{index}.wav"
    assert len(audio.samples) > 0 and max(abs(x) for x in audio.samples) > 0.01, text
    raw = array.array("h", (round(max(-1.0, min(1.0, x)) * 32767) for x in audio.samples))
    if sys.byteorder != "little":
        raw.byteswap()
    with wave.open(str(path), "wb") as output:
        output.setparams((1, 2, audio.sample_rate, 0, "NONE", "not compressed"))
        output.writeframes(raw.tobytes())
    began = time.perf_counter()
    result["commands"].append({
        "phrase": text, "transcript": decode(path), "tts_ms": synthesis_ms,
        "decode_ms": round((time.perf_counter() - began) * 1000), "sample_rate": audio.sample_rate,
    })
print(json.dumps(result, ensure_ascii=False))
