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
from collections import deque
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

START = {"task_started", "turn_started", "TurnStarted", "TaskStarted"}
END = {"task_complete", "task_completed", "turn_completed", "TurnCompleted", "TaskComplete"}
STOP = {"turn_aborted", "task_aborted", "turn_interrupted", "TurnAborted"}
FAIL = {"turn_failed", "task_failed"}
MAX_LINE = 2 * 1024 * 1024
TAIL = 512 * 1024
MAX_WAIT = 25
DISCOVERY_INTERVAL = 5
COLD_SCAN_INTERVAL = 15
HISTORY_LIMIT = 36
HISTORY_BYTES = 8 * 1024 * 1024

def default_codex_home(environ=None, platform=None, fallback=None):
    """Native desktop Windows and CLI share %USERPROFILE%/.codex.
    An explicit CODEX_HOME always wins; never inspect auth or app settings.
    """
    environ = os.environ if environ is None else environ
    platform = os.name if platform is None else platform
    fallback = Path.home() if fallback is None else Path(fallback)
    if environ.get("CODEX_HOME"):
        return Path(environ["CODEX_HOME"]).expanduser()
    if platform == "nt" and environ.get("USERPROFILE"):
        return Path(environ["USERPROFILE"]) / ".codex"
    return fallback / ".codex"

def open_read(path):
    """Open read-only, including on Windows while the app is appending/rotating."""
    if os.name != "nt":
        return path.open("rb")
    import ctypes
    import msvcrt
    from ctypes import wintypes
    create = ctypes.WinDLL("kernel32", use_last_error=True).CreateFileW
    create.argtypes = [wintypes.LPCWSTR,wintypes.DWORD,wintypes.DWORD,wintypes.LPVOID,
                       wintypes.DWORD,wintypes.DWORD,wintypes.HANDLE]
    create.restype = wintypes.HANDLE
    # GENERIC_READ, share read/write/delete, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL
    handle = create(str(path),0x80000000,7,None,3,0x80,None)
    if handle == ctypes.c_void_p(-1).value:
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        fd = msvcrt.open_osfhandle(handle, os.O_RDONLY | os.O_BINARY)
    except Exception:
        ctypes.WinDLL("kernel32", use_last_error=True).CloseHandle(wintypes.HANDLE(handle))
        raise
    return os.fdopen(fd,"rb")

def safe_entry(path):
    """Don't follow symlinks or Windows junction/reparse points."""
    try:
        info = path.lstat()
        return info if not stat.S_ISLNK(info.st_mode) and not (
            getattr(info,"st_file_attributes",0) & getattr(stat,"FILE_ATTRIBUTE_REPARSE_POINT",0x400)) else None
    except OSError:
        return None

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

def lifecycle_status(row):
    """Return only explicit lifecycle states, not guesses from text or file activity."""
    payload = row.get("payload")
    if row.get("type") != "event_msg" or not isinstance(payload, dict):
        return None
    kind = payload.get("type")
    if not isinstance(kind, str):
        return None
    if kind in START:
        return "working"
    if kind in END:
        return {"failed": "failed", "interrupted": "interrupted"}.get(payload.get("status"), "completed")
    if kind in STOP:
        return "interrupted"
    if kind in FAIL:
        return "failed"
    return None

def reverse_records(f, end, budget=None):
    """Yield complete records (byte start, JSON), newest first, with bounded memory."""
    if end <= 0:
        return
    f.seek(end - 1)
    suffix = b"" if f.read(1) == b"\n" else None
    floor = max(0, end - budget) if budget is not None else 0
    while end > floor:
        start = max(floor, end - TAIL)
        f.seek(start)
        chunk = f.read(end - start)
        parts = chunk.split(b"\n")
        if len(parts) == 1:
            suffix = (parts[0] + suffix if suffix is not None and
                      len(parts[0]) + len(suffix) < MAX_LINE else None)
        else:
            pos = end - len(parts[-1])
            if suffix is not None and parts[-1] + suffix and len(parts[-1]) + len(suffix) < MAX_LINE:
                yield pos, parse(parts[-1] + suffix)
            for line in reversed(parts[1:-1]):
                pos -= len(line) + 1
                if len(line) < MAX_LINE:
                    yield pos, parse(line)
            suffix = parts[0]
        end = start
    if floor == 0 and suffix:
        yield 0, parse(suffix)

def previous_lifecycle(f, end):
    for _, row in reverse_records(f, end):
        status = lifecycle_status(row)
        if status is not None:
            return status, event_time(row) if status == "working" else 0
    return "unknown", 0

def event_time(row):
    try:
        return int(datetime.fromisoformat(str(row.get("timestamp", "")).replace("Z", "+00:00")).timestamp())
    except (ValueError, TypeError, OverflowError, OSError):
        return 0

# These are deliberately generic labels: never transmit command strings, arguments,
# tool output, private reasoning or user prompts.
TOOLS = {
    "exec_command_begin": ("Running command", "tool", 0),
    "exec_command_end": ("Command finished", "tool", 1),
    "patch_apply_begin": ("Applying edits", "tool", 0),
    "patch_apply_end": ("Edits finished", "tool", 0),
    "web_search_begin": ("Searching online", "tool", 0),
    "web_search_end": ("Search finished", "tool", 0),
    "mcp_tool_call_begin": ("Using a connected tool", "tool", 0),
    "mcp_tool_call_end": ("Tool finished", "tool", 0),
    "image_generation_begin": ("Generating image", "tool", 0),
    "image_generation_end": ("Image generation finished", "tool", 0),
}
FUNCTIONS = {
    "exec_command": "Running command", "shell": "Running command",
    "shell_command": "Running command", "write_stdin": "Checking command",
    "apply_patch": "Applying edits", "web_search": "Searching online",
    "view_image": "Inspecting image", "spawn_agent": "Delegating work",
    "wait_agent": "Waiting for agent", "update_plan": "Updating plan",
}

def public_event(row):
    p = row.get("payload")
    if not isinstance(p, dict):
        return None
    kind = p.get("type")
    t = row.get("type")
    stamp = event_time(row)
    def item(typ, text, activity="", commands=0):
        return {"kind": typ, "text": text, "at": stamp, "activity": activity, "commands": commands}
    life = lifecycle_status(row)
    if life:
        return item("status", {"working":"Turn started", "completed":"Turn completed",
                    "interrupted":"Turn interrupted", "failed":"Turn failed"}[life])
    if t == "event_msg" and kind == "agent_message" and p.get("phase") in (None,"commentary","final"):
        msg = clean(p.get("message"), 2400)
        if msg:
            return item("message", msg, "Writing update")
    if t == "response_item" and kind == "message" and p.get("role") == "assistant" and p.get("phase") in (None,"commentary","final"):
        parts = p.get("content", [])
        if isinstance(parts,list):
            msg = clean(" ".join(x["text"] for x in parts if isinstance(x,dict)
                                 and x.get("type")=="output_text" and isinstance(x.get("text"),str)),2400)
            if msg:
                return item("message",msg,"Writing update")
    if t == "event_msg" and isinstance(kind,str) and kind in TOOLS:
        text, typ, commands = TOOLS[kind]
        return item(typ,text,text,commands)
    if t == "response_item" and kind in ("function_call","custom_tool_call"):
        name = p.get("name")
        label = FUNCTIONS.get(name, "Using a tool") if isinstance(name,str) else "Using a tool"
        return item("tool",label,label)
    if t == "response_item" and kind in ("function_call_output","custom_tool_call_output"):
        return item("tool","Tool returned","Processing result")
    return None

def apply(state, row):
    payload = row.get("payload")
    if not isinstance(payload, dict):
        return
    kind = payload.get("type")
    entry = public_event(row)
    if entry is not None:
        life = lifecycle_status(row)
        if life == "working":
            state.update(turn_started_at=entry["at"], commands=0, activity="Working")
        elif life:
            state["activity"] = entry["text"]
        elif entry["activity"]:
            state["activity"] = entry["activity"]
        state["commands"] = state.get("commands",0) + entry["commands"]
        # Dedupe duplicated public messages emitted by both event formats.
        key = (entry["kind"],entry["text"])
        if key != state.get("last_event") or entry["kind"] != "message":
            state["history_version"] = state.get("history_version",0) + 1
            state["last_event"] = key
    if row.get("type") == "session_meta":
        state["id"] = clean(payload.get("id"), 100) or state["id"]
        # Never emit a full filesystem path.
        cwd = payload.get("cwd", "")
        if isinstance(cwd, str):
            state["fallback"] = clean(cwd.replace("\\", "/").rstrip("/").split("/")[-1], 100)
    if row.get("type") == "event_msg":
        status = lifecycle_status(row)
        if status is not None:
            state["status"] = status
            if kind in START:
                state["message"] = ""
            elif kind in END and payload.get("last_agent_message"):
                state["message"] = clean(payload["last_agent_message"])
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
        self.last_cold_scan = 0
        self.recent = recent_hours * 3600
        self.stale = stale_minutes * 60
        self.preview = preview
        self.files = {}
        self.lock = threading.Lock()
        self.changed = threading.Condition(self.lock)
        self.epoch = secrets.token_hex(6)
        self.sequence = 0
        self.changes = deque(maxlen=16)
        self.snapshot = {"sessions": [], "scan_at": 0, "error": "", "revision": self.epoch + ":0"}
        self.paths = set()
        self.last_discovery = 0
        self.index_stamp = None
        self.titles = {}
        self.history_sources = {}

    def read_titles(self):
        path = self.home / "session_index.jsonl"
        try:
            info = safe_entry(path)
            if not info or not stat.S_ISREG(info.st_mode):
                return
            stamp = info.st_mtime_ns
            if stamp == self.index_stamp:
                return
            result = {}
            with open_read(path) as f:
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
        if current and current["stamp"] == info.st_mtime_ns and current["size"] == info.st_size and current.get("inode")==info.st_ino:
            return
        state = dict(current or {"id": path.stem, "fallback": "Codex session", "status": "unknown",
                                "message": "", "offset": 0})
        reset = not current or info.st_size < state["offset"] or info.st_ino != state.get("inode")
        with open_read(path) as f:
            history_end = 0
            if reset:
                state.update(status="unknown", message="", offset=0, displayed_at=0,
                             turn_started_at=0, activity="", commands=0, history_version=0, last_event=None)
                apply(state, parse(f.readline(MAX_LINE)))
                if info.st_size > TAIL:
                    f.seek(info.st_size - TAIL)
                    f.readline(MAX_LINE)  # skip potentially partial first record
                    history_end = f.tell()
                else:
                    f.seek(0)
            else:
                f.seek(state["offset"])
            public_before = (state["status"],state["message"], state.get("history_version",0))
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
            # A long-running turn may have started well before the last 512 KiB.
            # Recover only on cold load, without rescanning old logs each update.
            if history_end and state["status"] == "unknown":
                state["status"], state["turn_started_at"] = previous_lifecycle(f, history_end)
        if not state.get("displayed_at") or public_before != (state["status"],state["message"],state.get("history_version",0)):
            state["displayed_at"] = info.st_mtime
        state.update(stamp=info.st_mtime_ns, size=info.st_size, inode=info.st_ino, updated=info.st_mtime)
        self.files[path] = state

    def publish(self, rows, error, now=None):
        now = int(time.time() if now is None else now)
        with self.changed:
            modified = rows != self.snapshot["sessions"] or error != self.snapshot["error"]
            old_revision = self.snapshot["revision"]
            if modified:
                self.sequence += 1
                old = {r["id"]:r for r in self.snapshot["sessions"]}
                new = {r["id"]:r for r in rows}
                upserts = {key:row for key,row in new.items() if old.get(key)!=row}
                removed = set(old)-set(new)
                # Protect against very large history on mass discovery or deletion.
                if len(upserts)+len(removed)>128:
                    self.changes.clear()
                else:
                    self.changes.append((old_revision, f"{self.epoch}:{self.sequence}", upserts, removed))
            self.snapshot = {"sessions":rows, "scan_at":now, "error":error,
                             "revision":f"{self.epoch}:{self.sequence}"}
            if modified:
                self.changed.notify_all()

    def response(self, since, delta):
        """Called with condition locked. Snapshots are replaced, not mutated."""
        snapshot = self.snapshot
        if since == snapshot["revision"]:
            return {k:snapshot[k] for k in ("revision","scan_at","error")} | {"unchanged":True}
        if not delta or not since:
            return snapshot
        # Merge consecutive bounded deltas, or fall back to a full snapshot.
        cursor = since
        upserts = {}
        removed = set()
        for start, end, adds, deletes in self.changes:
            if start != cursor:
                continue
            for key in deletes:
                upserts.pop(key,None); removed.add(key)
            for key, row in adds.items():
                removed.discard(key); upserts[key]=row
            cursor = end
        if cursor != snapshot["revision"]:
            return snapshot
        return {k:snapshot[k] for k in ("revision","scan_at","error")} | {
            "delta":True,"upsert":list(upserts.values()),"remove":sorted(removed)}

    def scan(self):
        now = time.time()
        root = self.home / "sessions"
        root_info = safe_entry(root)
        if root_info is None or not stat.S_ISDIR(root_info.st_mode):
            self.publish([], "Codex sessions directory unavailable", now)
            return
        discover = now - self.last_discovery >= DISCOVERY_INTERVAL
        cold_scan = now - self.last_cold_scan >= COLD_SCAN_INTERVAL
        if discover:
            paths = set()
            for d, dirs, names in os.walk(root, followlinks=False):
                # Windows junctions may not be reported as symlinks.
                dirs[:] = [name for name in dirs if safe_entry(Path(d)/name) is not None]
                paths.update(Path(d)/n for n in names if n.startswith("rollout-") and n.endswith(".jsonl"))
            new = paths - self.paths
            for p in self.paths - paths:
                self.files.pop(p,None)
            self.paths = paths
            self.last_discovery = now
        else:
            new = set()
        self.read_titles()
        # Hot paths (including recently completed sessions) are checked every second.
        # All cold files are checked on a slower cadence so an old resumed thread is discovered.
        candidates = self.paths if cold_scan else (set(self.files) | new)
        if cold_scan:
            self.last_cold_scan = now
        for path in candidates:
            info = safe_entry(path)
            if not info or not stat.S_ISREG(info.st_mode) or now - info.st_mtime > self.recent:
                self.files.pop(path, None)
                continue
            try:
                self.scan_file(path, info)
            except OSError:
                # Windows app may momentarily rotate or lock a file; retain the last observation.
                continue
        rows = []
        sources = {}
        for path, state in list(self.files.items()):
            age = max(0, now - state["updated"])
            if age > self.recent:
                self.files.pop(path, None)
                continue
            status = state["status"]
            if status in ("working", "unknown") and age > self.stale:
                status = "stale"
            rows.append({"id":state["id"],"title":(self.titles.get(state["id"]) or state["fallback"]) if self.preview else "Codex session",
                         "status":status,"message":state["message"] if self.preview else "",
                         "updated_at":int(state["displayed_at"]),
                         "activity":state.get("activity","") if self.preview else "",
                         "commands":state.get("commands",0),
                         "turn_started_at":state.get("turn_started_at",0),
                         "history_version":state.get("history_version",0)})
            sources[state["id"]] = (path,state["offset"],state["inode"])
        with self.changed:
            self.history_sources = sources
        rows.sort(key=lambda r: (r["status"] not in ("working","unknown"), -r["updated_at"], r["id"]))
        self.publish(rows,"",now)

    def history(self, session_id, before=None):
        """Page backward through public events in the selected file only."""
        if not self.preview:
            return {"entries":[],"next_before":None}
        with self.changed:
            source = self.history_sources.get(session_id)
        if not source:
            return None
        path, offset, inode = source
        info = safe_entry(path)
        if not info or not stat.S_ISREG(info.st_mode) or info.st_ino != inode:
            return None
        end = min(offset, info.st_size, before if before is not None else offset)
        entries = []
        next_before = None
        prev = None
        earliest = None
        try:
            with open_read(path) as f:
                for pos, row in reverse_records(f, end, HISTORY_BYTES):
                    earliest = pos
                    item = public_event(row)
                    if not item:
                        continue
                    key = (item["kind"],item["text"])
                    if item["kind"] == "message" and key == prev:
                        continue
                    prev = key
                    if len(entries) >= HISTORY_LIMIT:
                        # This record is not returned; the next page begins before
                        # the oldest returned record, so it will not be lost.
                        next_before = entries[-1]["id"]
                        break
                    item["id"] = pos
                    entries.append(item)
                else:
                    if end > HISTORY_BYTES:
                        # Continue at the bounded byte window; boundary fragment is discarded.
                        next_before = earliest if earliest is not None else max(0,end-HISTORY_BYTES)
        except OSError:
            return None
        return {"entries":entries,"next_before":next_before}

    def run(self):
        while True:
            try:
                self.scan()
            except Exception:
                self.publish([], "Session scan failed")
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
            request = urlsplit(self.path)
            params = parse_qs(request.query)
            if request.path == "/v1/history":
                try:
                    before = int(params["before"][0]) if "before" in params else None
                    if before is not None and before < 0:
                        raise ValueError()
                except ValueError:
                    self.send_error(400)
                    return
                payload = watcher.history(params.get("id",[""])[0], before)
                if payload is None:
                    self.send_error(404)
                    return
                self.send_json(payload)
                return
            if request.path != "/v1/sessions":
                self.send_error(404)
                return
            since = params.get("since",[None])[0]
            try:
                wait = max(0,min(MAX_WAIT,int(params.get("wait",["0"])[0])))
            except ValueError:
                self.send_error(400)
                return
            with watcher.changed:
                if since == watcher.snapshot["revision"] and wait:
                    watcher.changed.wait_for(lambda: watcher.snapshot["revision"] != since,timeout=wait)
                payload = watcher.response(since,params.get("delta",["0"])[0]=="1")
            self.send_json(payload)
        def send_json(self, payload):
            body = json.dumps(payload,ensure_ascii=False,separators=(",",":")).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
    return Handler

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--codex-home", type=Path, default=default_codex_home())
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
