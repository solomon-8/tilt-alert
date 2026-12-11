package com.example.tiltalert

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * 统一封装 Android 8~14+ 的高可靠性震动调用。
 *
 * 关键点：Android 13/14+ 在前台服务或后台场景下，如果不传 VibrationAttributes（默认 USAGE_UNKNOWN），
 * 系统可能会静默丢弃震动请求；指定 USAGE_ALARM + 明确振幅后，在亮屏玩其他 App 时也能稳定触发震动。
 */
object VibrationHelper {

    fun resolveVibrator(context: Context): Vibrator {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            manager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }

    fun describeVibrator(vibrator: Vibrator): String {
        if (!vibrator.hasVibrator()) return "未检测到震动马达"
        val amp = if (vibrator.hasAmplitudeControl()) "支持强振幅" else "默认振幅"
        return "正常（$amp）"
    }

    fun vibrateOnce(vibrator: Vibrator, durationMs: Long): Boolean {
        if (!vibrator.hasVibrator()) return false

        val safeDuration = durationMs.coerceIn(50L, 1000L)
        val amplitude = if (vibrator.hasAmplitudeControl()) {
            255
        } else {
            VibrationEffect.DEFAULT_AMPLITUDE
        }
        val effect = VibrationEffect.createOneShot(safeDuration, amplitude)
        dispatch(vibrator, effect)
        return true
    }

    /**
     * 睡前提醒专用的舒缓双脉冲震动（轻-停-稍长），手感与 45° 姿势提醒明显区分。
     */
    fun vibrateBedtimeGentle(vibrator: Vibrator): Boolean {
        if (!vibrator.hasVibrator()) return false
        val timings = longArrayOf(0L, 140L, 140L, 220L)
        val effect = if (vibrator.hasAmplitudeControl()) {
            VibrationEffect.createWaveform(timings, intArrayOf(0, 150, 0, 210), -1)
        } else {
            VibrationEffect.createWaveform(timings, -1)
        }
        dispatch(vibrator, effect)
        return true
    }

    private fun dispatch(vibrator: Vibrator, effect: VibrationEffect) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val attrs = VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_ALARM)
                .build()
            vibrator.vibrate(effect, attrs)
        } else {
            @Suppress("DEPRECATION")
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            @Suppress("DEPRECATION")
            vibrator.vibrate(effect, audioAttrs)
        }
    }
}
