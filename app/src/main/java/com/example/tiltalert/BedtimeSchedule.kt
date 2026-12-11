package com.example.tiltalert

import java.util.Calendar
import java.util.Locale

/**
 * 纯 Kotlin 睡前时间窗口与防熬夜状态计算（无 Android 依赖，便于单元测试）。
 */
object BedtimeSchedule {

    private const val MINUTES_PER_DAY = 24 * 60

    private val REFLECTION_PROMPTS = listOf(
        "现在正在做的事情，真的非得今晚做完、不能先去睡觉吗？",
        "已经推迟过一次啦，再刷几分钟明天会更累哦，现在放下手机好不好？",
        "熬夜透支的是明天的精力。如果只是习惯性滑动，现在就是停下来最好的时机。",
        "夜深了，重要的问题天亮后思路会更清晰，先让眼睛和大脑休息吧。"
    )

    fun formatMinuteOfDay(minuteOfDay: Int): String {
        val safe = ((minuteOfDay % MINUTES_PER_DAY) + MINUTES_PER_DAY) % MINUTES_PER_DAY
        val h = safe / 60
        val m = safe % 60
        return String.format(Locale.US, "%02d:%02d", h, m)
    }

    /**
     * 判断当前分钟数（0..1439）是否处于睡眠守护区间内，自动支持跨午夜（例如 23:30 ~ 次日 05:00）。
     */
    fun isWithinWindow(nowMinuteOfDay: Int, startMinute: Int, endMinute: Int): Boolean {
        if (startMinute == endMinute) return false
        return if (startMinute < endMinute) {
            nowMinuteOfDay in startMinute until endMinute
        } else {
            // 跨午夜：如 23:30 (1410) -> 05:00 (300)
            nowMinuteOfDay >= startMinute || nowMinuteOfDay < endMinute
        }
    }

    /**
     * 计算当前已超过目标入睡时间多少分钟；不在睡眠窗口内时返回 0。
     */
    fun minutesPastBedtime(nowMinuteOfDay: Int, startMinute: Int, endMinute: Int): Int {
        if (!isWithinWindow(nowMinuteOfDay, startMinute, endMinute)) return 0
        return if (nowMinuteOfDay >= startMinute) {
            nowMinuteOfDay - startMinute
        } else {
            (MINUTES_PER_DAY - startMinute) + nowMinuteOfDay
        }
    }

    /**
     * 为当前所处的睡眠窗口生成唯一“今夜标识”（例如 2026-12-10 23:45 与 2026-12-11 01:20 属于同一个夜次），
     * 用于精准控制“今晚暂停至明早”和“今夜累计推迟次数”。
     */
    fun currentNightKey(now: Calendar, startMinute: Int, endMinute: Int): Long {
        val cal = now.clone() as Calendar
        val nowMinute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        // 跨午夜窗口且当前处于凌晨段（如 01:20），归属到前一天的“今夜”
        if (startMinute > endMinute && nowMinute < endMinute) {
            cal.add(Calendar.DAY_OF_YEAR, -1)
        }
        val year = cal.get(Calendar.YEAR).toLong()
        val month = (cal.get(Calendar.MONTH) + 1).toLong()
        val day = cal.get(Calendar.DAY_OF_MONTH).toLong()
        return year * 10000L + month * 100L + day
    }

    /**
     * 计算距离下一次进入睡眠守护窗口的毫秒数（若当前已在窗口内返回 0）。
     * 用于让后台协程一次精准休眠到入睡时间，完全不轮询时钟。
     */
    fun millisUntilWindowStart(now: Calendar, startMinute: Int, endMinute: Int): Long {
        val nowMinute = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        if (isWithinWindow(nowMinute, startMinute, endMinute)) return 0L

        val target = now.clone() as Calendar
        target.set(Calendar.HOUR_OF_DAY, startMinute / 60)
        target.set(Calendar.MINUTE, startMinute % 60)
        target.set(Calendar.SECOND, 0)
        target.set(Calendar.MILLISECOND, 0)

        if (target.timeInMillis <= now.timeInMillis) {
            target.add(Calendar.DAY_OF_YEAR, 1)
        }
        return (target.timeInMillis - now.timeInMillis).coerceAtLeast(1000L)
    }

    /**
     * 根据今夜推迟次数返回温和的反思提示文案。
     */
    fun promptForSnoozeCount(snoozeCount: Int): String {
        val index = snoozeCount.coerceIn(0, REFLECTION_PROMPTS.lastIndex)
        return REFLECTION_PROMPTS[index]
    }

    /**
     * 首次提醒允许直接点击推迟；连续推迟 >= 1 次后增加 3 秒冷静期，避免无意识秒关。
     */
    fun snoozeCooldownSeconds(snoozeCount: Int): Int {
        return if (snoozeCount >= 1) 3 else 0
    }
}
