#!/usr/bin/env python3
"""Agentic VPS automation: auto-detects VPS AI agents or falls back to API key tool-use loop."""

from __future__ import annotations

import json
import shlex
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any, Callable

class AgentCancelled(Exception):
    """Raised when the operator cancels a running agent task between steps."""


EXTRA_PATH = (
    "$PATH:$HOME/.local/bin:$HOME/.npm-global/bin:$HOME/.bun/bin:"
    "$HOME/.cargo/bin:$HOME/go/bin:$HOME/.hermes/hermes-agent/venv/bin:"
    "$HOME/.openclaw/bin:/usr/local/bin:/opt/homebrew/bin"
)

DETECT_CMD = r"""sh -c '
export PATH="$PATH:$HOME/.local/bin:$HOME/.npm-global/bin:$HOME/.bun/bin:$HOME/.cargo/bin:$HOME/go/bin:$HOME/.hermes/hermes-agent/venv/bin:$HOME/.openclaw/bin:/usr/local/bin:/opt/homebrew/bin"
for d in "$HOME"/.nvm/versions/node/*/bin; do [ -d "$d" ] && PATH="$PATH:$d"; done
echo "===BINS==="
for b in hermes openclaw zeroclaw nanoclaw picoclaw clawdbot moltbot claude codex gemini opencode aider ollama goose kiro-cli kiro droid amp qwen vibe openhands llm sgpt; do
  p=$(command -v "$b" 2>/dev/null || true)
  if [ -n "$p" ]; then
    echo "$b|$p"
  fi
done
echo "===HOME_AGENTS==="
[ -d "$HOME/.hermes" ] && echo "hermes|$HOME/.hermes"
[ -d "$HOME/.openclaw" ] && echo "openclaw|$HOME/.openclaw"
[ -d "$HOME/.zeroclaw" ] && echo "zeroclaw|$HOME/.zeroclaw"
[ -d "$HOME/.clawdbot" ] && echo "clawdbot|$HOME/.clawdbot"
[ -d "$HOME/.moltbot" ] && echo "moltbot|$HOME/.moltbot"
echo "===OLLAMA==="
if command -v curl >/dev/null 2>&1; then
  curl -sf --max-time 2 http://127.0.0.1:11434/api/tags 2>/dev/null || true
elif command -v python3 >/dev/null 2>&1; then
  python3 -c "import urllib.request; print(urllib.request.urlopen(\"http://127.0.0.1:11434/api/tags\", timeout=2).read().decode())" 2>/dev/null || true
fi
echo ""
echo "===OPENAI_LOCAL==="
for port in 8000 8080 1234 3000 4000 5000 8888 18789 11434; do
  if command -v curl >/dev/null 2>&1; then
    out=$(curl -sf --max-time 1 "http://127.0.0.1:${port}/v1/models" 2>/dev/null || true)
    if [ -n "$out" ]; then
      echo "${port}|${out}"
    fi
  fi
done
echo "===OPENCLAW_GW==="
if command -v curl >/dev/null 2>&1; then
  gw=$(curl -sf --max-time 1 "http://127.0.0.1:18789/health" 2>/dev/null || curl -sf --max-time 1 "http://127.0.0.1:18789/" 2>/dev/null || true)
  [ -n "$gw" ] && echo "18789|active"
fi
echo "===PROCS==="
ps -eo comm,args 2>/dev/null | grep -iE "(^|/)(hermes|openclaw|zeroclaw|nanoclaw|picoclaw|clawdbot|moltbot|ollama|vllm|llama-server|litellm|local-ai|openhands)([[:space:]]|$)" | grep -v grep | head -n 10 || true
'"""

DEFAULT_MODELS = {
    "anthropic": "claude-opus-5-5",
    "openai": "gpt-4o",
    "gemini": "gemini-2.5-pro",
    "openai_compatible": "gpt-4o",
}

SYSTEM_PROMPT = (
    "You are an expert Linux/VPS systems automation assistant. "
    "You operate on the target VPS using the run_ssh_command tool. "
    "Inspect state before making destructive changes, keep commands concise and POSIX-safe, "
    "and provide a clear final summary of findings and actions taken."
)


def mask_api_key(key: str) -> str:
    k = key.strip()
    if not k:
        return ""
    if len(k) <= 10:
        return "*" * len(k)
    return f"{k[:6]}...{k[-4:]}"


def sanitize_agent_config(cfg: dict[str, Any]) -> dict[str, Any]:
    api_key = str(cfg.get("apiKey", "")).strip()
    provider = str(cfg.get("provider", "anthropic")).strip() or "anthropic"
    return {
        "provider": provider,
        "model": str(cfg.get("model") or DEFAULT_MODELS.get(provider, "claude-opus-5-5")).strip(),
        "baseUrl": str(cfg.get("baseUrl", "")).strip(),
        "hasApiKey": bool(api_key),
        "maskedKey": mask_api_key(api_key),
    }


def detect_vps_agents(host: dict[str, Any], run_cmd_fn: Callable[[dict[str, Any], str, int], dict[str, Any]]) -> dict[str, Any]:
    res = run_cmd_fn(host, DETECT_CMD, 12)
    if res["exitCode"] != 0 and "===BINS===" not in res["stdout"]:
        return {
            "ok": False,
            "available": False,
            "error": (res["stderr"] or f"SSH exited {res['exitCode']}").strip(),
            "detected": [],
            "recommended": None,
        }

    sections: dict[str, list[str]] = {}
    cur = None
    for line in res["stdout"].splitlines():
        if line.startswith("===") and line.endswith("==="):
            cur = line.strip("=")
            sections[cur] = []
        elif cur is not None:
            sections[cur].append(line)

    bins: dict[str, str] = {}
    for line in sections.get("BINS", []):
        if "|" in line:
            name, path = line.split("|", 1)
            bins[name.strip()] = path.strip()

    ollama_models: list[str] = []
    ollama_raw = "".join(sections.get("OLLAMA", [])).strip()
    if ollama_raw.startswith("{"):
        try:
            parsed = json.loads(ollama_raw)
            for m in parsed.get("models", []):
                if isinstance(m, dict) and m.get("name"):
                    ollama_models.append(str(m["name"]))
        except Exception:
            pass

    openai_local: list[tuple[int, list[str]]] = []
    for line in sections.get("OPENAI_LOCAL", []):
        if "|" in line:
            port_s, body = line.split("|", 1)
            try:
                port = int(port_s.strip())
                data = json.loads(body)
                models = [str(m.get("id")) for m in data.get("data", []) if isinstance(m, dict) and m.get("id")]
                if models:
                    openai_local.append((port, models))
            except Exception:
                pass

    detected: list[dict[str, Any]] = []

    if ollama_models:
        detected.append({
            "id": "vps-ollama-api",
            "kind": "ollama_api",
            "label": f"Ollama API ({ollama_models[0]})",
            "binary": bins.get("ollama", "http://127.0.0.1:11434"),
            "endpoint": "http://127.0.0.1:11434",
            "models": ollama_models,
            "model": ollama_models[0],
        })

    for port, models in openai_local:
        if port == 11434 and ollama_models:
            continue
        label_prefix = "OpenClaw Gateway" if port == 18789 else f"Local LLM :{port}"
        detected.append({
            "id": f"vps-local-{port}",
            "kind": "openai_local",
            "label": f"{label_prefix} ({models[0]})",
            "binary": f"http://127.0.0.1:{port}/v1",
            "endpoint": f"http://127.0.0.1:{port}/v1",
            "models": models,
            "model": models[0],
        })

    home_agents: dict[str, str] = {}
    for line in sections.get("HOME_AGENTS", []):
        if "|" in line:
            k, v = line.split("|", 1)
            home_agents[k.strip()] = v.strip()

    proc_lines = "\n".join(sections.get("PROCS", [])).lower()
    openclaw_gw_up = bool(sections.get("OPENCLAW_GW"))

    cli_labels = [
        ("hermes", "Hermes Agent CLI"),
        ("openclaw", "OpenClaw Agent"),
        ("zeroclaw", "ZeroClaw Agent"),
        ("nanoclaw", "NanoClaw Agent"),
        ("picoclaw", "PicoClaw Agent"),
        ("clawdbot", "Clawdbot Agent"),
        ("moltbot", "Moltbot Agent"),
        ("claude", "Claude Code CLI"),
        ("codex", "Codex CLI"),
        ("gemini", "Gemini CLI"),
        ("opencode", "OpenCode CLI"),
        ("kiro-cli", "Kiro CLI"),
        ("kiro", "Kiro Agent"),
        ("goose", "Goose CLI"),
        ("aider", "Aider CLI"),
        ("droid", "Factory Droid CLI"),
        ("amp", "Sourcegraph Amp CLI"),
        ("qwen", "Qwen Code CLI"),
        ("vibe", "Mistral Vibe CLI"),
        ("openhands", "OpenHands Agent"),
        ("llm", "LLM CLI"),
        ("sgpt", "ShellGPT CLI"),
    ]
    for bname, label in cli_labels:
        has_bin = bname in bins
        has_home = bname in home_agents
        has_proc = bname in proc_lines or (bname == "openclaw" and openclaw_gw_up)
        if has_bin or has_home or has_proc:
            path_hint = bins.get(bname, "")
            suffix = " (gateway active)" if (bname == "openclaw" and openclaw_gw_up) else (" (dir only)" if not path_hint and has_home else "")
            detected.append({
                "id": f"vps-cli-{bname}",
                "kind": "cli",
                "label": f"{label}{suffix}",
                "binary": bname,
                "path": path_hint,
                "models": [],
                "model": "",
            })

    if "ollama" in bins and not ollama_models:
        detected.append({
            "id": "vps-cli-ollama",
            "kind": "cli",
            "label": "Ollama CLI (service idle)",
            "binary": "ollama",
            "path": bins["ollama"],
            "models": [],
            "model": "llama3.2",
        })

    return {
        "ok": True,
        "available": len(detected) > 0,
        "detected": detected,
        "recommended": detected[0] if detected else None,
    }


def _http_post_json(url: str, headers: dict[str, str], payload: dict[str, Any], timeout: int = 60) -> dict[str, Any]:
    data = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json", **headers}, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as err:
        raw = err.read().decode("utf-8", errors="replace")
        try:
            err_json = json.loads(raw)
            msg = err_json.get("error", {}).get("message") if isinstance(err_json.get("error"), dict) else str(err_json)
        except Exception:
            msg = raw[:400]
        raise RuntimeError(f"LLM API HTTP {err.code}: {msg}") from err


def _call_vps_local_http(
    host: dict[str, Any],
    run_cmd_fn: Callable[[dict[str, Any], str, int], dict[str, Any]],
    url: str,
    payload: dict[str, Any],
) -> dict[str, Any]:
    encoded = json.dumps(payload)
    py_script = (
        "import sys, urllib.request\n"
        f"req = urllib.request.Request({url!r}, data=sys.stdin.buffer.read(), "
        "headers={'Content-Type': 'application/json'}, method='POST')\n"
        "print(urllib.request.urlopen(req, timeout=90).read().decode())\n"
    )
    cmd = f"printf %s {shlex.quote(encoded)} | python3 -c {shlex.quote(py_script)}"
    res = run_cmd_fn(host, cmd, 95)
    if res["exitCode"] != 0:
        raise RuntimeError(f"VPS local AI error: {(res['stderr'] or res['stdout']).strip()}")
    return json.loads(res["stdout"])


def _llm_step(
    backend: dict[str, Any],
    messages: list[dict[str, Any]],
    host: dict[str, Any],
    run_cmd_fn: Callable[[dict[str, Any], str, int], dict[str, Any]],
) -> dict[str, Any]:
    """Unified single-turn LLM call returning {thought, toolCall?: {id, name, cmd, reason}, text?}."""
    kind = backend["kind"]

    if kind == "anthropic":
        api_key = backend["apiKey"]
        model = backend.get("model") or "claude-opus-5-5"
        anth_msgs = []
        for m in messages:
            anth_msgs.append({"role": m["role"], "content": m["content"]})

        payload = {
            "model": model,
            "max_tokens": 4096,
            "system": SYSTEM_PROMPT,
            "messages": anth_msgs,
            "tools": [
                {
                    "name": "run_ssh_command",
                    "description": "Execute a shell command on the target VPS and inspect stdout, stderr, and exitCode.",
                    "strict": True,
                    "input_schema": {
                        "type": "object",
                        "additionalProperties": False,
                        "properties": {
                            "cmd": {"type": "string", "description": "POSIX shell command to execute on the VPS"},
                            "reason": {"type": "string", "description": "Short explanation of why this command is needed"},
                        },
                        "required": ["cmd", "reason"],
                    },
                }
            ],
            "tool_choice": {"type": "auto"},
        }
        resp = _http_post_json(
            "https://api.anthropic.com/v1/messages",
            {"x-api-key": api_key, "anthropic-version": "2023-06-01"},
            payload,
        )
        if resp.get("stop_reason") == "refusal":
            details = resp.get("stop_details") or {}
            raise RuntimeError(f"Model refused request ({details.get('category', 'safety')}): {details.get('explanation', '')}")

        content = resp.get("content", [])
        text_parts = []
        tool_call = None
        for blk in content:
            if blk.get("type") == "text":
                text_parts.append(blk.get("text", ""))
            elif blk.get("type") == "tool_use" and blk.get("name") == "run_ssh_command" and tool_call is None:
                inp = blk.get("input") or {}
                tool_call = {
                    "id": blk.get("id") or uuid.uuid4().hex[:8],
                    "cmd": str(inp.get("cmd", "")).strip(),
                    "reason": str(inp.get("reason", "")).strip(),
                }
        return {
            "assistantContent": content,
            "text": "\n".join(text_parts).strip(),
            "toolCall": tool_call,
        }

    if kind in ("openai", "openai_compatible", "openai_local"):
        model = backend.get("model") or "gpt-4o"
        base = (backend.get("baseUrl") or "https://api.openai.com/v1").rstrip("/")
        if kind == "openai_local":
            base = backend["endpoint"].rstrip("/")

        oai_msgs: list[dict[str, Any]] = [{"role": "system", "content": SYSTEM_PROMPT}]
        for m in messages:
            if m.get("oai_raw"):
                oai_msgs.append(m["oai_raw"])
            else:
                oai_msgs.append({"role": m["role"], "content": m["content"] if isinstance(m["content"], str) else json.dumps(m["content"])})

        payload = {
            "model": model,
            "messages": oai_msgs,
            "tools": [
                {
                    "type": "function",
                    "function": {
                        "name": "run_ssh_command",
                        "description": "Execute a shell command on the target VPS and return stdout, stderr, exitCode.",
                        "parameters": {
                            "type": "object",
                            "properties": {
                                "cmd": {"type": "string"},
                                "reason": {"type": "string"},
                            },
                            "required": ["cmd", "reason"],
                        },
                    },
                }
            ],
        }
        if kind == "openai_local":
            resp = _call_vps_local_http(host, run_cmd_fn, f"{base}/chat/completions", payload)
        else:
            resp = _http_post_json(f"{base}/chat/completions", {"Authorization": f"Bearer {backend['apiKey']}"}, payload)

        choice = (resp.get("choices") or [{}])[0].get("message", {})
        tcalls = choice.get("tool_calls") or []
        tool_call = None
        if tcalls:
            tc = tcalls[0]
            args_raw = tc.get("function", {}).get("arguments", "{}")
            args = json.loads(args_raw) if isinstance(args_raw, str) else args_raw
            tool_call = {
                "id": tc.get("id") or uuid.uuid4().hex[:8],
                "cmd": str(args.get("cmd", "")).strip(),
                "reason": str(args.get("reason", "")).strip(),
                "rawCall": tc,
            }
        return {
            "oaiMessage": choice,
            "text": str(choice.get("content") or "").strip(),
            "toolCall": tool_call,
        }

    if kind == "gemini":
        api_key = backend["apiKey"]
        model = backend.get("model") or "gemini-2.5-pro"
        gem_contents = []
        for m in messages:
            if m.get("gem_raw"):
                gem_contents.append(m["gem_raw"])
            else:
                role = "model" if m["role"] == "assistant" else "user"
                txt = m["content"] if isinstance(m["content"], str) else json.dumps(m["content"])
                gem_contents.append({"role": role, "parts": [{"text": txt}]})

        payload = {
            "systemInstruction": {"parts": [{"text": SYSTEM_PROMPT}]},
            "contents": gem_contents,
            "tools": [
                {
                    "functionDeclarations": [
                        {
                            "name": "run_ssh_command",
                            "description": "Execute a shell command on the target VPS and return stdout, stderr, exitCode.",
                            "parameters": {
                                "type": "OBJECT",
                                "properties": {
                                    "cmd": {"type": "STRING"},
                                    "reason": {"type": "STRING"},
                                },
                                "required": ["cmd", "reason"],
                            },
                        }
                    ]
                }
            ],
        }
        url = f"https://generativelanguage.googleapis.com/v1beta/models/{urllib.parse.quote(model)}:generateContent?key={urllib.parse.quote(api_key)}"
        resp = _http_post_json(url, {}, payload)
        cand = (resp.get("candidates") or [{}])[0].get("content", {})
        parts = cand.get("parts") or []
        texts = []
        tool_call = None
        for p in parts:
            if "text" in p:
                texts.append(p["text"])
            elif "functionCall" in p and tool_call is None:
                fc = p["functionCall"]
                args = fc.get("args") or {}
                tool_call = {
                    "id": uuid.uuid4().hex[:8],
                    "cmd": str(args.get("cmd", "")).strip(),
                    "reason": str(args.get("reason", "")).strip(),
                }
        return {
            "gemContent": cand,
            "text": "\n".join(texts).strip(),
            "toolCall": tool_call,
        }

    if kind == "ollama_api":
        model = backend["model"]
        ol_msgs = [{"role": "system", "content": SYSTEM_PROMPT + "\nRespond with tool calls to run_ssh_command, or final text when done."}]
        for m in messages:
            if m.get("ol_raw"):
                ol_msgs.append(m["ol_raw"])
            else:
                ol_msgs.append({"role": m["role"], "content": m["content"] if isinstance(m["content"], str) else json.dumps(m["content"])})

        payload = {
            "model": model,
            "stream": False,
            "messages": ol_msgs,
            "tools": [
                {
                    "type": "function",
                    "function": {
                        "name": "run_ssh_command",
                        "description": "Execute a shell command on the target VPS.",
                        "parameters": {
                            "type": "object",
                            "properties": {
                                "cmd": {"type": "string"},
                                "reason": {"type": "string"},
                            },
                            "required": ["cmd", "reason"],
                        },
                    },
                }
            ],
        }
        try:
            resp = _call_vps_local_http(host, run_cmd_fn, "http://127.0.0.1:11434/api/chat", payload)
        except RuntimeError:
            # Fallback without tools param if older Ollama model rejects tools
            payload.pop("tools", None)
            resp = _call_vps_local_http(host, run_cmd_fn, "http://127.0.0.1:11434/api/chat", payload)

        msg = resp.get("message") or {}
        tcalls = msg.get("tool_calls") or []
        tool_call = None
        if tcalls:
            fn = tcalls[0].get("function") or {}
            args = fn.get("arguments") or {}
            if isinstance(args, str):
                args = json.loads(args)
            tool_call = {
                "id": uuid.uuid4().hex[:8],
                "cmd": str(args.get("cmd", "")).strip(),
                "reason": str(args.get("reason", "")).strip(),
            }
        return {
            "olMessage": msg,
            "text": str(msg.get("content") or "").strip(),
            "toolCall": tool_call,
        }

    raise ValueError(f"Unsupported backend kind: {kind}")


def _append_assistant_and_tool_result(
    kind: str,
    messages: list[dict[str, Any]],
    step_res: dict[str, Any],
    tool_call: dict[str, Any],
    tool_output: str,
    is_error: bool = False,
) -> None:
    if kind == "anthropic":
        messages.append({"role": "assistant", "content": step_res["assistantContent"]})
        messages.append({
            "role": "user",
            "content": [
                {
                    "type": "tool_result",
                    "tool_use_id": tool_call["id"],
                    "content": tool_output,
                    "is_error": is_error,
                }
            ],
        })
    elif kind in ("openai", "openai_compatible", "openai_local"):
        messages.append({"role": "assistant", "oai_raw": step_res["oaiMessage"]})
        messages.append({
            "role": "tool",
            "oai_raw": {
                "role": "tool",
                "tool_call_id": tool_call["id"],
                "content": tool_output,
            },
        })
    elif kind == "gemini":
        messages.append({"role": "assistant", "gem_raw": step_res["gemContent"]})
        messages.append({
            "role": "user",
            "gem_raw": {
                "role": "user",
                "parts": [
                    {
                        "functionResponse": {
                            "name": "run_ssh_command",
                            "response": {"output": tool_output},
                        }
                    }
                ],
            },
        })
    elif kind == "ollama_api":
        messages.append({"role": "assistant", "ol_raw": step_res["olMessage"]})
        messages.append({"role": "tool", "ol_raw": {"role": "tool", "content": tool_output}})


def run_vps_cli_agent(
    host: dict[str, Any],
    run_cmd_fn: Callable[[dict[str, Any], str, int], dict[str, Any]],
    vps_agent: dict[str, Any],
    prompt: str,
    host_context: str,
    auto_execute: bool,
) -> dict[str, Any]:
    binary = vps_agent.get("binary", "")
    full_prompt = f"VPS Context: {host_context}\n\nTask: {prompt}"
    if not auto_execute:
        full_prompt += "\n(Read-only check only: inspect status or propose exact commands without making destructive changes.)"

    q_prompt = shlex.quote(full_prompt)
    path_export = (
        f'export PATH="{EXTRA_PATH}" CI=1 TERM=dumb NO_COLOR=1 PYTHONUNBUFFERED=1; '
        'for d in "$HOME"/.nvm/versions/node/*/bin "$HOME"/.local/share/pipx/venvs/*/bin; do [ -d "$d" ] && PATH="$PATH:$d"; done; '
        'RUN_TO=""; command -v timeout >/dev/null 2>&1 && RUN_TO="timeout -k 5 85"'
    )
    exe = shlex.quote(vps_agent.get("path") or binary)
    display_cmd = f"{binary} -p ..."
    if binary == "hermes":
        display_cmd = "hermes chat -Q --oneshot -q ..."
        cli_cmd = (
            f'{path_export}; HB={exe if vps_agent.get("path") else "$(command -v hermes 2>/dev/null || ls \"$HOME\"/.hermes/hermes-agent/venv/bin/hermes \"$HOME\"/hermes-agent/.venv/bin/hermes 2>/dev/null | head -n1)"}; '
            '[ -z "$HB" ] && { echo "hermes binary not found" >&2; exit 127; }; '
            'HLP=$("$HB" chat --help </dev/null 2>&1 || true); '
            'QFLAG=""; printf "%s" "$HLP" | grep -q -- "-Q" && QFLAG="-Q"; '
            'ONESHOT=""; printf "%s" "$HLP" | grep -q -- "--oneshot" && ONESHOT="--oneshot"; '
            + ('YOLO=""; printf "%s" "$HLP" | grep -q -- "--yolo" && YOLO="--yolo"; ' if auto_execute else 'YOLO=""; ')
            + f'$RUN_TO "$HB" chat $QFLAG $ONESHOT $YOLO -q {q_prompt} </dev/null'
        )
    elif binary == "openclaw":
        cli_cmd = f'{path_export}; $RUN_TO {exe} agent --message {q_prompt} </dev/null'
    elif binary == "zeroclaw":
        cli_cmd = f'{path_export}; $RUN_TO {exe} agent -m {q_prompt} </dev/null'
    elif binary in ("nanoclaw", "picoclaw", "clawdbot", "moltbot"):
        cli_cmd = f'{path_export}; $RUN_TO {exe} agent --message {q_prompt} </dev/null'
    elif binary == "claude":
        perm = "--dangerously-skip-permissions" if auto_execute else "--permission-mode plan"
        cli_cmd = f'{path_export}; $RUN_TO {exe} -p {q_prompt} {perm} --output-format text </dev/null'
    elif binary == "codex":
        cli_cmd = f'{path_export}; $RUN_TO {exe} exec {q_prompt} </dev/null'
    elif binary == "gemini":
        cli_cmd = f'{path_export}; $RUN_TO {exe} -p {q_prompt} </dev/null'
    elif binary == "opencode":
        cli_cmd = f'{path_export}; $RUN_TO {exe} run {q_prompt} </dev/null'
    elif binary in ("kiro-cli", "kiro"):
        cli_cmd = f'{path_export}; $RUN_TO {exe} chat --no-interactive {q_prompt} </dev/null'
    elif binary == "goose":
        cli_cmd = f'{path_export}; $RUN_TO {exe} run -t {q_prompt} </dev/null'
    elif binary == "ollama":
        model = shlex.quote(vps_agent.get("model") or "llama3.2")
        cli_cmd = f"{path_export}; $RUN_TO {exe} run {model} {q_prompt} </dev/null"
    elif binary == "aider":
        yes_flag = "--yes-always" if auto_execute else "--dry-run"
        cli_cmd = f'{path_export}; $RUN_TO {exe} {yes_flag} --message {q_prompt} </dev/null'
    else:
        cli_cmd = f'{path_export}; $RUN_TO {exe} {q_prompt} </dev/null'

    res = run_cmd_fn(host, cli_cmd, 95)
    output = (res["stdout"] or res["stderr"] or "(no output)").strip()
    return {
        "status": "completed" if res["exitCode"] == 0 else "error",
        "usedMode": f"vps-cli:{binary}",
        "steps": [
            {
                "step": 1,
                "reason": f"Delegated task directly to {vps_agent.get('label', binary)} on VPS",
                "cmd": display_cmd,
                "exitCode": res["exitCode"],
                "durationMs": res["durationMs"],
                "stdout": res["stdout"][:24000],
                "stderr": res["stderr"][:8000],
            }
        ],
        "summary": output,
    }


def run_agentic_loop(
    host: dict[str, Any],
    run_cmd_fn: Callable[[dict[str, Any], str, int], dict[str, Any]],
    agent_cfg: dict[str, Any],
    payload: dict[str, Any],
    on_event: Callable[[dict[str, Any]], None] | None = None,
    should_cancel: Callable[[], bool] | None = None,
) -> dict[str, Any]:
    """Run or resume an agentic automation loop.

    on_event streams progress (thinking/step/awaiting_approval/completed) to the caller.
    should_cancel is polled between steps so a sidecar can stop a long run.
    """
    def emit(ev: dict[str, Any]) -> None:
        if on_event:
            try:
                on_event(ev)
            except Exception:
                pass

    session = payload.get("session")
    auto_execute = bool(payload.get("autoExecute", False))

    if session:
        backend = session["backend"]
        messages = session["messages"]
        steps = session["steps"]
        pending = session.get("pending")
        decision = payload.get("decision", "approve")
        if pending:
            if decision == "approve":
                cmd = pending["cmd"]
                res = run_cmd_fn(host, cmd, 30)
                tool_out = json.dumps({
                    "exitCode": res["exitCode"],
                    "stdout": res["stdout"][:12000],
                    "stderr": res["stderr"][:4000],
                })
                steps.append({
                    "step": len(steps) + 1,
                    "reason": pending["reason"],
                    "cmd": cmd,
                    "exitCode": res["exitCode"],
                    "durationMs": res["durationMs"],
                    "stdout": res["stdout"][:16000],
                    "stderr": res["stderr"][:6000],
                })
                emit({"type": "step", "step": steps[-1], "steps": steps})
                _append_assistant_and_tool_result(backend["kind"], messages, pending["stepRes"], pending["toolCall"], tool_out, is_error=res["exitCode"] != 0)
            else:
                steps.append({
                    "step": len(steps) + 1,
                    "reason": pending["reason"],
                    "cmd": pending["cmd"],
                    "exitCode": -1,
                    "durationMs": 0,
                    "stdout": "",
                    "stderr": "Command skipped/denied by operator.",
                })
                emit({"type": "step", "step": steps[-1], "steps": steps})
                _append_assistant_and_tool_result(
                    backend["kind"],
                    messages,
                    pending["stepRes"],
                    pending["toolCall"],
                    "User declined executing this command. Explain alternatives or finish safely.",
                    is_error=True,
                )
    else:
        prompt = str(payload.get("prompt", "")).strip()
        if not prompt:
            raise ValueError("prompt is required")
        host_ctx = str(payload.get("hostContext", "")).strip() or f"{host.get('name')} ({host.get('host')})"
        mode = str(payload.get("mode", "auto"))
        vps_agent = payload.get("vpsAgent")

        if mode in ("auto", "vps") and isinstance(vps_agent, dict) and vps_agent.get("kind"):
            if vps_agent["kind"] == "cli":
                return run_vps_cli_agent(host, run_cmd_fn, vps_agent, prompt, host_ctx, auto_execute)
            backend = {
                "kind": vps_agent["kind"],
                "model": vps_agent.get("model") or "llama3.2",
                "endpoint": vps_agent.get("endpoint", "http://127.0.0.1:11434"),
                "label": vps_agent.get("label", "VPS Local AI"),
            }
        else:
            api_key = str(agent_cfg.get("apiKey", "")).strip()
            if not api_key:
                raise ValueError("API key not configured and no VPS AI agent selected")
            provider = str(agent_cfg.get("provider", "anthropic")).strip()
            backend = {
                "kind": provider,
                "apiKey": api_key,
                "model": str(agent_cfg.get("model") or DEFAULT_MODELS.get(provider, "claude-opus-5-5")).strip(),
                "baseUrl": str(agent_cfg.get("baseUrl", "")).strip(),
                "label": f"API Key ({provider})",
            }

        steps = []
        messages = [
            {
                "role": "user",
                "content": f"Target VPS Context: {host_ctx}\n\nGoal: {prompt}",
            }
        ]

    # Run tool loop (up to 6 steps per request)
    max_iters = 6
    last_text = ""
    for _ in range(max_iters):
        if should_cancel and should_cancel():
            raise AgentCancelled("Cancelled by operator")
        emit({"type": "thinking", "step": len(steps) + 1})
        step_res = _llm_step(backend, messages, host, run_cmd_fn)
        last_text = step_res.get("text", "")
        tc = step_res.get("toolCall")
        if not tc or not tc.get("cmd"):
            out = {
                "status": "completed",
                "usedMode": backend.get("label", backend["kind"]),
                "steps": steps,
                "summary": last_text or "Completed.",
            }
            emit({"type": "completed", **out})
            return out

        if not auto_execute:
            out = {
                "status": "awaiting_approval",
                "usedMode": backend.get("label", backend["kind"]),
                "steps": steps,
                "pendingAction": {
                    "id": tc["id"],
                    "cmd": tc["cmd"],
                    "reason": tc["reason"] or last_text or "Proposed command",
                    "thought": last_text,
                },
                "session": {
                    "backend": backend,
                    "messages": messages,
                    "steps": steps,
                    "pending": {
                        "cmd": tc["cmd"],
                        "reason": tc["reason"],
                        "stepRes": step_res,
                        "toolCall": tc,
                    },
                },
            }
            emit({"type": "awaiting_approval", **out})
            return out

        res = run_cmd_fn(host, tc["cmd"], 30)
        tool_out = json.dumps({
            "exitCode": res["exitCode"],
            "stdout": res["stdout"][:12000],
            "stderr": res["stderr"][:4000],
        })
        steps.append({
            "step": len(steps) + 1,
            "reason": tc["reason"] or last_text,
            "cmd": tc["cmd"],
            "exitCode": res["exitCode"],
            "durationMs": res["durationMs"],
            "stdout": res["stdout"][:16000],
            "stderr": res["stderr"][:6000],
        })
        emit({"type": "step", "step": steps[-1], "steps": steps})
        _append_assistant_and_tool_result(backend["kind"], messages, step_res, tc, tool_out, is_error=res["exitCode"] != 0)

    out = {
        "status": "completed",
        "usedMode": backend.get("label", backend["kind"]),
        "steps": steps,
        "summary": last_text or "Reached step limit for this turn.",
    }
    emit({"type": "completed", **out})
    return out
