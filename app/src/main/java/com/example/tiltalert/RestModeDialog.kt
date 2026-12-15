package com.example.tiltalert

import android.content.Context
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.time.ZonedDateTime

/** 页面和悬浮胶囊共用同一组操作。仅胶囊入口需要悬浮窗权限。 */
object RestModeDialog {
    fun create(context: Context, overlay: Boolean): AlertDialog {
        val config = TiltMonitorRepository.config.value
        val now = ZonedDateTime.now()
        val end = RestDuration.UNTIL_MORNING.endAt(now, config.bedtimeEndMinute)
        val day = when {
            end.toLocalDate() == now.toLocalDate() -> "今天"
            end.hour < 12 -> "明早"
            else -> "明天"
        }
        val options = mutableListOf(
            context.getString(R.string.rest_half_hour),
            context.getString(R.string.rest_one_hour),
            context.getString(R.string.rest_morning, day, RestDuration.formatTime(end.toInstant().toEpochMilli()))
        )
        val active = config.restUntilMs > 0L
        if (active) options.add(context.getString(R.string.rest_exit))
        val title = if (active) {
            context.getString(R.string.rest_active_title, RestDuration.formatTime(config.restUntilMs))
        } else {
            context.getString(R.string.rest_options_title)
        }
        val themed = if (overlay) {
            ContextThemeWrapper(context, com.google.android.material.R.style.Theme_Material3_Dark_NoActionBar)
        } else context
        val dialog = MaterialAlertDialogBuilder(themed)
            .setTitle(title)
            .setItems(options.toTypedArray()) { _, index ->
                val choice = RestDuration.entries.getOrNull(index)
                val untilMs = when (choice) {
                    null -> 0L
                    // 使用展示时的日期，避免停在选项上跨过截止时刻后误暂停一整天。
                    RestDuration.UNTIL_MORNING -> end.toInstant().toEpochMilli()
                    else -> choice.endAt(ZonedDateTime.now(), config.bedtimeEndMinute).toInstant().toEpochMilli()
                }
                TiltMonitorRepository.setRestUntil(context, untilMs)
            }
            .setNegativeButton(R.string.rest_cancel, null)
            .create()
        if (overlay) dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        return dialog
    }
}
