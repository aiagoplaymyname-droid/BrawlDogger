package com.example.brawldodge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager

/**
 * Owns the MediaProjection/ImageReader lifecycle.
 *
 * The UI heartbeat runs on the main thread, independently of the image callback.
 * If ImageReader stops delivering frames, the overlay reports that fact instead
 * of leaving an old frame number on screen.
 */
class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    @Volatile private var captureActive = false
    @Volatile private var frameCount = 0L
    @Volatile private var lastFrameAt = 0L
    @Volatile private var lastFrameError = "нет"
    private var lastNotice = 0L
    private var lastDiagnosticSent = 0L
    private val mainHandler = Handler(android.os.Looper.getMainLooper())
    private val detector = ProjectileMotionDetector()

    private val watchdog = object : Runnable {
        override fun run() {
            if (!captureActive) return
            val now = SystemClock.elapsedRealtime()
            val age = if (lastFrameAt == 0L) Long.MAX_VALUE else now - lastFrameAt
            if (age > FRAME_TIMEOUT_MS) {
                val message = if (lastFrameAt == 0L) {
                    "ЗАХВАТ: нет первого кадра"
                } else {
                    "ЗАХВАТ ЗАСТЫЛ • кадров:$frameCount • пауза:${age}мс • ${lastFrameError}"
                }
                DodgeAccessibilityService.instance?.updateVisionStatus(message)
                Log.e(TAG, message)
            }
            mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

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

        frameCount = 0L
        lastFrameAt = 0L
        lastFrameError = "нет"
        lastDiagnosticSent = 0L
        detector.reset()

        val thread = HandlerThread("BrawlDodgeVision").apply { start() }
        workerThread = thread
        val handler = Handler(thread.looper)
        workerHandler = handler
        val reader = ImageReader.newInstance(width, height, android.graphics.PixelFormat.RGBA_8888, 3)
        imageReader = reader

        newProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.w(TAG, "MediaProjection stopped by system")
                mainHandler.post {
                    stopCapture()
                    stopForeground(true)
                    stopSelf()
                }
            }
        }, handler)

        reader.setOnImageAvailableListener({ source ->
            handleImageAvailable(source)
        }, handler)

        virtualDisplay = newProjection.createVirtualDisplay(
            "BrawlDodgeScreenCapture",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )

        captureActive = true
        mainHandler.removeCallbacks(watchdog)
        mainHandler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
        updateNotification("Захват экрана запущен • ждём первый кадр")
        Log.i(TAG, "Capture started: ${width}x${height}, density=$density")
    }

    /**
     * Never allow an exception in acquisition, analysis, UI notification, or
     * image cleanup to silently kill the ImageReader callback thread.
     */
    private fun handleImageAvailable(source: ImageReader) {
        var image: Image? = null
        try {
            image = source.acquireLatestImage()
            if (image == null) return

            val currentFrame = ++frameCount
            lastFrameAt = SystemClock.elapsedRealtime()
            lastFrameError = "нет"

            var threat: ProjectileMotionDetector.Threat? = null
            var analysisError: String? = null
            try {
                threat = detector.analyze(image, currentFrame)
            } catch (e: Exception) {
                analysisError = "${e.javaClass.simpleName}: ${e.message ?: "без сообщения"}"
                lastFrameError = analysisError
                Log.e(TAG, "Analysis failed at frame #$currentFrame", e)
            }

            val now = SystemClock.elapsedRealtime()
            if (now - lastDiagnosticSent >= DIAGNOSTIC_INTERVAL_MS) {
                lastDiagnosticSent = now
                val status = if (analysisError != null) {
                    "АНАЛИЗ ОШИБКА • кадр:$currentFrame • $analysisError"
                } else {
                    "захват:OK • кадр:$currentFrame • ${detector.diagnosticStatus}"
                }
                mainHandler.post {
                    DodgeAccessibilityService.instance?.updateVisionStatus(status)
                }
            }

            if (threat != null) {
                mainHandler.post {
                    DodgeAccessibilityService.instance?.onProjectileThreat(threat!!)
                }
            }

            if (now - lastNotice > NOTIFICATION_INTERVAL_MS) {
                lastNotice = now
                mainHandler.post {
                    try {
                        updateNotification("Захват активен • кадров: $frameCount")
                    } catch (e: Exception) {
                        Log.w(TAG, "Notification update failed", e)
                    }
                }
            }
        } catch (e: Exception) {
            lastFrameError = "${e.javaClass.simpleName}: ${e.message ?: "callback error"}"
            Log.e(TAG, "ImageReader callback failed", e)
            mainHandler.post {
                DodgeAccessibilityService.instance?.updateVisionStatus(
                    "ОШИБКА ЗАХВАТА • кадр:$frameCount • $lastFrameError"
                )
            }
        } finally {
            try {
                image?.close()
            } catch (e: Exception) {
                lastFrameError = "close: ${e.javaClass.simpleName}"
                Log.e(TAG, "Image close failed", e)
            }
        }
    }

    private fun stopCapture() {
        captureActive = false
        mainHandler.removeCallbacks(watchdog)
        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Exception) {}
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        detector.reset()
        try { workerThread?.quitSafely() } catch (_: Exception) {}
        workerThread = null
        workerHandler = null
        Log.i(TAG, "Capture stopped")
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
        private const val TAG = "BrawlDodge"
        private const val CHANNEL_ID = "brawldodge_capture"
        private const val NOTIFICATION_ID = 7312
        private const val FRAME_TIMEOUT_MS = 1500L
        private const val WATCHDOG_INTERVAL_MS = 500L
        private const val DIAGNOSTIC_INTERVAL_MS = 500L
        private const val NOTIFICATION_INTERVAL_MS = 5000L
    }
}
