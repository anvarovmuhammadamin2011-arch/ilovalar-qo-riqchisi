package neth.iecal.curbox.utils

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Removes MBSI from the phone once it is allowed to go: after the admin's six digit code, or
 * after the admin removed this phone in the panel. Android always asks "Uninstall this app?";
 * while a removal is pending the accessibility service confirms that question for MBSI only.
 */
object SelfUninstall {
    private const val PREFS = "self_uninstall"
    private const val KEY_PENDING_AT = "pendingAt"
    // How long an allowed removal may be confirmed automatically.
    private const val PENDING_MS = 3 * 60_000L

    /** Call after protection was lifted. Opens Android's uninstall question for MBSI. */
    suspend fun start(context: Context) {
        val app = context.applicationContext
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_PENDING_AT, System.currentTimeMillis()).apply()
        // Device admin goes away a moment after the request; Android refuses to remove an active admin.
        withContext(Dispatchers.Default) {
            repeat(30) {
                if (!AntiUninstallManager.isAdminActive(app)) return@withContext
                delay(100L)
            }
        }
        val uri = Uri.parse("package:${app.packageName}")
        withContext(Dispatchers.Main) {
            val opened = runCatching {
                app.startActivity(Intent(Intent.ACTION_DELETE, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
            if (!opened) {
                runCatching {
                    app.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
        }
    }

    /** True for a few minutes after [start]: the uninstall question for MBSI may be confirmed. */
    fun isPending(context: Context): Boolean {
        val at = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_PENDING_AT, 0L)
        return at > 0 && System.currentTimeMillis() - at in 0..PENDING_MS
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_PENDING_AT).apply()
    }
}
