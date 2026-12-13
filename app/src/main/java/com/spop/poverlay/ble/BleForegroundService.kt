package com.spop.poverlay.ble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.spop.poverlay.ConfigurationRepository
import com.spop.poverlay.GrupettoApplication
import com.spop.poverlay.MainActivity
import com.spop.poverlay.R
import com.spop.poverlay.overlay.OverlayService
import com.spop.poverlay.studio.MacTelemetryClient
import com.spop.poverlay.studio.QuantizedErgController
import com.spop.poverlay.studio.StudioDrawerOverlay
import com.spop.poverlay.studio.StudioWorkoutEngine
import android.os.SystemClock
import kotlin.math.roundToInt
import com.spop.poverlay.util.LifecycleEnabledService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber

class BleForegroundService : LifecycleEnabledService() {
    companion object {
        private const val BleServiceId = 2033
        private const val BleNotificationChannelId = "grupetto_ble_service"
        private const val WakeLockTimeoutMs = 15 * 60 * 1000L
        private const val WakeLockRenewIntervalMs = 10 * 60 * 1000L

        fun start(context: Context) {
            val intent = Intent(context, BleForegroundService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, BleForegroundService::class.java)
            context.stopService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockRefreshJob: Job? = null
    private var macTelemetryClient: MacTelemetryClient? = null
    private var quantizedErgController: QuantizedErgController? = null
    private var studioWorkoutEngine: StudioWorkoutEngine? = null
    private var studioDrawerOverlay: StudioDrawerOverlay? = null
    private var workoutTickJob: Job? = null
    private var ergTickJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        val notification = prepareNotification(NotificationManagerCompat.from(this))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                BleServiceId,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(BleServiceId, notification)
        }
        acquireWakeLock()
        Timber.i("BLE foreground service started")
        startTransports()
        startStudioDrawer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        acquireWakeLock()
        startTransports()
        startStudioDrawer()
        return START_STICKY
    }

    override fun onDestroy() {
        Timber.i("BLE foreground service stopping")
        ergTickJob?.cancel()
        ergTickJob = null
        workoutTickJob?.cancel()
        workoutTickJob = null
        studioDrawerOverlay?.detach()
        studioDrawerOverlay = null
        macTelemetryClient?.stop()
        macTelemetryClient = null
        quantizedErgController?.stop()
        quantizedErgController = null
        studioWorkoutEngine?.stopWorkout()
        studioWorkoutEngine = null
        releaseWakeLock()
        serviceScope.cancel()
        (application as GrupettoApplication).bleServer.stop()
        super.onDestroy()
    }

    private fun startStudioDrawer() {
        val app = application as GrupettoApplication
        if (app.emulatedModel != null) return
        // Ensure legacy Grupetto overlay bar stays off; only our minimalist Studio Drawer runs.
        runCatching { stopService(Intent(this, OverlayService::class.java)) }
        if (studioDrawerOverlay == null) {
            val prefs = getSharedPreferences(ConfigurationRepository.SharedPrefsName, MODE_PRIVATE)
            val telemetry = MacTelemetryClient(serviceScope).also { it.start() }
            var latestPowerW = 0f
            var latestCadenceRpm = 0f
            var latestResLevel = 0
            serviceScope.launch { app.sensorInterface.power.collect { latestPowerW = it } }
            serviceScope.launch { app.sensorInterface.cadence.collect { latestCadenceRpm = it } }
            serviceScope.launch { app.sensorInterface.resistance.collect { latestResLevel = it.roundToInt() } }

            var engineRef: StudioWorkoutEngine? = null
            val ergController = QuantizedErgController(
                prefs = prefs,
                writeResistance = { level ->
                    app.sensorInterface.bikeControl?.localResistance(level) == true
                },
                onReleaseManual = { app.sensorInterface.bikeControl?.localManual() },
                onPhysicalKnobNudge = { nudgedW -> engineRef?.applySessionKnobNudge(nudgedW) }
            )
            val engine = StudioWorkoutEngine(
                prefs = prefs,
                onApplyErg = { watts ->
                    ergController.setTargetWatts(watts, latestResLevel, latestCadenceRpm, SystemClock.elapsedRealtime(), false)
                    true
                },
                onReleaseManual = { ergController.stop() },
                onWorkoutTagChanged = { tag -> telemetry.postWorkoutTag(tag) },
                onStartWorkoutMode = { mode, watts ->
                    ergController.start(mode, watts, SystemClock.elapsedRealtime())
                },
                onTargetChanged = { watts, isPhase ->
                    ergController.setTargetWatts(watts, latestResLevel, latestCadenceRpm, SystemClock.elapsedRealtime(), isPhase)
                }
            )
            engineRef = engine
            val overlay = StudioDrawerOverlay(
                context = this,
                lifecycleOwner = this,
                savedStateOwner = this,
                sensorInterface = app.sensorInterface,
                telemetryFlow = telemetry.telemetry,
                engine = engine
            )
            macTelemetryClient = telemetry
            quantizedErgController = ergController
            studioWorkoutEngine = engine
            studioDrawerOverlay = overlay

            // 4 Hz (250 ms) quantized feed-forward ERG loop
            ergTickJob?.cancel()
            ergTickJob = serviceScope.launch {
                while (isActive) {
                    delay(250L)
                    ergController.tick(latestPowerW, latestCadenceRpm, latestResLevel, SystemClock.elapsedRealtime())
                }
            }

            // 1 Hz workout timer, rider auto-detection, and Z2 LT1 guardrail
            workoutTickJob?.cancel()
            workoutTickJob = serviceScope.launch {
                while (isActive) {
                    delay(1000L)
                    engine.tick(telemetry.telemetry.value, latestPowerW)
                }
            }
        }
        studioDrawerOverlay?.attach()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startTransports() {
        val app = application as GrupettoApplication
        if (app.emulatedModel != null) return
        val prefs = getSharedPreferences(ConfigurationRepository.SharedPrefsName, MODE_PRIVATE)
        val dirConEnabled = prefs.getBoolean(ConfigurationRepository.Preferences.DirConEnabled.key, true)
        app.bleServer.setDirConTransportEnabled(dirConEnabled)
        app.bleServer.start()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = ContextCompat.getSystemService(this, PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Grupetto:BleWakelock").apply {
            setReferenceCounted(false)
            acquire(WakeLockTimeoutMs)
        }
        wakeLockRefreshJob?.cancel()
        wakeLockRefreshJob = serviceScope.launch {
            while (isActive) {
                delay(WakeLockRenewIntervalMs)
                wakeLock?.let {
                    if (it.isHeld) {
                        it.acquire(WakeLockTimeoutMs)
                    }
                }
            }
        }
    }

    private fun releaseWakeLock() {
        wakeLockRefreshJob?.cancel()
        wakeLockRefreshJob = null
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
            }
        }
        wakeLock = null
    }

    private fun prepareNotification(notificationManager: NotificationManagerCompat): Notification {
        val channelId = BleNotificationChannelId
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            notificationManager.getNotificationChannel(channelId) == null
        ) {
            val name: CharSequence = "Grupetto BLE Broadcasting"
            val importance = NotificationManager.IMPORTANCE_LOW
            val channel = NotificationChannel(channelId, name, importance)
            channel.enableVibration(false)
            notificationManager.createNotificationChannel(channel)
        }
        val notificationIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val intentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            intentFlags
        )
        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(pendingIntent)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("BLE broadcasting active")
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }
}
