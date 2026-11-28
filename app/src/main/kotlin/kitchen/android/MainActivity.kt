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
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private val app get() = application as KitchenApp
    private val device = mutableStateOf(DeviceStatus(false, false, false, false, BuildConfig.VERSION_NAME))
    private val packageUri get() = Uri.parse("package:$packageName")

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshPermissions()
        if (device.value.microphone) startSession()
        else app.commander.log("Разрешение на микрофон не получено.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            batterySettings = { openSettings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) },
            permissionSettings = { openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri) },
            formatTime = { time.format(Date(it)) },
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

    private fun startSession() {
        try {
            startForegroundService(Intent(this, KitchenSession::class.java))
        } catch (e: RuntimeException) {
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
