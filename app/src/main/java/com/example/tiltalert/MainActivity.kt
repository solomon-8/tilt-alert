package com.example.tiltalert

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Vibrator
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.RangeSlider
import com.google.android.material.slider.Slider
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class MainActivity : AppCompatActivity() {

    private lateinit var statusCard: MaterialCardView
    private lateinit var tvAngleValue: TextView
    private lateinit var tvFullAngle: TextView
    private lateinit var tvPostureTitle: TextView
    private lateinit var vibrationStatusCard: MaterialCardView
    private lateinit var viewVibrationDot: View
    private lateinit var tvVibrationStatus: TextView
    private lateinit var tvRuleSummary: TextView
    private lateinit var tvSensorInfo: TextView
    private lateinit var btnToggleMonitor: MaterialButton
    private lateinit var btnTestVibrate: MaterialButton

    private lateinit var tvBatteryStatus: TextView
    private lateinit var btnBatteryOptimization: MaterialButton
    private lateinit var switchFloatingOverlay: MaterialSwitch
    private lateinit var switchBgNotifVibrate: MaterialSwitch

    private lateinit var switchScreenOnly: MaterialSwitch
    private lateinit var tvAngleRangeValue: TextView
    private lateinit var sliderAngleRange: RangeSlider
    private lateinit var tvIntervalValue: TextView
    private lateinit var sliderInterval: Slider
    private lateinit var tvDurationValue: TextView
    private lateinit var sliderDuration: Slider
    private lateinit var btnResetConfig: MaterialButton

    // 一次性缓存系统服务与硬件描述，消除高频渲染路径上的 Binder IPC
    private lateinit var cachedVibrator: Vibrator
    private lateinit var cachedVibratorDesc: String
    private lateinit var powerManager: PowerManager

    private var isCurrentlyMonitoring = false
    private var isSyncingControls = false
    private var pendingEnableOverlayAfterPermission = false

    // 增量 Diff 缓存：仅在值真正变化时才触碰 View，彻底消除冗余重排与重绘
    private var lastRenderedConfig: TiltConfig? = null
    private var lastCardColorRes: Int = 0
    private var lastAngleTenths: Int = Int.MIN_VALUE
    private var lastPostureText: String? = null
    private var lastVibStatus: VibrationStatus? = null
    private var lastCountdownTenths: Int = Int.MIN_VALUE
    private var lastSensorSecond: Long = -1L
    private var lastSensorSource: String? = null
    private var lastMonitoringFlag: Boolean? = null

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            TiltMonitorService.start(this)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        cachedVibrator = VibrationHelper.resolveVibrator(this)
        cachedVibratorDesc = VibrationHelper.describeVibrator(cachedVibrator)

        TiltMonitorRepository.ensureConfigLoaded(this)
        bindViews()
        setupControls()
        syncControlsFromConfig(TiltMonitorRepository.config.value)

        btnToggleMonitor.setOnClickListener {
            if (isCurrentlyMonitoring) {
                TiltMonitorService.stop(this)
            } else {
                startMonitoringWithPermissionCheck()
            }
        }

        btnTestVibrate.setOnClickListener {
            val durationMs = TiltMonitorRepository.config.value.vibrationDurationMs
            val ok = VibrationHelper.vibrateOnce(cachedVibrator, durationMs)
            val msg = if (ok) {
                "已触发测试震动（${durationMs}ms，ALARM 通道）"
            } else {
                "当前设备未检测到可用震动马达"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }

        btnBatteryOptimization.setOnClickListener {
            requestIgnoreBatteryOptimization()
        }

        btnResetConfig.setOnClickListener {
            TiltMonitorRepository.resetConfig(this)
            syncControlsFromConfig(TiltMonitorRepository.config.value)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TiltMonitorRepository.uiState.collect { state ->
                    renderUi(state)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        TiltMonitorRepository.setAppInForeground(true)
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryOptimizationStatus()

        if (pendingEnableOverlayAfterPermission) {
            pendingEnableOverlayAfterPermission = false
            val granted = Settings.canDrawOverlays(this)
            TiltMonitorRepository.updateConfig(this, persist = true) {
                it.copy(enableFloatingOverlay = granted)
            }
            syncControlsFromConfig(TiltMonitorRepository.config.value)
            if (granted) {
                Toast.makeText(this, "悬浮状态小胶囊已开启", Toast.LENGTH_SHORT).show()
            }
        } else if (TiltMonitorRepository.config.value.enableFloatingOverlay && !Settings.canDrawOverlays(this)) {
            TiltMonitorRepository.updateConfig(this, persist = true) {
                it.copy(enableFloatingOverlay = false)
            }
            syncControlsFromConfig(TiltMonitorRepository.config.value)
        }
    }

    override fun onStop() {
        TiltMonitorRepository.setAppInForeground(false)
        super.onStop()
    }

    private fun bindViews() {
        statusCard = findViewById(R.id.statusCard)
        tvAngleValue = findViewById(R.id.tvAngleValue)
        tvFullAngle = findViewById(R.id.tvFullAngle)
        tvPostureTitle = findViewById(R.id.tvPostureTitle)
        vibrationStatusCard = findViewById(R.id.vibrationStatusCard)
        viewVibrationDot = findViewById(R.id.viewVibrationDot)
        tvVibrationStatus = findViewById(R.id.tvVibrationStatus)
        tvRuleSummary = findViewById(R.id.tvRuleSummary)
        tvSensorInfo = findViewById(R.id.tvSensorInfo)
        btnToggleMonitor = findViewById(R.id.btnToggleMonitor)
        btnTestVibrate = findViewById(R.id.btnTestVibrate)

        tvBatteryStatus = findViewById(R.id.tvBatteryStatus)
        btnBatteryOptimization = findViewById(R.id.btnBatteryOptimization)
        switchFloatingOverlay = findViewById(R.id.switchFloatingOverlay)
        switchBgNotifVibrate = findViewById(R.id.switchBgNotifVibrate)

        switchScreenOnly = findViewById(R.id.switchScreenOnly)
        tvAngleRangeValue = findViewById(R.id.tvAngleRangeValue)
        sliderAngleRange = findViewById(R.id.sliderAngleRange)
        tvIntervalValue = findViewById(R.id.tvIntervalValue)
        sliderInterval = findViewById(R.id.sliderInterval)
        tvDurationValue = findViewById(R.id.tvDurationValue)
        sliderDuration = findViewById(R.id.sliderDuration)
        btnResetConfig = findViewById(R.id.btnResetConfig)
    }

    private fun setupControls() {
        switchFloatingOverlay.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingControls) return@setOnCheckedChangeListener
            if (isChecked && !Settings.canDrawOverlays(this)) {
                pendingEnableOverlayAfterPermission = true
                isSyncingControls = true
                switchFloatingOverlay.isChecked = false
                isSyncingControls = false
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                runCatching { startActivity(intent) }
                    .onFailure {
                        Toast.makeText(this, "请在系统设置中手动授予“悬浮窗/显示在其他应用上层”权限", Toast.LENGTH_LONG).show()
                    }
                return@setOnCheckedChangeListener
            }
            TiltMonitorRepository.updateConfig(this, persist = true) {
                it.copy(enableFloatingOverlay = isChecked)
            }
        }

        switchBgNotifVibrate.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingControls) return@setOnCheckedChangeListener
            TiltMonitorRepository.updateConfig(this, persist = true) {
                it.copy(useBackgroundNotificationVibration = isChecked)
            }
        }

        switchScreenOnly.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingControls) return@setOnCheckedChangeListener
            TiltMonitorRepository.updateConfig(this, persist = true) {
                it.copy(onlyWhenScreenUnlocked = isChecked)
            }
        }

        // 拖动时仅更新内存零磁盘 IO，松手时一次性持久化，拖动完全不掉帧
        sliderAngleRange.setMinSeparationValue(4f)
        sliderAngleRange.setLabelFormatter { value -> "${value.toInt()}°" }
        sliderAngleRange.addOnChangeListener { slider, _, fromUser ->
            if (!fromUser || isSyncingControls) return@addOnChangeListener
            val values = slider.values
            if (values.size == 2) {
                TiltMonitorRepository.updateConfig(this, persist = false) {
                    it.copy(alertMinAngle = values[0], alertMaxAngle = values[1])
                }
            }
        }
        sliderAngleRange.addOnSliderTouchListener(object : RangeSlider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: RangeSlider) = Unit
            override fun onStopTrackingTouch(slider: RangeSlider) {
                TiltMonitorRepository.persistConfig(this@MainActivity)
            }
        })

        sliderInterval.setLabelFormatter { value -> String.format(Locale.US, "%.1f 秒", value) }
        sliderInterval.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || isSyncingControls) return@addOnChangeListener
            val intervalMs = (value * 1000f).roundToLong()
            TiltMonitorRepository.updateConfig(this, persist = false) {
                it.copy(vibrationIntervalMs = intervalMs)
            }
        }
        sliderInterval.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) = Unit
            override fun onStopTrackingTouch(slider: Slider) {
                TiltMonitorRepository.persistConfig(this@MainActivity)
            }
        })

        sliderDuration.setLabelFormatter { value -> "${value.toInt()}ms" }
        sliderDuration.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || isSyncingControls) return@addOnChangeListener
            val durationMs = value.roundToLong()
            TiltMonitorRepository.updateConfig(this, persist = false) {
                it.copy(vibrationDurationMs = durationMs)
            }
        }
        sliderDuration.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) = Unit
            override fun onStopTrackingTouch(slider: Slider) {
                TiltMonitorRepository.persistConfig(this@MainActivity)
            }
        })
    }

    private fun syncControlsFromConfig(config: TiltConfig) {
        isSyncingControls = true
        val safeMin = config.alertMinAngle.roundToInt().toFloat().coerceIn(20f, 66f)
        val safeMax = config.alertMaxAngle.roundToInt().toFloat().coerceIn(safeMin + 4f, 70f)
        val safeIntervalSec = ((config.vibrationIntervalMs / 500L) * 0.5f).coerceIn(1.0f, 10.0f)
        val safeDurationMs = ((config.vibrationDurationMs / 10L) * 10f).coerceIn(50f, 500f)

        switchFloatingOverlay.isChecked = config.enableFloatingOverlay && Settings.canDrawOverlays(this)
        switchBgNotifVibrate.isChecked = config.useBackgroundNotificationVibration
        switchScreenOnly.isChecked = config.onlyWhenScreenUnlocked
        sliderAngleRange.values = listOf(safeMin, safeMax)
        sliderInterval.value = safeIntervalSec
        sliderDuration.value = safeDurationMs
        isSyncingControls = false
        renderConfigLabelsIfChanged(config)
    }

    private fun refreshBatteryOptimizationStatus() {
        val ignoring = powerManager.isIgnoringBatteryOptimizations(packageName)
        if (ignoring) {
            tvBatteryStatus.text = "已开启电池无限制（后台不易被冻结）"
            btnBatteryOptimization.text = "已开启"
            btnBatteryOptimization.isEnabled = false
        } else {
            tvBatteryStatus.text = "未开启：切到小红书等 App 时系统可能冻结本服务"
            btnBatteryOptimization.text = "一键开启"
            btnBatteryOptimization.isEnabled = true
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimization() {
        val directIntent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(directIntent) }
            .onFailure {
                runCatching {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }.onFailure {
                    Toast.makeText(this, "请到系统设置 → 应用管理 → 省电策略中设为“无限制”", Toast.LENGTH_LONG).show()
                }
            }
    }

    private fun renderConfigLabelsIfChanged(config: TiltConfig) {
        if (config == lastRenderedConfig) return
        lastRenderedConfig = config

        val minDeg = config.alertMinAngle.toInt()
        val maxDeg = config.alertMaxAngle.toInt()
        val intervalSec = String.format(Locale.US, "%.1f", config.vibrationIntervalMs / 1000f)
        val durationMs = config.vibrationDurationMs
        val lockRule = if (config.onlyWhenScreenUnlocked) {
            "仅亮屏且解锁时生效（锁屏/放兜里自动暂停）"
        } else {
            "息屏或锁屏时也会持续监测"
        }

        tvAngleRangeValue.text = "${minDeg}° ~ ${maxDeg}°"
        tvIntervalValue.text = "${intervalSec} 秒"
        tvDurationValue.text = "${durationMs} 毫秒"

        tvRuleSummary.text = buildString {
            append("• 倾斜触发区（${minDeg}° ~ ${maxDeg}°）：持续 1 秒后每 ${intervalSec} 秒震动 ${durationMs}ms\n")
            append("• 竖直 / 接近 90°（≥ ${config.uprightMinAngle.toInt()}°）：显示“不要震动”并立即停止震动\n")
            append("• 完全躺平（0° 平放或 180° 反扣，倾斜 ≤ ${config.flatMaxAngle.toInt()}°）：显示“不要震动”\n")
            append("• 亮屏保护：$lockRule")
        }
    }

    private fun startMonitoringWithPermissionCheck() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

            if (!granted) {
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        TiltMonitorService.start(this)
    }

    private fun renderUi(state: TiltUiState) {
        isCurrentlyMonitoring = state.isMonitoring
        renderConfigLabelsIfChanged(state.config)

        if (lastMonitoringFlag != state.isMonitoring) {
            lastMonitoringFlag = state.isMonitoring
            btnToggleMonitor.text = getString(
                if (state.isMonitoring) R.string.btn_stop_monitor else R.string.btn_start_monitor
            )
        }

        if (!state.isMonitoring) {
            if (lastAngleTenths != Int.MIN_VALUE) {
                lastAngleTenths = Int.MIN_VALUE
                tvAngleValue.text = "--°"
            }
            updatePostureText("监测未开启")
            tvFullAngle.text = "点击下方按钮开启监测，或先点右侧“测试震动”确认马达反馈"
            if (lastSensorSource != state.sensorSource || lastSensorSecond != 0L) {
                lastSensorSource = state.sensorSource
                lastSensorSecond = 0L
                tvSensorInfo.text = "传感器：${state.sensorSource} · 马达：$cachedVibratorDesc"
            }
            updateCardColor(R.color.card_neutral)
            renderVibrationIndicator(VibrationStatus.OFF, null)
            return
        }

        val angleTenths = (state.tiltFromHorizontalDeg * 10f).roundToInt()
        if (angleTenths != lastAngleTenths) {
            lastAngleTenths = angleTenths
            tvAngleValue.text = "${angleTenths / 10}.${angleTenths % 10}°"
        }

        val facingText = if (state.isFaceDown) "屏幕朝下" else "屏幕朝上"
        tvFullAngle.text = String.format(
            Locale.US,
            "全角度：%.1f°（%s） · 总震动 %d 次（后台 %d 次）",
            state.fullAngleDeg,
            facingText,
            state.vibrationCount,
            state.backgroundVibrationCount
        )

        val postureText = if (state.isPausedByScreenLock) {
            "已息屏 / 锁屏（自动暂停）"
        } else {
            state.postureState.displayTitle
        }
        updatePostureText(postureText)

        // 传感器时间戳精确到秒，仅在秒数变化时才重算格式字符串
        val sensorSec = state.lastSensorUpdateMs / 1000L
        if (sensorSec != lastSensorSecond || state.sensorSource != lastSensorSource) {
            lastSensorSecond = sensorSec
            lastSensorSource = state.sensorSource
            val lastSensorTime = if (sensorSec > 0L) timeFormat.format(Date(state.lastSensorUpdateMs)) else "--"
            tvSensorInfo.text = "传感器：${state.sensorSource}（最近更新 $lastSensorTime）\n马达：${state.vibratorInfo}"
        }

        val cardColorRes = when {
            state.isPausedByScreenLock -> R.color.card_neutral
            state.postureState == PostureState.TILT_45_ALERT -> R.color.card_alert
            state.postureState == PostureState.UPRIGHT -> R.color.card_upright
            state.postureState == PostureState.FLAT -> R.color.card_flat
            else -> R.color.card_neutral
        }
        updateCardColor(cardColorRes)
        renderVibrationIndicator(state.vibrationStatus, state.nextVibrationCountdownMs)
    }

    private fun updatePostureText(text: String) {
        if (text != lastPostureText) {
            lastPostureText = text
            tvPostureTitle.text = text
        }
    }

    private fun updateCardColor(colorRes: Int) {
        if (colorRes != lastCardColorRes) {
            lastCardColorRes = colorRes
            statusCard.setCardBackgroundColor(ContextCompat.getColor(this, colorRes))
        }
    }

    private fun renderVibrationIndicator(status: VibrationStatus, countdownMs: Long?) {
        val countdownTenths = if (status == VibrationStatus.WAITING_NEXT || status == VibrationStatus.ARMING) {
            ((countdownMs ?: 0L) / 100L).toInt()
        } else {
            -1
        }
        if (status == lastVibStatus && countdownTenths == lastCountdownTenths) return

        val statusChanged = status != lastVibStatus
        lastVibStatus = status
        lastCountdownTenths = countdownTenths

        val text = when (status) {
            VibrationStatus.VIBRATING -> "震动状态：正在震动中！"
            VibrationStatus.WAITING_NEXT -> "震动状态：震动提醒中（${countdownTenths / 10}.${countdownTenths % 10}s 后下次震动）"
            VibrationStatus.ARMING -> "震动状态：已进入触发区（${countdownTenths / 10}.${countdownTenths % 10}s 后开始震动）"
            VibrationStatus.PAUSED_LOCKED -> "震动状态：已息屏/锁屏（暂停震动）"
            VibrationStatus.OFF -> "震动状态：未震动（不要震动）"
        }
        tvVibrationStatus.text = text

        if (statusChanged) {
            val (bgRes, dotRes) = when (status) {
                VibrationStatus.VIBRATING -> R.color.vib_status_active_bg to R.color.vib_status_active_dot
                VibrationStatus.WAITING_NEXT -> R.color.vib_status_waiting_bg to R.color.vib_status_waiting_dot
                VibrationStatus.ARMING -> R.color.vib_status_arming_bg to R.color.vib_status_arming_dot
                VibrationStatus.PAUSED_LOCKED,
                VibrationStatus.OFF -> R.color.vib_status_off_bg to R.color.vib_status_off_dot
            }
            vibrationStatusCard.setCardBackgroundColor(ContextCompat.getColor(this, bgRes))
            viewVibrationDot.backgroundTintList = ContextCompat.getColorStateList(this, dotRes)
        }
    }
}
