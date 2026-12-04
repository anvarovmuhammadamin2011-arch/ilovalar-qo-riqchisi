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
        // Other App info buttons that would stop or reset Curbox.
        private val DANGER_WORDS = listOf(
            "force stop", "disable", "clear data", "clear storage",
            "останов", "отключ", "очистить",
            "to'xtat", "toʻxtat", "to‘xtat", "faolsiz", "tozalash"
        )
        private const val STORE_SCAN_INTERVAL_MS = 400L
        // A store page that is downloading or installing an app.
        private val PROGRESS_WORDS = listOf(
            "pending", "ожидание", "kutilmoqda", "installing", "установка", "rnatilmoqda",
            "downloading", "скачивание", "загрузка", "yuklab olinmoqda", "yuklanmoqda"
        )
        // The button that stops that download.
        private val CANCEL_WORDS = listOf("Cancel", "Отмена", "Отменить", "Bekor qilish", "Bekor")
        // App stores, where an Install button is pressed.
        private val STORE_PACKAGES = setOf(
            "com.android.vending", "com.huawei.appmarket", "com.xiaomi.mipicks", "com.xiaomi.market",
            "com.sec.android.app.samsungapps", "com.heytap.market", "com.oppo.market", "com.bbk.appstore",
            "ru.vk.store", "com.transsion.phoenix", "com.uptodown"
        )
        // An Install button, in English, Russian and Uzbek.
        private val INSTALL_WORDS = listOf("Install", "Установить", "O'rnatish", "Oʻrnatish", "O‘rnatish", "O'rnatmoq", "Get")
        // Store page words that are not an app's name.
        private val NOT_APP_NAME = listOf(
            "install", "установить", "rnatish", "open", "открыть", "update", "обновить", "uninstall", "удалить",
            "contains ads", "реклама", "in-app", "покупк", "rated", "reviews", "отзыв", "downloads", "скачиван",
            "google play", "play market", "app info", "about this app", "search", "поиск",
            "cancel", "отмен", "bekor", "pending", "ожидание", "kutilmoqda", "%", "verified", "проверено"
        )
        // The confirm button of Android's uninstall question.
        private val CONFIRM_WORDS = listOf("OK", "Uninstall", "Удалить", "O'chirish", "Oʻchirish", "O‘chirish")
        // Protection starts this long after the first install, so a new phone can be set up.
        private const val ARM_DELAY_MS = 5 * 60 * 1000L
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
    // The admin link: "Ask admin" for new apps stops Install buttons.
    @Volatile private var linkConfig: neth.iecal.curbox.data.models.AdminLinkConfig? = null
    private var lastInstallScan = 0L
    private var lastInstallScreen = 0L
    private var lastScreenScan = 0L
    private var lastUninstallScan = 0L
    private var lastCodeScreen = 0L
    private var lastPermissionScan = 0L
    private var lastGrantedCheck = 0L
    @Volatile private var setupDone = false
    private var installedAt = 0L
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
                linkConfig = it.adminLinkConfig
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
                    linkConfig = settings.adminLinkConfig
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
        // Removal was allowed (right code, or the admin removed this phone): confirm Android's
        // "Uninstall MBSI?" question instead of bouncing from it.
        val eventPkg = event.packageName?.toString().orEmpty()
        if (eventPkg.endsWith("packageinstaller") && neth.iecal.curbox.utils.SelfUninstall.isPending(service)) {
            confirmOwnUninstall(event)
            return
        }
        // "Ask admin": an Install button is stopped and the admin is asked.
        if (linkConfig?.installGuarded() == true && eventPkg != service.packageName) {
            val label = installAttempt(event, eventPkg)
            if (label != null) {
                stopInstall(label)
                return
            }
        }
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
        // A phone linked to an admin is guarded against uninstalling from the moment it is linked:
        // setup never taps Uninstall, Force stop or Clear data. The permission guard, and a
        // password set on the phone itself, start only once every permission is granted and the
        // app has been installed for ARM_DELAY_MS, so setup on a new phone is never blocked.
        if (passwordProtected && (managed || isArmed())) {
            // Tapping Uninstall, Force stop or Clear data for Curbox, or the system uninstall question.
            if (isDangerClick(event, pkg) || isUninstallDialog(event, pkg)) {
                if (managed) neth.iecal.curbox.utils.AdminAlert.send(service, neth.iecal.curbox.utils.AdminAlert.UNINSTALL_BLOCKED)
                bounce()
                return
            }
            // A managed phone: a screen that turns off one of Curbox's permissions sends the user home.
            if (managed && isArmed() && isOwnPermissionScreen(event, pkg)) {
                bounce()
                return
            }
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
     * True once protection should act: overlay, notifications and battery permissions are granted
     * and Curbox was first installed at least ARM_DELAY_MS ago. Rechecked at most every few seconds.
     */
    private fun isArmed(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (lastGrantedCheck == 0L || now - lastGrantedCheck > GRANTED_CHECK_INTERVAL_MS) {
            lastGrantedCheck = now
            setupDone = neth.iecal.curbox.utils.PermissionUtils.hasOverlayPermission(service) &&
                androidx.core.app.NotificationManagerCompat.from(service).areNotificationsEnabled() &&
                ServiceProtectionManager.isIgnoringBatteryOptimizations(service)
        }
        if (!setupDone) return false
        if (installedAt == 0L) {
            installedAt = runCatching {
                service.packageManager.getPackageInfo(service.packageName, 0).firstInstallTime
            }.getOrDefault(0L)
        }
        return System.currentTimeMillis() - installedAt >= ARM_DELAY_MS
    }

    /**
     * A tap on Uninstall, Force stop, Disable or Clear data on a screen about Curbox: App info in
     * Settings, a phone maker's app manager, Play Store or the home screen's long press menu.
     * Only the tap counts, so just opening App info is allowed.
     */
    private fun isDangerClick(event: AccessibilityEvent, pkg: String): Boolean {
        if (event.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED) return false
        val watched = pkg in UNINSTALL_PACKAGES || pkg in PERMISSION_PACKAGES || pkg == SETTINGS_PACKAGE ||
            pkg == service.getDefaultLauncherPackageNameSafe()
        if (!watched) return false
        val clicked = buildString {
            event.text?.forEach { append(it).append(' ') }
            event.contentDescription?.let { append(it).append(' ') }
            val source = event.source
            if (source != null) {
                try {
                    source.text?.let { append(it).append(' ') }
                    source.contentDescription?.let { append(it) }
                } finally {
                    NodeFinder.recycle(source)
                }
            }
        }.lowercase(Locale.ROOT)
        if (clicked.isBlank()) return false
        if ((UNINSTALL_WORDS + DANGER_WORDS).none { clicked.contains(it) }) return false
        return screenShowsCurbox()
    }

    /** The system uninstall question for Curbox ("Do you want to uninstall MBSI?"). */
    private fun isUninstallDialog(event: AccessibilityEvent, pkg: String): Boolean {
        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return false
        if (!pkg.endsWith("packageinstaller")) return false
        val now = SystemClock.uptimeMillis()
        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && now - lastUninstallScan < UNINSTALL_SCAN_INTERVAL_MS) return false
        lastUninstallScan = now
        val root = service.rootInActiveWindow ?: return false
        try {
            if (!hasCurboxLabel(root)) return false
            return hasAnyText(root, UNINSTALL_WORDS)
        } finally {
            NodeFinder.recycle(root)
        }
    }

    /**
     * The app name when this event is an install attempt: a tap on Install in an app store, or
     * Android's own "Install this app?" question for a downloaded APK. MBSI's own updates pass.
     */
    private fun installAttempt(event: AccessibilityEvent, pkg: String): String? {
        val type = event.eventType
        if (pkg in STORE_PACKAGES) {
            if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                return storeDownloadStarted(pkg)
            }
            if (type != AccessibilityEvent.TYPE_VIEW_CLICKED) return null
            var clicked = buildString {
                event.text?.forEach { append(it).append(' ') }
                event.contentDescription?.let { append(it) }
            }.trim()
            val parts = mutableListOf(clicked)
            val source = event.source
            if (source != null) {
                try {
                    // Compose buttons keep their text on a child node.
                    collectTexts(source, parts, depth = 0)
                } finally {
                    NodeFinder.recycle(source)
                }
            }
            if (parts.none { part -> INSTALL_WORDS.any { part.trim().equals(it, ignoreCase = true) } }) return null
            val root = service.rootInActiveWindow ?: return ""
            try {
                if (hasCurboxLabel(root)) return null
                return guessAppName(root).orEmpty()
            } finally {
                NodeFinder.recycle(root)
            }
        }
        if (!pkg.endsWith("packageinstaller")) return null
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return null
        val now = SystemClock.uptimeMillis()
        if (now - lastInstallScan < UNINSTALL_SCAN_INTERVAL_MS) return null
        lastInstallScan = now
        val root = service.rootInActiveWindow ?: return null
        try {
            if (hasCurboxLabel(root)) return null
            // "install" also matches "Uninstall": an uninstall question is not an install.
            if (hasAnyText(root, UNINSTALL_WORDS)) return null
            val buttons = root.findAccessibilityNodeInfosByViewId("android:id/button1").orEmpty()
            val hasInstallButton = buttons.any { b -> INSTALL_WORDS.any { b.text?.toString()?.trim().equals(it, ignoreCase = true) } } ||
                INSTALL_WORDS.any { word ->
                    root.findAccessibilityNodeInfosByText(word)?.any { it.isClickable && it.text?.toString()?.trim().equals(word, ignoreCase = true) } == true
                }
            if (!hasInstallButton) return null
            for (id in listOf("$pkg:id/app_name", "android:id/alertTitle", "$pkg:id/install_confirm_question")) {
                val text = root.findAccessibilityNodeInfosByViewId(id)?.firstOrNull()?.text?.toString()?.trim()
                if (!text.isNullOrEmpty() && text.length <= 60 && !text.contains("?")) return text
            }
            return guessAppName(root).orEmpty()
        } finally {
            NodeFinder.recycle(root)
        }
    }

    private fun collectTexts(node: AccessibilityNodeInfo, out: MutableList<String>, depth: Int) {
        if (out.size > 12) return
        node.text?.toString()?.let { out.add(it) }
        node.contentDescription?.toString()?.let { out.add(it) }
        if (depth >= 3) return
        for (i in 0 until node.childCount) node.getChild(i)?.let { collectTexts(it, out, depth + 1) }
    }

    /**
     * A store page that started downloading a new app (the Install tap was not reported, as in
     * Play Store): taps its Cancel button and returns the app name. Updates of apps already on
     * the phone go on.
     */
    private fun storeDownloadStarted(pkg: String): String? {
        val now = SystemClock.uptimeMillis()
        if (now - lastInstallScan < STORE_SCAN_INTERVAL_MS) return null
        lastInstallScan = now
        val root = service.rootInActiveWindow ?: return null
        try {
            val texts = mutableListOf<String>()
            collectAllTexts(root, texts)
            val lower = texts.map { it.lowercase(Locale.ROOT) }
            val downloading = lower.any { t -> PROGRESS_WORDS.any { t.contains(it) } } ||
                lower.any { t -> t.contains("%") && (t.contains("mb") || t.contains("мб") || t.contains("kb") || t.contains("кб")) }
            if (!downloading) return null
            val cancel = CANCEL_WORDS.firstNotNullOfOrNull { word ->
                root.findAccessibilityNodeInfosByText(word)?.firstOrNull { node ->
                    val t = (node.text ?: node.contentDescription)?.toString()?.trim().orEmpty()
                    t.equals(word, ignoreCase = true)
                }
            } ?: return null
            if (hasCurboxLabel(root)) return null
            val name = guessAppName(root).orEmpty()
            if (name.isNotEmpty() && name in installedLabels()) return null
            var target: AccessibilityNodeInfo? = cancel
            while (target != null && !target.isClickable) target = target.parent
            (target ?: cancel).performAction(AccessibilityNodeInfo.ACTION_CLICK)
            return name
        } finally {
            NodeFinder.recycle(root)
        }
    }

    private fun collectAllTexts(node: AccessibilityNodeInfo, out: MutableList<String>) {
        if (out.size > 200) return
        node.text?.toString()?.let { out.add(it) }
        node.contentDescription?.toString()?.let { out.add(it) }
        for (i in 0 until node.childCount) node.getChild(i)?.let { collectAllTexts(it, out) }
    }

    private var labelsCache: Set<String> = emptySet()
    private var labelsAt = 0L

    /** Names of the apps already on the phone, refreshed at most once a minute. */
    private fun installedLabels(): Set<String> {
        val now = SystemClock.uptimeMillis()
        if (labelsCache.isEmpty() || now - labelsAt > 60_000L) {
            labelsAt = now
            val pm = service.packageManager
            labelsCache = runCatching {
                pm.getInstalledApplications(0).map { pm.getApplicationLabel(it).toString() }.toSet()
            }.getOrDefault(emptySet())
        }
        return labelsCache
    }

    /** The first short text on screen that looks like an app's name. */
    private fun guessAppName(root: AccessibilityNodeInfo): String? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var seen = 0
        while (queue.isNotEmpty() && seen < 300) {
            val node = queue.removeFirst()
            seen++
            val text = node.text?.toString()?.trim().orEmpty()
            val lower = text.lowercase(Locale.ROOT)
            if (text.length in 2..50 && !text.contains("?") && text.any { it.isLetter() } && !text.contains("★") &&
                NOT_APP_NAME.none { lower.contains(it) }
            ) return text
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return null
    }

    /** Back out of the install and tell the child the admin is asked. */
    private fun stopInstall(label: String) {
        service.pressBack()
        val now = SystemClock.uptimeMillis()
        if (now - lastInstallScreen < CODE_SCREEN_COOLDOWN_MS) return
        lastInstallScreen = now
        val intent = android.content.Intent(service, neth.iecal.curbox.ui.activity.AdminScreenActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra("mode", neth.iecal.curbox.Constants.WARNING_SCREEN_MODE_ADMIN_BLOCK)
            .putExtra("admin_kind", "install")
            .putExtra("install_label", label)
        mainHandler.postDelayed({
            try {
                service.startActivity(intent)
            } catch (e: Exception) {
                CrashLogger(service).logNonFatalError(e)
            }
        }, 120L)
    }

    /** Taps OK on Android's uninstall question, only when the question names MBSI. */
    private fun confirmOwnUninstall(event: AccessibilityEvent) {
        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return
        val now = SystemClock.uptimeMillis()
        if (now - lastUninstallScan < UNINSTALL_SCAN_INTERVAL_MS) return
        lastUninstallScan = now
        val root = service.rootInActiveWindow ?: return
        try {
            if (!hasCurboxLabel(root) || !hasAnyText(root, UNINSTALL_WORDS)) return
            val byId = root.findAccessibilityNodeInfosByViewId("android:id/button1")
            val button = byId?.firstOrNull { it.isEnabled && it.isClickable }
                ?: CONFIRM_WORDS.firstNotNullOfOrNull { word ->
                    root.findAccessibilityNodeInfosByText(word)?.firstOrNull { node ->
                        node.isClickable && node.isEnabled &&
                            node.text?.toString()?.trim()?.equals(word, ignoreCase = true) == true
                    }
                }
            if (button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                neth.iecal.curbox.utils.SelfUninstall.clear(service)
            }
        } finally {
            NodeFinder.recycle(root)
        }
    }

    private fun screenShowsCurbox(): Boolean {
        val root = service.rootInActiveWindow ?: return false
        try {
            return hasCurboxLabel(root)
        } finally {
            NodeFinder.recycle(root)
        }
    }

    private fun hasCurboxLabel(root: AccessibilityNodeInfo): Boolean =
        hasAnyText(root, listOf(service.getString(R.string.app_name), "MBSI").distinct())

    private fun hasAnyText(root: AccessibilityNodeInfo, words: List<String>): Boolean {
        for (word in words) {
            val hits = root.findAccessibilityNodeInfosByText(word)
            val found = !hits.isNullOrEmpty()
            hits?.forEach { NodeFinder.recycle(it) }
            if (found) return true
        }
        return false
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
            // App info (it has an Uninstall button) may be opened; its dangerous buttons are guarded by taps.
            if (hasAnyText(root, UNINSTALL_WORDS)) return false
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
        val intent = android.content.Intent(service, neth.iecal.curbox.ui.activity.AdminScreenActivity::class.java)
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
