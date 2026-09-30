package org.kvj.habtproxy

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "ProxyService"
private const val FG_NOTIFICATION_ID = 1
private const val ACTION_TICK = "org.kvj.habtproxy.TICK"

fun createNotification(context: Context, text: String): Notification {
    return NotificationCompat.Builder(context, "foreground")
        .setContentTitle("Bluetooth Proxy")
        .setContentText(text)
        .setSmallIcon(R.drawable.ic_foreground_scan)
        .setOngoing(true)
        .build()
}

@SuppressLint("MissingPermission")
fun updateNotification(context: Context, text: String) {
    NotificationManagerCompat.from(context).notify(FG_NOTIFICATION_ID, createNotification(context, text))
}

/**
 * Runs the proxy as a real foreground service, woken by an alarm for each cycle.
 *
 * A loop that sleeps between scans does not survive the phone sleeping: the CPU is
 * suspended, the sleep stops counting, and Doze defers the job that would restart it -
 * cycles that should be 5 min apart stretch to hours. An allow-while-idle alarm is the
 * one timer the system still honours in Doze, and a partial wake lock held only for
 * the scan and upload keeps the CPU up for those few seconds.
 */
class ProxyService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val running = AtomicBoolean(false)
    private val engine by lazy { ProxyEngine(applicationContext) }
    private val preferences by lazy { PreferenceManager.getDefaultSharedPreferences(applicationContext) }

    companion object {
        fun start(context: Context) {
            val preferences = PreferenceManager.getDefaultSharedPreferences(context)
            if (!preferences.getBool(context, R.string.settings_enabled, R.string.settings_enabled_def)) {
                context.stopService(Intent(context, ProxyService::class.java))
                return
            }
            try {
                ContextCompat.startForegroundService(context, Intent(context, ProxyService::class.java))
            } catch (e: Exception) {
                Log.e(TAG, "start(): could not start the service", e)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder("foreground", NotificationManagerCompat.IMPORTANCE_LOW)
                .setName("Foreground tasks")
                .build()
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = createNotification(this, "Running")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(FG_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(FG_NOTIFICATION_ID, notification)
        }
        if (!preferences.getBool(this, R.string.settings_enabled, R.string.settings_enabled_def)) {
            Log.d(TAG, "Not enabled, stopping")
            cancelAlarm()
            stopSelf()
            return START_NOT_STICKY
        }
        runCycle()
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun runCycle() {
        if (!running.compareAndSet(false, true)) return
        val wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "habtproxy:cycle")
        wakeLock.acquire(2 * 60 * 1000L)
        scope.launch {
            try {
                if (pausedOnHomeNetwork()) {
                    Log.d(TAG, "On the webhook's own network, not scanning")
                    updateNotification(applicationContext, "Paused - on the home network")
                    engine.uploadData()
                } else {
                    engine.executeScan()
                    engine.uploadData()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Cycle failed", e)
            } finally {
                scheduleNext()
                running.set(false)
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    /**
     * True while the phone is on the Wi-Fi network the webhook's host is on. At home
     * the house's own proxies hear the beacons, so scanning here only costs battery.
     * Decided from the Wi-Fi link's subnet, which needs no location permission,
     * unlike reading the SSID. A VPN into that network does not count. Uploads still
     * run while paused, empty, as a heartbeat.
     */
    private suspend fun pausedOnHomeNetwork(): Boolean {
        if (!preferences.getBool(this, R.string.settings_pause_home, R.string.settings_pause_home_def)) return false
        val webhook = preferences.getString(this, R.string.settings_webhook, 0)
        if (TextUtils.isEmpty(webhook)) return false
        val target = withContext(Dispatchers.IO) {
            try {
                Uri.parse(webhook).host?.let { InetAddress.getByName(it) }
            } catch (e: Exception) {
                null
            }
        } ?: return false
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        return connectivity.allNetworks.any { network ->
            val caps = connectivity.getNetworkCapabilities(network) ?: return@any false
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@any false
            val links = connectivity.getLinkProperties(network)?.linkAddresses ?: return@any false
            links.any { sameSubnet(it.address, target, it.prefixLength) }
        }
    }

    private fun sameSubnet(a: InetAddress, b: InetAddress, prefix: Int): Boolean {
        val x = a.address
        val y = b.address
        if (x.size != y.size) return false
        for (bit in 0 until prefix) {
            val mask = 0x80 ushr (bit % 8)
            if ((x[bit / 8].toInt() and mask) != (y[bit / 8].toInt() and mask)) return false
        }
        return true
    }

    private fun tickIntent(): PendingIntent {
        val intent = Intent(this, ProxyService::class.java).setAction(ACTION_TICK)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, 0, intent, flags)
        } else {
            PendingIntent.getService(this, 0, intent, flags)
        }
    }

    private fun scheduleNext() {
        val interval = preferences.getInt(this, R.string.settings_scan_interval, R.string.settings_scan_interval_def)
        val at = SystemClock.elapsedRealtime() + 1000L * interval
        val alarms = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()
        if (exact) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, tickIntent())
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, tickIntent())
        }
        Log.d(TAG, "Next cycle in $interval s (exact: $exact)")
    }

    private fun cancelAlarm() {
        (getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(tickIntent())
    }
}
