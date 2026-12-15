package neth.iecal.curbox.ui.activity

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import neth.iecal.curbox.BuildConfig
import neth.iecal.curbox.R
import neth.iecal.curbox.blockers.AdminLinkBlocker
import neth.iecal.curbox.data.models.AdminLinkConfig
import neth.iecal.curbox.databinding.ActivityProtectionBinding
import neth.iecal.curbox.databinding.DialogReleaseCodeBinding
import neth.iecal.curbox.services.AppBlockerService
import neth.iecal.curbox.ui.components.AppRowView
import neth.iecal.curbox.ui.components.FixedBrandColors
import neth.iecal.curbox.ui.components.StatusPill
import neth.iecal.curbox.ui.components.withAlpha
import neth.iecal.curbox.utils.AdminLinkClient
import neth.iecal.curbox.utils.AntiUninstallManager
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.DeviceOwnerHelper
import neth.iecal.curbox.utils.PermissionUtils
import neth.iecal.curbox.utils.ServiceProtectionManager
import org.json.JSONObject

/**
 * One place that shows what Curbox needs, what actually works right now, the protection
 * mode Android reports, and the six digit release. Every status here is read from
 * Android or from the admin's computer; nothing is assumed.
 */
class ProtectionActivity : AppCompatActivity(), FixedBrandColors {

    companion object {
        private const val EXTRA_SETUP = "setup"

        /** The last step of the first sign in: permissions, then Home. */
        fun setupIntent(context: android.content.Context): Intent =
            Intent(context, ProtectionActivity::class.java).putExtra(EXTRA_SETUP, true)
    }

    private val setupMode by lazy { intent.getBooleanExtra(EXTRA_SETUP, false) }

    private enum class State { FULL, STANDARD, PARTIAL, OFF, OFFLINE }

    private class Item(
        @DrawableRes val icon: Int,
        val title: String,
        val summary: String,
        val explanation: String,
        val ready: Boolean,
        val required: Boolean,
        val checking: Boolean = false,
        /** The admin computer row: offline is its own state, not a missing permission. */
        val isAdminLink: Boolean = false,
        @StringRes val fixLabel: Int = R.string.protection_open_settings,
        val fix: (() -> Unit)? = null
    )

    private lateinit var binding: ActivityProtectionBinding
    private lateinit var dataStore: DataStoreManager
    private var config = AdminLinkConfig()
    private var configLoaded = false
    /** Null while the admin's computer is being asked, then whether it answered. */
    private var reachable: Boolean? = null
    private var checkJob: Job? = null

    private var antiUninstall = neth.iecal.curbox.data.models.AntiUninstallConfig()

    /** Android's own "activate device admin" screen; Curbox cannot turn it on by itself. */
    private val deviceAdminRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val verifier = config.releaseVerifier.ifEmpty { LoginActivity.loginHash(this) }
        if (AntiUninstallManager.isAdminActive(this) && verifier.isNotEmpty()) {
            lifecycleScope.launch {
                // Stricter than before, so it applies right away.
                dataStore.updateAntiUninstallConfig {
                    it.copy(
                        isEnabled = true, mode = neth.iecal.curbox.data.models.AntiUninstallMode.PASSWORD,
                        passwordHash = verifier, adminManaged = true, unlockRequestedAtMs = 0L
                    )
                }
            }
        }
        render()
        continueGrantAll()
    }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            render()
            continueGrantAll()
        }

    /**
     * "Permission to manage": one tap that walks through every Android screen Curbox
     * needs, one after another. Android allows no single dialog for all of them.
     */
    private enum class GrantStep { NOTIFICATIONS, SERVICE, OVERLAY, NOTIFICATION_ACCESS, BATTERY, UNINSTALL }
    // Managed setup asks for only two Android screens: uninstall protection first (Android then
    // refuses to remove MBSI at once, before anything else was granted), then the accessibility
    // service, which does all the blocking. Overlay, notification access, battery and
    // notifications stay optional rows below.
    private val grantFlow = listOf(GrantStep.UNINSTALL, GrantStep.SERVICE)
    private var grantRunning = false
    private val grantTried = mutableSetOf<GrantStep>()
    private var waitingForSettings = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityProtectionBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.protectionRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            // In setup the Continue button sits at the bottom, so it keeps clear of the gesture bar.
            v.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = if (setupMode) bars.bottom else 0)
            binding.scroll.updatePadding(bottom = if (setupMode) 0 else bars.bottom)
            insets
        }
        dataStore = DataStoreManager(this)

        binding.toolbar.setNavigationOnClickListener { finish() }
        if (setupMode) {
            binding.toolbar.navigationIcon = null
            binding.toolbar.setTitle(R.string.protection_setup_title)
            binding.btnContinue.visibility = View.VISIBLE
            binding.btnContinue.setOnClickListener { finishSetup() }
        }
        binding.btnCheck.setOnClickListener { checkAdmin() }
        binding.btnGrantAll.setOnClickListener { startGrantAll() }
        if (neth.iecal.curbox.utils.DemoMode.isOn() && savedInstanceState == null) {
            Toast.makeText(this, R.string.protection_demo_notice, Toast.LENGTH_LONG).show()
        }
        binding.btnModeHelp.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.protection_mode_full_title)
                .setMessage(getString(R.string.protection_mode_help_body, DeviceOwnerHelper.provisioningCommand(this)))
                .setPositiveButton(R.string.protection_close, null)
                .show()
        }
        binding.btnRelease.setOnClickListener { showReleaseDialog() }
        binding.btnUninstall.setOnClickListener { deviceAdminRequest.launch(deviceAdminIntent()) }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                dataStore.settings.map { it.adminLinkConfig to it.antiUninstallConfig2 }.distinctUntilChanged().collect { (link, anti) ->
                    val firstLoad = !configLoaded
                    config = link
                    antiUninstall = anti
                    configLoaded = true
                    if (firstLoad) checkAdmin() else render()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Coming back from Android settings: show what changed there.
        if (configLoaded) render()
        if (waitingForSettings) {
            waitingForSettings = false
            continueGrantAll()
        }
    }

    private fun uninstallStepNeeded(): Boolean =
        BuildConfig.SUPPORTS_ANTI_UNINSTALL && config.isLinked() && config.releaseVerifier.isNotEmpty() &&
            !(AntiUninstallManager.isAdminActive(this) && antiUninstall.isEnabled)

    /** Real state, or granted by the emulator demo (see DemoMode). */
    private fun isDone(step: GrantStep): Boolean =
        neth.iecal.curbox.utils.DemoMode.isGranted(this, step.name) || realDone(step)

    private fun realDone(step: GrantStep): Boolean = when (step) {
        GrantStep.NOTIFICATIONS -> NotificationManagerCompat.from(this).areNotificationsEnabled()
        GrantStep.SERVICE -> PermissionUtils.isAccessibilityServiceEnabled(this, AppBlockerService::class.java)
        GrantStep.OVERLAY -> PermissionUtils.hasOverlayPermission(this)
        GrantStep.NOTIFICATION_ACCESS -> hasNotificationAccess()
        GrantStep.BATTERY -> ServiceProtectionManager.isIgnoringBatteryOptimizations(this)
        GrantStep.UNINSTALL -> !uninstallStepNeeded()
    }

    /** The listener that hides notifications of blocked apps and during focus time. */
    private fun hasNotificationAccess(): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)

    private fun openNotificationAccess() {
        val component = android.content.ComponentName(this, neth.iecal.curbox.services.ScheduledNotificationsService::class.java)
        val detail = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component.flattenToString())
        } else {
            null
        }
        try {
            startActivity(detail ?: Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (e: android.content.ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
    }

    private fun startGrantAll() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.protection_grant_all_title)
            .setMessage(R.string.protection_grant_all_body)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.protection_grant_all_yes) { _, _ ->
                grantRunning = true
                grantTried.clear()
                continueGrantAll()
            }
            .show()
    }

    /** Opens the next Android screen of [grantFlow] that is still needed; each step once per run. */
    private fun continueGrantAll() {
        if (!grantRunning) return
        val next = grantFlow.firstOrNull { it !in grantTried && !isDone(it) }
        if (next == null) {
            grantRunning = false
            render()
            val allDone = grantFlow.all { isDone(it) }
            Toast.makeText(this, if (allDone) R.string.protection_grant_all_done else R.string.protection_grant_all_partly, Toast.LENGTH_LONG).show()
            return
        }
        grantTried += next
        if (neth.iecal.curbox.utils.DemoMode.isOn()) {
            // Emulator demo: each step turns ready in turn, without Android's screens.
            neth.iecal.curbox.utils.DemoMode.grant(this, next.name)
            render()
            binding.root.postDelayed({ continueGrantAll() }, 450L)
            return
        }
        runCatching {
            when (next) {
                GrantStep.NOTIFICATIONS -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        waitingForSettings = true
                        startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                    }
                }
                GrantStep.SERVICE -> openPastRestriction(next, ::openServiceScreen)
                GrantStep.OVERLAY -> {
                    waitingForSettings = true
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
                GrantStep.NOTIFICATION_ACCESS -> openPastRestriction(next, ::openNotificationAccess)
                GrantStep.BATTERY -> {
                    waitingForSettings = true
                    startActivity(ServiceProtectionManager.ignoreBatteryOptimizationsIntent(this))
                }
                GrantStep.UNINSTALL -> deviceAdminRequest.launch(deviceAdminIntent())
            }
        }.onFailure {
            // That screen does not exist on this phone; go on with the rest.
            waitingForSettings = false
            continueGrantAll()
        }
    }

    private fun openServiceScreen() = PermissionUtils.openAccessibilityServiceScreen(this, AppBlockerService::class.java)

    /**
     * Android 13+ refuses Accessibility and notification access to an app installed from a
     * downloaded APK until "Allow restricted settings" is tapped in App info. When that is the
     * case this explains the steps first, instead of leaving the student at Android's bare refusal.
     * [step] is the "permission to manage" step in progress, or null for a single fix button.
     */
    private fun openPastRestriction(step: GrantStep?, open: () -> Unit) {
        if (!PermissionUtils.isRestrictedSettingsBlocked(this)) {
            if (step != null) waitingForSettings = true
            open()
            return
        }
        // Either button leads away and back; the step is then tried again, so once
        // restricted settings are allowed the right screen opens by itself.
        val leave = { go: () -> Unit ->
            if (step != null) {
                grantTried -= step
                waitingForSettings = true
            }
            runCatching(go).onFailure {
                waitingForSettings = false
                if (step != null) continueGrantAll()
            }
            Unit
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.protection_restricted_title)
            .setMessage(R.string.protection_restricted_body)
            .setPositiveButton(R.string.protection_restricted_app_info) { _, _ -> leave { PermissionUtils.openAppInfo(this) } }
            .setNeutralButton(R.string.protection_restricted_try) { _, _ -> leave(open) }
            .setNegativeButton(R.string.protection_restricted_later) { _, _ -> if (step != null) continueGrantAll() }
            .setOnCancelListener { if (step != null) continueGrantAll() }
            .show()
    }

    private fun deviceAdminIntent(): Intent =
        Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
            .putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN, AntiUninstallManager.adminComponent(this))
            .putExtra(android.app.admin.DevicePolicyManager.EXTRA_ADD_EXPLANATION, getString(R.string.protection_uninstall_explain))

    // ------------------------------------------------------------ status

    private fun items(): List<Item> {
        val serviceOn = isDone(GrantStep.SERVICE)
        val openService = { openPastRestriction(null, ::openServiceScreen) }
        // The server address is never shown: the person on this phone does not need it.
        val adminSummary = when (reachable) {
            null -> getString(R.string.protection_item_admin_checking)
            true -> getString(R.string.protection_item_admin_connected)
            false -> getString(R.string.protection_item_admin_offline)
        }
        return listOf(
            Item(
                R.drawable.ic_curbox_accessibility, getString(R.string.protection_item_service),
                getString(R.string.protection_item_service_short), getString(R.string.protection_item_service_long),
                ready = serviceOn, required = true, fix = openService
            ),
            Item(
                R.drawable.ic_curbox_layers, getString(R.string.protection_item_overlay),
                getString(R.string.protection_item_overlay_short), getString(R.string.protection_item_overlay_long),
                ready = isDone(GrantStep.OVERLAY), required = false,
                fix = { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
            ),
            Item(
                R.drawable.ic_curbox_bar_chart, getString(R.string.protection_item_usage),
                getString(R.string.protection_item_usage_short), getString(R.string.protection_item_usage_long),
                ready = serviceOn, required = true, fix = openService
            ),
            Item(
                R.drawable.ic_curbox_globe, getString(R.string.protection_item_sites),
                getString(R.string.protection_item_sites_short), getString(R.string.protection_item_sites_long),
                ready = serviceOn, required = true, fix = openService
            ),
            Item(
                R.drawable.ic_curbox_apps, getString(R.string.protection_item_apps),
                getString(R.string.protection_item_apps_short), getString(R.string.protection_item_apps_long),
                ready = canSeeApps(), required = true
            ),
            Item(
                R.drawable.ic_notifications_outline, getString(R.string.protection_item_notif_access),
                getString(R.string.protection_item_notif_access_short), getString(R.string.protection_item_notif_access_long),
                ready = isDone(GrantStep.NOTIFICATION_ACCESS), required = false, fix = { openPastRestriction(null, ::openNotificationAccess) }
            ),
            Item(
                R.drawable.ic_notifications_outline, getString(R.string.protection_item_notifications),
                getString(R.string.protection_item_notifications_short), getString(R.string.protection_item_notifications_long),
                ready = isDone(GrantStep.NOTIFICATIONS), required = false,
                fix = ::askForNotifications
            ),
            Item(
                R.drawable.ic_curbox_battery, getString(R.string.protection_item_battery),
                getString(R.string.protection_item_battery_short), getString(R.string.protection_item_battery_long),
                ready = isDone(GrantStep.BATTERY), required = false,
                fix = { startActivity(ServiceProtectionManager.ignoreBatteryOptimizationsIntent(this)) }
            ),
            Item(
                R.drawable.ic_curbox_wifi, getString(R.string.protection_item_admin), adminSummary,
                getString(R.string.protection_item_admin_long),
                ready = reachable == true, required = true, checking = reachable == null, isAdminLink = true,
                fixLabel = R.string.protection_check_again, fix = ::checkAdmin
            )
        )
    }

    /** Android 11 and newer hide other apps unless Curbox may list them; it is granted at install. */
    private fun canSeeApps(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.QUERY_ALL_PACKAGES) == PackageManager.PERMISSION_GRANTED

    private fun render() {
        val items = items()
        val list = binding.listChecks
        list.removeAllViews()
        val ripple = TypedValue().also { theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true) }
        val padding = resources.getDimensionPixelSize(R.dimen.curbox_space_l)
        for (item in items) {
            val row = AppRowView(this)
            row.setPadding(padding, row.paddingTop, padding, row.paddingBottom)
            row.setBackgroundResource(ripple.resourceId)
            row.title = item.title
            row.subtitle = item.summary
            val tint = when {
                item.ready -> R.color.curbox_success
                item.checking -> R.color.curbox_primary
                item.required -> R.color.curbox_error
                else -> R.color.curbox_warning
            }
            row.setSymbol(item.icon, ContextCompat.getColor(this, tint))
            when {
                item.ready -> row.showPill(StatusPill.State.ALLOWED, getString(R.string.protection_pill_ready))
                item.checking -> row.showPill(StatusPill.State.SCHEDULED, getString(R.string.protection_pill_checking))
                item.required -> row.showPill(StatusPill.State.BLOCKED, getString(R.string.protection_pill_needed))
                else -> row.showPill(StatusPill.State.TIME_LIMITED, getString(R.string.protection_pill_optional))
            }
            row.setOnClickListener { explain(item) }
            list.addView(row)
        }

        // Required items that are missing keep this below 100 percent.
        val ready = items.count { it.ready }
        binding.tvProgress.text = getString(R.string.protection_progress, ready, items.size)
        binding.progress.max = items.size
        binding.progress.setProgressCompat(ready, true)

        val owner = DeviceOwnerHelper.isDeviceOwner(this)
        val serviceOn = items.first().ready
        val state = when {
            !serviceOn -> State.OFF
            reachable == false -> State.OFFLINE
            items.any { it.required && !it.ready && !it.isAdminLink } -> State.PARTIAL
            owner -> State.FULL
            else -> State.STANDARD
        }
        showState(state)

        binding.tvLastSync.text = if (config.lastSyncMs > 0) {
            getString(
                R.string.protection_last_sync,
                DateUtils.getRelativeTimeSpanString(config.lastSyncMs, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            )
        } else {
            getString(R.string.protection_last_sync_never)
        }

        binding.tvModeTitle.setText(if (owner) R.string.protection_mode_full_title else R.string.protection_mode_standard_title)
        binding.tvModeBody.setText(if (owner) R.string.protection_mode_full_body else R.string.protection_mode_standard_body)
        binding.releaseSection.visibility = if (config.isLinked() && !setupMode) View.VISIBLE else View.GONE
        renderUninstall()
        binding.btnGrantAll.visibility = if (grantFlow.all { isDone(it) }) View.GONE else View.VISIBLE
    }

    /** Ends the first sign in. Missing required items get one honest warning first. */
    private fun finishSetup() {
        val missing = items().filter { it.required && !it.ready && !it.isAdminLink }
        if (missing.isEmpty()) {
            completeSetup()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.protection_setup_missing_title)
            .setMessage(getString(R.string.protection_setup_missing_body, missing.joinToString(", ") { it.title }))
            .setNegativeButton(R.string.protection_setup_fix, null)
            .setPositiveButton(R.string.protection_setup_continue_anyway) { _, _ -> completeSetup() }
            .show()
    }

    private fun completeSetup() {
        lifecycleScope.launch {
            // Linked users get no starter group from the old habit quiz; the admin sets the rules.
            neth.iecal.curbox.utils.OnboardingState.complete(this@ProtectionActivity) { }
            startActivity(
                Intent(this@ProtectionActivity, UserMainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            )
            finish()
        }
    }

    /** Uninstall protection with the admin's code: only where the flavor has it and a code is set. */
    private fun renderUninstall() {
        val show = BuildConfig.SUPPORTS_ANTI_UNINSTALL && config.isLinked()
        binding.uninstallSection.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        val active = AntiUninstallManager.isAdminActive(this) && antiUninstall.isEnabled
        val (text, canTurnOn) = when {
            active && antiUninstall.adminManaged -> R.string.protection_uninstall_on to false
            active -> R.string.protection_uninstall_own to false
            config.releaseVerifier.isEmpty() -> R.string.protection_uninstall_no_code to false
            else -> R.string.protection_uninstall_off to true
        }
        binding.tvUninstallState.setText(text)
        binding.btnUninstall.visibility = if (canTurnOn) View.VISIBLE else View.GONE
    }

    private fun showState(state: State) {
        val (title, body, color) = when (state) {
            State.FULL -> Triple(R.string.protection_state_full_title, R.string.protection_state_full_body, R.color.curbox_success)
            State.STANDARD -> Triple(R.string.protection_state_standard_title, R.string.protection_state_standard_body, R.color.curbox_success)
            State.PARTIAL -> Triple(R.string.protection_state_partial_title, R.string.protection_state_partial_body, R.color.curbox_warning)
            State.OFF -> Triple(R.string.protection_state_off_title, R.string.protection_state_off_body, R.color.curbox_error)
            State.OFFLINE -> Triple(R.string.protection_state_offline_title, R.string.protection_state_offline_body, R.color.curbox_warning)
        }
        val tint = ContextCompat.getColor(this, color)
        binding.tvStatusTitle.setText(title)
        binding.tvStatusBody.setText(body)
        binding.statusIcon.imageTintList = ColorStateList.valueOf(tint)
        binding.statusIconBg.backgroundTintList = ColorStateList.valueOf(tint.withAlpha(0.14f))
        binding.progress.setIndicatorColor(tint)
    }

    private fun explain(item: Item) {
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(item.title)
            .setMessage(item.explanation)
            .setNegativeButton(R.string.protection_close, null)
        val fix = item.fix
        if (!item.ready && fix != null) {
            dialog.setPositiveButton(item.fixLabel) { _, _ -> runCatching { fix() } }
        }
        dialog.show()
    }

    private fun askForNotifications() {
        val canAsk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !PermissionUtils.isNotificationPermissionGiven(this)
        if (canAsk) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
    }

    /** Asks the admin's computer if this phone is still linked. Same request the service makes. */
    private fun checkAdmin() {
        val current = config
        checkJob?.cancel()
        if (!current.isLinked()) {
            reachable = false
            render()
            return
        }
        reachable = null
        render()
        checkJob = lifecycleScope.launch {
            val body = JSONObject().put("deviceName", current.deviceName).put("osVersion", AdminLinkClient.osVersion())
            val response = withContext(Dispatchers.IO) {
                runCatching { AdminLinkClient.post(current.serverUrl, "/api/device/sync", body, current.deviceToken) }.getOrNull()
            }
            when (response?.code) {
                200 -> {
                    reachable = true
                    val json = runCatching { JSONObject(response.body) }.getOrNull()
                    val codeSet = json?.optBoolean("releaseCodeSet") ?: false
                    val verifier = json?.optString("releaseVerifier").orEmpty()
                    val now = System.currentTimeMillis()
                    dataStore.updateAdminLinkConfig {
                        if (it.deviceToken == current.deviceToken) {
                            it.copy(
                                lastSyncMs = now,
                                releaseCodeSet = codeSet,
                                releaseVerifier = verifier.ifEmpty { it.releaseVerifier }
                            )
                        } else {
                            it
                        }
                    }
                }
                401 -> {
                    onReleased()
                    return@launch
                }
                else -> reachable = false
            }
            render()
        }
    }

    // ------------------------------------------------------------ release

    private fun showReleaseDialog() {
        val current = config
        if (!current.isLinked()) return
        val view = DialogReleaseCodeBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.protection_release_title)
            .setView(view.root)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.protection_release_confirm, null)
            .create()
        dialog.setOnShowListener {
            view.inputCode.requestFocus()
            val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            confirm.setOnClickListener {
                val code = view.inputCode.text?.toString().orEmpty()
                if (!code.matches(Regex("[0-9]{6}"))) {
                    view.layoutCode.error = getString(R.string.protection_release_need_six)
                    return@setOnClickListener
                }
                view.layoutCode.error = null
                confirm.isEnabled = false
                view.progress.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val response = withContext(Dispatchers.IO) {
                        runCatching {
                            AdminLinkClient.post(current.serverUrl, "/api/device/release", JSONObject().put("code", code), current.deviceToken)
                        }.getOrNull()
                    }
                    confirm.isEnabled = true
                    view.progress.visibility = View.INVISIBLE
                    val json = runCatching { JSONObject(response?.body.orEmpty()) }.getOrNull()
                    binding.tvReleaseState.visibility = View.GONE
                    when (response?.code) {
                        200 -> {
                            dialog.dismiss()
                            onReleased()
                        }
                        401 -> {
                            // The admin removed this phone, but that is not a release: the six
                            // digit code on the phone is still the only way out.
                            view.layoutCode.error = getString(R.string.protection_release_removed)
                        }
                        403 -> {
                            view.inputCode.text?.clear()
                            view.layoutCode.error = getString(R.string.protection_release_wrong, json?.optInt("attemptsLeft", 0) ?: 0)
                        }
                        429 -> {
                            val minutes = (((json?.optLong("retryAfter", 300L) ?: 300L) + 59) / 60).toInt()
                            view.layoutCode.error = getString(R.string.protection_release_locked, minutes)
                        }
                        409 -> view.layoutCode.error = getString(R.string.protection_release_no_code)
                        null -> {
                            // Offline: nothing is released until the admin's computer confirms the code.
                            view.layoutCode.error = getString(R.string.protection_release_pending)
                            binding.tvReleaseState.setText(R.string.protection_release_pending)
                            binding.tvReleaseState.visibility = View.VISIBLE
                        }
                        else -> view.layoutCode.error = getString(R.string.protection_release_failed)
                    }
                }
            }
        }
        dialog.show()
    }

    /** The admin's computer confirmed the release (or had already removed this phone). */
    private fun onReleased() {
        lifecycleScope.launch {
            val wasOwner = DeviceOwnerHelper.isDeviceOwner(this@ProtectionActivity)
            withContext(Dispatchers.IO) { DeviceOwnerHelper.releaseManagement(this@ProtectionActivity) }
            val token = config.deviceToken
            dataStore.updateAdminLinkConfig { if (it.deviceToken == token) AdminLinkConfig() else it }
            if (antiUninstall.adminManaged) {
                dataStore.updateAntiUninstallConfig {
                    it.copy(isEnabled = false, adminManaged = false, passwordHash = "", unlockRequestedAtMs = 0L)
                }
                withContext(Dispatchers.IO) { runCatching { AntiUninstallManager.removeProtection(this@ProtectionActivity) } }
            }
            sendBroadcast(Intent(AdminLinkBlocker.INTENT_ACTION_REFRESH_ADMIN_LINK).setPackage(packageName))

            var message = getString(R.string.protection_release_done_body)
            if (wasOwner) message += "\n\n" + getString(R.string.protection_release_done_owner)
            MaterialAlertDialogBuilder(this@ProtectionActivity)
                .setTitle(R.string.protection_release_done_title)
                .setMessage(message)
                .setCancelable(false)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    startActivity(
                        Intent(this@ProtectionActivity, AdminLinkActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    )
                    finish()
                }
                .show()
        }
    }
}
