package com.example.brawldodge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.view.WindowManager
import android.util.DisplayMetrics
import android.util.Log

class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var workerThread: HandlerThread? = null
    private var frameCount = 0L
    private var lastNotice = 0L
    private var lastDiagnosticSent = 0L
    private val detector = ProjectileMotionDetector()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCapture()
                stopForeground(true)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                startForeground(NOTIFICATION_ID, notification("Подготовка анализа экрана…"))
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                if (data == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startCapture(code, data)
            }
        }
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, resultData: Intent) {
        stopCapture()
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val newProjection = manager.getMediaProjection(resultCode, resultData)
        projection = newProjection

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        val width = metrics.widthPixels.coerceAtLeast(1)
        val height = metrics.heightPixels.coerceAtLeast(1)
        val density = metrics.densityDpi

        workerThread = HandlerThread("BrawlDodgeVision").apply { start() }
        val handler = Handler(workerThread!!.looper)
        imageReader = ImageReader.newInstance(width, height, android.graphics.PixelFormat.RGBA_8888, 3)

        newProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopCapture()
                stopForeground(true)
                stopSelf()
            }
        }, handler)

        imageReader?.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            frameCount++
            var threat: ProjectileMotionDetector.Threat? = null
            var analysisError: String? = null
            try {
                threat = detector.analyze(image, frameCount)
            } catch (e: Exception) {
                // Never hide a broken analysis loop behind an old "кадр" value.
                analysisError = "${e.javaClass.simpleName}: ${e.message ?: "без сообщения"}"
                Log.e("BrawlDodge", "Frame analysis failed at #$frameCount", e)
            } finally {
                try { image.close() } catch (e: Exception) {
                    Log.w("BrawlDodge", "Image close failed", e)
                }
            }

            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastDiagnosticSent >= 750L) {
                lastDiagnosticSent = now
                val status = if (analysisError != null) {
                    "ОШИБКА кадра:$frameCount • $analysisError"
                } else {
                    "захват:OK • кадр:$frameCount • ${detector.diagnosticStatus}"
                }
                DodgeAccessibilityService.instance?.updateVisionStatus(status)
            }
            if (threat != null) {
                DodgeAccessibilityService.instance?.onProjectileThreat(threat!!)
            }
            if (now - lastNotice > 5000L) {
                lastNotice = now
                updateNotification("Захват активен • кадров: " + frameCount)
            }
        }, handler)

        virtualDisplay = newProjection.createVirtualDisplay(
            "BrawlDodgeScreenCapture",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            handler
        )
        updateNotification("Захват и анализ экрана активны")
    }

    private fun stopCapture() {
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        detector.reset()
        try { workerThread?.quitSafely() } catch (_: Exception) {}
        workerThread = null
    }

    private fun notification(message: String): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Brawl Dodge — анализ экрана", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder.setContentTitle("Brawl Dodge")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(message: String) {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIFICATION_ID, notification(message))
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.example.brawldodge.action.START_CAPTURE"
        const val ACTION_STOP = "com.example.brawldodge.action.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "capture_result_code"
        const val EXTRA_RESULT_DATA = "capture_result_data"
        private const val CHANNEL_ID = "brawldodge_capture"
        private const val NOTIFICATION_ID = 7312
    }
}
