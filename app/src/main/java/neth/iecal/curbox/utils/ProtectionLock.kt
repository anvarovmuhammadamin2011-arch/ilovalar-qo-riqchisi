package neth.iecal.curbox.utils

import android.content.Context
import androidx.core.app.NotificationManagerCompat

/**
 * A phone linked to an admin is "locked" from the first moment its service sees the link:
 * MBSI's App info, its permission screens and factory reset send the user home and ask for the
 * admin's six digit code, before any permission of the Protection screen was granted one by one.
 * Setup needs only Android's own activation screens, which are never closed while still off.
 * The lock is kept on disk, so turning one permission off (for example notifications from the
 * notification shade) does not lift it. The right code opens Settings for [WINDOW_MS], so the
 * admin can fix a permission or reset the phone.
 */
object ProtectionLock {
    private const val PREFS = "protection_lock"
    private const val KEY_LOCKED = "locked"
    private const val KEY_OPEN_UNTIL = "openUntil"
    const val WINDOW_MS = 10 * 60_000L

    // The blocker runs in its own process and the code screen in the app's: MODE_MULTI_PROCESS
    // makes each read see what the other process wrote last.
    @Suppress("DEPRECATION")
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_MULTI_PROCESS)

    fun isLocked(context: Context): Boolean = prefs(context).getBoolean(KEY_LOCKED, false)

    fun lock(context: Context) {
        val p = prefs(context)
        if (!p.getBoolean(KEY_LOCKED, false)) p.edit().putBoolean(KEY_LOCKED, true).commit()
    }

    /** The admin released the phone: nothing is locked any more. */
    fun clear(context: Context) {
        prefs(context).edit().clear().commit()
    }

    /** The admin's code was entered: Settings may be used for [WINDOW_MS]. */
    fun openWindow(context: Context) {
        prefs(context).edit().putLong(KEY_OPEN_UNTIL, System.currentTimeMillis() + WINDOW_MS).commit()
    }

    fun isWindowOpen(context: Context): Boolean {
        val until = prefs(context).getLong(KEY_OPEN_UNTIL, 0L)
        val now = System.currentTimeMillis()
        // A clock set back must not stretch the window.
        return until > now && until - now <= WINDOW_MS
    }

    /**
     * The permissions a phone with its own password needs before it locks: notifications,
     * overlay, notification access, battery and (where the app supports it) device admin.
     * A linked phone locks at once instead. The accessibility service is on whenever this
     * runs inside it.
     */
    fun allGranted(context: Context): Boolean =
        PermissionUtils.hasOverlayPermission(context) &&
            NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            ServiceProtectionManager.isIgnoringBatteryOptimizations(context) &&
            NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName) &&
            (!neth.iecal.curbox.BuildConfig.SUPPORTS_ANTI_UNINSTALL || AntiUninstallManager.isAdminActive(context))
}
