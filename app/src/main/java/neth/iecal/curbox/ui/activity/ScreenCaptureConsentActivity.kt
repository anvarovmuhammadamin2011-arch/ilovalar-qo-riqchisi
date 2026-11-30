package neth.iecal.curbox.ui.activity

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import neth.iecal.curbox.services.ScreenCaptureService

/**
 * No-UI activity that asks the system for screen-capture consent (required once per
 * session on Android 12+), then hands the result to [ScreenCaptureService]. Launched by
 * AdminLinkBlocker when the admin turns live view on.
 */
class ScreenCaptureConsentActivity : AppCompatActivity() {

    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svc = Intent(this, ScreenCaptureService::class.java)
                .putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                .putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, result.data)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc) else startService(svc)
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        runCatching { launcher.launch(mpm.createScreenCaptureIntent()) }.onFailure { finish() }
    }
}
