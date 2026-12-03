package neth.iecal.curbox.services

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import neth.iecal.curbox.R
import neth.iecal.curbox.utils.AdminLinkClient
import neth.iecal.curbox.utils.DataStoreManager
import java.io.ByteArrayOutputStream

/**
 * Screen view for the admin. Android asks the user once ("Start recording?") after setup or a
 * restart; the session then stays ready in the background, so the admin's Live view does not
 * ask again. Frames (~1 per 1.5s) are captured and uploaded only while the admin has Live view
 * on ([streaming]). A foreground service with a visible, ongoing notification the whole time,
 * so the user always knows the screen can be viewed.
 */
class ScreenCaptureService : Service() {

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var captureJob: Job? = null
    private var width = 0
    private var height = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startInForeground()
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (intent == null) null else {
            if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection == null) startCapture(resultCode, data)
        return START_STICKY
    }

    private fun startInForeground() {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, buildNotification())
        }
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(resultCode, data)
        if (mp == null) {
            stopSelf()
            return
        }
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, null)
        projection = mp

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        val dpi = metrics.densityDpi
        val longest = maxOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
        val scale = minOf(1f, TARGET_MAX_DIM.toFloat() / longest)
        width = ((metrics.widthPixels * scale).toInt().coerceAtLeast(2) / 2) * 2
        height = ((metrics.heightPixels * scale).toInt().coerceAtLeast(2) / 2) * 2

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        // One virtual display per session (Android 14 allows no second one); without a surface
        // while nobody watches, so nothing is drawn for it.
        virtualDisplay = mp.createVirtualDisplay(
            "mbsi-capture", width, height, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            if (streaming) imageReader!!.surface else null, null, null
        )
        active = true
        loop()
    }

    private fun loop() {
        captureJob?.cancel()
        captureJob = scope.launch {
            val store = DataStoreManager(applicationContext)
            var attached = streaming
            var shownStreaming: Boolean? = null
            while (isActive) {
                delay(INTERVAL_MS)
                val on = streaming
                if (on != attached) {
                    runCatching { virtualDisplay?.surface = if (on) imageReader?.surface else null }
                    attached = on
                }
                if (on != shownStreaming) {
                    shownStreaming = on
                    runCatching {
                        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, buildNotification())
                    }
                }
                if (!on) continue
                val config = store.settings.first().adminLinkConfig
                if (!config.isLinked() || config.deviceToken.isEmpty()) continue
                val jpeg = captureJpeg() ?: continue
                runCatching {
                    AdminLinkClient.postBytes(
                        config.serverUrl, "/api/device/screen-frame", jpeg, "image/jpeg", config.deviceToken
                    )
                }
            }
        }
    }

    private fun captureJpeg(): ByteArray? {
        val reader = imageReader ?: return null
        val image = reader.acquireLatestImage() ?: return null
        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width
            val bmpWidth = width + rowPadding / pixelStride
            val bmp = Bitmap.createBitmap(bmpWidth, height, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(buffer)
            val cropped = if (bmpWidth != width) Bitmap.createBitmap(bmp, 0, 0, width, height) else bmp
            val out = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            if (cropped !== bmp) cropped.recycle()
            bmp.recycle()
            out.toByteArray()
        } catch (e: Exception) {
            null
        } finally {
            image.close()
        }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.live_view_notif_channel), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val watching = streaming
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(if (watching) R.string.live_view_notif_title else R.string.live_view_notif_ready_title))
            .setContentText(getString(if (watching) R.string.live_view_notif_text else R.string.live_view_notif_ready_text))
            .setSmallIcon(R.drawable.ic_admin_shield)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        active = false
        captureJob?.cancel()
        scope.cancel()
        virtualDisplay?.release()
        imageReader?.close()
        projection?.stop()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "neth.iecal.curbox.STOP_SCREEN_CAPTURE"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        private const val NOTIF_ID = 1055
        private const val CHANNEL_ID = "mbsi_screen_capture"
        private const val TARGET_MAX_DIM = 720
        private const val JPEG_QUALITY = 45
        private const val INTERVAL_MS = 1500L

        /** The admin has Live view on: capture and upload frames. Off: the session only waits. */
        @Volatile
        var streaming = false

        /** True while a capture session is running, so the gate does not re-ask for consent. */
        @Volatile
        var active = false
            private set

        fun stop(context: Context) {
            runCatching {
                context.startService(Intent(context, ScreenCaptureService::class.java).setAction(ACTION_STOP))
            }
        }
    }
}
