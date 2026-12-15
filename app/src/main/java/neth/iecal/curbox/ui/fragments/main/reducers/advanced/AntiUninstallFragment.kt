package neth.iecal.curbox.ui.fragments.main.reducers.advanced

import android.app.admin.DevicePolicyManager
import android.content.Intent
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import neth.iecal.curbox.R
import neth.iecal.curbox.data.models.AntiUninstallConfig
import neth.iecal.curbox.data.models.AntiUninstallMode
import neth.iecal.curbox.ui.activity.LoginActivity
import neth.iecal.curbox.utils.AntiUninstallManager
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.DeviceOwnerHelper
import neth.iecal.curbox.utils.PermissionUtils
import neth.iecal.curbox.utils.ServiceProtectionManager
import neth.iecal.curbox.utils.ViewUtils

/**
 * Lets the user switch uninstall protection on. The app's six digit code is the only way to
 * turn it off again: there is no timer and no cooldown.
 */
class AntiUninstallFragment : Fragment() {

    companion object {
        const val FRAGMENT_ID = "anti_uninstall"
    }

    private lateinit var dataStore: DataStoreManager
    private lateinit var statusTitle: TextView
    private lateinit var statusBody: TextView
    private lateinit var groupSetup: LinearLayout
    private lateinit var groupProtected: LinearLayout
    private var latestConfig = AntiUninstallConfig()

    private val adminLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (AntiUninstallManager.isAdminActive(requireContext())) {
            enableProtection()
        } else {
            Toast.makeText(requireContext(), R.string.anti_uninstall_admin_needed, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val view = inflater.inflate(R.layout.fragment_anti_uninstall, container, false)
        dataStore = DataStoreManager(requireContext())

        statusTitle = view.findViewById(R.id.text_status_title)
        statusBody = view.findViewById(R.id.text_status_body)
        groupSetup = view.findViewById(R.id.group_setup)
        groupProtected = view.findViewById(R.id.group_protected)

        view.findViewById<MaterialButton>(R.id.btn_enable).setOnClickListener { onEnableClicked() }
        view.findViewById<MaterialButton>(R.id.btn_turn_off).setOnClickListener { onTurnOffClicked() }

        view.findViewById<MaterialButton>(R.id.btn_back).setOnClickListener {
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }
        view.findViewById<MaterialButton>(R.id.btn_help).setOnClickListener {
            ViewUtils.showHelpPopup(
                it,
                getString(R.string.anti_uninstall_help_popup),
                "https://curbox.app/docs/reducers/tamper-protection/"
            )
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                dataStore.settings.collect { settings ->
                    // Protection stays on until the six digit code is typed, even if the device
                    // admin was pulled from system settings: the app still guards itself.
                    latestConfig = settings.antiUninstallConfig2
                    render()
                }
            }
        }

        return view
    }

    private fun render() {
        val isProtected = latestConfig.isEnabled
        groupSetup.isVisible = !isProtected
        groupProtected.isVisible = isProtected
        if (!isProtected) {
            statusTitle.text = getString(R.string.anti_uninstall_status_off_title)
            statusBody.text = getString(R.string.anti_uninstall_status_off_body)
            return
        }
        statusTitle.text = getString(R.string.anti_uninstall_status_on_title)
        statusBody.text = getString(R.string.anti_uninstall_summary_password)
    }

    private fun onEnableClicked() {
        if (LoginActivity.loginHash(requireContext()).isEmpty()) {
            Toast.makeText(requireContext(), R.string.anti_uninstall_setup_again, Toast.LENGTH_LONG).show()
            return
        }
        // Once protection is on, Android's permission screens for MBSI are closed until the
        // six digit code is typed. Everything MBSI needs has to be granted before it locks.
        if (!PermissionUtils.hasAllRequiredPermissions(requireContext())) {
            Toast.makeText(requireContext(), R.string.anti_uninstall_permissions_needed, Toast.LENGTH_LONG).show()
            return
        }
        requestAdminThenEnable()
    }

    private fun requestAdminThenEnable() {
        if (AntiUninstallManager.isAdminActive(requireContext())) {
            enableProtection()
            return
        }
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, AntiUninstallManager.adminComponent(requireContext()))
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                getString(R.string.anti_uninstall_admin_explanation)
            )
        }
        adminLauncher.launch(intent)
    }

    private fun enableProtection() {
        val hash = LoginActivity.loginHash(requireContext())
        if (hash.isEmpty()) {
            Toast.makeText(requireContext(), R.string.anti_uninstall_setup_again, Toast.LENGTH_LONG).show()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            dataStore.updateAntiUninstallConfig {
                it.copy(
                    isEnabled = true,
                    mode = AntiUninstallMode.PASSWORD,
                    passwordHash = hash,
                    unlockRequestedAtMs = 0L
                )
            }
            // On a device owner phone Android itself can stop the uninstall and lock the
            // runtime permissions. On a normal phone these calls do nothing.
            withContext(Dispatchers.IO) {
                DeviceOwnerHelper.setUninstallBlocked(requireContext(), true)
                DeviceOwnerHelper.lockPermissions(requireContext())
            }
            Toast.makeText(requireContext(), R.string.anti_uninstall_turned_on, Toast.LENGTH_SHORT).show()
        }
    }

    private fun onTurnOffClicked() {
        showVerifyPasswordDialog { typed ->
            // An admin managed phone uses the admin's own code. Every other phone uses the
            // app's six digit code.
            val stored = if (latestConfig.adminManaged) latestConfig.passwordHash
            else LoginActivity.loginHash(requireContext())
            viewLifecycleOwner.lifecycleScope.launch {
                // The admin's code verifier is PBKDF2, which takes a moment.
                val ok = withContext(Dispatchers.Default) { AntiUninstallManager.verifyPassword(typed, stored) }
                if (ok) {
                    finishProtection()
                } else {
                    Toast.makeText(requireContext(), R.string.anti_uninstall_wrong_password, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun finishProtection() {
        viewLifecycleOwner.lifecycleScope.launch {
            dataStore.updateAntiUninstallConfig { it.copy(isEnabled = false, unlockRequestedAtMs = 0L, adminManaged = false) }
            try {
                ServiceProtectionManager.removeDeviceAdmin(requireContext())
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Toast.makeText(requireContext(), R.string.service_protection_admin_removal_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showVerifyPasswordDialog(onPassword: (password: String) -> Unit) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_anti_uninstall_password, null)
        val passwordField = dialogView.findViewById<TextInputEditText>(R.id.input_password)
        passwordField.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        passwordField.filters = arrayOf(InputFilter.LengthFilter(LoginActivity.PASSWORD_LENGTH))
        // Only a single field is needed to confirm an existing code.
        dialogView.findViewById<TextInputLayout>(R.id.input_layout_confirm).isVisible = false

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.anti_uninstall_enter_password_title)
            .setView(dialogView)
            .setNegativeButton(R.string.anti_uninstall_cancel, null)
            .setPositiveButton(R.string.anti_uninstall_turn_off) { _, _ ->
                onPassword(passwordField.text?.toString().orEmpty())
            }
            .show()
    }
}
