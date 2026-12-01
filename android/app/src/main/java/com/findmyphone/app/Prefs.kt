package com.findmyphone.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores pairing details. The device key is encrypted with an AES-256-GCM key that
 * lives in the Android Keystore, so it never sits on disk in plain text.
 */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("fmp", Context.MODE_PRIVATE)

    var serverUrl: String?
        get() = sp.getString("server_url", null)
        set(v) = sp.edit().putString("server_url", v).apply()

    var deviceId: String?
        get() = sp.getString("device_id", null)
        set(v) = sp.edit().putString("device_id", v).apply()

    var deviceKey: String?
        get() = sp.getString("device_key_enc", null)?.let { decrypt(it) }
        set(v) = sp.edit().putString("device_key_enc", v?.let { encrypt(it) }).apply()

    var simFingerprint: String?
        get() = sp.getString("sim_fp", null)
        set(v) = sp.edit().putString("sim_fp", v).apply()

    var lowBatteryAlerted: Boolean
        get() = sp.getBoolean("low_batt", false)
        set(v) = sp.edit().putBoolean("low_batt", v).apply()

    /** Emergency number for automatic SMS alerts when offline. */
    var smsNumber: String?
        get() = sp.getString("sms_number", null)
        set(v) = sp.edit().putString("sms_number", v).apply()

    /** SHA-256 of the SMS command code; the code itself is never stored. */
    var smsCodeHash: String?
        get() = sp.getString("sms_code_hash", null)
        set(v) = sp.edit().putString("sms_code_hash", v).apply()

    var smsFailures: String?
        get() = sp.getString("sms_fails", null)
        set(v) = sp.edit().putString("sms_fails", v).apply()

    var smsAutoSent: String?
        get() = sp.getString("sms_auto_sent", null)
        set(v) = sp.edit().putString("sms_auto_sent", v).apply()

    val isPaired: Boolean
        get() = !serverUrl.isNullOrBlank() && !deviceId.isNullOrBlank() && deviceKey != null

    fun clear() = sp.edit().clear().apply()

    /** Encrypts with the Keystore-held key (used by [Outbox]). */
    fun encryptString(plain: String): String = encrypt(plain)
    fun decryptString(stored: String): String? = decrypt(stored)

    // ---------- Keystore helpers ----------

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val out = c.iv + c.doFinal(plain.toByteArray())
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String? = try {
        val raw = Base64.decode(stored, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
        String(c.doFinal(raw, 12, raw.size - 12))
    } catch (e: Exception) {
        null
    }

    companion object {
        private const val ALIAS = "fmp_device_key"
    }
}
