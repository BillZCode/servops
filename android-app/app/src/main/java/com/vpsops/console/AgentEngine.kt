package com.vpsops.console

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

data class PendingApproval(
    val cmd: String,
    val reason: String,
    val state: AgentLoopSession,
)

data class AgentLoopSession(
    val backendKind: String,
    val model: String,
    val apiKey: String,
    val baseUrl: String,
    val endpoint: String,
    val cwd: String,
    val messages: MutableList<JSONObject>,
    val steps: MutableList<AgentStep>,
    val pendingToolName: String,
    val pendingToolId: String,
    val pendingRawTurn: JSONObject,
    val pendingCmd: String,
    val pendingExecCmd: String,
    val pendingReason: String,
)

data class AgentRunOutcome(
    val status: String, // "completed" | "awaiting_approval" | "error" | "stopped"
    val usedMode: String,
    val steps: List<AgentStep>,
    val summary: String,
    val pending: PendingApproval? = null,
)

class AgentEngine(private val ssh: SshEngine) {
    companion object {
        private const val EXTRA_PATH =
            "\$PATH:\$HOME/.local/bin:\$HOME/.npm-global/bin:\$HOME/.bun/bin:" +
                "\$HOME/.cargo/bin:\$HOME/go/bin:\$HOME/.hermes/hermes-agent/venv/bin:" +
                "\$HOME/hermes-agent/.venv/bin:\$HOME/hermes-agent/venv/bin:/opt/hermes/venv/bin:" +
                "\$HOME/.openclaw/bin:/usr/local/bin:/opt/homebrew/bin"

        private val DETECT_CMD = """sh -c '
export PATH="${'$'}PATH:${'$'}HOME/.local/bin:${'$'}HOME/.npm-global/bin:${'$'}HOME/.bun/bin:${'$'}HOME/.cargo/bin:${'$'}HOME/go/bin:${'$'}HOME/.hermes/hermes-agent/venv/bin:${'$'}HOME/hermes-agent/.venv/bin:${'$'}HOME/hermes-agent/venv/bin:/opt/hermes/venv/bin:${'$'}HOME/.openclaw/bin:/usr/local/bin:/opt/homebrew/bin"
for d in "${'$'}HOME"/.nvm/versions/node/*/bin "${'$'}HOME"/.local/share/pipx/venvs/*/bin; do [ -d "${'$'}d" ] && PATH="${'$'}PATH:${'$'}d"; done
echo "===BINS==="
for b in hermes openclaw zeroclaw nanoclaw picoclaw clawdbot moltbot claude codex gemini opencode aider ollama goose kiro-cli kiro droid amp qwen vibe openhands llm sgpt; do
  p=${'$'}(command -v "${'$'}b" 2>/dev/null || true)
  if [ -z "${'$'}p" ] && [ "${'$'}b" = "hermes" ]; then
    for cand in "${'$'}HOME/.hermes/hermes-agent/venv/bin/hermes" "${'$'}HOME/hermes-agent/.venv/bin/hermes" "${'$'}HOME/hermes-agent/venv/bin/hermes" "/opt/hermes/venv/bin/hermes"; do
      [ -x "${'$'}cand" ] && p="${'$'}cand" && break
    done
  fi
  if [ -n "${'$'}p" ]; then
    echo "${'$'}b|${'$'}p"
  fi
done
echo "===HOME_AGENTS==="
[ -d "${'$'}HOME/.hermes" ] && echo "hermes|${'$'}HOME/.hermes"
[ -d "${'$'}HOME/.openclaw" ] && echo "openclaw|${'$'}HOME/.openclaw"
[ -d "${'$'}HOME/.zeroclaw" ] && echo "zeroclaw|${'$'}HOME/.zeroclaw"
[ -d "${'$'}HOME/.clawdbot" ] && echo "clawdbot|${'$'}HOME/.clawdbot"
[ -d "${'$'}HOME/.moltbot" ] && echo "moltbot|${'$'}HOME/.moltbot"
echo "===OLLAMA==="
if command -v curl >/dev/null 2>&1; then
  curl -sf --max-time 2 http://127.0.0.1:11434/api/tags 2>/dev/null || true
elif command -v python3 >/dev/null 2>&1; then
  python3 -c "import urllib.request; print(urllib.request.urlopen(\"http://127.0.0.1:11434/api/tags\", timeout=2).read().decode())" 2>/dev/null || true
fi
echo ""
echo "===OPENAI_LOCAL==="
for port in 8000 8080 1234 3000 4000 5000 8642 8888 18789 11434; do
  if command -v curl >/dev/null 2>&1; then
    out=${'$'}(curl -sf --max-time 1 "http://127.0.0.1:${'$'}{port}/v1/models" 2>/dev/null || true)
    if [ -n "${'$'}out" ]; then
      echo "${'$'}{port}|${'$'}{out}"
    fi
  fi
done
echo "===OPENCLAW_GW==="
if command -v curl >/dev/null 2>&1; then
  gw=${'$'}(curl -sf --max-time 1 "http://127.0.0.1:18789/health" 2>/dev/null || curl -sf --max-time 1 "http://127.0.0.1:18789/" 2>/dev/null || true)
  [ -n "${'$'}gw" ] && echo "18789|active"
fi
echo "===PROCS==="
ps -eo comm,args 2>/dev/null | grep -iE "(^|/)(hermes|openclaw|zeroclaw|nanoclaw|picoclaw|clawdbot|moltbot|ollama|vllm|llama-server|litellm|local-ai|openhands)([[:space:]]|$)" | grep -v grep | head -n 10 || true
'"""

        private const val SYSTEM_PROMPT =
            "You are an autonomous VPS Coding & Operations Agent (similar to Codex / Antigravity). " +
                "You can accomplish any software engineering, deployment, debugging, file editing, or system administration task on the target VPS. " +
                "Available tools: run_ssh_command (run bash commands), read_vps_file (read files with line numbers), write_vps_file (create/overwrite files safely). " +
                "Inspect existing state/files before modifying critical configs, verify changes after applying them, and provide a concise, factual summary of what was done."

        fun defaultModelFor(provider: String): String = when (provider) {
            "anthropic" -> "claude-opus-5-5"
            "openai" -> "gpt-4o"
            "gemini" -> "gemini-2.5-pro"
            else -> "gpt-4o"
        }
    }

    fun detectAgents(host: VpsHost): Result<List<DetectedVpsAgent>> = runCatching {
        val rec = ssh.execCommand(host, DETECT_CMD, 12_000)
        if (rec.exitCode != 0 && !rec.stdout.contains("===BINS===")) {
            error(rec.stderr.ifBlank { "SSH exited ${rec.exitCode}" })
        }
        val sections = mutableMapOf<String, MutableList<String>>()
        var cur: String? = null
        for (line in rec.stdout.lines()) {
            if (line.startsWith("===") && line.endsWith("===") && line.length > 6) {
                cur = line.trim('=')
                sections[cur] = mutableListOf()
            } else if (cur != null) {
                sections[cur]?.add(line)
            }
        }

        val bins = mutableMapOf<String, String>()
        for (line in sections["BINS"].orEmpty()) {
            val idx = line.indexOf('|')
            if (idx > 0) bins[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
        }

        val ollamaModels = mutableListOf<String>()
        val olRaw = sections["OLLAMA"].orEmpty().joinToString("").trim()
        if (olRaw.startsWith("{")) {
            runCatching {
                val arr = JSONObject(olRaw).optJSONArray("models") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i)?.optString("name", "").orEmpty()
                    if (m.isNotEmpty()) ollamaModels.add(m)
                }
            }
        }

        val out = mutableListOf<DetectedVpsAgent>()
        if (ollamaModels.isNotEmpty()) {
            out.add(
                DetectedVpsAgent(
                    id = "vps-ollama-api",
                    kind = "ollama_api",
                    label = "Ollama API (${ollamaModels.first()})",
                    binary = bins["ollama"] ?: "ollama",
                    endpoint = "http://127.0.0.1:11434",
                    models = ollamaModels,
                    selectedModel = ollamaModels.first(),
                )
            )
        }

        for (line in sections["OPENAI_LOCAL"].orEmpty()) {
            val idx = line.indexOf('|')
            if (idx <= 0) continue
            val port = line.substring(0, idx).trim().toIntOrNull() ?: continue
            if (port == 11434 && ollamaModels.isNotEmpty()) continue
            runCatching {
                val dataArr = JSONObject(line.substring(idx + 1)).optJSONArray("data") ?: JSONArray()
                val models = mutableListOf<String>()
                for (i in 0 until dataArr.length()) {
                    val m = dataArr.optJSONObject(i)?.optString("id", "").orEmpty()
                    if (m.isNotEmpty()) models.add(m)
                }
                if (models.isNotEmpty()) {
                    val labelPrefix = if (port == 18789) "OpenClaw Gateway" else "Local LLM :$port"
                    out.add(
                        DetectedVpsAgent(
                            id = "vps-local-$port",
                            kind = "openai_local",
                            label = "$labelPrefix (${models.first()})",
                            binary = "http://127.0.0.1:$port/v1",
                            endpoint = "http://127.0.0.1:$port/v1",
                            models = models,
                            selectedModel = models.first(),
                        )
                    )
                }
            }
        }

        val homeAgents = mutableMapOf<String, String>()
        for (line in sections["HOME_AGENTS"].orEmpty()) {
            val idx = line.indexOf('|')
            if (idx > 0) homeAgents[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
        }
        val procText = sections["PROCS"].orEmpty().joinToString("\n").lowercase()
        val openclawGwUp = sections["OPENCLAW_GW"].orEmpty().isNotEmpty()

        val cliLabels = listOf(
            "hermes" to "Hermes Agent CLI",
            "openclaw" to "OpenClaw Agent",
            "zeroclaw" to "ZeroClaw Agent",
            "nanoclaw" to "NanoClaw Agent",
            "picoclaw" to "PicoClaw Agent",
            "clawdbot" to "Clawdbot Agent",
            "moltbot" to "Moltbot Agent",
            "claude" to "Claude Code CLI",
            "codex" to "Codex CLI",
            "gemini" to "Gemini CLI",
            "opencode" to "OpenCode CLI",
            "kiro-cli" to "Kiro CLI",
            "kiro" to "Kiro Agent",
            "goose" to "Goose CLI",
            "aider" to "Aider CLI",
            "droid" to "Factory Droid CLI",
            "amp" to "Sourcegraph Amp CLI",
            "qwen" to "Qwen Code CLI",
            "vibe" to "Mistral Vibe CLI",
            "openhands" to "OpenHands Agent",
            "llm" to "LLM CLI",
            "sgpt" to "ShellGPT CLI",
        )
        for ((bin, lbl) in cliLabels) {
            val hasBin = bins.containsKey(bin)
            val hasHome = homeAgents.containsKey(bin)
            val hasProc = procText.contains(bin) || (bin == "openclaw" && openclawGwUp)
            if (hasBin || hasHome || hasProc) {
                val resolvedPath = bins[bin].orEmpty()
                val suffix = when {
                    bin == "openclaw" && openclawGwUp -> " (gateway active)"
                    resolvedPath.isEmpty() && hasHome -> " (dir only)"
                    else -> ""
                }
                out.add(DetectedVpsAgent("vps-cli-$bin", "cli", "$lbl$suffix", bin, path = resolvedPath))
            }
        }
        if (bins.containsKey("ollama") && ollamaModels.isEmpty()) {
            out.add(DetectedVpsAgent("vps-cli-ollama", "cli", "Ollama CLI", "ollama", path = bins["ollama"].orEmpty(), selectedModel = "llama3.2"))
        }
        out
    }

    private fun shQuote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"

    fun runVpsCli(
        host: VpsHost,
        agent: DetectedVpsAgent,
        prompt: String,
        hostCtx: String,
        cwd: String,
        autoExecute: Boolean,
        cancelFlag: AtomicBoolean? = null,
        onLiveOutput: ((String) -> Unit)? = null,
        onStep: ((AgentStep) -> Unit)? = null,
    ): AgentRunOutcome {
        val dirPrefix = if (cwd.isNotBlank() && cwd != "~") "cd ${shQuote(cwd)} 2>/dev/null || true; " else ""
        val full = buildString {
            append("VPS Context: ").append(hostCtx).append(" | Working Dir: ").append(cwd).append("\n\nTask: ").append(prompt)
            if (!autoExecute) {
                append("\n(Read-only check: inspect and propose commands without modifying files or services.)")
            }
        }
        val q = shQuote(full)
        val envInit = "export PATH=\"$EXTRA_PATH\" CI=1 TERM=dumb NO_COLOR=1 PYTHONUNBUFFERED=1; " +
            "for d in \"\$HOME\"/.nvm/versions/node/*/bin \"\$HOME\"/.local/share/pipx/venvs/*/bin; do [ -d \"\$d\" ] && PATH=\"\$PATH:\$d\"; done; " +
            "RUN_TO=\"\"; command -v timeout >/dev/null 2>&1 && RUN_TO=\"timeout -k 5 85\"; "
        val exe = if (agent.path.isNotBlank()) shQuote(agent.path) else shQuote(agent.binary)

        val coreCmd = when (agent.binary) {
            "hermes" -> {
                val findBin = "HB=${if (agent.path.isNotBlank()) exe else "\$(command -v hermes 2>/dev/null || ls \"\$HOME\"/.hermes/hermes-agent/venv/bin/hermes \"\$HOME\"/hermes-agent/.venv/bin/hermes 2>/dev/null | head -n1)"}; " +
                    "[ -z \"\$HB\" ] && { echo 'hermes binary not found in PATH or ~/.hermes' >&2; exit 127; }; "
                val yoloCheck = if (autoExecute) "YOLO=\"\"; \"\$HB\" chat --help </dev/null 2>&1 | grep -q -- '--yolo' && YOLO='--yolo'; " else "YOLO=\"\"; "
                "$findBin$yoloCheck\$RUN_TO \"\$HB\" chat -q $q \$YOLO </dev/null"
            }
            "openclaw" -> "\$RUN_TO $exe agent --message $q </dev/null"
            "zeroclaw" -> "\$RUN_TO $exe agent -m $q </dev/null"
            "nanoclaw", "picoclaw", "clawdbot", "moltbot" ->
                "\$RUN_TO $exe agent --message $q </dev/null"
            "claude" -> {
                val perm = if (autoExecute) "--dangerously-skip-permissions" else "--permission-mode plan"
                "\$RUN_TO $exe -p $q $perm --output-format text </dev/null"
            }
            "codex" -> "\$RUN_TO $exe exec $q </dev/null"
            "gemini" -> "\$RUN_TO $exe -p $q </dev/null"
            "opencode" -> "\$RUN_TO $exe run $q </dev/null"
            "kiro-cli", "kiro" -> "\$RUN_TO $exe chat --no-interactive $q </dev/null"
            "goose" -> "\$RUN_TO $exe run -t $q </dev/null"
            "ollama" -> "\$RUN_TO $exe run ${shQuote(agent.selectedModel.ifEmpty { "llama3.2" })} $q </dev/null"
            "aider" -> {
                val flag = if (autoExecute) "--yes-always" else "--dry-run"
                "\$RUN_TO $exe $flag --message $q </dev/null"
            }
            else -> "\$RUN_TO $exe $q </dev/null"
        }

        val cmd = "sh -c ${shQuote(dirPrefix + envInit + coreCmd)}"
        val rec = ssh.execCommand(host, cmd, 95_000, cancelFlag, onLiveOutput)
        val combined = listOf(rec.stdout, if (rec.stderr.isNotBlank()) "[stderr]\n${rec.stderr}" else "")
            .filter { it.isNotBlank() }.joinToString("\n").trim().ifEmpty { "(no output, exit ${rec.exitCode})" }
        val step = AgentStep(1, "Executed via ${agent.label} on VPS", "${agent.binary} (non-interactive)", rec.exitCode, rec.durationMs, combined.take(16_000))
        onStep?.invoke(step)
        val summary = if (rec.exitCode == 124) {
            "${agent.label} timed out after 85s (likely waiting for interactive auth/setup or slow model). Output so far:\n\n$combined\n\nTip: Run `${agent.binary}` setup once in the SSH tab, or switch to API Key Menu."
        } else {
            combined
        }
        return AgentRunOutcome(
            status = if (rec.exitCode == 0) "completed" else "error",
            usedMode = "VPS ${agent.label}",
            steps = listOf(step),
            summary = summary,
        )
    }

    private fun buildExecForTool(toolName: String, args: JSONObject, cwd: String): Pair<String, String> {
        val cdPrefix = if (cwd.isNotBlank() && cwd != "~") "cd ${shQuote(cwd)} && " else ""
        return when (toolName) {
            "read_vps_file" -> {
                val path = args.optString("path").trim()
                val start = args.optInt("startLine", 1).coerceAtLeast(1)
                val end = args.optInt("endLine", start + 199).coerceAtLeast(start)
                val disp = "read $path ($start-$end)"
                val exec = "${cdPrefix}nl -ba ${shQuote(path)} | sed -n '${start},${end}p'"
                disp to exec
            }
            "write_vps_file" -> {
                val path = args.optString("path").trim()
                val content = args.optString("content")
                val b64 = Base64.encodeToString(content.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
                val disp = "write $path (${content.length} chars)"
                val exec = "${cdPrefix}mkdir -p \"\$(dirname ${shQuote(path)})\" && printf '%s' ${shQuote(b64)} | base64 -d > ${shQuote(path)}"
                disp to exec
            }
            else -> {
                val rawCmd = args.optString("cmd").trim()
                val exec = if (cwd.isNotBlank() && cwd != "~") "(cd ${shQuote(cwd)} && $rawCmd)" else rawCmd
                rawCmd to exec
            }
        }
    }

    fun startOrResumeLoop(
        host: VpsHost,
        vpsAgent: DetectedVpsAgent?,
        apiConfig: AgentApiConfig,
        prompt: String,
        hostCtx: String,
        cwd: String = "~",
        priorChat: List<AgentChatItem> = emptyList(),
        autoExecute: Boolean,
        resumeSession: AgentLoopSession? = null,
        approvePending: Boolean = true,
        cancelFlag: AtomicBoolean? = null,
        onLiveOutput: ((String) -> Unit)? = null,
        onStep: ((AgentStep) -> Unit)? = null,
    ): AgentRunOutcome {
        if (resumeSession == null && vpsAgent != null && vpsAgent.kind == "cli") {
            return runVpsCli(host, vpsAgent, prompt, hostCtx, cwd, autoExecute, cancelFlag, onLiveOutput, onStep)
        }

        val session = if (resumeSession != null) {
            if (approvePending) {
                val rec = ssh.execCommand(host, resumeSession.pendingExecCmd, 45_000)
                val outTxt = JSONObject().apply {
                    put("exitCode", rec.exitCode)
                    put("stdout", rec.stdout.take(12_000))
                    put("stderr", rec.stderr.take(4_000))
                }.toString()
                val display = listOf(rec.stdout, if (rec.stderr.isNotBlank()) "[stderr]\n${rec.stderr}" else "")
                    .filter { it.isNotBlank() }.joinToString("\n").trim().ifEmpty { "(no output)" }
                val step = AgentStep(resumeSession.steps.size + 1, resumeSession.pendingReason, resumeSession.pendingCmd, rec.exitCode, rec.durationMs, display)
                resumeSession.steps.add(step)
                onStep?.invoke(step)
                appendToolTurn(resumeSession, outTxt, rec.exitCode != 0)
            } else {
                val step = AgentStep(resumeSession.steps.size + 1, resumeSession.pendingReason, resumeSession.pendingCmd, -1, 0L, "Skipped by operator.")
                resumeSession.steps.add(step)
                onStep?.invoke(step)
                appendToolTurn(resumeSession, "User declined executing this action. Explain alternatives or finish.", true)
            }
            resumeSession
        } else {
            val kind: String
            val model: String
            val key: String
            val baseUrl: String
            val endpoint: String
            if (vpsAgent != null) {
                kind = vpsAgent.kind
                model = vpsAgent.selectedModel.ifEmpty { "llama3.2" }
                key = ""
                baseUrl = ""
                endpoint = vpsAgent.endpoint
            } else {
                if (apiConfig.apiKey.isBlank()) {
                    return AgentRunOutcome("error", "API Key Required", emptyList(), "Please save an API key first.")
                }
                kind = apiConfig.provider
                model = apiConfig.model.ifBlank { defaultModelFor(kind) }
                key = apiConfig.apiKey
                baseUrl = apiConfig.baseUrl
                endpoint = ""
            }
            val msgs = mutableListOf<JSONObject>()
            val recent = priorChat.filter { it.role == "user" || it.role == "assistant" }.takeLast(6)
            for (item in recent) {
                msgs.add(JSONObject().put("role", item.role).put("content", item.text.take(3000)))
            }
            msgs.add(
                JSONObject().apply {
                    put("role", "user")
                    put("content", "Target VPS: $hostCtx\nWorking Directory: $cwd\n\nTask: $prompt")
                }
            )
            AgentLoopSession(kind, model, key, baseUrl, endpoint, cwd, msgs, mutableListOf(), "", "", JSONObject(), "", "", "")
        }

        val modeLabel = if (vpsAgent != null) "VPS ${vpsAgent.label}" else "API Key (${session.backendKind} · ${session.model})"
        var lastText = ""
        repeat(12) {
            if (cancelFlag?.get() == true) {
                return AgentRunOutcome("stopped", modeLabel, session.steps.toList(), "Stopped by user.")
            }
            val step = callLlmStep(host, session)
            lastText = step.text
            if (step.toolName.isEmpty()) {
                return AgentRunOutcome("completed", modeLabel, session.steps.toList(), lastText.ifEmpty { "Completed." })
            }
            val (dispCmd, execCmd) = buildExecForTool(step.toolName, step.args, session.cwd)
            if (dispCmd.isBlank()) {
                return AgentRunOutcome("completed", modeLabel, session.steps.toList(), lastText.ifEmpty { "Completed." })
            }

            if (!autoExecute) {
                val nextSession = session.copy(
                    pendingToolName = step.toolName,
                    pendingToolId = step.toolId,
                    pendingRawTurn = step.rawTurn,
                    pendingCmd = dispCmd,
                    pendingExecCmd = execCmd,
                    pendingReason = step.reason.ifEmpty { lastText.ifEmpty { "Proposed action" } },
                )
                return AgentRunOutcome(
                    status = "awaiting_approval",
                    usedMode = modeLabel,
                    steps = session.steps.toList(),
                    summary = lastText,
                    pending = PendingApproval(dispCmd, nextSession.pendingReason, nextSession),
                )
            }

            val rec = ssh.execCommand(host, execCmd, 45_000)
            val outTxt = JSONObject().apply {
                put("exitCode", rec.exitCode)
                put("stdout", rec.stdout.take(12_000))
                put("stderr", rec.stderr.take(4_000))
            }.toString()
            val display = listOf(rec.stdout, if (rec.stderr.isNotBlank()) "[stderr]\n${rec.stderr}" else "")
                .filter { it.isNotBlank() }.joinToString("\n").trim().ifEmpty { "(no output)" }
            val stepRec = AgentStep(session.steps.size + 1, step.reason.ifEmpty { lastText }, dispCmd, rec.exitCode, rec.durationMs, display)
            session.steps.add(stepRec)
            onStep?.invoke(stepRec)

            val temp = session.copy(pendingToolName = step.toolName, pendingToolId = step.toolId, pendingRawTurn = step.rawTurn)
            appendToolTurn(temp, outTxt, rec.exitCode != 0)
        }
        return AgentRunOutcome("completed", modeLabel, session.steps.toList(), lastText.ifEmpty { "Reached step limit (12 steps)." })
    }

    private data class LlmStepResult(
        val text: String,
        val toolName: String,
        val toolId: String,
        val args: JSONObject,
        val reason: String,
        val rawTurn: JSONObject,
    )

    private fun anthropicTools(): JSONArray = JSONArray().apply {
        put(JSONObject().apply {
            put("name", "run_ssh_command")
            put("description", "Execute any shell command on the target VPS.")
            put("strict", true)
            put("input_schema", JSONObject().apply {
                put("type", "object")
                put("additionalProperties", false)
                put("properties", JSONObject().apply {
                    put("cmd", JSONObject().put("type", "string"))
                    put("reason", JSONObject().put("type", "string"))
                })
                put("required", JSONArray().put("cmd").put("reason"))
            })
        })
        put(JSONObject().apply {
            put("name", "read_vps_file")
            put("description", "Read lines from a file on the VPS with line numbers.")
            put("strict", true)
            put("input_schema", JSONObject().apply {
                put("type", "object")
                put("additionalProperties", false)
                put("properties", JSONObject().apply {
                    put("path", JSONObject().put("type", "string"))
                    put("startLine", JSONObject().put("type", "integer"))
                    put("endLine", JSONObject().put("type", "integer"))
                })
                put("required", JSONArray().put("path").put("startLine").put("endLine"))
            })
        })
        put(JSONObject().apply {
            put("name", "write_vps_file")
            put("description", "Create or overwrite a file on the VPS.")
            put("strict", true)
            put("input_schema", JSONObject().apply {
                put("type", "object")
                put("additionalProperties", false)
                put("properties", JSONObject().apply {
                    put("path", JSONObject().put("type", "string"))
                    put("content", JSONObject().put("type", "string"))
                    put("reason", JSONObject().put("type", "string"))
                })
                put("required", JSONArray().put("path").put("content").put("reason"))
            })
        })
    }

    private fun openAiTools(): JSONArray = JSONArray().apply {
        fun fn(name: String, desc: String, props: JSONObject, req: List<String>) = JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", name)
                put("description", desc)
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", props)
                    put("required", JSONArray(req))
                })
            })
        }
        put(fn("run_ssh_command", "Execute a shell command on the VPS.", JSONObject().apply {
            put("cmd", JSONObject().put("type", "string"))
            put("reason", JSONObject().put("type", "string"))
        }, listOf("cmd", "reason")))
        put(fn("read_vps_file", "Read lines from a file on the VPS.", JSONObject().apply {
            put("path", JSONObject().put("type", "string"))
            put("startLine", JSONObject().put("type", "integer"))
            put("endLine", JSONObject().put("type", "integer"))
        }, listOf("path")))
        put(fn("write_vps_file", "Write content to a file on the VPS.", JSONObject().apply {
            put("path", JSONObject().put("type", "string"))
            put("content", JSONObject().put("type", "string"))
            put("reason", JSONObject().put("type", "string"))
        }, listOf("path", "content", "reason")))
    }

    private fun httpPostJson(urlStr: String, headers: Map<String, String>, body: JSONObject): JSONObject {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 60_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            for ((k, v) in headers) setRequestProperty(k, v)
        }
        OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body.toString()) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code !in 200..299) {
            error("HTTP $code: ${text.take(300)}")
        }
        return JSONObject(text)
    }

    private fun callVpsLocalHttp(host: VpsHost, urlStr: String, payload: JSONObject): JSONObject {
        val py = "import sys, urllib.request\n" +
            "req = urllib.request.Request('$urlStr', data=sys.stdin.buffer.read(), headers={'Content-Type':'application/json'}, method='POST')\n" +
            "print(urllib.request.urlopen(req, timeout=90).read().decode())\n"
        val cmd = "printf %s ${shQuote(payload.toString())} | python3 -c ${shQuote(py)}"
        val rec = ssh.execCommand(host, cmd, 95_000)
        if (rec.exitCode != 0) error(rec.stderr.ifBlank { rec.stdout })
        return JSONObject(rec.stdout)
    }

    private fun callLlmStep(host: VpsHost, s: AgentLoopSession): LlmStepResult {
        when (s.backendKind) {
            "anthropic" -> {
                val payload = JSONObject().apply {
                    put("model", s.model.ifBlank { "claude-opus-5-5" })
                    put("max_tokens", 8192)
                    put("system", SYSTEM_PROMPT)
                    put("messages", JSONArray(s.messages))
                    put("tools", anthropicTools())
                    put("tool_choice", JSONObject().put("type", "auto"))
                }
                val resp = httpPostJson(
                    "https://api.anthropic.com/v1/messages",
                    mapOf("x-api-key" to s.apiKey, "anthropic-version" to "2023-06-01"),
                    payload,
                )
                if (resp.optString("stop_reason") == "refusal") {
                    error("Request refused by model safety policy.")
                }
                val content = resp.optJSONArray("content") ?: JSONArray()
                val texts = mutableListOf<String>()
                var tName = ""; var tId = ""; var tArgs = JSONObject(); var reason = ""
                for (i in 0 until content.length()) {
                    val blk = content.getJSONObject(i)
                    when (blk.optString("type")) {
                        "text" -> texts.add(blk.optString("text"))
                        "tool_use" -> if (tName.isEmpty()) {
                            tName = blk.optString("name")
                            tId = blk.optString("id")
                            tArgs = blk.optJSONObject("input") ?: JSONObject()
                            reason = tArgs.optString("reason", tName).trim()
                        }
                    }
                }
                return LlmStepResult(texts.joinToString("\n").trim(), tName, tId, tArgs, reason, JSONObject().put("role", "assistant").put("content", content))
            }

            "gemini" -> {
                val contents = JSONArray()
                for (m in s.messages) {
                    if (m.has("parts")) {
                        contents.put(m)
                    } else {
                        val role = if (m.optString("role") == "assistant") "model" else "user"
                        contents.put(JSONObject().put("role", role).put("parts", JSONArray().put(JSONObject().put("text", m.optString("content")))))
                    }
                }
                val decls = JSONArray().apply {
                    put(JSONObject().apply {
                        put("name", "run_ssh_command")
                        put("description", "Execute a shell command on the VPS.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("cmd", JSONObject().put("type", "STRING"))
                                put("reason", JSONObject().put("type", "STRING"))
                            })
                            put("required", JSONArray().put("cmd").put("reason"))
                        })
                    })
                    put(JSONObject().apply {
                        put("name", "read_vps_file")
                        put("description", "Read lines from a file on the VPS.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("path", JSONObject().put("type", "STRING"))
                                put("startLine", JSONObject().put("type", "INTEGER"))
                                put("endLine", JSONObject().put("type", "INTEGER"))
                            })
                            put("required", JSONArray().put("path"))
                        })
                    })
                    put(JSONObject().apply {
                        put("name", "write_vps_file")
                        put("description", "Write a file on the VPS.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("path", JSONObject().put("type", "STRING"))
                                put("content", JSONObject().put("type", "STRING"))
                                put("reason", JSONObject().put("type", "STRING"))
                            })
                            put("required", JSONArray().put("path").put("content").put("reason"))
                        })
                    })
                }
                val payload = JSONObject().apply {
                    put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT))))
                    put("contents", contents)
                    put("tools", JSONArray().put(JSONObject().put("functionDeclarations", decls)))
                }
                val url = "https://generativelanguage.googleapis.com/v1beta/models/${URLEncoder.encode(s.model, "UTF-8")}:generateContent?key=${URLEncoder.encode(s.apiKey, "UTF-8")}"
                val resp = httpPostJson(url, emptyMap(), payload)
                val cand = resp.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content") ?: JSONObject()
                val parts = cand.optJSONArray("parts") ?: JSONArray()
                val texts = mutableListOf<String>()
                var tName = ""; var tArgs = JSONObject(); var reason = ""
                for (i in 0 until parts.length()) {
                    val p = parts.getJSONObject(i)
                    if (p.has("text")) texts.add(p.optString("text"))
                    if (p.has("functionCall") && tName.isEmpty()) {
                        val fc = p.getJSONObject("functionCall")
                        tName = fc.optString("name")
                        tArgs = fc.optJSONObject("args") ?: JSONObject()
                        reason = tArgs.optString("reason", tName).trim()
                    }
                }
                return LlmStepResult(texts.joinToString("\n").trim(), tName, "gem", tArgs, reason, cand)
            }

            "ollama_api" -> {
                val olMsgs = JSONArray().put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
                for (m in s.messages) olMsgs.put(m)
                val payload = JSONObject().apply {
                    put("model", s.model)
                    put("stream", false)
                    put("messages", olMsgs)
                    put("tools", openAiTools())
                }
                val resp = callVpsLocalHttp(host, "http://127.0.0.1:11434/api/chat", payload)
                val msg = resp.optJSONObject("message") ?: JSONObject()
                val tcalls = msg.optJSONArray("tool_calls") ?: JSONArray()
                var tName = ""; var tArgs = JSONObject(); var reason = ""
                if (tcalls.length() > 0) {
                    val fn = tcalls.getJSONObject(0).optJSONObject("function")
                    tName = fn?.optString("name").orEmpty()
                    tArgs = fn?.optJSONObject("arguments") ?: JSONObject()
                    reason = tArgs.optString("reason", tName).trim()
                }
                return LlmStepResult(msg.optString("content").trim(), tName, "ol", tArgs, reason, msg)
            }

            else -> { // openai, openai_compatible, openai_local
                val oaiMsgs = JSONArray().put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
                for (m in s.messages) oaiMsgs.put(m)
                val payload = JSONObject().apply {
                    put("model", s.model.ifBlank { "gpt-4o" })
                    put("messages", oaiMsgs)
                    put("tools", openAiTools())
                }
                val resp = if (s.backendKind == "openai_local") {
                    callVpsLocalHttp(host, "${s.endpoint.trimEnd('/')}/chat/completions", payload)
                } else {
                    val base = s.baseUrl.ifBlank { "https://api.openai.com/v1" }.trimEnd('/')
                    httpPostJson("$base/chat/completions", mapOf("Authorization" to "Bearer ${s.apiKey}"), payload)
                }
                val msg = resp.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message") ?: JSONObject()
                val tcalls = msg.optJSONArray("tool_calls") ?: JSONArray()
                var tName = ""; var tId = ""; var tArgs = JSONObject(); var reason = ""
                if (tcalls.length() > 0) {
                    val tc = tcalls.getJSONObject(0)
                    tId = tc.optString("id")
                    val fn = tc.optJSONObject("function")
                    tName = fn?.optString("name").orEmpty()
                    val argsRaw = fn?.optString("arguments", "{}").orEmpty()
                    tArgs = runCatching { JSONObject(argsRaw) }.getOrDefault(JSONObject())
                    reason = tArgs.optString("reason", tName).trim()
                }
                return LlmStepResult(msg.optString("content").trim(), tName, tId, tArgs, reason, msg)
            }
        }
    }

    private fun appendToolTurn(s: AgentLoopSession, toolOutput: String, isError: Boolean) {
        when (s.backendKind) {
            "anthropic" -> {
                s.messages.add(s.pendingRawTurn)
                s.messages.add(JSONObject().apply {
                    put("role", "user")
                    put("content", JSONArray().put(JSONObject().apply {
                        put("type", "tool_result")
                        put("tool_use_id", s.pendingToolId)
                        put("content", toolOutput)
                        put("is_error", isError)
                    }))
                })
            }
            "gemini" -> {
                s.messages.add(s.pendingRawTurn)
                s.messages.add(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("functionResponse", JSONObject().apply {
                        put("name", s.pendingToolName.ifEmpty { "run_ssh_command" })
                        put("response", JSONObject().put("output", toolOutput))
                    })))
                })
            }
            "ollama_api" -> {
                s.messages.add(s.pendingRawTurn)
                s.messages.add(JSONObject().put("role", "tool").put("content", toolOutput))
            }
            else -> {
                s.messages.add(s.pendingRawTurn)
                s.messages.add(JSONObject().apply {
                    put("role", "tool")
                    put("tool_call_id", s.pendingToolId)
                    put("content", toolOutput)
                })
            }
        }
    }
}
