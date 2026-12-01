package com.findmyphone.app

import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat

/** Runs remote commands. Returns (success, human readable result). */
class CommandHandler(private val ctx: Context, private val locateNow: () -> Unit) {

    private val dpm = ctx.getSystemService(DevicePolicyManager::class.java)
    private val admin = ComponentName(ctx, AdminReceiver::class.java)
    private val main = Handler(Looper.getMainLooper())

    fun run(cmd: RemoteCommand): Pair<Boolean, String> = try {
        when (cmd.type) {
            "ring" -> ring()
            "stop_ring" -> { stopRing(); true to "Ringing stopped" }
            "locate_now" -> { locateNow(); true to "Fresh location requested" }
            "lock" -> lock(cmd.message)
            "wipe" -> wipe()
            else -> false to "Unknown command"
        }
    } catch (e: Exception) {
        false to (e.message ?: e.javaClass.simpleName)
    }

    private fun ring(): Pair<Boolean, String> {
        main.post {
            stopRing()
            val audio = ctx.getSystemService(AudioManager::class.java)
            // Alarm stream plays even on silent mode on most phones.
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            try {
                player = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    setDataSource(ctx, uri)
                    isLooping = true
                    prepare()
                    start()
                }
                main.postDelayed({ stopRing() }, RING_MS)
            } catch (e: Exception) {
                stopRing()
            }
        }
        return true to "Ringing for ${RING_MS / 1000}s"
    }

    private fun stopRing() {
        player?.let {
            runCatching { it.stop() }
            it.release()
        }
        player = null
    }

    private fun lock(message: String?): Pair<Boolean, String> {
        if (!dpm.isAdminActive(admin)) return false to "Remote lock is not turned on in the app"
        dpm.lockNow()
        if (!message.isNullOrBlank()) showLockMessage(message)
        return true to "Screen locked"
    }

    /** Shows the owner's message as a notification, which appears on the lock screen. */
    private fun showLockMessage(message: String) {
        val n = NotificationCompat.Builder(ctx, TrackingService.ALERT_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("This phone is lost")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(LOCK_NOTIFICATION_ID, n)
    }

    private fun wipe(): Pair<Boolean, String> {
        if (!dpm.isAdminActive(admin)) return false to "Remote erase is not turned on in the app"
        // Newer Android versions may block this for apps that are not a device owner.
        // The SecurityException message is sent back to the dashboard if so.
        dpm.wipeData(0)
        return true to "Erase started"
    }

    companion object {
        private const val RING_MS = 60_000L
        private const val LOCK_NOTIFICATION_ID = 42
        @Volatile private var player: MediaPlayer? = null
    }
}
