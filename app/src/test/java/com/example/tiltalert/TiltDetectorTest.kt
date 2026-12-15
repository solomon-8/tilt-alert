package com.example.tiltalert

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class TiltDetectorTest {

    private val g = 9.81f

    private fun detectorNoSmoothing(): TiltDetector {
        return TiltDetector(TiltConfig(smoothingAlpha = 1.0f))
    }

    private fun gravityAtTilt(tiltFromHorizontalDeg: Double, faceDown: Boolean = false): Triple<Float, Float, Float> {
        val rad = Math.toRadians(tiltFromHorizontalDeg)
        val gy = (g * sin(rad)).toFloat()
        val gzSign = if (faceDown) -1f else 1f
        val gz = (gzSign * g * cos(rad)).toFloat()
        return Triple(0f, gy, gz)
    }

    @Test
    fun tilt45DegreesPortrait_triggersVibrationAlert() {
        val detector = detectorNoSmoothing()
        val (gx, gy, gz) = gravityAtTilt(45.0)
        val reading = detector.update(gx, gy, gz)

        assertNotNull(reading)
        assertEquals(PostureState.TILT_45_ALERT, reading!!.state)
        assertTrue(reading.state.shouldVibrate)
        assertEquals(45f, reading.tiltFromHorizontalDeg, 0.5f)
    }

    @Test
    fun tilt45DegreesLandscape_triggersVibrationAlert() {
        val detector = detectorNoSmoothing()
        val rad = Math.toRadians(45.0)
        val reading = detector.update((g * sin(rad)).toFloat(), 0f, (g * cos(rad)).toFloat())

        assertNotNull(reading)
        assertEquals(PostureState.TILT_45_ALERT, reading!!.state)
        assertTrue(reading.state.shouldVibrate)
    }

    @Test
    fun mirrored45Degrees_suppressesOnlyFaceDownInPortraitAndLandscape() {
        val (x, y, z) = gravityAtTilt(45.0)
        for ((gx, gy) in listOf(x to y, y to x, x to -y, -y to x)) {
            val detector = TiltDetector()
            val up = detector.update(gx, gy, z)!!
            val down = detector.update(gx, gy, -z)!!
            assertEquals(up.tiltFromHorizontalDeg, down.tiltFromHorizontalDeg, 0.01f)
            assertEquals(135f, down.fullAngleDeg, 0.01f)
            assertTrue(up.state.shouldVibrate)
            assertEquals(PostureState.FACE_DOWN, down.state)
            assertFalse(down.state.shouldVibrate)
            assertTrue(detector.update(gx, gy, z)!!.state.shouldVibrate)
        }
    }

    @Test
    fun faceDown_cancelsDuringHysteresisAndDoesNotRearmOutsideRange() {
        val detector = detectorNoSmoothing()
        fun at(angle: Double, down: Boolean): PostureState {
            val (x, y, z) = gravityAtTilt(angle, down)
            return detector.update(x, y, z)!!.state
        }
        assertTrue(at(45.0, false).shouldVibrate)
        assertTrue(at(57.0, false).shouldVibrate)
        assertFalse(at(57.0, true).shouldVibrate)
        assertFalse(at(57.0, false).shouldVibrate)
        assertTrue(at(45.0, false).shouldVibrate)
    }

    @Test
    fun faceDown_neverAlertsEvenWithCustomRangeOrSmoothing() {
        val detector = TiltDetector()
        val (x, y, z) = gravityAtTilt(45.0)
        detector.update(x, y, -z)
        detector.updateConfig(TiltConfig(alertMinAngle = 20f, alertMaxAngle = 70f))
        assertFalse(detector.latestState.shouldVibrate)
        for (angle in 0..90) {
            val (gx, gy, gz) = gravityAtTilt(angle.toDouble(), faceDown = true)
            assertFalse(detector.update(gx, gy, gz, (angle + 1L) * 200_000_000L)!!.state.shouldVibrate)
        }
        detector.reset()
        assertFalse(detector.latestFaceDown)
        assertTrue(detector.update(x, y, z)!!.state.shouldVibrate)
    }

    @Test
    fun upright90AndNear90_doesNotVibrate() {
        val detector = detectorNoSmoothing()

        val vertical90 = detector.update(0f, g, 0f)!!
        assertEquals(PostureState.UPRIGHT, vertical90.state)
        assertFalse(vertical90.state.shouldVibrate)
        assertEquals("不要震动", vertical90.state.vibrationHint)

        val (gx, gy, gz) = gravityAtTilt(80.0)
        val near90 = detector.update(gx, gy, gz)!!
        assertEquals(PostureState.UPRIGHT, near90.state)
        assertFalse(near90.state.shouldVibrate)
    }

    @Test
    fun flat0And180_doesNotVibrate() {
        val detector = detectorNoSmoothing()

        // 正面平放 0°
        val flatUp = detector.update(0f, 0f, g)!!
        assertEquals(PostureState.FLAT, flatUp.state)
        assertFalse(flatUp.state.shouldVibrate)
        assertFalse(flatUp.isFaceDown)

        // 完全反扣躺平 180°
        val flatDown = detector.update(0f, 0f, -g)!!
        assertEquals(PostureState.FLAT, flatDown.state)
        assertFalse(flatDown.state.shouldVibrate)
        assertTrue(flatDown.isFaceDown)
        assertEquals(180f, flatDown.fullAngleDeg, 0.5f)
    }

    @Test
    fun hysteresisPreventsBoundaryFlicker() {
        val detector = detectorNoSmoothing()

        // 进入 45° 区间
        val (gx1, gy1, gz1) = gravityAtTilt(45.0)
        assertEquals(PostureState.TILT_45_ALERT, detector.update(gx1, gy1, gz1)!!.state)

        // 抖动到 57°（仍在 55° + 3° 缓冲内），应保持提醒状态
        val (gx2, gy2, gz2) = gravityAtTilt(57.0)
        assertEquals(PostureState.TILT_45_ALERT, detector.update(gx2, gy2, gz2)!!.state)

        // 超过 58° 后退出提醒状态
        val (gx3, gy3, gz3) = gravityAtTilt(60.0)
        assertEquals(PostureState.NEUTRAL, detector.update(gx3, gy3, gz3)!!.state)
    }

    @Test
    fun updateConfigDynamicallyChangesAlertRange() {
        val detector = detectorNoSmoothing()
        val (gx, gy, gz) = gravityAtTilt(30.0)

        // 默认 35°~55° 下，30° 不触发震动
        assertEquals(PostureState.NEUTRAL, detector.update(gx, gy, gz)!!.state)

        // 动态调宽角度范围为 25°~60° 后，30° 立即进入触发状态
        detector.updateConfig(
            TiltConfig(
                alertMinAngle = 25f,
                alertMaxAngle = 60f,
                smoothingAlpha = 1.0f
            )
        )
        val updated = detector.update(gx, gy, gz)!!
        assertEquals(PostureState.TILT_45_ALERT, updated.state)
        assertTrue(updated.state.shouldVibrate)
    }

    @Test
    fun timeConstantSmoothingConvergesConsistentlyAcrossSamplingRates() {
        // 模拟从平放 0° 迅速抬到 45°，对比前台 15Hz (66ms) 与后台 5Hz (200ms) 在 600ms 后的滤波结果应基本一致
        val fastDetector = TiltDetector(TiltConfig(smoothingAlpha = 0.25f, smoothingTimeConstantMs = 220f))
        val slowDetector = TiltDetector(TiltConfig(smoothingAlpha = 0.25f, smoothingTimeConstantMs = 220f))

        val (gx0, gy0, gz0) = gravityAtTilt(0.0)
        val (gx45, gy45, gz45) = gravityAtTilt(45.0)

        fastDetector.updateInPlace(gx0, gy0, gz0, timestampNs = 1_000_000_000L)
        slowDetector.updateInPlace(gx0, gy0, gz0, timestampNs = 1_000_000_000L)

        // 经过 600ms：前台 9 帧 (~66.7ms/帧)，后台 3 帧 (200ms/帧)
        for (i in 1..9) {
            val ts = 1_000_000_000L + i * 66_666_667L
            fastDetector.updateInPlace(gx45, gy45, gz45, timestampNs = ts)
        }
        for (i in 1..3) {
            val ts = 1_000_000_000L + i * 200_000_000L
            slowDetector.updateInPlace(gx45, gy45, gz45, timestampNs = ts)
        }

        // 两者都应已平滑收敛至 ~42° 并进入 45° 触发态，且差值 < 1.5°
        assertEquals(PostureState.TILT_45_ALERT, fastDetector.latestState)
        assertEquals(PostureState.TILT_45_ALERT, slowDetector.latestState)
        assertEquals(fastDetector.latestTiltDeg, slowDetector.latestTiltDeg, 1.5f)
    }
}
