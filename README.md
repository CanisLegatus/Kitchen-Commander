# Kitchen Commander

![Illustrated product concept for Kitchen Commander](assets/readme-hero.webp)

Kitchen Commander is an offline Russian voice assistant for cooking. Start a kitchen session, put the phone down, and run several named timers or follow a recipe by voice.

[Download the signed Android ARM64 APK](https://github.com/CanisLegatus/Kitchen-Commander/releases/download/v0.2.1/Kitchen-Commander-v0.2.1-android-arm64.apk) · [Release and SHA-256](https://github.com/CanisLegatus/Kitchen-Commander/releases/tag/v0.2.1)

## What it does

- Starts, pauses, adjusts, and announces parallel timers. Active timers are stored in SQLite.
- Walks through three included JSON recipes with spoken instructions, confirmations, and timed reminders.
- Listens in the background during an active kitchen session, including when the screen is off, subject to Android microphone access and power management.
- Supports two response styles, Commander and Classic, with a Russian Material 3 interface and a private in-memory event journal.
- Runs Silero VAD, Russian Zipformer transcription, RuBERT-tiny-turbo intent detection, and Piper speech synthesis on device. The APK includes all four models.

<img src="assets/android-kitchen-screen.webp" alt="Kitchen Commander running on an Android 15 emulator with two active timers" width="340">

[Release verification and performance report (Russian)](docs/delivery.md).

## Установка и голосовые команды

Установи APK на Android 8.0 или новее (ARM64). При установке из браузера или файлового менеджера Android может попросить разрешить установку из этого источника. Открой приложение, нажми «Начать сессию», разреши микрофон и уведомления.

- «Коммандер, макароны на две минуты».
- «Таймер, пельмешки на десять минут».
- «Коммандер, сколько осталось макаронам?»
- «Коммандер, добавь пельмешкам две минуты».
- «Коммандер, готовим пельмени». Когда Коммандер попросит подтверждение, ответь «Готово».
- «Коммандер, закончили готовить». Сессия остановится, а активные таймеры продолжат отсчёт.

Полный список есть в приложении в разделе **Настройки → Голосовые команды** и в [голосовом протоколе](docs/voice-protocol.md). Там же в настройках можно задать и проверить своё слово активации, изменить скорость и высоту голоса.

В разделе **Настройки → Интеллектуальный движок** доступны три режима. В **Hybrid** сначала работают шаблоны, а BERT подключается к незнакомым и неоднозначным фразам. **Classic** использует шаблоны. Экспериментальный **BERT Only** определяет намерения принятых команд нейросетью. Источник и результат последней команды видны на главном экране, оценки и аргументы — в журнале. **Проверить фразу** сравнивает движки на введённом тексте без выполнения команды.

Например, при работающем таймере «Пельмени» фраза «Коммандер, накинь пельмешкам ещё пару минут» может продлить его на две минуты. Если неясно, какой таймер или сколько времени имеется в виду, ассистент просит уточнение. [Результаты сравнения](docs/neural-intent.md).

## Troubleshooting

- Start the session while Kitchen Commander is visible and set a timer before locking the device. After the spoken confirmation, try another command with the screen off.
- If HyperOS stops the session in the background, check the microphone permission, notification settings and per-app battery restrictions. The app's settings screen links to the Android diagnostics that are available on the device.
- When exact alarms are disabled, system wakeups for timers may be delayed during idle outside a kitchen session. Enable them in **Настройки → Диагностика** if the device offers the permission.
- If voice commands fail, speak the wake word clearly and inspect the local journal. Timer controls are also available on screen.

## Platform and development

Android ARM64 is the release platform. The shared Kotlin/Compose logic compiles for JVM. Linux and Windows device adapters and installers are on the roadmap.

The project uses Kotlin Multiplatform, Compose Multiplatform and Material 3, Coroutines, SQLDelight, and Sherpa-ONNX. Start with the [architecture diagram](docs/architecture.md), [build and test instructions](docs/build.md), [environment audit](docs/environment.md), and [model sources and licenses](docs/models.md).

Voice recognition uses short in-memory segments. There are no accounts, analytics, advertising, network permission or recorded-audio files. Timer state and settings stay on the device. The on-screen event journal contains recent text and is cleared when the app process ends.

Current limitations include a single active recipe, in-memory recipe progress, and an ASR-based wake word. Kitchen acoustics and device power management can affect responsiveness. The app can continue manual timing if voice inference fails. See [the Apache-2.0 license](LICENSE) for project source and the [model inventory](docs/models.md) for third-party terms.
