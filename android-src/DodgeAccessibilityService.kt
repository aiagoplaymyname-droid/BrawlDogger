package com.example.brawldodge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
            textSize = 12f
            isAllCaps = false
            setOnClickListener {
                dodgeEnabled = !dodgeEnabled
                text = if (dodgeEnabled) "DODGE ON" else "DODGE OFF"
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

    fun onProjectileThreat(threat: ProjectileMotionDetector.Threat) {
        if (!dodgeEnabled) return
        mainHandler.post {
            if (!dodgeEnabled || !isBrawlStarsForeground()) return@post
            val now = SystemClock.uptimeMillis()
            if (now - lastDodgeAt < 1100L) return@post
            lastDodgeAt = now
            dispatchDodge(threat.moveX, threat.moveY)
        }
    }

    private fun isBrawlStarsForeground(): Boolean {
        val root = rootInActiveWindow ?: return false
        val packageName = root.packageName?.toString()
        root.recycle()
        return packageName == GAME_PACKAGE
    }

    private fun dispatchDodge(moveX: Float, moveY: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val length = sqrt(moveX * moveX + moveY * moveY)
        if (length < 0.01f) return

        val metrics = resources.displayMetrics
        val width = metrics.widthPixels.toFloat()
        val height = metrics.heightPixels.toFloat()

        // Brawl Stars' default lower-left virtual joystick; custom layouts need calibration.
        val startX = width * 0.16f
        val startY = height * 0.79f
        val drag = min(width, height) * 0.13f
        val dx = (moveX / length) * drag
        val dy = (moveY / length) * drag
        val endX = (startX + dx).coerceIn(width * 0.025f, width * 0.34f)
        val endY = (startY + dy).coerceIn(height * 0.58f, height * 0.96f)

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 190))
            .build()
        dispatchGesture(gesture, null, null)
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
        private const val GAME_PACKAGE = "com.supercell.brawlstars"
        @Volatile var instance: DodgeAccessibilityService? = null
    }
}
