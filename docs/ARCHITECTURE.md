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

**Self-connecting ADB.** The bridge connects ADB to the phone's own wireless-debugging port.
The port changes over time, so it tries `getprop service.adb.tls.port`, then mDNS, then the
last known port, then a scan of local ports. Ports that turn out not to be ADB are
disconnected immediately, so ADB's device list only ever shows the phone. It reuses the ADB
key that was paired in Termux.

**Conversations and models.** Each chat maps to a Claude Code session and continues with
`--resume`, so switching chats or models keeps context. The available models are read from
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
| POST | `/forget` | Delete a temporary chat's attachments and transcript |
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
- Wireless debugging paired once from Termux
