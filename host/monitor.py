#!/usr/bin/env python3
"""Read-only, localhost-only session status server. Standard library only."""
import argparse
import hmac
import json
import os
import secrets
import stat
import threading
import time
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

START = {"task_started", "turn_started", "TurnStarted", "TaskStarted"}
END = {"task_complete", "task_completed", "turn_completed", "TurnCompleted", "TaskComplete"}
STOP = {"turn_aborted", "task_aborted", "turn_interrupted", "TurnAborted"}
FAIL = {"turn_failed", "task_failed"}
MAX_LINE = 2 * 1024 * 1024
TAIL = 512 * 1024

def clean(s, n=400):
    if not isinstance(s, str):
        return ""
    return " ".join(s.split())[:n]

def parse(line):
    try:
        data = json.loads(line)
        return data if isinstance(data, dict) else {}
    except (ValueError, UnicodeError):
        return {}

def apply(state, row):
    payload = row.get("payload")
    if not isinstance(payload, dict):
        return
    kind = payload.get("type")
    if row.get("type") == "session_meta":
        state["id"] = clean(payload.get("id"), 100) or state["id"]
        # Never emit a full filesystem path.
        cwd = payload.get("cwd", "")
        if isinstance(cwd, str):
            state["fallback"] = clean(cwd.replace("\\", "/").rstrip("/").split("/")[-1], 100)
    if row.get("type") == "event_msg":
        if kind in START:
            state["status"] = "working"
        elif kind in END:
            last_status = payload.get("status")
            state["status"] = {"failed":"failed", "interrupted":"interrupted"}.get(last_status, "completed")
            if payload.get("last_agent_message"):
                state["message"] = clean(payload["last_agent_message"])
        elif kind in STOP:
            state["status"] = "interrupted"
        elif kind in FAIL:
            state["status"] = "failed"
        elif kind == "agent_message":
            phase = payload.get("phase")
            if phase in (None, "commentary", "final"):
                state["message"] = clean(payload.get("message")) or state["message"]
    if row.get("type") == "response_item" and kind == "message" and payload.get("role") == "assistant":
        if payload.get("phase") in (None, "commentary", "final"):
            parts = payload.get("content", [])
            if isinstance(parts, list):
                msg = " ".join(x.get("text", "") for x in parts
                               if isinstance(x, dict) and x.get("type") == "output_text"
                               and isinstance(x.get("text"), str))
                state["message"] = clean(msg) or state["message"]

class Watcher:
    def __init__(self, home, recent_hours=24, stale_minutes=30, preview=True):
        self.home = Path(home)
        self.recent = recent_hours * 3600
        self.stale = stale_minutes * 60
        self.preview = preview
        self.files = {}
        self.lock = threading.Lock()
        self.snapshot = {"sessions": [], "scan_at": 0, "error": ""}
        self.paths = []
        self.last_discovery = 0
        self.index_stamp = None
        self.titles = {}

    def read_titles(self):
        path = self.home / "session_index.jsonl"
        try:
            if path.is_symlink():
                return
            stamp = path.stat().st_mtime_ns
            if stamp == self.index_stamp:
                return
            result = {}
            with path.open("rb") as f:
                for line in f:
                    row = parse(line)
                    if isinstance(row.get("id"), str):
                        title = clean(row.get("thread_name") or row.get("title"), 100)
                        if title:
                            result[row["id"]] = title
            self.titles = result
            self.index_stamp = stamp
        except OSError:
            pass

    def scan_file(self, path, info):
        current = self.files.get(path)
        if current and current["stamp"] == info.st_mtime_ns and current["size"] == info.st_size:
            return
        state = dict(current or {"id": path.stem, "fallback": "Codex session", "status": "unknown",
                                "message": "", "offset": 0})
        reset = not current or info.st_size < state["offset"] or info.st_ino != state.get("inode")
        with path.open("rb") as f:
            if reset:
                state.update(status="unknown", message="", offset=0)
                apply(state, parse(f.readline(MAX_LINE)))
                if info.st_size > TAIL:
                    f.seek(info.st_size - TAIL)
                    f.readline(MAX_LINE)  # skip potentially partial first record
                else:
                    f.seek(0)
            else:
                f.seek(state["offset"])
            while True:
                start = f.tell()
                line = f.readline(MAX_LINE)
                if not line:
                    break
                if not line.endswith(b"\n"):
                    # Oversized records are skipped until newline; incomplete records retried.
                    if len(line) == MAX_LINE:
                        while line and not line.endswith(b"\n"):
                            line = f.readline(MAX_LINE)
                        if line:
                            state["offset"] = f.tell()
                            continue
                    f.seek(start)
                    break
                apply(state, parse(line))
            state["offset"] = f.tell()
        state.update(stamp=info.st_mtime_ns, size=info.st_size, inode=info.st_ino, updated=info.st_mtime)
        self.files[path] = state

    def scan(self):
        now = time.time()
        root = self.home / "sessions"
        if not root.is_dir():
            with self.lock:
                self.snapshot = {"sessions": [], "scan_at": now, "error": "Codex sessions directory unavailable"}
            return
        if now - self.last_discovery >= 5:
            # os.walk doesn't follow symlink directories by default.
            self.paths = [Path(d) / n for d, _, names in os.walk(root, followlinks=False)
                          for n in names if n.startswith("rollout-") and n.endswith(".jsonl")]
            self.last_discovery = now
        self.read_titles()
        for path in self.paths:
            try:
                info = path.lstat()
                if not stat.S_ISREG(info.st_mode) or now - info.st_mtime > self.recent:
                    self.files.pop(path, None)
                    continue
                self.scan_file(path, info)
            except OSError:
                self.files.pop(path, None)
        rows = []
        for path, s in list(self.files.items()):
            age = max(0, now - s["updated"])
            if age > self.recent:
                self.files.pop(path, None)
                continue
            status = s["status"]
            if status in ("working", "unknown") and age > self.stale:
                status = "stale"
            rows.append({"id": s["id"], "title": (self.titles.get(s["id"]) or s["fallback"]) if self.preview else "Codex session",
                         "status": status, "message": s["message"] if self.preview else "",
                         "updated_at": int(s["updated"])})
        rows.sort(key=lambda r: (r["status"] not in ("working", "unknown"), -r["updated_at"]))
        with self.lock:
            self.snapshot = {"sessions": rows, "scan_at": int(now), "error": ""}

    def run(self):
        while True:
            try:
                self.scan()
            except Exception:
                with self.lock:
                    self.snapshot = {"sessions": [], "scan_at": int(time.time()), "error": "Session scan failed"}
            time.sleep(1)

def token_at(path):
    path.parent.mkdir(parents=True, exist_ok=True)
    try:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w") as f:
            f.write(secrets.token_urlsafe(32) + "\n")
    except FileExistsError:
        pass
    if path.is_symlink():
        raise ValueError("Token file must not be a symlink")
    token = path.read_text().strip()
    if len(token) < 32:
        raise ValueError("Token must be at least 32 characters")
    return token

def make_handler(watcher, token):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass  # no messages, tokens or paths in access logs
        def do_GET(self):
            if not hmac.compare_digest(self.headers.get("Authorization", "").encode("utf-8"), ("Bearer " + token).encode("utf-8")):
                self.send_error(401)
                return
            if self.path != "/v1/sessions":
                self.send_error(404)
                return
            with watcher.lock:
                body = json.dumps(watcher.snapshot, ensure_ascii=False).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
    return Handler

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--codex-home", type=Path, default=Path(os.environ.get("CODEX_HOME", str(Path.home() / ".codex"))))
    parser.add_argument("--token-file", type=Path, default=Path.home() / ".codex-live-monitor" / "token")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--recent-hours", type=float, default=24)
    parser.add_argument("--stale-minutes", type=float, default=30)
    parser.add_argument("--hide-previews", action="store_true")
    args = parser.parse_args()
    token = token_at(args.token_file)
    watcher = Watcher(args.codex_home, args.recent_hours, args.stale_minutes, not args.hide_previews)
    watcher.scan()
    server = ThreadingHTTPServer(("127.0.0.1", args.port), make_handler(watcher, token))
    threading.Thread(target=watcher.run, daemon=True).start()
    print(f"Serving localhost:{args.port}. Pairing token stored in {args.token_file}.", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()

if __name__ == "__main__":
    main()
