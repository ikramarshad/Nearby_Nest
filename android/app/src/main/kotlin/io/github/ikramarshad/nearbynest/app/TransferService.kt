package io.github.ikramarshad.nearbynest.app

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps transfers going with the screen off, and keeps the phone reachable when "Ready to receive" is on.
 * Holds a wake lock and a high-performance Wi-Fi lock only while a transfer is running.
 */
class TransferService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nest = nest
        if (!nest.started.value) { stopSelf(); return START_NOT_STICKY }
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        try {
            ServiceCompat.startForeground(this, Notifications.ID_SERVICE, Notifications.service(this, nest), type)
        } catch (e: Exception) {
            stopSelf(); return START_NOT_STICKY
        }
        val busy = nest.hasActiveTransfers() || intent?.getBooleanExtra(EXTRA_EXPECT, false) == true
        if (!busy && !nest.receiving.value) { stop(); return START_NOT_STICKY }
        if (busy) hold() else release()
        return START_NOT_STICKY
    }

    @SuppressLint("WakelockTimeout")
    private fun hold() {
        if (wake == null) wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NearbyNest:transfer").apply { setReferenceCounted(false); acquire(6 * 3600_000L) }
        if (wifi == null) {
            // Deprecated on Android 14 but still keeps Wi-Fi out of power save during a transfer.
            @Suppress("DEPRECATION")
            wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "NearbyNest:transfer").apply { setReferenceCounted(false); acquire() }
        }
    }

    private fun release() {
        runCatching { wake?.release() }; wake = null
        runCatching { wifi?.release() }; wifi = null
    }

    private fun stop() {
        release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        release()
        running = false
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_EXPECT = "expect"
        @Volatile private var running = false

        /** Starts, updates or stops the service to match the current state. */
        fun update(context: Context, nest: Nest, expectTransfer: Boolean = false) {
            val needed = expectTransfer || nest.hasActiveTransfers() || nest.receiving.value
            if (!needed && !running) return
            val i = Intent(context, TransferService::class.java).putExtra(EXTRA_EXPECT, expectTransfer)
            try {
                if (needed && !running) { ContextCompat.startForegroundService(context, i); running = true }
                else context.startService(i)
            } catch (e: Exception) {
                // Android blocks starting a foreground service from the background; transfers still run while the app is open.
            }
        }

        private var lastRefresh = 0L

        /** Updates the progress notification, at most twice a second. */
        @SuppressLint("MissingPermission")
        fun refresh(context: Context, nest: Nest) {
            if (!running) return
            val now = System.currentTimeMillis()
            if (now - lastRefresh < 500) return
            lastRefresh = now
            runCatching { NotificationManagerCompat.from(context).notify(Notifications.ID_SERVICE, Notifications.service(context, nest)) }
        }
    }
}
