package com.vpsops.console

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

object AutomationScheduler {
    const val ACTION_RUN = "com.vpsops.console.RUN_AUTOMATION"
    const val EXTRA_TASK_ID = "task_id"

    private val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    fun computeNextTriggerMs(task: AutomationTask, nowMs: Long = System.currentTimeMillis()): Long? {
        if (!task.enabled) return null
        val hm = task.timeHm.split(":")
        val hour = hm.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 2
        val min = hm.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0

        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, min)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= nowMs + 5_000L) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }

        if (task.startDate.isNotBlank()) {
            runCatching {
                val startD = dateFmt.parse(task.startDate)
                if (startD != null) {
                    val startCal = Calendar.getInstance().apply {
                        time = startD
                        set(Calendar.HOUR_OF_DAY, hour)
                        set(Calendar.MINUTE, min)
                        set(Calendar.SECOND, 0)
                        set(Calendar.MILLISECOND, 0)
                    }
                    if (cal.timeInMillis < startCal.timeInMillis) {
                        cal.timeInMillis = startCal.timeInMillis
                    }
                }
            }
        }

        if (task.endDate.isNotBlank()) {
            val endCheck = runCatching {
                val endD = dateFmt.parse(task.endDate)
                if (endD != null) {
                    val endCal = Calendar.getInstance().apply {
                        time = endD
                        set(Calendar.HOUR_OF_DAY, 23)
                        set(Calendar.MINUTE, 59)
                        set(Calendar.SECOND, 59)
                        set(Calendar.MILLISECOND, 999)
                    }
                    cal.timeInMillis <= endCal.timeInMillis
                } else true
            }.getOrDefault(true)
            if (!endCheck) return null
        }

        return cal.timeInMillis
    }

    private fun pendingIntent(context: Context, taskId: String): PendingIntent {
        val intent = Intent(context, AutomationReceiver::class.java).apply {
            action = ACTION_RUN
            putExtra(EXTRA_TASK_ID, taskId)
        }
        return PendingIntent.getBroadcast(
            context,
            taskId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun scheduleNext(context: Context, task: AutomationTask): Long? {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingIntent(context, task.id)
        am.cancel(pi)

        val nextMs = computeNextTriggerMs(task) ?: return null
        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.canScheduleExactAlarms() else true
        if (canExact) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextMs, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextMs, pi)
        }
        return nextMs
    }

    fun cancel(context: Context, taskId: String) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pendingIntent(context, taskId))
    }

    fun rescheduleAll(context: Context) {
        val store = HostStore(context)
        val list = store.loadAutomations()
        var dirty = false
        for (i in list.indices) {
            val t = list[i]
            if (t.enabled) {
                val next = scheduleNext(context, t)
                if (next == null) {
                    list[i] = t.copy(enabled = false, lastStatus = "Completed (end date reached)")
                    dirty = true
                }
            }
        }
        if (dirty) store.saveAutomations(list)
    }
}
