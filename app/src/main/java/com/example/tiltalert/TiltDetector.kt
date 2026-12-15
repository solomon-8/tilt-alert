package com.example.tiltalert

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * 手机姿态状态
 */
enum class PostureState(
    val displayTitle: String,
    val vibrationHint: String,
    val shouldVibrate: Boolean
) {
    /** 倾斜在设定区间内（默认 35° ~ 55°）：按设定间隔震动 */
    TILT_45_ALERT(
        displayTitle = "倾斜玩耍姿态（触发区间内）",
        vibrationHint = "定时震动提醒中",
        shouldVibrate = true
    ),

    FACE_DOWN(
        displayTitle = "屏幕朝下 · 倾斜提醒已暂停",
        vibrationHint = "屏幕朝下不震动",
        shouldVibrate = false
    ),

    /** 竖直 90° 或接近 90°（默认 >= 75°）：不要震动 */
    UPRIGHT(
        displayTitle = "竖直 / 接近 90°",
        vibrationHint = "不要震动",
        shouldVibrate = false
    ),

    /** 完全躺平（平放 0° 或反扣 180°，默认倾斜角 <= 15°）：不要震动 */
    FLAT(
        displayTitle = "完全躺平（0° / 180°）",
        vibrationHint = "不要震动",
        shouldVibrate = false
    ),

    /** 其他过渡角度：不要震动 */
    NEUTRAL(
        displayTitle = "过渡角度",
        vibrationHint = "不要震动",
        shouldVibrate = false
    )
}

/**
 * 实时震动执行状态（便于界面直观观察与微调效果）
 */
enum class VibrationStatus(val label: String) {
    /** 当前未震动 */
    OFF("未震动（不要震动）"),

    /** 刚进入触发角度，防误触缓冲倒计时中 */
    ARMING("即将震动（稳定检测中）"),

    /** 马达正在震动 */
    VIBRATING("正在震动中"),

    /** 处于循环震动模式，等待下一次震动 */
    WAITING_NEXT("震动提醒已开启（等待下次震动）"),

    PAUSED_REST("躺卧模式 · 倾斜提醒已暂停"),

    /** 手机已息屏或锁屏（放口袋中），暂停震动 */
    PAUSED_LOCKED("已息屏/锁屏（暂停震动）")
}

/**
 * 倾斜检测参数配置
 */
data class TiltConfig(
    /** 触发震动的最小倾斜角（相对水平面） */
    val alertMinAngle: Float = 35f,
    /** 触发震动的最大倾斜角（相对水平面） */
    val alertMaxAngle: Float = 55f,
    /** 边界迟滞缓冲角度，防止手抖在临界点反复跳变 */
    val hysteresisDeg: Float = 3f,
    /** 判定为“接近 90° 竖直”的最小角度 */
    val uprightMinAngle: Float = 75f,
    /** 判定为“躺平”的最大倾斜角（覆盖正面平放 0° 与反面躺平 180°） */
    val flatMaxAngle: Float = 15f,
    /** 固定平滑系数（用于无时间戳调用或单元测试；传 1.0f 表示关闭平滑） */
    val smoothingAlpha: Float = 0.25f,
    /** 自适应低通滤波时间常数（毫秒），使前台 15Hz 与后台 5Hz 具有完全一致的手感 */
    val smoothingTimeConstantMs: Float = 220f,
    /** 进入触发区间后延迟多久开始首次震动（避免拿起手机经过 45° 时误震） */
    val initialDelayMs: Long = 1000L,
    /** 持续处于触发区间时的震动间隔（毫秒） */
    val vibrationIntervalMs: Long = 3000L,
    /** 单次震动时长（毫秒） */
    val vibrationDurationMs: Long = 220L,
    /** 仅在手机亮屏且已解锁时触发震动（锁屏/放兜里自动暂停并停止传感器省电） */
    val onlyWhenScreenUnlocked: Boolean = true,
    /** 切到其他 App 时通过系统静音通知通道辅助震动（解决 Android 13/14+ 及国产系统后台屏蔽马达问题） */
    val useBackgroundNotificationVibration: Boolean = true,
    /** 开启悬浮状态小胶囊（既能实时显示角度/不要震动，也能显著防止国产系统冻结后台传感器） */
    val enableFloatingOverlay: Boolean = false,
    /** 手动躺卧模式的截止时间（Unix 毫秒），0 表示未开启。与睡前推迟和今晚暂停相互独立。 */
    val restUntilMs: Long = 0L,
    /** 是否开启“超过睡觉时间提醒” */
    val bedtimeEnabled: Boolean = false,
    /** 目标入睡时间（从 00:00 起的分钟数，默认 23:30 = 1410） */
    val bedtimeStartMinute: Int = 23 * 60 + 30,
    /** 睡前守护结束时间（从 00:00 起的分钟数，默认次日 05:00 = 300） */
    val bedtimeEndMinute: Int = 5 * 60,
    /** 点击“再给我几分钟”后的宽限时长（分钟） */
    val bedtimeSnoozeMinutes: Int = 5,
    /** 睡前超时提醒是否附带舒缓双脉冲震动 */
    val bedtimeVibrateEnabled: Boolean = true
) {
    /** 锁屏优先。解锁时重新检查截止时间，不恢复已过期的躺卧模式。 */
    fun tiltPauseReason(screenUnlocked: Boolean, nowMs: Long): VibrationStatus? = when {
        onlyWhenScreenUnlocked && !screenUnlocked -> VibrationStatus.PAUSED_LOCKED
        restUntilMs > nowMs -> VibrationStatus.PAUSED_REST
        else -> null
    }

    fun canScheduleBedtime(screenUnlocked: Boolean): Boolean = bedtimeEnabled && screenUnlocked
}

data class TiltReading(
    /** 相对水平面的倾斜角：0° = 完全平放，45° = 倾斜 45°，90° = 完全竖直（横竖屏通用） */
    val tiltFromHorizontalDeg: Float,
    /** 屏幕法线相对竖直向上的夹角：0° = 正面平放，90° = 竖直，180° = 反面躺平 */
    val fullAngleDeg: Float,
    /** 是否屏幕朝下 */
    val isFaceDown: Boolean,
    /** 分类后的姿态状态 */
    val state: PostureState
)

/**
 * 纯 Kotlin 高性能倾斜角计算与状态机：
 * - 支持基于真实采样间隔 dt 的时间常数低通滤波（前后台切换采样率时角度曲线零跳变）；
 * - 热路径提供零对象分配的 updateInPlace()，降低后台 GC 压力。
 */
class TiltDetector(
    initialConfig: TiltConfig = TiltConfig()
) {
    @Volatile
    private var config: TiltConfig = initialConfig

    private var hasSample: Boolean = false
    private var smoothedTiltDeg: Float = 0f
    private var lastFullAngleDeg: Float = 0f
    private var lastFaceDown: Boolean = false
    private var currentState: PostureState = PostureState.NEUTRAL
    private var lastTimestampNs: Long = 0L

    val latestTiltDeg: Float get() = smoothedTiltDeg
    val latestFullAngleDeg: Float get() = lastFullAngleDeg
    val latestFaceDown: Boolean get() = lastFaceDown
    val latestState: PostureState get() = currentState

    fun updateConfig(newConfig: TiltConfig) {
        config = newConfig
        if (hasSample) {
            currentState = classify(smoothedTiltDeg, currentState, newConfig)
        }
    }

    fun currentConfig(): TiltConfig = config

    fun reset() {
        hasSample = false
        smoothedTiltDeg = 0f
        lastFullAngleDeg = 0f
        lastFaceDown = false
        currentState = PostureState.NEUTRAL
        lastTimestampNs = 0L
    }

    /**
     * 零对象分配热路径更新（供高频传感器回调使用）。
     * @param timestampNs 传感器事件纳秒时间戳（<= 0 时使用固定 smoothingAlpha）
     * @return 有效重力读数返回 true，无效（接近 0 向量）返回 false
     */
    fun updateInPlace(gx: Float, gy: Float, gz: Float, timestampNs: Long = 0L): Boolean {
        val normSq = gx * gx + gy * gy + gz * gz
        if (!normSq.isFinite() || normSq < 1e-6f) return false
        val norm = sqrt(normSq)

        val cosTilt = (abs(gz) / norm).coerceIn(0f, 1f)
        val rawTiltDeg = acos(cosTilt) * RAD_TO_DEG

        val cosFull = (gz / norm).coerceIn(-1f, 1f)
        lastFullAngleDeg = acos(cosFull) * RAD_TO_DEG
        lastFaceDown = gz < 0f

        val cfg = config
        val filteredTilt = if (!hasSample) {
            hasSample = true
            rawTiltDeg
        } else {
            val alpha = computeAlpha(cfg, timestampNs)
            smoothedTiltDeg + alpha * (rawTiltDeg - smoothedTiltDeg)
        }
        smoothedTiltDeg = filteredTilt
        if (timestampNs > 0L) {
            lastTimestampNs = timestampNs
        }

        currentState = classify(filteredTilt, currentState, cfg)
        return true
    }

    /**
     * 便捷方法：返回不可变 TiltReading（用于测试或需要快照的场景）。
     */
    fun update(gx: Float, gy: Float, gz: Float, timestampNs: Long = 0L): TiltReading? {
        if (!updateInPlace(gx, gy, gz, timestampNs)) return null
        return TiltReading(
            tiltFromHorizontalDeg = smoothedTiltDeg,
            fullAngleDeg = lastFullAngleDeg,
            isFaceDown = lastFaceDown,
            state = currentState
        )
    }

    private fun computeAlpha(cfg: TiltConfig, timestampNs: Long): Float {
        if (cfg.smoothingAlpha >= 0.999f) return 1f
        if (timestampNs > 0L && lastTimestampNs > 0L && cfg.smoothingTimeConstantMs > 0f) {
            val dtMs = ((timestampNs - lastTimestampNs) * 1e-6f).coerceIn(5f, 1000f)
            return (1f - exp(-dtMs / cfg.smoothingTimeConstantMs)).coerceIn(0.05f, 1f)
        }
        return cfg.smoothingAlpha.coerceIn(0.05f, 1f)
    }

    private fun classify(tiltDeg: Float, previous: PostureState, cfg: TiltConfig): PostureState {
        if (tiltDeg >= cfg.uprightMinAngle) {
            return PostureState.UPRIGHT
        }
        if (tiltDeg <= cfg.flatMaxAngle) {
            return PostureState.FLAT
        }
        // 对称的 45° 和 135° 有相同的水平夹角。直接使用当前朝向，翻面时无需等待滤波收敛。
        if (lastFaceDown) return PostureState.FACE_DOWN

        val inAlertZone = if (previous == PostureState.TILT_45_ALERT) {
            tiltDeg >= (cfg.alertMinAngle - cfg.hysteresisDeg) &&
                tiltDeg <= (cfg.alertMaxAngle + cfg.hysteresisDeg)
        } else {
            tiltDeg >= cfg.alertMinAngle && tiltDeg <= cfg.alertMaxAngle
        }

        return if (inAlertZone) PostureState.TILT_45_ALERT else PostureState.NEUTRAL
    }

    private companion object {
        private const val RAD_TO_DEG = 57.2957795f
    }
}
