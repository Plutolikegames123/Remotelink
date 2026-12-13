package com.remotelink.host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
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

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isEnabled.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not logging user UI events to preserve host privacy
    }

    override fun onInterrupt() {
        // Required override
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) {
            instance = null
        }
        _isEnabled.value = false
        isRemoteSessionAuthorized = false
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
                // Scroll down = finger swipes upward; scroll up = finger swipes downward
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
