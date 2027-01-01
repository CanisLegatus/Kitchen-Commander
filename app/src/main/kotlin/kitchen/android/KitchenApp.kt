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
import android.media.AudioManager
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
import kitchen.RecipeSnapshot
import kitchen.RecipeStore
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
            val count = runCatching { Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)
            if (count >= 0) count.toString() else {
                // Some OEMs do not expose BOOT_COUNT. A persistent local epoch plus
                // both clocks detects a restart even when uptime has caught up.
                // A manual wall-clock jump can conservatively produce a new epoch.
                val elapsed = elapsed()
                val wallOrigin = wall() - elapsed
                val previous = settings.getString("fallback_boot_token", null)
                val same = previous != null && elapsed >= settings.getLong("fallback_boot_elapsed", Long.MAX_VALUE) &&
                    kotlin.math.abs(wallOrigin - settings.getLong("fallback_boot_origin", 0L)) <= 120_000L
                val token = if (same) requireNotNull(previous) else "local-${java.util.UUID.randomUUID()}"
                if (!settings.edit().putString("fallback_boot_token", token).putLong("fallback_boot_elapsed", elapsed)
                    .putLong("fallback_boot_origin", wallOrigin).commit()) Log.w("KitchenCommander", "Cannot persist boot epoch")
                token
            }
        }
    }
    private val database by lazy { KitchenDb(AndroidSqliteDriver(KitchenDb.Schema, this, "kitchen.db")) }
    val commander by lazy {
        val store = object : TimerStore {
            override fun load() = database.timersQueries.allTimers().executeAsList().mapNotNull { row ->
                // Keep an unreadable row untouched on disk rather than resetting all timers.
                runCatching { Json { ignoreUnknownKeys = true }.decodeFromString<CookingTimer>(row) }
                    .onFailure { Log.w("KitchenCommander", "A stored timer cannot be read; retained for recovery (" + it.javaClass.simpleName + ")") }
                    .getOrNull()
            }
            override fun maxStoredId() = database.timersQueries.maxTimerId().executeAsOne()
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
        val recipeStore = object : RecipeStore {
            override fun load(): RecipeSnapshot? = settings.getString("recipe_snapshot", null)?.let { row ->
                runCatching { Json { ignoreUnknownKeys = true }.decodeFromString<RecipeSnapshot>(row) }
                    .onFailure { Log.w("KitchenCommander", "Cannot read stored recipe snapshot (" + it.javaClass.simpleName + ")") }.getOrNull()
            }
            override fun save(snapshot: RecipeSnapshot?) {
                val editor = settings.edit()
                if (snapshot == null) editor.remove("recipe_snapshot")
                else editor.putString("recipe_snapshot", Json.encodeToString(snapshot))
                check(editor.commit()) { "Cannot persist recipe progress" }
            }
        }
        Commander(clock, TimerEngine(clock, store), recipes, this, readPreferences(), recipeStore)
    }
    private val neuralScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val neural by lazy { AndroidNeuralEngine(assets, neuralScope, commander::neuralStatus) }
    var session: KitchenSession? = null

    // Durable marker is only a diagnostic; foreground user action is still mandatory
    // to acquire microphone access after OS/OEM process termination.
    fun priorSessionInterrupted(): Boolean = session == null && settings.getBoolean("session_was_running", false)
    fun markSessionStarted() {
        if (!settings.edit().putBoolean("session_was_running", true).commit()) Log.w("KitchenCommander", "Cannot store session marker")
    }
    fun markSessionStopped() {
        if (!settings.edit().remove("session_was_running").commit()) Log.w("KitchenCommander", "Cannot clear session marker")
    }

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

    private var alertChannel = TIMER_CHANNEL_V2
    fun timerChannelId() = alertChannel
    fun timerAlertsEnabled(): Boolean = notices.areNotificationsEnabled() &&
        (notices.getNotificationChannel(alertChannel)?.importance ?: NotificationManager.IMPORTANCE_NONE) != NotificationManager.IMPORTANCE_NONE
    fun lastMissedAlert(): String? = settings.getString("last_missed_alert", null)
    private fun recordMissedAlert(text: String) {
        val message = "Уведомление не доставлено: $text (уведомления отключены в Android)."
        // Do not retry forever when the user opted out of notifications. Preserve
        // the delivery outcome before the core acknowledges a completed timer.
        check(settings.edit().putString("last_missed_alert", message).commit())
        commander.log(message)
    }
    fun timerAlertsAudible(): Boolean = timerAlertsEnabled() &&
        (notices.getNotificationChannel(alertChannel)?.importance ?: 0) >= NotificationManager.IMPORTANCE_DEFAULT &&
        notices.getNotificationChannel(alertChannel)?.sound != null &&
        getSystemService(AudioManager::class.java).getStreamVolume(AudioManager.STREAM_ALARM) > 0

    override fun onCreate() {
        super.onCreate()
        val audio = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
        val oldChannel = notices.getNotificationChannel(TIMER_CHANNEL)
        val currentChannel = notices.getNotificationChannel(TIMER_CHANNEL_V2)
        // Android does not allow silently changing an existing channel's sound.
        // On devices that expose user preferences, migrate ONLY the known default
        // silent configuration. Preserve blocked or customized channels.
        alertChannel = when {
            currentChannel != null -> TIMER_CHANNEL_V2
            oldChannel == null -> TIMER_CHANNEL_V2
            Build.VERSION.SDK_INT >= 30 && !oldChannel.hasUserSetSound() &&
                !oldChannel.hasUserSetImportance() && oldChannel.importance == NotificationManager.IMPORTANCE_HIGH &&
                oldChannel.sound == null && oldChannel.shouldVibrate() && !oldChannel.canBypassDnd() &&
                oldChannel.vibrationPattern == null -> TIMER_CHANNEL_V2
            else -> TIMER_CHANNEL
        }
        notices.createNotificationChannel(NotificationChannel(SESSION_CHANNEL, "Кухонная сессия", NotificationManager.IMPORTANCE_LOW))
        if (alertChannel == TIMER_CHANNEL_V2 && currentChannel == null) {
            notices.createNotificationChannel(NotificationChannel(alertChannel, "Завершение таймеров и напоминания",
                NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), audio)
                enableVibration(true)
            })
        }
        neural.publishStatus()
        // Persisted pending completion is recoverable on any process start.
        alarmFired()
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
            finished?.invoke()
        } else current.say(text, urgent, finished)
    }

    override fun stopSession() { session?.stopRequested() }

    private fun launchIntent() = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    override fun timerFinished(timer: CookingTimer) {
        if (!timerAlertsEnabled()) {
            recordMissedAlert("таймер «${timer.name}» завершён")
            return
        }
        val notification = Notification.Builder(this, alertChannel)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("Таймер завершён")
            .setContentText(timer.name.replaceFirstChar { it.uppercaseChar() })
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(launchIntent()).setAutoCancel(true).setOnlyAlertOnce(true).build()
        notices.notify("timer-${timer.createdAt}-${timer.id}", 1, notification)
    }

    override fun recipeReminder(text: String) {
        if (!timerAlertsEnabled()) {
            recordMissedAlert(text)
            return
        }
        val notification = Notification.Builder(this, alertChannel)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setContentTitle("Напоминание о рецепте")
            .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(launchIntent())
            .setAutoCancel(true).build()
        notices.notify("recipe-reminder", 2, notification)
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
        private const val TIMER_CHANNEL_V2 = "timer_v2"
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
