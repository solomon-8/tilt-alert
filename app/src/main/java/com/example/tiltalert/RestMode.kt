package com.example.tiltalert

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 固定时长按实际经过的分钟计。整夜暂停使用下一次守护结束时刻，凌晨开启也能在当天恢复。 */
enum class RestDuration {
    HALF_HOUR, ONE_HOUR, UNTIL_MORNING;

    fun endAt(now: ZonedDateTime, bedtimeEndMinute: Int): ZonedDateTime = when (this) {
        HALF_HOUR -> now.plusMinutes(30)
        ONE_HOUR -> now.plusHours(1)
        UNTIL_MORNING -> {
            val time = LocalTime.ofSecondOfDay(bedtimeEndMinute * 60L)
            val today = now.toLocalDate()
            val end = today.atTime(time).atZone(now.zone)
            if (end.isAfter(now)) end else today.plusDays(1).atTime(time).atZone(now.zone)
        }
    }

    companion object {
        private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
        private val dateAndTime = DateTimeFormatter.ofPattern("M月d日 HH:mm", Locale.CHINA)

        fun formatTime(untilMs: Long): String =
            clock.format(Instant.ofEpochMilli(untilMs).atZone(ZoneId.systemDefault()))

        fun formatDeadline(untilMs: Long): String =
            dateAndTime.format(Instant.ofEpochMilli(untilMs).atZone(ZoneId.systemDefault()))
    }
}
