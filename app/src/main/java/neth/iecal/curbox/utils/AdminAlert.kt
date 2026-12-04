package neth.iecal.curbox.utils

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.BuildConfig
import neth.iecal.curbox.data.models.Settings
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Tells the admin at once that someone is taking this phone's protection apart: an uninstall
 * that was stopped, the accessibility service or device admin turned off. Sent on its own
 * thread right away, as what may come next is the removal of MBSI, after which the phone never
 * syncs again. Only a phone linked to an admin sends anything.
 */
object AdminAlert {
    const val UNINSTALL_BLOCKED = "uninstall_blocked"
    const val ACCESSIBILITY_OFF = "accessibility_off"
    const val ADMIN_OFF = "admin_off"
    const val PERMISSIONS_BLOCKED = "permissions_blocked"
    const val RESET_BLOCKED = "reset_blocked"

    private const val TAG = "AdminAlert"
    // The server also keeps each type to once every 2 minutes; this only saves needless calls.
    private const val GAP_MS = 60_000L
    private val lastSent = ConcurrentHashMap<String, Long>()

    /** [onlyIf] is checked against the settings first, on the alert's own thread. */
    fun send(context: Context, type: String, onlyIf: (Settings) -> Boolean = { true }) {
        if (!BuildConfig.SUPPORTS_ADMIN_LINK) return
        val now = SystemClock.elapsedRealtime()
        val last = lastSent[type]
        if (last != null && now - last < GAP_MS) return
        lastSent[type] = now
        val app = context.applicationContext
        Thread {
            try {
                val settings = runBlocking { DataStoreManager(app).settings.first() }
                val link = settings.adminLinkConfig
                if (!link.isLinked() || !onlyIf(settings)) return@Thread
                val code = AdminLinkClient.post(link.serverUrl, "/api/device/alert", JSONObject().put("type", type), link.deviceToken).code
                if (code != 200) Log.w(TAG, "$type: server answered $code")
            } catch (e: Exception) {
                lastSent.remove(type)
                Log.w(TAG, "$type not sent: ${e.message}")
            }
        }.start()
    }
}
