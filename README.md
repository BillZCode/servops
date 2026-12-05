# ServOps (`v1.0.0`)

**Self-hosted Linux VPS control plane** — zero-dependency Python 3 backend + offline-first web console for real-time server telemetry, interactive WebSocket SSH terminals, quick command presets, and human-in-the-loop Agentic AI automation.

## Features

- **Real-Time Telemetry**: Live CPU breakdown (total, user, sys, I/O wait), RAM & swap utilization, load averages, network ingress/egress charts, mounted filesystems, top processes, and listening sockets (`ss -tuln`) polled over SSH without installing remote agents.
- **Interactive SSH Terminal**: Full PTY session over RFC 6455 WebSockets (`xterm.js` + fit addon) with an accessory touch keybar (`Esc`, `Tab`, `Ctrl`, `Alt`, arrows, `^C`) for mobile/tablet browsers.
- **Quick Task Runner & Preset Manager**: Execute one-shot remote commands with timing badges, execution audit history, and full preset CRUD (create, edit, delete).
- **Agentic AI Mission Control**:
  - 3-pane orchestration workspace (Threads Rail · Execution Stage & Composer · Steps/Artifacts/Context Inspector).
  - Auto-detects locally installed VPS agents & models (`Hermes`, `OpenClaw`, `ZeroClaw`, `Claude`, `Codex`, `Ollama`, `Gemini`, `Aider`) or connects via external API key (Anthropic, OpenAI, Google Gemini, or OpenAI-compatible custom endpoint).
  - Human-in-the-loop (**HITL**) approval gate before executing shell commands, plus optional auto-run mode.
- **IDE-Grade Ergonomics**:
  - Draggable splitters across panels (server sidebar, agent threads rail, inspector, task presets) with `localStorage` persistence and double-click reset.
  - Collapsible server sidebar (`Ctrl+B`), keyboard Command Palette (`Ctrl+K`), dual Dark/Light theme, and 100% self-hosted fonts & vendor assets (zero external CDN calls).
- **Optional Self-Hosted Account Auth (`vps-auth-server/`)**: Standalone Python 3 + SQLite authentication service with salted PBKDF2 password hashing.
- **Android Companion Source (`android-app/`)**: Native Kotlin Android project included in the repository.

## Architecture

```text
servops/
├── server.py              # Zero-dependency HTTP/WebSocket PTY & telemetry server
├── agent.py               # VPS AI agent detector & HITL tool-execution loop
├── start.sh               # Local / LAN launcher script
├── test_server.py         # End-to-end API, validation, WebSocket PTY & agent tests
├── public/                # Self-hosted frontend (HTML, CSS, vanilla ESM JS, SVG charts, fonts)
├── vps-auth-server/       # Standalone SQLite + PBKDF2 account auth server & systemd unit
├── android-app/           # Native Kotlin Android companion app source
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
