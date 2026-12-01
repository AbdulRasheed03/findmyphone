package com.findmyphone.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.telephony.SubscriptionManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import java.time.Instant

/**
 * Foreground service that:
 *  - sends the location every few minutes,
 *  - polls the server for commands every 30 seconds,
 *  - watches for SIM changes and low battery.
 */
class TrackingService : Service() {

    private lateinit var prefs: Prefs
    private lateinit var api: Api
    private lateinit var commands: CommandHandler
    private lateinit var worker: Handler
    private val workerThread = HandlerThread("fmp-worker")
    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private var simListener: SubscriptionManager.OnSubscriptionsChangedListener? = null

    /** Sends the offline queue as soon as any internet connection comes back. */
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = flushOutbox()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) flushOutbox()
        }
    }
    private var networkWatched = false

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let { upload(it) }
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            Api.io.execute {
                try {
                    handle(api.pollCommands())
                    Outbox.flush(this@TrackingService) { handle(it) }
                } catch (e: Exception) {
                    Log.w(TAG, "poll failed: ${e.message}")
                }
            }
            worker.postDelayed(this, POLL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        api = Api(prefs)
        commands = CommandHandler(this) { requestFreshLocation() }
        workerThread.start()
        worker = Handler(workerThread.looper)
        createChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!prefs.isPaired || !hasLocation()) {
            stopSelf()
            return START_NOT_STICKY
        }
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        )
        startLocationUpdates()
        worker.removeCallbacks(poll)
        worker.post(poll)
        watchSim()
        watchNetwork()
        if (intent?.action == ACTION_SMS_LOCATE) {
            intent.getStringExtra(EXTRA_REPLY_TO)?.let { replyLocationBySms(it) }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        fused.removeLocationUpdates(locationCallback)
        worker.removeCallbacksAndMessages(null)
        simListener?.let { getSystemService(SubscriptionManager::class.java).removeOnSubscriptionsChangedListener(it) }
        if (networkWatched) runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback) }
        workerThread.quitSafely()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------- location ----------

    private fun hasLocation() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @Suppress("MissingPermission")
    private fun startLocationUpdates() {
        val req = LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, LOCATION_INTERVAL_MS)
            .setMinUpdateIntervalMillis(LOCATION_INTERVAL_MS / 2)
            .build()
        fused.removeLocationUpdates(locationCallback)
        fused.requestLocationUpdates(req, locationCallback, workerThread.looper)
    }

    @Suppress("MissingPermission")
    private fun requestFreshLocation() {
        fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, CancellationTokenSource().token)
            .addOnSuccessListener { loc -> loc?.let { upload(it) } }
    }

    /** Fresh high-accuracy fix (up to 30 s), texted back to whoever sent the SMS command. */
    @Suppress("MissingPermission")
    private fun replyLocationBySms(to: String) {
        val req = CurrentLocationRequest.Builder()
            .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
            .setDurationMillis(30_000)
            .setMaxUpdateAgeMillis(60_000)
            .build()
        val reply = { loc: Location? ->
            Api.io.execute {
                val fix = loc ?: SmsFallback.lastLocation(this)
                SmsFallback.send(this, to, "Find My Phone: " + SmsFallback.locationText(fix, batteryPercent()))
            }
            loc?.let { upload(it) }
            Unit
        }
        fused.getCurrentLocation(req, CancellationTokenSource().token)
            .addOnSuccessListener { reply(it) }
            .addOnFailureListener { reply(null) }
    }

    private fun upload(loc: Location) {
        val battery = batteryPercent()
        val accuracy = if (loc.hasAccuracy()) loc.accuracy else null
        val at = Instant.ofEpochMilli(loc.time).toString()
        Api.io.execute {
            try {
                // Send anything queued while offline first, so the trail stays in order.
                Outbox.flush(this) { handle(it) }
                handle(api.sendLocation(loc.latitude, loc.longitude, accuracy, battery, at))
            } catch (e: Exception) {
                Log.w(TAG, "upload failed, queued: ${e.message}")
                Outbox.addLocation(this, loc.latitude, loc.longitude, accuracy, at)
            }
            checkBattery(battery)
        }
    }

    private fun batteryPercent(): Int? =
        getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?.takeIf { it in 0..100 }

    private fun checkBattery(level: Int?) {
        if (level == null) return
        if (level <= 15 && !prefs.lowBatteryAlerted) {
            Outbox.alert(this, "low_battery", "Battery at $level%. Last location before the phone dies.")
            prefs.lowBatteryAlerted = true
        } else if (level > 25) {
            prefs.lowBatteryAlerted = false
        }
    }

    // ---------- commands (runs on Api.io) ----------

    private fun handle(list: List<RemoteCommand>) {
        for (cmd in list) {
            val (ok, result) = commands.run(cmd)
            try {
                api.ack(cmd.id, ok, result)
            } catch (e: Exception) {
                Log.w(TAG, "ack failed: ${e.message}")
            }
        }
    }

    // ---------- offline queue ----------

    private fun flushOutbox() {
        Api.io.execute { runCatching { Outbox.flush(this) { handle(it) } } }
    }

    private fun watchNetwork() {
        if (networkWatched) return
        runCatching {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback)
            networkWatched = true
        }
    }

    // ---------- SIM watch ----------

    private fun watchSim() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return
        if (simListener != null) return
        val sm = getSystemService(SubscriptionManager::class.java)
        val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() = checkSim()
        }
        simListener = listener
        if (Build.VERSION.SDK_INT >= 30) {
            sm.addOnSubscriptionsChangedListener(mainExecutor, listener)
        } else {
            @Suppress("DEPRECATION")
            sm.addOnSubscriptionsChangedListener(listener)
        }
        checkSim()
    }

    @Suppress("MissingPermission")
    private fun checkSim() {
        val fp = simFingerprint(this) ?: return
        val old = prefs.simFingerprint
        prefs.simFingerprint = fp
        if (old != null && old != fp) {
            val detail = if (fp.isEmpty()) "SIM card was removed" else "SIM card changed (now: $fp)"
            // Queued if the phone is offline (likely when the SIM was just pulled) and sent once back online.
            Api.io.execute { runCatching { Outbox.alert(this, "sim_changed", detail) } }
            requestFreshLocation()
        }
    }

    // ---------- notification ----------

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, SERVICE_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Find My Phone is on")
            .setContentText("This phone can be located and locked remotely.")
            .setContentIntent(open)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val TAG = "FMP"
        private const val NOTIFICATION_ID = 7
        private const val POLL_MS = 30_000L
        private const val LOCATION_INTERVAL_MS = 5 * 60_000L
        const val SERVICE_CHANNEL = "tracking"
        const val ALERT_CHANNEL = "alerts"
        const val ACTION_SMS_LOCATE = "com.findmyphone.app.SMS_LOCATE"
        const val EXTRA_REPLY_TO = "reply_to"

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, TrackingService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, TrackingService::class.java))
        }

        fun createChannels(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(SERVICE_CHANNEL, "Protection status", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(ALERT_CHANNEL, "Lost phone message", NotificationManager.IMPORTANCE_HIGH).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            })
        }

        /** Carrier + network code per active SIM slot. Null if permission is missing. */
        @Suppress("MissingPermission")
        fun simFingerprint(ctx: Context): String? {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return null
            val subs = ctx.getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList ?: emptyList()
            return subs.map { s ->
                val mccMnc = if (Build.VERSION.SDK_INT >= 29) "${s.mccString}${s.mncString}" else "${s.mcc}${s.mnc}"
                "slot${s.simSlotIndex}:${s.carrierName}:$mccMnc:${s.subscriptionId}"
            }.sorted().joinToString(", ")
        }
    }
}
