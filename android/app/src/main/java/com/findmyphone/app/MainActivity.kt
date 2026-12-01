package com.findmyphone.app

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var status: TextView

    private val askLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh() }
    private val askSingle = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }
    private val askSms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { saveSms() }
    private val askAdmin = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        status = findViewById(R.id.statusText)
        TrackingService.createChannels(this)

        findViewById<Button>(R.id.pairBtn).setOnClickListener { pair() }

        findViewById<Button>(R.id.locationBtn).setOnClickListener {
            val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
            askLocation.launch(perms.toTypedArray())
        }

        findViewById<Button>(R.id.bgLocationBtn).setOnClickListener {
            if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
                toastStatus("Allow location first, then this one.")
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setTitle("Allow all the time")
                .setMessage("On the next screen choose \"Allow all the time\" so the phone can be found while the app is closed.")
                .setPositiveButton("Continue") { _, _ -> askSingle.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) }
                .setNegativeButton("Cancel", null)
                .show()
        }

        findViewById<Button>(R.id.phoneStateBtn).setOnClickListener {
            askSingle.launch(Manifest.permission.READ_PHONE_STATE)
        }

        findViewById<Button>(R.id.adminBtn).setOnClickListener {
            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent())
                .putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, getString(R.string.admin_description))
            askAdmin.launch(intent)
        }

        findViewById<Button>(R.id.smsBtn).setOnClickListener {
            askSms.launch(arrayOf(Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS))
        }

        findViewById<Button>(R.id.batteryBtn).setOnClickListener { OemSettings.requestIgnoreBatteryOptimizations(this) }
        findViewById<Button>(R.id.autostartBtn).setOnClickListener { OemSettings.openAutostart(this) }
        findViewById<Button>(R.id.bgPowerBtn).setOnClickListener { OemSettings.openBackgroundPower(this) }

        findViewById<Button>(R.id.startBtn).setOnClickListener {
            if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
                toastStatus("Allow location first.")
            } else {
                TrackingService.start(this)
                toastStatus("Protection is on. You can close the app.")
            }
        }

        findViewById<Button>(R.id.unpairBtn).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Unpair this phone?")
                .setMessage("It will stop sending its location. Remove it from the dashboard too.")
                .setPositiveButton("Unpair") { _, _ ->
                    TrackingService.stop(this)
                    prefs.clear()
                    refresh()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun saveSms() {
        if (!SmsFallback.canSend(this) || !SmsFallback.canReceive(this)) {
            toastStatus("SMS permission was not allowed. If Android blocks it, open App info > ⋮ > Allow restricted settings, then try again.")
            return
        }
        val codeBox = findViewById<EditText>(R.id.smsCode)
        val code = codeBox.text.toString().trim()
        val number = findViewById<EditText>(R.id.smsNumber).text.toString().trim()
        if (code.isNotEmpty() && (code.length < 6 || code.contains(' '))) {
            toastStatus("SMS code must be at least 6 characters with no spaces.")
            return
        }
        if (code.isEmpty() && prefs.smsCodeHash == null) {
            toastStatus("Choose a secret SMS code first.")
            return
        }
        if (code.isNotEmpty()) prefs.smsCodeHash = SmsFallback.hashSecret(code)
        prefs.smsNumber = number.ifEmpty { null }
        codeBox.text.clear()
        refresh()
    }

    private fun pair() {
        val url = findViewById<EditText>(R.id.serverUrl).text.toString().trim()
        val code = findViewById<EditText>(R.id.pairCode).text.toString().trim().uppercase()
        if (!url.startsWith("https://")) {
            toastStatus("Server URL must start with https://")
            return
        }
        if (code.length < 6) {
            toastStatus("Enter the pairing code shown on the dashboard.")
            return
        }
        toastStatus("Pairing...")
        val model = "${Build.MANUFACTURER} ${Build.MODEL}"
        Api.io.execute {
            try {
                val (id, key) = Api(prefs).pair(url, code, model)
                prefs.serverUrl = url
                prefs.deviceId = id
                prefs.deviceKey = key
                prefs.simFingerprint = TrackingService.simFingerprint(this)
                runOnUiThread { refresh() }
            } catch (e: Exception) {
                runOnUiThread { toastStatus("Pairing failed: ${e.message}") }
            }
        }
    }

    private fun refresh() {
        val paired = prefs.isPaired
        findViewById<View>(R.id.pairSection).visibility = if (paired) View.GONE else View.VISIBLE
        findViewById<View>(R.id.setupSection).visibility = if (paired) View.VISIBLE else View.GONE
        if (paired && prefs.smsNumber != null) findViewById<EditText>(R.id.smsNumber).setText(prefs.smsNumber)
        if (!paired) {
            status.text = "Not paired yet. Open your dashboard, press Add device, and type the code here."
            return
        }
        val dpm = getSystemService(DevicePolicyManager::class.java)
        val checks = listOf(
            "Location" to granted(Manifest.permission.ACCESS_FINE_LOCATION),
            "Location all the time" to granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
            "SIM change detection" to granted(Manifest.permission.READ_PHONE_STATE),
            "Remote lock and erase" to dpm.isAdminActive(adminComponent()),
            "Battery optimisation off" to OemSettings.isIgnoringBatteryOptimizations(this),
            "SMS backup" to (prefs.smsCodeHash != null && SmsFallback.canReceive(this) && SmsFallback.canSend(this)),
        )
        status.text = buildString {
            append("Paired with ${prefs.serverUrl}\n\n")
            checks.forEach { (name, ok) -> append(if (ok) "✓ " else "✗ ").append(name).append('\n') }
            append("\nAutostart and background power can't be checked by the app. Set them with the buttons below.")
        }
    }

    private fun toastStatus(msg: String) {
        status.text = msg
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun adminComponent() = ComponentName(this, AdminReceiver::class.java)
}
