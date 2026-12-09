package com.example.tiltalert

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * 零冗余重绘的可拖拽悬浮胶囊：
 * - 全部颜色编译期常量化（零 Color.parseColor 字符串解析）；
 * - 严格按 (整数角度, 状态文本, 背景色) 增量 diff，静止握持时零 TextView 重排与零 SurfaceFlinger 合成。
 */
class FloatingOverlayController(private val context: Context) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var pillView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var backgroundDrawable: GradientDrawable? = null

    private var lastDegInt: Int = Int.MIN_VALUE
    private var lastStatusText: String? = null
    private var lastBgColor: Int = 0

    val isShowing: Boolean
        get() = pillView != null

    @SuppressLint("ClickableViewAccessibility")
    fun showIfPermitted() {
        if (pillView != null) return
        if (!Settings.canDrawOverlays(context)) return

        val dp = context.resources.displayMetrics.density
        val bg = GradientDrawable().apply {
            cornerRadius = 999f * dp
            setColor(COLOR_INIT)
            setStroke((1 * dp).toInt(), COLOR_STROKE)
        }
        backgroundDrawable = bg

        val textView = TextView(context).apply {
            text = "--° · 监测中"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
            background = bg
            elevation = 6 * dp
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (12 * dp).toInt()
            y = (110 * dp).toInt()
        }

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        textView.setOnTouchListener { _: View, event: MotionEvent ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    params.x = (startX - (event.rawX - touchX)).toInt().coerceAtLeast(0)
                    params.y = (startY + (event.rawY - touchY)).toInt().coerceAtLeast(0)
                    runCatching { windowManager.updateViewLayout(textView, params) }
                    true
                }

                else -> false
            }
        }

        runCatching {
            windowManager.addView(textView, params)
            pillView = textView
            layoutParams = params
            lastDegInt = Int.MIN_VALUE
            lastStatusText = null
            lastBgColor = COLOR_INIT
        }
    }

    fun update(tiltDeg: Float, state: PostureState, vibrationStatus: VibrationStatus) {
        val view = pillView ?: return
        val degInt = tiltDeg.roundToInt()

        val statusText: String
        val bgColor: Int
        when {
            vibrationStatus == VibrationStatus.VIBRATING -> {
                statusText = "震动中!"
                bgColor = COLOR_VIBRATING
            }

            vibrationStatus == VibrationStatus.WAITING_NEXT -> {
                statusText = "45°提醒"
                bgColor = COLOR_WAITING
            }

            vibrationStatus == VibrationStatus.ARMING -> {
                statusText = "即将震动"
                bgColor = COLOR_ARMING
            }

            state == PostureState.UPRIGHT -> {
                statusText = "不要震动"
                bgColor = COLOR_UPRIGHT
            }

            state == PostureState.FLAT -> {
                statusText = "躺平不震"
                bgColor = COLOR_FLAT
            }

            else -> {
                statusText = "不要震动"
                bgColor = COLOR_NEUTRAL
            }
        }

        if (degInt != lastDegInt || statusText != lastStatusText) {
            lastDegInt = degInt
            lastStatusText = statusText
            view.text = "${degInt}° · $statusText"
        }

        if (bgColor != lastBgColor) {
            lastBgColor = bgColor
            backgroundDrawable?.setColor(bgColor)
        }
    }

    fun hide() {
        val view = pillView ?: return
        runCatching { windowManager.removeView(view) }
        pillView = null
        layoutParams = null
        backgroundDrawable = null
        lastDegInt = Int.MIN_VALUE
        lastStatusText = null
        lastBgColor = 0
    }

    private companion object {
        private const val COLOR_INIT = 0xCC1E293B.toInt()
        private const val COLOR_STROKE = 0x44FFFFFF.toInt()
        private const val COLOR_VIBRATING = 0xE6DC2626.toInt()
        private const val COLOR_WAITING = 0xD9EA580C.toInt()
        private const val COLOR_ARMING = 0xD9D97706.toInt()
        private const val COLOR_UPRIGHT = 0xCC15803D.toInt()
        private const val COLOR_FLAT = 0xCC0369A1.toInt()
        private const val COLOR_NEUTRAL = 0xCC334155.toInt()
    }
}
