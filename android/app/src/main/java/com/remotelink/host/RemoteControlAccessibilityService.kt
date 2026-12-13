package com.remotelink.host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

class RemoteControlAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: RemoteControlAccessibilityService? = null
            private set

        private val _isEnabled = MutableStateFlow(false)
        val isEnabled: StateFlow<Boolean> = _isEnabled

        // Safety gate: gestures only execute when ScreenCaptureService explicitly marks a session active
        @Volatile
        var isRemoteSessionAuthorized: Boolean = false
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var windowManager: WindowManager? = null
    private var callOverlayView: LinearLayout? = null
    private var callOverlayParams: WindowManager.LayoutParams? = null
    private var timerTextView: TextView? = null
    private var hangUpButtonView: TextView? = null
    private var timerJob: Job? = null
    private var isHangUpExpanded = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isEnabled.value = true
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        serviceScope.launch {
            VoiceCallService.callState.collectLatest { state ->
                if (state == VoiceCallUiState.IDLE) {
                    removeCallOverlay()
                } else {
                    showOrUpdateCallOverlay(state)
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not logging user UI events to preserve host privacy
    }

    override fun onInterrupt() {
        // Required override
    }

    override fun onDestroy() {
        super.onDestroy()
        removeCallOverlay()
        serviceScope.cancel()
        if (instance === this) {
            instance = null
        }
        _isEnabled.value = false
        isRemoteSessionAuthorized = false
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun formatElapsed(startMs: Long): String {
        if (startMs <= 0L) return "00:00"
        val sec = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(0L)
        val mins = sec / 60L
        val rem = sec % 60L
        return String.format("%02d:%02d", mins, rem)
    }

    private fun showOrUpdateCallOverlay(state: VoiceCallUiState) {
        val wm = windowManager ?: return
        if (callOverlayView == null) {
            isHangUpExpanded = false
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            // Red Hang-Up Pill (hidden until user taps mini circle)
            val hangUpBtn = TextView(this).apply {
                text = "End Call"
                setTextColor(Color.WHITE)
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#DC2626"))
                    cornerRadius = dp(20).toFloat()
                }
                visibility = View.GONE
                setOnClickListener {
                    VoiceCallService.hangUp(applicationContext)
                }
            }
            val hangUpLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
            container.addView(hangUpBtn, hangUpLp)

            // Messenger-style Mini Circle with Count-Up Timer
            val circleSize = dp(58)
            val circleView = TextView(this).apply {
                text = if (state == VoiceCallUiState.CALLING) "Calling" else "00:00"
                setTextColor(Color.WHITE)
                textSize = 12f
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#16A34A"))
                    setStroke(dp(2), Color.WHITE)
                }
                elevation = dp(6).toFloat()
            }
            val circleLp = LinearLayout.LayoutParams(circleSize, circleSize)
            container.addView(circleView, circleLp)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(16)
                y = dp(120)
            }

            // Drag or tap mini circle to toggle Red Hang-Up button
            var downRawX = 0f
            var downRawY = 0f
            var startX = 0
            var startY = 0
            var moved = false
            circleView.setOnTouchListener { _, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = ev.rawX
                        downRawY = ev.rawY
                        startX = params.x
                        startY = params.y
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (downRawX - ev.rawX).roundToInt()
                        val dy = (ev.rawY - downRawY).roundToInt()
                        if (abs(dx) > dp(4) || abs(dy) > dp(4)) {
                            moved = true
                        }
                        if (moved) {
                            params.x = (startX + dx).coerceAtLeast(0)
                            params.y = (startY + dy).coerceAtLeast(dp(24))
                            runCatching { wm.updateViewLayout(container, params) }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            isHangUpExpanded = !isHangUpExpanded
                            hangUpBtn.visibility = if (isHangUpExpanded) View.VISIBLE else View.GONE
                        }
                        true
                    }
                    else -> false
                }
            }

            callOverlayView = container
            callOverlayParams = params
            timerTextView = circleView
            hangUpButtonView = hangUpBtn
            runCatching { wm.addView(container, params) }
        }

        timerJob?.cancel()
        timerJob = serviceScope.launch {
            while (isActive) {
                val curState = VoiceCallService.callState.value
                if (curState == VoiceCallUiState.CALLING) {
                    timerTextView?.text = "..."
                } else if (curState == VoiceCallUiState.CONNECTED) {
                    timerTextView?.text = formatElapsed(VoiceCallService.connectedAtMs.value)
                }
                delay(500L)
            }
        }
    }

    private fun removeCallOverlay() {
        timerJob?.cancel()
        timerJob = null
        val view = callOverlayView
        callOverlayView = null
        callOverlayParams = null
        timerTextView = null
        hangUpButtonView = null
        isHangUpExpanded = false
        if (view != null) {
            runCatching { windowManager?.removeViewImmediate(view) }
        }
    }

    private fun currentScreenSize(): Pair<Float, Float> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Pair(bounds.width().toFloat(), bounds.height().toFloat())
        } else {
            @Suppress("DEPRECATION")
            val metrics = DisplayMetrics().also { wm.defaultDisplay.getRealMetrics(it) }
            Pair(metrics.widthPixels.toFloat(), metrics.heightPixels.toFloat())
        }
    }

    fun handleCommandJson(rawJson: String) {
        if (!isRemoteSessionAuthorized) return

        val json = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
        when (json.optString("type")) {
            "tap" -> {
                val nx = json.optDouble("x", -1.0)
                val ny = json.optDouble("y", -1.0)
                if (nx in 0.0..1.0 && ny in 0.0..1.0) {
                    performTap(nx.toFloat(), ny.toFloat(), 65L)
                }
            }
            "long_press" -> {
                val nx = json.optDouble("x", -1.0)
                val ny = json.optDouble("y", -1.0)
                val duration = json.optLong("durationMs", 600L).coerceIn(450L, 1500L)
                if (nx in 0.0..1.0 && ny in 0.0..1.0) {
                    performTap(nx.toFloat(), ny.toFloat(), duration)
                }
            }
            "swipe" -> {
                val arr = json.optJSONArray("points") ?: return
                if (arr.length() < 2) return
                val duration = json.optLong("durationMs", 280L).coerceIn(80L, 1500L)
                val points = mutableListOf<Pair<Float, Float>>()
                for (i in 0 until arr.length()) {
                    val pt = arr.optJSONObject(i) ?: continue
                    val nx = pt.optDouble("x", -1.0)
                    val ny = pt.optDouble("y", -1.0)
                    if (nx in 0.0..1.0 && ny in 0.0..1.0) {
                        points.add(Pair(nx.toFloat(), ny.toFloat()))
                    }
                }
                if (points.size >= 2) {
                    performSwipe(points, duration)
                }
            }
            "scroll" -> {
                val nx = json.optDouble("x", 0.5).coerceIn(0.05, 0.95).toFloat()
                val ny = json.optDouble("y", 0.5).coerceIn(0.15, 0.85).toFloat()
                val dir = json.optString("direction", "down")
                val dist = json.optDouble("distanceRatio", 0.28).coerceIn(0.1, 0.6).toFloat()
                val endY = if (dir == "down") {
                    (ny - dist).coerceIn(0.05f, 0.95f)
                } else {
                    (ny + dist).coerceIn(0.05f, 0.95f)
                }
                performSwipe(listOf(Pair(nx, ny), Pair(nx, endY)), 240L)
            }
            "nav" -> {
                when (json.optString("action")) {
                    "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
                    "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
                    "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
                }
            }
        }
    }

    private fun performTap(nx: Float, ny: Float, durationMs: Long) {
        val (w, h) = currentScreenSize()
        val px = (nx * w).roundToInt().coerceIn(1, w.toInt() - 1).toFloat()
        val py = (ny * h).roundToInt().coerceIn(1, h.toInt() - 1).toFloat()

        val path = Path().apply { moveTo(px, py) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    private fun performSwipe(points: List<Pair<Float, Float>>, durationMs: Long) {
        val (w, h) = currentScreenSize()
        val path = Path()
        val first = points.first()
        path.moveTo(
            (first.first * w).coerceIn(1f, w - 1f),
            (first.second * h).coerceIn(1f, h - 1f)
        )
        for (i in 1 until points.size) {
            val pt = points[i]
            path.lineTo(
                (pt.first * w).coerceIn(1f, w - 1f),
                (pt.second * h).coerceIn(1f, h - 1f)
            )
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }
}
