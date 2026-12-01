package com.findmyphone.app

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import kotlin.math.PI
import kotlin.math.sin

/**
 * Loud anti-theft siren.
 *
 * - A wailing two-tone siren generated in code, so it does not depend on the phone's alarm sound.
 * - Plays on the alarm stream, which rings even on silent.
 * - Forces the alarm volume back to maximum every half second, so the volume keys do not help a thief.
 * - Vibrates at the same time.
 * - Stops after [MAX_MS], on a "stop_ring" command from the dashboard, or when the owner
 *   confirms their PIN / fingerprint from the notification ([StopAlarmActivity]).
 */
object Siren {
    const val MAX_MS = 5 * 60_000L
    private const val NOTIFICATION_ID = 43
    private const val SAMPLE_RATE = 44_100
    private const val CYCLE_SECONDS = 1.2

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var track: AudioTrack? = null
    @Volatile var isRunning = false
        private set

    private var appCtx: Context? = null

    private val keepVolumeUp = object : Runnable {
        override fun run() {
            val ctx = appCtx ?: return
            if (!isRunning) return
            val audio = ctx.getSystemService(AudioManager::class.java)
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            if (audio.getStreamVolume(AudioManager.STREAM_ALARM) < max) {
                audio.setStreamVolume(AudioManager.STREAM_ALARM, max, 0)
            }
            main.postDelayed(this, 500)
        }
    }

    private val autoStop = Runnable { stop() }

    fun start(ctx: Context) {
        main.post {
            stopInternal()
            appCtx = ctx.applicationContext
            isRunning = true

            val audio = ctx.getSystemService(AudioManager::class.java)
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)

            track = buildTrack().also { it.play() }
            vibrator(ctx)?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 200), 0))
            showStopNotification(ctx)

            main.post(keepVolumeUp)
            main.postDelayed(autoStop, MAX_MS)
        }
    }

    fun stop() {
        main.post { stopInternal() }
    }

    private fun stopInternal() {
        isRunning = false
        main.removeCallbacks(keepVolumeUp)
        main.removeCallbacks(autoStop)
        track?.let {
            runCatching { it.stop() }
            it.release()
        }
        track = null
        appCtx?.let { ctx ->
            vibrator(ctx)?.cancel()
            ctx.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        }
    }

    /** One siren cycle (rise then fall), looped forever by the AudioTrack. */
    private fun buildTrack(): AudioTrack {
        val frames = (SAMPLE_RATE * CYCLE_SECONDS).toInt()
        val pcm = ShortArray(frames)
        var phase = 0.0
        for (i in 0 until frames) {
            val t = i.toDouble() / frames                     // 0..1 through the cycle
            val sweep = if (t < 0.5) t * 2 else (1 - t) * 2   // 0 -> 1 -> 0
            val freq = 650 + sweep * 850                      // 650 Hz .. 1500 Hz
            phase += 2 * PI * freq / SAMPLE_RATE
            // Square wave with a little sine mixed in: harsh and loud on small speakers.
            val s = sin(phase)
            val square = if (s >= 0) 1.0 else -1.0
            pcm[i] = ((square * 0.75 + s * 0.25) * Short.MAX_VALUE * 0.95).toInt().toShort()
        }
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(frames * 2)
            .build()
        t.write(pcm, 0, frames)
        t.setLoopPoints(0, frames, -1)
        return t
    }

    private fun showStopNotification(ctx: Context) {
        val stop = PendingIntent.getActivity(
            ctx, 1, Intent(ctx, StopAlarmActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(ctx, TrackingService.ALERT_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Alarm ringing")
            .setContentText("Owner: tap and confirm your PIN or fingerprint to stop.")
            .setContentIntent(stop)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, n)
    }

    private fun vibrator(ctx: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") ctx.getSystemService(Vibrator::class.java)
}
