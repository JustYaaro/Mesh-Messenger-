package com.justyaaro.meshmessenger

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import java.security.SecureRandom

/**
 * App lock: a PIN (salted PBKDF2-HMAC-SHA256 hash, vault-encrypted at
 * rest) and/or the phone's own device credential (fingerprint / face /
 * device PIN via KeyguardManager). Locks when the app has been in the
 * background longer than the chosen timeout; a fresh process always
 * starts locked when enabled.
 *
 * Honest limits: this is a UI gate, not encryption of the data with
 * the PIN. Someone with the unlocked phone and the PIN, or with
 * forensic access to a running process, is not stopped by it. There
 * is no PIN recovery inside the app — the device credential (when the
 * phone has one) is the fallback, otherwise clearing app data /
 * panic wipe is the only way back in, which is why the settings UI
 * warns about it.
 */
object AppLock {

    private const val PREFS = "mesh_applock"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SALT = "pin_salt"
    private const val KEY_HASH = "pin_hash"
    private const val KEY_TIMEOUT = "timeout_seconds"
    const val REQUEST_DEVICE_CREDENTIAL = 4711

    /** Lock-timeout choices offered in the UI, seconds; 0 = immediate. */
    val TIMEOUT_OPTIONS = listOf(0L, 60L, 300L, 900L)

    private val handler = Handler(Looper.getMainLooper())
    private var foregroundCount = 0
    private var backgroundedAt = 0L
    private var unlocked = false
    private var lockDialog: AlertDialog? = null

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false) && hasPin(context)

    fun hasPin(context: Context): Boolean =
        LocalVault.getString(prefs(context), PREFS, KEY_HASH, null)?.isNotBlank() == true

    fun timeoutSeconds(context: Context): Long =
        prefs(context).getLong(KEY_TIMEOUT, 60L)

    fun setTimeoutSeconds(context: Context, seconds: Long) {
        prefs(context).edit().putLong(KEY_TIMEOUT, seconds).apply()
    }

    /** Sets (or replaces) the PIN and enables the lock. */
    fun setPin(context: Context, pin: String) {
        val salt = ByteArray(PinHash.SALT_BYTES)
        SecureRandom().nextBytes(salt)
        val hash = PinHash.hash(pin, salt)
        LocalVault.putString(
            prefs(context), PREFS, KEY_SALT,
            android.util.Base64.encodeToString(salt, android.util.Base64.NO_WRAP),
            commit = true
        )
        LocalVault.putString(
            prefs(context), PREFS, KEY_HASH,
            android.util.Base64.encodeToString(hash, android.util.Base64.NO_WRAP),
            commit = true
        )
        prefs(context).edit().putBoolean(KEY_ENABLED, true).apply()
        unlocked = true
    }

    fun verifyPin(context: Context, pin: String): Boolean {
        val saltB64 = LocalVault.getString(prefs(context), PREFS, KEY_SALT, null)
            ?: return false
        val hashB64 = LocalVault.getString(prefs(context), PREFS, KEY_HASH, null)
            ?: return false
        return try {
            PinHash.verify(
                pin,
                android.util.Base64.decode(saltB64, android.util.Base64.NO_WRAP),
                android.util.Base64.decode(hashB64, android.util.Base64.NO_WRAP)
            )
        } catch (e: Exception) {
            false
        }
    }

    /** Disables the lock and forgets the PIN. Caller verifies first. */
    fun disable(context: Context) {
        prefs(context).edit().putBoolean(KEY_ENABLED, false).apply()
        LocalVault.remove(prefs(context), PREFS, KEY_SALT)
        LocalVault.remove(prefs(context), PREFS, KEY_HASH)
        unlocked = true
    }

    fun deviceCredentialAvailable(context: Context): Boolean {
        val keyguard =
            context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return keyguard?.isDeviceSecure == true
    }

    // ------------------------------------------------------- lifecycle gate

    fun onActivityResumed(activity: Activity) {
        foregroundCount++
        handler.removeCallbacks(backgroundCheck)
        if (!isEnabled(activity)) {
            unlocked = true
            return
        }
        val timeoutMs = timeoutSeconds(activity) * 1000L
        if (unlocked && backgroundedAt > 0L &&
            System.currentTimeMillis() - backgroundedAt >= timeoutMs
        ) {
            unlocked = false
        }
        if (!unlocked) showLock(activity)
    }

    fun onActivityPaused(activity: Activity) {
        foregroundCount = maxOf(0, foregroundCount - 1)
        if (foregroundCount == 0) {
            // Brief delay: moving between our own activities pauses one
            // before resuming the next, and must not count as leaving.
            handler.postDelayed(backgroundCheck, 600L)
        }
    }

    private val backgroundCheck = Runnable {
        if (foregroundCount == 0) {
            backgroundedAt = System.currentTimeMillis()
            // "Immediately" means the next resume always asks again.
            // (backgroundedAt + 0 timeout also covers it, but be explicit
            // in case the clock moves.)
        }
    }

    /** Device-credential result, forwarded by SecureActivity. */
    fun onDeviceCredentialResult(resultCode: Int) {
        if (resultCode == Activity.RESULT_OK) {
            unlocked = true
            backgroundedAt = 0L
            lockDialog?.dismiss()
            lockDialog = null
        }
    }

    fun resetAfterWipe() {
        unlocked = false
        backgroundedAt = 0L
        foregroundCount = 0
        lockDialog?.dismiss()
        lockDialog = null
    }

    private fun showLock(activity: Activity) {
        if (activity.isFinishing || lockDialog?.isShowing == true) return
        val input = EditText(activity).apply {
            hint = activity.getString(R.string.app_lock_pin_hint)
            inputType = InputType.TYPE_CLASS_NUMBER or
                InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setPadding(64, 40, 64, 24)
        }
        val builder = AlertDialog.Builder(activity)
            .setTitle(R.string.app_lock_title)
            .setMessage(R.string.app_lock_message)
            .setView(input)
            .setCancelable(false)
            .setPositiveButton(R.string.app_lock_unlock, null)
        if (deviceCredentialAvailable(activity)) {
            builder.setNeutralButton(R.string.app_lock_device_credential, null)
        }
        val dialog = builder.create()
        lockDialog = dialog
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (verifyPin(activity, input.text.toString())) {
                    unlocked = true
                    backgroundedAt = 0L
                    dialog.dismiss()
                    if (lockDialog === dialog) lockDialog = null
                } else {
                    input.text.clear()
                    Toast.makeText(
                        activity, R.string.app_lock_wrong_pin, Toast.LENGTH_SHORT
                    ).show()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                val keyguard = activity.getSystemService(Context.KEYGUARD_SERVICE)
                    as? KeyguardManager
                @Suppress("DEPRECATION")
                val intent: Intent? = keyguard?.createConfirmDeviceCredentialIntent(
                    activity.getString(R.string.app_lock_title),
                    activity.getString(R.string.app_lock_message)
                )
                if (intent != null) {
                    try {
                        activity.startActivityForResult(
                            intent, REQUEST_DEVICE_CREDENTIAL
                        )
                    } catch (e: Exception) {
                        Toast.makeText(
                            activity,
                            R.string.app_lock_device_unavailable,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
        dialog.show()
    }
}
