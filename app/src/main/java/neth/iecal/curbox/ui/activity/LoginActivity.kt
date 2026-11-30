package neth.iecal.curbox.ui.activity

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import neth.iecal.curbox.BuildConfig
import neth.iecal.curbox.R
import neth.iecal.curbox.databinding.ActivityLoginBinding
import neth.iecal.curbox.utils.AntiUninstallManager

/**
 * First screen shown when the app is opened from the launcher.
 *
 * The six digit code ([DEFAULT_PASSWORD] by default) is NOT an entry password in
 * the full flavor: opening the app never asks for it. It is kept only as the code
 * that lifts uninstall protection (see the anti uninstall screen, which shares
 * [loginHash]). In the full flavor the account sign in (AdminLinkActivity) is the
 * only gate, so this screen passes straight through. In offline flavors with no
 * account sign in, the code still guards the app on every open.
 */
class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        // Seed the default code once so the uninstall code always has something to check against.
        if (prefs.getString(KEY_LOGIN_HASH, "").isNullOrEmpty()) {
            prefs.edit()
                .putString(KEY_LOGIN_HASH, AntiUninstallManager.hashPassword(DEFAULT_PASSWORD))
                .apply()
        }

        // Full flavor: no entry password. The account sign in guards the app and the
        // six digit code is only for lifting uninstall protection, so skip this screen.
        if (BuildConfig.SUPPORTS_ADMIN_LINK) {
            proceed()
            return
        }

        enableEdgeToEdge()
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.loginRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }

        // The old register and name fields are gone: the code is always set.
        binding.tvSubtitle.setText(R.string.login_login_subtitle)
        binding.inputLayoutName.visibility = View.GONE
        binding.inputLayoutConfirm.visibility = View.GONE
        binding.btnSubmit.setText(R.string.login_login_button)
        asPinField(binding.inputPassword)

        binding.btnSubmit.setOnClickListener { handleLogin(prefs) }
        binding.btnChangePassword.setOnClickListener { showChangePasswordDialog(prefs) }
    }

    private fun handleLogin(prefs: SharedPreferences) {
        val code = binding.inputPassword.text?.toString().orEmpty()
        binding.inputLayoutPassword.error = null
        val storedHash = prefs.getString(KEY_LOGIN_HASH, "").orEmpty()
        if (AntiUninstallManager.verifyPassword(code, storedHash)) {
            proceed()
        } else {
            binding.inputLayoutPassword.error = getString(R.string.login_wrong_password)
        }
    }

    private fun showChangePasswordDialog(prefs: SharedPreferences) {
        val view = layoutInflater.inflate(R.layout.dialog_change_password, null)
        val currentLayout = view.findViewById<TextInputLayout>(R.id.layout_current)
        val current = view.findViewById<TextInputEditText>(R.id.input_current)
        val newLayout = view.findViewById<TextInputLayout>(R.id.layout_new)
        val newCode = view.findViewById<TextInputEditText>(R.id.input_new)
        val confirmLayout = view.findViewById<TextInputLayout>(R.id.layout_confirm)
        val confirm = view.findViewById<TextInputEditText>(R.id.input_confirm)
        asPinField(current)
        asPinField(newCode)
        asPinField(confirm)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.change_password_title)
            .setView(view)
            .setPositiveButton(R.string.change_password_save, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        // Keep the dialog open on a bad entry instead of closing on every tap.
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                currentLayout.error = null
                newLayout.error = null
                confirmLayout.error = null
                val storedHash = prefs.getString(KEY_LOGIN_HASH, "").orEmpty()
                val cur = current.text?.toString().orEmpty()
                val fresh = newCode.text?.toString().orEmpty()
                val again = confirm.text?.toString().orEmpty()
                when {
                    !AntiUninstallManager.verifyPassword(cur, storedHash) ->
                        currentLayout.error = getString(R.string.change_password_wrong_current)
                    !isValidPin(fresh) ->
                        newLayout.error = getString(R.string.login_code_length)
                    fresh != again ->
                        confirmLayout.error = getString(R.string.login_code_mismatch)
                    else -> {
                        prefs.edit()
                            .putString(KEY_LOGIN_HASH, AntiUninstallManager.hashPassword(fresh))
                            .apply()
                        Toast.makeText(this, R.string.change_password_success, Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun asPinField(field: TextInputEditText) {
        field.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        field.filters = arrayOf(InputFilter.LengthFilter(PASSWORD_LENGTH))
    }

    private fun isValidPin(code: String): Boolean =
        code.length == PASSWORD_LENGTH && code.all { it.isDigit() }

    private fun proceed() {
        // Full flavor: one login for everyone (admin or user), no role to pick first.
        val next = if (BuildConfig.SUPPORTS_ADMIN_LINK) AdminLinkActivity::class.java else FragmentActivity::class.java
        startActivity(Intent(this, next))
        finish()
    }

    companion object {
        const val PREFS = "AppPreferences"
        const val KEY_LOGIN_HASH = "appLoginHash"
        const val PASSWORD_LENGTH = 6
        private const val DEFAULT_PASSWORD = "123456"

        /**
         * The current app code hash, or the default code's hash when none is stored yet.
         * This is the single source of truth for the six digit code, shared with the anti
         * uninstall screen so the same code opens the app and lifts protection.
         */
        fun loginHash(context: Context): String {
            val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_LOGIN_HASH, "").orEmpty()
            return stored.ifEmpty { AntiUninstallManager.hashPassword(DEFAULT_PASSWORD) }
        }
    }
}
