# Kitchen Commander

- Use the checked-in Gradle wrapper. JDK 17 and the Android 35 SDK are the baseline.
- Put platform-neutral timer, recipe, parsing and presentation behavior in `shared/src/commonMain`. Use `app` for Android permissions, audio, alarms and storage adapters.
- Preserve local inference and the Android app's lack of Internet permission. Do not retain microphone PCM.
- Keep Russian command coverage in the common tests. Run the real Sherpa model smoke test after changes to model selection, Russian pronunciation, activation or intent handling.
- Use the pinned asset preparation script to update models. Preserve provenance and licenses in `docs/models.md`.
- Never track signing material, local build caches or binaries.
