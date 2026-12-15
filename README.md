# TiltAlert（倾斜角度提醒）

TiltAlert 是一款轻量的 Android 姿态与睡前提醒工具。屏幕朝上、倾斜约 **45°** 时，默认每 3 秒震动一次。竖直、平放或屏幕朝下时，倾斜震动自动暂停。侧躺时也可以手动暂停，睡前提醒按原设置执行。

> A lightweight Android app with separate tilt and bedtime reminders. Face-down use automatically silences tilt alerts. A timed rest mode covers other positions, including lying on your side.

## 躺卧模式

1. 打开应用，点「开启后台倾斜监测」。需要睡前提醒时，另行打开「睡前超时提醒」并设定时间。
2. 仰躺时，如果屏幕朝下，应用会自动暂停倾斜震动。翻回朝上后，仍要在设定角度内稳定 1 秒才会重新震动。应用只判断手机朝向，无法确认人体姿势。
3. 侧躺时，在首页「躺卧模式」点「选择时长」，也可以点按悬浮胶囊。可选 30 分钟、1 小时或下一次睡前守护结束时间（默认 05:00）。例如凌晨 01:00 选择整夜暂停，会在当天 05:00 恢复。按住胶囊拖动仍可调整位置。
4. 手动躺卧模式会停止角度采样，保留已开启的睡前提醒。可在首页提前结束，或点按胶囊调整时长。使用默认亮屏设置时，锁屏会暂停两种提醒，解锁再检查是否到期。

首页入口无需悬浮窗权限。躺卧模式不新增权限，不使用摄像头。

---

## 核心特性

- **横竖屏通用的精准角度检测**
  - 优先调用系统融合重力传感器 `Sensor.TYPE_GRAVITY`（陀螺仪 + 加速度计融合，抗手抖），兼容回退 `Sensor.TYPE_ACCELEROMETER`。
  - 通过 `acos(|gz| / |g|)` 计算屏幕相对水平面的夹角，竖屏刷短视频、横屏打游戏都能准确识别：
    - **倾斜触发区（默认 `35° ~ 55°`）**：结合 `gz` 的正负区分屏幕朝上和朝下。仅朝上且稳定超过 1 秒后按设定间隔（默认 `3.0 秒`）震动提醒，内置 `±3°` 迟滞防抖避免边界反复跳变。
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

在 Android 8.0+（API 26+）手机上下载 **[TiltAlert-v2.3.apk](https://github.com/solomon-8/tilt-alert/releases/download/v2.3/TiltAlert-v2.3.apk)**，其他版本见 [Releases](../../releases)。

> v2.3 沿用 v2.0、v2.1 及初版 v2.2 的签名。GitHub Actions 后来替换的 v2.2 使用了不同签名。如果系统提示签名冲突，请先截图保存原有设置，再卸载旧版并安装 v2.3。卸载会清除本地设置。

> 若在国产定制系统（HyperOS / ColorOS / OriginOS / HarmonyOS）切到其他 App 时后台被冻结，建议在 App 主界面一键开启 **「忽略电池优化」**，并按需打开 **「悬浮状态小胶囊」**。

---

## 本地编译

环境要求：JDK 17、Android SDK 34（Build-Tools 34.0.0）。

```bash
# 运行单元测试并构建 R8 裁剪优化版 APK
./gradlew testReleaseUnitTest assembleRelease
```

编译产物位于 `app/build/outputs/apk/release/app-release.apk`。也可以使用辅助脚本 `./build.sh`（支持自动探测 macOS Homebrew JDK 17 与 Android CLI Tools 路径）。

本地构建使用当前机器的 Android 调试签名。不同机器上的签名通常不同。CI 会检查发布证书，签名不匹配的包仅保留为测试产物，不会替换 GitHub Release 附件。

---

## 项目结构

```text
app/src/main/java/com/example/tiltalert/
├── TiltDetector.kt              # 纯 Kotlin 角度计算、时间常数自适应滤波与迟滞状态机
├── RestMode.kt                  # 手动暂停时长及跨午夜恢复时刻
├── RestModeDialog.kt            # 首页与悬浮胶囊共用的躺卧模式菜单
├── BedtimeSchedule.kt           # 纯 Kotlin 跨午夜睡前时间窗口、夜次标识与冷静期计算
├── TiltMonitorService.kt        # 低功耗前台服务（后台传感器线程、FIFO 批处理、零轮询睡前调度）
├── VibrationHelper.kt           # Android 8~14+ 高可靠 USAGE_ALARM 震动与舒缓双脉冲封装
├── FloatingOverlayController.kt # 零冗余重绘可拖拽悬浮状态胶囊
├── BedtimeOverlayController.kt  # 深色护眼睡前反思悬浮卡片（含 3 秒冷静倒计时）
└── MainActivity.kt              # 增量 Diff 主界面、参数微调与睡前时间设置
app/src/test/java/com/example/tiltalert/
├── TiltDetectorTest.kt          # 角度分类、迟滞防抖、动态配置与自适应滤波单元测试
├── RestModeTest.kt              # 计时、睡前提醒独立性、锁屏与到期恢复
└── BedtimeScheduleTest.kt       # 跨午夜睡前窗口、超时分钟数、夜次连续性与冷静期单元测试
```

## License

[MIT](./LICENSE)
