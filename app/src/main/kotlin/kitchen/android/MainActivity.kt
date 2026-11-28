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
            changeTimer = core::changeTimer,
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
        )
        setContent {
            val state by core.state.collectAsState()
            KitchenScreen(state, core.recipes, device.value, actions)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                while (isActive) {
                    if (core.state.value.timers.isNotEmpty()) core.updateClock()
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
        refreshPermissions()
        app.alarmFired()
    }

    private fun refreshPermissions() {
        val notifications = getSystemService(android.app.NotificationManager::class.java)
        device.value = DeviceStatus(
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
            notifications.areNotificationsEnabled(), app.exactAllowed(), app.batteryExempt(), BuildConfig.VERSION_NAME,
        )
    }

    private fun toggleSession() {
        val service = app.session
        if (service != null) {
            service.stopSelf()
            return
        }
        val needed = buildList {
            if (!device.value.microphone) add(Manifest.permission.RECORD_AUDIO)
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
        val running = app.session
        if (running != null) {
            running.requestWakeTest(phrase)
            return
        }
        app.commander.prepareWakeTest(phrase)
        if (device.value.microphone) startSession(phrase)
        else {
            pendingTest = phrase
            permissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }
    }

    private fun startSession(test: String? = null) {
        try {
            val intent = Intent(this, KitchenSession::class.java)
            if (test != null) intent.putExtra(KitchenSession.TEST_PHRASE, test)
            startForegroundService(intent)
        } catch (e: RuntimeException) {
            app.commander.updateWakeTest(WakeTestStatus.UNAVAILABLE)
            app.commander.log("Не удалось начать сессию · ${e.message}")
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
