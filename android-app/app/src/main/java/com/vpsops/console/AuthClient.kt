package com.vpsops.console

import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

object AuthClient {
    data class Health(val online: Boolean, val ms: Long)

    /** Public /health probe on the auth node, used by the login gate status strip. */
    fun health(serverUrl: String): Health {
        val started = System.nanoTime()
        return runCatching {
            val base = normalizeBase(serverUrl)
            val (code, resp) = requestJson("GET", "$base/health")
            Health(code in 200..299 && resp.optBoolean("ok", false), (System.nanoTime() - started) / 1_000_000)
        }.getOrElse {
            Health(false, (System.nanoTime() - started) / 1_000_000)
        }
    }

    private fun normalizeBase(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        require(trimmed.isNotEmpty()) { "Auth Server URL is required (e.g. http://IP_VPS:8790)" }
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "http://$trimmed"
    }

    private fun requestJson(method: String, urlStr: String, body: JSONObject? = null, token: String = ""): Pair<Int, JSONObject> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = 12_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "VpsOpsConsole-Android/1.0")
            if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer $token")
            if (body != null) doOutput = true
        }
        if (body != null) {
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body.toString()) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        val json = runCatching { JSONObject(text) }.getOrDefault(JSONObject().put("error", text.ifBlank { "HTTP $code" }))
        return code to json
    }

    fun register(serverUrl: String, username: String, email: String, password: String): Result<UserSession> = runCatching {
        val base = normalizeBase(serverUrl)
        val payload = JSONObject().apply {
            put("username", username.trim())
            put("email", email.trim())
            put("password", password)
        }
        val (code, resp) = requestJson("POST", "$base/api/auth/register", payload)
        if (code !in 200..299 || !resp.optBoolean("ok", false)) {
            error(resp.optString("error", "Registration failed (HTTP $code)"))
        }
        val u = resp.getJSONObject("user")
        UserSession(
            token = resp.getString("token"),
            username = u.getString("username"),
            email = u.getString("email"),
            role = u.optString("role", "operator"),
        )
    }

    fun login(serverUrl: String, loginId: String, password: String): Result<UserSession> = runCatching {
        val base = normalizeBase(serverUrl)
        val payload = JSONObject().apply {
            put("login", loginId.trim())
            put("password", password)
        }
        val (code, resp) = requestJson("POST", "$base/api/auth/login", payload)
        if (code !in 200..299 || !resp.optBoolean("ok", false)) {
            error(resp.optString("error", "Login failed (HTTP $code)"))
        }
        val u = resp.getJSONObject("user")
        UserSession(
            token = resp.getString("token"),
            username = u.getString("username"),
            email = u.getString("email"),
            role = u.optString("role", "operator"),
        )
    }

    fun logout(serverUrl: String, token: String) {
        runCatching {
            val base = normalizeBase(serverUrl)
            requestJson("POST", "$base/api/auth/logout", JSONObject(), token)
        }
    }

    fun verifySession(serverUrl: String, token: String): Result<UserSession> = runCatching {
        val base = normalizeBase(serverUrl)
        val (code, resp) = requestJson("GET", "$base/api/auth/me", null, token)
        if (code !in 200..299 || !resp.optBoolean("ok", false)) {
            error(resp.optString("error", "Session expired (HTTP $code)"))
        }
        val u = resp.getJSONObject("user")
        UserSession(
            token = token,
            username = u.getString("username"),
            email = u.getString("email"),
            role = u.optString("role", "operator"),
        )
    }
}
