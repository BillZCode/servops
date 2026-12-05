#!/usr/bin/env python3
"""Standalone SQLite Auth & Account Database Server for VPS deployment (stdlib only)."""

from __future__ import annotations

import hashlib
import hmac
import http.server
import json
import os
import re
import secrets
import socketserver
import sqlite3
import threading
import time
from pathlib import Path
from typing import Any

BASE_DIR = Path(__file__).resolve().parent
SCHEMA_FILE = BASE_DIR / "schema.sql"
DB_PATH = Path(os.environ.get("AUTH_DB", str(BASE_DIR / "accounts.db")))

USERNAME_RE = re.compile(r"^[A-Za-z0-9_.-]{3,32}$")
EMAIL_RE = re.compile(r"^[^@\s]+@[^@\s]+\.[^@\s]+$")
SESSION_TTL_SEC = int(os.environ.get("AUTH_SESSION_TTL", str(30 * 86400)))
PBKDF2_ITERS = 200_000


def init_db(db_path: Path = DB_PATH) -> sqlite3.Connection:
    db_path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(db_path), check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.executescript(SCHEMA_FILE.read_text(encoding="utf-8"))
    conn.commit()
    try:
        os.chmod(db_path, 0o600)
    except OSError:
        pass
    return conn


def hash_password(password: str) -> str:
    salt = secrets.token_hex(16)
    dk = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt.encode("ascii"), PBKDF2_ITERS)
    return f"pbkdf2_sha256${PBKDF2_ITERS}${salt}${dk.hex()}"


def verify_password(password: str, stored: str) -> bool:
    try:
        alg, iters_s, salt, hex_dk = stored.split("$", 3)
        if alg != "pbkdf2_sha256":
            return False
        dk = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt.encode("ascii"), int(iters_s))
        return hmac.compare_digest(dk.hex(), hex_dk)
    except Exception:
        return False


class AuthDB:
    def __init__(self, db_path: Path = DB_PATH) -> None:
        self.conn = init_db(db_path)
        self.lock = threading.Lock()

    def _create_session(self, user_id: int) -> str:
        now = int(time.time())
        token = secrets.token_urlsafe(32)
        with self.lock:
            self.conn.execute("DELETE FROM sessions WHERE expires_at < ?", (now,))
            self.conn.execute(
                "INSERT INTO sessions (token, user_id, expires_at, created_at) VALUES (?, ?, ?, ?)",
                (token, user_id, now + SESSION_TTL_SEC, now),
            )
            self.conn.commit()
        return token

    def register(self, username: str, email: str, password: str) -> dict[str, Any]:
        u = username.strip()
        e = email.strip().lower()
        if not USERNAME_RE.match(u):
            raise ValueError("Username must be 3-32 characters (letters, numbers, _, ., -)")
        if not EMAIL_RE.match(e):
            raise ValueError("Invalid email address")
        if len(password) < 6:
            raise ValueError("Password must be at least 6 characters")

        now = int(time.time())
        pw_hash = hash_password(password)
        with self.lock:
            try:
                cur = self.conn.execute(
                    "INSERT INTO users (username, email, password_hash, role, created_at, last_login_at) VALUES (?, ?, ?, 'operator', ?, ?)",
                    (u, e, pw_hash, now, now),
                )
                self.conn.commit()
            except sqlite3.IntegrityError as exc:
                raise ValueError("Username or email is already registered") from exc
            uid = int(cur.lastrowid)

        token = self._create_session(uid)
        return {
            "ok": True,
            "token": token,
            "user": {"id": uid, "username": u, "email": e, "role": "operator"},
        }

    def login(self, identifier: str, password: str) -> dict[str, Any]:
        ident = identifier.strip()
        if not ident or not password:
            raise ValueError("Username/email and password are required")

        with self.lock:
            row = self.conn.execute(
                "SELECT id, username, email, password_hash, role FROM users WHERE username = ? OR email = ? LIMIT 1",
                (ident, ident.lower()),
            ).fetchone()
        if row is None or not verify_password(password, row["password_hash"]):
            raise ValueError("Invalid username/email or password")

        now = int(time.time())
        with self.lock:
            self.conn.execute("UPDATE users SET last_login_at = ? WHERE id = ?", (now, row["id"]))
            self.conn.commit()
        token = self._create_session(int(row["id"]))
        return {
            "ok": True,
            "token": token,
            "user": {
                "id": int(row["id"]),
                "username": row["username"],
                "email": row["email"],
                "role": row["role"],
            },
        }

    def get_user_by_token(self, token: str) -> dict[str, Any] | None:
        if not token:
            return None
        now = int(time.time())
        with self.lock:
            row = self.conn.execute(
                """
                SELECT u.id, u.username, u.email, u.role
                FROM sessions s
                JOIN users u ON u.id = s.user_id
                WHERE s.token = ? AND s.expires_at >= ?
                LIMIT 1
                """,
                (token, now),
            ).fetchone()
        if row is None:
            return None
        return {
            "id": int(row["id"]),
            "username": row["username"],
            "email": row["email"],
            "role": row["role"],
        }

    def logout(self, token: str) -> None:
        if token:
            with self.lock:
                self.conn.execute("DELETE FROM sessions WHERE token = ?", (token,))
                self.conn.commit()


class ThreadedAuthServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def make_handler(db: AuthDB):
    rate_lock = threading.Lock()
    rate_hits: dict[str, list[float]] = {}

    def _rate_limited(ip: str) -> bool:
        now = time.monotonic()
        with rate_lock:
            hits = [t for t in rate_hits.get(ip, []) if now - t < 60.0]
            if len(hits) >= 20:
                rate_hits[ip] = hits
                return True
            hits.append(now)
            rate_hits[ip] = hits
            return False

    class AuthHandler(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, format: str, *args: Any) -> None:
            pass

        def _send_json(self, status: int, data: Any) -> None:
            body = json.dumps(data).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Access-Control-Allow-Headers", "Content-Type, Authorization")
            self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            self.end_headers()
            self.wfile.write(body)

        def _bearer_token(self) -> str:
            hdr = self.headers.get("Authorization", "")
            return hdr[7:].strip() if hdr.startswith("Bearer ") else ""

        def _read_json(self) -> dict[str, Any]:
            n = int(self.headers.get("Content-Length", "0") or 0)
            if n <= 0 or n > 65536:
                return {}
            return json.loads(self.rfile.read(n).decode("utf-8"))

        def do_OPTIONS(self) -> None:
            self._send_json(200, {"ok": True})

        def do_GET(self) -> None:
            if self.path == "/health":
                self._send_json(200, {"ok": True, "service": "vps-ops-auth"})
                return
            if self.path == "/api/auth/me":
                user = db.get_user_by_token(self._bearer_token())
                if not user:
                    self._send_json(401, {"error": "Invalid or expired session"})
                    return
                self._send_json(200, {"ok": True, "user": user})
                return
            self._send_json(404, {"error": "Not found"})

        def do_POST(self) -> None:
            try:
                body = self._read_json()
            except Exception:
                self._send_json(400, {"error": "Invalid JSON body"})
                return

            if self.path == "/api/auth/register":
                ip = self.headers.get("X-Real-IP") or self.client_address[0]
                if _rate_limited(ip):
                    self._send_json(429, {"error": "Too many attempts. Wait 1 minute."})
                    return
                try:
                    res = db.register(
                        str(body.get("username", "")),
                        str(body.get("email", "")),
                        str(body.get("password", "")),
                    )
                    self._send_json(201, res)
                except ValueError as exc:
                    self._send_json(400, {"error": str(exc)})
                return

            if self.path == "/api/auth/login":
                ip = self.headers.get("X-Real-IP") or self.client_address[0]
                if _rate_limited(ip):
                    self._send_json(429, {"error": "Too many login attempts. Wait 1 minute."})
                    return
                try:
                    ident = str(body.get("login") or body.get("username") or body.get("email") or "")
                    res = db.login(ident, str(body.get("password", "")))
                    self._send_json(200, res)
                except ValueError as exc:
                    self._send_json(401, {"error": str(exc)})
                return

            if self.path == "/api/auth/logout":
                db.logout(self._bearer_token())
                self._send_json(200, {"ok": True})
                return

            self._send_json(404, {"error": "Not found"})

    return AuthHandler


def main() -> None:
    bind_host = os.environ.get("AUTH_HOST", "0.0.0.0")
    bind_port = int(os.environ.get("AUTH_PORT", "8790"))
    db = AuthDB(DB_PATH)
    server = ThreadedAuthServer((bind_host, bind_port), make_handler(db))
    print(f"VPS Ops Auth Server listening on http://{bind_host}:{bind_port} (DB: {DB_PATH})")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        server.shutdown()


if __name__ == "__main__":
    main()
