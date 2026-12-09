package neth.iecal.curbox.utils

import android.content.Context
import androidx.core.app.NotificationManagerCompat

/**
 * Once every permission of the Protection screen is granted on an admin-linked phone, or two
 * minutes after it was linked, the phone is "locked": MBSI's App info, its permission screens and factory reset send the user home and
 * ask for the admin's six digit code. The lock is kept on disk, so turning one permission off (for
 * example notifications from the notification shade) does not lift it. The right code opens
 * Settings for [WINDOW_MS], so the admin can fix a permission or reset the phone.
 */
object ProtectionLock {
    private const val PREFS = "protection_lock"
    private const val KEY_LOCKED = "locked"
    private const val KEY_OPEN_UNTIL = "openUntil"
    private const val KEY_LINKED_AT = "linkedAt"
    const val WINDOW_MS = 10 * 60_000L
    // Setup gets this long after the phone is linked. Then the lock closes even when a permission
    // is still missing: the student must go to the admin, whose code opens Settings for a while.
    const val ARM_AFTER_MS = 2 * 60_000L

    // The blocker runs in its own process and the code screen in the app's: MODE_MULTI_PROCESS
    // makes each read see what the other process wrote last.
    @Suppress("DEPRECATION")
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_MULTI_PROCESS)

    fun isLocked(context: Context): Boolean = prefs(context).getBoolean(KEY_LOCKED, false)

    fun lock(context: Context) {
        prefs(context).edit().putBoolean(KEY_LOCKED, true).commit()
    }

    /** Remembers when this service first saw the phone linked; later calls keep that time. */
    fun noteLinked(context: Context) {
        val p = prefs(context)
        if (!p.contains(KEY_LINKED_AT)) p.edit().putLong(KEY_LINKED_AT, System.currentTimeMillis()).commit()
    }

    /** True once [ARM_AFTER_MS] passed since the phone was linked. A clock set back counts as passed. */
    fun setupTimeOver(context: Context): Boolean {
        val at = prefs(context).getLong(KEY_LINKED_AT, 0L)
        if (at == 0L) return false
        val now = System.currentTimeMillis()
        return now - at >= ARM_AFTER_MS || now < at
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
     * The Protection screen's permissions: notifications, overlay, notification access, battery
     * and (where the app supports it) device admin. The accessibility service is on whenever
     * this runs inside it.
     */
    fun allGranted(context: Context): Boolean =
        PermissionUtils.hasOverlayPermission(context) &&
            NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            ServiceProtectionManager.isIgnoringBatteryOptimizations(context) &&
            NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName) &&
            (!neth.iecal.curbox.BuildConfig.SUPPORTS_ANTI_UNINSTALL || AntiUninstallManager.isAdminActive(context))
}
