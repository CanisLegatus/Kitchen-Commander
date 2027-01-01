# Changelog

## 0.2.3 — reliability pass

- Recover repeated zero-signal capture and temporary recording failures with bounded backoff; distinguish Android policy and user permission from transport failure. Keep the microphone closed while speaking and buffer bounded audio during inference.
- Limit conversational retries, validate activation and pending action identity, reject stale confirmations and explicit missing timer targets. Improve Russian duration parsing and reject conflicting operations.
- Persist pending timer completion and recipe progress, use independent Android timer notifications, make pause/reset reminders follow active cooking time, and retain valid timer rows if one row is unreadable.
- Make permissions, interruption, recovery and pending voice questions actionable; improve timer controls and accessibility.
- Add local regression tests, sequential locked-screen emulator commands, and native alignment/signature checks.

- Verification: full real-model JVM, Android lint, ARM64 signature and packaging checks are required for publication. The virtual emulator microphone returned zero PCM; long-running screen-off voice capture still needs verification on physical Android hardware.

## 0.2.2

- Recognize timer names in cancellation commands such as «Отмени таймер для риса».
- Keep the cancellation pending while the user clarifies the timer by name or number.
- Improve recognition of common cancellation phrases in BERT Only.

## 0.2.1

- Add RuBERT-tiny-turbo INT8 for local Russian intent recognition with Hybrid, Classic and experimental BERT Only modes.
- Resolve durations, timer references, recipe replies and clarifications in shared Kotlin.
- Show the active engine, inference activity, the outcome of the last command, and local diagnostics with text-only comparison.

## 0.1.3

- Accept more natural Russian commands and optional filler words. Use recipe context to understand replies such as «Готова» and «Вода закипела».
- Bias local recognition toward the wake phrase, active timer names, and expected recipe replies.
- Recover microphone interruptions in the running session and distinguish Android capture pauses from speech engine failures.
- Choose between the bundled Dmitri and Denis voices in Settings. Expand the Russian pronunciation dictionary for cooking terms.

## 0.1.2

- Expand the speech speed range to 40–150%, default to 85%, and add pitch control at 75–125%.
- Add an in-app voice command guide, more timer and recipe phrases, and recognition of variants such as «Каммандр» and «Коммандор».
- Save a custom activation phrase and test it with live recognition in Settings.
- Recover stalled microphone capture after screen lock, show background recording status, and offer a shortcut to the system's battery settings.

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
