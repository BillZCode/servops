package com.vpsops.console

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

class AutomationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                AutomationScheduler.rescheduleAll(context)
            }
            AutomationScheduler.ACTION_RUN -> {
                val taskId = intent.getStringExtra(AutomationScheduler.EXTRA_TASK_ID) ?: return
                val svcIntent = Intent(context, AutomationService::class.java).apply {
                    putExtra(AutomationScheduler.EXTRA_TASK_ID, taskId)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(svcIntent)
                } else {
                    context.startService(svcIntent)
                }
            }
        }
    }
}
