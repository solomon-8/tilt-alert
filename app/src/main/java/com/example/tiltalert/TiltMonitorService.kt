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
import android.hardware.display.DisplayManager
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
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Calendar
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
    val skippedBedtimeNightKey: Long = 0L,
    val bedtimeSnoozeCountTonight: Int = 0,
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
    private const val KEY_REST_UNTIL = "rest_until_ms"

    private const val KEY_BEDTIME_ENABLED = "bedtime_enabled"
    private const val KEY_BEDTIME_START_MIN = "bedtime_start_minute"
    private const val KEY_BEDTIME_END_MIN = "bedtime_end_minute"
    private const val KEY_BEDTIME_SNOOZE_MIN = "bedtime_snooze_minutes"
    private const val KEY_BEDTIME_VIBRATE = "bedtime_vibrate_enabled"
    private const val KEY_BEDTIME_SKIPPED_NIGHT = "bedtime_skipped_night_key"

    private val _config = MutableStateFlow(TiltConfig())
    val config: StateFlow<TiltConfig> = _config.asStateFlow()

    private val _uiState = MutableStateFlow(TiltUiState())
    val uiState: StateFlow<TiltUiState> = _uiState.asStateFlow()

    private val _appInForeground = MutableStateFlow(false)
    val appInForeground: StateFlow<Boolean> = _appInForeground.asStateFlow()

    private val _unlockRecheckEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val unlockRecheckEvents: SharedFlow<Unit> = _unlockRecheckEvents.asSharedFlow()

    val isAppInForeground: Boolean
        get() = _appInForeground.value

    private var configLoaded = false

    fun setAppInForeground(inForeground: Boolean) {
        if (_appInForeground.value != inForeground) {
            _appInForeground.value = inForeground
        }
    }

    fun requestUnlockRecheck() {
        _unlockRecheckEvents.tryEmit(Unit)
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
            ) && Settings.canDrawOverlays(context.applicationContext),
            restUntilMs = prefs.getLong(KEY_REST_UNTIL, 0L).takeIf { it > System.currentTimeMillis() } ?: 0L,
            bedtimeEnabled = prefs.getBoolean(KEY_BEDTIME_ENABLED, defaults.bedtimeEnabled),
            bedtimeStartMinute = prefs.getInt(KEY_BEDTIME_START_MIN, defaults.bedtimeStartMinute).coerceIn(0, 1439),
            bedtimeEndMinute = prefs.getInt(KEY_BEDTIME_END_MIN, defaults.bedtimeEndMinute).coerceIn(0, 1439),
            bedtimeSnoozeMinutes = prefs.getInt(KEY_BEDTIME_SNOOZE_MIN, defaults.bedtimeSnoozeMinutes).coerceIn(1, 30),
            bedtimeVibrateEnabled = prefs.getBoolean(KEY_BEDTIME_VIBRATE, defaults.bedtimeVibrateEnabled)
        ).let { cfg ->
            if (cfg.alertMaxAngle - cfg.alertMinAngle < 4f) {
                cfg.copy(alertMinAngle = defaults.alertMinAngle, alertMaxAngle = defaults.alertMaxAngle)
            } else {
                cfg
            }
        }
        val skippedNight = prefs.getLong(KEY_BEDTIME_SKIPPED_NIGHT, 0L)
        configLoaded = true
        _config.value = loaded
        _uiState.value = _uiState.value.copy(
            config = loaded,
            skippedBedtimeNightKey = skippedNight
        )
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
            .putLong(KEY_REST_UNTIL, updated.restUntilMs)
            .putBoolean(KEY_BEDTIME_ENABLED, updated.bedtimeEnabled)
            .putInt(KEY_BEDTIME_START_MIN, updated.bedtimeStartMinute)
            .putInt(KEY_BEDTIME_END_MIN, updated.bedtimeEndMinute)
            .putInt(KEY_BEDTIME_SNOOZE_MIN, updated.bedtimeSnoozeMinutes)
            .putBoolean(KEY_BEDTIME_VIBRATE, updated.bedtimeVibrateEnabled)
            .apply()
    }

    fun setRestUntil(context: Context, untilMs: Long) {
        val deadline = if (untilMs > System.currentTimeMillis()) untilMs else 0L
        updateConfig(context) { it.copy(restUntilMs = deadline) }
    }

    fun setSkippedBedtimeNight(context: Context, nightKey: Long) {
        _uiState.value = _uiState.value.copy(skippedBedtimeNightKey = nightKey)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_BEDTIME_SKIPPED_NIGHT, nightKey)
            .apply()
    }

    fun resetConfig(context: Context) {
        val keepOverlay = _config.value.enableFloatingOverlay
        val keepBedtimeEnabled = _config.value.bedtimeEnabled
        val keepStart = _config.value.bedtimeStartMinute
        val keepEnd = _config.value.bedtimeEndMinute
        updateConfig(context, persist = true) { previous ->
            TiltConfig(
                enableFloatingOverlay = keepOverlay,
                restUntilMs = previous.restUntilMs,
                bedtimeEnabled = keepBedtimeEnabled,
                bedtimeStartMinute = keepStart,
                bedtimeEndMinute = keepEnd
            )
        }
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
 * - 后台震动间隔零轮询单次休眠，切回前台或改配置时瞬间唤醒；
 * - 睡前超时温柔劝退：零轮询精准单次休眠至入睡时间，亮屏超时触发舒缓双脉冲震动 + 深色护眼悬浮反思卡片（无悬浮窗权限自动降级为系统通知）；
 * - 锁屏/息屏自动注销传感器、隐藏悬浮窗、取消全部协程（含睡前定时器），接近零耗电。
 */
class TiltMonitorService : Service(), SensorEventListener {

    private val detector = TiltDetector()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val countdownWakeSignal = Channel<Unit>(Channel.CONFLATED)
    private val bedtimeWakeSignal = Channel<Unit>(Channel.CONFLATED)

    private lateinit var sensorThread: HandlerThread
    private lateinit var sensorHandler: Handler

    private lateinit var sensorManager: SensorManager
    private lateinit var displayManager: DisplayManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var powerManager: PowerManager
    private lateinit var keyguardManager: KeyguardManager
    private lateinit var vibrator: Vibrator
    private lateinit var overlayController: FloatingOverlayController
    private lateinit var bedtimeOverlayController: BedtimeOverlayController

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
    private var bedtimeJob: Job? = null
    private var restEndJob: Job? = null
    private var scheduledRestEndMs = 0L
    private var tiltPulseActive = false
    @Volatile
    private var sensorGeneration = 0L
    private var unlockWatchJob: Job? = null
    private var lastNotifiedState: PostureState? = null
    private var lastNotifiedPaused: Boolean = false

    // 睡前守护运行期状态（仅主线程读写）
    private var activeBedtimeNightKey: Long = 0L
    private var snoozeCountTonight: Int = 0
    private var bedtimeSnoozeUntilElapsedMs: Long = 0L
    private var bedtimePromptActive: Boolean = false

    // 仅在传感器线程读写
    private var lastPostedState: PostureState? = null
    private var lastUiPushElapsedMs: Long = 0L
    private var lastOverlayDegInt: Int = Int.MIN_VALUE

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    stopUnlockWatchdog()
                    isScreenUnlockedCached = false
                    evaluateScreenLockPolicy()
                }

                Intent.ACTION_SCREEN_ON -> {
                    recheckScreenUnlockState(startWatchdogIfStillLocked = true)
                }

                Intent.ACTION_USER_PRESENT -> {
                    stopUnlockWatchdog()
                    isScreenUnlockedCached = true
                    evaluateScreenLockPolicy()
                }

                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> {
                    cancelRestTimer()
                    recheckScreenUnlockState(startWatchdogIfStillLocked = true)
                    refreshNotification(force = true)
                }
            }
        }
    }

    /**
     * 兼容息屏显示（AOD）直解指纹、折叠屏或部分国产 ROM 延迟/丢失 ACTION_USER_PRESENT 的情况：
     * 监听主屏幕状态切到 Display.STATE_ON / STATE_OFF（或 DOZE）时同步刷新解锁状态。
     */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val state = displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.state ?: return
            when (state) {
                Display.STATE_OFF,
                Display.STATE_DOZE,
                Display.STATE_DOZE_SUSPEND -> {
                    stopUnlockWatchdog()
                    if (isScreenUnlockedCached) {
                        isScreenUnlockedCached = false
                        evaluateScreenLockPolicy()
                    }
                }

                Display.STATE_ON -> {
                    if (!isScreenUnlockedCached || isPausedByLock) {
                        recheckScreenUnlockState(startWatchdogIfStillLocked = true)
                    }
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
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        vibrator = VibrationHelper.resolveVibrator(this)
        overlayController = FloatingOverlayController(this)
        bedtimeOverlayController = BedtimeOverlayController(this)
        isScreenUnlockedCached = isScreenActiveAndUnlockedLive()

        createNotificationChannels()
        registerScreenStateReceiver()
        displayManager.registerDisplayListener(displayListener, mainHandler)

        // 实时监听参数变更
        serviceScope.launch {
            TiltMonitorRepository.config.collect { newConfig ->
                val lockPolicyChanged = newConfig.onlyWhenScreenUnlocked != currentConfig.onlyWhenScreenUnlocked
                val bedtimeChanged = newConfig.bedtimeEnabled != currentConfig.bedtimeEnabled ||
                    newConfig.bedtimeStartMinute != currentConfig.bedtimeStartMinute ||
                    newConfig.bedtimeEndMinute != currentConfig.bedtimeEndMinute ||
                    newConfig.bedtimeSnoozeMinutes != currentConfig.bedtimeSnoozeMinutes
                currentConfig = newConfig
                sensorHandler.post { detector.updateConfig(newConfig) }
                countdownWakeSignal.trySend(Unit)
                if (bedtimeChanged) {
                    bedtimeSnoozeUntilElapsedMs = 0L
                }
                evaluateScreenLockPolicy(syncBedtime = bedtimeChanged || lockPolicyChanged)
                refreshNotification(force = true)
            }
        }

        // 实时监听前后台切换：切回前台时立即复核解锁状态，防止部分 ROM 漏发解锁广播导致状态滞留
        serviceScope.launch {
            TiltMonitorRepository.appInForeground.collect { inForeground ->
                countdownWakeSignal.trySend(Unit)
                if (inForeground) {
                    recheckScreenUnlockState(startWatchdogIfStillLocked = false)
                }
                if (isSensorRegistered && registeredForegroundMode != inForeground) {
                    reregisterSensorForMode(inForeground)
                }
                if (inForeground && isSensorRegistered) {
                    pushLatestSnapshotToUi()
                }
            }
        }
        // 页面每次 onResume 时触发一次解锁状态复核（兼容锁屏时不走 onStop 的定制 ROM）
        serviceScope.launch {
            TiltMonitorRepository.unlockRecheckEvents.collect {
                if (activeSensor != null) {
                    recheckScreenUnlockState(startWatchdogIfStillLocked = true)
                    if (isSensorRegistered) {
                        pushLatestSnapshotToUi()
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopMonitoringAndSelf()
                return START_NOT_STICKY
            }

            ACTION_BEDTIME_SLEEP -> {
                handleBedtimeSleepNow()
                return START_STICKY
            }

            ACTION_BEDTIME_SNOOZE -> {
                handleBedtimeSnooze()
                return START_STICKY
            }

            ACTION_BEDTIME_SKIP -> {
                handleBedtimeSkipTonight()
                return START_STICKY
            }

            ACTION_BEDTIME_RESUME_TONIGHT -> {
                TiltMonitorRepository.setSkippedBedtimeNight(this, 0L)
                bedtimeSnoozeUntilElapsedMs = 0L
                syncBedtimeScheduler()
                return START_STICKY
            }
        }

        startForegroundSafely(buildNotification(PostureState.NEUTRAL, currentConfig, paused = false))
        initializeSensorAndStart()
        return START_STICKY
    }

    override fun onDestroy() {
        stopUnlockWatchdog()
        cancelRestTimer()
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        unregisterScreenStateReceiverSafely()
        unregisterSensorListener()
        stopVibrationLoop(VibrationStatus.OFF)
        stopBedtimeScheduler()
        vibrator.cancel()
        overlayController.hide()
        overlayVisibleFlag = false
        notificationManager.cancel(PULSE_NOTIFICATION_ID)
        notificationManager.cancel(BEDTIME_NOTIFICATION_ID)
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
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        // 使用 RECEIVER_EXPORTED 确保各类 Android 13/14+ 定制 ROM 均能可靠投递系统解锁广播 ACTION_USER_PRESENT
        ContextCompat.registerReceiver(
            this,
            screenStateReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    private fun recheckScreenUnlockState(startWatchdogIfStillLocked: Boolean, syncBedtime: Boolean = true) {
        val liveUnlocked = isScreenActiveAndUnlockedLive()
        val screenChanged = isScreenUnlockedCached != liveUnlocked
        isScreenUnlockedCached = liveUnlocked
        evaluateScreenLockPolicy(syncBedtime = syncBedtime || screenChanged)

        if (liveUnlocked) {
            stopUnlockWatchdog()
        } else if (startWatchdogIfStillLocked && currentConfig.onlyWhenScreenUnlocked && powerManager.isInteractive) {
            startUnlockWatchdog()
        }
    }

    /**
     * 轻量级亮屏解锁兜底监测：
     * 仅在“屏幕已亮起、但系统锁屏标志尚未变为 false”时短暂运行（例如息屏指纹/人脸解锁的 200~500ms 过渡期，
     * 或部分 ROM 漏发 ACTION_USER_PRESENT 的场景）。
     * 一旦检测到解锁完成，或屏幕再次熄灭，立即自动退出，息屏状态下零耗电。
     */
    private fun startUnlockWatchdog() {
        if (unlockWatchJob?.isActive == true) return
        unlockWatchJob = serviceScope.launch {
            val probeDelaysMs = longArrayOf(250L, 400L, 600L, 1000L)
            var index = 0
            while (isActive) {
                val waitMs = if (index < probeDelaysMs.size) probeDelaysMs[index++] else 1500L
                delay(waitMs)

                if (!powerManager.isInteractive) {
                    // 屏幕已熄灭（例如只是来消息亮了一下屏），立即结束零耗电
                    isScreenUnlockedCached = false
                    evaluateScreenLockPolicy()
                    break
                }

                if (!keyguardManager.isKeyguardLocked) {
                    isScreenUnlockedCached = true
                    evaluateScreenLockPolicy()
                    break
                }
            }
            unlockWatchJob = null
        }
    }

    private fun stopUnlockWatchdog() {
        unlockWatchJob?.cancel()
        unlockWatchJob = null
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
        if (!isScreenUnlockedCached && powerManager.isInteractive) {
            startUnlockWatchdog()
        }
    }

    private fun evaluateScreenLockPolicy(syncBedtime: Boolean = true) {
        val sensor = activeSensor ?: return
        val now = System.currentTimeMillis()
        val restUntil = currentConfig.restUntilMs
        val pauseReason = currentConfig.tiltPauseReason(isScreenUnlockedCached, now)
        val wasLocked = isPausedByLock
        isPausedByLock = pauseReason == VibrationStatus.PAUSED_LOCKED
        if (restUntil > 0L && restUntil <= now) {
            TiltMonitorRepository.setRestUntil(this, 0L)
        }
        if (pauseReason != null) {
            unregisterSensorListener()
            stopVibrationLoop(pauseReason)
            TiltMonitorRepository.update {
                it.copy(
                    isPausedByScreenLock = isPausedByLock,
                    postureState = PostureState.NEUTRAL
                )
            }
        } else if (!isSensorRegistered) {
            // 恢复时等待新的重力样本，再从头计时，不能沿用暂停前的 45° 或倒计时。
            latestState = PostureState.NEUTRAL
            lastNotifiedState = null
            latestSensorWallTimeMs = 0L
            TiltMonitorRepository.update {
                it.copy(
                    isPausedByScreenLock = false,
                    postureState = PostureState.NEUTRAL,
                    vibrationStatus = VibrationStatus.OFF,
                    lastSensorUpdateMs = 0L
                )
            }
            registerSensorOnBackgroundThread(sensor, TiltMonitorRepository.isAppInForeground, resetFilter = true)
        }

        if (pauseReason == VibrationStatus.PAUSED_REST) scheduleRestEnd(restUntil) else cancelRestTimer()
        syncOverlayVisibility()
        if (isPausedByLock && !wasLocked) vibrator.cancel()
        if (syncBedtime || wasLocked != isPausedByLock) syncBedtimeScheduler()
        refreshNotification(force = false)
    }

    private fun scheduleRestEnd(untilMs: Long) {
        if (scheduledRestEndMs == untilMs && restEndJob?.isActive == true) return
        cancelRestTimer()
        scheduledRestEndMs = untilMs
        restEndJob = serviceScope.launch {
            delay((untilMs - System.currentTimeMillis()).coerceAtLeast(1L))
            scheduledRestEndMs = 0L
            // 定时器只在运行时等待，不唤醒设备。重新核对系统时钟和实际解锁状态。
            recheckScreenUnlockState(startWatchdogIfStillLocked = true, syncBedtime = false)
        }
    }

    private fun cancelRestTimer() {
        restEndJob?.cancel()
        restEndJob = null
        scheduledRestEndMs = 0L
    }

    // ==================== 睡前超时提醒（零轮询单次休眠） ====================

    private fun syncBedtimeScheduler() {
        val cfg = currentConfig
        if (!cfg.canScheduleBedtime(isScreenUnlockedCached)) {
            stopBedtimeScheduler()
            return
        }

        if (bedtimeJob?.isActive == true) {
            bedtimeWakeSignal.trySend(Unit)
            return
        }

        bedtimeJob = serviceScope.launch {
            while (isActive) {
                val configSnapshot = currentConfig
                if (!configSnapshot.canScheduleBedtime(isScreenUnlockedCached)) {
                    break
                }

                val now = Calendar.getInstance()
                val startMin = configSnapshot.bedtimeStartMinute
                val endMin = configSnapshot.bedtimeEndMinute
                val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
                val nightKey = BedtimeSchedule.currentNightKey(now, startMin, endMin)

                if (nightKey != activeBedtimeNightKey) {
                    activeBedtimeNightKey = nightKey
                    snoozeCountTonight = 0
                    TiltMonitorRepository.update { it.copy(bedtimeSnoozeCountTonight = 0) }
                }

                // 1. 还没到目标入睡时间：精准单次休眠到入睡时间点，零轮询耗电
                if (!BedtimeSchedule.isWithinWindow(nowMin, startMin, endMin)) {
                    dismissBedtimeUi()
                    val waitMs = BedtimeSchedule.millisUntilWindowStart(now, startMin, endMin)
                    withTimeoutOrNull(waitMs) { bedtimeWakeSignal.receive() }
                    continue
                }

                // 2. 今晚已点击“有急事暂停至明早”：休眠到守护窗口结束
                if (TiltMonitorRepository.uiState.value.skippedBedtimeNightKey == nightKey) {
                    dismissBedtimeUi()
                    withTimeoutOrNull(15 * 60_000L) { bedtimeWakeSignal.receive() }
                    continue
                }

                // 3. 处于“再给我 X 分钟”或“这就去睡 20 秒宽限期”内：单次休眠至到期
                val nowElapsed = SystemClock.elapsedRealtime()
                if (bedtimeSnoozeUntilElapsedMs > nowElapsed) {
                    val remain = bedtimeSnoozeUntilElapsedMs - nowElapsed
                    withTimeoutOrNull(remain) { bedtimeWakeSignal.receive() }
                    continue
                }

                // 4. 触发前再次实时校验确实处于亮屏解锁态
                val liveUnlocked = isScreenActiveAndUnlockedLive()
                isScreenUnlockedCached = liveUnlocked
                if (!liveUnlocked) {
                    evaluateScreenLockPolicy()
                    break
                }

                // 5. 已超时且仍在玩手机：舒缓双脉冲震动 + 深色护眼反思卡片（无权限自动降级为系统通知）
                presentBedtimeReminder(nowMin, configSnapshot)

                // 等待用户点按钮（或若通知被划掉，3 分钟后温和复查一次）
                withTimeoutOrNull(3 * 60_000L) { bedtimeWakeSignal.receive() }
            }
        }
    }

    private fun presentBedtimeReminder(nowMinute: Int, cfg: TiltConfig) {
        if (bedtimePromptActive && bedtimeOverlayController.isShowing) return
        bedtimePromptActive = true

        if (cfg.bedtimeVibrateEnabled) {
            // 睡前双脉冲已接管马达，翻面或进入躺卧模式不得打断它。
            tiltPulseActive = false
            VibrationHelper.vibrateBedtimeGentle(vibrator)
        }

        val pastMin = BedtimeSchedule.minutesPastBedtime(nowMinute, cfg.bedtimeStartMinute, cfg.bedtimeEndMinute)
        val nowStr = BedtimeSchedule.formatMinuteOfDay(nowMinute)
        val headline = if (pastMin <= 0) {
            "已经 $nowStr 了，到你设定的睡觉时间了"
        } else {
            "现在 $nowStr · 已超过睡觉时间 ${pastMin} 分钟"
        }
        val prompt = BedtimeSchedule.promptForSnoozeCount(snoozeCountTonight)
        val cooldownSec = BedtimeSchedule.snoozeCooldownSeconds(snoozeCountTonight)

        val shownOverlay = bedtimeOverlayController.show(
            timeHeadline = headline,
            reflectionPrompt = prompt,
            snoozeMinutes = cfg.bedtimeSnoozeMinutes,
            cooldownSeconds = cooldownSec,
            isPreview = false,
            callbacks = object : BedtimeOverlayController.Callbacks {
                override fun onSleepNow() = handleBedtimeSleepNow()
                override fun onSnooze() = handleBedtimeSnooze()
                override fun onSkipTonight() = handleBedtimeSkipTonight()
            }
        )

        if (!shownOverlay) {
            postBedtimeFallbackNotification(headline, prompt, cfg.bedtimeSnoozeMinutes)
        }
    }

    private fun handleBedtimeSleepNow() {
        dismissBedtimeUi()
        // 给 20 秒宽限时间去息屏放下手机；若 20 秒后依然亮屏在刷，会再次温柔提醒
        bedtimeSnoozeUntilElapsedMs = SystemClock.elapsedRealtime() + 20_000L
        bedtimeWakeSignal.trySend(Unit)
    }

    private fun handleBedtimeSnooze() {
        dismissBedtimeUi()
        snoozeCountTonight += 1
        TiltMonitorRepository.update { it.copy(bedtimeSnoozeCountTonight = snoozeCountTonight) }
        bedtimeSnoozeUntilElapsedMs =
            SystemClock.elapsedRealtime() + currentConfig.bedtimeSnoozeMinutes * 60_000L
        bedtimeWakeSignal.trySend(Unit)
    }

    private fun handleBedtimeSkipTonight() {
        dismissBedtimeUi()
        val now = Calendar.getInstance()
        val nightKey = BedtimeSchedule.currentNightKey(
            now,
            currentConfig.bedtimeStartMinute,
            currentConfig.bedtimeEndMinute
        )
        TiltMonitorRepository.setSkippedBedtimeNight(this, nightKey)
        bedtimeWakeSignal.trySend(Unit)
    }

    private fun dismissBedtimeUi() {
        bedtimePromptActive = false
        bedtimeOverlayController.hide()
        notificationManager.cancel(BEDTIME_NOTIFICATION_ID)
    }

    private fun stopBedtimeScheduler() {
        bedtimeJob?.cancel()
        bedtimeJob = null
        dismissBedtimeUi()
    }

    private fun postBedtimeFallbackNotification(
        headline: String,
        prompt: String,
        snoozeMinutes: Int
    ) {
        val sleepIntent = PendingIntent.getService(
            this,
            10,
            Intent(this, TiltMonitorService::class.java).apply { action = ACTION_BEDTIME_SLEEP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val snoozeIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, TiltMonitorService::class.java).apply { action = ACTION_BEDTIME_SNOOZE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val skipIntent = PendingIntent.getService(
            this,
            12,
            Intent(this, TiltMonitorService::class.java).apply { action = ACTION_BEDTIME_SKIP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notif = NotificationCompat.Builder(this, BEDTIME_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("🌙 $headline")
            .setContentText(prompt)
            .setStyle(NotificationCompat.BigTextStyle().bigText(prompt))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .addAction(0, "好，这就去睡", sleepIntent)
            .addAction(0, "再给${snoozeMinutes}分钟", snoozeIntent)
            .addAction(0, "今晚暂停", skipIntent)
            .build()

        notificationManager.notify(BEDTIME_NOTIFICATION_ID, notif)
    }

    // ==================== 45° 姿势传感器监测 ====================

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
            sensorGeneration++
        }
    }

    private fun syncOverlayVisibility() {
        val shouldShow = activeSensor != null &&
            isScreenUnlockedCached &&
            currentConfig.enableFloatingOverlay &&
            Settings.canDrawOverlays(this)

        if (shouldShow) {
            overlayController.showIfPermitted()
            overlayVisibleFlag = overlayController.isShowing
            if (overlayVisibleFlag && currentConfig.restUntilMs > 0L) {
                overlayController.showRest(currentConfig.restUntilMs)
            } else if (overlayVisibleFlag) {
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
        val generation = sensorGeneration
        if (currentConfig.restUntilMs > 0L || (currentConfig.onlyWhenScreenUnlocked && !isScreenUnlockedCached)) {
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
            if (!isSensorRegistered || generation != sensorGeneration) return@post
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
                // 即使批量回调的主线程消息尚在排队，也按最新朝向决定是否发出本次震动。
                if (!isSensorRegistered || currentConfig.restUntilMs > 0L || !latestState.shouldVibrate) {
                    return@launch
                }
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
                tiltPulseActive = false

                runSmartCountdown(
                    targetDurationProvider = {
                        (currentConfig.vibrationIntervalMs - visualPulseMs).coerceAtLeast(100L)
                    },
                    status = VibrationStatus.WAITING_NEXT
                )
            }
        }
    }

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
                withTimeoutOrNull(remaining) { countdownWakeSignal.receive() }
            }
        }
    }

    private fun triggerReliableVibration(durationMs: Long, inBackground: Boolean) {
        tiltPulseActive = VibrationHelper.vibrateOnce(vibrator, durationMs)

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
        if (tiltPulseActive) {
            vibrator.cancel()
            tiltPulseActive = false
        }
        if (wasActive) notificationManager.cancel(PULSE_NOTIFICATION_ID)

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
        cancelRestTimer()
        stopVibrationLoop(VibrationStatus.OFF)
        stopBedtimeScheduler()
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

        val bedtimeChannel = NotificationChannel(
            BEDTIME_CHANNEL_ID,
            "睡前超时温柔提醒",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "超过设定的睡觉时间仍在玩手机时的横幅提醒（无悬浮窗权限时自动启用）"
            setSound(null, null)
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 140L, 140L, 220L)
            setShowBadge(false)
        }

        notificationManager.createNotificationChannel(ongoingChannel)
        notificationManager.createNotificationChannel(pulseChannel)
        notificationManager.createNotificationChannel(bedtimeChannel)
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
            content = if (cfg.restUntilMs > 0L) "解锁后自动检查躺卧模式是否到期" else "解锁亮屏后将自动恢复监测"
        } else if (cfg.restUntilMs > 0L) {
            title = "躺卧模式 · 倾斜提醒暂停至 ${RestDuration.formatTime(cfg.restUntilMs)}"
            content = if (cfg.bedtimeEnabled) "睡前提醒仍按原设置执行 · 点按管理" else "睡前提醒未开启 · 点按管理"
        } else {
            val intervalSec = String.format(Locale.US, "%.1f", cfg.vibrationIntervalMs / 1000f)
            val hintText = if (state.shouldVibrate) "每 ${intervalSec} 秒震动一次" else "不要震动"
            val bedtimeSuffix = if (cfg.bedtimeEnabled) {
                " · 睡前 ${BedtimeSchedule.formatMinuteOfDay(cfg.bedtimeStartMinute)}"
            } else {
                ""
            }
            title = "倾斜监测运行中 · $hintText"
            content = "当前姿态：${state.displayTitle}（触发区 ${cfg.alertMinAngle.toInt()}°~${cfg.alertMaxAngle.toInt()}°$bedtimeSuffix）"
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
        private const val BEDTIME_CHANNEL_ID = "bedtime_reminder_v1"
        private const val NOTIFICATION_ID = 1001
        private const val PULSE_NOTIFICATION_ID = 1002
        private const val BEDTIME_NOTIFICATION_ID = 1003

        private const val ACTION_START = "com.example.tiltalert.ACTION_START"
        private const val ACTION_STOP = "com.example.tiltalert.ACTION_STOP"
        private const val ACTION_BEDTIME_SLEEP = "com.example.tiltalert.ACTION_BEDTIME_SLEEP"
        private const val ACTION_BEDTIME_SNOOZE = "com.example.tiltalert.ACTION_BEDTIME_SNOOZE"
        private const val ACTION_BEDTIME_SKIP = "com.example.tiltalert.ACTION_BEDTIME_SKIP"
        private const val ACTION_BEDTIME_RESUME_TONIGHT = "com.example.tiltalert.ACTION_BEDTIME_RESUME_TONIGHT"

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

        fun resumeBedtimeTonight(context: Context) {
            val intent = Intent(context, TiltMonitorService::class.java).apply {
                action = ACTION_BEDTIME_RESUME_TONIGHT
            }
            if (TiltMonitorRepository.uiState.value.isMonitoring) {
                context.startService(intent)
            } else {
                TiltMonitorRepository.setSkippedBedtimeNight(context, 0L)
            }
        }
    }
}
