# TiltAlert（倾斜角度提醒）

一款轻量、超低功耗的 Android 原生（Kotlin）护颈/姿态提醒工具：当你倾斜约 **45°** 低头玩手机时定时震动提醒；当你把手机竖直举起到接近 **90°**，或者完全躺平（**0° 平放 / 180° 反扣**）时立刻停止震动并明确提示“不要震动”。

> A lightweight, ultra-low-power native Android (Kotlin) posture reminder app that vibrates periodically when you hold your phone around a 45° tilt angle, and stops immediately when upright (~90°), lying flat (0° / 180°), or screen-locked.

---

## 核心特性

- **横竖屏通用的精准角度检测**
  - 优先调用系统融合重力传感器 `Sensor.TYPE_GRAVITY`（陀螺仪 + 加速度计融合，抗手抖），兼容回退 `Sensor.TYPE_ACCELEROMETER`。
  - 通过 `acos(|gz| / |g|)` 计算屏幕相对水平面的夹角，竖屏刷短视频、横屏打游戏都能准确识别：
    - **倾斜触发区（默认 `35° ~ 55°`）**：稳定超过 1 秒后按设定间隔（默认 `3.0 秒`）震动提醒，内置 `±3°` 迟滞防抖避免边界反复跳变。
    - **竖直 / 接近 `90°`（`≥ 75°`）**：立即停止震动并显示“不要震动”。
    - **完全躺平（`0°` 正面平放或 `180°` 反扣，`≤ 15°`）**：立即停止震动并显示“不要震动”。
- **实时可视化与热更新微调**
  - 主界面自带实时角度读数与 4 态震动指示灯（正在震动 / 倒计时等待 / 防误触缓冲 / 未震动）。
  - 滑动条实时调节**触发角度范围（20° ~ 70°）**、**震动间隔（1.0s ~ 10.0s）**、**单次震动时长（50ms ~ 500ms）**，拖动立即生效并自动持久化。
  - 内置「测试震动」按钮一键验证马达反馈。
- **跨 App 后台可靠震动 & 锁屏零功耗**
  - **仅亮屏解锁时震动（默认开启）**：息屏或锁屏放口袋时自动注销传感器、隐藏悬浮窗、取消所有定时协程且不持有 `WakeLock`，接近零耗电；解锁后自动恢复。
  - **Android 13/14+ 高可靠震动**：采用 `VibrationAttributes.USAGE_ALARM` + 后台静音通知震动通道兜底，并可选开启**可拖拽悬浮状态小胶囊**（实时显示角度且防止国产 ROM 冻结后台）。
- **睡前超时温柔劝退（防熬夜）**
  - 自定义「目标入睡时间」与「次日结束守护时间」（自动处理跨午夜，如 `23:30 ~ 05:00`）。
  - 超过入睡时间仍在亮屏玩手机时，触发舒缓双脉冲震动并弹出**深色护眼悬浮反思卡片**（无悬浮窗权限时自动降级为系统顶部横幅通知）：
    - 「好，这就去睡」：收起提醒并给 20 秒息屏缓冲；
    - 「再给我 5 分钟」：连续推迟时自动启用 **3 秒冷静倒计时**，打破无意识刷手机惯性；
    - 「今晚确有急事，暂停至明早」：保留克制逃生口，明晚自动恢复；
    - 支持一键**预览睡前弹窗**，且锁屏时零定时唤醒、零耗电。
- **极致轻量化与性能优化**
  - **安装包仅 ~1.4 MB**（单 DEX 1.40 MB，开启 R8 全量代码压缩、资源裁剪与 ART Baseline Profile）。
  - 独立低优先级后台传感器线程 + 前后台自适应双采样率（前台 15Hz 丝滑，后台 5Hz + 400ms Sensor Hub FIFO 硬件批处理）。
  - 后台零轮询休眠、事件驱动缓存亮屏状态（消除高频 Binder IPC）、零堆分配数学热路径与 UI 增量 Diff 渲染。

---

## 直接安装

前往本仓库的 **[Releases](../../releases)** 页面下载最新的 `TiltAlert-v2.2.apk` 直接安装到 Android 8.0+（API 26+）手机即可。

> 若在国产定制系统（HyperOS / ColorOS / OriginOS / HarmonyOS）切到其他 App 时后台被冻结，建议在 App 主界面一键开启 **「忽略电池优化」**，并按需打开 **「悬浮状态小胶囊」**。

---

## 本地编译

环境要求：JDK 17、Android SDK 34（Build-Tools 34.0.0）。

```bash
# 运行单元测试并构建 R8 裁剪优化版 APK
./gradlew testReleaseUnitTest assembleRelease
```

编译产物位于 `app/build/outputs/apk/release/app-release.apk`。也可以使用辅助脚本 `./build.sh`（支持自动探测 macOS Homebrew JDK 17 与 Android CLI Tools 路径）。

---

## 项目结构

```text
app/src/main/java/com/example/tiltalert/
├── TiltDetector.kt              # 纯 Kotlin 角度计算、时间常数自适应滤波与迟滞状态机
├── BedtimeSchedule.kt           # 纯 Kotlin 跨午夜睡前时间窗口、夜次标识与冷静期计算
├── TiltMonitorService.kt        # 低功耗前台服务（后台传感器线程、FIFO 批处理、零轮询睡前调度）
├── VibrationHelper.kt           # Android 8~14+ 高可靠 USAGE_ALARM 震动与舒缓双脉冲封装
├── FloatingOverlayController.kt # 零冗余重绘可拖拽悬浮状态胶囊
├── BedtimeOverlayController.kt  # 深色护眼睡前反思悬浮卡片（含 3 秒冷静倒计时）
└── MainActivity.kt              # 增量 Diff 主界面、参数微调与睡前时间设置
app/src/test/java/com/example/tiltalert/
├── TiltDetectorTest.kt          # 角度分类、迟滞防抖、动态配置与自适应滤波单元测试
└── BedtimeScheduleTest.kt       # 跨午夜睡前窗口、超时分钟数、夜次连续性与冷静期单元测试
```

## License

[MIT](./LICENSE)
