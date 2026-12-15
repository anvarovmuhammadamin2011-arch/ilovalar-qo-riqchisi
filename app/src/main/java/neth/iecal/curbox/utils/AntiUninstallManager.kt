package neth.iecal.curbox.utils

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import neth.iecal.curbox.receivers.AdminReceiver
import java.security.MessageDigest

/**
 * Wraps the device admin used for uninstall protection and the small bits of password
 * logic that both the settings screen and the blocker need to share.
 */
object AntiUninstallManager {

    fun adminComponent(context: Context): ComponentName =
        ComponentName(context.applicationContext, AdminReceiver::class.java)

    private fun dpm(context: Context): DevicePolicyManager =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    fun isAdminActive(context: Context): Boolean =
        dpm(context).isAdminActive(adminComponent(context))

    /** Removes a regular device admin. Device ownership must be cleared separately. */
    fun removeProtection(context: Context) {
        val dpm = dpm(context)
        val component = adminComponent(context)
        // Device ownership is removed separately from the service protection screen.
        if (dpm.isDeviceOwnerApp(context.packageName)) return
        if (dpm.isAdminActive(component)) {
            dpm.removeActiveAdmin(component)
        }
    }

    /**
     * Checks a typed password against [stored]: the SHA-256 hex this app writes, or the
     * PBKDF2 verifier Curbox Admin sends for its six digit code. PBKDF2 is slow on
     * purpose, so call this off the main thread.
     */
    fun verifyPassword(password: String, stored: String): Boolean {
        if (stored.isEmpty()) return false
        if (!stored.startsWith("pbkdf2$")) {
            return MessageDigest.isEqual(hashPassword(password).toByteArray(), stored.toByteArray())
        }
        val parts = stored.split('$')
        if (parts.size != 4) return false
        return try {
            val iterations = parts[1].toInt()
            val salt = android.util.Base64.decode(parts[2], android.util.Base64.DEFAULT)
            val expected = android.util.Base64.decode(parts[3], android.util.Base64.DEFAULT)
            val spec = javax.crypto.spec.PBEKeySpec(password.toCharArray(), salt, iterations, expected.size * 8)
            val actual = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            spec.clearPassword()
            MessageDigest.isEqual(actual, expected)
        } catch (e: Exception) {
            false
        }
    }

    fun hashPassword(password: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(password.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
