package app.klick.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import app.klick.MainActivity
import app.klick.p2p.P2pRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ThreadLocalRandom

/**
 * Single consolidated foreground service:
 *  - Adaptive DHT heartbeat: 15s active, backing off to 60–120s in Doze mode.
 *  - Partial WakeLock + low-latency WifiLock acquired ONLY during active TX/RX audio,
 *    released immediately afterward (with 60s safety timeout).
 *  - Android 14+ safe foregroundServiceType promotion (only adds MICROPHONE when permitted).
 */
class KlickForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val handler = Handler(Looper.getMainLooper())
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val wifi by lazy { applicationContext.getSystemService(WifiManager::class.java) }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var idleReceiver: BroadcastReceiver? = null
    private var transportStatus = "Offline · voice drops"

    private val heartbeat = object : Runnable {
        override fun run() {
            val idle = power?.isDeviceIdleMode == true
            val modeLabel = if (idle) "Power saver" else "Active"
            updateNotification(modeLabel)
            scope.launch {
                P2pRuntime.transport(this@KlickForegroundService).refreshPresenceNow()
            }
            val nextDelay = if (idle) {
                ThreadLocalRandom.current().nextLong(60_000L, 120_001L)
            } else {
                15_000L
            }
            handler.postDelayed(this, nextDelay)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        P2pRuntime.start(this)
        registerIdleReceiver()
        promoteForeground()
        handler.postDelayed(heartbeat, 1_500L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                getSharedPreferences("profile", MODE_PRIVATE).edit().putBoolean("service_enabled", false).apply()
                releaseLocks()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_AUDIO_ACTIVE -> {
                val active = intent.getBooleanExtra(EXTRA_AUDIO_ACTIVE, false)
                if (active) acquireLocks() else releaseLocks()
                promoteForeground()
            }
            ACTION_RECONNECT -> {
                scope.launch {
                    P2pRuntime.transport(this@KlickForegroundService).onNetworkChanged("Manual reconnect")
                }
            }
        }
        intent?.getStringExtra(EXTRA_TRANSPORT)?.let { transportStatus = it }
        val idle = power?.isDeviceIdleMode == true
        val modeLabel = intent?.getStringExtra(EXTRA_HEARTBEAT)
            ?: if (idle) "Power saver" else "Active"
        updateNotification(modeLabel)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoteForeground() {
        val notification = buildNotification(
            if (power?.isDeviceIdleMode == true) "Power saver" else "Active"
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Capture only runs while PTT is held in the foreground, so never claim microphone type here.
            try {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } catch (_: SecurityException) {
                startForeground(NOTIFICATION_ID, notification)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @Synchronized
    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                wakeLock = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Klick::ActiveAudio")
                    ?.apply { setReferenceCounted(false) }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(60_000L) // safety timeout
            }
        } catch (_: Exception) {
        }
        try {
            if (wifiLock == null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wifi?.createWifiLock(mode, "Klick::ActiveWifi")
                    ?.apply { setReferenceCounted(false) }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (_: Exception) {
        }
    }

    @Synchronized
    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
    }

    private fun registerIdleReceiver() {
        idleReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                handler.removeCallbacks(heartbeat)
                handler.post(heartbeat)
            }
        }
        val filter = IntentFilter(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(idleReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(idleReceiver, filter)
        }
    }

    private fun updateNotification(modeLabel: String) {
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(modeLabel))
    }

    private fun buildNotification(modeLabel: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(app.klick.R.drawable.ic_stat_klick)
            .setContentTitle("Klick radio active")
            .setContentText("$transportStatus · $modeLabel")
            .setStyle(Notification.BigTextStyle().bigText("$transportStatus · $modeLabel"))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Klick Radio Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps encrypted P2P reachability active for Klick."
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        idleReceiver?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }
        idleReceiver = null
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "klick_fg_channel"
        const val NOTIFICATION_ID = 4041
        const val ACTION_START = "app.klick.action.START"
        const val ACTION_STOP = "app.klick.action.STOP"
        const val ACTION_RECONNECT = "app.klick.action.RECONNECT"
        const val ACTION_AUDIO_ACTIVE = "app.klick.action.AUDIO_ACTIVE"
        const val EXTRA_TRANSPORT = "extra_transport"
        const val EXTRA_HEARTBEAT = "extra_heartbeat"
        const val EXTRA_AUDIO_ACTIVE = "extra_audio_active"

        fun setAudioLocksActive(context: Context, active: Boolean) {
            try {
                context.startService(
                    Intent(context, KlickForegroundService::class.java)
                        .setAction(ACTION_AUDIO_ACTIVE)
                        .putExtra(EXTRA_AUDIO_ACTIVE, active)
                )
            } catch (_: Exception) {
            }
        }
    }
}
