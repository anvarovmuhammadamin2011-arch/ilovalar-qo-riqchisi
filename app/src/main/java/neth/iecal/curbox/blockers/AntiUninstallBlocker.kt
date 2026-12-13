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
            "force stop", "disable", "clear data", "clear storage", "turn off", "выключ",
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
        // Factory reset, on its menu entry and its own screen, in English, Russian and Uzbek.
        private val RESET_WORDS = listOf(
            "factory data reset", "factory reset", "erase all data", "reset to factory",
            "сброс данных", "заводск", "сброс до", "стереть все данные", "удалить все данные",
            "zavod", "barcha ma'lumotlarni", "barcha maʼlumotlarni", "barcha ma’lumotlarni"
        )
        private const val PERMISSION_SCAN_INTERVAL_MS = 300L
        private const val FRONT_OTHER = 0
        private const val FRONT_PERMISSIONS = 1
        private const val FRONT_RESET = 2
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
    private var lastResetScan = 0L
    private lateinit var service: AppBlockerService
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var settingsJob: kotlinx.coroutines.Job? = null
    private var receiverRegistered = false

    // Resolving these needs binder calls, so build the label once per blocker instance.
    private val shortcutTitle by lazy { buildShortcutTitle() }
    // The name Settings lists the accessibility service under ("MBSI himoyasi").
    private val serviceLabel by lazy { accessibilityServiceLabel() }

    private var foundCount = 0
    fun setupBlocker(service: BaseBlockingService) {
        if (service !is AppBlockerService) return
        this.service = service
        settingsJob?.cancel()
        settingsJob = scope.launch {
            service.dataStoreManager.settings.collectLatest {
                config = it.antiUninstallConfig2
                // On any admin-linked device protection is on from the first moment this service
                // runs: removing MBSI or turning a permission off always needs the six digit
                // code, even before the optional permissions were granted. This blocker only
                // runs while accessibility is already ON, so first-time enabling during setup
                // (and Android's device admin activation screen) is never stopped.
                adminCodeRequired = it.adminLinkConfig.isLinked()
                linkConfig = it.adminLinkConfig
                if (adminCodeRequired) neth.iecal.curbox.utils.ProtectionLock.lock(service)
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
        // setup never taps Uninstall, Force stop or Clear data. Its App info and permission
        // screens are closed too (isArmed); a password set on the phone itself starts once every
        // permission is granted. Setup only needs Android's activation screens, never these.
        if (passwordProtected && (managed || isArmed())) {
            // Tapping Uninstall, Force stop or Clear data for Curbox, or the system uninstall question.
            if (isDangerClick(event, pkg) || isUninstallDialog(event, pkg)) {
                if (managed) neth.iecal.curbox.utils.AdminAlert.send(service, neth.iecal.curbox.utils.AdminAlert.UNINSTALL_BLOCKED)
                bounce()
                return
            }
            // A managed phone: MBSI's App info and permission screens are closed, until the
            // admin's code opens Settings for a while.
            if (managed && isArmed() && !neth.iecal.curbox.utils.ProtectionLock.isWindowOpen(service) &&
                (clickOpensCurbox(event, pkg) || isOwnPermissionScreen(event, pkg))
            ) {
                neth.iecal.curbox.utils.AdminAlert.send(service, neth.iecal.curbox.utils.AdminAlert.PERMISSIONS_BLOCKED)
                bounce(forSettings = true)
                return
            }
        }
        // A factory reset would wipe MBSI with the rest of the phone: closed on a linked phone.
        if (managed && isResetScreen(event, pkg) && !neth.iecal.curbox.utils.ProtectionLock.isWindowOpen(service)) {
            neth.iecal.curbox.utils.AdminAlert.send(service, neth.iecal.curbox.utils.AdminAlert.RESET_BLOCKED)
            bounce(forSettings = true)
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

        val root = foreignRoot() ?: return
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
            // On a linked phone, a list that shows MBSI's service ("MBSI himoyasi", with its On
            // switch) is closed too, not only a tap on it.
            if (managed && isArmed() && hasAnyText(root, listOf(serviceLabel))) {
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

    /**
     * Sends the user home and asks for the admin's code. [forSettings]: the right code opens
     * Settings for a while (ProtectionLock), instead of releasing MBSI for removal.
     */
    private fun bounce(forSettings: Boolean = false) {
        service.pressBack()
        service.pressHome()
        val needsCode = config.adminManaged || adminCodeRequired ||
            (config.isEnabled && config.mode == AntiUninstallMode.PASSWORD)
        if (needsCode) askForAdminCode(forSettings)
    }

    /**
     * True once protection should act. A linked phone locks the moment its service sees the link
     * (setupBlocker), before any other permission was granted. A phone with its own password
     * locks once every permission was granted. That is remembered (ProtectionLock), so turning
     * one permission off later does not lift it. Rechecked at most every few seconds until then.
     */
    private fun isArmed(): Boolean {
        if (neth.iecal.curbox.utils.ProtectionLock.isLocked(service)) return true
        if (adminCodeRequired) {
            neth.iecal.curbox.utils.ProtectionLock.lock(service)
            return true
        }
        val now = SystemClock.uptimeMillis()
        if (lastGrantedCheck != 0L && now - lastGrantedCheck < GRANTED_CHECK_INTERVAL_MS) return false
        lastGrantedCheck = now
        if (!neth.iecal.curbox.utils.ProtectionLock.allGranted(service)) return false
        neth.iecal.curbox.utils.ProtectionLock.lock(service)
        return true
    }

    /** A tap, in Settings or a permission app, on a row that opens MBSI's own page. */
    private fun clickOpensCurbox(event: AccessibilityEvent, pkg: String): Boolean {
        if (event.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED) return false
        if (pkg != SETTINGS_PACKAGE && pkg !in PERMISSION_PACKAGES) return false
        val parts = mutableListOf<String>()
        event.text?.forEach { parts.add(it.toString()) }
        event.contentDescription?.let { parts.add(it.toString()) }
        val source = event.source
        if (source != null) {
            try {
                collectTexts(source, parts, depth = 0)
            } finally {
                NodeFinder.recycle(source)
            }
        }
        val labels = listOf(service.getString(R.string.app_name), "MBSI").map { it.lowercase(Locale.ROOT) }
        return parts.any { part -> labels.any { part.lowercase(Locale.ROOT).contains(it) } }
    }

    /** The factory reset entry or screen in Settings, or a tap on it. */
    private fun isResetScreen(event: AccessibilityEvent, pkg: String): Boolean {
        if (pkg != SETTINGS_PACKAGE) return false
        val type = event.eventType
        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val clicked = buildString {
                event.text?.forEach { append(it).append(' ') }
                event.contentDescription?.let { append(it) }
            }.lowercase(Locale.ROOT)
            if (RESET_WORDS.any { clicked.contains(it) }) return true
        }
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return false
        val now = SystemClock.uptimeMillis()
        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && now - lastResetScan < PERMISSION_SCAN_INTERVAL_MS) return false
        lastResetScan = now
        recheckLater()
        return frontScreen() == FRONT_RESET
    }

    /**
     * A tap on Uninstall, Force stop, Disable or Clear data on a screen about Curbox: App info in
     * Settings, a phone maker's app manager, Play Store or the home screen's long press menu.
     * Only the tap counts, so just opening App info is allowed.
     */
    private fun isDangerClick(event: AccessibilityEvent, pkg: String): Boolean {
        if (event.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED) return false
        // System UI: "Turn off notifications" on MBSI's notification.
        val watched = pkg in UNINSTALL_PACKAGES || pkg in PERMISSION_PACKAGES || pkg == SETTINGS_PACKAGE || pkg == "com.android.systemui" ||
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
        val root = foreignRoot() ?: return false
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
            val root = foreignRoot() ?: return ""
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
        val root = foreignRoot() ?: return null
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
        val root = foreignRoot() ?: return null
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
        if (out.size > 400) return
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
        val root = foreignRoot() ?: return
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

    /**
     * The window in front, unless it is MBSI's own (its code screen names MBSI and its
     * permissions): an event from Settings can arrive after the code screen opened over it.
     */
    private fun foreignRoot(): AccessibilityNodeInfo? {
        val root = service.rootInActiveWindow ?: return null
        if (root.packageName?.toString() == service.packageName) {
            NodeFinder.recycle(root)
            return null
        }
        return root
    }

    private fun screenShowsCurbox(): Boolean {
        val root = foreignRoot() ?: return false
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
        // Screens drawn with Compose (App info on Android 14 and newer) answer that search with
        // nothing, so read their text.
        return containsAny(screenTexts(root), words)
    }

    /** Every text and description on the screen, lower case. */
    private fun screenTexts(root: AccessibilityNodeInfo): List<String> {
        val texts = mutableListOf<String>()
        collectAllTexts(root, texts)
        return texts.map { it.lowercase(Locale.ROOT) }
    }

    private fun containsAny(texts: List<String>, words: List<String>): Boolean =
        words.any { word -> val w = word.lowercase(Locale.ROOT); texts.any { it.contains(w) } }

    /**
     * Curbox's own App info or permission screens (overlay, notifications, battery, usage access,
     * force stop) in Settings or a permission app. On a linked phone they are closed from the
     * moment of linking; setup needs only Android's activation screens. The admin's code opens
     * these screens for a while, so an optional permission can still be granted with the code.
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
        recheckLater()
        return frontScreen() == FRONT_PERMISSIONS
    }

    private var recheckPending = false

    /**
     * A window event can arrive while the window in front is still the one before (the home
     * screen), so the screen is checked once more a moment later.
     */
    private fun recheckLater() {
        if (recheckPending) return
        recheckPending = true
        mainHandler.postDelayed({
            recheckPending = false
            try {
                if (!adminCodeRequired || neth.iecal.curbox.utils.ProtectionLock.isWindowOpen(service)) return@postDelayed
                when (frontScreen()) {
                    FRONT_RESET -> {
                        neth.iecal.curbox.utils.AdminAlert.send(service, neth.iecal.curbox.utils.AdminAlert.RESET_BLOCKED)
                        bounce(forSettings = true)
                    }
                    FRONT_PERMISSIONS -> if (isArmed()) {
                        neth.iecal.curbox.utils.AdminAlert.send(service, neth.iecal.curbox.utils.AdminAlert.PERMISSIONS_BLOCKED)
                        bounce(forSettings = true)
                    }
                }
            } catch (e: Exception) {
                CrashLogger(service).logNonFatalError(e)
            }
        }, 400L)
    }

    /**
     * What the window in front is: factory reset in Settings, MBSI's App info or one of its
     * permission screens in Settings or a permission app, or neither.
     */
    private fun frontScreen(): Int {
        val root = foreignRoot() ?: return FRONT_OTHER
        try {
            val pkg = root.packageName?.toString().orEmpty()
            val inPermissionApp = pkg in PERMISSION_PACKAGES
            if (pkg != SETTINGS_PACKAGE && !inPermissionApp) return FRONT_OTHER
            // Read once: the search by text finds nothing on Compose screens.
            val texts = screenTexts(root)
            if (pkg == SETTINGS_PACKAGE && containsAny(texts, RESET_WORDS)) return FRONT_RESET
            if (!containsAny(texts, listOf(service.getString(R.string.app_name), "MBSI"))) return FRONT_OTHER
            if (inPermissionApp) return FRONT_PERMISSIONS
            // App info itself is closed too: from there every permission can be turned off.
            return if (containsAny(texts, PERMISSION_WORDS + UNINSTALL_WORDS)) FRONT_PERMISSIONS else FRONT_OTHER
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

    /**
     * Opens the code screen; after the right code, Curbox can be removed like any app, or with
     * [forSettings], Settings opens for a while and Curbox stays.
     */
    private fun askForAdminCode(forSettings: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        // One tap gives several events (the tap, the screen that opens, its redraws), each sending
        // the user home. The first opens a fresh code screen; later ones only bring it back to the
        // front (keeping what is typed), so the last Home never leaves it hidden.
        val fresh = now - lastCodeScreen >= CODE_SCREEN_COOLDOWN_MS
        if (fresh) lastCodeScreen = now
        val flags = if (fresh) android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK
            else android.content.Intent.FLAG_ACTIVITY_NEW_TASK
        val intent = android.content.Intent(service, neth.iecal.curbox.ui.activity.AdminScreenActivity::class.java)
            .addFlags(flags)
            .putExtra("mode", neth.iecal.curbox.Constants.WARNING_SCREEN_MODE_ADMIN_BLOCK)
            .putExtra("admin_kind", "uninstall")
            .putExtra("code_for_settings", forSettings)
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
            return listOf(serviceLabel).any { label ->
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
