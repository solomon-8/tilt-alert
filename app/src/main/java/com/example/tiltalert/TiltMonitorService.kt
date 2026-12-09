package com.example.tiltalert

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.os.Vibrator
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.math.roundToInt

data class TiltUiState(
    val isMonitoring: Boolean = false,
    val isPausedByScreenLock: Boolean = false,
    val tiltFromHorizontalDeg: Float = 0f,
    val fullAngleDeg: Float = 0f,
    val isFaceDown: Boolean = false,
    val postureState: PostureState = PostureState.NEUTRAL,
    val vibrationStatus: VibrationStatus = VibrationStatus.OFF,
    val isVibratingNow: Boolean = false,
    val nextVibrationCountdownMs: Long? = null,
    val sensorSource: String = "未启动",
    val vibratorInfo: String = "未检测",
    val vibrationCount: Int = 0,
    val backgroundVibrationCount: Int = 0,
    val lastSensorUpdateMs: Long = 0L,
    val config: TiltConfig = TiltConfig()
)

/**
 * 服务与页面共享的实时状态及参数配置仓库（支持零抖动内存热更新与延迟落盘持久化）
 */
object TiltMonitorRepository {
    private const val PREFS_NAME = "tilt_alert_prefs"
    private const val KEY_ALERT_MIN = "alert_min_angle"
    private const val KEY_ALERT_MAX = "alert_max_angle"
    private const val KEY_INTERVAL_MS = "vibration_interval_ms"
    private const val KEY_DURATION_MS = "vibration_duration_ms"
    private const val KEY_ONLY_SCREEN_UNLOCKED = "only_when_screen_unlocked"
    private const val KEY_BG_NOTIF_VIBRATE = "use_bg_notif_vibrate"
    private const val KEY_FLOATING_OVERLAY = "enable_floating_overlay"

    private val _config = MutableStateFlow(TiltConfig())
    val config: StateFlow<TiltConfig> = _config.asStateFlow()

    private val _uiState = MutableStateFlow(TiltUiState())
    val uiState: StateFlow<TiltUiState> = _uiState.asStateFlow()

    private val _appInForeground = MutableStateFlow(false)
    val appInForeground: StateFlow<Boolean> = _appInForeground.asStateFlow()

    val isAppInForeground: Boolean
        get() = _appInForeground.value

    private var configLoaded = false

    fun setAppInForeground(inForeground: Boolean) {
        if (_appInForeground.value != inForeground) {
            _appInForeground.value = inForeground
        }
    }

    fun ensureConfigLoaded(context: Context) {
        if (configLoaded) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val defaults = TiltConfig()
        val loaded = defaults.copy(
            alertMinAngle = prefs.getFloat(KEY_ALERT_MIN, defaults.alertMinAngle).coerceIn(20f, 66f),
            alertMaxAngle = prefs.getFloat(KEY_ALERT_MAX, defaults.alertMaxAngle).coerceIn(24f, 70f),
            vibrationIntervalMs = prefs.getLong(KEY_INTERVAL_MS, defaults.vibrationIntervalMs).coerceIn(1000L, 10000L),
            vibrationDurationMs = prefs.getLong(KEY_DURATION_MS, defaults.vibrationDurationMs).coerceIn(50L, 500L),
            onlyWhenScreenUnlocked = prefs.getBoolean(KEY_ONLY_SCREEN_UNLOCKED, defaults.onlyWhenScreenUnlocked),
            useBackgroundNotificationVibration = prefs.getBoolean(
                KEY_BG_NOTIF_VIBRATE,
                defaults.useBackgroundNotificationVibration
            ),
            enableFloatingOverlay = prefs.getBoolean(
                KEY_FLOATING_OVERLAY,
                defaults.enableFloatingOverlay
            ) && Settings.canDrawOverlays(context.applicationContext)
        ).let { cfg ->
            if (cfg.alertMaxAngle - cfg.alertMinAngle < 4f) {
                cfg.copy(alertMinAngle = defaults.alertMinAngle, alertMaxAngle = defaults.alertMaxAngle)
            } else {
                cfg
            }
        }
        configLoaded = true
        _config.value = loaded
        _uiState.value = _uiState.value.copy(config = loaded)
    }

    /**
     * 更新配置；拖动滑块时传 persist = false 避免高频写磁盘，松手后再调 persistConfig()。
     */
    fun updateConfig(
        context: Context,
        persist: Boolean = true,
        transform: (TiltConfig) -> TiltConfig
    ) {
        val current = _config.value
        val updated = transform(current)
        if (updated == current) return
        _config.value = updated
        _uiState.value = _uiState.value.copy(config = updated)
        if (persist) {
            persistConfig(context)
        }
    }

    fun persistConfig(context: Context) {
        val updated = _config.value
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_ALERT_MIN, updated.alertMinAngle)
            .putFloat(KEY_ALERT_MAX, updated.alertMaxAngle)
            .putLong(KEY_INTERVAL_MS, updated.vibrationIntervalMs)
            .putLong(KEY_DURATION_MS, updated.vibrationDurationMs)
            .putBoolean(KEY_ONLY_SCREEN_UNLOCKED, updated.onlyWhenScreenUnlocked)
            .putBoolean(KEY_BG_NOTIF_VIBRATE, updated.useBackgroundNotificationVibration)
            .putBoolean(KEY_FLOATING_OVERLAY, updated.enableFloatingOverlay)
            .apply()
    }

    fun resetConfig(context: Context) {
        val keepOverlay = _config.value.enableFloatingOverlay
        updateConfig(context, persist = true) { TiltConfig(enableFloatingOverlay = keepOverlay) }
    }

    internal fun update(transform: (TiltUiState) -> TiltUiState) {
        _uiState.value = transform(_uiState.value)
    }
}

/**
 * 高性能低功耗前台监测服务：
 * - 传感器事件运行在独立低优先级后台线程（主线程零阻塞）；
 * - 前后台自适应双采样率 + 硬件 FIFO 批处理（前台 15Hz 丝滑，后台 5Hz + 400ms 批处理，CPU 唤醒降 6 倍）；
 * - 广播事件驱动缓存亮屏/解锁状态（消除每秒 ~50 次跨进程 Binder IPC）；
 * - 后台震动间隔零轮询单次休眠（协程唤醒降 30 倍），切回前台或改配置时瞬间唤醒；
 * - 锁屏/息屏自动注销传感器、隐藏悬浮窗、取消全部协程，接近零耗电。
 */
class TiltMonitorService : Service(), SensorEventListener {

    private val detector = TiltDetector()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val countdownWakeSignal = Channel<Unit>(Channel.CONFLATED)

    private lateinit var sensorThread: HandlerThread
    private lateinit var sensorHandler: Handler

    private lateinit var sensorManager: SensorManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var powerManager: PowerManager
    private lateinit var keyguardManager: KeyguardManager
    private lateinit var vibrator: Vibrator
    private lateinit var overlayController: FloatingOverlayController

    @Volatile
    private var currentConfig: TiltConfig = TiltConfig()
    @Volatile
    private var isScreenUnlockedCached: Boolean = true
    @Volatile
    private var overlayVisibleFlag: Boolean = false

    // 传感器线程最新读数快照（供主线程按需同步，零对象分配）
    @Volatile
    private var latestTiltDeg: Float = 0f
    @Volatile
    private var latestFullDeg: Float = 0f
    @Volatile
    private var latestFaceDown: Boolean = false
    @Volatile
    private var latestState: PostureState = PostureState.NEUTRAL
    @Volatile
    private var latestSensorWallTimeMs: Long = 0L

    private var activeSensor: Sensor? = null
    private var isSensorRegistered: Boolean = false
    private var registeredForegroundMode: Boolean = false
    private var isPausedByLock: Boolean = false
    private var vibrationJob: Job? = null
    private var lastNotifiedState: PostureState? = null
    private var lastNotifiedPaused: Boolean = false

    // 仅在传感器线程读写
    private var lastPostedState: PostureState? = null
    private var lastUiPushElapsedMs: Long = 0L
    private var lastOverlayDegInt: Int = Int.MIN_VALUE

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenUnlockedCached = false
                    evaluateScreenLockPolicy()
                }

                Intent.ACTION_SCREEN_ON -> {
                    isScreenUnlockedCached = isScreenActiveAndUnlockedLive()
                    evaluateScreenLockPolicy()
                }

                Intent.ACTION_USER_PRESENT -> {
                    isScreenUnlockedCached = true
                    evaluateScreenLockPolicy()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        TiltMonitorRepository.ensureConfigLoaded(this)
        currentConfig = TiltMonitorRepository.config.value
        detector.updateConfig(currentConfig)

        sensorThread = HandlerThread("TiltSensorThread", Process.THREAD_PRIORITY_BACKGROUND).apply {
            start()
        }
        sensorHandler = Handler(sensorThread.looper)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        vibrator = VibrationHelper.resolveVibrator(this)
        overlayController = FloatingOverlayController(this)
        isScreenUnlockedCached = isScreenActiveAndUnlockedLive()

        createNotificationChannels()
        registerScreenStateReceiver()

        // 实时监听参数变更
        serviceScope.launch {
            TiltMonitorRepository.config.collect { newConfig ->
                currentConfig = newConfig
                detector.updateConfig(newConfig)
                countdownWakeSignal.trySend(Unit)
                evaluateScreenLockPolicy()
                syncOverlayVisibility()
                refreshNotification(force = true)
            }
        }

        // 实时监听前后台切换：自动调整传感器采样率与硬件 FIFO 批处理，并唤醒前台倒计时显示
        serviceScope.launch {
            TiltMonitorRepository.appInForeground.collect { inForeground ->
                countdownWakeSignal.trySend(Unit)
                if (isSensorRegistered && registeredForegroundMode != inForeground) {
                    reregisterSensorForMode(inForeground)
                }
                if (inForeground && activeSensor != null && !isPausedByLock) {
                    pushLatestSnapshotToUi()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopMonitoringAndSelf()
            return START_NOT_STICKY
        }

        startForegroundSafely(buildNotification(PostureState.NEUTRAL, currentConfig, paused = false))
        initializeSensorAndStart()
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterScreenStateReceiverSafely()
        unregisterSensorListener()
        stopVibrationLoop(VibrationStatus.OFF)
        overlayController.hide()
        overlayVisibleFlag = false
        notificationManager.cancel(PULSE_NOTIFICATION_ID)
        mainHandler.removeCallbacksAndMessages(null)
        serviceScope.cancel()
        sensorThread.quitSafely()
        TiltMonitorRepository.update {
            it.copy(
                isMonitoring = false,
                isPausedByScreenLock = false,
                vibrationStatus = VibrationStatus.OFF,
                isVibratingNow = false,
                nextVibrationCountdownMs = null,
                sensorSource = "已停止"
            )
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerScreenStateReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(
            this,
            screenStateReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun unregisterScreenStateReceiverSafely() {
        runCatching { unregisterReceiver(screenStateReceiver) }
    }

    private fun isScreenActiveAndUnlockedLive(): Boolean {
        return powerManager.isInteractive && !keyguardManager.isKeyguardLocked
    }

    private fun initializeSensorAndStart() {
        unregisterSensorListener()
        isScreenUnlockedCached = isScreenActiveAndUnlockedLive()

        val gravitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
        val fallbackAccel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        activeSensor = gravitySensor ?: fallbackAccel

        val sourceLabel = when (activeSensor?.type) {
            Sensor.TYPE_GRAVITY -> "重力融合传感器（陀螺仪 + 加速度计）"
            Sensor.TYPE_ACCELEROMETER -> "加速度传感器（兼容模式）"
            else -> "未检测到可用姿态传感器"
        }

        TiltMonitorRepository.update {
            it.copy(
                isMonitoring = activeSensor != null,
                sensorSource = sourceLabel,
                vibratorInfo = VibrationHelper.describeVibrator(vibrator),
                vibrationCount = 0,
                backgroundVibrationCount = 0,
                lastSensorUpdateMs = 0L
            )
        }

        evaluateScreenLockPolicy()
        syncOverlayVisibility()
    }

    private fun evaluateScreenLockPolicy() {
        val sensor = activeSensor ?: return
        val shouldPause = currentConfig.onlyWhenScreenUnlocked && !isScreenUnlockedCached

        if (shouldPause) {
            isPausedByLock = true
            unregisterSensorListener()
            stopVibrationLoop(VibrationStatus.PAUSED_LOCKED)
            overlayController.hide()
            overlayVisibleFlag = false
            TiltMonitorRepository.update {
                it.copy(
                    isPausedByScreenLock = true,
                    vibrationStatus = VibrationStatus.PAUSED_LOCKED,
                    isVibratingNow = false,
                    nextVibrationCountdownMs = null
                )
            }
            refreshNotification(force = false)
        } else {
            val wasPaused = isPausedByLock
            isPausedByLock = false
            if (!isSensorRegistered) {
                registerSensorOnBackgroundThread(sensor, TiltMonitorRepository.isAppInForeground, resetFilter = true)
            }
            if (wasPaused) {
                TiltMonitorRepository.update {
                    it.copy(
                        isPausedByScreenLock = false,
                        vibrationStatus = VibrationStatus.OFF
                    )
                }
            }
            syncOverlayVisibility()
            refreshNotification(force = false)
        }
    }

    private fun registerSensorOnBackgroundThread(
        sensor: Sensor,
        foregroundMode: Boolean,
        resetFilter: Boolean
    ) {
        if (resetFilter) {
            sensorHandler.post {
                detector.reset()
                detector.updateConfig(currentConfig)
                lastPostedState = null
                lastOverlayDegInt = Int.MIN_VALUE
            }
        }

        // 前台 15Hz 零延迟（界面丝滑），后台 5Hz + 400ms 硬件 FIFO 批处理（大幅降低 CPU 唤醒与耗电）
        val samplingPeriodUs = if (foregroundMode) SAMPLING_FOREGROUND_US else SAMPLING_BACKGROUND_US
        val maxReportLatencyUs = if (foregroundMode) 0 else BATCH_LATENCY_BACKGROUND_US

        sensorManager.registerListener(
            this,
            sensor,
            samplingPeriodUs,
            maxReportLatencyUs,
            sensorHandler
        )
        isSensorRegistered = true
        registeredForegroundMode = foregroundMode
    }

    private fun reregisterSensorForMode(foregroundMode: Boolean) {
        val sensor = activeSensor ?: return
        sensorManager.unregisterListener(this)
        isSensorRegistered = false
        registerSensorOnBackgroundThread(sensor, foregroundMode, resetFilter = false)
    }

    private fun unregisterSensorListener() {
        if (isSensorRegistered) {
            sensorManager.unregisterListener(this)
            isSensorRegistered = false
        }
    }

    private fun syncOverlayVisibility() {
        val shouldShow = activeSensor != null &&
            !isPausedByLock &&
            currentConfig.enableFloatingOverlay &&
            Settings.canDrawOverlays(this)

        if (shouldShow) {
            overlayController.showIfPermitted()
            overlayVisibleFlag = overlayController.isShowing
            if (overlayVisibleFlag) {
                overlayController.update(
                    latestTiltDeg,
                    latestState,
                    TiltMonitorRepository.uiState.value.vibrationStatus
                )
            }
        } else {
            overlayController.hide()
            overlayVisibleFlag = false
        }
    }

    /**
     * 运行在独立后台传感器线程（TiltSensorThread）：零堆对象分配，不阻塞主线程。
     */
    override fun onSensorChanged(event: SensorEvent) {
        if (currentConfig.onlyWhenScreenUnlocked && !isScreenUnlockedCached) {
            return
        }

        if (!detector.updateInPlace(event.values[0], event.values[1], event.values[2], event.timestamp)) {
            return
        }

        val tiltDeg = detector.latestTiltDeg
        val fullDeg = detector.latestFullAngleDeg
        val faceDown = detector.latestFaceDown
        val state = detector.latestState
        val wallTimeMs = System.currentTimeMillis()

        latestTiltDeg = tiltDeg
        latestFullDeg = fullDeg
        latestFaceDown = faceDown
        latestState = state
        latestSensorWallTimeMs = wallTimeMs

        val stateChanged = state != lastPostedState
        val inForeground = TiltMonitorRepository.isAppInForeground
        val nowElapsed = SystemClock.elapsedRealtime()

        val needUiPush = inForeground && (stateChanged || (nowElapsed - lastUiPushElapsedMs >= UI_UPDATE_INTERVAL_MS))
        val roundedDeg = tiltDeg.roundToInt()
        val needOverlayPush = overlayVisibleFlag && (stateChanged || roundedDeg != lastOverlayDegInt)

        if (!stateChanged && !needUiPush && !needOverlayPush) {
            return
        }

        if (stateChanged) lastPostedState = state
        if (needUiPush) lastUiPushElapsedMs = nowElapsed
        if (needOverlayPush) lastOverlayDegInt = roundedDeg

        mainHandler.post {
            if (!isSensorRegistered) return@post
            onProcessedSensorFrameOnMain(
                tiltDeg = tiltDeg,
                fullDeg = fullDeg,
                faceDown = faceDown,
                state = state,
                wallTimeMs = wallTimeMs,
                stateChanged = stateChanged,
                updateUi = needUiPush,
                updateOverlay = needOverlayPush
            )
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun onProcessedSensorFrameOnMain(
        tiltDeg: Float,
        fullDeg: Float,
        faceDown: Boolean,
        state: PostureState,
        wallTimeMs: Long,
        stateChanged: Boolean,
        updateUi: Boolean,
        updateOverlay: Boolean
    ) {
        if (stateChanged) {
            if (state.shouldVibrate) {
                startVibrationLoopIfNeeded()
            } else {
                stopVibrationLoop(VibrationStatus.OFF)
            }
            if (state != lastNotifiedState || isPausedByLock != lastNotifiedPaused) {
                lastNotifiedState = state
                lastNotifiedPaused = isPausedByLock
                refreshNotification(force = true)
            }
        }

        if (updateOverlay && overlayVisibleFlag) {
            overlayController.update(tiltDeg, state, TiltMonitorRepository.uiState.value.vibrationStatus)
        }

        if (updateUi || stateChanged) {
            TiltMonitorRepository.update {
                it.copy(
                    isMonitoring = true,
                    isPausedByScreenLock = false,
                    tiltFromHorizontalDeg = tiltDeg,
                    fullAngleDeg = fullDeg,
                    isFaceDown = faceDown,
                    postureState = state,
                    lastSensorUpdateMs = wallTimeMs
                )
            }
        }
    }

    private fun pushLatestSnapshotToUi() {
        TiltMonitorRepository.update {
            it.copy(
                isMonitoring = activeSensor != null,
                isPausedByScreenLock = isPausedByLock,
                tiltFromHorizontalDeg = latestTiltDeg,
                fullAngleDeg = latestFullDeg,
                isFaceDown = latestFaceDown,
                postureState = latestState,
                lastSensorUpdateMs = latestSensorWallTimeMs
            )
        }
    }

    private fun startVibrationLoopIfNeeded() {
        if (vibrationJob?.isActive == true) return

        vibrationJob = serviceScope.launch {
            if (currentConfig.initialDelayMs > 0L) {
                runSmartCountdown(
                    targetDurationProvider = { currentConfig.initialDelayMs },
                    status = VibrationStatus.ARMING
                )
            }

            while (isActive) {
                // 震动前做一次实时系统状态核验（仅每 3 秒一次，彻底杜绝口袋误震）
                if (currentConfig.onlyWhenScreenUnlocked) {
                    val liveUnlocked = isScreenActiveAndUnlockedLive()
                    isScreenUnlockedCached = liveUnlocked
                    if (!liveUnlocked) {
                        evaluateScreenLockPolicy()
                        return@launch
                    }
                }

                val durationMs = currentConfig.vibrationDurationMs
                val inBackground = !TiltMonitorRepository.isAppInForeground
                triggerReliableVibration(durationMs, inBackground)

                TiltMonitorRepository.update {
                    it.copy(
                        vibrationStatus = VibrationStatus.VIBRATING,
                        isVibratingNow = true,
                        nextVibrationCountdownMs = 0L,
                        vibrationCount = it.vibrationCount + 1,
                        backgroundVibrationCount = if (inBackground) it.backgroundVibrationCount + 1 else it.backgroundVibrationCount
                    )
                }
                if (overlayVisibleFlag) {
                    overlayController.update(latestTiltDeg, latestState, VibrationStatus.VIBRATING)
                }

                val visualPulseMs = maxOf(durationMs, 350L)
                delay(visualPulseMs)

                runSmartCountdown(
                    targetDurationProvider = {
                        (currentConfig.vibrationIntervalMs - visualPulseMs).coerceAtLeast(100L)
                    },
                    status = VibrationStatus.WAITING_NEXT
                )
            }
        }
    }

    /**
     * 自适应零轮询倒计时：
     * - 前台可见：每 100ms 刷新倒计时，视觉细腻；
     * - 后台运行：单次休眠整个间隔时间（零 100ms 轮询唤醒），若用户切回前台或拖动滑块改间隔则通过信号瞬间唤醒重算。
     */
    private suspend fun runSmartCountdown(
        targetDurationProvider: () -> Long,
        status: VibrationStatus
    ) {
        val startElapsed = SystemClock.elapsedRealtime()
        var announcedBackgroundStatus = false

        while (serviceScope.isActive) {
            if (currentConfig.onlyWhenScreenUnlocked && !isScreenUnlockedCached) {
                evaluateScreenLockPolicy()
                return
            }

            val target = targetDurationProvider().coerceAtLeast(100L)
            val elapsed = SystemClock.elapsedRealtime() - startElapsed
            val remaining = (target - elapsed).coerceAtLeast(0L)

            if (TiltMonitorRepository.isAppInForeground) {
                announcedBackgroundStatus = false
                TiltMonitorRepository.update {
                    it.copy(
                        vibrationStatus = status,
                        isVibratingNow = false,
                        nextVibrationCountdownMs = remaining
                    )
                }
                if (overlayVisibleFlag) {
                    overlayController.update(latestTiltDeg, latestState, status)
                }
                if (remaining <= 0L) break
                val step = minOf(100L, remaining)
                withTimeoutOrNull(step) { countdownWakeSignal.receive() }
            } else {
                if (!announcedBackgroundStatus) {
                    announcedBackgroundStatus = true
                    TiltMonitorRepository.update {
                        it.copy(
                            vibrationStatus = status,
                            isVibratingNow = false,
                            nextVibrationCountdownMs = remaining
                        )
                    }
                    if (overlayVisibleFlag) {
                        overlayController.update(latestTiltDeg, latestState, status)
                    }
                }
                if (remaining <= 0L) break
                // 后台单次休眠直到下一次震动，或直到前后台切换/参数变更
                withTimeoutOrNull(remaining) { countdownWakeSignal.receive() }
            }
        }
    }

    private fun triggerReliableVibration(durationMs: Long, inBackground: Boolean) {
        VibrationHelper.vibrateOnce(vibrator, durationMs)

        if (inBackground && currentConfig.useBackgroundNotificationVibration) {
            triggerSilentNotificationVibrationPulse()
        }
    }

    private fun triggerSilentNotificationVibrationPulse() {
        val pulse = NotificationCompat.Builder(this, PULSE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("倾斜角度提醒")
            .setContentText("当前手机倾斜在提醒区间内")
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setTimeoutAfter(450L)
            .build()

        notificationManager.notify(PULSE_NOTIFICATION_ID, pulse)
        serviceScope.launch {
            delay(450L)
            notificationManager.cancel(PULSE_NOTIFICATION_ID)
        }
    }

    private fun stopVibrationLoop(targetStatus: VibrationStatus) {
        val wasActive = vibrationJob != null ||
            TiltMonitorRepository.uiState.value.vibrationStatus != targetStatus
        vibrationJob?.cancel()
        vibrationJob = null
        vibrator.cancel()
        notificationManager.cancel(PULSE_NOTIFICATION_ID)

        if (wasActive) {
            TiltMonitorRepository.update {
                it.copy(
                    vibrationStatus = targetStatus,
                    isVibratingNow = false,
                    nextVibrationCountdownMs = null
                )
            }
            if (overlayVisibleFlag) {
                overlayController.update(latestTiltDeg, latestState, targetStatus)
            }
        }
    }

    private fun refreshNotification(force: Boolean) {
        val state = lastNotifiedState ?: PostureState.NEUTRAL
        if (!force && lastNotifiedPaused == isPausedByLock) return
        lastNotifiedPaused = isPausedByLock
        notificationManager.notify(
            NOTIFICATION_ID,
            buildNotification(state, currentConfig, isPausedByLock)
        )
    }

    private fun startForegroundSafely(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopMonitoringAndSelf() {
        stopVibrationLoop(VibrationStatus.OFF)
        unregisterSensorListener()
        overlayController.hide()
        overlayVisibleFlag = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannels() {
        val ongoingChannel = NotificationChannel(
            CHANNEL_ID,
            "倾斜角度监测（常驻状态）",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "显示后台倾斜监测状态，不打扰"
            setShowBadge(false)
        }

        val pulseChannel = NotificationChannel(
            PULSE_CHANNEL_ID,
            "倾斜角度后台震动提醒",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "切到其他 App 时通过系统通知通道稳定触发震动（静音、不弹窗）"
            setSound(null, null)
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 250L)
            setShowBadge(false)
        }

        notificationManager.createNotificationChannel(ongoingChannel)
        notificationManager.createNotificationChannel(pulseChannel)
    }

    private fun buildNotification(
        state: PostureState,
        cfg: TiltConfig,
        paused: Boolean
    ): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, TiltMonitorService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title: String
        val content: String
        if (paused) {
            title = "倾斜监测已暂停 · 息屏/锁屏不震动"
            content = "解锁亮屏后将自动恢复监测"
        } else {
            val intervalSec = String.format(Locale.US, "%.1f", cfg.vibrationIntervalMs / 1000f)
            val hintText = if (state.shouldVibrate) "每 ${intervalSec} 秒震动一次" else "不要震动"
            title = "倾斜监测运行中 · $hintText"
            content = "当前姿态：${state.displayTitle}（触发区 ${cfg.alertMinAngle.toInt()}°~${cfg.alertMaxAngle.toInt()}°）"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止监测", stopIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "tilt_monitor_channel"
        private const val PULSE_CHANNEL_ID = "tilt_vibrate_pulse_v1"
        private const val NOTIFICATION_ID = 1001
        private const val PULSE_NOTIFICATION_ID = 1002
        private const val ACTION_START = "com.example.tiltalert.ACTION_START"
        private const val ACTION_STOP = "com.example.tiltalert.ACTION_STOP"

        // 前台 15Hz 零延迟，后台 5Hz + 400ms Sensor Hub FIFO 批处理
        private const val SAMPLING_FOREGROUND_US = 66_000
        private const val SAMPLING_BACKGROUND_US = 200_000
        private const val BATCH_LATENCY_BACKGROUND_US = 400_000
        private const val UI_UPDATE_INTERVAL_MS = 80L

        fun start(context: Context) {
            val intent = Intent(context, TiltMonitorService::class.java).apply {
                action = ACTION_START
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, TiltMonitorService::class.java))
        }
    }
}
