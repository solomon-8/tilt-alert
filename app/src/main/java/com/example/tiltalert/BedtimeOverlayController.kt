package com.example.tiltalert

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 深色护眼悬浮反思卡片：
 * - 低亮度深蓝夜空配色 + 柔和淡入，夜间不刺眼；
 * - 引导用户反思“现在做的事真的不能明早再做吗？”；
 * - 连续推迟时自动启用 3 秒冷静倒计时，打破无意识刷手机惯性；
 * - 保留“今晚确有急事，暂停至明早”逃生口，兼顾克制与好体验。
 */
class BedtimeOverlayController(private val context: Context) {

    interface Callbacks {
        fun onSleepNow()
        fun onSnooze()
        fun onSkipTonight()
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var rootView: View? = null
    private var cooldownRunnable: Runnable? = null

    val isShowing: Boolean
        get() = rootView != null

    fun show(
        timeHeadline: String,
        reflectionPrompt: String,
        snoozeMinutes: Int,
        cooldownSeconds: Int,
        isPreview: Boolean,
        callbacks: Callbacks
    ): Boolean {
        if (!Settings.canDrawOverlays(context)) return false
        hide()

        val dp = context.resources.displayMetrics.density
        fun Int.dp(): Int = (this * dp).toInt()

        val cardBg = GradientDrawable().apply {
            cornerRadius = 24 * dp
            setColor(COLOR_CARD_BG)
            setStroke(1.dp(), COLOR_CARD_BORDER)
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = cardBg
            setPadding(24.dp(), 24.dp(), 24.dp(), 20.dp())
            alpha = 0f
        }

        // 顶部柔和月亮徽章
        val badgeBg = GradientDrawable().apply {
            cornerRadius = 999 * dp
            setColor(COLOR_BADGE_BG)
        }
        val badge = TextView(context).apply {
            text = if (isPreview) "🌙 睡前提醒效果预览" else "🌙 睡眠时间提醒"
            setTextColor(COLOR_AMBER)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            background = badgeBg
            setPadding(12.dp(), 5.dp(), 12.dp(), 5.dp())
        }
        card.addView(badge, wrapLayoutParams())

        // 时间标题
        val titleView = TextView(context).apply {
            text = timeHeadline
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        card.addView(titleView, wrapLayoutParams(topMargin = 14.dp()))

        // 温柔反思文案
        val promptView = TextView(context).apply {
            text = "“$reflectionPrompt”"
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setLineSpacing(4 * dp, 1f)
        }
        card.addView(promptView, matchWrapLayoutParams(topMargin = 10.dp()))

        // 主按钮：好，这就去睡
        val primaryBtnBg = GradientDrawable().apply {
            cornerRadius = 14 * dp
            setColor(COLOR_PRIMARY_BTN)
        }
        val btnSleepNow = TextView(context).apply {
            text = "好，这就去睡"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = primaryBtnBg
            setPadding(16.dp(), 13.dp(), 16.dp(), 13.dp())
            setOnClickListener {
                hide()
                callbacks.onSleepNow()
            }
        }
        card.addView(btnSleepNow, matchWrapLayoutParams(topMargin = 20.dp()))

        // 次按钮：再给我 X 分钟（支持 3 秒冷静倒计时）
        val secondaryBtnBg = GradientDrawable().apply {
            cornerRadius = 14 * dp
            setColor(COLOR_SECONDARY_BTN)
            setStroke(1.dp(), COLOR_SECONDARY_BORDER)
        }
        val btnSnooze = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            background = secondaryBtnBg
            setPadding(16.dp(), 12.dp(), 16.dp(), 12.dp())
        }
        card.addView(btnSnooze, matchWrapLayoutParams(topMargin = 10.dp()))

        if (cooldownSeconds > 0) {
            startSnoozeCooldown(btnSnooze, snoozeMinutes, cooldownSeconds, callbacks)
        } else {
            enableSnoozeButton(btnSnooze, snoozeMinutes, callbacks)
        }

        // 底部克制逃生口：今晚有急事，暂停至明早
        val btnSkipTonight = TextView(context).apply {
            text = if (isPreview) "关闭预览" else "今晚确有急事，暂停提醒至明早"
            setTextColor(COLOR_TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(12.dp(), 10.dp(), 12.dp(), 4.dp())
            setOnClickListener {
                hide()
                callbacks.onSkipTonight()
            }
        }
        card.addView(btnSkipTonight, wrapLayoutParams(topMargin = 10.dp()))

        val widthPx = (context.resources.displayMetrics.widthPixels * 0.88f).toInt()
            .coerceAtMost(360.dp())

        val params = WindowManager.LayoutParams(
            widthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            dimAmount = 0.56f
        }

        return runCatching {
            windowManager.addView(card, params)
            rootView = card
            card.animate().alpha(1f).setDuration(220L).start()
            true
        }.getOrElse {
            false
        }
    }

    private fun startSnoozeCooldown(
        button: TextView,
        snoozeMinutes: Int,
        seconds: Int,
        callbacks: Callbacks
    ) {
        var remaining = seconds
        button.isEnabled = false
        button.alpha = 0.55f
        button.setTextColor(COLOR_TEXT_MUTED)
        button.text = "冷静一下 · 再给我 ${snoozeMinutes} 分钟 (${remaining}s)"

        val tick = object : Runnable {
            override fun run() {
                if (rootView == null) return
                remaining -= 1
                if (remaining <= 0) {
                    enableSnoozeButton(button, snoozeMinutes, callbacks)
                } else {
                    button.text = "冷静一下 · 再给我 ${snoozeMinutes} 分钟 (${remaining}s)"
                    mainHandler.postDelayed(this, 1000L)
                }
            }
        }
        cooldownRunnable = tick
        mainHandler.postDelayed(tick, 1000L)
    }

    private fun enableSnoozeButton(
        button: TextView,
        snoozeMinutes: Int,
        callbacks: Callbacks
    ) {
        button.isEnabled = true
        button.alpha = 1f
        button.setTextColor(COLOR_TEXT_SECONDARY)
        button.text = "确实有事，再给我 ${snoozeMinutes} 分钟"
        button.setOnClickListener {
            hide()
            callbacks.onSnooze()
        }
    }

    fun hide() {
        cooldownRunnable?.let { mainHandler.removeCallbacks(it) }
        cooldownRunnable = null
        val view = rootView ?: return
        runCatching { windowManager.removeView(view) }
        rootView = null
    }

    private fun wrapLayoutParams(topMargin: Int = 0): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            this.topMargin = topMargin
        }
    }

    private fun matchWrapLayoutParams(topMargin: Int = 0): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            this.topMargin = topMargin
        }
    }

    private companion object {
        private const val COLOR_CARD_BG = 0xF5121622.toInt()
        private const val COLOR_CARD_BORDER = 0x3364748B
        private const val COLOR_BADGE_BG = 0x26FBBF24
        private const val COLOR_AMBER = 0xFFFBBF24.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xFFF1F5F9.toInt()
        private const val COLOR_TEXT_SECONDARY = 0xFFCBD5E1.toInt()
        private const val COLOR_TEXT_MUTED = 0xFF94A3B8.toInt()
        private const val COLOR_PRIMARY_BTN = 0xFF2563EB.toInt()
        private const val COLOR_SECONDARY_BTN = 0xFF1E293B.toInt()
        private const val COLOR_SECONDARY_BORDER = 0x4494A3B8
    }
}
