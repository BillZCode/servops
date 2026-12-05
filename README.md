# ServOps (`v1.1.0`)

**Online & self-hosted Linux VPS control plane** — zero-dependency Python 3 backend + offline-first web console + native desktop & Android apps for real-time server telemetry, interactive WebSocket SSH terminals, quick command presets, and human-in-the-loop Agentic AI automation.

- **Use Online**: [https://servops.my.id](https://servops.my.id) — multi-tenant cloud mode with per-user isolated storage, encrypted credential vault, and optional session-only RAM credentials.
- **Native Clients**: Download prebuilt **Android APK**, **Windows EXE**, and **Linux AppImage** from [GitHub Releases](https://github.com/BillZCode/servops/releases/latest) — runs locally on your machine with keys kept in your local encrypted vault (`~/.servops/data/`).

## Features

- **Real-Time Telemetry**: Live CPU breakdown (total, user, sys, I/O wait), RAM & swap utilization, load averages, network ingress/egress charts, mounted filesystems, top processes, and listening sockets (`ss -tuln`) polled over SSH without installing remote agents.
- **Interactive SSH Terminal**: Full PTY session over RFC 6455 WebSockets (`xterm.js` + fit addon) with an accessory touch keybar (`Esc`, `Tab`, `Ctrl`, `Alt`, arrows, `^C`) for mobile/tablet browsers.
- **Quick Task Runner & Preset Manager**: Execute one-shot remote commands with timing badges, execution audit history, and full preset CRUD (create, edit, delete).
- **Agentic AI Mission Control**:
  - 3-pane orchestration workspace (Threads Rail · Execution Stage & Composer · Steps/Artifacts/Context Inspector).
  - Auto-detects locally installed VPS agents & models (`Hermes`, `OpenClaw`, `ZeroClaw`, `Claude`, `Codex`, `Ollama`, `Gemini`, `Aider`) or connects via external API key (Anthropic, OpenAI, Google Gemini, or OpenAI-compatible custom endpoint).
  - Human-in-the-loop (**HITL**) approval gate before executing shell commands, plus optional auto-run mode.
- **Cloud Multi-Tenant Mode & Authenticated Credential Vault**:
  - Isolates hosts, tasks, execution history, agent configs, agent threads, metrics, and SSH control sockets per authenticated user (`data/users/u_<id>/`).
  - Encrypts SSH passwords, pasted SSH private keys (PEM), and LLM API keys at rest with zero-dependency authenticated encryption (`HMAC-SHA256` keystream + Encrypt-then-MAC `enc:v1:`).
  - Optional **Session-only RAM** mode so SSH credentials are never written to disk and are automatically wiped on logout.
  - When `SERVOPS_CLOUD_MODE=1`, blocks local shell execution, SSH agent forwarding, server-side key paths, and `~/.ssh/config` import.
- **IDE-Grade Ergonomics**:
  - Draggable splitters across panels (server sidebar, agent threads rail, inspector, task presets) with `localStorage` persistence and double-click reset.
  - Collapsible server sidebar (`Ctrl+B`), keyboard Command Palette (`Ctrl+K`), dual Dark/Light theme, and 100% self-hosted fonts & vendor assets (zero external CDN calls).
- **Native Clients**:
  - `desktop-app/`: PyWebView + PyInstaller desktop wrapper for **Windows `.exe`** and **Linux `.AppImage`**.
  - `android-app/`: Native Kotlin Android companion app (**`.apk`**).
  - Automated multi-platform builds via GitHub Actions (`.github/workflows/release.yml`).

## Architecture

```text
servops/
├── server.py              # Zero-dependency multi-tenant HTTP/WS PTY, vault & telemetry server
├── agent.py               # VPS AI agent detector & HITL tool-execution loop
├── start.sh               # Local / LAN launcher script
├── test_server.py         # End-to-end API, vault, cloud multi-tenant, WS PTY & agent tests
├── public/                # Self-hosted frontend (HTML, CSS, vanilla ESM JS, SVG charts, fonts)
├── desktop-app/           # Native Windows EXE & Linux AppImage launcher (PyWebView + PyInstaller)
├── vps-auth-server/       # Standalone SQLite + PBKDF2 account auth server & systemd unit
├── android-app/           # Native Kotlin Android companion app source
├── .github/workflows/     # Automated test + APK / EXE / AppImage release pipeline
├── LICENSE                # MIT License
└── THIRD_PARTY_NOTICES.md # Vendored library & font licenses
```

## Requirements

- **Python 3.10+** (standard library only — zero `pip` dependencies required)
- **OpenSSH client** (`ssh`) available on `PATH` for remote VPS connections

## Quick Start

### 1. Local Mode

```bash
git clone https://github.com/BillZCode/servops.git
cd servops
./start.sh
```

Open `http://127.0.0.1:8787` in your browser. You can add remote VPS hosts via **+ Add VPS** or import existing entries from `~/.ssh/config`.

### 2. LAN Mode (with Access PIN)

```bash
./start.sh --lan
```

Binds to `0.0.0.0:8787` and generates a 6-digit access PIN (or uses `VPS_OPS_TOKEN` if already exported).

### 3. Production Deployment (VPS + Systemd + Nginx / Cloudflare Tunnel)

1. Deploy the standalone account database service from `vps-auth-server/` (listens on `127.0.0.1:8790` by default — see `vps-auth-server/README.md`).
2. Run `server.py` behind Nginx or Cloudflare Tunnel with `VPS_OPS_AUTH_URL` pointing to your auth service:

```ini
[Unit]
Description=ServOps Console
After=network-online.target vps-ops-auth.service

[Service]
Type=simple
User=ubuntu
WorkingDirectory=/opt/servops
Environment=VPS_OPS_HOST=127.0.0.1
Environment=VPS_OPS_PORT=8787
Environment=VPS_OPS_AUTH_URL=http://127.0.0.1:8790
Environment=SERVOPS_CLOUD_MODE=1
EnvironmentFile=-/opt/servops/.vault.env
ExecStart=/usr/bin/python3 /opt/servops/server.py
Restart=always
RestartSec=3

[Install]
WantedBy=multi-user.target
```

Proxy `/` to `http://127.0.0.1:8787` (with WebSocket `Upgrade` / `Connection` headers enabled for `/ws/ssh`) and `/vps-ops-auth/` to `http://127.0.0.1:8790/`.

## Environment Variables

| Variable | Default | Description |
| --- | --- | --- |
| `VPS_OPS_HOST` | `127.0.0.1` | Interface address to bind the HTTP/WebSocket server |
| `VPS_OPS_PORT` | `8787` | Listening port |
| `VPS_OPS_TOKEN` | *(unset)* | Optional static PIN/bearer token gate for LAN mode |
| `VPS_OPS_AUTH_URL` | *(unset)* | URL of `vps-auth-server` (e.g. `http://127.0.0.1:8790`). Leave unset to run without account login |
| `SERVOPS_CLOUD_MODE` | `0` | Set to `1` for public multi-tenant deployments (disables local host, server-side SSH keys, and `~/.ssh/config` import) |
| `SERVOPS_VAULT_KEY` | *(auto-generated)* | Master encryption secret for stored SSH passwords, inline PEM keys, and API keys (auto-generates `data/.vault.key` `0600` if unset) |
| `SERVOPS_DATA_DIR` | `./data` | Custom directory for encrypted host configs, history, and per-user data |
| `SERVOPS_PUBLIC_DIR` | `./public` | Custom static frontend asset directory (used by PyInstaller desktop bundles) |

## Verification & Testing

```bash
# End-to-end backend, SSH validation, preset CRUD, WebSocket PTY & agent tests
python3 test_server.py

# Standalone SQLite auth server tests
python3 vps-auth-server/test_auth.py
```

## Security Notes

- Never commit `data/`, `.env`, `.tunnel.env`, SSH keys, or SQLite `.db` files (all excluded via `.gitignore`).
- Hostnames and SSH usernames are validated before constructing `ssh` arguments to prevent option injection.
- API keys stored via the Agent Connection modal are saved in `data/agent_config.json` (`0700` directory) and masked in all API responses.
- Always terminate public traffic over HTTPS (e.g. Cloudflare Tunnel or TLS reverse proxy) when exposing ServOps outside `127.0.0.1`.

## License

ServOps original source code is released under the **MIT License** — see [LICENSE](LICENSE).
Bundled frontend libraries, fonts, and icon paths in `public/vendor/` carry their own licenses — see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
