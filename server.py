#!/usr/bin/env python3
"""VPS Ops Console — Zero-dependency monitoring & SSH execution server."""

from __future__ import annotations

import base64
import gzip
import hashlib
import hmac
import http.cookies
import http.server
import json
import mimetypes
import os
import re
import secrets
import select
import shlex
import signal
import socket
import socketserver
import struct
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any

try:
    import fcntl
    import pty
    import termios
    HAS_PTY = True
except ImportError:
    fcntl = None  # type: ignore[assignment]
    pty = None  # type: ignore[assignment]
    termios = None  # type: ignore[assignment]
    HAS_PTY = False

import agent

APP_VERSION = "1.1.0"
BASE_DIR = Path(__file__).resolve().parent
PUBLIC_DIR = Path(os.environ.get("SERVOPS_PUBLIC_DIR", "").strip() or (BASE_DIR / "public")).resolve()
DATA_DIR = Path(os.environ.get("SERVOPS_DATA_DIR", "").strip() or (BASE_DIR / "data")).resolve()
SOCKETS_DIR = DATA_DIR / "sockets"
HOSTS_FILE = DATA_DIR / "hosts.json"
HISTORY_FILE = DATA_DIR / "history.json"
TASKS_FILE = DATA_DIR / "tasks.json"
AGENT_CONFIG_FILE = DATA_DIR / "agent_config.json"
AGENT_THREADS_FILE = DATA_DIR / "agent_threads.json"
MAX_AGENT_THREADS = 50
MAX_AGENT_PROMPT = 8000
AGENT_TASK_TTL_SEC = 2 * 3600

WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
HOST_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,252}$")
USER_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9._-]{0,63}$")

DATA_DIR.mkdir(parents=True, exist_ok=True)
SOCKETS_DIR.mkdir(parents=True, exist_ok=True)
if os.name != "nt":
    os.chmod(DATA_DIR, 0o700)
    os.chmod(SOCKETS_DIR, 0o700)

STORE_LOCK = threading.Lock()
METRICS_LOCK = threading.Lock()
STATIC_CACHE: dict[str, tuple[int, int, str, bytes, bytes]] = {}
STATIC_LOCK = threading.Lock()
ACCOUNT_CACHE: dict[str, tuple[float, dict[str, Any]]] = {}
ACCOUNT_LOCK = threading.Lock()
VAULT_LOCK = threading.Lock()
EPHEMERAL_CREDS: dict[tuple[str, str], dict[str, str]] = {}
EPHEMERAL_LOCK = threading.Lock()

# Live agent tasks. Threads (agent_threads.json) are the durable, display-only view:
# the resumable session stays here so API keys and tool state never hit disk.
AGENT_TASKS: dict[str, dict[str, Any]] = {}
AGENT_TASKS_LOCK = threading.Lock()
DEFAULT_VPS_AUTH_URL = ""
FALLBACK_VPS_AUTH_URL = ""

# In-memory rolling metrics history & previous net byte counters per host_id
METRICS_HISTORY: dict[str, list[dict[str, Any]]] = {}
PREV_NET_SAMPLE: dict[str, tuple[float, int, int]] = {}
MAX_HISTORY_POINTS = 180

DEFAULT_TASKS = [
    {"id": "sys-info", "name": "System & Memory Summary", "cmd": "uname -a && uptime && free -h"},
    {"id": "disk-df", "name": "Disk Usage (df -h)", "cmd": "df -hT -x tmpfs -x devtmpfs"},
    {"id": "top-cpu", "name": "Top Processes (CPU)", "cmd": "ps aux --sort=-%cpu | head -n 15"},
    {"id": "ports", "name": "Listening Ports", "cmd": "ss -tulnp 2>/dev/null || netstat -tulnp 2>/dev/null"},
    {"id": "systemd-failed", "name": "Failed Systemd Units", "cmd": "systemctl --failed --no-pager 2>/dev/null || echo 'systemd not present'"},
    {"id": "journal-tail", "name": "Recent System Logs (40 lines)", "cmd": "journalctl -n 40 --no-pager 2>/dev/null || tail -n 40 /var/log/syslog /var/log/messages 2>/dev/null"},
    {"id": "docker-ps", "name": "Docker Containers", "cmd": "docker ps -a --format 'table {{.Names}}\\t{{.Status}}\\t{{.Ports}}' 2>/dev/null || echo 'docker not installed'"},
    {"id": "root-du", "name": "Top Directories in /", "cmd": "du -xhd1 / 2>/dev/null | sort -hr | head -n 12"},
]

REMOTE_PROBE_CMD = r"""sh -c '
echo "===SYS==="
hostname 2>/dev/null || uname -n
if [ -r /etc/os-release ]; then . /etc/os-release && printf "%s\n" "${PRETTY_NAME:-$(uname -sr)}"; else uname -sr; fi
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


def _cloud_mode() -> bool:
    return os.environ.get("SERVOPS_CLOUD_MODE", "").strip().lower() in ("1", "true", "yes", "on")


def _safe_chmod(path: Path | str, mode: int) -> None:
    if os.name != "nt":
        try:
            os.chmod(path, mode)
        except OSError:
            pass


def _user_key_from_user(user: dict[str, Any] | None) -> str:
    if not isinstance(user, dict):
        return "default"
    raw_id = user.get("id")
    if raw_id is not None and str(raw_id).strip():
        clean = re.sub(r"[^A-Za-z0-9_-]", "", str(raw_id))[:32]
        if clean:
            return f"u_{clean}"
    uname = str(user.get("username") or user.get("email") or "").strip()
    if uname:
        return "u_" + hashlib.sha256(uname.encode("utf-8")).hexdigest()[:16]
    return "default"


def _user_data_dir(user_key: str = "default") -> Path:
    if not user_key or user_key == "default":
        DATA_DIR.mkdir(parents=True, exist_ok=True)
        _safe_chmod(DATA_DIR, 0o700)
        return DATA_DIR
    safe_key = re.sub(r"[^A-Za-z0-9_-]", "", user_key)[:40] or "default"
    d = DATA_DIR / "users" / safe_key
    d.mkdir(parents=True, exist_ok=True)
    _safe_chmod(d, 0o700)
    return d


def _hosts_file(user_key: str = "default") -> Path:
    return HOSTS_FILE if user_key == "default" else (_user_data_dir(user_key) / "hosts.json")


def _tasks_file(user_key: str = "default") -> Path:
    return TASKS_FILE if user_key == "default" else (_user_data_dir(user_key) / "tasks.json")


def _history_file(user_key: str = "default") -> Path:
    return HISTORY_FILE if user_key == "default" else (_user_data_dir(user_key) / "history.json")


def _agent_config_file(user_key: str = "default") -> Path:
    return AGENT_CONFIG_FILE if user_key == "default" else (_user_data_dir(user_key) / "agent_config.json")


def _agent_threads_file(user_key: str = "default") -> Path:
    return AGENT_THREADS_FILE if user_key == "default" else (_user_data_dir(user_key) / "agent_threads.json")


def _sockets_dir(user_key: str = "default") -> Path:
    sdir = SOCKETS_DIR if user_key == "default" else (_user_data_dir(user_key) / "sockets")
    sdir.mkdir(parents=True, exist_ok=True)
    _safe_chmod(sdir, 0o700)
    return sdir


# --- Zero-dependency Authenticated Credential Vault (HMAC-SHA256 CTR + EtM) ---

def _get_vault_master_key() -> bytes:
    env_key = os.environ.get("SERVOPS_VAULT_KEY", "").strip()
    if env_key:
        return hashlib.sha256(b"servops-vault-env-v1:" + env_key.encode("utf-8")).digest()
    key_path = DATA_DIR / ".vault.key"
    with VAULT_LOCK:
        if key_path.is_file():
            raw = key_path.read_text(encoding="utf-8").strip()
            if raw:
                return hashlib.sha256(b"servops-vault-file-v1:" + raw.encode("utf-8")).digest()
        DATA_DIR.mkdir(parents=True, exist_ok=True)
        generated = secrets.token_hex(32)
        tmp = key_path.with_suffix(".tmp")
        tmp.write_text(generated + "\n", encoding="utf-8")
        _safe_chmod(tmp, 0o600)
        tmp.replace(key_path)
        _safe_chmod(key_path, 0o600)
        return hashlib.sha256(b"servops-vault-file-v1:" + generated.encode("utf-8")).digest()


def _vault_keystream(enc_key: bytes, nonce: bytes, length: int) -> bytes:
    out = bytearray()
    counter = 0
    while len(out) < length:
        block = hmac.new(enc_key, nonce + struct.pack(">I", counter), hashlib.sha256).digest()
        out.extend(block)
        counter += 1
    return bytes(out[:length])


def vault_encrypt(plaintext: str) -> str:
    if not plaintext:
        return ""
    if plaintext.startswith("enc:v1:"):
        return plaintext
    master = _get_vault_master_key()
    enc_key = hmac.new(master, b"servops-enc-v1", hashlib.sha256).digest()
    mac_key = hmac.new(master, b"servops-mac-v1", hashlib.sha256).digest()
    nonce = secrets.token_bytes(16)
    pt_bytes = plaintext.encode("utf-8")
    ks = _vault_keystream(enc_key, nonce, len(pt_bytes))
    ct = bytes(a ^ b for a, b in zip(pt_bytes, ks))
    tag = hmac.new(mac_key, b"enc:v1:" + nonce + ct, hashlib.sha256).digest()
    token = base64.urlsafe_b64encode(nonce + tag + ct).decode("ascii")
    return f"enc:v1:{token}"


def vault_decrypt(value: str) -> str:
    if not value:
        return ""
    if not value.startswith("enc:v1:"):
        # Legacy plaintext fallback (automatically upgraded on next write)
        return value
    master = _get_vault_master_key()
    enc_key = hmac.new(master, b"servops-enc-v1", hashlib.sha256).digest()
    mac_key = hmac.new(master, b"servops-mac-v1", hashlib.sha256).digest()
    try:
        raw = base64.urlsafe_b64decode(value[7:].encode("ascii"))
    except Exception as exc:
        raise ValueError("Corrupted encrypted secret") from exc
    if len(raw) < 48:
        raise ValueError("Corrupted encrypted secret")
    nonce, tag, ct = raw[:16], raw[16:48], raw[48:]
    expected = hmac.new(mac_key, b"enc:v1:" + nonce + ct, hashlib.sha256).digest()
    if not hmac.compare_digest(tag, expected):
        raise ValueError("Secret authentication failed (invalid vault key or tampered ciphertext)")
    ks = _vault_keystream(enc_key, nonce, len(ct))
    pt = bytes(a ^ b for a, b in zip(ct, ks))
    return pt.decode("utf-8")


def _set_ephemeral_creds(user_key: str, host_id: str, password: str = "", private_key_pem: str = "") -> None:
    with EPHEMERAL_LOCK:
        if password or private_key_pem:
            EPHEMERAL_CREDS[(user_key, host_id)] = {
                "password": password,
                "privateKeyPem": private_key_pem,
            }
        else:
            EPHEMERAL_CREDS.pop((user_key, host_id), None)


def _get_ephemeral_creds(user_key: str, host_id: str) -> dict[str, str]:
    with EPHEMERAL_LOCK:
        return dict(EPHEMERAL_CREDS.get((user_key, host_id), {}))


def _clear_user_ephemeral_creds(user_key: str) -> None:
    with EPHEMERAL_LOCK:
        keys = [k for k in EPHEMERAL_CREDS if k[0] == user_key]
        for k in keys:
            EPHEMERAL_CREDS.pop(k, None)


def _read_json(path: Path, default: Any) -> Any:
    with STORE_LOCK:
        if not path.exists():
            return default
        try:
            return json.loads(path.read_text(encoding="utf-8"))
        except Exception:
            return default


def _write_json(path: Path, data: Any) -> None:
    with STORE_LOCK:
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, indent=2), encoding="utf-8")
        _safe_chmod(tmp, 0o600)
        tmp.replace(path)


def load_agent_config(user_key: str = "default") -> dict[str, Any]:
    raw = _read_json(_agent_config_file(user_key), {})
    if not isinstance(raw, dict):
        return {}
    cfg = dict(raw)
    if cfg.get("apiKey"):
        try:
            cfg["apiKey"] = vault_decrypt(str(cfg["apiKey"]))
        except ValueError:
            cfg["apiKey"] = ""
    return cfg


def save_agent_config(cfg: dict[str, Any], user_key: str = "default") -> None:
    to_store = dict(cfg)
    raw_key = str(to_store.get("apiKey") or "").strip()
    to_store["apiKey"] = vault_encrypt(raw_key) if raw_key else ""
    _write_json(_agent_config_file(user_key), to_store)


def _valid_agent_id(value: str) -> bool:
    return bool(re.fullmatch(r"[A-Za-z0-9_-]{1,40}", value or ""))


def _trim_agent_steps(steps: Any) -> list[dict[str, Any]]:
    """Bound what reaches disk: agent output is untrusted and can be huge."""
    out: list[dict[str, Any]] = []
    for s in (steps or [])[-20:]:
        if not isinstance(s, dict):
            continue
        item = dict(s)
        item["stdout"] = str(item.get("stdout", ""))[:8000]
        item["stderr"] = str(item.get("stderr", ""))[:4000]
        item["cmd"] = str(item.get("cmd", ""))[:2000]
        item["reason"] = str(item.get("reason", ""))[:1000]
        out.append(item)
    return out


def _load_agent_threads(user_key: str = "default") -> list[dict[str, Any]]:
    data = _read_json(_agent_threads_file(user_key), [])
    return data if isinstance(data, list) else []


def _save_agent_thread(thread: dict[str, Any], user_key: str = "default") -> None:
    threads = [t for t in _load_agent_threads(user_key) if isinstance(t, dict) and t.get("id") != thread.get("id")]
    threads.insert(0, thread)
    _write_json(_agent_threads_file(user_key), threads[:MAX_AGENT_THREADS])


def _get_agent_thread(thread_id: str, user_key: str = "default") -> dict[str, Any] | None:
    for t in _load_agent_threads(user_key):
        if isinstance(t, dict) and t.get("id") == thread_id:
            return t
    return None


def _thread_summary(thread: dict[str, Any]) -> dict[str, Any]:
    return {
        "id": thread.get("id"),
        "hostId": thread.get("hostId"),
        "title": thread.get("title"),
        "status": thread.get("status"),
        "createdAt": thread.get("createdAt"),
        "updatedAt": thread.get("updatedAt"),
        "usedMode": thread.get("usedMode"),
        "stepCount": thread.get("stepCount", len(thread.get("steps") or [])),
    }


def _agent_task_public(task: dict[str, Any]) -> dict[str, Any]:
    return {
        "id": task.get("id"),
        "threadId": task.get("threadId"),
        "hostId": task.get("hostId"),
        "status": task.get("status"),
        "phase": task.get("phase"),
        "steps": task.get("steps") or [],
        "summary": task.get("summary", ""),
        "usedMode": task.get("usedMode", ""),
        "pendingAction": task.get("pendingAction"),
        "error": task.get("error", ""),
        "startedAt": task.get("startedAt"),
        "updatedAt": task.get("updatedAt"),
        "cancelRequested": bool(task.get("cancelRequested")),
    }


def _sync_agent_thread(task_id: str) -> None:
    with AGENT_TASKS_LOCK:
        task = AGENT_TASKS.get(task_id)
        if not task:
            return
        user_key = str(task.get("owner") or "default")
        snapshot = {
            "taskId": task.get("id"),
            "status": task.get("status"),
            "steps": _trim_agent_steps(task.get("steps")),
            "stepCount": len(task.get("steps") or []),
            "summary": task.get("summary", ""),
            "usedMode": task.get("usedMode", ""),
            "pendingAction": task.get("pendingAction"),
            "error": task.get("error", ""),
            "updatedAt": time.time(),
        }
        thread_id = task.get("threadId")
        thread = _get_agent_thread(thread_id, user_key=user_key) if thread_id else None
        if not thread:
            return
        thread.update(snapshot)
        _save_agent_thread(thread, user_key=user_key)


def _agent_task_event(task_id: str, ev: dict[str, Any]) -> None:
    with AGENT_TASKS_LOCK:
        task = AGENT_TASKS.get(task_id)
        if not task:
            return
        task["updatedAt"] = time.time()
        if ev.get("type") == "thinking":
            task["phase"] = "thinking"
            task["thinkingStep"] = ev.get("step")
        elif ev.get("type") == "step":
            task["steps"] = ev.get("steps") or task.get("steps") or []
            task["phase"] = "running"
    if ev.get("type") == "step":
        _sync_agent_thread(task_id)


def _finish_agent_task(task_id: str, out: dict[str, Any]) -> None:
    with AGENT_TASKS_LOCK:
        task = AGENT_TASKS.get(task_id)
        if not task:
            return
        status = str(out.get("status", "completed"))
        if status == "error":
            status = "failed"
        task["status"] = status
        task["phase"] = status
        task["steps"] = out.get("steps", task.get("steps") or [])
        task["summary"] = str(out.get("summary", ""))
        task["usedMode"] = str(out.get("usedMode", ""))
        task["pendingAction"] = out.get("pendingAction")
        task["error"] = str(out.get("error", ""))
        task["session"] = out.get("session")
        task["updatedAt"] = time.time()
    _sync_agent_thread(task_id)


def _prune_agent_tasks() -> None:
    now = time.time()
    with AGENT_TASKS_LOCK:
        stale = [
            tid for tid, t in AGENT_TASKS.items()
            if t.get("status") not in ("running",) and now - float(t.get("updatedAt") or 0) > AGENT_TASK_TTL_SEC
        ]
        for tid in stale:
            AGENT_TASKS.pop(tid, None)


def _spawn_agent_task(
    host: dict[str, Any],
    payload: dict[str, Any],
    thread_id: str,
    task_id: str | None = None,
    steps: list[dict[str, Any]] | None = None,
    user_key: str = "default",
) -> str:
    task_id = task_id or uuid.uuid4().hex[:12]
    now = time.time()
    task = {
        "id": task_id,
        "owner": user_key,
        "threadId": thread_id,
        "hostId": host.get("id"),
        "status": "running",
        "phase": "thinking",
        "steps": steps or [],
        "summary": "",
        "usedMode": "",
        "pendingAction": None,
        "error": "",
        "startedAt": now,
        "updatedAt": now,
        "cancelRequested": False,
        "autoExecute": bool(payload.get("autoExecute", False)),
        "session": payload.get("session"),
    }
    with AGENT_TASKS_LOCK:
        AGENT_TASKS[task_id] = task

    def worker() -> None:
        try:
            cfg = load_agent_config(user_key)

            def should_cancel() -> bool:
                with AGENT_TASKS_LOCK:
                    t = AGENT_TASKS.get(task_id)
                    return bool(t and t.get("cancelRequested"))

            def on_event(ev: dict[str, Any]) -> None:
                _agent_task_event(task_id, ev)

            def _run_cmd(h: dict[str, Any], c: str, t: int = 20) -> dict[str, Any]:
                return run_host_command(h, c, timeout=t, user_key=user_key)

            out = agent.run_agentic_loop(
                host, _run_cmd, cfg, payload,
                on_event=on_event, should_cancel=should_cancel,
            )
            _finish_agent_task(task_id, out)
        except agent.AgentCancelled:
            _finish_agent_task(task_id, {"status": "cancelled", "summary": "Cancelled by operator."})
        except Exception as exc:
            _finish_agent_task(task_id, {"status": "failed", "error": str(exc)})

    threading.Thread(target=worker, daemon=True, name=f"agent-{task_id}").start()
    return task_id


def load_hosts(user_key: str = "default") -> list[dict[str, Any]]:
    hf = _hosts_file(user_key)
    hosts = _read_json(hf, None)
    if hosts is None:
        if _cloud_mode() or user_key != "default":
            hosts = []
            _write_json(hf, hosts)
        else:
            local_user = os.getenv("USER") or os.getenv("USERNAME") or "local"
            hosts = [
                {
                    "id": "local",
                    "name": "Local Machine",
                    "host": "127.0.0.1",
                    "port": 22,
                    "user": local_user,
                    "authType": "local",
                    "keyPath": "",
                    "tags": ["local"],
                    "rememberCredentials": True,
                }
            ]
            _write_json(hf, hosts)
    if not isinstance(hosts, list):
        hosts = []
    if _cloud_mode():
        hosts = [h for h in hosts if isinstance(h, dict) and h.get("authType") not in ("local", "agent") and h.get("id") != "local"]
    return hosts


def save_hosts(hosts: list[dict[str, Any]], user_key: str = "default") -> None:
    _write_json(_hosts_file(user_key), hosts)


def _resolve_host_secrets(host: dict[str, Any], user_key: str = "default") -> dict[str, Any]:
    resolved = dict(host)
    hid = str(resolved.get("id") or "")
    eph = _get_ephemeral_creds(user_key, hid)
    pw_raw = str(resolved.get("password") or "")
    if pw_raw:
        try:
            resolved["password"] = vault_decrypt(pw_raw)
        except ValueError:
            resolved["password"] = ""
    elif eph.get("password"):
        resolved["password"] = eph["password"]

    pem_raw = str(resolved.get("privateKeyPem") or "")
    if pem_raw:
        try:
            resolved["privateKeyPem"] = vault_decrypt(pem_raw)
        except ValueError:
            resolved["privateKeyPem"] = ""
    elif eph.get("privateKeyPem"):
        resolved["privateKeyPem"] = eph["privateKeyPem"]
    return resolved


def sanitize_host_public(h: dict[str, Any], user_key: str = "default") -> dict[str, Any]:
    copy = dict(h)
    hid = str(copy.get("id") or "")
    eph = _get_ephemeral_creds(user_key, hid)
    disk_pw = copy.pop("password", "")
    disk_pem = copy.pop("privateKeyPem", "")
    copy["hasPassword"] = bool(disk_pw or eph.get("password"))
    copy["hasPrivateKey"] = bool(disk_pem or eph.get("privateKeyPem"))
    remember = copy.get("rememberCredentials")
    if remember is None:
        remember = True
    copy["rememberCredentials"] = bool(remember)
    return copy


def get_host_by_id(host_id: str, user_key: str = "default") -> dict[str, Any] | None:
    for h in load_hosts(user_key):
        if h.get("id") == host_id:
            return _resolve_host_secrets(h, user_key=user_key)
    return None


def validate_host_payload(
    body: dict[str, Any],
    existing: dict[str, Any] | None = None,
    user_key: str = "default",
) -> tuple[dict[str, Any], dict[str, str]]:
    """Validate host payload; returns (disk_host_record, ephemeral_secrets_dict)."""
    cloud = _cloud_mode()
    name = str(body.get("name", "")).strip()[:64]
    default_auth = "key_inline" if cloud else "key"
    auth_type = str(body.get("authType", default_auth)).strip()
    allowed = ("password", "key_inline") if cloud else ("local", "key", "key_inline", "agent", "password")
    if auth_type not in allowed:
        if cloud:
            raise ValueError("Cloud mode only supports Password or Inline SSH Private Key (PEM) authentication")
        raise ValueError("authType must be one of: local, key, key_inline, agent, password")

    host = str(body.get("host", "")).strip()
    user = str(body.get("user", "")).strip()
    try:
        port = int(body.get("port", 22))
    except (TypeError, ValueError) as exc:
        raise ValueError("port must be an integer") from exc

    if not (1 <= port <= 65535):
        raise ValueError("port must be between 1 and 65535")

    if auth_type != "local":
        if not HOST_RE.match(host):
            raise ValueError("Invalid host/IP format")
        if not USER_RE.match(user):
            raise ValueError("Invalid SSH username")
    else:
        host = host or "127.0.0.1"
        user = user or (os.getenv("USER") or os.getenv("USERNAME") or "local")

    key_path = str(body.get("keyPath", "")).strip()
    if cloud and key_path:
        raise ValueError("Server-side SSH key paths are disabled in cloud mode; paste your private key PEM instead")
    if auth_type == "key" and key_path:
        expanded = os.path.expanduser(key_path)
        if not os.path.isfile(expanded):
            raise ValueError(f"SSH key file not found: {key_path}")
    elif auth_type != "key":
        key_path = ""

    remember_raw = body.get("rememberCredentials")
    if remember_raw is None:
        remember = bool(existing.get("rememberCredentials", True)) if existing else True
    else:
        remember = bool(remember_raw)

    host_id = existing["id"] if existing else str(body.get("id") or uuid.uuid4().hex[:10])
    existing_resolved = _resolve_host_secrets(existing, user_key=user_key) if existing else {}

    # Password handling
    pw_in = body.get("password")
    if pw_in is None or (existing is not None and str(pw_in) == ""):
        plain_pw = str(existing_resolved.get("password") or "")
    else:
        plain_pw = str(pw_in)

    # Inline PEM key handling
    pem_in = body.get("privateKeyPem")
    if pem_in is None or (existing is not None and str(pem_in).strip() == ""):
        plain_pem = str(existing_resolved.get("privateKeyPem") or "")
    else:
        plain_pem = str(pem_in).replace("\r\n", "\n").strip()
        if plain_pem:
            if len(plain_pem) > 32768:
                raise ValueError("Private key PEM exceeds 32 KB limit")
            if "-----BEGIN" not in plain_pem or "PRIVATE KEY-----" not in plain_pem:
                raise ValueError("Invalid SSH private key PEM format")
            plain_pem += "\n"

    if auth_type == "key_inline" and not plain_pem:
        raise ValueError("SSH Private Key (PEM) is required for inline key authentication")

    tags = body.get("tags", [])
    if not isinstance(tags, list):
        tags = []
    tags = [str(t).strip()[:24] for t in tags if str(t).strip()][:6]

    disk_pw = vault_encrypt(plain_pw) if (remember and plain_pw and auth_type == "password") else ""
    disk_pem = vault_encrypt(plain_pem) if (remember and plain_pem and auth_type == "key_inline") else ""
    eph_secrets: dict[str, str] = {}
    if not remember:
        if auth_type == "password" and plain_pw:
            eph_secrets["password"] = plain_pw
        if auth_type == "key_inline" and plain_pem:
            eph_secrets["privateKeyPem"] = plain_pem

    record = {
        "id": host_id,
        "name": name or f"{user}@{host}",
        "host": host,
        "port": port,
        "user": user,
        "authType": auth_type,
        "keyPath": key_path,
        "password": disk_pw,
        "privateKeyPem": disk_pem,
        "rememberCredentials": remember,
        "tags": tags,
    }
    return record, eph_secrets


def _create_askpass_script() -> str:
    if os.name == "nt":
        fd, path = tempfile.mkstemp(prefix="servops_askpass_", suffix=".cmd", dir=tempfile.gettempdir())
        os.write(fd, b"@echo off\r\necho %VPS_OPS_PW%\r\n")
        os.close(fd)
        return path
    fd, path = tempfile.mkstemp(prefix="servops_askpass_", suffix=".sh", dir=tempfile.gettempdir())
    os.write(fd, b"#!/bin/sh\nprintf '%s\\n' \"$VPS_OPS_PW\"\n")
    os.close(fd)
    _safe_chmod(path, 0o700)
    return path


def _create_temp_key_file(pem: str) -> str:
    fd, path = tempfile.mkstemp(prefix="servops_key_", suffix=".pem", dir=tempfile.gettempdir())
    try:
        normalized = pem.replace("\r\n", "\n")
        if not normalized.endswith("\n"):
            normalized += "\n"
        os.write(fd, normalized.encode("utf-8"))
    finally:
        os.close(fd)
    _safe_chmod(path, 0o600)
    return path


def _cleanup_temp_files(paths: list[str]) -> None:
    for p in paths:
        if p and os.path.exists(p):
            try:
                os.unlink(p)
            except OSError:
                pass


def _session_sig(token: str) -> str:
    return hmac.new(token.encode("utf-8"), b"vpsops-session", hashlib.sha256).hexdigest()


def _auth_base_urls(override: str = "") -> list[str]:
    env_val = os.environ.get("VPS_OPS_AUTH_URL")
    if override.strip():
        return [override.strip().rstrip("/")]
    if env_val is not None:
        v = env_val.strip().rstrip("/")
        return [v] if v else []
    return [u.rstrip("/") for u in (DEFAULT_VPS_AUTH_URL, FALLBACK_VPS_AUTH_URL) if u.strip()]


def _auth_http(method: str, path: str, body: dict[str, Any] | None = None, token: str = "", override_url: str = "") -> tuple[int, dict[str, Any]]:
    urls = _auth_base_urls(override_url)
    if not urls:
        return 400, {"error": "Auth server disabled"}
    raw = json.dumps(body).encode("utf-8") if body is not None else None
    last_err = "Unable to reach VPS auth server"
    for base in urls:
        headers = {"Content-Type": "application/json", "User-Agent": f"ServOps/{APP_VERSION}"}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        req = urllib.request.Request(f"{base}{path}", data=raw, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=8) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as err:
            txt = err.read().decode("utf-8", errors="replace")
            try:
                return err.code, json.loads(txt)
            except Exception:
                return err.code, {"error": txt or f"HTTP {err.code}"}
        except Exception as exc:
            last_err = str(exc)
            continue
    return 502, {"error": f"Auth server unreachable: {last_err}"}


def _verify_account_token(token: str, override_url: str = "") -> dict[str, Any] | None:
    if not token:
        return None
    key = hashlib.sha256(token.encode("utf-8")).hexdigest()
    now = time.monotonic()
    with ACCOUNT_LOCK:
        cached = ACCOUNT_CACHE.get(key)
        if cached and now - cached[0] < 20.0:
            return cached[1]
    code, data = _auth_http("GET", "/api/auth/me", token=token, override_url=override_url)
    if code == 200 and data.get("ok") and isinstance(data.get("user"), dict):
        with ACCOUNT_LOCK:
            ACCOUNT_CACHE[key] = (now, data["user"])
        return data["user"]
    with ACCOUNT_LOCK:
        ACCOUNT_CACHE.pop(key, None)
    return None


def build_ssh_command(
    host: dict[str, Any],
    remote_cmd: str | None = None,
    tty: bool = False,
    user_key: str = "default",
) -> tuple[list[str], dict[str, str], list[str]]:
    """Build safe OpenSSH argv + env without leaking credentials in argv."""
    env = os.environ.copy()
    cleanup_paths: list[str] = []
    auth_type = host.get("authType", "key")

    if _cloud_mode() and auth_type in ("local", "agent", "key"):
        raise PermissionError("Local, agent, and key-path SSH auth are disabled in cloud mode")

    if auth_type == "local":
        if remote_cmd is None:
            if os.name == "nt":
                shell = os.environ.get("COMSPEC") or "cmd.exe"
                return [shell], env, cleanup_paths
            shell = os.environ.get("SHELL") or "/bin/bash"
            return [shell, "-l"], env, cleanup_paths
        if os.name == "nt":
            return ["cmd.exe", "/c", remote_cmd], env, cleanup_paths
        return ["sh", "-c", remote_cmd], env, cleanup_paths

    argv = [
        "ssh",
        "-p", str(int(host.get("port", 22))),
        "-o", "ConnectTimeout=8",
        "-o", "ServerAliveInterval=15",
        "-o", "ServerAliveCountMax=3",
        "-o", "StrictHostKeyChecking=accept-new",
    ]

    if os.name != "nt":
        control_path = str(_sockets_dir(user_key) / "%C")
        argv.extend([
            "-o", "ControlMaster=auto",
            "-o", f"ControlPath={control_path}",
            "-o", "ControlPersist=120",
        ])

    if tty:
        argv.append("-tt")

    key_path = str(host.get("keyPath") or "").strip()

    if auth_type == "password":
        pw = host.get("password", "")
        if pw:
            askpass_path = _create_askpass_script()
            cleanup_paths.append(askpass_path)
            env["VPS_OPS_PW"] = pw
            env["SSH_ASKPASS"] = askpass_path
            env["SSH_ASKPASS_REQUIRE"] = "force"
            env["DISPLAY"] = "vpsops:0"
        argv.extend(["-o", "BatchMode=no", "-o", "PubkeyAuthentication=no"])
    elif auth_type == "key_inline":
        pem = str(host.get("privateKeyPem") or "")
        argv.extend(["-o", "BatchMode=yes"])
        if pem:
            tmp_key = _create_temp_key_file(pem)
            cleanup_paths.append(tmp_key)
            argv.extend(["-o", "IdentitiesOnly=yes", "-i", tmp_key])
    else:
        argv.extend(["-o", "BatchMode=yes"])
        if auth_type == "key" and key_path:
            argv.extend(["-o", "IdentitiesOnly=yes", "-i", os.path.expanduser(key_path)])

    target = f"{host['user']}@{host['host']}"
    argv.extend(["--", target])
    if remote_cmd is not None:
        argv.append(remote_cmd)

    return argv, env, cleanup_paths


def run_host_command(
    host: dict[str, Any],
    cmd: str,
    timeout: int = 20,
    user_key: str = "default",
) -> dict[str, Any]:
    try:
        argv, env, cleanup_paths = build_ssh_command(host, remote_cmd=cmd, tty=False, user_key=user_key)
    except PermissionError as exc:
        return {"exitCode": 126, "stdout": "", "stderr": str(exc), "durationMs": 0.0}
    t0 = time.monotonic()
    try:
        kwargs: dict[str, Any] = {
            "env": env,
            "stdin": subprocess.DEVNULL,
            "stdout": subprocess.PIPE,
            "stderr": subprocess.PIPE,
            "timeout": timeout,
        }
        if os.name != "nt":
            kwargs["start_new_session"] = True
        proc = subprocess.run(argv, **kwargs)
        duration_ms = round((time.monotonic() - t0) * 1000, 1)
        return {
            "exitCode": proc.returncode,
            "stdout": proc.stdout.decode("utf-8", errors="replace"),
            "stderr": proc.stderr.decode("utf-8", errors="replace"),
            "durationMs": duration_ms,
        }
    except subprocess.TimeoutExpired:
        duration_ms = round((time.monotonic() - t0) * 1000, 1)
        return {
            "exitCode": 124,
            "stdout": "",
            "stderr": f"Command timed out after {timeout}s",
            "durationMs": duration_ms,
        }
    finally:
        _cleanup_temp_files(cleanup_paths)


def parse_probe_output(host_id: str, raw: str, latency_ms: float, user_key: str = "default") -> dict[str, Any]:
    sections: dict[str, list[str]] = {}
    current = None
    for line in raw.splitlines():
        if line.startswith("===") and line.endswith("==="):
            current = line.strip("=")
            sections[current] = []
        elif current is not None:
            sections[current].append(line)

    sys_lines = sections.get("SYS", [])
    hostname = sys_lines[0].strip() if len(sys_lines) > 0 else host_id
    os_name = sys_lines[1].strip() if len(sys_lines) > 1 else "Linux"
    kernel = sys_lines[2].strip() if len(sys_lines) > 2 else ""
    try:
        uptime_sec = float(sys_lines[3].strip()) if len(sys_lines) > 3 else 0.0
    except ValueError:
        uptime_sec = 0.0
    try:
        cores = int(sys_lines[4].strip()) if len(sys_lines) > 4 else 1
    except ValueError:
        cores = 1

    load_1 = load_5 = load_15 = 0.0
    if len(sys_lines) > 5:
        parts = sys_lines[5].split()
        if len(parts) >= 3:
            try:
                load_1, load_5, load_15 = float(parts[0]), float(parts[1]), float(parts[2])
            except ValueError:
                pass

    # CPU two-sample delta
    cpu_lines = sections.get("CPU", [])
    cpu_user = cpu_sys = cpu_iowait = cpu_total = 0.0
    if len(cpu_lines) >= 2:
        try:
            a = [int(x) for x in cpu_lines[0].split()[:7]]
            b = [int(x) for x in cpu_lines[1].split()[:7]]
            d = [max(0, b[i] - a[i]) for i in range(min(len(a), len(b)))]
            total = sum(d)
            if total > 0:
                user_d = d[0] + d[1]
                sys_d = d[2] + (d[5] if len(d) > 5 else 0) + (d[6] if len(d) > 6 else 0)
                idle_d = d[3]
                iowait_d = d[4] if len(d) > 4 else 0
                cpu_user = round((user_d / total) * 100, 1)
                cpu_sys = round((sys_d / total) * 100, 1)
                cpu_iowait = round((iowait_d / total) * 100, 1)
                cpu_total = round(((total - idle_d - iowait_d) / total) * 100, 1)
                cpu_total = max(0.0, min(100.0, round(cpu_user + cpu_sys + cpu_iowait, 1)))
        except (ValueError, IndexError):
            pass

    # Memory (kB -> bytes)
    mem_map: dict[str, int] = {}
    for line in sections.get("MEM", []):
        parts = line.split()
        if len(parts) >= 2:
            key = parts[0].rstrip(":")
            try:
                mem_map[key] = int(parts[1]) * 1024
            except ValueError:
                pass
    mem_total = mem_map.get("MemTotal", 0)
    mem_avail = mem_map.get("MemAvailable", mem_map.get("MemFree", 0) + mem_map.get("Buffers", 0) + mem_map.get("Cached", 0))
    mem_used = max(0, mem_total - mem_avail)
    mem_pct = round((mem_used / mem_total) * 100, 1) if mem_total > 0 else 0.0
    swap_total = mem_map.get("SwapTotal", 0)
    swap_free = mem_map.get("SwapFree", 0)
    swap_used = max(0, swap_total - swap_free)
    swap_pct = round((swap_used / swap_total) * 100, 1) if swap_total > 0 else 0.0

    # Disks (kB -> bytes)
    disks = []
    seen_mounts = set()
    for line in sections.get("DISK", []):
        parts = line.split()
        if len(parts) >= 6:
            fs, total_k, used_k, avail_k, pct_s, mount = parts[0], parts[1], parts[2], parts[3], parts[4], " ".join(parts[5:])
            if mount in seen_mounts or mount.startswith("/snap") or mount.startswith("/boot/efi"):
                continue
            seen_mounts.add(mount)
            try:
                t_b = int(total_k) * 1024
                u_b = int(used_k) * 1024
                a_b = int(avail_k) * 1024
                pct = float(pct_s.rstrip("%"))
            except ValueError:
                continue
            disks.append({
                "fs": fs,
                "mount": mount,
                "totalBytes": t_b,
                "usedBytes": u_b,
                "availBytes": a_b,
                "usedPct": pct,
            })

    # Network cumulative bytes -> bps delta
    rx_total = tx_total = 0
    interfaces = []
    for line in sections.get("NET", []):
        parts = line.split()
        if len(parts) >= 3:
            try:
                iface, rx_b, tx_b = parts[0], int(parts[1]), int(parts[2])
                rx_total += rx_b
                tx_total += tx_b
                interfaces.append({"iface": iface, "rxBytes": rx_b, "txBytes": tx_b})
            except ValueError:
                pass

    now = time.time()
    rx_bps = tx_bps = 0.0
    mkey = f"{user_key}:{host_id}"
    with METRICS_LOCK:
        prev = PREV_NET_SAMPLE.get(mkey)
        if prev is not None:
            prev_ts, prev_rx, prev_tx = prev
            dt = max(0.1, now - prev_ts)
            if rx_total >= prev_rx and tx_total >= prev_tx:
                rx_bps = round((rx_total - prev_rx) / dt, 1)
                tx_bps = round((tx_total - prev_tx) / dt, 1)
        PREV_NET_SAMPLE[mkey] = (now, rx_total, tx_total)

        point = {
            "ts": round(now, 2),
            "cpuPct": cpu_total,
            "cpuUser": cpu_user,
            "cpuSys": cpu_sys,
            "cpuIowait": cpu_iowait,
            "memPct": mem_pct,
            "load1": load_1,
            "netRxBps": rx_bps,
            "netTxBps": tx_bps,
        }
        hist = METRICS_HISTORY.setdefault(mkey, [])
        hist.append(point)
        if len(hist) > MAX_HISTORY_POINTS:
            del hist[:-MAX_HISTORY_POINTS]
        series = list(hist)

    # Processes
    procs = []
    ps_lines = sections.get("PS", [])
    for line in ps_lines[1:]:
        parts = line.split(None, 4)
        if len(parts) >= 4:
            procs.append({
                "pid": parts[0],
                "command": parts[1],
                "cpu": parts[2],
                "mem": parts[3],
                "state": parts[4] if len(parts) > 4 else "",
            })

    ports = [line.strip() for line in sections.get("PORTS", []) if line.strip()]

    return {
        "status": "online",
        "ts": round(now, 2),
        "latencyMs": latency_ms,
        "system": {
            "hostname": hostname,
            "os": os_name,
            "kernel": kernel,
            "uptimeSec": uptime_sec,
            "cores": cores,
            "load1": load_1,
            "load5": load_5,
            "load15": load_15,
        },
        "cpu": {
            "totalPct": cpu_total,
            "userPct": cpu_user,
            "sysPct": cpu_sys,
            "iowaitPct": cpu_iowait,
        },
        "memory": {
            "totalBytes": mem_total,
            "usedBytes": mem_used,
            "availBytes": mem_avail,
            "usedPct": mem_pct,
            "swapTotalBytes": swap_total,
            "swapUsedBytes": swap_used,
            "swapPct": swap_pct,
        },
        "disks": disks,
        "network": {
            "rxBps": rx_bps,
            "txBps": tx_bps,
            "rxTotalBytes": rx_total,
            "txTotalBytes": tx_total,
            "interfaces": interfaces,
        },
        "processes": procs,
        "ports": ports,
        "series": series,
    }


def parse_ssh_config() -> list[dict[str, Any]]:
    cfg_path = Path.home() / ".ssh" / "config"
    if not cfg_path.is_file():
        return []
    entries: list[dict[str, Any]] = []
    cur: dict[str, Any] | None = None
    try:
        lines = cfg_path.read_text(encoding="utf-8", errors="replace").splitlines()
    except OSError:
        return []

    for raw in lines:
        line = raw.split("#", 1)[0].strip()
        if not line:
            continue
        parts = line.split(None, 1)
        if len(parts) != 2:
            continue
        key, val = parts[0].lower(), parts[1].strip()
        if key == "host":
            if cur and cur.get("host") and "*" not in cur["alias"] and "?" not in cur["alias"]:
                entries.append(cur)
            cur = {"alias": val.split()[0], "host": val.split()[0], "port": 22, "user": os.getenv("USER") or "root", "keyPath": ""}
        elif cur is not None:
            if key == "hostname":
                cur["host"] = val
            elif key == "user":
                cur["user"] = val
            elif key == "port":
                try:
                    cur["port"] = int(val)
                except ValueError:
                    pass
            elif key == "identityfile":
                cur["keyPath"] = val.strip('"')
    if cur and cur.get("host") and "*" not in cur["alias"] and "?" not in cur["alias"]:
        entries.append(cur)
    return entries


def append_history(entry: dict[str, Any], user_key: str = "default") -> None:
    hf = _history_file(user_key)
    hist = _read_json(hf, [])
    hist.insert(0, entry)
    del hist[200:]
    _write_json(hf, hist)


# --- RFC 6455 WebSocket helpers ---

def ws_send_frame(sock: Any, opcode: int, payload: bytes, lock: threading.Lock) -> bool:
    header = bytearray([0x80 | (opcode & 0x0F)])
    length = len(payload)
    if length < 126:
        header.append(length)
    elif length < 65536:
        header.append(126)
        header.extend(struct.pack("!H", length))
    else:
        header.append(127)
        header.extend(struct.pack("!Q", length))
    try:
        with lock:
            sock.sendall(bytes(header) + payload)
        return True
    except OSError:
        return False


def _recv_exact(sock: Any, n: int) -> bytes | None:
    buf = bytearray()
    while len(buf) < n:
        try:
            chunk = sock.recv(n - len(buf))
        except OSError:
            return None
        if not chunk:
            return None
        buf.extend(chunk)
    return bytes(buf)


def ws_read_frame(sock: Any) -> tuple[int, bytes] | None:
    hdr = _recv_exact(sock, 2)
    if not hdr:
        return None
    b1, b2 = hdr[0], hdr[1]
    opcode = b1 & 0x0F
    masked = (b2 & 0x80) != 0
    length = b2 & 0x7F
    if length == 126:
        ext = _recv_exact(sock, 2)
        if not ext:
            return None
        length = struct.unpack("!H", ext)[0]
    elif length == 127:
        ext = _recv_exact(sock, 8)
        if not ext:
            return None
        length = struct.unpack("!Q", ext)[0]
    if length > 4 * 1024 * 1024:
        return None
    mask_key = _recv_exact(sock, 4) if masked else b""
    if masked and not mask_key:
        return None
    payload = _recv_exact(sock, length) if length > 0 else b""
    if payload is None:
        return None
    if masked and length > 0:
        payload = bytes(payload[i] ^ mask_key[i % 4] for i in range(length))
    return opcode, payload


def set_pty_size(fd: int, rows: int, cols: int) -> None:
    if not HAS_PTY or fcntl is None or termios is None:
        return
    rows = max(5, min(500, int(rows)))
    cols = max(10, min(500, int(cols)))
    winsize = struct.pack("HHHH", rows, cols, 0, 0)
    try:
        fcntl.ioctl(fd, termios.TIOCSWINSZ, winsize)
    except OSError:
        pass


class ThreadedHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


class OpsHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    _current_user_key: str = "default"
    _current_user: dict[str, Any] | None = None

    def log_message(self, format: str, *args: Any) -> None:
        # Suppress noisy per-poll access logs
        pass

    def _cookie_secure_suffix(self) -> str:
        proto = self.headers.get("X-Forwarded-Proto", "").strip().lower()
        return "; Secure" if proto == "https" else ""

    def _send_json(self, status: int, data: Any, extra_headers: dict[str, str] | None = None) -> None:
        raw = json.dumps(data).encode("utf-8")
        accept_enc = self.headers.get("Accept-Encoding", "")
        use_gzip = "gzip" in accept_enc and len(raw) >= 1024
        body = gzip.compress(raw, compresslevel=5) if use_gzip else raw
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        if use_gzip:
            self.send_header("Content-Encoding", "gzip")
            self.send_header("Vary", "Accept-Encoding")
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _extract_cookie(self, name: str) -> str:
        cookie_hdr = self.headers.get("Cookie", "")
        if not cookie_hdr:
            return ""
        cookies = http.cookies.SimpleCookie()
        try:
            cookies.load(cookie_hdr)
            m = cookies.get(name)
            return m.value if m else ""
        except Exception:
            return ""

    def _is_pin_authorized(self, qs: dict[str, list[str]] | None = None) -> bool:
        token = os.environ.get("VPS_OPS_TOKEN", "").strip()
        if not token:
            return True
        auth_hdr = self.headers.get("Authorization", "")
        if auth_hdr.startswith("Bearer ") and hmac.compare_digest(auth_hdr[7:].strip(), token):
            return True
        if qs and qs.get("token") and hmac.compare_digest(qs["token"][0], token):
            return True
        c_val = self._extract_cookie("vpsops_session")
        return bool(c_val and hmac.compare_digest(c_val, _session_sig(token)))

    def _account_token(self) -> str:
        c_tok = self._extract_cookie("vpsops_account")
        if c_tok:
            return c_tok
        auth_hdr = self.headers.get("Authorization", "")
        if auth_hdr.startswith("Bearer "):
            return auth_hdr[7:].strip()
        return ""

    def _require_auth(self, qs: dict[str, list[str]] | None = None) -> bool:
        self._current_user_key = "default"
        self._current_user = None
        if not self._is_pin_authorized(qs):
            self._send_json(401, {"error": "PIN authentication required", "authRequired": True})
            return False
        if _auth_base_urls():
            tok = self._account_token()
            override = self._extract_cookie("vpsops_auth_url")
            user = _verify_account_token(tok, override_url=override)
            if not user:
                self._send_json(401, {"error": "Account login required", "accountAuthRequired": True})
                return False
            self._current_user = user
            self._current_user_key = _user_key_from_user(user)
        return True

    def _read_json_body(self) -> dict[str, Any]:
        length = int(self.headers.get("Content-Length", "0") or 0)
        if length <= 0 or length > 1_000_000:
            return {}
        raw = self.rfile.read(length)
        return json.loads(raw.decode("utf-8"))

    def do_GET(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        qs = urllib.parse.parse_qs(parsed.query)

        if path == "/ws/ssh":
            if not self._require_auth(qs):
                return
            self._handle_ws_ssh(qs)
            return

        if path == "/api/app-info":
            self._send_json(200, {
                "ok": True,
                "version": APP_VERSION,
                "cloudMode": _cloud_mode(),
                "authEnabled": bool(_auth_base_urls()),
            })
            return

        if path == "/api/account/me":
            if not _auth_base_urls():
                self._send_json(200, {
                    "ok": True,
                    "authEnabled": False,
                    "cloudMode": _cloud_mode(),
                    "user": None,
                })
                return
            tok = self._account_token()
            override = self._extract_cookie("vpsops_auth_url")
            user = _verify_account_token(tok, override_url=override)
            if not user:
                self._send_json(401, {
                    "ok": False,
                    "authEnabled": True,
                    "cloudMode": _cloud_mode(),
                    "error": "Not signed in",
                })
                return
            self._send_json(200, {
                "ok": True,
                "authEnabled": True,
                "cloudMode": _cloud_mode(),
                "user": user,
                "authServer": override or DEFAULT_VPS_AUTH_URL,
            })
            return

        if path == "/api/health":
            # Public: the login screen uses this to show whether the auth node answers.
            started = time.monotonic()
            base_urls = _auth_base_urls()
            if not base_urls:
                self._send_json(200, {"ok": True, "auth": "disabled", "cloudMode": _cloud_mode(), "ms": 0})
                return
            code, data = _auth_http("GET", "/health")
            ms = round((time.monotonic() - started) * 1000)
            if code == 200 and data.get("ok"):
                self._send_json(200, {"ok": True, "auth": "online", "cloudMode": _cloud_mode(), "ms": ms})
            else:
                self._send_json(200, {"ok": True, "auth": "offline", "cloudMode": _cloud_mode(), "ms": ms})
            return

        if path.startswith("/api/"):
            if not self._require_auth(qs):
                return

        uk = self._current_user_key

        if path == "/api/hosts":
            hosts = [sanitize_host_public(h, user_key=uk) for h in load_hosts(uk)]
            self._send_json(200, {"hosts": hosts})
            return

        if path == "/api/ssh-config":
            if _cloud_mode():
                self._send_json(403, {"error": "SSH config import is disabled in cloud mode"})
                return
            self._send_json(200, {"entries": parse_ssh_config()})
            return

        if path == "/api/tasks":
            tf = _tasks_file(uk)
            tasks = _read_json(tf, None)
            if tasks is None:
                tasks = list(DEFAULT_TASKS)
                _write_json(tf, tasks)
            self._send_json(200, {"tasks": tasks})
            return

        if path == "/api/history":
            host_id = qs.get("hostId", [None])[0]
            hist = _read_json(_history_file(uk), [])
            if host_id:
                hist = [e for e in hist if e.get("hostId") == host_id]
            self._send_json(200, {"history": hist[:80]})
            return

        if path == "/api/agent/config":
            cfg = load_agent_config(uk)
            self._send_json(200, agent.sanitize_agent_config(cfg))
            return

        m_agent_threads = re.fullmatch(r"/api/hosts/([^/]+)/agent/threads", path)
        if m_agent_threads:
            host_id = urllib.parse.unquote(m_agent_threads.group(1))
            if not get_host_by_id(host_id, user_key=uk):
                self._send_json(404, {"error": "Host not found"})
                return
            threads = [_thread_summary(t) for t in _load_agent_threads(uk) if t.get("hostId") == host_id]
            self._send_json(200, {"threads": threads})
            return

        m_agent_thread = re.fullmatch(r"/api/hosts/([^/]+)/agent/threads/([^/]+)", path)
        if m_agent_thread:
            host_id = urllib.parse.unquote(m_agent_thread.group(1))
            thread_id = urllib.parse.unquote(m_agent_thread.group(2))
            thread = _get_agent_thread(thread_id, user_key=uk) if _valid_agent_id(thread_id) else None
            if not thread or thread.get("hostId") != host_id:
                self._send_json(404, {"error": "Thread not found"})
                return
            self._send_json(200, {"thread": thread})
            return

        m_agent_task = re.fullmatch(r"/api/agent/tasks/([^/]+)", path)
        if m_agent_task:
            task_id = urllib.parse.unquote(m_agent_task.group(1))
            with AGENT_TASKS_LOCK:
                task = AGENT_TASKS.get(task_id) if _valid_agent_id(task_id) else None
                if task and task.get("owner", "default") != uk:
                    task = None
            if not task:
                self._send_json(404, {"error": "Task not found"})
                return
            self._send_json(200, {"task": _agent_task_public(task)})
            return

        m_detect = re.fullmatch(r"/api/hosts/([^/]+)/agent/detect", path)
        if m_detect:
            host_id = urllib.parse.unquote(m_detect.group(1))
            host = get_host_by_id(host_id, user_key=uk)
            if not host:
                self._send_json(404, {"error": "Host not found"})
                return
            self._send_json(200, agent.detect_vps_agents(host, lambda h, c, t=12: run_host_command(h, c, timeout=t, user_key=uk)))
            return

        m_metrics = re.fullmatch(r"/api/hosts/([^/]+)/metrics", path)
        if m_metrics:
            host_id = urllib.parse.unquote(m_metrics.group(1))
            host = get_host_by_id(host_id, user_key=uk)
            if not host:
                self._send_json(404, {"error": "Host not found"})
                return
            res = run_host_command(host, REMOTE_PROBE_CMD, timeout=12, user_key=uk)
            if res["exitCode"] != 0 and "===SYS===" not in res["stdout"]:
                mkey = f"{uk}:{host_id}"
                with METRICS_LOCK:
                    series = list(METRICS_HISTORY.get(mkey, []))
                self._send_json(200, {
                    "status": "offline",
                    "error": (res["stderr"] or f"SSH exited {res['exitCode']}").strip(),
                    "latencyMs": res["durationMs"],
                    "series": series,
                })
                return
            metrics = parse_probe_output(host_id, res["stdout"], res["durationMs"], user_key=uk)
            self._send_json(200, metrics)
            return

        # Serve static frontend
        rel = "index.html" if path == "/" else path.lstrip("/")
        target = (PUBLIC_DIR / rel).resolve()
        if not str(target).startswith(str(PUBLIC_DIR.resolve())) or not target.is_file():
            self._send_json(404, {"error": "Not found"})
            return

        ctype, _ = mimetypes.guess_type(str(target))
        if target.suffix == ".js":
            ctype = "application/javascript; charset=utf-8"
        elif target.suffix == ".css":
            ctype = "text/css; charset=utf-8"
        elif target.suffix == ".webmanifest":
            ctype = "application/manifest+json; charset=utf-8"
        elif target.suffix == ".svg":
            ctype = "image/svg+xml"
        elif not ctype:
            ctype = "application/octet-stream"

        stat = target.stat()
        cache_key = str(target)
        with STATIC_LOCK:
            cached = STATIC_CACHE.get(cache_key)
            if cached and cached[0] == stat.st_mtime_ns and cached[1] == stat.st_size:
                _, _, etag, raw_bytes, gz_bytes = cached
            else:
                raw_bytes = target.read_bytes()
                etag = f'"{stat.st_mtime_ns:x}-{stat.st_size:x}"'
                gz_bytes = gzip.compress(raw_bytes, compresslevel=6) if len(raw_bytes) >= 512 else b""
                STATIC_CACHE[cache_key] = (stat.st_mtime_ns, stat.st_size, etag, raw_bytes, gz_bytes)

        if self.headers.get("If-None-Match") == etag:
            self.send_response(304)
            self.send_header("ETag", etag)
            self.end_headers()
            return

        use_gzip = bool(gz_bytes) and "gzip" in self.headers.get("Accept-Encoding", "")
        payload = gz_bytes if use_gzip else raw_bytes
        cache_ctl = "public, max-age=86400" if rel.startswith("vendor/") else "no-cache"

        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("ETag", etag)
        self.send_header("Cache-Control", cache_ctl)
        if use_gzip:
            self.send_header("Content-Encoding", "gzip")
            self.send_header("Vary", "Accept-Encoding")
        self.end_headers()
        self.wfile.write(payload)

    def do_POST(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        try:
            body = self._read_json_body()
        except Exception:
            self._send_json(400, {"error": "Invalid JSON body"})
            return

        sec_suf = self._cookie_secure_suffix()

        if path in ("/api/account/login", "/api/account/register"):
            override_url = str(body.get("authUrl", "")).strip()
            target_path = "/api/auth/register" if path.endswith("/register") else "/api/auth/login"
            fwd_body = {k: v for k, v in body.items() if k != "authUrl"}
            code, data = _auth_http("POST", target_path, body=fwd_body, override_url=override_url)
            if code in (200, 201) and data.get("ok") and data.get("token"):
                tok = data["token"]
                with ACCOUNT_LOCK:
                    ACCOUNT_CACHE[hashlib.sha256(tok.encode("utf-8")).hexdigest()] = (time.monotonic(), data["user"])
                hdrs = {
                    "Set-Cookie": f"vpsops_account={tok}; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000{sec_suf}",
                }
                self._send_json(code, {"ok": True, "user": data["user"], "token": tok}, extra_headers=hdrs)
            else:
                self._send_json(code, data)
            return

        if path == "/api/account/logout":
            tok = self._account_token()
            override = self._extract_cookie("vpsops_auth_url")
            if tok:
                cached_user = None
                tok_hash = hashlib.sha256(tok.encode("utf-8")).hexdigest()
                with ACCOUNT_LOCK:
                    entry = ACCOUNT_CACHE.pop(tok_hash, None)
                    if entry:
                        cached_user = entry[1]
                if cached_user:
                    _clear_user_ephemeral_creds(_user_key_from_user(cached_user))
                _auth_http("POST", "/api/auth/logout", body={}, token=tok, override_url=override)
            self._send_json(200, {"ok": True}, extra_headers={
                "Set-Cookie": f"vpsops_account=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0{sec_suf}"
            })
            return

        if path == "/api/auth":
            expected = os.environ.get("VPS_OPS_TOKEN", "").strip()
            provided = str(body.get("token", "")).strip()
            if not expected or hmac.compare_digest(provided, expected):
                sig = _session_sig(expected) if expected else "open"
                self._send_json(200, {"ok": True}, extra_headers={
                    "Set-Cookie": f"vpsops_session={sig}; Path=/; HttpOnly; SameSite=Lax{sec_suf}"
                })
            else:
                self._send_json(401, {"error": "Invalid access PIN / token"})
            return

        if not self._require_auth():
            return

        uk = self._current_user_key

        if path == "/api/hosts":
            try:
                new_host, eph = validate_host_payload(body, user_key=uk)
            except ValueError as exc:
                self._send_json(400, {"error": str(exc)})
                return
            hosts = load_hosts(uk)
            hosts.append(new_host)
            save_hosts(hosts, uk)
            _set_ephemeral_creds(uk, new_host["id"], eph.get("password", ""), eph.get("privateKeyPem", ""))
            self._send_json(201, {"host": sanitize_host_public(new_host, user_key=uk)})
            return

        if path == "/api/tasks":
            name = str(body.get("name", "")).strip()[:64]
            cmd = str(body.get("cmd", "")).strip()
            if not name or not cmd:
                self._send_json(400, {"error": "name and cmd required"})
                return
            tf = _tasks_file(uk)
            tasks = _read_json(tf, list(DEFAULT_TASKS))
            task = {"id": uuid.uuid4().hex[:8], "name": name, "cmd": cmd}
            tasks.append(task)
            _write_json(tf, tasks)
            self._send_json(201, {"task": task})
            return

        if path == "/api/agent/config":
            existing = load_agent_config(uk)
            provider = str(body.get("provider", existing.get("provider", "anthropic"))).strip()
            if provider not in ("anthropic", "openai", "gemini", "openai_compatible"):
                self._send_json(400, {"error": "Invalid provider"})
                return
            api_key = body.get("apiKey")
            if api_key is None or str(api_key).strip() == "":
                api_key = existing.get("apiKey", "")
            cfg = {
                "provider": provider,
                "model": str(body.get("model") or agent.DEFAULT_MODELS.get(provider, "claude-opus-5-5")).strip(),
                "baseUrl": str(body.get("baseUrl", existing.get("baseUrl", ""))).strip(),
                "apiKey": str(api_key).strip(),
            }
            save_agent_config(cfg, uk)
            self._send_json(200, agent.sanitize_agent_config(cfg))
            return

        m_agent_run = re.fullmatch(r"/api/hosts/([^/]+)/agent/run", path)
        if m_agent_run:
            host_id = urllib.parse.unquote(m_agent_run.group(1))
            host = get_host_by_id(host_id, user_key=uk)
            if not host:
                self._send_json(404, {"error": "Host not found"})
                return
            cfg = load_agent_config(uk)
            try:
                out = agent.run_agentic_loop(host, lambda h, c, t=20: run_host_command(h, c, timeout=t, user_key=uk), cfg, body)
                self._send_json(200, out)
            except Exception as exc:
                self._send_json(400, {"error": str(exc)})
            return

        m_agent_tasks = re.fullmatch(r"/api/hosts/([^/]+)/agent/tasks", path)
        if m_agent_tasks:
            host_id = urllib.parse.unquote(m_agent_tasks.group(1))
            host = get_host_by_id(host_id, user_key=uk)
            if not host:
                self._send_json(404, {"error": "Host not found"})
                return
            prompt = str(body.get("prompt", "")).strip()
            if not prompt:
                self._send_json(400, {"error": "prompt is required"})
                return
            if len(prompt) > MAX_AGENT_PROMPT:
                self._send_json(400, {"error": f"prompt too long (max {MAX_AGENT_PROMPT})"})
                return
            vps_agent = body.get("vpsAgent")
            if vps_agent is not None and not isinstance(vps_agent, dict):
                self._send_json(400, {"error": "vpsAgent must be an object"})
                return
            now = time.time()
            thread = {
                "id": uuid.uuid4().hex[:12],
                "hostId": host_id,
                "title": (prompt.splitlines()[0][:90] or "Agent task"),
                "prompt": prompt,
                "status": "running",
                "steps": [],
                "stepCount": 0,
                "summary": "",
                "usedMode": "",
                "pendingAction": None,
                "error": "",
                "createdAt": now,
                "updatedAt": now,
            }
            _save_agent_thread(thread, user_key=uk)
            _prune_agent_tasks()
            payload = {
                "prompt": prompt,
                "hostContext": str(body.get("hostContext", "")).strip()[:2000],
                "mode": str(body.get("mode", "auto")),
                "vpsAgent": vps_agent,
                "autoExecute": bool(body.get("autoExecute", False)),
            }
            task_id = _spawn_agent_task(host, payload, thread["id"], user_key=uk)
            self._send_json(202, {"ok": True, "taskId": task_id, "thread": thread})
            return

        m_agent_decision = re.fullmatch(r"/api/agent/tasks/([^/]+)/decision", path)
        if m_agent_decision:
            task_id = urllib.parse.unquote(m_agent_decision.group(1))
            decision = str(body.get("decision", "")).strip()
            if decision not in ("approve", "deny"):
                self._send_json(400, {"error": "decision must be approve or deny"})
                return
            task: dict[str, Any] | None = None
            session = None
            with AGENT_TASKS_LOCK:
                task = AGENT_TASKS.get(task_id) if _valid_agent_id(task_id) else None
                if task and task.get("owner", "default") != uk:
                    task = None
                if task and task.get("status") == "awaiting_approval" and task.get("session"):
                    session = task["session"]
                    task["session"] = None
                    task["status"] = "running"
                    task["phase"] = "running"
                    task["pendingAction"] = None
                    task["cancelRequested"] = False
                    task["updatedAt"] = time.time()
            if not task:
                self._send_json(404, {"error": "Task not found"})
                return
            if not session:
                self._send_json(409, {"error": "Task is not awaiting approval"})
                return
            host = get_host_by_id(str(task.get("hostId") or ""), user_key=uk)
            if not host:
                self._send_json(404, {"error": "Host not found"})
                return
            _spawn_agent_task(
                host,
                {"session": session, "decision": decision, "autoExecute": task.get("autoExecute")},
                str(task.get("threadId")),
                task_id=task_id,
                steps=task.get("steps"),
                user_key=uk,
            )
            _sync_agent_thread(task_id)
            self._send_json(202, {"ok": True, "taskId": task_id})
            return

        m_agent_cancel = re.fullmatch(r"/api/agent/tasks/([^/]+)/cancel", path)
        if m_agent_cancel:
            task_id = urllib.parse.unquote(m_agent_cancel.group(1))
            task = None
            immediate = False
            with AGENT_TASKS_LOCK:
                task = AGENT_TASKS.get(task_id) if _valid_agent_id(task_id) else None
                if task and task.get("owner", "default") != uk:
                    task = None
                if task:
                    task["cancelRequested"] = True
                    task["updatedAt"] = time.time()
                    if task.get("status") == "awaiting_approval":
                        task["status"] = "cancelled"
                        task["phase"] = "cancelled"
                        task["summary"] = "Cancelled by operator."
                        task["pendingAction"] = None
                        task["session"] = None
                        immediate = True
            if not task:
                self._send_json(404, {"error": "Task not found"})
                return
            if immediate:
                _sync_agent_thread(task_id)
            self._send_json(200, {"ok": True, "task": _agent_task_public(task)})
            return

        m_test = re.fullmatch(r"/api/hosts/([^/]+)/test", path)
        if m_test:
            host_id = urllib.parse.unquote(m_test.group(1))
            host = get_host_by_id(host_id, user_key=uk)
            if not host:
                self._send_json(404, {"error": "Host not found"})
                return
            res = run_host_command(host, "echo OK && hostname && uptime -p 2>/dev/null || uptime", timeout=10, user_key=uk)
            ok = res["exitCode"] == 0 and "OK" in res["stdout"]
            self._send_json(200, {
                "ok": ok,
                "latencyMs": res["durationMs"],
                "output": res["stdout"].strip(),
                "error": res["stderr"].strip(),
            })
            return

        m_exec = re.fullmatch(r"/api/hosts/([^/]+)/exec", path)
        if m_exec:
            host_id = urllib.parse.unquote(m_exec.group(1))
            host = get_host_by_id(host_id, user_key=uk)
            if not host:
                self._send_json(404, {"error": "Host not found"})
                return
            cmd = str(body.get("cmd", "")).strip()
            if not cmd:
                self._send_json(400, {"error": "cmd is required"})
                return
            timeout = min(120, max(3, int(body.get("timeout", 30))))
            res = run_host_command(host, cmd, timeout=timeout, user_key=uk)
            record = {
                "id": uuid.uuid4().hex[:10],
                "ts": time.time(),
                "hostId": host_id,
                "hostName": host.get("name", host_id),
                "cmd": cmd,
                "exitCode": res["exitCode"],
                "durationMs": res["durationMs"],
                "stdout": res["stdout"][:32000],
                "stderr": res["stderr"][:16000],
            }
            append_history(record, user_key=uk)
            self._send_json(200, record)
            return

        self._send_json(404, {"error": "Not found"})

    def do_PUT(self) -> None:
        if not self._require_auth():
            return
        uk = self._current_user_key
        parsed = urllib.parse.urlparse(self.path)
        try:
            body = self._read_json_body()
        except Exception:
            self._send_json(400, {"error": "Invalid JSON body"})
            return

        m_host = re.fullmatch(r"/api/hosts/([^/]+)", parsed.path)
        if m_host:
            host_id = urllib.parse.unquote(m_host.group(1))
            hosts = load_hosts(uk)
            for i, h in enumerate(hosts):
                if h.get("id") == host_id:
                    try:
                        updated, eph = validate_host_payload(body, existing=h, user_key=uk)
                    except ValueError as exc:
                        self._send_json(400, {"error": str(exc)})
                        return
                    hosts[i] = updated
                    save_hosts(hosts, uk)
                    _set_ephemeral_creds(uk, host_id, eph.get("password", ""), eph.get("privateKeyPem", ""))
                    self._send_json(200, {"host": sanitize_host_public(updated, user_key=uk)})
                    return
            self._send_json(404, {"error": "Host not found"})
            return

        m_task = re.fullmatch(r"/api/tasks/([^/]+)", parsed.path)
        if m_task:
            task_id = urllib.parse.unquote(m_task.group(1))
            name = str(body.get("name", "")).strip()[:64]
            cmd = str(body.get("cmd", "")).strip()
            if not name or not cmd:
                self._send_json(400, {"error": "name and cmd required"})
                return
            tf = _tasks_file(uk)
            tasks = _read_json(tf, list(DEFAULT_TASKS))
            for i, t in enumerate(tasks):
                if t.get("id") == task_id:
                    updated = {"id": task_id, "name": name, "cmd": cmd}
                    tasks[i] = updated
                    _write_json(tf, tasks)
                    self._send_json(200, {"task": updated})
                    return
            self._send_json(404, {"error": "Preset not found"})
            return

        self._send_json(404, {"error": "Not found"})

    def do_DELETE(self) -> None:
        if not self._require_auth():
            return
        uk = self._current_user_key
        parsed = urllib.parse.urlparse(self.path)
        m_host = re.fullmatch(r"/api/hosts/([^/]+)", parsed.path)
        if m_host:
            host_id = urllib.parse.unquote(m_host.group(1))
            if host_id == "local" and not _cloud_mode():
                self._send_json(400, {"error": "Cannot delete built-in local target"})
                return
            hosts = load_hosts(uk)
            filtered = [h for h in hosts if h.get("id") != host_id]
            if len(filtered) == len(hosts):
                self._send_json(404, {"error": "Host not found"})
                return
            save_hosts(filtered, uk)
            _set_ephemeral_creds(uk, host_id, "", "")
            self._send_json(200, {"deleted": host_id})
            return

        m_agent_thread = re.fullmatch(r"/api/hosts/([^/]+)/agent/threads/([^/]+)", parsed.path)
        if m_agent_thread:
            host_id = urllib.parse.unquote(m_agent_thread.group(1))
            thread_id = urllib.parse.unquote(m_agent_thread.group(2))
            if not _valid_agent_id(thread_id):
                self._send_json(400, {"error": "Invalid thread id"})
                return
            threads = _load_agent_threads(uk)
            kept = [t for t in threads if not (t.get("id") == thread_id and t.get("hostId") == host_id)]
            if len(kept) == len(threads):
                self._send_json(404, {"error": "Thread not found"})
                return
            _write_json(_agent_threads_file(uk), kept)
            with AGENT_TASKS_LOCK:
                for live in AGENT_TASKS.values():
                    if live.get("threadId") == thread_id and live.get("owner", "default") == uk:
                        live["cancelRequested"] = True
            self._send_json(200, {"deleted": thread_id})
            return

        if parsed.path == "/api/agent/config":
            acf = _agent_config_file(uk)
            if acf.exists():
                acf.unlink()
            self._send_json(200, agent.sanitize_agent_config({}))
            return

        m_task = re.fullmatch(r"/api/tasks/([^/]+)", parsed.path)
        if m_task:
            task_id = urllib.parse.unquote(m_task.group(1))
            tf = _tasks_file(uk)
            tasks = _read_json(tf, list(DEFAULT_TASKS))
            filtered = [t for t in tasks if t.get("id") != task_id]
            _write_json(tf, filtered)
            self._send_json(200, {"deleted": task_id})
            return

        self._send_json(404, {"error": "Not found"})

    def _handle_ws_ssh(self, qs: dict[str, list[str]]) -> None:
        ws_key = self.headers.get("Sec-WebSocket-Key")
        if not ws_key:
            self._send_json(400, {"error": "WebSocket upgrade required"})
            return

        uk = self._current_user_key
        host_id = qs.get("hostId", [""])[0]
        if not host_id and not _cloud_mode():
            host_id = "local"
        host = get_host_by_id(host_id, user_key=uk) if host_id else None
        if not host:
            self._send_json(404, {"error": "Host not found"})
            return

        try:
            cols = int(qs.get("cols", ["100"])[0])
            rows = int(qs.get("rows", ["28"])[0])
        except ValueError:
            cols, rows = 100, 28

        try:
            argv, env, cleanup_paths = build_ssh_command(host, remote_cmd=None, tty=HAS_PTY, user_key=uk)
        except PermissionError as exc:
            self._send_json(403, {"error": str(exc)})
            return

        accept = base64.b64encode(hashlib.sha1((ws_key + WS_MAGIC).encode("ascii")).digest()).decode("ascii")
        self.send_response(101, "Switching Protocols")
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", accept)
        self.end_headers()
        self.wfile.flush()

        sock = self.connection
        ws_lock = threading.Lock()
        env["TERM"] = "xterm-256color"

        stop_event = threading.Event()

        def cleanup_creds() -> None:
            _cleanup_temp_files(cleanup_paths)

        if cleanup_paths:
            threading.Timer(6.0, cleanup_creds).start()

        if HAS_PTY and pty is not None:
            master_fd, slave_fd = pty.openpty()
            set_pty_size(slave_fd, rows, cols)

            proc = subprocess.Popen(
                argv,
                env=env,
                stdin=slave_fd,
                stdout=slave_fd,
                stderr=slave_fd,
                start_new_session=True,
                close_fds=True,
            )
            os.close(slave_fd)

            def pty_to_ws() -> None:
                try:
                    while not stop_event.is_set():
                        r, _, _ = select.select([master_fd], [], [], 0.25)
                        if master_fd in r:
                            try:
                                data = os.read(master_fd, 8192)
                            except OSError:
                                break
                            if not data:
                                break
                            if not ws_send_frame(sock, 0x2, data, ws_lock):
                                break
                        elif proc.poll() is not None:
                            break
                finally:
                    stop_event.set()
                    ws_send_frame(sock, 0x8, struct.pack("!H", 1000), ws_lock)

            reader_thread = threading.Thread(target=pty_to_ws, daemon=True)
            reader_thread.start()

            try:
                while not stop_event.is_set():
                    frame = ws_read_frame(sock)
                    if frame is None:
                        break
                    opcode, payload = frame
                    if opcode == 0x8:  # Close
                        break
                    elif opcode == 0x9:  # Ping
                        ws_send_frame(sock, 0xA, payload, ws_lock)
                    elif opcode in (0x1, 0x2):
                        if opcode == 0x1 and payload.startswith(b'{"type":'):
                            try:
                                msg = json.loads(payload.decode("utf-8"))
                                if msg.get("type") == "resize":
                                    set_pty_size(master_fd, msg.get("rows", 28), msg.get("cols", 100))
                                    continue
                                if msg.get("type") == "input":
                                    os.write(master_fd, str(msg.get("data", "")).encode("utf-8"))
                                    continue
                            except Exception:
                                pass
                        if payload:
                            os.write(master_fd, payload)
            except OSError:
                pass
            finally:
                stop_event.set()
                try:
                    os.close(master_fd)
                except OSError:
                    pass
                if proc.poll() is None:
                    try:
                        os.killpg(proc.pid, signal.SIGTERM)
                    except OSError:
                        pass
                    try:
                        proc.wait(timeout=2)
                    except subprocess.TimeoutExpired:
                        try:
                            os.killpg(proc.pid, signal.SIGKILL)
                        except OSError:
                            pass
                cleanup_creds()
                reader_thread.join(timeout=1.5)
        else:
            # Windows fallback using piped stdin/stdout
            proc = subprocess.Popen(
                argv,
                env=env,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
            )

            def pipe_to_ws() -> None:
                try:
                    while not stop_event.is_set() and proc.stdout is not None:
                        data = proc.stdout.read(4096)
                        if not data:
                            break
                        if not ws_send_frame(sock, 0x2, data, ws_lock):
                            break
                finally:
                    stop_event.set()
                    ws_send_frame(sock, 0x8, struct.pack("!H", 1000), ws_lock)

            reader_thread = threading.Thread(target=pipe_to_ws, daemon=True)
            reader_thread.start()
            try:
                while not stop_event.is_set():
                    frame = ws_read_frame(sock)
                    if frame is None:
                        break
                    opcode, payload = frame
                    if opcode == 0x8:
                        break
                    elif opcode == 0x9:
                        ws_send_frame(sock, 0xA, payload, ws_lock)
                    elif opcode in (0x1, 0x2) and proc.stdin is not None:
                        if opcode == 0x1 and payload.startswith(b'{"type":'):
                            try:
                                msg = json.loads(payload.decode("utf-8"))
                                if msg.get("type") == "resize":
                                    continue
                                if msg.get("type") == "input":
                                    payload = str(msg.get("data", "")).encode("utf-8")
                            except Exception:
                                pass
                        if payload:
                            proc.stdin.write(payload)
                            proc.stdin.flush()
            except OSError:
                pass
            finally:
                stop_event.set()
                if proc.poll() is None:
                    try:
                        proc.terminate()
                        proc.wait(timeout=2)
                    except Exception:
                        try:
                            proc.kill()
                        except Exception:
                            pass
                cleanup_creds()
                reader_thread.join(timeout=1.5)


def _lan_ips() -> list[str]:
    ips = []
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            ips.append(s.getsockname()[0])
    except OSError:
        pass
    return ips


def main() -> None:
    bind_host = os.environ.get("VPS_OPS_HOST", "127.0.0.1")
    bind_port = int(os.environ.get("VPS_OPS_PORT", "8787"))
    if not _cloud_mode():
        load_hosts()
        if not TASKS_FILE.exists():
            _write_json(TASKS_FILE, DEFAULT_TASKS)
    server = ThreadedHTTPServer((bind_host, bind_port), OpsHandler)
    mode_tag = "CLOUD MULTI-TENANT" if _cloud_mode() else "LOCAL"
    print(f"ServOps Console v{APP_VERSION} ({mode_tag}) listening on http://{bind_host}:{bind_port}")
    if bind_host == "0.0.0.0":
        for ip in _lan_ips():
            print(f"Android / LAN URL: http://{ip}:{bind_port}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nShutting down...")
        server.shutdown()


if __name__ == "__main__":
    main()
