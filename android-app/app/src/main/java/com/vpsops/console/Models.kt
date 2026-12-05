package com.vpsops.console

import java.util.Locale
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

data class VpsHost(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 22,
    val user: String = "root",
    val authType: String = "password", // "password" | "key"
    val password: String = "",
    val privateKeyPem: String = "",
    val passphrase: String = "",
)

data class TaskPreset(
    val id: String,
    val name: String,
    val cmd: String,
)

data class AgentApiConfig(
    val provider: String = "anthropic", // "anthropic" | "openai" | "gemini" | "openai_compatible"
    val model: String = "claude-opus-5-5",
    val apiKey: String = "",
    val baseUrl: String = "",
)

data class DetectedVpsAgent(
    val id: String,
    val kind: String, // "ollama_api" | "openai_local" | "cli"
    val label: String,
    val binary: String,
    val path: String = "",
    val endpoint: String = "",
    val models: List<String> = emptyList(),
    val selectedModel: String = "",
)

data class AgentStep(
    val step: Int,
    val reason: String,
    val cmd: String,
    val exitCode: Int,
    val durationMs: Long,
    val output: String,
)

data class AgentChatItem(
    val id: String,
    val role: String, // "user" | "assistant" | "system"
    val text: String,
    val steps: List<AgentStep> = emptyList(),
    val tsMs: Long = System.currentTimeMillis(),
)

data class AutomationTask(
    val id: String,
    val name: String,
    val hostId: String,
    val hostName: String,
    val prompt: String,
    val mode: String = "agent", // "agent" | "shell"
    val timeHm: String = "02:00", // HH:mm
    val startDate: String = "", // yyyy-MM-dd
    val endDate: String = "", // yyyy-MM-dd or "" for indefinitely
    val enabled: Boolean = true,
    val lastRunMs: Long = 0L,
    val lastStatus: String = "Scheduled",
    val lastSummary: String = "",
)

data class AutomationRunLog(
    val id: String,
    val taskId: String,
    val taskName: String,
    val hostName: String,
    val tsMs: Long,
    val ok: Boolean,
    val summary: String,
)

data class UserSession(
    val token: String,
    val username: String,
    val email: String,
    val role: String = "operator",
)

data class ExecRecord(
    val id: String,
    val tsMs: Long,
    val hostId: String,
    val cmd: String,
    val exitCode: Int,
    val durationMs: Long,
    val stdout: String,
    val stderr: String,
)

data class MetricPoint(
    val tsSec: Double,
    val cpuPct: Float,
    val cpuUser: Float,
    val cpuSys: Float,
    val cpuIowait: Float,
    val memPct: Float,
    val load1: Float,
    val netRxBps: Float,
    val netTxBps: Float,
)

data class DiskInfo(
    val fs: String,
    val mount: String,
    val totalBytes: Long,
    val usedBytes: Long,
    val availBytes: Long,
    val usedPct: Float,
)

data class ProcInfo(
    val pid: String,
    val command: String,
    val cpu: String,
    val mem: String,
    val state: String,
)

data class HostSnapshot(
    val online: Boolean,
    val latencyMs: Long,
    val hostname: String = "",
    val osName: String = "",
    val kernel: String = "",
    val uptimeSec: Double = 0.0,
    val cores: Int = 1,
    val load1: Float = 0f,
    val load5: Float = 0f,
    val load15: Float = 0f,
    val cpuTotal: Float = 0f,
    val cpuUser: Float = 0f,
    val cpuSys: Float = 0f,
    val cpuIowait: Float = 0f,
    val memTotalBytes: Long = 0,
    val memUsedBytes: Long = 0,
    val memPct: Float = 0f,
    val swapTotalBytes: Long = 0,
    val swapUsedBytes: Long = 0,
    val swapPct: Float = 0f,
    val rxBps: Float = 0f,
    val txBps: Float = 0f,
    val ifaceCount: Int = 0,
    val disks: List<DiskInfo> = emptyList(),
    val procs: List<ProcInfo> = emptyList(),
    val ports: List<String> = emptyList(),
    val error: String = "",
)

object Fmt {
    fun bytes(b: Long): String {
        if (b <= 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val idx = minOf(units.size - 1, floor(log10(b.toDouble()) / log10(1024.0)).toInt())
        val v = b.toDouble() / 1024.0.pow(idx)
        return if (v >= 100) "${v.toInt()} ${units[idx]}"
        else String.format(Locale.US, "%.1f %s", v, units[idx])
    }

    fun rate(bps: Float): String {
        if (bps <= 0f) return "0 B/s"
        return "${bytes(bps.toLong())}/s"
    }

    fun uptime(sec: Double): String {
        if (sec <= 0.0) return "—"
        val total = sec.toLong()
        val d = total / 86400
        val h = (total % 86400) / 3600
        val m = (total % 3600) / 60
        return when {
            d > 0 -> "${d}d ${h}h"
            h > 0 -> "${h}h ${m}m"
            else -> "${m}m"
        }
    }
}

val DEFAULT_TASK_PRESETS = listOf(
    TaskPreset("sys", "System & Memory", "uname -a && uptime && free -h"),
    TaskPreset("df", "Disk Usage (df -h)", "df -hT -x tmpfs -x devtmpfs"),
    TaskPreset("top", "Top CPU Processes", "ps aux --sort=-%cpu | head -n 15"),
    TaskPreset("ports", "Listening Ports", "ss -tulnp 2>/dev/null || netstat -tulnp 2>/dev/null"),
    TaskPreset("systemd", "Failed Systemd Units", "systemctl --failed --no-pager 2>/dev/null || echo 'no systemd'"),
    TaskPreset("logs", "System Logs (40 lines)", "journalctl -n 40 --no-pager 2>/dev/null || tail -n 40 /var/log/syslog 2>/dev/null"),
    TaskPreset("docker", "Docker Containers", "docker ps -a --format 'table {{.Names}}\\t{{.Status}}\\t{{.Ports}}' 2>/dev/null || echo 'no docker'"),
)
