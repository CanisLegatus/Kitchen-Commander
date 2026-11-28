# Changelog

## 0.1.1

- Preserve the onset of speech until Silero closes a segment and accept additional Russian wake-word variants.
- Keep the microphone open after a standalone wake word. Use the start of speech to decide whether a follow-up arrived in time.
- Show when the wake word was missed, the transcript was empty, or speech playback failed. Reopen a microphone that stops delivering audio.

## 0.1.0 — First Contact

- Local Russian speech recognition and speech synthesis with Sherpa-ONNX.
- Hands-free kitchen sessions with activation phrases «Коммандер» and «Таймер».
- Parallel named timers, persistence, background alerts, and three guided recipes.
- Commander and Classic modes, Compose Multiplatform screens, and an in-memory event journal.
- Signed Android ARM64 APK with an offline model bundle.
