package com.example.tiltalert

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime

class RestModeTest {
    private val evening = ZonedDateTime.parse("2026-12-31T23:47:19.250+08:00")
    private val end = 5 * 60

    @Test
    fun fixedDurationsRetainSecondsAndCrossMidnight() {
        val half = RestDuration.HALF_HOUR.endAt(evening, end)
        val hour = RestDuration.ONE_HOUR.endAt(evening, end)
        assertEquals(evening.plusMinutes(30), half)
        assertEquals(evening.plusMinutes(60), hour)
    }

    @Test
    fun eveningAndAfterMidnightShareTheSameMorning() {
        val expected = ZonedDateTime.parse("2027-01-01T05:00:00+08:00")
        for (now in listOf(evening, evening.plusHours(2), expected.minusNanos(1))) {
            assertEquals(expected, RestDuration.UNTIL_MORNING.endAt(now, end))
        }
        assertEquals(expected.plusDays(1), RestDuration.UNTIL_MORNING.endAt(expected, end))
    }

    @Test
    fun honorsCustomEndAndDoesNotChangeBedtimeWindow() {
        val cfg = TiltConfig(bedtimeEnabled = true, bedtimeEndMinute = 7 * 60 + 15)
        val until = RestDuration.UNTIL_MORNING.endAt(evening, cfg.bedtimeEndMinute)
        assertEquals(ZonedDateTime.parse("2027-01-01T07:15:00+08:00"), until)
        val resting = cfg.copy(restUntilMs = until.toInstant().toEpochMilli())
        assertTrue(resting.canScheduleBedtime(screenUnlocked = true))
        assertTrue(BedtimeSchedule.isWithinWindow(10, resting.bedtimeStartMinute, resting.bedtimeEndMinute))
        assertFalse(resting.copy(bedtimeEnabled = false).canScheduleBedtime(screenUnlocked = true))
    }

    @Test
    fun lockPausesBothAndUnlockRechecksRestDeadline() {
        val cfg = TiltConfig(bedtimeEnabled = true, restUntilMs = 1000L)
        assertEquals(VibrationStatus.PAUSED_REST, cfg.tiltPauseReason(true, 500L))
        assertEquals(VibrationStatus.PAUSED_LOCKED, cfg.tiltPauseReason(false, 800L))
        assertFalse(cfg.canScheduleBedtime(screenUnlocked = false))
        assertEquals(VibrationStatus.PAUSED_REST, cfg.tiltPauseReason(true, 999L))
        assertTrue(cfg.canScheduleBedtime(screenUnlocked = true))
        assertEquals(VibrationStatus.PAUSED_LOCKED, cfg.tiltPauseReason(false, 1000L))
        assertNull(cfg.tiltPauseReason(true, 1000L))
        assertNull(cfg.tiltPauseReason(true, 2000L))
    }

    @Test
    fun earlyExitAndScreenOffOverrideDoNotChangeBedtimeSettings() {
        val cfg = TiltConfig(onlyWhenScreenUnlocked = false, bedtimeEnabled = true, restUntilMs = 1000L)
        assertEquals(VibrationStatus.PAUSED_REST, cfg.tiltPauseReason(false, 150L))
        assertFalse(cfg.canScheduleBedtime(screenUnlocked = false))
        val resumed = cfg.copy(restUntilMs = 0L)
        assertNull(resumed.tiltPauseReason(false, 150L))
        assertTrue(resumed.canScheduleBedtime(screenUnlocked = true))
    }

    @Test
    fun daylightSavingUsesLocalMorningAndActualElapsedDuration() {
        val beforeJump = ZonedDateTime.of(2026, 3, 8, 1, 45, 0, 0, ZoneId.of("America/Los_Angeles"))
        val morning = RestDuration.UNTIL_MORNING.endAt(beforeJump, end)
        assertEquals(5, morning.hour)
        assertEquals(135, Duration.between(beforeJump, morning).toMinutes())
        val hour = RestDuration.ONE_HOUR.endAt(beforeJump, end)
        assertEquals(3, hour.hour)
        assertEquals(60, Duration.between(beforeJump, hour).toMinutes())
    }
}
