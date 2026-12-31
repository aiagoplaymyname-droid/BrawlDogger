package com.example.brawldodge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import kotlin.math.sqrt
import kotlin.math.max
import kotlin.math.min

class DodgeAccessibilityService : AccessibilityService() {
    private var windowManager: WindowManager? = null
    private var overlayButton: Button? = null
    @Volatile private var dodgeEnabled = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastDodgeAt = 0L
    @Volatile private var lastGestureAt = 0L
    @Volatile private var visionStatus = "анализ: ожидание"
    @Volatile private var gestureStatus = "жестов нет"

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    fun showOverlay() {
        if (overlayButton != null) return
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as WindowManager).also {
            windowManager = it
        }
        val button = Button(this).apply {
            text = "DODGE OFF"
            textSize = 10f
            isAllCaps = false
            // Keep all three diagnostic lines visible on Android's single-line Button styles.
            minLines = 3
            maxLines = 3
            gravity = Gravity.CENTER
            setPadding(12, 8, 12, 8)
            setOnClickListener {
                dodgeEnabled = !dodgeEnabled
                refreshOverlayText()
            }
        }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 120
        }

        button.setOnTouchListener(object : View.OnTouchListener {
            private var startX = 0
            private var startY = 0
            private var touchX = 0f
            private var touchY = 0f
            private var moved = false

            override fun onTouch(view: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = params.x
                        startY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        moved = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (kotlin.math.abs(dx) > 8 || kotlin.math.abs(dy) > 8) moved = true
                        params.x = startX + dx
                        params.y = startY + dy
                        try { wm.updateViewLayout(view, params) } catch (_: Exception) {}
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) view.performClick()
                        return true
                    }
                }
                return false
            }
        })
        try {
            wm.addView(button, params)
            overlayButton = button
            refreshOverlayText()
        } catch (_: Exception) {
            overlayButton = null
        }
    }

    fun hideOverlay() {
        val button = overlayButton ?: return
        try { windowManager?.removeView(button) } catch (_: Exception) {}
        overlayButton = null
        dodgeEnabled = false
    }

    fun updateVisionStatus(status: String) {
        visionStatus = status
        mainHandler.post {
            if (SystemClock.uptimeMillis() - lastGestureAt > 1200L &&
                (gestureStatus == "жест: выполнен" || gestureStatus == "жест: принят системой")) {
                gestureStatus = "жест: нет нового"
            }
            refreshOverlayText()
        }
    }

    private fun refreshOverlayText() {
        overlayButton?.text = (if (dodgeEnabled) "DODGE ON" else "DODGE OFF") +
            "\n" + visionStatus + "\n" + gestureStatus
    }

    private fun setGestureStatus(status: String) {
        lastGestureAt = SystemClock.uptimeMillis()
        gestureStatus = status
        refreshOverlayText()
    }

    fun onProjectileThreat(threat: ProjectileMotionDetector.Threat) {
        if (!dodgeEnabled) {
            mainHandler.post { setGestureStatus("угроза найдена • OFF") }
            return
        }
        mainHandler.post {
            if (!dodgeEnabled) {
                setGestureStatus("угроза найдена • OFF")
                return@post
            }
            val now = SystemClock.uptimeMillis()
            if (now - lastDodgeAt < 450L) return@post
            lastDodgeAt = now
            setGestureStatus("уклонение: сильный ввод")
            dispatchDodge(threat.moveX, threat.moveY)
        }
    }

    private fun dispatchDodge(moveX: Float, moveY: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            setGestureStatus("жест: Android < 7")
            return
        }
        val length = sqrt(moveX * moveX + moveY * moveY)
        if (length < 0.01f) {
            setGestureStatus("жест: неверное направление")
            return
        }

        val metrics = resources.displayMetrics
        val width = metrics.widthPixels.toFloat()
        val height = metrics.heightPixels.toFloat()

        // Brawl Stars' default lower-left virtual joystick; custom layouts need calibration.
        // Calibrated to the visible lower-left joystick in the supplied tablet recording.
        val startX = width * 0.14f
        val startY = height * 0.89f
        val drag = min(width, height) * 0.22f
        val dx = (moveX / length) * drag
        val dy = (moveY / length) * drag
        val endX = (startX + dx).coerceIn(width * 0.025f, width * 0.34f)
        val endY = (startY + dy).coerceIn(height * 0.58f, height * 0.96f)

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 260))
            .build()
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                setGestureStatus("ввод завершён • движение не проверено")
                Log.i("BrawlDodge", "Gesture completed")
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                setGestureStatus("жест: отменён")
                Log.w("BrawlDodge", "Gesture cancelled")
            }
        }, mainHandler)
        if (accepted) {
            setGestureStatus("жест: принят системой")
            Log.i("BrawlDodge", "Gesture accepted by AccessibilityService")
        } else {
            setGestureStatus("жест: отклонён системой")
            Log.e("BrawlDodge", "Gesture rejected by AccessibilityService")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        dodgeEnabled = false
        overlayButton?.text = "DODGE OFF"
    }

    override fun onDestroy() {
        hideOverlay()
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile var instance: DodgeAccessibilityService? = null
    }
}
