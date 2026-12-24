#!/usr/bin/env python3
# Copyright 2026 Vivek
# SPDX-License-Identifier: Apache-2.0
"""
PhoneAgent bridge (v2) - runs inside Debian (proot-distro) in Termux.

The PhoneAgent app installs and starts this script through Termux. It keeps
one Claude Code process per conversation, streams what Claude does to the app
as numbered events (so the app can reconnect without losing anything), and
holds every permission request until you answer it in the app.

Listens on 127.0.0.1 only; every request must carry the app's token.
"""
import argparse
import json
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

VERSION = 16
TERMUX_HOME = "/data/data/com.termux/files/home"


def find_claude_home():
    """Claude Code may be installed in Debian's own home or in Termux's home
    (if Debian was entered with --termux-home). Use whichever has it; its
    login and settings live in the same home."""
    for home in (os.path.expanduser("~"), "/root", TERMUX_HOME):
        if os.path.exists(os.path.join(home, ".local", "bin", "claude")):
            return home
    return None


CLAUDE_HOME = find_claude_home()
CLAUDE = os.path.join(CLAUDE_HOME or "/root", ".local", "bin", "claude")
WORKDIR = os.path.join(CLAUDE_HOME or "/root", "claude-workspace")
ATTACH_DIR = os.path.join(WORKDIR, "attachments")
MAX_ATTACHMENT = 100 * 1024 * 1024
CONV_ID = re.compile(r"^[0-9a-fA-F-]{8,64}$")
MODELS_CACHE = os.path.join(TERMUX_HOME, ".phoneagent-models.json")
MODELS_MAX_AGE = 24 * 3600

# Used only if Claude Code can't report its model list. These are family names,
# not versions: each one always points to the newest model of that family.
ALIAS_MODELS = [
    {"value": "default", "displayName": "Default", "description": "Your plan's default model"},
    {"value": "opus", "displayName": "Opus", "description": "Newest Opus model"},
    {"value": "sonnet", "displayName": "Sonnet", "description": "Newest Sonnet model"},
    {"value": "haiku", "displayName": "Haiku", "description": "Newest Haiku model, fastest"},
    {"value": "fable", "displayName": "Fable", "description": "Newest Fable model, for the hardest tasks"},
]


def claude_env():
    """Environment for Claude Code: the home where it is installed and logged in.
    Without ANDROID_ROOT: Bun 1.5 (in Claude Code 2.1.347+) crashes under proot when it
    is set ("panic: malloc: pointer is not the start of an allocated block",
    oven-sh/bun#50912). Nothing in Debian needs it."""
    env = dict(os.environ, HOME=CLAUDE_HOME,
               PATH=os.path.join(CLAUDE_HOME, ".local", "bin") + ":" + os.environ.get("PATH", ""))
    env.pop("ANDROID_ROOT", None)
    return env


def find_models(obj):
    """Find the list of models in Claude Code's initialize response, wherever it is nested."""
    if isinstance(obj, dict):
        m = obj.get("models")
        if isinstance(m, list) and m and all(isinstance(x, dict) and "value" in x for x in m):
            return m
        for v in obj.values():
            found = find_models(v)
            if found:
                return found
    elif isinstance(obj, list):
        for v in obj:
            found = find_models(v)
            if found:
                return found
    return None


def probe_models():
    """Ask Claude Code which models this account can use, the way the official
    Agent SDK does (an initialize control request). None if it doesn't answer."""
    if CLAUDE_HOME is None:
        return None
    os.makedirs(WORKDIR, exist_ok=True)
    try:
        proc = subprocess.Popen(
            [CLAUDE, "-p", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose"],
            cwd=WORKDIR, env=claude_env(), stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, text=True, bufsize=1)
    except OSError:
        return None
    result = [None]

    def reader():
        for line in proc.stdout:
            try:
                obj = json.loads(line)
            except ValueError:
                continue
            if obj.get("type") == "control_response":
                result[0] = find_models(obj)
                return

    t = threading.Thread(target=reader, daemon=True)
    t.start()
    try:
        proc.stdin.write(json.dumps({"type": "control_request", "request_id": "phoneagent-models",
                                     "request": {"subtype": "initialize"}}) + "\n")
        proc.stdin.flush()
    except OSError:
        pass
    t.join(60)
    try:
        proc.stdin.close()
    except OSError:
        pass
    proc.terminate()
    try:
        proc.wait(5)
    except subprocess.TimeoutExpired:
        proc.kill()
    return result[0]
ASK_TIMEOUT = 600      # seconds to wait for Allow/Deny before treating it as Deny
MAX_EVENTS = 4000      # events kept for reconnecting clients
RESULT_LIMIT = 4000    # characters of each tool result sent to the app

SYSTEM_NOTE = (
    "You are running inside a Debian container (proot-distro) in Termux on the "
    "user's own Android phone. The `adb` command is connected to this same phone "
    "over wireless debugging, so `adb shell ...` acts on the phone you are running on. "
    "The user is chatting from a small phone screen: keep replies short and plain, "
    "prefer short lists, and avoid long code blocks unless asked. Every command needs "
    "the user's approval, so say briefly why before running anything that changes the phone."
)


TEMP_NOTE = (
    "This is a temporary chat: the user asked that nothing from it be kept. "
    "Do not save anything from this conversation to memory or to files outside the "
    "attachments folder."
)
SESSION_ID = re.compile(r"^[0-9a-fA-F-]{8,64}$")


def transcript_exists(session_id):
    """Whether Claude Code still has the transcript needed to --resume a session."""
    if not CLAUDE_HOME:
        return False
    projects = os.path.join(CLAUDE_HOME, ".claude", "projects")
    for _root, _dirs, files in os.walk(projects):
        if session_id + ".jsonl" in files:
            return True
    return False


def log(*parts):
    print(*parts, file=sys.stderr, flush=True)


# --------------------------------------------------------------------------
# MCP mode. Claude Code starts this same script with --mcp as a tiny MCP
# server whose single tool, "approve", is its permission prompt.
# --------------------------------------------------------------------------

APPROVE_TOOL = {
    "name": "approve",
    "description": "Ask the phone's owner whether a tool call may run.",
    "inputSchema": {
        "type": "object",
        "properties": {
            "tool_name": {"type": "string"},
            "input": {"type": "object"},
            "tool_use_id": {"type": "string"},
        },
        "required": ["tool_name", "input"],
    },
}


def run_mcp(port, token):
    def reply(msg_id, result=None, error=None):
        msg = {"jsonrpc": "2.0", "id": msg_id}
        if error is not None:
            msg["error"] = error
        else:
            msg["result"] = result
        sys.stdout.write(json.dumps(msg) + "\n")
        sys.stdout.flush()

    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except ValueError:
            continue
        msg_id = msg.get("id")
        if msg_id is None:  # notifications need no answer
            continue
        method = msg.get("method")
        params = msg.get("params") or {}
        if method == "initialize":
            reply(msg_id, {
                "protocolVersion": params.get("protocolVersion", "2025-06-18"),
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "bridge", "version": str(VERSION)},
            })
        elif method == "tools/list":
            reply(msg_id, {"tools": [APPROVE_TOOL]})
        elif method == "tools/call" and params.get("name") == "approve":
            answer = ask_bridge(port, token, params.get("arguments") or {})
            reply(msg_id, {"content": [{"type": "text", "text": json.dumps(answer)}]})
        elif method == "ping":
            reply(msg_id, {})
        else:
            reply(msg_id, error={"code": -32601, "message": "method not found"})


def ask_bridge(port, token, args):
    req = urllib.request.Request(
        f"http://127.0.0.1:{port}/internal/ask",
        data=json.dumps(args).encode(),
        method="POST",
        headers={"Content-Type": "application/json", "X-Token": token},
    )
    try:
        with urllib.request.urlopen(req, timeout=ASK_TIMEOUT + 30) as r:
            return json.loads(r.read())
    except Exception as e:  # bridge gone, timed out...: never allow by accident
        return {"behavior": "deny", "message": f"Approval failed: {e}"}


# --------------------------------------------------------------------------
# ADB helpers
# --------------------------------------------------------------------------

def adb(*args, timeout=20):
    """Runs the adb program. Slow here (~1 s: it starts under proot), so only for
    starting and stopping the server; everything else uses adb_host()."""
    try:
        r = subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout)
        return (r.stdout + r.stderr).strip()
    except Exception as e:
        return f"error: {e}"


ADB_SERVER = ("127.0.0.1", 5037)


def _recv_exact(s, n):
    data = b""
    while len(data) < n:
        chunk = s.recv(n - len(data))
        if not chunk:
            raise OSError("ADB server closed the connection")
        data += chunk
    return data


def adb_host(service, timeout=10):
    """Asks the ADB server directly, over its socket, with the same protocol the adb
    program uses ("host:devices", "host:connect:...", "host:pair:..."). Takes
    milliseconds instead of a second. Starts the server if it isn't running."""
    for attempt in range(2):
        try:
            with socket.create_connection(ADB_SERVER, timeout=timeout) as s:
                s.settimeout(timeout)
                s.sendall(b"%04x%s" % (len(service), service.encode()))
                status = _recv_exact(s, 4)
                head = _recv_exact(s, 4)
                while head in (b"OKAY", b"FAIL"):  # "host:pair" first accepts, then reports the result
                    status, head = head, _recv_exact(s, 4)
                length = int(head, 16)
                text = _recv_exact(s, length).decode(errors="replace").strip()
                return text if status == b"OKAY" else f"error: {text}"
        except ConnectionRefusedError:
            if attempt == 0:
                adb("start-server", timeout=30)
                continue
            return "error: the ADB server isn't running"
        except (OSError, ValueError) as e:
            return f"error: {e}"
    return "error: the ADB server isn't running"


def adb_states():
    """Every entry in ADB's list, as {serial: state} ("device", "offline", ...)."""
    out = adb_host("host:devices")
    if out.startswith("error:"):
        return {}
    return dict(l.split("\t", 1) for l in out.splitlines() if "\t" in l)


def adb_devices():
    return [serial for serial, state in adb_states().items() if state == "device"]


PORT_FILE = os.path.join(TERMUX_HOME, ".phoneagent-adb-port")


def sync_adb_keys():
    """The phone trusts the ADB key that was paired from PhoneAgent (kept in Termux's
    home). Copy it into every home ADB might run from here, so a freshly started
    ADB server is recognized too."""
    src = os.path.join(TERMUX_HOME, ".android")
    if not os.path.exists(os.path.join(src, "adbkey")):
        return
    for home in {os.path.expanduser("~"), CLAUDE_HOME or "/root"}:
        dst = os.path.join(home, ".android")
        if os.path.realpath(dst) == os.path.realpath(src):
            continue
        os.makedirs(dst, exist_ok=True)
        for name in ("adbkey", "adbkey.pub"):
            if os.path.exists(os.path.join(src, name)):
                target = os.path.join(dst, name)
                shutil.copyfile(os.path.join(src, name), target)
                os.chmod(target, 0o600)


SHELL_UID = "2000"  # Android's "shell" user, which adbd (and so Wireless debugging) runs as


def adbd_ports():
    """Wireless debugging's port, read from the kernel's table of listening TCP
    sockets: it's the one owned by the shell user (adbd). Instant and exact.
    None if this Android doesn't let apps read the table."""
    ports, readable = [], False
    for path in ("/proc/net/tcp6", "/proc/net/tcp"):
        try:
            with open(path) as f:
                lines = f.read().splitlines()[1:]
            readable = True
        except OSError:
            continue
        for line in lines:
            parts = line.split()
            # parts[1] = local address:port (hex), parts[3] = state (0A = listening), parts[7] = uid
            if len(parts) > 7 and parts[3] == "0A" and parts[7] == SHELL_UID:
                try:
                    port = int(parts[1].rsplit(":", 1)[1], 16)
                except ValueError:
                    continue
                if port != 5037:
                    ports.append(port)
    return list(dict.fromkeys(ports)) if readable else None


def port_candidates(known, hint=None):
    """Ports that may be Wireless debugging's, most reliable first. `hint` is the
    port the app found through network discovery (mDNS), `known` adbd_ports()."""
    ports = [str(hint)] if hint else []
    ports += [str(p) for p in known or []]
    try:  # the last port that worked
        with open(PORT_FILE) as f:
            p = f.read().strip()
        if p.isdigit():
            ports.append(p)
    except OSError:
        pass
    return list(dict.fromkeys(ports))


def drop_stale():
    """Disconnect local entries that aren't a working connection. Without this,
    a port that was tried stays listed as "offline", and plain `adb shell` then
    fails with "more than one device"."""
    for serial, state in adb_states().items():
        if state != "device" and serial.startswith(("localhost:", "127.0.0.1:")):
            adb_host(f"host:disconnect:{serial}")


def try_connect(port):
    serial = f"localhost:{port}"
    message = adb_host(f"host:connect:{serial}", timeout=8)
    state = adb_states().get(serial)
    for _ in range(10):  # may still be finishing the handshake
        if state in (None, "device"):
            break
        time.sleep(0.2)
        state = adb_states().get(serial)
    if state == "device":
        try:
            with open(PORT_FILE, "w") as f:
                f.write(str(port))
        except OSError:
            pass
    elif state is not None:  # not working: don't leave it listed
        adb_host(f"host:disconnect:{serial}")
    return adb_devices(), message


NEEDS_PAIRING = ("Wireless debugging doesn't know PhoneAgent yet (this happens the first time, and "
                 "after reinstalling Termux). Pair it once: tap Pair.")
NOT_FOUND = ("Couldn't find Wireless debugging. Turn it on in Developer options (on Wi-Fi); "
             "PhoneAgent connects as soon as it appears.")


def refused(message):
    """adb's answer when Wireless debugging turned our key down: the TCP connection
    worked but the TLS handshake didn't, because this key was never paired."""
    return "failed to connect" in message or "failed to authenticate" in message


def adb_connect(port=None, hint=None):
    """Connect ADB to this phone: to the given port, or to the likely ports (the
    app's mDNS hint, the socket table, the last port that worked). No searching
    beyond that: the app watches for Wireless debugging and calls again with a hint.
    "pair": True in the result means the port is right but this ADB key isn't paired."""
    if port:
        devices, message = try_connect(int(port))
        if devices:
            return {"devices": devices, "message": "Connected."}
        return {"devices": [], "message": NEEDS_PAIRING if refused(message) else message,
                "pair": refused(message)}
    devices = adb_devices()
    if devices:
        return {"devices": devices, "message": "Already connected."}
    known = adbd_ports()
    for p in port_candidates(known, hint):
        devices, message = try_connect(p)
        if devices:
            return {"devices": devices, "message": f"Connected on port {p}."}
        if refused(message) and (int(p) in (known or []) or str(p) == str(hint)):
            # It is Wireless debugging, it just doesn't trust us.
            return {"devices": [], "message": NEEDS_PAIRING, "pair": True}
    return {"devices": [], "message": NOT_FOUND}


def save_adb_key():
    """Keep the key that was just paired in Termux's home too, so sync_adb_keys()
    hands the same (trusted) key to every later ADB server."""
    src = os.path.join(os.path.expanduser("~"), ".android")
    dst = os.path.join(TERMUX_HOME, ".android")
    if os.path.realpath(src) == os.path.realpath(dst):
        return
    os.makedirs(dst, exist_ok=True)
    for name in ("adbkey", "adbkey.pub"):
        if os.path.exists(os.path.join(src, name)):
            shutil.copyfile(os.path.join(src, name), os.path.join(dst, name))
            os.chmod(os.path.join(dst, name), 0o600)


def adb_pair(port, code, connect_port=None):
    """Pair this ADB key with Wireless debugging ("Pair device with pairing code"),
    then connect."""
    if not str(port).isdigit() or not str(code).strip():
        return {"ok": False, "devices": adb_devices(), "message": "Need the pairing port and code."}
    out = adb_host(f"host:pair:{str(code).strip()}:127.0.0.1:{int(port)}", timeout=30)
    if "Successfully paired" not in out:
        last = out.splitlines()[-1].removeprefix("error: ") if out else "no answer from adb"
        return {"ok": False, "devices": adb_devices(),
                "message": f"Pairing didn't work ({last}). Check the code and try again; "
                           "the code screen must still be open."}
    try:
        save_adb_key()
    except OSError as e:
        log("save_adb_key:", e)
    result = {"devices": []}
    for _ in range(10):  # Wireless debugging may need a moment to accept the new key
        result = adb_connect(hint=connect_port)
        if result["devices"]:
            break
        time.sleep(0.5)
    drop_stale()
    return {"ok": True, "devices": result["devices"],
            "message": "Paired and connected." if result["devices"]
            else "Paired. " + result.get("message", "")}


ADB_READY = threading.Event()


def adb_startup(bridge):
    try:
        sync_adb_keys()
        adb("kill-server")  # drop any ADB server started earlier with another key
        adb("start-server", timeout=30)
        log("adb:", adb_connect())
        drop_stale()
    finally:
        ADB_READY.set()
    adb_watch(bridge)


def adb_watch(bridge):
    """Keeps ADB connected: Wireless debugging gets a new port whenever it's turned
    on again or Wi-Fi reconnects. Checks every 15 s (cheaply, through the socket
    table where Android allows it; the app's mDNS watch covers the rest) and tells
    the app whenever the connection changes."""
    last = None
    while True:
        devices = adb_devices()
        pair = False
        if not devices and adbd_ports():
            result = adb_connect()
            drop_stale()
            devices, pair = result["devices"], bool(result.get("pair"))
        if (devices, pair) != last:
            if last is not None or devices:  # the app asks for the first state itself
                bridge.emit({"type": "adb", "devices": devices, "pair": pair,
                             "message": "Connected." if devices else NEEDS_PAIRING if pair
                             else "Wireless debugging isn't connected."})
            last = (devices, pair)
        time.sleep(15)


def result_text(content):
    if isinstance(content, str):
        text = content
    elif isinstance(content, list):
        text = "\n".join(b.get("text", "") for b in content
                         if isinstance(b, dict) and b.get("type") == "text")
    elif content is None:
        text = ""
    else:
        text = json.dumps(content)
    if len(text) > RESULT_LIMIT:
        text = text[:RESULT_LIMIT] + "\n... (truncated)"
    return text


# --------------------------------------------------------------------------
# The bridge
# --------------------------------------------------------------------------

class Bridge:
    def __init__(self, token, mcp_config):
        self.token = token
        self.mcp_config = mcp_config
        self.server = None
        # Event log, numbered so clients can resume after a disconnect.
        self.cond = threading.Condition()
        self.events = []
        self.seq = 0
        # Claude Code process state.
        self.lock = threading.RLock()
        self.proc = None
        self.session_id = None
        self.busy = False
        self.saw_delta = False
        self.pending = {}  # permission id -> [threading.Event, answer, original input]
        # Model choice (None = the plan's default) and the cached list of models.
        self.model = None
        self.temporary = False  # whether the running Claude Code serves a temporary chat
        self.models_lock = threading.Lock()
        self.model_list = None

    # ---------------- event log

    def emit(self, ev):
        with self.cond:
            self.seq += 1
            ev["seq"] = self.seq
            self.events.append(ev)
            if len(self.events) > MAX_EVENTS:
                del self.events[:len(self.events) - MAX_EVENTS]
            self.cond.notify_all()

    def wait_events(self, after, timeout):
        with self.cond:
            if self.seq <= after:
                self.cond.wait(timeout)
            return [e for e in self.events if e["seq"] > after]

    # ---------------- Claude Code process

    def start_proc(self):
        cmd = [CLAUDE, "-p",
               "--input-format", "stream-json",
               "--output-format", "stream-json", "--verbose",
               "--include-partial-messages",
               "--permission-mode", "default",
               "--mcp-config", self.mcp_config,
               "--permission-prompt-tool", "mcp__bridge__approve",
               "--append-system-prompt", SYSTEM_NOTE + ("\n\n" + TEMP_NOTE if self.temporary else "")]
        if self.session_id:
            cmd += ["--resume", self.session_id]
        if self.model:
            cmd += ["--model", self.model]
        if CLAUDE_HOME is None:
            raise OSError("Claude Code isn't installed in Debian "
                          f"(looked in ~/.local/bin, /root/.local/bin and {TERMUX_HOME}/.local/bin)")
        os.makedirs(WORKDIR, exist_ok=True)
        proc = subprocess.Popen(cmd, cwd=WORKDIR, env=claude_env(), stdin=subprocess.PIPE,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                text=True, bufsize=1)
        self.proc = proc
        threading.Thread(target=self.pump, args=(proc,), daemon=True).start()

    def pump(self, proc):
        err = []

        def read_err():
            for line in proc.stderr:
                err.append(line.rstrip())
                del err[:-20]

        t = threading.Thread(target=read_err, daemon=True)
        t.start()
        for line in proc.stdout:
            line = line.strip()
            if not line:
                continue
            try:
                obj = json.loads(line)
            except ValueError:
                self.emit({"type": "note", "text": line})
                continue
            try:
                self.translate(obj)
            except Exception as e:  # one odd event must not kill the stream
                log("translate error:", e)
        code = proc.wait()
        t.join(timeout=2)
        with self.lock:
            current = self.proc is proc
            was_busy = self.busy and current
            if current:
                self.proc = None
                self.busy = False
        if current:  # not stopped on purpose
            self.deny_all("Claude Code stopped.")
            self.emit({"type": "exited", "exit_code": code,
                       "was_busy": was_busy, "stderr": err[-15:]})

    def translate(self, obj):
        """Turn Claude Code's stream-json into the app's small event vocabulary."""
        kind = obj.get("type")
        if kind == "system" and obj.get("subtype") == "init":
            if obj.get("session_id"):
                self.session_id = obj["session_id"]
                self.emit({"type": "session", "session_id": self.session_id,
                           "model": obj.get("model")})
        elif kind == "stream_event":
            ev = obj.get("event") or {}
            delta = ev.get("delta") or {}
            if ev.get("type") == "content_block_delta" and delta.get("type") == "text_delta":
                self.saw_delta = True
                self.emit({"type": "delta", "text": delta.get("text", "")})
        elif kind == "assistant":
            for b in (obj.get("message") or {}).get("content") or []:
                if b.get("type") == "text" and b.get("text") and not self.saw_delta:
                    self.emit({"type": "delta", "text": b["text"]})
                elif b.get("type") == "tool_use":
                    self.emit({"type": "tool", "id": b.get("id"), "name": b.get("name"),
                               "input": b.get("input") or {}})
            self.saw_delta = False
        elif kind == "user":
            content = (obj.get("message") or {}).get("content")
            if isinstance(content, list):
                for b in content:
                    if isinstance(b, dict) and b.get("type") == "tool_result":
                        self.emit({"type": "tool_result", "id": b.get("tool_use_id"),
                                   "text": result_text(b.get("content")),
                                   "is_error": bool(b.get("is_error"))})
            self.saw_delta = False
        elif kind == "result":
            if obj.get("session_id"):
                self.session_id = obj["session_id"]
            with self.lock:
                self.busy = False
            is_error = bool(obj.get("is_error"))
            self.emit({"type": "turn_done", "is_error": is_error,
                       "text": obj.get("result") if is_error else None})

    def stop_proc(self, why):
        with self.lock:
            proc, self.proc, self.busy = self.proc, None, False
        self.deny_all(why)
        if proc and proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(5)
            except subprocess.TimeoutExpired:
                proc.kill()

    def deny_all(self, why):
        for item in list(self.pending.values()):
            if item[1] is None:
                item[1] = {"behavior": "deny", "message": why}
            item[0].set()

    # ---------------- actions

    def save_attachment(self, conv, name, length, stream):
        """Stores one uploaded file in the conversation's attachment folder."""
        if not CONV_ID.match(conv or ""):
            return 400, {"error": "bad conversation id"}
        if length <= 0 or length > MAX_ATTACHMENT:
            return 413, {"error": "Files must be between 1 byte and 100 MB."}
        safe = os.path.basename((name or "").replace("\\", "/")).strip() or "file"
        safe = re.sub(r"[\x00-\x1f]", "_", safe)[:120]
        folder = os.path.join(ATTACH_DIR, conv)
        os.makedirs(folder, exist_ok=True)
        base, ext = os.path.splitext(safe)
        path, i = os.path.join(folder, safe), 1
        while os.path.exists(path):
            path = os.path.join(folder, f"{base} ({i}){ext}")
            i += 1
        remaining = length
        with open(path, "wb") as f:
            while remaining > 0:
                chunk = stream.read(min(256 * 1024, remaining))
                if not chunk:
                    break
                f.write(chunk)
                remaining -= len(chunk)
        if remaining:
            os.remove(path)
            return 400, {"error": "Upload was cut off."}
        return 200, {"path": path, "name": os.path.basename(path), "size": length}

    def delete_attachments(self, conv):
        if not CONV_ID.match(conv or ""):
            return 400, {"error": "bad conversation id"}
        shutil.rmtree(os.path.join(ATTACH_DIR, conv), ignore_errors=True)
        return 200, {"ok": True}

    def forget(self, conv, session_id):
        """Deletes everything kept for a chat (a closed temporary chat or one the
        user deleted): its attachments and Claude Code's own transcript of the session."""
        removed = []
        if CONV_ID.match(conv or ""):
            folder = os.path.join(ATTACH_DIR, conv)
            if os.path.isdir(folder):
                shutil.rmtree(folder, ignore_errors=True)
                removed.append(folder)
        if session_id and SESSION_ID.match(session_id) and CLAUDE_HOME:
            with self.lock:
                if self.session_id == session_id:
                    self.stop_proc("Chat closed.")
                    self.session_id = None
            projects = os.path.join(CLAUDE_HOME, ".claude", "projects")
            for root, dirs, files in os.walk(projects):
                for name in files:
                    if name.startswith(session_id):
                        os.remove(os.path.join(root, name))
                        removed.append(name)
                for name in list(dirs):
                    if name == session_id:
                        shutil.rmtree(os.path.join(root, name), ignore_errors=True)
                        dirs.remove(name)
                        removed.append(name)
        return 200, {"ok": True, "removed": len(removed)}

    def send(self, text, session_id, attachments=None, temporary=False):
        attachments = [a for a in (attachments or []) if isinstance(a, dict) and a.get("path")]
        prompt = text
        if attachments:
            listing = "\n".join(f"- {a['path']}" for a in attachments)
            prompt = (text or "Please look at the attached file(s).") + \
                "\n\nAttached files (use the Read tool to look at them):\n" + listing
        with self.lock:
            if self.busy:
                return 409, {"error": "Claude is still working on the last message."}
            if session_id != self.session_id or bool(temporary) != self.temporary:
                # The app switched conversations (or started a new one): end the
                # idle Claude Code process and resume the requested session instead.
                self.stop_proc("Switching conversation.")
                self.session_id = session_id
                self.temporary = bool(temporary)
            lost = False
            if self.proc is None or self.proc.poll() is not None:
                if self.session_id and not transcript_exists(self.session_id):
                    # Claude Code's record of this chat is gone (for example after
                    # Remove setup): carry on as a fresh conversation.
                    self.session_id = None
                    lost = True
                try:
                    self.start_proc()
                except OSError as e:
                    return 500, {"error": f"Could not start Claude Code: {e}"}
            self.busy = True
            proc = self.proc
        self.emit({"type": "user", "text": text,
                   # uri/thumb/mime are the app's own references, echoed back for its display.
                   "attachments": [{k: a.get(k) for k in ("name", "size", "uri", "thumb", "mime")}
                                   for a in attachments]})
        if lost:
            self.emit({"type": "note", "text": "Claude Code no longer has the earlier part of "
                       "this chat, so it starts fresh from here."})
        msg = {"type": "user",
               "message": {"role": "user", "content": [{"type": "text", "text": prompt}]}}
        try:
            proc.stdin.write(json.dumps(msg) + "\n")
            proc.stdin.flush()
        except OSError as e:
            with self.lock:
                self.busy = False
            return 500, {"error": f"Claude Code is not accepting input: {e}"}
        return 200, {"ok": True}

    def cancel(self):
        self.stop_proc("Stopped by the user.")
        self.emit({"type": "cancelled"})

    def new_conversation(self):
        self.stop_proc("Conversation reset.")
        self.session_id = None
        self.emit({"type": "reset"})

    def ask(self, data):
        if self.proc is None:
            return {"behavior": "deny", "message": "No active session."}
        req_id = uuid.uuid4().hex[:12]
        item = [threading.Event(), None, data.get("input") or {}]
        self.pending[req_id] = item
        self.emit({"type": "permission", "id": req_id,
                   "tool_name": data.get("tool_name"),
                   "input": data.get("input") or {},
                   "tool_use_id": data.get("tool_use_id")})
        item[0].wait(ASK_TIMEOUT)
        self.pending.pop(req_id, None)
        answer = item[1] or {"behavior": "deny", "message": "No answer from the user in time."}
        self.emit({"type": "permission_done", "id": req_id,
                   "allow": answer.get("behavior") == "allow"})
        return answer

    def answer(self, data):
        item = self.pending.get(str(data.get("id")))
        if not item:
            return 404, {"error": "No such request (it may have timed out)."}
        if data.get("allow"):
            item[1] = {"behavior": "allow", "updatedInput": item[2]}
        else:
            item[1] = {"behavior": "deny",
                       "message": data.get("message") or "The user denied this action."}
        item[0].set()
        return 200, {"ok": True}

    def models(self, refresh=False):
        """The models to offer: Claude Code's own list (cached for a day) or the family names."""
        with self.models_lock:
            if self.model_list is None and not refresh:
                try:
                    with open(MODELS_CACHE) as f:
                        cached = json.load(f)
                    if time.time() - cached.get("time", 0) < MODELS_MAX_AGE and cached.get("models"):
                        self.model_list = {"models": cached["models"], "source": "claude-code"}
                except (OSError, ValueError):
                    pass
            if self.model_list is None or refresh:
                found = probe_models()
                if found:
                    self.model_list = {"models": found, "source": "claude-code"}
                    try:
                        with open(MODELS_CACHE, "w") as f:
                            json.dump({"time": time.time(), "models": found}, f)
                    except OSError:
                        pass
                else:
                    self.model_list = {"models": ALIAS_MODELS, "source": "aliases"}
            return dict(self.model_list, current=self.model)

    def set_model(self, model):
        model = (model or "").strip() or None
        if model == "default":
            model = None
        with self.lock:
            if self.busy:
                return 409, {"error": "Wait for Claude to finish before switching models."}
            if model != self.model:
                self.model = model
                # The next message restarts Claude Code with the new model and
                # resumes the same conversation.
                self.stop_proc("Switching model.")
        return 200, {"ok": True, "model": model}

    def health(self):
        return {"ok": True, "version": VERSION, "claude_home": CLAUDE_HOME, "busy": self.busy,
                "running": self.proc is not None, "session_id": self.session_id,
                "seq": self.seq, "adb_devices": adb_devices()}

    def shutdown(self):
        self.stop_proc("Bridge shutting down.")
        if self.server:
            self.server.shutdown()


def make_handler(bridge):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, fmt, *args):
            pass  # keep Termux quiet

        def authed(self):
            if secrets.compare_digest(self.headers.get("X-Token", ""), bridge.token):
                return True
            self.send_json(401, {"error": "bad token"})
            return False

        def read_body(self):
            n = int(self.headers.get("Content-Length") or 0)
            return json.loads(self.rfile.read(n)) if n else {}

        def send_json(self, code, obj):
            data = json.dumps(obj).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            if not self.authed():
                return
            url = urlparse(self.path)
            if url.path == "/health":
                self.send_json(200, bridge.health())
            elif url.path == "/models":
                refresh = (parse_qs(url.query).get("refresh") or ["0"])[0] == "1"
                self.send_json(200, bridge.models(refresh))
            elif url.path == "/events":
                after = int((parse_qs(url.query).get("after") or ["0"])[0])
                self.stream_events(after)
            else:
                self.send_json(404, {"error": "not found"})

        def stream_events(self, after):
            if after > bridge.seq:  # the bridge restarted since the client last listened
                after = 0
            self.send_response(200)
            self.send_header("Content-Type", "application/x-ndjson")
            self.send_header("Cache-Control", "no-cache")
            self.end_headers()
            try:
                while True:
                    batch = bridge.wait_events(after, 15)
                    if batch:
                        for ev in batch:
                            self.wfile.write((json.dumps(ev) + "\n").encode())
                        after = batch[-1]["seq"]
                    else:
                        self.wfile.write(b'{"type": "ping"}\n')
                    self.wfile.flush()
            except OSError:
                pass  # client went away; it reconnects with ?after=

        def do_POST(self):
            if not self.authed():
                return
            url = urlparse(self.path)
            if url.path == "/upload":  # raw file body, not JSON
                q = parse_qs(url.query)
                length = int(self.headers.get("Content-Length") or 0)
                return self.send_json(*bridge.save_attachment(
                    (q.get("conversation") or [""])[0], (q.get("name") or [""])[0], length, self.rfile))
            try:
                data = self.read_body()
            except ValueError:
                return self.send_json(400, {"error": "bad json"})
            path = urlparse(self.path).path
            if path == "/send":
                text = (data.get("text") or "").strip()
                attachments = data.get("attachments") or []
                if not text and not attachments:
                    return self.send_json(400, {"error": "empty message"})
                self.send_json(*bridge.send(text, data.get("session_id"), attachments,
                                            bool(data.get("temporary"))))
            elif path == "/forget":
                self.send_json(*bridge.forget(data.get("conversation"), data.get("session_id")))
            elif path == "/attachments/delete":
                self.send_json(*bridge.delete_attachments(data.get("conversation")))
            elif path == "/permission":
                self.send_json(*bridge.answer(data))
            elif path == "/cancel":
                bridge.cancel()
                self.send_json(200, {"ok": True})
            elif path == "/new":
                bridge.new_conversation()
                self.send_json(200, {"ok": True})
            elif path == "/model":
                self.send_json(*bridge.set_model(data.get("model")))
            elif path == "/adb":
                ADB_READY.wait(60)  # let the startup connection attempt finish first
                result = adb_connect(data.get("port"), data.get("hint"))
                drop_stale()
                self.send_json(200, result)
            elif path == "/adb/pair":
                ADB_READY.wait(60)
                self.send_json(200, adb_pair(data.get("port"), data.get("code"), data.get("connect_port")))
            elif path == "/shutdown":
                self.send_json(200, {"ok": True})
                threading.Thread(target=bridge.shutdown, daemon=True).start()
            elif path == "/internal/ask":
                self.send_json(200, bridge.ask(data))
            else:
                self.send_json(404, {"error": "not found"})

    return Handler


def main():
    ap = argparse.ArgumentParser(description="PhoneAgent bridge")
    ap.add_argument("--port", type=int, default=8765)
    ap.add_argument("--token")
    ap.add_argument("--mcp", action="store_true", help=argparse.SUPPRESS)
    a = ap.parse_args()

    if a.mcp:
        return run_mcp(a.port, a.token or "")

    token = a.token or secrets.token_hex(8)
    cfg = {"mcpServers": {"bridge": {
        "command": sys.executable,
        "args": [os.path.abspath(__file__), "--mcp", "--port", str(a.port), "--token", token],
    }}}
    fd, cfg_path = tempfile.mkstemp(prefix="bridge-mcp-", suffix=".json")
    with os.fdopen(fd, "w") as f:
        json.dump(cfg, f)
    os.chmod(cfg_path, 0o600)

    bridge = Bridge(token, cfg_path)
    server = ThreadingHTTPServer(("127.0.0.1", a.port), make_handler(bridge))
    server.daemon_threads = True
    bridge.server = server
    threading.Thread(target=adb_startup, args=(bridge,), daemon=True).start()

    print(f"PhoneAgent bridge v{VERSION} running on 127.0.0.1:{a.port}")
    if not a.token:
        print(f"Token: {token}")
    print("Press Ctrl+C to stop.", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        bridge.stop_proc("Bridge stopped.")
        os.remove(cfg_path)


if __name__ == "__main__":
    main()
