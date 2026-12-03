package neth.iecal.curbox.blockers

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import neth.iecal.curbox.CrashLogger
import neth.iecal.curbox.R
import neth.iecal.curbox.blockers.uihider.NodeFinder
import neth.iecal.curbox.data.models.AntiUninstallConfig
import neth.iecal.curbox.data.models.AntiUninstallMode
import neth.iecal.curbox.services.AppBlockerService
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.utils.AntiUninstallManager
import neth.iecal.curbox.utils.ServiceProtectionManager
import java.util.Locale


/**
 * Keeps Curbox installed and running by bouncing the user away from the screens that could undo
 * protection while it is locked: the device admin deactivation screen and the accessibility service
 * disable screens. When a timed or cooldown unlock finishes, the admin is removed so the user can
 * leave freely.
 */
class AntiUninstallBlocker : BaseBlocker() {

    companion object {
        const val INTENT_ACTION_REFRESH_ANTI_UNINSTALL = "neth.iecal.curbox.refresh.anti_uninstall"
        const val EXTRA_UNLOCKED = "unlocked"

        // The AOSP activity that activates or deactivates a device admin.
        private const val DEVICE_ADMIN_SCREEN_CLASS = "DeviceAdminAdd"
        private const val SETTINGS_PACKAGE = "com.android.settings"
        private const val ACCESSIBILITY_SHORTCUT_TITLE = "accessibility_shortcut_title"
        private const val SCREEN_SCAN_INTERVAL_MS = 300L
        private const val UNINSTALL_SCAN_INTERVAL_MS = 250L
        private const val CODE_SCREEN_COOLDOWN_MS = 2500L
        // Screens where an uninstall can be confirmed: system installers, Xiaomi's security app, Play Store.
        private val UNINSTALL_PACKAGES = setOf(
            "com.android.packageinstaller", "com.google.android.packageinstaller", "com.miui.packageinstaller",
            "com.miui.securitycenter", "com.samsung.android.packageinstaller",
            "com.oplus.packageinstaller", "com.coloros.packageinstaller",
            "com.vivo.packageinstaller", "com.huawei.android.packageinstaller",
            "com.android.vending"
        )
        // Words of an uninstall button or question, in English, Russian and Uzbek.
        private val UNINSTALL_WORDS = listOf(
            "uninstall", "удал", "chirish", "chirib", "chirilsin", "chirasiz", "ochir"
        )
        private val SERVICE_LABELS = listOf("App Blocker")
        private const val PERMISSION_SCAN_INTERVAL_MS = 300L
        private const val GRANTED_CHECK_INTERVAL_MS = 5000L
        // Where an app's permissions can be turned off: the permission controller and phone makers' security apps.
        private val PERMISSION_PACKAGES = setOf(
            "com.google.android.permissioncontroller", "com.android.permissioncontroller",
            "com.lbe.security.miui", "com.miui.securitycenter", "com.huawei.systemmanager",
            "com.samsung.android.lool", "com.coloros.safecenter", "com.oplus.safecenter", "com.iqoo.secure"
        )
        // Settings words of a screen that turns one of our permissions off, in English, Russian and Uzbek.
        private val PERMISSION_WORDS = listOf(
            "allow", "permission", "access", "notification", "battery", "force stop", "disable", "restrict",
            "разреш", "доступ", "уведомл", "батар", "останов", "отключ", "огранич",
            "ruxsat", "bildirishnoma", "batareya", "xabarnoma", "to‘xtat", "toʻxtat", "to'xtat", "cheklash"
        )
    }

    @Volatile private var config: AntiUninstallConfig = AntiUninstallConfig()
    // A phone the admin manages, with a release code set: removing Curbox always needs that code.
    @Volatile private var adminCodeRequired = false
    private var lastScreenScan = 0L
    private var lastUninstallScan = 0L
    private var lastCodeScreen = 0L
    private var lastPermissionScan = 0L
    private var lastGrantedCheck = 0L
    @Volatile private var setupDone = false
    private lateinit var service: AppBlockerService
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var settingsJob: kotlinx.coroutines.Job? = null
    private var receiverRegistered = false

    // Resolving these needs binder calls, so build the label once per blocker instance.
    private val shortcutTitle by lazy { buildShortcutTitle() }

    private var foundCount = 0
    fun setupBlocker(service: BaseBlockingService) {
        if (service !is AppBlockerService) return
        this.service = service
        settingsJob?.cancel()
        settingsJob = scope.launch {
            service.dataStoreManager.settings.collectLatest {
                config = it.antiUninstallConfig2
                // On any admin-linked device the granted permissions (accessibility, device
                // admin, uninstall) are protected: turning them off needs the six digit code.
                // This blocker only runs while accessibility is already ON, so it guards
                // disabling, never the first-time enable during onboarding.
                adminCodeRequired = it.adminLinkConfig.isLinked()
            }
        }
    }

    fun setupReceivers() {
        if (receiverRegistered) return
        ContextCompat.registerReceiver(
            service,
            refreshReceiver,
            IntentFilter(INTENT_ACTION_REFRESH_ANTI_UNINSTALL),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        receiverRegistered = true
    }

    fun removeReceivers() {
        if (!receiverRegistered) return
        service.unregisterReceiver(refreshReceiver)
        receiverRegistered = false
    }

    fun onDestroy() {
        settingsJob?.cancel()
        scope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
    }

    private val refreshReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.getBooleanExtra(EXTRA_UNLOCKED, false) == true) {
                adminCodeRequired = false
                config = config.copy(
                    isEnabled = false,
                    adminManaged = false,
                    passwordHash = "",
                    unlockRequestedAtMs = 0L
                )
                return
            }
            scope.launch {
                try {
                    val settings = service.dataStoreManager.settings.first()
                    config = settings.antiUninstallConfig2
                    adminCodeRequired = settings.adminLinkConfig.isLinked()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    CrashLogger(service).logNonFatalError(e)
                }
            }
        }
    }

    fun doAntiUninstallCheck(event: AccessibilityEvent?) {
        event ?: return
        val current = config
        val managed = adminCodeRequired
        if (!current.isEnabled && !managed) return

        // A finished timed or cooldown unlock lifts protection for good.
        if (current.isEnabled && AntiUninstallManager.isUnlockComplete(current)) {
            finishUnlock()
            return
        }

        val pkg = event.packageName?.toString().orEmpty()
        if (pkg == service.packageName) return
        val passwordProtected = managed || (current.isEnabled && current.mode == AntiUninstallMode.PASSWORD)
        if (passwordProtected && isUninstallScreen(event, pkg)) {
            bounce()
            return
        }
        // A managed phone: a screen that turns off one of Curbox's permissions sends the user home.
        if (managed && isOwnPermissionScreen(event, pkg)) {
            bounce()
            return
        }

        // isAdminActive is a binder call, so only pay for it on the screens we may bounce from.
        val onAdminScreen = event.className?.toString()?.contains(DEVICE_ADMIN_SCREEN_CLASS) == true
        val inSettings = pkg == SETTINGS_PACKAGE
        if (!onAdminScreen && !inSettings) return
        val adminActive = AntiUninstallManager.isAdminActive(service)
        // Without device admin, a managed phone still guards its accessibility service.
        if (!adminActive && !managed) return

        if (onAdminScreen) {
            // The same screen also turns device admin on during setup; only guard turning it off.
            if (adminActive) bounce()
            return
        }

        // Bounce the moment the user taps Curbox's row in accessibility settings.
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && clickHitsOurService(event.source)) {
            bounce()
            return
        }

        val now = SystemClock.uptimeMillis()
        if (now - lastScreenScan < SCREEN_SCAN_INTERVAL_MS) return
        lastScreenScan = now

        val root = service.rootInActiveWindow ?: return
        try {
            val appNameMatch = root.findAccessibilityNodeInfosByText(service.getString(R.string.app_name))
            val hasAppName = !appNameMatch.isNullOrEmpty()
            appNameMatch?.forEach { NodeFinder.recycle(it) }
            if (hasAppName) {
                val admMatch = root.findAccessibilityNodeInfosByText("device admin app")
                val hasAdm = !admMatch.isNullOrEmpty()
                admMatch?.forEach { NodeFinder.recycle(it) }
                if (hasAdm) {
                    bounce()
                    return
                }
            }

            // Accessibility Service Block
            val shortcutMatches = root.findAccessibilityNodeInfosByText(shortcutTitle)
            val hasShortcut = !shortcutMatches.isNullOrEmpty()
            shortcutMatches?.forEach { NodeFinder.recycle(it) }
            if (hasShortcut) {
                bounce()
                return
            }

            val nodes = root.findAccessibilityNodeInfosByText(
                service.getString(R.string.accessibility_permission_app_blocker)
            )
            if (!nodes.isNullOrEmpty()) {
                nodes.forEach { NodeFinder.recycle(it) }
                bounce()
            }
        } finally {
            NodeFinder.recycle(root)
        }
    }

    private fun bounce() {
        service.pressBack()
        service.pressHome()
        val needsCode = config.adminManaged || adminCodeRequired ||
            (config.isEnabled && config.mode == AntiUninstallMode.PASSWORD)
        if (needsCode) askForAdminCode()
    }

    /**
     * An uninstall question or button for Curbox: in a system installer, Settings, Xiaomi's security
     * app or the home screen's long press menu. Checks window state changes and throttled content updates.
     */
    private fun isUninstallScreen(event: AccessibilityEvent, pkg: String): Boolean {
        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return false
        val watched = pkg in UNINSTALL_PACKAGES || pkg == SETTINGS_PACKAGE ||
            pkg == service.getDefaultLauncherPackageNameSafe()
        if (!watched) return false
        val now = SystemClock.uptimeMillis()
        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (now - lastUninstallScan < UNINSTALL_SCAN_INTERVAL_MS) return false
        }
        lastUninstallScan = now

        val root = service.rootInActiveWindow ?: return false
        try {
            val appName = service.getString(R.string.app_name)
            var label = root.findAccessibilityNodeInfosByText(appName)
            var hasLabel = !label.isNullOrEmpty()
            label?.forEach { NodeFinder.recycle(it) }
            if (!hasLabel && appName.contains("MBSI", ignoreCase = true) && !appName.equals("MBSI", ignoreCase = true)) {
                label = root.findAccessibilityNodeInfosByText("MBSI")
                hasLabel = !label.isNullOrEmpty()
                label?.forEach { NodeFinder.recycle(it) }
            }
            if (!hasLabel) return false
            for (word in UNINSTALL_WORDS) {
                val hits = root.findAccessibilityNodeInfosByText(word)
                if (!hits.isNullOrEmpty()) {
                    hits.forEach { NodeFinder.recycle(it) }
                    return true
                }
            }
            return false
        } finally {
            NodeFinder.recycle(root)
        }
    }

    /**
     * Curbox's own App info or permission screens (overlay, notifications, battery, usage access,
     * force stop) in Settings or a permission app. Only once setup is done: while a permission is
     * still missing, the admin must be able to grant it.
     */
    private fun isOwnPermissionScreen(event: AccessibilityEvent, pkg: String): Boolean {
        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return false
        val inPermissionApp = pkg in PERMISSION_PACKAGES
        if (!inPermissionApp && pkg != SETTINGS_PACKAGE) return false
        val now = SystemClock.uptimeMillis()
        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && now - lastPermissionScan < PERMISSION_SCAN_INTERVAL_MS) return false
        lastPermissionScan = now
        if (now - lastGrantedCheck > GRANTED_CHECK_INTERVAL_MS) {
            lastGrantedCheck = now
            setupDone = neth.iecal.curbox.utils.PermissionUtils.hasOverlayPermission(service) &&
                androidx.core.app.NotificationManagerCompat.from(service).areNotificationsEnabled() &&
                ServiceProtectionManager.isIgnoringBatteryOptimizations(service)
        }
        if (!setupDone) return false

        val root = service.rootInActiveWindow ?: return false
        try {
            val appName = service.getString(R.string.app_name)
            var hasLabel = false
            for (label in listOf(appName, "MBSI").distinct()) {
                val hits = root.findAccessibilityNodeInfosByText(label)
                if (!hits.isNullOrEmpty()) hasLabel = true
                hits?.forEach { NodeFinder.recycle(it) }
                if (hasLabel) break
            }
            if (!hasLabel) return false
            if (inPermissionApp) return true
            for (word in PERMISSION_WORDS) {
                val hits = root.findAccessibilityNodeInfosByText(word)
                if (!hits.isNullOrEmpty()) {
                    hits.forEach { NodeFinder.recycle(it) }
                    return true
                }
            }
            return false
        } finally {
            NodeFinder.recycle(root)
        }
    }

    private var launcherPackage: String? = null

    private fun AppBlockerService.getDefaultLauncherPackageNameSafe(): String {
        launcherPackage?.let { return it }
        val found = runCatching {
            packageManager.resolveActivity(
                android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME), 0
            )?.activityInfo?.packageName
        }.getOrNull().orEmpty()
        launcherPackage = found
        return found
    }

    /** Opens the code screen; after the right code, Curbox can be removed like any app. */
    private fun askForAdminCode() {
        val now = SystemClock.uptimeMillis()
        if (now - lastCodeScreen < CODE_SCREEN_COOLDOWN_MS) return
        lastCodeScreen = now
        val intent = android.content.Intent(service, neth.iecal.curbox.ui.activity.WarningActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra("mode", neth.iecal.curbox.Constants.WARNING_SCREEN_MODE_ADMIN_BLOCK)
            .putExtra("admin_kind", "uninstall")
        mainHandler.postDelayed({
            try {
                service.startActivity(intent)
            } catch (e: Exception) {
                CrashLogger(service).logNonFatalError(e)
            }
        }, 120L)
    }

    /** True if the clicked node, or anything under it, is one of Curbox's accessibility services. */
    private fun clickHitsOurService(source: AccessibilityNodeInfo?): Boolean {
        source ?: return false
        try {
            return SERVICE_LABELS.any { label ->
                val matches = source.findAccessibilityNodeInfosByText(label)
                val found = !matches.isNullOrEmpty()
                matches?.forEach { NodeFinder.recycle(it) }
                found
            }
        } finally {
            NodeFinder.recycle(source)
        }
    }
    /**
     * The title Settings shows for the accessibility shortcut. The format string lives in the
     * Settings app, so read it from there to match the device language and Android version.
     */
    private fun buildShortcutTitle(): String {
        val serviceLabel = accessibilityServiceLabel()
        val settingsResources = try {
            service.packageManager.getResourcesForApplication(SETTINGS_PACKAGE)
        } catch (_: Exception) {
            null
        }
        val titleId = settingsResources?.getIdentifier(
            ACCESSIBILITY_SHORTCUT_TITLE,
            "string",
            SETTINGS_PACKAGE
        ) ?: 0
        if (settingsResources != null && titleId != 0) {
            try {
                return settingsResources.getString(titleId, serviceLabel)
            } catch (_: Exception) {
            }
        }
        // Fallback for a Settings build that does not expose the string.
        return "$serviceLabel shortcut"
    }

    /** The label Settings lists our accessibility service under. */
    private fun accessibilityServiceLabel(): String {
        return try {
            val component = ComponentName(service, AppBlockerService::class.java)
            service.packageManager.getServiceInfo(component, 0)
                .loadLabel(service.packageManager)
                .toString()
        } catch (_: Exception) {
            // The label declared on AppBlockerService in the manifest.
            "Curbox App Blocker"
        }
    }

    private fun traverseNodesForKeywords(node: AccessibilityNodeInfo?) {
        if (node == null) {
            return
        }

        if (node.getClassName() != null && node.getClassName() == "android.widget.TextView") {
            val nodeText = node.text.toString() + node.contentDescription.toString()
            val textContent = nodeText.toString().lowercase(Locale.getDefault())
            if(textContent.contains("curbox")){
                foundCount++
            }
        }

        for (i in 0..<node.getChildCount()) {
            val childNode = node.getChild(i)
            traverseNodesForKeywords(childNode)
        }
    }

    private fun finishUnlock() {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                service.dataStoreManager.updateAntiUninstallConfig {
                    it.copy(isEnabled = false, unlockRequestedAtMs = 0L)
                }
                ServiceProtectionManager.removeDeviceAdmin(service)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                CrashLogger(service).logNonFatalError(e)
            }
        }
    }
}
