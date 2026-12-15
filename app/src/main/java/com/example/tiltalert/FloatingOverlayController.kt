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
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import kotlin.math.roundToInt

/**
 * 零冗余重绘的可拖拽悬浮胶囊：
 * - 全部颜色编译期常量化（零 Color.parseColor 字符串解析）；
 * - 严格按 (整数角度, 状态文本, 背景色) 增量 diff，静止握持时零 TextView 重排与零 SurfaceFlinger 合成。
 */
class FloatingOverlayController(private val context: Context) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var pillView: TextView? = null
    private var restDialog: AlertDialog? = null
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
            setOnClickListener { showRestOptions() }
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
            y = (60 * dp).toInt()
        }

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var dragging = false
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        textView.setOnTouchListener { view: View, event: MotionEvent ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = false
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (!dragging && dx * dx + dy * dy <= slop * slop) return@setOnTouchListener true
                    dragging = true
                    val bounds = context.resources.displayMetrics
                    params.x = (startX - dx).toInt().coerceIn(0, (bounds.widthPixels - view.width).coerceAtLeast(0))
                    params.y = (startY + dy).toInt().coerceIn(0, (bounds.heightPixels - view.height).coerceAtLeast(0))
                    runCatching { windowManager.updateViewLayout(textView, params) }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!dragging) view.performClick()
                    true
                }
                else -> true
            }
        }

        runCatching {
            windowManager.addView(textView, params)
            pillView = textView
            lastDegInt = Int.MIN_VALUE
            lastStatusText = null
            lastBgColor = COLOR_INIT
        }
    }

    private fun showRestOptions() {
        if (restDialog?.isShowing == true || !Settings.canDrawOverlays(context)) return
        runCatching {
            val dialog = RestModeDialog.create(context, overlay = true)
            dialog.setOnDismissListener { if (restDialog === dialog) restDialog = null }
            dialog.show()
            restDialog = dialog
        }.onFailure {
            Toast.makeText(context, "请在应用首页设置躺卧模式", Toast.LENGTH_SHORT).show()
        }
    }

    fun showRest(untilMs: Long) {
        render(Int.MIN_VALUE, "🌙 躺卧模式 · 至 ${RestDuration.formatTime(untilMs)}", COLOR_REST)
    }

    fun update(tiltDeg: Float, state: PostureState, vibrationStatus: VibrationStatus) {
        if (vibrationStatus == VibrationStatus.PAUSED_REST) return
        val degInt = tiltDeg.roundToInt()

        val statusText: String
        val bgColor: Int
        when {
            vibrationStatus == VibrationStatus.VIBRATING -> {
                statusText = "震动中!"
                bgColor = COLOR_VIBRATING
            }

            vibrationStatus == VibrationStatus.WAITING_NEXT -> {
                statusText = "倾斜提醒"
                bgColor = COLOR_WAITING
            }

            vibrationStatus == VibrationStatus.ARMING -> {
                statusText = "即将震动"
                bgColor = COLOR_ARMING
            }

            state == PostureState.FACE_DOWN -> {
                statusText = "朝下不震"
                bgColor = COLOR_REST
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

        render(degInt, statusText, bgColor)
    }

    private fun render(degInt: Int, statusText: String, bgColor: Int) {
        val view = pillView ?: return
        if (degInt != lastDegInt || statusText != lastStatusText) {
            lastDegInt = degInt
            lastStatusText = statusText
            view.text = if (degInt == Int.MIN_VALUE) statusText else "${degInt}° · $statusText"
            view.contentDescription = "${view.text}，点按设置躺卧模式"
        }

        if (bgColor != lastBgColor) {
            lastBgColor = bgColor
            backgroundDrawable?.setColor(bgColor)
        }
    }

    fun hide() {
        restDialog?.dismiss()
        restDialog = null
        val view = pillView ?: return
        runCatching { windowManager.removeView(view) }
        pillView = null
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
        private const val COLOR_REST = 0xE6433872.toInt()
        private const val COLOR_NEUTRAL = 0xCC334155.toInt()
    }
}
