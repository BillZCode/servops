package com.vpsops.console

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

class AutomationService : Service() {
    companion object {
        private const val CH_ID = "vps_ops_automation"
        private const val NOTIF_RUNNING_ID = 9001
        const val ACTION_AUTOMATION_UPDATED = "com.vpsops.console.AUTOMATION_UPDATED"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CH_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CH_ID, "Scheduled VPS Automations", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
        }
    }

    private fun buildNotif(title: String, text: String): Notification {
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CH_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return b.setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        val taskId = intent?.getStringExtra(AutomationScheduler.EXTRA_TASK_ID)
        val notif = buildNotif("VPS Ops Automation", "Running scheduled task…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_RUNNING_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_RUNNING_ID, notif)
        }

        if (taskId.isNullOrBlank()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        Thread {
            executeTask(taskId)
            stopSelf(startId)
        }.start()
        return START_NOT_STICKY
    }

    private fun executeTask(taskId: String) {
        val store = HostStore(this)
        val tasks = store.loadAutomations()
        val idx = tasks.indexOfFirst { it.id == taskId }
        if (idx < 0) return
        val task = tasks[idx]
        val host = store.loadHosts().firstOrNull { it.id == task.hostId }

        var ok = false
        var summary = ""
        val ssh = SshEngine()
        val agentEngine = AgentEngine(ssh)

        if (host == null) {
            summary = "Target VPS '${task.hostName}' no longer exists."
        } else {
            try {
                if (task.mode == "shell") {
                    val rec = ssh.execCommand(host, task.prompt, 60_000)
                    ok = rec.exitCode == 0
                    summary = listOf(rec.stdout, if (rec.stderr.isNotBlank()) "[stderr]\n${rec.stderr}" else "")
                        .filter { it.isNotBlank() }.joinToString("\n").trim().ifEmpty { "Exit ${rec.exitCode}" }
                } else {
                    val detected = agentEngine.detectAgents(host).getOrDefault(emptyList())
                    val vpsAgent = detected.firstOrNull()
                    val apiCfg = store.loadAgentConfig()
                    val out = agentEngine.startOrResumeLoop(
                        host = host,
                        vpsAgent = vpsAgent,
                        apiConfig = apiCfg,
                        prompt = task.prompt,
                        hostCtx = "${host.name} (${host.user}@${host.host}:${host.port})",
                        cwd = store.loadCwd(host.id),
                        autoExecute = true,
                    )
                    ok = out.status == "completed"
                    summary = out.summary
                }
            } catch (t: Throwable) {
                summary = "Error: ${t.message ?: t.javaClass.simpleName}"
            } finally {
                ssh.invalidate(host.id)
            }
        }

        val now = System.currentTimeMillis()
        val nextMs = AutomationScheduler.scheduleNext(this, task)
        val stillEnabled = task.enabled && nextMs != null
        val statusText = when {
            !stillEnabled && task.enabled -> "Completed (end date reached)"
            ok -> "OK"
            else -> "Failed"
        }

        val latest = store.loadAutomations()
        val li = latest.indexOfFirst { it.id == taskId }
        if (li >= 0) {
            latest[li] = latest[li].copy(
                enabled = stillEnabled,
                lastRunMs = now,
                lastStatus = statusText,
                lastSummary = summary.take(2000),
            )
            store.saveAutomations(latest)
        }

        store.appendAutomationLog(
            AutomationRunLog(
                id = "$now",
                taskId = task.id,
                taskName = task.name,
                hostName = task.hostName,
                tsMs = now,
                ok = ok,
                summary = summary,
            )
        )

        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(
            task.id.hashCode(),
            buildNotif("${task.name} ($statusText)", summary.take(240)),
        )
        sendBroadcast(Intent(ACTION_AUTOMATION_UPDATED).setPackage(packageName))
    }
}
