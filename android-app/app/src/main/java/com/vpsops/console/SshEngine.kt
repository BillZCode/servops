package com.vpsops.console

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.Security
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class SshEngine {
    companion object {
        init {
            runCatching {
                val cls = Class.forName("net.i2p.crypto.eddsa.EdDSASecurityProvider")
                val prov = cls.getDeclaredConstructor().newInstance() as java.security.Provider
                if (Security.getProvider(prov.name) == null) {
                    Security.addProvider(prov)
                }
            }
        }

        private const val REMOTE_PROBE_CMD = """sh -c '
echo "===SYS==="
hostname 2>/dev/null || uname -n
if [ -r /etc/os-release ]; then . /etc/os-release && printf "%s\n" "${'$'}{PRETTY_NAME:-$(uname -sr)}"; else uname -sr; fi
uname -r
cut -d" " -f1 /proc/uptime 2>/dev/null || echo "0"
nproc 2>/dev/null || grep -c ^processor /proc/cpuinfo 2>/dev/null || echo "1"
cat /proc/loadavg 2>/dev/null || uptime
echo "===CPU==="
awk "/^cpu /{print \$2,\$3,\$4,\$5,\$6,\$7,\$8}" /proc/stat 2>/dev/null
sleep 0.2
awk "/^cpu /{print \$2,\$3,\$4,\$5,\$6,\$7,\$8}" /proc/stat 2>/dev/null
echo "===MEM==="
awk "/^(MemTotal|MemAvailable|MemFree|Buffers|Cached|SwapTotal|SwapFree):/{print \$1,\$2}" /proc/meminfo 2>/dev/null
echo "===DISK==="
df -P -k 2>/dev/null | awk "NR>1 && \$1 ~ /^\// {print \$1,\$2,\$3,\$4,\$5,\$6}"
echo "===NET==="
awk "NR>2 && \$1 !~ /^lo:/ {gsub(/:/,\"\",\$1); print \$1,\$2,\$10}" /proc/net/dev 2>/dev/null
echo "===PS==="
ps -eo pid,comm,%cpu,%mem,stat --sort=-%cpu 2>/dev/null | head -n 12 || ps -eo pid,comm,%cpu,%mem 2>/dev/null | head -n 12
echo "===PORTS==="
ss -tulnH 2>/dev/null | head -n 15 || true
'"""
    }

    private val sessions = ConcurrentHashMap<String, Session>()
    private val prevNet = ConcurrentHashMap<String, Triple<Double, Long, Long>>()
    val history = ConcurrentHashMap<String, MutableList<MetricPoint>>()

    @Synchronized
    fun invalidate(hostId: String) {
        sessions.remove(hostId)?.disconnect()
    }

    @Synchronized
    private fun getOrConnect(host: VpsHost): Session {
        val existing = sessions[host.id]
        if (existing != null && existing.isConnected) {
            return existing
        }
        existing?.disconnect()

        val jsch = JSch()
        if (host.authType == "key" && host.privateKeyPem.isNotBlank()) {
            val passBytes = if (host.passphrase.isNotEmpty()) host.passphrase.toByteArray(StandardCharsets.UTF_8) else null
            jsch.addIdentity(host.id, host.privateKeyPem.toByteArray(StandardCharsets.UTF_8), null, passBytes)
        }

        val session = jsch.getSession(host.user, host.host, host.port)
        if (host.authType == "password") {
            session.setPassword(host.password)
        }
        val cfg = Properties().apply {
            // ponytail: StrictHostKeyChecking=no for zero-friction mobile ops; add KnownHosts TOFU dialog when hardening for untrusted networks
            put("StrictHostKeyChecking", "no")
            put("PreferredAuthentications", if (host.authType == "key") "publickey,keyboard-interactive,password" else "password,keyboard-interactive,publickey")
        }
        session.setConfig(cfg)
        session.serverAliveInterval = 15_000
        session.serverAliveCountMax = 3
        session.connect(8_000)
        sessions[host.id] = session
        return session
    }

    fun execCommand(
        host: VpsHost,
        cmd: String,
        timeoutMs: Long = 20_000,
        cancelFlag: AtomicBoolean? = null,
        onLiveOutput: ((String) -> Unit)? = null,
    ): ExecRecord {
        val t0 = System.currentTimeMillis()
        val session = getOrConnect(host)
        val ch = session.openChannel("exec") as ChannelExec
        ch.setCommand(cmd)
        ch.setInputStream(null)
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        ch.setOutputStream(outBuf)
        ch.setErrStream(errBuf)
        ch.connect(8_000)

        val deadline = System.currentTimeMillis() + timeoutMs
        var lastLen = 0
        var canceled = false
        while (!ch.isClosed && System.currentTimeMillis() < deadline) {
            if (cancelFlag?.get() == true) {
                canceled = true
                break
            }
            if (onLiveOutput != null) {
                val curLen = outBuf.size() + errBuf.size()
                if (curLen > lastLen) {
                    lastLen = curLen
                    val combined = (outBuf.toString("UTF-8") + "\n" + errBuf.toString("UTF-8")).trim()
                    onLiveOutput(combined.takeLast(3000))
                }
            }
            Thread.sleep(60)
        }
        val timedOut = !canceled && !ch.isClosed
        val exitCode = when {
            canceled -> 130
            timedOut -> 124
            else -> ch.exitStatus
        }
        ch.disconnect()
        val duration = System.currentTimeMillis() - t0
        val extraNote = when {
            canceled -> "\n[Stopped by operator]"
            timedOut -> "\n[Timed out after ${timeoutMs / 1000}s]"
            else -> ""
        }
        val stderr = errBuf.toString("UTF-8") + extraNote
        return ExecRecord(
            id = "${System.currentTimeMillis()}",
            tsMs = System.currentTimeMillis(),
            hostId = host.id,
            cmd = cmd,
            exitCode = exitCode,
            durationMs = duration,
            stdout = outBuf.toString("UTF-8"),
            stderr = stderr,
        )
    }

    fun testConnection(host: VpsHost): Result<Pair<Long, String>> = runCatching {
        invalidate(host.id)
        val rec = execCommand(host, "echo OK && hostname && (uptime -p 2>/dev/null || uptime)", 10_000)
        if (rec.exitCode != 0) error(rec.stderr.ifBlank { "Exit ${rec.exitCode}" })
        rec.durationMs to rec.stdout.trim()
    }

    fun pollMetrics(host: VpsHost): HostSnapshot {
        return try {
            val rec = execCommand(host, REMOTE_PROBE_CMD, 12_000)
            if (rec.exitCode != 0 && !rec.stdout.contains("===SYS===")) {
                HostSnapshot(
                    online = false,
                    latencyMs = rec.durationMs,
                    error = rec.stderr.ifBlank { "SSH exited ${rec.exitCode}" },
                )
            } else {
                parseProbe(host.id, rec.stdout, rec.durationMs)
            }
        } catch (t: Throwable) {
            invalidate(host.id)
            HostSnapshot(
                online = false,
                latencyMs = 0L,
                error = t.message ?: t.javaClass.simpleName,
            )
        }
    }

    private fun parseProbe(hostId: String, raw: String, latencyMs: Long): HostSnapshot {
        val sections = mutableMapOf<String, MutableList<String>>()
        var cur: String? = null
        for (line in raw.lines()) {
            if (line.startsWith("===") && line.endsWith("===") && line.length > 6) {
                cur = line.trim('=')
                sections[cur] = mutableListOf()
            } else if (cur != null) {
                sections[cur]?.add(line)
            }
        }

        val sys = sections["SYS"].orEmpty()
        val hostname = sys.getOrNull(0)?.trim().orEmpty().ifEmpty { hostId }
        val osName = sys.getOrNull(1)?.trim().orEmpty().ifEmpty { "Linux" }
        val kernel = sys.getOrNull(2)?.trim().orEmpty()
        val uptimeSec = sys.getOrNull(3)?.trim()?.toDoubleOrNull() ?: 0.0
        val cores = (sys.getOrNull(4)?.trim()?.toIntOrNull() ?: 1).coerceAtLeast(1)
        val loadParts = sys.getOrNull(5)?.trim()?.split(Regex("\\s+")).orEmpty()
        val load1 = loadParts.getOrNull(0)?.toFloatOrNull() ?: 0f
        val load5 = loadParts.getOrNull(1)?.toFloatOrNull() ?: 0f
        val load15 = loadParts.getOrNull(2)?.toFloatOrNull() ?: 0f

        var cpuUser = 0f
        var cpuSys = 0f
        var cpuIowait = 0f
        var cpuTotal = 0f
        val cpuLines = sections["CPU"].orEmpty()
        if (cpuLines.size >= 2) {
            val a = cpuLines[0].trim().split(Regex("\\s+")).mapNotNull { it.toLongOrNull() }
            val b = cpuLines[1].trim().split(Regex("\\s+")).mapNotNull { it.toLongOrNull() }
            if (a.size >= 4 && b.size >= 4) {
                val n = minOf(a.size, b.size)
                val d = LongArray(n) { i -> (b[i] - a[i]).coerceAtLeast(0L) }
                val total = d.sum().toFloat()
                if (total > 0f) {
                    val userD = d[0] + d[1]
                    val sysD = d[2] + (d.getOrNull(5) ?: 0L) + (d.getOrNull(6) ?: 0L)
                    val ioD = d.getOrNull(4) ?: 0L
                    cpuUser = ((userD / total) * 1000f).toInt() / 10f
                    cpuSys = ((sysD / total) * 1000f).toInt() / 10f
                    cpuIowait = ((ioD / total) * 1000f).toInt() / 10f
                    cpuTotal = (cpuUser + cpuSys + cpuIowait).coerceIn(0f, 100f)
                }
            }
        }

        val memMap = mutableMapOf<String, Long>()
        for (line in sections["MEM"].orEmpty()) {
            val p = line.trim().split(Regex("\\s+"))
            if (p.size >= 2) {
                val k = p[0].trimEnd(':')
                val v = p[1].toLongOrNull()
                if (v != null) memMap[k] = v * 1024L
            }
        }
        val memTotal = memMap["MemTotal"] ?: 0L
        val memAvail = memMap["MemAvailable"] ?: ((memMap["MemFree"] ?: 0L) + (memMap["Buffers"] ?: 0L) + (memMap["Cached"] ?: 0L))
        val memUsed = (memTotal - memAvail).coerceAtLeast(0L)
        val memPct = if (memTotal > 0L) ((memUsed.toDouble() / memTotal.toDouble()) * 1000.0).toInt() / 10f else 0f
        val swapTotal = memMap["SwapTotal"] ?: 0L
        val swapFree = memMap["SwapFree"] ?: 0L
        val swapUsed = (swapTotal - swapFree).coerceAtLeast(0L)
        val swapPct = if (swapTotal > 0L) ((swapUsed.toDouble() / swapTotal.toDouble()) * 1000.0).toInt() / 10f else 0f

        val disks = mutableListOf<DiskInfo>()
        val seenMounts = mutableSetOf<String>()
        for (line in sections["DISK"].orEmpty()) {
            val p = line.trim().split(Regex("\\s+"), limit = 6)
            if (p.size >= 6) {
                val mount = p[5]
                if (mount in seenMounts || mount.startsWith("/snap") || mount.startsWith("/boot/efi")) continue
                val t = (p[1].toLongOrNull() ?: continue) * 1024L
                val u = (p[2].toLongOrNull() ?: continue) * 1024L
                val a = (p[3].toLongOrNull() ?: continue) * 1024L
                val pct = p[4].trimEnd('%').toFloatOrNull() ?: 0f
                seenMounts.add(mount)
                disks.add(DiskInfo(p[0], mount, t, u, a, pct))
            }
        }

        var rxTotal = 0L
        var txTotal = 0L
        var ifaceCount = 0
        for (line in sections["NET"].orEmpty()) {
            val p = line.trim().split(Regex("\\s+"))
            if (p.size >= 3) {
                val rx = p[1].toLongOrNull()
                val tx = p[2].toLongOrNull()
                if (rx != null && tx != null) {
                    rxTotal += rx
                    txTotal += tx
                    ifaceCount++
                }
            }
        }

        val nowSec = System.currentTimeMillis() / 1000.0
        var rxBps = 0f
        var txBps = 0f
        val prev = prevNet[hostId]
        if (prev != null) {
            val dt = (nowSec - prev.first).coerceAtLeast(0.1)
            if (rxTotal >= prev.second && txTotal >= prev.third) {
                rxBps = ((rxTotal - prev.second) / dt).toFloat()
                txBps = ((txTotal - prev.third) / dt).toFloat()
            }
        }
        prevNet[hostId] = Triple(nowSec, rxTotal, txTotal)

        val pt = MetricPoint(nowSec, cpuTotal, cpuUser, cpuSys, cpuIowait, memPct, load1, rxBps, txBps)
        val list = history.getOrPut(hostId) { mutableListOf() }
        synchronized(list) {
            list.add(pt)
            if (list.size > 180) {
                list.subList(0, list.size - 180).clear()
            }
        }

        val procs = mutableListOf<ProcInfo>()
        for (line in sections["PS"].orEmpty().drop(1)) {
            val p = line.trim().split(Regex("\\s+"), limit = 5)
            if (p.size >= 4) {
                procs.add(ProcInfo(p[0], p[1], p[2], p[3], p.getOrElse(4) { "" }))
            }
        }

        val ports = sections["PORTS"].orEmpty().map { it.trim() }.filter { it.isNotEmpty() }

        return HostSnapshot(
            online = true,
            latencyMs = latencyMs,
            hostname = hostname,
            osName = osName,
            kernel = kernel,
            uptimeSec = uptimeSec,
            cores = cores,
            load1 = load1,
            load5 = load5,
            load15 = load15,
            cpuTotal = cpuTotal,
            cpuUser = cpuUser,
            cpuSys = cpuSys,
            cpuIowait = cpuIowait,
            memTotalBytes = memTotal,
            memUsedBytes = memUsed,
            memPct = memPct,
            swapTotalBytes = swapTotal,
            swapUsedBytes = swapUsed,
            swapPct = swapPct,
            rxBps = rxBps,
            txBps = txBps,
            ifaceCount = ifaceCount,
            disks = disks,
            procs = procs,
            ports = ports,
        )
    }

    inner class InteractiveShell(
        private val channel: ChannelShell,
        private val input: OutputStream,
        private val readerThread: Thread,
    ) {
        fun send(text: String) {
            Thread {
                runCatching {
                    input.write(text.toByteArray(StandardCharsets.UTF_8))
                    input.flush()
                }
            }.start()
        }

        fun resize(cols: Int, rows: Int) {
            runCatching {
                channel.setPtySize(cols.coerceIn(20, 300), rows.coerceIn(10, 150), 0, 0)
            }
        }

        fun close() {
            runCatching { channel.disconnect() }
            readerThread.interrupt()
        }
    }

    fun openShell(
        host: VpsHost,
        cols: Int,
        rows: Int,
        onData: (String) -> Unit,
        onClosed: (String?) -> Unit,
    ): InteractiveShell {
        val session = getOrConnect(host)
        val ch = session.openChannel("shell") as ChannelShell
        ch.setPty(true)
        ch.setPtyType("xterm-256color", cols, rows, 0, 0)
        val stdinStream: InputStream = ch.inputStream
        val stdoutStream: OutputStream = ch.outputStream
        ch.connect(8_000)

        val reader = Thread {
            val buf = ByteArray(4096)
            var errMsg: String? = null
            try {
                while (!Thread.currentThread().isInterrupted) {
                    val n = stdinStream.read(buf)
                    if (n <= 0) break
                    onData(String(buf, 0, n, StandardCharsets.UTF_8))
                }
            } catch (t: Throwable) {
                errMsg = t.message
            } finally {
                runCatching { ch.disconnect() }
                onClosed(errMsg)
            }
        }.apply {
            isDaemon = true
            start()
        }

        return InteractiveShell(ch, stdoutStream, reader)
    }
}
