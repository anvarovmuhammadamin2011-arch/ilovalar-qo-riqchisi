package neth.iecal.curbox.utils

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import neth.iecal.curbox.receivers.AdminReceiver

/**
 * Fully managed mode. Only a phone set up with "dpm set-device-owner" (a freshly reset
 * phone, done by an adult or IT person) makes Curbox the device owner. Curbox never turns
 * this on by itself, and on a normal phone every call here does nothing.
 */
object DeviceOwnerHelper {

    private const val TAG = "DeviceOwner"

    fun isDeviceOwner(context: Context): Boolean = try {
        dpm(context).isDeviceOwnerApp(context.packageName)
    } catch (e: Exception) {
        false
    }

    /** Stops or allows uninstalling Curbox. Returns true only when Android accepted it. */
    fun setUninstallBlocked(context: Context, blocked: Boolean): Boolean {
        if (!isDeviceOwner(context)) return false
        return try {
            dpm(context).setUninstallBlocked(admin(context), context.packageName, blocked)
            // A device owner can also close factory reset and safe mode (which starts the
            // phone without MBSI) for good, where the accessibility guard only bounces.
            for (restriction in listOf(android.os.UserManager.DISALLOW_FACTORY_RESET, android.os.UserManager.DISALLOW_SAFE_BOOT)) {
                if (blocked) dpm(context).addUserRestriction(admin(context), restriction)
                else dpm(context).clearUserRestriction(admin(context), restriction)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Uninstall block not changed: ${e.message}")
            false
        }
    }

    /**
     * Locks the runtime permissions MBSI holds and stops the user from force stopping or
     * clearing its data. Each granted permission is fixed, so Android offers no switch for
     * it. Special access such as the accessibility service, overlay, usage access and
     * notification access are app ops; a device owner cannot lock them, so
     * AntiUninstallBlocker guards their screens instead.
     */
    fun lockPermissions(context: Context): Boolean {
        if (!isDeviceOwner(context)) return false
        return try {
            val dpm = dpm(context)
            val admin = admin(context)
            requestedPermissions(context).forEach { permission ->
                // Pin only a permission MBSI already holds, so enabling protection never grants
                // something the user denied. Only runtime permissions accept this call. App ops
                // such as overlay or usage access throw, and are left to the blocker.
                if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                    return@forEach
                }
                runCatching {
                    dpm.setPermissionGrantState(
                        admin,
                        context.packageName,
                        permission,
                        DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                    )
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Stops the user from force stopping MBSI or clearing its data.
                runCatching { dpm.setUserControlDisabledPackages(admin, listOf(context.packageName)) }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Permission lock not changed: ${e.message}")
            false
        }
    }

    /** After the six digit code: allow uninstalling and give up device owner. */
    @Suppress("DEPRECATION")
    fun releaseManagement(context: Context) {
        if (!isDeviceOwner(context)) return
        val dpm = dpm(context)
        setUninstallBlocked(context, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { dpm.setUserControlDisabledPackages(admin(context), emptyList()) }
        }
        // Hand permission switches back to the user before the owner is gone. The grants stay,
        // but they can be changed again from Settings.
        requestedPermissions(context).forEach { permission ->
            runCatching {
                dpm.setPermissionGrantState(
                    admin(context),
                    context.packageName,
                    permission,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT
                )
            }
        }
        try {
            dpm.clearDeviceOwnerApp(context.packageName)
        } catch (e: SecurityException) {
            Log.w(TAG, "Device owner not cleared: ${e.message}")
        }
    }

    private fun requestedPermissions(context: Context): List<String> =
        context.packageManager
            .getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions
            ?.toList()
            .orEmpty()

    /** The command that makes Curbox the device owner of a freshly reset phone. */
    fun provisioningCommand(context: Context): String =
        "adb shell dpm set-device-owner ${context.packageName}/${AdminReceiver::class.java.name}"

    private fun dpm(context: Context) =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    private fun admin(context: Context) = ComponentName(context, AdminReceiver::class.java)
}
