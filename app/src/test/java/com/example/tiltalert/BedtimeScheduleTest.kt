package com.example.tiltalert

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class BedtimeScheduleTest {

    private fun cal(year: Int, month1Based: Int, day: Int, hour: Int, minute: Int): Calendar {
        return Calendar.getInstance().apply {
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month1Based - 1)
            set(Calendar.DAY_OF_MONTH, day)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
    }

    @Test
    fun overnightWindow_2330To0500_detectsInsideAndOutside() {
        val start = 23 * 60 + 30
        val end = 5 * 60

        assertFalse(BedtimeSchedule.isWithinWindow(23 * 60 + 29, start, end))
        assertTrue(BedtimeSchedule.isWithinWindow(23 * 60 + 30, start, end))
        assertTrue(BedtimeSchedule.isWithinWindow(0, start, end))
        assertTrue(BedtimeSchedule.isWithinWindow(2 * 60 + 15, start, end))
        assertTrue(BedtimeSchedule.isWithinWindow(4 * 60 + 59, start, end))
        assertFalse(BedtimeSchedule.isWithinWindow(5 * 60, start, end))
        assertFalse(BedtimeSchedule.isWithinWindow(14 * 60, start, end))
    }

    @Test
    fun sameDayWindow_0100To0500_detectsCorrectly() {
        val start = 1 * 60
        val end = 5 * 60

        assertFalse(BedtimeSchedule.isWithinWindow(0 * 60 + 59, start, end))
        assertTrue(BedtimeSchedule.isWithinWindow(1 * 60, start, end))
        assertTrue(BedtimeSchedule.isWithinWindow(3 * 60 + 30, start, end))
        assertFalse(BedtimeSchedule.isWithinWindow(5 * 60, start, end))
    }

    @Test
    fun minutesPastBedtime_handlesMidnightWrap() {
        val start = 23 * 60 + 30
        val end = 5 * 60

        assertEquals(0, BedtimeSchedule.minutesPastBedtime(22 * 60, start, end))
        assertEquals(5, BedtimeSchedule.minutesPastBedtime(23 * 60 + 35, start, end))
        assertEquals(45, BedtimeSchedule.minutesPastBedtime(0 * 60 + 15, start, end))
        assertEquals(150, BedtimeSchedule.minutesPastBedtime(2 * 60, start, end))
    }

    @Test
    fun currentNightKey_staysConsistentAcrossMidnight() {
        val start = 23 * 60 + 30
        val end = 5 * 60

        val beforeMidnight = cal(2026, 12, 10, 23, 45)
        val afterMidnight = cal(2026, 12, 11, 1, 20)
        val nextNight = cal(2026, 12, 11, 23, 30)

        val key1 = BedtimeSchedule.currentNightKey(beforeMidnight, start, end)
        val key2 = BedtimeSchedule.currentNightKey(afterMidnight, start, end)
        val key3 = BedtimeSchedule.currentNightKey(nextNight, start, end)

        assertEquals(20261210L, key1)
        assertEquals(key1, key2)
        assertEquals(20261211L, key3)
    }

    @Test
    fun millisUntilWindowStart_computesExactDelay() {
        val start = 23 * 60 + 30
        val end = 5 * 60

        val at2310 = cal(2026, 12, 10, 23, 10)
        assertEquals(20 * 60_000L, BedtimeSchedule.millisUntilWindowStart(at2310, start, end))

        val at2340 = cal(2026, 12, 10, 23, 40)
        assertEquals(0L, BedtimeSchedule.millisUntilWindowStart(at2340, start, end))
    }

    @Test
    fun snoozeCooldown_appliesAfterFirstSnooze() {
        assertEquals(0, BedtimeSchedule.snoozeCooldownSeconds(0))
        assertEquals(3, BedtimeSchedule.snoozeCooldownSeconds(1))
        assertEquals(3, BedtimeSchedule.snoozeCooldownSeconds(3))
    }
}
