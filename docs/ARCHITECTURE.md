# Architecture

PhoneAgent runs [Claude Code](https://docs.anthropic.com/en/docs/claude-code) **on an Android
phone** and points it at the phone itself. You chat with it in a native app. It investigates
with ADB, and every command it wants to run waits for your approval.

## Overview

```
┌──────────────────────────────┐
│  PhoneAgent app (Kotlin)     │  chat UI, approvals, chat history
└──────────────┬───────────────┘
               │  HTTP, 127.0.0.1:8765, token auth
┌──────────────▼───────────────┐
│  Termux → Debian (proot)     │
│   bridge.py  (Python stdlib) │  HTTP API, event log, approval gate
│        │ stdin/stdout, stream-json
│   Claude Code (claude -p)    │  the agent
└──────────────┬───────────────┘
               │  adb (wireless debugging, connected to localhost)
┌──────────────▼───────────────┐
│  Android                     │  dumpsys, pm, logcat, storage…
└──────────────────────────────┘
```

| Component | Location | Role |
|---|---|---|
| App | `app/src/main/java/io/github/justvivek/phoneagent/` | Jetpack Compose UI, state, persistence |
| Bridge | `app/src/main/assets/bridge.py` | Runs and translates Claude Code; MCP approval server; ADB setup |
| Runtime | Termux + Debian via `proot-distro` | A standard Linux userland for Claude Code |

## Design decisions

**Why Debian inside Termux.** Claude Code expects a standard Linux system, which Termux's
Android-based environment isn't. `proot-distro` gives a full Debian userland without root.

**Why a separate bridge process.** An Android app can't host a terminal program directly.
The bridge owns the Claude Code process and gives the app a small HTTP API. It uses only the
Python standard library, so there is nothing to install beyond Python.

**The bridge ships inside the APK.** On Start, the app writes `bridge.py` into Termux and
launches it with Termux's `RUN_COMMAND` intent. The app compares its bundled `VERSION` with
the running bridge's `/health` and restarts an outdated bridge, so app updates also update
the bridge.

**Streaming over a numbered event log.** Claude Code runs with
`--input-format stream-json --output-format stream-json --include-partial-messages`. The
bridge translates its output into small events (`delta`, `tool`, `tool_result`,
`turn_done`, `permission`, …), numbers each one (`seq`), and keeps a bounded buffer. The app
reads `GET /events?after=N` as a long-lived NDJSON stream with keep-alive pings. After any
disconnect it resumes from the last `seq` it saw, so events are neither lost nor duplicated.

**Approvals through Claude Code's permission hook.** Claude Code is started with
`--permission-prompt-tool mcp__bridge__approve`. That tool is served by `bridge.py` itself,
running in a second mode as an **MCP** stdio server. When Claude wants to run a tool:

```
Claude Code → approve (MCP) → POST /internal/ask → "permission" event → app shows Allow/Deny
           ← allow / deny ←────────────────────── POST /permission ←───────── user taps
```

Every failure path (timeout, bridge unreachable, malformed reply) resolves to **deny**.

**Surviving aggressive battery management.** Some Android skins freeze background processes.
The launch command holds `termux-wake-lock` for the bridge's lifetime and releases it on exit.

**Starting Claude Code under proot.** The bridge starts Claude Code without `ANDROID_ROOT`.
With it set, Bun 1.5 (bundled from Claude Code 2.1.347) crashes under proot with
"panic: malloc: pointer is not the start of an allocated block"
([oven-sh/bun#50912](https://github.com/oven-sh/bun/issues/50912)). Nothing inside Debian needs it.

**Self-connecting ADB.** The bridge connects ADB to the phone's own wireless-debugging port,
which changes over time. The app finds it the way Shizuku does: Android announces Wireless
debugging over mDNS (`_adb-tls-connect._tcp`), and the app watches for it (only this phone's
address) and passes the port to the bridge as a hint, within about a second and again whenever
the port changes. The bridge also tries the listening port owned by the shell user (uid 2000)
in `/proc/net/tcp6`, where Android lets apps read it, and the last port that worked. It never
scans ports. The bridge talks to the ADB server directly over its socket (`host:devices`,
`host:connect:...`, `host:pair:...`), the protocol the `adb` program itself uses, because
running `adb` under proot costs about a second per call. Entries that aren't a working
connection are disconnected, so ADB's device list only ever shows the phone. A watcher
re-checks every 15 seconds and sends the app an `adb` event when the connection changes.

**Pairing.** Wireless debugging only accepts ADB keys that were paired with it. If adbd's
port is known and the TLS handshake is refused, the bridge reports `"pair": true` instead of
searching further. Pairing runs from the app: it finds the "Pair device with pairing code"
screen through mDNS (`_adb-tls-pairing._tcp`, only this phone's address) and posts a
notification with a reply box, so the code can be typed while Settings stays open. The code
goes to the bridge's `/adb/pair`, which runs `adb pair`, copies the now-trusted key into
Termux's home (so every later ADB server reuses it), and connects. A code box in the app is
the fallback (split screen).

**Conversations and models.** Each chat maps to a Claude Code session and continues with
`--resume`, so switching chats or models keeps context. If Claude Code's transcript of a
session is gone (for example after Remove setup), the bridge starts a fresh session and adds a
note to the chat instead of failing. The available models are read from
Claude Code itself (an `initialize` control request) and cached for 24 hours, rather than
being hard-coded.

## HTTP API (bridge)

All requests require the `X-Token` header. The server binds to `127.0.0.1` only.

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | Status, bridge version, ADB state |
| GET | `/events?after=N` | Event stream from `seq` N |
| GET | `/models` | Models available to the signed-in account (`?refresh=1` to re-read) |
| POST | `/send` | Send a message (session id, attachments, temporary flag) |
| POST | `/upload` | Upload an attachment (raw body) |
| POST | `/permission` | Answer an approval request |
| POST | `/cancel` | Stop the current reply |
| POST | `/new` | Start a new conversation |
| POST | `/model` | Switch model |
| POST | `/forget` | Delete a chat's attachments and transcript (deleted or temporary chats) |
| POST | `/attachments/delete` | Delete a chat's attachments |
| POST | `/adb` | Retry the ADB connection |
| POST | `/shutdown` | Stop the bridge |
| POST | `/internal/ask` | Used by the MCP approval tool |

## Data and privacy

- **Chats** are stored as JSON files in the app's private storage.
- **Attachments** are copied into Claude Code's working folder in Termux, per conversation.
- **Temporary chats** are never written to history. On leaving them, the app deletes their
  attachments and Claude Code's transcript files. Deletions that can't run immediately (the
  bridge is stopped) are queued and retried.
- **Deleting a chat** also deletes its attachments and Claude Code's transcript in Debian.
- **Remove setup** (Settings → Open setup) can delete all chats, sign Claude Code out, remove
  Debian, and turn off Termux's app access. Termux's packages and the ADB pairing key stay.
- **Voice input** uses Android's speech recognizer, only while the mic button is active.

## Security model

- The bridge is reachable only from the phone itself (`127.0.0.1`).
- Each Start generates a new random token, and every request must present it.
- Claude Code runs in `default` permission mode: anything that needs approval goes to you,
  and the gate fails closed.
- ADB gives shell-level access, the same access a developer has over USB. The approval step
  is what keeps it under your control.

## Requirements

- Android 11+ (wireless debugging)
- [Termux](https://f-droid.org/packages/com.termux/) from F-Droid, with
  `allow-external-apps = true`
- Debian via `proot-distro`, with Python 3 and Claude Code installed and signed in
- Wireless debugging paired once (from the app)
