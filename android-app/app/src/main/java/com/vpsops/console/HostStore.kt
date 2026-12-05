package com.vpsops.console

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class HostStore(context: Context) {
    // ponytail: plain private SharedPreferences; upgrade to EncryptedSharedPreferences if multi-user device sharing is needed
    private val prefs = context.getSharedPreferences("vps_ops_store", Context.MODE_PRIVATE)

    fun loadHosts(): MutableList<VpsHost> {
        val raw = prefs.getString("hosts", null) ?: return mutableListOf()
        val list = mutableListOf<VpsHost>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    VpsHost(
                        id = o.getString("id"),
                        name = o.optString("name", o.getString("host")),
                        host = o.getString("host"),
                        port = o.optInt("port", 22),
                        user = o.optString("user", "root"),
                        authType = o.optString("authType", "password"),
                        password = o.optString("password", ""),
                        privateKeyPem = o.optString("privateKeyPem", ""),
                        passphrase = o.optString("passphrase", ""),
                    )
                )
            }
        }
        return list
    }

    fun saveHosts(hosts: List<VpsHost>) {
        val arr = JSONArray()
        for (h in hosts) {
            arr.put(
                JSONObject().apply {
                    put("id", h.id)
                    put("name", h.name)
                    put("host", h.host)
                    put("port", h.port)
                    put("user", h.user)
                    put("authType", h.authType)
                    put("password", h.password)
                    put("privateKeyPem", h.privateKeyPem)
                    put("passphrase", h.passphrase)
                }
            )
        }
        prefs.edit().putString("hosts", arr.toString()).apply()
    }

    fun loadTasks(): MutableList<TaskPreset> {
        val raw = prefs.getString("tasks", null) ?: return DEFAULT_TASK_PRESETS.toMutableList()
        val list = mutableListOf<TaskPreset>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(TaskPreset(o.getString("id"), o.getString("name"), o.getString("cmd")))
            }
        }
        return if (list.isEmpty()) DEFAULT_TASK_PRESETS.toMutableList() else list
    }

    fun saveTasks(tasks: List<TaskPreset>) {
        val arr = JSONArray()
        for (t in tasks) {
            arr.put(
                JSONObject().apply {
                    put("id", t.id)
                    put("name", t.name)
                    put("cmd", t.cmd)
                }
            )
        }
        prefs.edit().putString("tasks", arr.toString()).apply()
    }

    fun loadAgentConfig(): AgentApiConfig {
        val raw = prefs.getString("agent_config", null) ?: return AgentApiConfig()
        return runCatching {
            val o = JSONObject(raw)
            AgentApiConfig(
                provider = o.optString("provider", "anthropic"),
                model = o.optString("model", "claude-opus-5-5"),
                apiKey = o.optString("apiKey", ""),
                baseUrl = o.optString("baseUrl", ""),
            )
        }.getOrDefault(AgentApiConfig())
    }

    fun saveAgentConfig(cfg: AgentApiConfig) {
        val o = JSONObject().apply {
            put("provider", cfg.provider)
            put("model", cfg.model)
            put("apiKey", cfg.apiKey)
            put("baseUrl", cfg.baseUrl)
        }
        prefs.edit().putString("agent_config", o.toString()).apply()
    }

    fun loadHistory(hostId: String): MutableList<ExecRecord> {
        val raw = prefs.getString("history", null) ?: return mutableListOf()
        val list = mutableListOf<ExecRecord>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (o.optString("hostId") == hostId) {
                    list.add(
                        ExecRecord(
                            id = o.getString("id"),
                            tsMs = o.getLong("tsMs"),
                            hostId = o.getString("hostId"),
                            cmd = o.getString("cmd"),
                            exitCode = o.getInt("exitCode"),
                            durationMs = o.getLong("durationMs"),
                            stdout = o.optString("stdout", ""),
                            stderr = o.optString("stderr", ""),
                        )
                    )
                }
            }
        }
        return list
    }

    fun appendHistory(rec: ExecRecord) {
        val existing = mutableListOf<ExecRecord>()
        val raw = prefs.getString("history", null)
        if (raw != null) {
            runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until minOf(arr.length(), 100)) {
                    val o = arr.getJSONObject(i)
                    existing.add(
                        ExecRecord(
                            o.getString("id"),
                            o.getLong("tsMs"),
                            o.getString("hostId"),
                            o.getString("cmd"),
                            o.getInt("exitCode"),
                            o.getLong("durationMs"),
                            o.optString("stdout", ""),
                            o.optString("stderr", ""),
                        )
                    )
                }
            }
        }
        existing.add(0, rec)
        val arr = JSONArray()
        for (r in existing.take(100)) {
            arr.put(
                JSONObject().apply {
                    put("id", r.id)
                    put("tsMs", r.tsMs)
                    put("hostId", r.hostId)
                    put("cmd", r.cmd)
                    put("exitCode", r.exitCode)
                    put("durationMs", r.durationMs)
                    put("stdout", r.stdout.take(16000))
                    put("stderr", r.stderr.take(8000))
                }
            )
        }
        prefs.edit().putString("history", arr.toString()).apply()
    }

    fun loadAutomations(): MutableList<AutomationTask> {
        val raw = prefs.getString("automations", null) ?: return mutableListOf()
        val list = mutableListOf<AutomationTask>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    AutomationTask(
                        id = o.getString("id"),
                        name = o.getString("name"),
                        hostId = o.getString("hostId"),
                        hostName = o.optString("hostName", o.getString("hostId")),
                        prompt = o.getString("prompt"),
                        mode = o.optString("mode", "agent"),
                        timeHm = o.optString("timeHm", "02:00"),
                        startDate = o.optString("startDate", ""),
                        endDate = o.optString("endDate", ""),
                        enabled = o.optBoolean("enabled", true),
                        lastRunMs = o.optLong("lastRunMs", 0L),
                        lastStatus = o.optString("lastStatus", "Scheduled"),
                        lastSummary = o.optString("lastSummary", ""),
                    )
                )
            }
        }
        return list
    }

    fun saveAutomations(items: List<AutomationTask>) {
        val arr = JSONArray()
        for (a in items) {
            arr.put(
                JSONObject().apply {
                    put("id", a.id)
                    put("name", a.name)
                    put("hostId", a.hostId)
                    put("hostName", a.hostName)
                    put("prompt", a.prompt)
                    put("mode", a.mode)
                    put("timeHm", a.timeHm)
                    put("startDate", a.startDate)
                    put("endDate", a.endDate)
                    put("enabled", a.enabled)
                    put("lastRunMs", a.lastRunMs)
                    put("lastStatus", a.lastStatus)
                    put("lastSummary", a.lastSummary.take(4000))
                }
            )
        }
        prefs.edit().putString("automations", arr.toString()).apply()
    }

    fun loadAutomationLogs(): MutableList<AutomationRunLog> {
        val raw = prefs.getString("automation_logs", null) ?: return mutableListOf()
        val list = mutableListOf<AutomationRunLog>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    AutomationRunLog(
                        id = o.getString("id"),
                        taskId = o.getString("taskId"),
                        taskName = o.getString("taskName"),
                        hostName = o.getString("hostName"),
                        tsMs = o.getLong("tsMs"),
                        ok = o.optBoolean("ok", true),
                        summary = o.optString("summary", ""),
                    )
                )
            }
        }
        return list
    }

    fun appendAutomationLog(log: AutomationRunLog) {
        val list = loadAutomationLogs()
        list.add(0, log)
        val arr = JSONArray()
        for (item in list.take(60)) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("taskId", item.taskId)
                    put("taskName", item.taskName)
                    put("hostName", item.hostName)
                    put("tsMs", item.tsMs)
                    put("ok", item.ok)
                    put("summary", item.summary.take(8000))
                }
            )
        }
        prefs.edit().putString("automation_logs", arr.toString()).apply()
    }

    fun loadCwd(hostId: String): String = prefs.getString("cwd_$hostId", "~") ?: "~"

    fun saveCwd(hostId: String, cwd: String) {
        prefs.edit().putString("cwd_$hostId", cwd.trim().ifEmpty { "~" }).apply()
    }

    fun loadChat(hostId: String): MutableList<AgentChatItem> {
        val raw = prefs.getString("chat_$hostId", null) ?: return mutableListOf()
        val list = mutableListOf<AgentChatItem>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val stepsArr = o.optJSONArray("steps") ?: JSONArray()
                val steps = mutableListOf<AgentStep>()
                for (j in 0 until stepsArr.length()) {
                    val s = stepsArr.getJSONObject(j)
                    steps.add(
                        AgentStep(
                            s.optInt("step", j + 1),
                            s.optString("reason", ""),
                            s.optString("cmd", ""),
                            s.optInt("exitCode", 0),
                            s.optLong("durationMs", 0L),
                            s.optString("output", ""),
                        )
                    )
                }
                list.add(
                    AgentChatItem(
                        id = o.getString("id"),
                        role = o.getString("role"),
                        text = o.getString("text"),
                        steps = steps,
                        tsMs = o.optLong("tsMs", 0L),
                    )
                )
            }
        }
        return list
    }

    fun saveChat(hostId: String, items: List<AgentChatItem>) {
        val arr = JSONArray()
        for (m in items.takeLast(40)) {
            val stepsArr = JSONArray()
            for (s in m.steps) {
                stepsArr.put(
                    JSONObject().apply {
                        put("step", s.step)
                        put("reason", s.reason)
                        put("cmd", s.cmd)
                        put("exitCode", s.exitCode)
                        put("durationMs", s.durationMs)
                        put("output", s.output.take(4000))
                    }
                )
            }
            arr.put(
                JSONObject().apply {
                    put("id", m.id)
                    put("role", m.role)
                    put("text", m.text.take(12000))
                    put("steps", stepsArr)
                    put("tsMs", m.tsMs)
                }
            )
        }
        prefs.edit().putString("chat_$hostId", arr.toString()).apply()
    }

    fun loadAuthServerUrl(): String = prefs.getString("auth_server_url", "") ?: ""

    fun saveAuthServerUrl(url: String) {
        prefs.edit().putString("auth_server_url", url.trim().trimEnd('/')).apply()
    }

    fun loadUserSession(): UserSession? {
        val raw = prefs.getString("user_session", null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            val tok = o.optString("token", "")
            if (tok.isBlank()) return null
            UserSession(
                token = tok,
                username = o.optString("username", ""),
                email = o.optString("email", ""),
                role = o.optString("role", "operator"),
            )
        }.getOrNull()
    }

    fun saveUserSession(s: UserSession) {
        val o = JSONObject().apply {
            put("token", s.token)
            put("username", s.username)
            put("email", s.email)
            put("role", s.role)
        }
        prefs.edit().putString("user_session", o.toString()).apply()
    }

    fun clearUserSession() {
        prefs.edit().remove("user_session").apply()
    }
}
