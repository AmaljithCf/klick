package app.klick.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import app.klick.MainActivity
import app.klick.R
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Posts ONE coalesced notification per group or 1:1 peer when the app is in the background
 * (e.g., "Squad: 2 new voice messages"), clearing cleanly when the channel is opened.
 */
object CoalescedNotifier {
    private const val CHANNEL_ID = "klick_messages"
    private const val ACTIVE_CHANNEL_KEY = "active_message_channel"
    private val counts = ConcurrentHashMap<String, Int>()

    @Synchronized
    fun channelSettingsIntent(context: Context): Intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .putExtra(Settings.EXTRA_CHANNEL_ID, messageChannel(context).id)

    @Synchronized
    fun messageSoundTitle(context: Context): String {
        val sound = messageChannel(context).sound ?: return "Silent"
        if (sound == Settings.System.DEFAULT_NOTIFICATION_URI) return "Phone default"
        val ringtone = RingtoneManager.getRingtone(context, sound) ?: return "Selected sound"
        return try {
            ringtone.getTitle(context)
        } finally {
            ringtone.stop()
        }
    }

    @Synchronized
    fun soundPickerIntent(context: Context): Intent? {
        val channel = messageChannel(context)
        if (!channel.canReplace()) return null
        return Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Message notification sound")
            .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, channel.sound)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI, Settings.System.DEFAULT_NOTIFICATION_URI)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
    }

    @Synchronized
    fun setMessageSound(context: Context, sound: Uri?): Boolean {
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return false
        val previous = messageChannel(context)
        if (previous.sound == sound) return true
        if (!previous.canReplace()) return false

        // Android locks a channel's sound after creation; only switch channels on an explicit choice.
        val replacement = NotificationChannel("${CHANNEL_ID}_${UUID.randomUUID()}", previous.name, previous.importance).apply {
            description = previous.description
            group = previous.group
            setSound(sound, previous.audioAttributes ?: Notification.AUDIO_ATTRIBUTES_DEFAULT)
            setShowBadge(previous.canShowBadge())
            lightColor = previous.lightColor
            enableLights(previous.shouldShowLights())
            if (Build.VERSION.SDK_INT >= 35 && previous.vibrationEffect != null) {
                vibrationEffect = previous.vibrationEffect
            } else {
                vibrationPattern = previous.vibrationPattern
            }
            enableVibration(previous.shouldVibrate())
        }
        val preferences = channelPreferences(context)
        mgr.createNotificationChannel(replacement)
        if (!preferences.edit().putString(ACTIVE_CHANNEL_KEY, replacement.id).commit()) {
            preferences.edit().putString(ACTIVE_CHANNEL_KEY, previous.id).apply()
            mgr.deleteNotificationChannel(replacement.id)
            return false
        }
        mgr.deleteNotificationChannel(previous.id)
        counts.clear()
        return true
    }

    @Synchronized
    fun notifyMessage(context: Context, channelKey: String, channelTitle: String, isVoice: Boolean) {
        val app = context.applicationContext
        val mgr = app.getSystemService(NotificationManager::class.java) ?: return
        val channel = messageChannel(app)

        val newCount = counts.compute(channelKey) { _, old -> (old ?: 0) + 1 } ?: 1
        val kind = if (isVoice) {
            if (newCount == 1) "new voice message" else "new voice messages"
        } else {
            if (newCount == 1) "new message" else "new messages"
        }
        val text = "$channelTitle: $newCount $kind"

        val openIntent = PendingIntent.getActivity(
            app,
            channelKey.hashCode(),
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = Notification.Builder(app, channel.id)
            .setSmallIcon(R.drawable.ic_stat_klick)
            .setContentTitle(channelTitle)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setNumber(newCount)
            .setOnlyAlertOnce(newCount > 1)
            .build()

        try {
            mgr.notify(notificationIdFor(channelKey), notification)
        } catch (_: SecurityException) {
        }
    }

    fun clearChannel(context: Context, channelKey: String) {
        counts.remove(channelKey)
        context.applicationContext.getSystemService(NotificationManager::class.java)
            ?.cancel(notificationIdFor(channelKey))
    }

    fun clearAll(context: Context) {
        val mgr = context.applicationContext.getSystemService(NotificationManager::class.java) ?: return
        counts.keys.toList().forEach { mgr.cancel(notificationIdFor(it)) }
        counts.clear()
    }

    private fun notificationIdFor(key: String): Int = 5000 + (key.hashCode() and 0x0FFF)

    private fun channelPreferences(context: Context) =
        context.getSharedPreferences("notification_settings", Context.MODE_PRIVATE)

    private fun messageChannel(context: Context): NotificationChannel {
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val id = channelPreferences(context).getString(ACTIVE_CHANNEL_KEY, CHANNEL_ID) ?: CHANNEL_ID
        return mgr.getNotificationChannel(id) ?: NotificationChannel(
            id,
            "Klick Messages",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Alerts for incoming encrypted voice drops and messages while Klick is in the background."
            setSound(Settings.System.DEFAULT_NOTIFICATION_URI, Notification.AUDIO_ATTRIBUTES_DEFAULT)
            mgr.createNotificationChannel(this)
        }
    }

    private fun NotificationChannel.canReplace(): Boolean = when (lockscreenVisibility) {
        Notification.VISIBILITY_SECRET, Notification.VISIBILITY_PRIVATE, Notification.VISIBILITY_PUBLIC -> false
        else -> !canBypassDnd()
    }
}
