# Architecture

```mermaid
flowchart LR
    UI["Compose Multiplatform"] <-->|"commands / StateFlow"| Core["Commander"]
    Capture["Android AudioRecord"] --> VAD["Silero VAD"]
    VAD --> ASR["Russian Zipformer"]
    ASR --> Activation["Activation / normalization"]
    Activation --> Router["Intent router"]
    Router --> Classic["Classic parser"]
    Router --> BERT["RuBERT INT8"]
    Classic --> Resolve["Context and argument validation"]
    BERT --> Resolve
    Resolve --> Core
    Core <--> Timer["Timer engine"]
    Core <--> Recipe["JSON recipe engine"]
    Timer --> DB["SQLDelight / SQLite"]
    Timer --> Alarm["Android AlarmManager"]
    Core --> Replies["Commander / Classic replies"]
    Replies --> Voice["Sherpa Piper TTS / AudioTrack"]
```

The shared Kotlin module contains commands, timer and recipe state, conversation logic, intent ranking and argument resolution, Russian pronunciation, SQLDelight schema, and the Compose UI. A JVM target runs the shared tests. Android supplies the audio, clock, persistence driver, service, notification, and permission adapters. Linux and Windows app packaging and device adapters are future work.

The Android main thread serializes command dispatch, alarm delivery and session state. The capture loop runs inference on an I/O dispatcher, using 16 kHz mono PCM. A circular history adds up to 100 ms before each VAD segment. A single worker handles replies in order with a separate queue for timer alerts. It stops capture during speech and the fallback alert, then clears VAD and capture history before restarting. One partial wake lock belongs to the active microphone session.

The timer engine schedules the earliest due event independently of the activity. Android elapsed realtime drives deadlines during the same boot. The database keeps the wall deadline and boot count to restore timers after a reboot. The app requests exact alarms when allowed and uses inexact wakeups otherwise. Keeping the session active also schedules deadlines in-process. Android force-stop prevents background delivery until the user opens the app again.

Recipe confirmation advances the active step. Timer-linked reminders are cleared when that timer ends, and cancellation of a timer awaited by a recipe ends that recipe. Canceling the recipe itself stops its instructions and leaves the timer available on the main screen. Recipe progress and journal entries are in memory. Active timers survive process restart.


Hybrid dispatches an unambiguous Classic result immediately and uses BERT for unknown or ambiguous commands. Classic mode bypasses native BERT. BERT Only skips Classic classification and uses the same resolver and dispatcher. Activation gates commands, with a narrow path for unsolicited replies while a recipe awaits confirmation. Timer selection, duration parsing, negation and cancellation confirmation are validated by shared Kotlin. Clarification replies fill a pending argument in the existing command window.

The Android service starts model loading asynchronously for Hybrid and BERT Only sessions. The adapter serializes loading, inference and closing with a coroutine mutex and reuses one ONNX session. File mapping, tokenization and inference run on the I/O dispatcher. When recognition completes, the core checks that the session, mode and relevant context still match before dispatch. The diagnostic text field runs both engines with a snapshot of the current context and leaves timer and recipe state untouched.
