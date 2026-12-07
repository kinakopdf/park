#!/usr/bin/env python3
"""
Lightweight zero-dependency HTTP relay server for Muse Secure VM <-> house (Android).

Run inside Muse Secure VM (Python 3 stdlib only, no pip install):
  python3 relay_server.py --port 8787

Then expose http://127.0.0.1:8787 over HTTPS (e.g. Cloudflare Quick Tunnel):
  cloudflared tunnel --url http://127.0.0.1:8787
"""

import argparse
import hmac
import json
import os
import queue
import secrets
import sys
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse


class RelayState:
    def __init__(self, token: str):
        self.token = token
        self.lock = threading.Lock()
        self.queues = {1: queue.Queue(), 2: queue.Queue(), 3: queue.Queue()}
        self.waiters = {}   # cmd_id -> threading.Event
        self.results = {}   # cmd_id -> dict
        self.last_seen = {} # tab -> unix timestamp

    def authorize(self, auth_header: str) -> bool:
        if not auth_header or not auth_header.startswith("Bearer "):
            return False
        supplied = auth_header[7:].strip()
        return hmac.compare_digest(supplied, self.token)

    def mark_seen(self, tab: int):
        with self.lock:
            self.last_seen[tab] = time.time()

    def enqueue_and_wait(self, tab: int, cmd: dict, timeout: float) -> dict:
        if tab not in self.queues:
            return {"ok": False, "error": f"invalid tab: {tab}"}
        cmd_id = cmd.get("id") or uuid.uuid4().hex[:12]
        cmd["id"] = cmd_id
        ev = threading.Event()
        with self.lock:
            self.waiters[cmd_id] = ev
        self.queues[tab].put(cmd)
        finished = ev.wait(timeout=timeout)
        with self.lock:
            self.waiters.pop(cmd_id, None)
            res = self.results.pop(cmd_id, None)
        if not finished or res is None:
            return {
                "ok": False,
                "error": f"スマホ側 (tab {tab}) からの応答がタイムアウトしました ({timeout}s)。常駐とブリッジ設定を確認してください。",
            }
        return res

    def poll(self, tab: int, timeout: float):
        if tab not in self.queues:
            return None
        self.mark_seen(tab)
        try:
            cmd = self.queues[tab].get(timeout=timeout)
            self.mark_seen(tab)
            return cmd
        except queue.Empty:
            self.mark_seen(tab)
            return None

    def deliver_result(self, cmd_id: str, tab: int, result: dict) -> bool:
        self.mark_seen(tab)
        with self.lock:
            ev = self.waiters.get(cmd_id)
            if ev is None:
                return False
            self.results[cmd_id] = result
            ev.set()
            return True

    def status_snapshot(self) -> dict:
        now = time.time()
        with self.lock:
            tabs = {}
            for t in (1, 2, 3):
                ts = self.last_seen.get(t)
                tabs[str(t)] = {
                    "online": ts is not None and (now - ts) < 40.0,
                    "lastSeenSecAgo": round(now - ts, 1) if ts is not None else None,
                }
        return {"ok": True, "tabs": tabs}


def make_handler(state: RelayState):
    class RelayHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            sys.stderr.write(f"[relay] {self.address_string()} - {fmt % args}\n")

        def _send_json(self, code: int, obj: dict):
            raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _read_json(self) -> dict:
            length = int(self.headers.get("Content-Length", "0"))
            if length <= 0 or length > 2_000_000:
                return {}
            raw = self.rfile.read(length)
            return json.loads(raw.decode("utf-8"))

        def do_GET(self):
            parsed = urlparse(self.path)
            if parsed.path == "/health":
                self._send_json(200, {"ok": True})
                return
            if not state.authorize(self.headers.get("Authorization", "")):
                self._send_json(401, {"ok": False, "error": "unauthorized"})
                return

            if parsed.path == "/status":
                self._send_json(200, state.status_snapshot())
                return

            if parsed.path == "/poll":
                qs = parse_qs(parsed.query)
                tab = int(qs.get("tab", ["1"])[0])
                timeout = max(1.0, min(30.0, float(qs.get("timeout", ["25"])[0])))
                cmd = state.poll(tab, timeout)
                if cmd is None:
                    self.send_response(204)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                else:
                    self._send_json(200, cmd)
                return

            self._send_json(404, {"ok": False, "error": "not found"})

        def do_POST(self):
            parsed = urlparse(self.path)
            if not state.authorize(self.headers.get("Authorization", "")):
                self._send_json(401, {"ok": False, "error": "unauthorized"})
                return

            try:
                body = self._read_json()
            except Exception as e:
                self._send_json(400, {"ok": False, "error": f"invalid json: {e}"})
                return

            if parsed.path == "/result":
                cmd_id = str(body.get("id", ""))
                tab = int(body.get("tab", 1))
                result = body.get("result", {})
                matched = state.deliver_result(cmd_id, tab, result)
                self._send_json(200, {"ok": True, "matched": matched})
                return

            if parsed.path == "/cmd":
                tab = int(body.get("tab", 1))
                timeout = max(1.0, min(60.0, float(body.get("timeout", 30.0))))
                cmd = dict(body)
                cmd.pop("timeout", None)
                res = state.enqueue_and_wait(tab, cmd, timeout)
                self._send_json(200, res)
                return

            self._send_json(404, {"ok": False, "error": "not found"})

    return RelayHandler


def load_or_create_token(token_arg: str, token_file: str) -> str:
    if token_arg:
        return token_arg.strip()
    env_tok = os.environ.get("HOUSE_BRIDGE_TOKEN", "").strip()
    if env_tok:
        return env_tok
    if os.path.isfile(token_file):
        with open(token_file, "r", encoding="utf-8") as f:
            tok = f.read().strip()
            if tok:
                return tok
    tok = secrets.token_urlsafe(24)
    old_umask = os.umask(0o077)
    try:
        with open(token_file, "w", encoding="utf-8") as f:
            f.write(tok)
        os.chmod(token_file, 0o600)
    finally:
        os.umask(old_umask)
    return tok


def main():
    parser = argparse.ArgumentParser(description="House Android Browser Bridge Relay Server")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--token", default="")
    parser.add_argument("--token-file", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), ".bridge_token"))
    args = parser.parse_args()

    token = load_or_create_token(args.token, args.token_file)
    state = RelayState(token)
    server = ThreadingHTTPServer((args.host, args.port), make_handler(state))

    print(f"House Relay Server listening on http://{args.host}:{args.port}", flush=True)
    print(f"Bearer Token: {token}", flush=True)
    print(f"Token File  : {args.token_file}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
