# Architecture

```mermaid
flowchart LR
    UI["Compose Multiplatform"] <-->|"commands / StateFlow"| Core["Commander"]
    Capture["Android AudioRecord"] --> VAD["Silero VAD"]
    VAD --> ASR["Russian Zipformer"]
    ASR --> Intent["Activation and deterministic intent"]
    Intent --> Core
    Core <--> Timer["Timer engine"]
    Core <--> Recipe["JSON recipe engine"]
    Timer --> DB["SQLDelight / SQLite"]
    Timer --> Alarm["Android AlarmManager"]
    Core --> Replies["Commander / Classic replies"]
    Replies --> Voice["Sherpa Piper TTS / AudioTrack"]
```

The shared Kotlin module contains commands, timer and recipe state, conversation logic, Russian pronunciation, SQLDelight schema, and the Compose UI. A JVM target runs the shared tests. Android supplies the audio, clock, persistence driver, service, notification, and permission adapters. Linux and Windows app packaging and device adapters are future work.

The Android main thread serializes command dispatch, alarm delivery and session state. The capture loop runs inference on an I/O dispatcher, using 16 kHz mono PCM. A circular history adds up to 100 ms before each VAD segment. A single worker handles replies in order with a separate queue for timer alerts. It stops capture during speech and the fallback alert, then clears VAD and capture history before restarting. One partial wake lock belongs to the active microphone session.

The timer engine schedules the earliest due event independently of the activity. Android elapsed realtime drives deadlines during the same boot. The database keeps the wall deadline and boot count to restore timers after a reboot. The app requests exact alarms when allowed and uses inexact wakeups otherwise. Keeping the session active also schedules deadlines in-process. Android force-stop prevents background delivery until the user opens the app again.

Recipe confirmation advances the active step. Timer-linked reminders are cleared when that timer ends, and cancellation of a timer awaited by a recipe ends that recipe. Canceling the recipe itself stops its instructions and leaves the timer available on the main screen. Recipe progress and journal entries are in memory. Active timers survive process restart.
