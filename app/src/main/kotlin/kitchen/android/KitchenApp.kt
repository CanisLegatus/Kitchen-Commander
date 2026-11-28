package kitchen.android

import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import kitchen.Commander
import kitchen.IntentMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kitchen.CookingTimer
import kitchen.KitchenClock
import kitchen.KitchenOutput
import kitchen.Personality
import kitchen.Preferences
import kitchen.Recipe
import kitchen.SpeechVoice
import kitchen.Theme
import kitchen.TimerEngine
import kitchen.TimerStore
import kitchen.db.KitchenDb
import kotlinx.serialization.json.Json

class KitchenApp : Application(), KitchenOutput {
    val handler = Handler(Looper.getMainLooper())
    private val alarms get() = getSystemService(AlarmManager::class.java)
    private val power get() = getSystemService(PowerManager::class.java)
    private val notices get() = getSystemService(NotificationManager::class.java)
    private val settings by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    val clock = object : KitchenClock {
        override fun elapsed() = SystemClock.elapsedRealtime()
        override fun wall() = System.currentTimeMillis()
        override val boot by lazy {
            val count = Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1)
            if (count >= 0) count.toString() else "unknown"
        }
    }
    private val database by lazy { KitchenDb(AndroidSqliteDriver(KitchenDb.Schema, this, "kitchen.db")) }
    val commander by lazy {
        val store = object : TimerStore {
            override fun load() = database.timersQueries.allTimers().executeAsList().map { Json.decodeFromString<CookingTimer>(it) }
            override fun save(timer: CookingTimer) {
                database.timersQueries.saveTimer(timer.id, Json.encodeToString(timer))
            }
            override fun delete(id: Long) {
                database.timersQueries.deleteTimer(id)
            }
        }
        val recipes = assets.list("recipes").orEmpty().sorted().map { name ->
            assets.open("recipes/$name").bufferedReader().use { Json.decodeFromString<Recipe>(it.readText()) }
        }
        Commander(clock, TimerEngine(clock, store), recipes, this, readPreferences())
    }
    private val neuralScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val neural by lazy { AndroidNeuralEngine(assets, neuralScope, commander::neuralStatus) }
    var session: KitchenSession? = null

    fun updateNeuralSession() {
        val state = commander.state.value
        neural.retain(state.session && state.preferences.intentMode != IntentMode.CLASSIC)
    }

    fun testIntentPhrase(phrase: String) {
        neuralScope.launch { commander.testPhrase(phrase, neural) }
    }

    private var scheduled: Long? = null
    private val timerTick = Runnable {
        scheduled = null
        commander.tick()
    }
    private val alarmIntent by lazy {
        PendingIntent.getBroadcast(this, 2, Intent(this, TimerReceiver::class.java).setAction(TimerReceiver.TIMERS_DUE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    override fun onCreate() {
        super.onCreate()
        neural.publishStatus()
        val audio = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
        notices.createNotificationChannels(listOf(
            NotificationChannel(SESSION_CHANNEL, "Кухонная сессия", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(TIMER_CHANNEL, "Завершение таймеров", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, audio)
                enableVibration(true)
            },
        ))
    }

    private fun savedSpeechSpeed(): Float {
        val default = Preferences().speed
        val saved = settings.getFloat("speed", default)
        // Older settings writes persisted the old default along with unrelated preferences.
        return if (!settings.contains("pitch") && saved == 1.05f) default else saved.coerceIn(Preferences.speedRange)
    }

    fun readPreferences() = Preferences(
        personality = enumValues<Personality>().firstOrNull { it.name == settings.getString("personality", "") } ?: Personality.COMMANDER,
        volume = settings.getFloat("volume", 0.9f),
        speed = savedSpeechSpeed(),
        pitch = settings.getFloat("pitch", 1f).coerceIn(Preferences.pitchRange),
        wakePhrase = settings.getString("wakePhrase", "").orEmpty(),
        vad = settings.getFloat("vad", 0.5f),
        theme = enumValues<Theme>().firstOrNull { it.name == settings.getString("theme", "") } ?: Theme.SYSTEM,
        intentMode = IntentMode.entries.firstOrNull { it.name == settings.getString("intentMode", "") } ?: IntentMode.HYBRID,
        speechVoice = SpeechVoice.entries.firstOrNull { it.name == settings.getString("speechVoice", "") } ?: SpeechVoice.DMITRI,
    )

    fun savePreferences(value: Preferences) {
        settings.edit().putString("personality", value.personality.name).putFloat("volume", value.volume)
            .putFloat("speed", value.speed).putFloat("pitch", value.pitch).putString("wakePhrase", value.wakePhrase)
            .putFloat("vad", value.vad).putString("theme", value.theme.name).putString("speechVoice", value.speechVoice.name)
            .putString("intentMode", value.intentMode.name).apply()
        val wakeChanged = value.wakePhrase != commander.state.value.preferences.wakePhrase
        commander.preferences(value)
        updateNeuralSession()
        if (wakeChanged) session?.refreshNotice()
    }

    fun exactAllowed() = Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()
    fun batteryExempt() = power.isIgnoringBatteryOptimizations(packageName)

    override fun timerScheduleChanged(next: Long?) {
        if (next == scheduled) return
        scheduled = next
        handler.removeCallbacks(timerTick)
        if (next == null) {
            alarms.cancel(alarmIntent)
            return
        }
        handler.postDelayed(timerTick, (next - clock.elapsed()).coerceAtLeast(1))
        if (exactAllowed()) {
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, next, alarmIntent)
                return
            } catch (e: SecurityException) {
                Log.i("KitchenCommander", "Exact alarm permission changed", e)
            }
        }
        alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, next, alarmIntent)
    }

    fun alarmFired() {
        scheduled = null
        commander.tick()
    }

    override fun acknowledgeWake() { session?.acknowledgeWake() }

    override fun say(text: String, urgent: Boolean, finished: (() -> Unit)?) {
        val current = session
        if (current == null || current.testOnly) {
            if (urgent) beep()
            finished?.invoke()
        } else current.say(text, urgent, finished)
    }

    override fun stopSession() { session?.stopSelf() }

    private fun launchIntent() = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    override fun timerFinished(timer: CookingTimer) {
        val notification = Notification.Builder(this, TIMER_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("Таймер завершён")
            .setContentText(timer.name.replaceFirstChar { it.uppercaseChar() })
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(launchIntent()).setAutoCancel(true).build()
        notices.notify("timer-${timer.createdAt}-${timer.id}", 1, notification)
    }

    private var ringtone: android.media.Ringtone? = null

    fun beep() {
        try {
            ringtone?.stop()
            val sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val signal = RingtoneManager.getRingtone(this, sound) ?: return
            signal.audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
            ringtone = signal
            signal.play()
            handler.postDelayed({ signal.stop() }, 2500)
        } catch (e: RuntimeException) {
            Log.w("KitchenCommander", "Fallback timer alert", e)
        }
    }

    fun updateSessionNotice(testOnly: Boolean, status: String?) {
        notices.notify(SESSION_NOTICE_ID, sessionNotice(testOnly, status))
    }

    fun sessionNotice(testOnly: Boolean, status: String? = null): Notification {
        val stop = PendingIntent.getService(this, 3, Intent(this, KitchenSession::class.java).setAction(KitchenSession.STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, SESSION_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(if (testOnly) "Проверка слова активации" else "Кухонная сессия активна")
            .setContentText(status ?: if (testOnly) "Произнеси слово в настройках"
                else "Скажи «${commander.state.value.preferences.wakeLabel}»")
            .setContentIntent(launchIntent()).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Завершить", stop).build()).build()
    }

    companion object {
        const val SESSION_NOTICE_ID = 1
        private const val SESSION_CHANNEL = "session"
        private const val TIMER_CHANNEL = "timer"
    }
}

class TimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            TIMERS_DUE, Intent.ACTION_BOOT_COMPLETED, AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED ->
                (context.applicationContext as KitchenApp).alarmFired()
        }
    }

    companion object { const val TIMERS_DUE = "kitchen.android.TIMERS_DUE" }
}
