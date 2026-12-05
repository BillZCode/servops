#!/usr/bin/env python3
"""End-to-end verification tests for VPS Ops Console (HTTP API, validation, PTY WebSocket)."""

import base64
import hashlib
import json
import os
import socket
import struct
import threading
import time
import urllib.error
import urllib.request

os.environ["VPS_OPS_PORT"] = "18787"
os.environ["VPS_OPS_AUTH_URL"] = ""
import server  # noqa: E402


def http_req(port: int, method: str, path: str, body=None, headers=None):
    data = json.dumps(body).encode() if body is not None else None
    req_headers = {"Content-Type": "application/json"}
    if headers:
        req_headers.update(headers)
    req = urllib.request.Request(
        f"http://127.0.0.1:{port}{path}",
        data=data,
        method=method,
        headers=req_headers,
    )
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            return resp.status, json.loads(resp.read().decode())
    except urllib.error.HTTPError as err:
        return err.code, json.loads(err.read().decode())


def test_vault_crypto():
    prev = os.environ.get("SERVOPS_VAULT_KEY")
    os.environ["SERVOPS_VAULT_KEY"] = "unit-test-vault-secret-key"
    try:
        secret = "s3cr3t-ssh-p@ssword-!"
        enc1 = server.vault_encrypt(secret)
        enc2 = server.vault_encrypt(secret)
        assert enc1.startswith("enc:v1:"), enc1
        assert enc1 != enc2, "Each encryption must use a unique nonce"
        assert secret not in enc1
        assert server.vault_decrypt(enc1) == secret
        assert server.vault_decrypt(enc2) == secret
        # Tamper detection
        tampered = enc1[:-4] + ("AAAA" if not enc1.endswith("AAAA") else "BBBB")
        try:
            server.vault_decrypt(tampered)
            raise AssertionError("Expected MAC tamper failure")
        except ValueError:
            pass
        # Wrong key detection
        os.environ["SERVOPS_VAULT_KEY"] = "different-vault-key"
        try:
            server.vault_decrypt(enc1)
            raise AssertionError("Expected wrong-key failure")
        except ValueError:
            pass
    finally:
        if prev is None:
            os.environ.pop("SERVOPS_VAULT_KEY", None)
        else:
            os.environ["SERVOPS_VAULT_KEY"] = prev


def test_validation():
    for bad in [
        {"host": "-oProxyCommand=id", "user": "root", "port": 22, "authType": "agent"},
        {"host": "1.2.3.4", "user": "-root", "port": 22, "authType": "agent"},
        {"host": "1.2.3.4", "user": "root", "port": 99999, "authType": "agent"},
        {"host": "1.2.3.4", "user": "root", "port": 22, "authType": "key_inline", "privateKeyPem": "not-a-key"},
    ]:
        try:
            server.validate_host_payload(bad)
            raise AssertionError(f"Expected validation failure for {bad}")
        except ValueError:
            pass


def run_e2e():
    test_vault_crypto()
    test_validation()

    srv = server.ThreadedHTTPServer(("127.0.0.1", 18787), server.OpsHandler)
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    try:
        # 1. Hosts list
        code, data = http_req(18787, "GET", "/api/hosts")
        assert code == 200 and any(h["id"] == "local" for h in data["hosts"]), data

        # 2. Validation via HTTP POST
        code, err = http_req(18787, "POST", "/api/hosts", {
            "name": "bad",
            "host": "-oProxyCommand=calc",
            "user": "root",
            "port": 22,
            "authType": "agent",
        })
        assert code == 400, (code, err)

        # 3. Live local telemetry probe
        code, m1 = http_req(18787, "GET", "/api/hosts/local/metrics")
        assert code == 200 and m1["status"] == "online", m1
        assert m1["memory"]["totalBytes"] > 0 and len(m1["disks"]) >= 1, m1
        assert len(m1["series"]) >= 1, m1

        # 4. Task execution & history
        code, exec_res = http_req(18787, "POST", "/api/hosts/local/exec", {"cmd": "echo VPS_OPS_TASK_OK"})
        assert code == 200 and exec_res["exitCode"] == 0 and "VPS_OPS_TASK_OK" in exec_res["stdout"], exec_res

        code, hist = http_req(18787, "GET", "/api/history?hostId=local")
        assert code == 200 and any("VPS_OPS_TASK_OK" in h["cmd"] for h in hist["history"]), hist

        # 4b. Task preset CRUD (POST -> PUT -> DELETE)
        code, created_t = http_req(18787, "POST", "/api/tasks", {"name": "Temp Check", "cmd": "echo 1"})
        assert code == 201 and created_t["task"]["name"] == "Temp Check", created_t
        tid = created_t["task"]["id"]
        code, updated_t = http_req(18787, "PUT", f"/api/tasks/{tid}", {"name": "Updated Check", "cmd": "echo 2"})
        assert code == 200 and updated_t["task"]["name"] == "Updated Check" and updated_t["task"]["cmd"] == "echo 2", updated_t
        code, deleted_t = http_req(18787, "DELETE", f"/api/tasks/{tid}")
        assert code == 200 and deleted_t["deleted"] == tid, deleted_t

        # 5. WebSocket PTY SSH/local shell test
        ws_key = base64.b64encode(os.urandom(16)).decode()
        s = socket.create_connection(("127.0.0.1", 18787), timeout=5)
        req_hdr = (
            "GET /ws/ssh?hostId=local&cols=90&rows=25 HTTP/1.1\r\n"
            "Host: 127.0.0.1:18787\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {ws_key}\r\n"
            "Sec-WebSocket-Version: 13\r\n\r\n"
        )
        s.sendall(req_hdr.encode())
        resp = b""
        while b"\r\n\r\n" not in resp:
            resp += s.recv(1024)
        expected_accept = base64.b64encode(hashlib.sha1((ws_key + server.WS_MAGIC).encode()).digest()).decode()
        assert b"101 Switching Protocols" in resp and expected_accept.encode() in resp, resp

        def send_masked(opcode: int, payload: bytes):
            mask = os.urandom(4)
            hdr = bytearray([0x80 | opcode, 0x80 | len(payload)]) + bytearray(mask)
            masked = bytes(payload[i] ^ mask[i % 4] for i in range(len(payload)))
            s.sendall(bytes(hdr) + masked)

        # Send resize + command
        send_masked(0x1, b'{"type":"resize","cols":110,"rows":30}')
        send_masked(0x1, b"echo WS_PTY_VERIFIED\r")

        output = b""
        deadline = time.monotonic() + 4.0
        s.settimeout(1.0)
        while time.monotonic() < deadline and b"WS_PTY_VERIFIED" not in output:
            frame = server.ws_read_frame(s)
            if frame is None:
                break
            op, pl = frame
            if op in (0x1, 0x2):
                output += pl
        assert b"WS_PTY_VERIFIED" in output, output
        send_masked(0x8, struct.pack("!H", 1000))
        s.close()
        # 6. Auth token gate check (LAN/Android mode)
        os.environ["VPS_OPS_TOKEN"] = "424242"
        try:
            code, unauth = http_req(18787, "GET", "/api/hosts")
            assert code == 401 and unauth.get("authRequired") is True, (code, unauth)

            auth_req = urllib.request.Request(
                "http://127.0.0.1:18787/api/hosts",
                headers={"Authorization": "Bearer 424242"},
            )
            with urllib.request.urlopen(auth_req, timeout=5) as resp:
                assert resp.status == 200
        finally:
            os.environ.pop("VPS_OPS_TOKEN", None)

        # 6b. Remote account auth gate enforcement check
        os.environ["VPS_OPS_AUTH_URL"] = "https://auth.example.com/vps-ops-auth"
        try:
            code, unauth = http_req(18787, "GET", "/api/hosts")
            assert code == 401 and unauth.get("accountAuthRequired") is True, (code, unauth)
        finally:
            os.environ["VPS_OPS_AUTH_URL"] = ""

        # 7. Agentic detection & config masking + tool-use approval loop
        code, det = http_req(18787, "GET", "/api/hosts/local/agent/detect")
        assert code == 200 and det.get("ok") is True and "detected" in det, det

        import agent  # noqa: E402
        # Verify Hermes + OpenClaw detection parser
        mock_probe = (
            "===BINS===\nhermes|/root/.local/bin/hermes\nopenclaw|/usr/local/bin/openclaw\n"
            "===HOME_AGENTS===\nhermes|/root/.hermes\nopenclaw|/root/.openclaw\n"
            "===OLLAMA===\n===OPENAI_LOCAL===\n18789|{\"data\":[{\"id\":\"openclaw/default\"}]}\n"
            "===OPENCLAW_GW===\n18789|active\n===PROCS===\n"
        )
        mock_det = agent.detect_vps_agents(
            {"id": "mock"},
            lambda h, c, t: {"exitCode": 0, "stdout": mock_probe, "stderr": "", "durationMs": 5.0},
        )
        labels = [d["label"] for d in mock_det["detected"]]
        assert any("Hermes" in l for l in labels), labels
        assert any("OpenClaw" in l for l in labels), labels
        orig_cfg = server._read_json(server.AGENT_CONFIG_FILE, {})
        orig_llm = agent._llm_step
        try:
            code, saved_cfg = http_req(18787, "POST", "/api/agent/config", {
                "provider": "anthropic",
                "model": "claude-opus-5-5",
                "apiKey": "sk-ant-test-secret-9999",
            })
            assert code == 200 and saved_cfg["hasApiKey"] is True and "9999" in saved_cfg["maskedKey"], saved_cfg
            assert "sk-ant-test-secret-9999" not in json.dumps(saved_cfg)

            call_idx = {"n": 0}
            def fake_llm_step(backend, messages, host, run_cmd_fn):
                call_idx["n"] += 1
                if call_idx["n"] == 1:
                    return {
                        "assistantContent": [{"type": "tool_use", "id": "tu_1", "name": "run_ssh_command", "input": {"cmd": "echo AGENT_OK", "reason": "Check echo"}}],
                        "text": "Checking server",
                        "toolCall": {"id": "tu_1", "cmd": "echo AGENT_OK", "reason": "Check echo"},
                    }
                return {"assistantContent": [{"type": "text", "text": "Done: AGENT_OK"}], "text": "Done: AGENT_OK", "toolCall": None}

            agent._llm_step = fake_llm_step
            code, run1 = http_req(18787, "POST", "/api/hosts/local/agent/run", {
                "prompt": "Verify echo",
                "mode": "apikey",
                "autoExecute": False,
            })
            assert code == 200 and run1["status"] == "awaiting_approval" and run1["pendingAction"]["cmd"] == "echo AGENT_OK", run1

            code, run2 = http_req(18787, "POST", "/api/hosts/local/agent/run", {
                "session": run1["session"],
                "decision": "approve",
                "autoExecute": False,
            })
            assert code == 200 and run2["status"] == "completed" and "AGENT_OK" in run2["steps"][0]["stdout"], run2

            code, cleared = http_req(18787, "DELETE", "/api/agent/config")
            assert code == 200 and cleared["hasApiKey"] is False and cleared["maskedKey"] == "", cleared
        finally:
            agent._llm_step = orig_llm
            if orig_cfg:
                server._write_json(server.AGENT_CONFIG_FILE, orig_cfg)
            elif server.AGENT_CONFIG_FILE.exists():
                server.AGENT_CONFIG_FILE.unlink()

        # 8. Cloud Multi-Tenant Mode + Encrypted Vault + Ephemeral RAM + Inline PEM
        import shutil
        orig_verify = server._verify_account_token
        os.environ["SERVOPS_CLOUD_MODE"] = "1"
        os.environ["VPS_OPS_AUTH_URL"] = "https://auth.example.com/vps-ops-auth"
        os.environ["SERVOPS_VAULT_KEY"] = "e2e-cloud-vault-key"
        fake_users = {
            "tok_alice": {"id": 9901, "username": "alice_test", "email": "alice@example.com"},
            "tok_bob": {"id": 9902, "username": "bob_test", "email": "bob@example.com"},
        }
        server._verify_account_token = lambda tok, override_url="": fake_users.get(tok)
        try:
            code, info = http_req(18787, "GET", "/api/app-info")
            assert code == 200 and info["cloudMode"] is True and info["authEnabled"] is True, info

            hdr_a = {"Authorization": "Bearer tok_alice"}
            hdr_b = {"Authorization": "Bearer tok_bob"}

            # Cloud mode: no local host, ssh-config blocked
            code, ha = http_req(18787, "GET", "/api/hosts", headers=hdr_a)
            assert code == 200 and ha["hosts"] == [], ha
            code, ssh_cfg = http_req(18787, "GET", "/api/ssh-config", headers=hdr_a)
            assert code == 403, (code, ssh_cfg)

            # Cloud mode blocks local / agent / keyPath
            for blocked in (
                {"name": "Local", "host": "127.0.0.1", "user": "root", "port": 22, "authType": "local"},
                {"name": "Agent", "host": "203.0.113.10", "user": "root", "port": 22, "authType": "agent"},
                {"name": "KeyFile", "host": "203.0.113.10", "user": "root", "port": 22, "authType": "key", "keyPath": "/etc/passwd"},
            ):
                code, _ = http_req(18787, "POST", "/api/hosts", blocked, headers=hdr_a)
                assert code == 400, (code, blocked)

            # Alice creates a password host (encrypted on disk) + an inline PEM host (ephemeral RAM only)
            sample_pem = "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXktdjEAAAAABG5vbmU=\n-----END OPENSSH PRIVATE KEY-----"
            code, created_pw = http_req(18787, "POST", "/api/hosts", {
                "name": "Alice Prod",
                "host": "203.0.113.20",
                "user": "ubuntu",
                "port": 22,
                "authType": "password",
                "password": "AliceSuperSecretPassword!",
                "rememberCredentials": True,
            }, headers=hdr_a)
            assert code == 201 and created_pw["host"]["hasPassword"] is True and "password" not in created_pw["host"], created_pw

            code, created_pem = http_req(18787, "POST", "/api/hosts", {
                "name": "Alice Ephemeral",
                "host": "203.0.113.21",
                "user": "ubuntu",
                "port": 2222,
                "authType": "key_inline",
                "privateKeyPem": sample_pem,
                "rememberCredentials": False,
            }, headers=hdr_a)
            assert code == 201 and created_pem["host"]["hasPrivateKey"] is True and created_pem["host"]["rememberCredentials"] is False, created_pem
            assert "privateKeyPem" not in created_pem["host"]

            # Verify plaintext password & PEM never hit disk
            alice_raw = server._hosts_file("u_9901").read_text(encoding="utf-8")
            assert "AliceSuperSecretPassword!" not in alice_raw, "Plaintext password leaked to disk!"
            assert "enc:v1:" in alice_raw, "Encrypted vault marker missing!"
            assert "b3BlbnNzaC1rZXktdjE" not in alice_raw, "Ephemeral PEM should not be written to disk!"

            # Verify runtime resolution + build_ssh_command temp PEM file creation & cleanup
            resolved_pw = server.get_host_by_id(created_pw["host"]["id"], user_key="u_9901")
            assert resolved_pw and resolved_pw["password"] == "AliceSuperSecretPassword!", resolved_pw
            resolved_pem = server.get_host_by_id(created_pem["host"]["id"], user_key="u_9901")
            assert resolved_pem and "BEGIN OPENSSH PRIVATE KEY" in resolved_pem["privateKeyPem"], resolved_pem
            argv, _, cleanup = server.build_ssh_command(resolved_pem, remote_cmd="id", user_key="u_9901")
            assert "-i" in argv and len(cleanup) == 1 and os.path.isfile(cleanup[0]), (argv, cleanup)
            server._cleanup_temp_files(cleanup)
            assert not os.path.exists(cleanup[0])

            # Multi-tenant isolation: Bob sees zero hosts and cannot touch Alice's hosts
            code, hb = http_req(18787, "GET", "/api/hosts", headers=hdr_b)
            assert code == 200 and hb["hosts"] == [], hb
            code, _ = http_req(18787, "DELETE", f"/api/hosts/{created_pw['host']['id']}", headers=hdr_b)
            assert code == 404, code

            # Deleting ephemeral host removes RAM credentials
            code, _ = http_req(18787, "DELETE", f"/api/hosts/{created_pem['host']['id']}", headers=hdr_a)
            assert code == 200
            assert server._get_ephemeral_creds("u_9901", created_pem["host"]["id"]) == {}
        finally:
            server._verify_account_token = orig_verify
            os.environ.pop("SERVOPS_CLOUD_MODE", None)
            os.environ.pop("SERVOPS_VAULT_KEY", None)
            os.environ["VPS_OPS_AUTH_URL"] = ""
            server._clear_user_ephemeral_creds("u_9901")
            server._clear_user_ephemeral_creds("u_9902")
            for ukey in ("u_9901", "u_9902"):
                udir = server.DATA_DIR / "users" / ukey
                if udir.exists():
                    shutil.rmtree(udir, ignore_errors=True)

        print("ALL E2E TESTS PASSED")
    finally:
        srv.shutdown()
        srv.server_close()


if __name__ == "__main__":
    run_e2e()
