#!/usr/bin/env python3
"""ServOps Desktop Launcher — runs embedded ServOps server + native desktop window."""

from __future__ import annotations

import os
import sys
import threading
import webbrowser
from pathlib import Path


def _resource_root() -> Path:
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        return Path(sys._MEIPASS)  # type: ignore[attr-defined]
    return Path(__file__).resolve().parent.parent


def _default_data_dir() -> Path:
    if os.name == "nt":
        base = Path(os.environ.get("APPDATA") or Path.home())
        return base / "ServOps" / "data"
    xdg = os.environ.get("XDG_DATA_HOME", "").strip()
    if xdg:
        return Path(xdg) / "servops" / "data"
    return Path.home() / ".servops" / "data"


def main() -> None:
    root = _resource_root()
    if str(root) not in sys.path:
        sys.path.insert(0, str(root))

    data_dir = Path(os.environ.get("SERVOPS_DATA_DIR", "").strip() or _default_data_dir())
    data_dir.mkdir(parents=True, exist_ok=True)
    os.environ["SERVOPS_DATA_DIR"] = str(data_dir)
    os.environ["SERVOPS_PUBLIC_DIR"] = str(root / "public")
    os.environ.setdefault("SERVOPS_CLOUD_MODE", "0")
    os.environ.setdefault("VPS_OPS_AUTH_URL", "")

    import server  # noqa: E402

    server.load_hosts()
    if not server.TASKS_FILE.exists():
        server._write_json(server.TASKS_FILE, server.DEFAULT_TASKS)

    httpd = server.ThreadedHTTPServer(("127.0.0.1", 0), server.OpsHandler)
    port = httpd.server_address[1]
    url = f"http://127.0.0.1:{port}/"

    srv_thread = threading.Thread(target=httpd.serve_forever, daemon=True, name="servops-http")
    srv_thread.start()

    try:
        try:
            import webview  # type: ignore[import-not-found]
        except Exception:
            webview = None

        if webview is not None:
            try:
                webview.create_window(
                    "ServOps Console",
                    url,
                    width=1360,
                    height=860,
                    min_size=(960, 640),
                    background_color="#0a0b0d",
                )
                webview.start()
                return
            except Exception as exc:
                print(f"Native WebView unavailable ({exc}); falling back to system browser.")

        print(f"ServOps Desktop running at {url} (Ctrl+C to quit)")
        webbrowser.open(url)
        srv_thread.join()
    except KeyboardInterrupt:
        pass
    finally:
        httpd.shutdown()
        httpd.server_close()


if __name__ == "__main__":
    main()
