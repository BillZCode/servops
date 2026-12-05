#!/usr/bin/env python3
"""Self-test for standalone VPS Auth SQLite server."""

import json
import tempfile
import threading
import urllib.error
import urllib.request
from pathlib import Path

import auth_server


def req(port: int, method: str, path: str, body=None, token: str = ""):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    data = json.dumps(body).encode() if body is not None else None
    r = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(r, timeout=5) as resp:
            return resp.status, json.loads(resp.read().decode())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode())


def run_tests():
    with tempfile.TemporaryDirectory() as tmp:
        db = auth_server.AuthDB(Path(tmp) / "test_accounts.db")
        srv = auth_server.ThreadedAuthServer(("127.0.0.1", 18790), auth_server.make_handler(db))
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            # 1. Register
            code, reg = req(18790, "POST", "/api/auth/register", {
                "username": "operator",
                "email": "operator@example.com",
                "password": "secret123",
            })
            assert code == 201 and reg["ok"] and reg["token"] and reg["user"]["username"] == "operator", (code, reg)

            # 2. Duplicate rejected
            code, dup = req(18790, "POST", "/api/auth/register", {
                "username": "operator",
                "email": "other@example.com",
                "password": "secret123",
            })
            assert code == 400, (code, dup)

            # 3. Wrong password rejected
            code, bad = req(18790, "POST", "/api/auth/login", {"login": "operator", "password": "wrong"})
            assert code == 401, (code, bad)

            # 4. Login with email
            code, log = req(18790, "POST", "/api/auth/login", {"login": "operator@example.com", "password": "secret123"})
            assert code == 200 and log["ok"] and log["token"], (code, log)
            tok = log["token"]

            # 5. Session check /me
            code, me = req(18790, "GET", "/api/auth/me", token=tok)
            assert code == 200 and me["user"]["email"] == "operator@example.com", (code, me)

            # 6. Logout invalidates token
            code, lo = req(18790, "POST", "/api/auth/logout", token=tok)
            assert code == 200
            code, me2 = req(18790, "GET", "/api/auth/me", token=tok)
            assert code == 401, (code, me2)

            print("VPS AUTH DB TESTS PASSED")
        finally:
            srv.shutdown()
            srv.server_close()


if __name__ == "__main__":
    run_tests()
