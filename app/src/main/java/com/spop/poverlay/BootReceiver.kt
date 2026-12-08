package com.spop.poverlay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.spop.poverlay.ble.BleForegroundService
import com.spop.poverlay.overlay.OverlayService
import timber.log.Timber

class BootReceiver internal constructor(
    private val canDrawOverlay: (Context) -> Boolean,
    private val startOverlay: (Context) -> Unit,
    private val startBleService: (Context) -> Unit = { BleForegroundService.start(it) }
) : BroadcastReceiver() {
    constructor() : this(
        { Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(it) },
        { ContextCompat.startForegroundService(it, Intent(it, OverlayService::class.java)) },
        { BleForegroundService.start(it) }
    )

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val prefs = context.getSharedPreferences(ConfigurationRepository.SharedPrefsName, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(ConfigurationRepository.Preferences.AutoStartOnBoot.key, false)) {
            return
        }

        if (prefs.getBoolean(ConfigurationRepository.Preferences.BleTxEnabled.key, true)) {
            Timber.i("Boot: starting BLE foreground service")
            try {
                startBleService(context)
            } catch (e: IllegalStateException) {
                Timber.w(e, "Boot: BLE foreground service start is restricted")
            } catch (e: SecurityException) {
                Timber.w(e, "Boot: required BLE service permission is unavailable")
            }
        }

        if (!canDrawOverlay(context)) {
            Timber.w("Boot: overlay permission not granted, skipping overlay auto-start")
            return
        }

        Timber.i("Boot: starting overlay service")
        try {
            startOverlay(context)
        } catch (e: IllegalStateException) {
            Timber.w(e, "Boot: foreground service start is restricted")
        } catch (e: SecurityException) {
            Timber.w(e, "Boot: required service permission is unavailable")
        }
    }
}
