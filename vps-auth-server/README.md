# VPS Ops Account Database Server (`vps-auth-server`)

Server autentikasi standalone berbasis Python 3 + SQLite (tanpa dependency eksternal) untuk menyimpan database akun di VPS Anda.

## File
- `schema.sql` — Skema SQLite tabel `users` dan `sessions`
- `auth_server.py` — API HTTP (`POST /api/auth/register`, `POST /api/auth/login`, `GET /api/auth/me`, `POST /api/auth/logout`, `GET /health`)
- `vps-ops-auth.service` — Unit systemd untuk dijalankan di VPS
- `test_auth.py` — Self-test lokal untuk memverifikasi alur daftar, login, sesi, dan logout

## Deploy ke VPS
```bash
scp -r ./vps-auth-server user@YOUR_VPS_IP:/opt/vps-ops-auth
ssh user@IP_VPS "sudo cp /opt/vps-ops-auth/vps-ops-auth.service /etc/systemd/system/ && sudo systemctl daemon-reload && sudo systemctl enable --now vps-ops-auth"
```

Pastikan port `8790` (atau reverse-proxy Nginx/Caddy HTTPS) terbuka agar bisa diakses dari aplikasi Android/Web.
