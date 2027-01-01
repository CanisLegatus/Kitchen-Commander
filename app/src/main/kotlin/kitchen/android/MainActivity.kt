package kitchen.android

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kitchen.DeviceStatus
import kitchen.KitchenActions
import kitchen.KitchenScreen
import kitchen.WakeTestStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private val app get() = application as KitchenApp
    private val device = mutableStateOf(DeviceStatus(false, false, false, false, BuildConfig.VERSION_NAME))
    private val packageUri get() = Uri.parse("package:$packageName")
    private var pendingTest: String? = null

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshPermissions()
        val test = pendingTest
        pendingTest = null
        if (device.value.microphone) startSession(test)
        else {
            device.value = device.value.copy(startMessage = "Доступ к микрофону не предоставлен.")
            app.commander.updateWakeTest(WakeTestStatus.UNAVAILABLE)
            app.commander.log("Разрешение на микрофон не получено.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingTest = savedInstanceState?.getString(KitchenSession.TEST_PHRASE)
        enableEdgeToEdge()
        refreshPermissions()
        val core = app.commander
        val time = DateFormat.getTimeInstance(DateFormat.MEDIUM)
        val actions = KitchenActions(
            session = ::toggleSession,
            dispatch = core::dispatch,
            startRecipe = core::startRecipe,
            changeTimer = { timer, action -> core.changeTimer(timer, action) },
            save = app::savePreferences,
            exactSettings = {
                if (Build.VERSION.SDK_INT >= 31) openSettings(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri)
            },
            batterySettings = {
                if (app.batteryExempt()) openSettings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                else openSettings(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri)
            },
            permissionSettings = { openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri) },
            formatTime = { time.format(Date(it)) },
            testWake = ::testWake,
            cancelWake = { app.session?.cancelWakeTest() ?: core.cancelWakeTest() },
            testIntent = app::testIntentPhrase,
            resetNeuralStats = app.commander::resetNeuralStats,
            previewVoice = { app.session?.say("Так звучит мой голос с этими настройками.", false, null) },
            timerAlertSettings = { openChannel(app.timerChannelId()) },
            sessionAlertSettings = { openChannel("session") },
            replyToQuestion = core::replyToQuestion,
            chooseQuestion = core::chooseQuestion,
            cancelQuestion = core::cancelQuestion,
            addMinute = { core.changeTimer(it, kitchen.Command.Action.ADD, 60) },
        )
        setContent {
            val state by core.state.collectAsState()
            var guide by rememberSaveable { mutableStateOf(false) }
            BackHandler(guide) { guide = false }
            KitchenScreen(state, core.recipes, device.value, actions, guide) { guide = it }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                while (isActive) {
                    if (core.state.value.timers.isNotEmpty() || core.state.value.pendingQuestion != null) core.updateClock()
                    delay(225)
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(KitchenSession.TEST_PHRASE, pendingTest)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        app.alarmFired()
        refreshPermissions()
    }

    private fun refreshPermissions() {
        val notifications = getSystemService(android.app.NotificationManager::class.java)
        val microphone = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val asked = getPreferences(MODE_PRIVATE).getBoolean("microphoneAsked", false)
        val enabled = notifications.areNotificationsEnabled()
        device.value = DeviceStatus(
            microphone, enabled, app.exactAllowed(), app.batteryExempt(), BuildConfig.VERSION_NAME,
            microphoneAsked = asked,
            microphoneSettingsNeeded = !microphone && asked && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO),
            timerAlerts = app.timerAlertsEnabled(), timerAudible = app.timerAlertsAudible(),
            sessionAlerts = enabled && notifications.getNotificationChannel("session")?.importance != android.app.NotificationManager.IMPORTANCE_NONE,
            startMessage = if (microphone) device.value.startMessage else "",
            interruptedSession = app.priorSessionInterrupted(), lastMissedAlert = app.lastMissedAlert(),
        )
    }

    private fun toggleSession() {
        val service = app.session
        if (service != null) {
            if (app.commander.state.value.wakeTest?.active == true) service.cancelWakeTest()
            else {
                service.stopRequested()
                device.value = device.value.copy(interruptedSession = false)
            }
            return
        }
        if (device.value.microphoneSettingsNeeded) {
            openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
            return
        }
        val needed = buildList {
            if (!device.value.microphone) {
                getPreferences(MODE_PRIVATE).edit().putBoolean("microphoneAsked", true).apply()
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= 33 && !device.value.notifications &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_DENIED &&
                !getPreferences(MODE_PRIVATE).getBoolean("notificationAsked", false)) {
                getPreferences(MODE_PRIVATE).edit().putBoolean("notificationAsked", true).apply()
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isEmpty()) startSession() else permissions.launch(needed.toTypedArray())
    }

    private fun testWake(phrase: String) {
        if (device.value.microphoneSettingsNeeded) {
            openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
            return
        }
        val running = app.session
        if (running != null) {
            running.requestWakeTest(phrase)
            return
        }
        app.commander.prepareWakeTest(phrase)
        if (device.value.microphone) startSession(phrase)
        else {
            pendingTest = phrase
            getPreferences(MODE_PRIVATE).edit().putBoolean("microphoneAsked", true).apply()
            permissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }
    }

    private fun startSession(test: String? = null) {
        device.value = device.value.copy(startMessage = "", interruptedSession = false)
        try {
            val intent = Intent(this, KitchenSession::class.java)
            if (test != null) intent.putExtra(KitchenSession.TEST_PHRASE, test)
            startForegroundService(intent)
        } catch (e: RuntimeException) {
            app.commander.updateWakeTest(WakeTestStatus.UNAVAILABLE)
            device.value = device.value.copy(startMessage = "Не удалось запустить голосовую сессию. Проверь разрешения и попробуй снова.")
            app.commander.log("Не удалось начать сессию · ${e.message}")
        }
    }

    private fun openChannel(channel: String) {
        try {
            startActivity(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, channel))
        } catch (_: ActivityNotFoundException) {
            openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        }
    }

    private fun openSettings(action: String, data: Uri? = null) {
        val intent = Intent(action).setData(data)
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            app.commander.log("Этот экран настроек недоступен на устройстве.")
        }
    }
}
