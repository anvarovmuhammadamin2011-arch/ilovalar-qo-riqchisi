package neth.iecal.curbox.receivers

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import neth.iecal.curbox.R
import neth.iecal.curbox.utils.AdminAlert

class AdminReceiver : DeviceAdminReceiver() {
    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        return context.getString(R.string.anti_uninstall_disable_warning)
    }

    /**
     * Device admin went off. When MBSI lifts it itself (the admin's code, or the admin removed
     * this phone) it first clears its own uninstall protection, so that is not reported.
     */
    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
        AdminAlert.send(context, AdminAlert.ADMIN_OFF) { it.antiUninstallConfig2.isEnabled }
    }
}
