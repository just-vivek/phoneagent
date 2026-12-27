# PhoneAgent

[![Build](https://github.com/just-vivek/phoneagent/actions/workflows/build.yml/badge.svg)](https://github.com/just-vivek/phoneagent/actions/workflows/build.yml)
[![Latest release](https://img.shields.io/github/v/release/just-vivek/phoneagent)](https://github.com/just-vivek/phoneagent/releases/latest)
[![License](https://img.shields.io/github/license/just-vivek/phoneagent)](LICENSE)

**Ask your Android phone what's wrong with it. Get a real answer, and a fix you approve.**

PhoneAgent runs [Claude Code](https://docs.anthropic.com/en/docs/claude-code) on your phone
and points it at the phone itself. Ask in plain words ("Why is my battery draining?"), and
Claude investigates the way a developer would, with ADB: battery stats, storage, running
apps, logs. Then it can fix what it found. Every command waits for your **Allow** before it runs.

No PC, no root, no cloud server of our own. Everything runs on the phone.

<p align="center">
  <img src="docs/images/demo.gif" width="300" alt="Asking PhoneAgent whether the phone is overheating: Claude asks to run a command, the user taps Allow, and the answer appears">
</p>

---

## What you can ask

| Ask | What Claude looks at |
|---|---|
| *"Which apps use the most battery?"* | Battery stats per app since the last charge |
| *"Why is my storage full?"* | Biggest apps, app caches, large folders |
| *"What's using my RAM right now?"* | Running processes and their memory |
| *"Is my phone overheating? Why?"* | Temperature sensors, throttling, busy apps |
| *"Which apps can use my microphone or location?"* | Granted permissions, recent use |
| *"My phone feels slow since yesterday. Find out why."* | What changed: updates, new apps, crashes in the logs |
| *"What app keeps waking my phone at night?"* | Wakelocks and alarms |

## What you can fix

| Ask | What Claude does |
|---|---|
| *"Free up space without deleting my stuff."* | Clears app caches |
| *"This app keeps crashing. Fix it."* | Reads its crash log, then force-stops it, clears its cache, or resets it |
| *"Stop the app that keeps waking my phone."* | Stops that app from running in the background |
| *"Turn off the preinstalled apps I never use."* | Disables them for you, no root needed, and easy to turn back on |
| *"Take location access away from apps I don't use."* | Revokes those permissions |
| *"Make my phone feel snappier."* | Shortens the system animations |

Claude explains what it found in short, plain language, and says why before it runs anything
that changes your phone. Each command shows up as a card with the exact command, and nothing runs
until you tap **Allow**, so you can deny anything you're unsure about (like resetting an app,
which deletes its data).

<p align="center">
  <img src="docs/images/approval.png" width="250" alt="An approval card asking to run a command">
  &nbsp;
  <img src="docs/images/answer.png" width="250" alt="Claude's answer: the phone is not overheating, with battery, processor and graphics temperatures">
  &nbsp;
  <img src="docs/images/setup.png" width="250" alt="The setup wizard">
</p>

## Features

- **Approve every command.** Allow or Deny each one. If anything goes wrong on the way (a timeout, a crash), the answer is *deny*.
- **Guided setup inside the app.** It installs everything in Termux for you, with progress bars, picks the fastest download server, and signs in to Claude without leaving the app.
- **Connects ADB by itself.** One-time pairing through a notification (so Settings stays open), then it reconnects automatically, even when the wireless debugging port changes.
- **Chat history** you can rename and delete. **Temporary chats** leave nothing behind, unless you choose to save them.
- **Model picker** for the models your Claude plan includes.
- **Attach files and photos**, or **speak** your question.
- **Light and dark theme.**

## Requirements

- An **Android 11 or newer** phone, on **Wi-Fi** (wireless debugging needs it)
- **[Termux](https://f-droid.org/packages/com.termux/) from F-Droid.** The Google Play version is outdated and won't work.
- A **Claude account** that includes Claude Code (Pro or Max), or an Anthropic API account
- About **1 GB** of free storage

## Install

1. Install Termux from F-Droid and open it once.
2. Install PhoneAgent: download the APK from [Releases](../../releases), or build it yourself (see below).
3. Open PhoneAgent and follow the setup screen:
   1. Let PhoneAgent use Termux.
   2. Turn on Termux's app access (PhoneAgent shows you the one command to paste).
   3. Install Linux and Claude Code: one tap, about 300 MB, a few minutes.
   4. Sign in to Claude.
   5. Let Termux run in the background (recommended).
4. Turn on **Developer options → Wireless debugging**. Tap **Start**, then **Pair**, and type the
   6-digit pairing code into PhoneAgent's notification. You only do this once.

Now ask something.

### Build from source

You need Android Studio, or a JDK (17 or newer) and the Android SDK. Gradle downloads the Java
version it builds with by itself.

```bash
git clone https://github.com/just-vivek/phoneagent.git
cd phoneagent
./gradlew :app:assembleDebug        # Windows: .\gradlew.bat :app:assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

## How it works

```
PhoneAgent app (Kotlin, Jetpack Compose)
      │  HTTP on 127.0.0.1 only, with a random token
      ▼
bridge.py (Python, standard library only)       inside Debian, inside Termux
      │  stdin/stdout, JSON lines
      ▼
Claude Code ── adb ──▶ your phone (wireless debugging, connected to itself)
```

- **Termux + Debian:** Claude Code needs a normal Linux system. Debian runs inside Termux through
  `proot-distro`, without root.
- **The bridge** starts Claude Code, streams what it does to the app as numbered events (so the app
  can reconnect without losing anything), and holds every command until you answer.
- **Approvals** use Claude Code's permission-prompt hook. The same `bridge.py` runs as a tiny MCP
  server whose only tool asks the app for permission.
- **ADB** connects to the phone itself over wireless debugging, which gives Claude the view a developer
  at a PC would have.

More detail, including the design decisions, is in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Safety and privacy

PhoneAgent gives an AI agent **developer-level (ADB) access to your phone**. ADB can read app
data that normal apps can't, change settings, and uninstall apps. Please read this:

- **Nothing runs without your tap.** Read the command on each card before allowing it. Deny anything you don't understand; you can ask Claude to explain first.
- **The bridge only listens on the phone itself** (`127.0.0.1`), and every request needs a random token that changes on each start. Other devices on your Wi-Fi can't reach it.
- **Your conversations go to Anthropic**, like any Claude Code session, under your Claude account and Anthropic's terms. That includes command output Claude reads, such as app names and log lines. PhoneAgent has no server of its own and collects nothing.
- **Turn off Wireless debugging** when you're not using PhoneAgent.

## Troubleshooting

| Problem | Fix |
|---|---|
| "Lost the connection to the bridge" a minute after starting | Your phone is freezing Termux in the background. Termux → App info → Battery: allow background activity (on OnePlus/OPPO/realme, also "Allow background activity" under Battery usage). |
| ADB says it needs pairing | Normal the first time, and after reinstalling Termux. Tap **Pair**. |
| Setup stops with "exit 137" | Android 12+ is stopping Termux's background processes (the "phantom process killer"). Search "disable phantom process killer" for your Android version. |
| "Termux Plugin Execution Command Error" notification during setup | Expected before step 3. PhoneAgent detects it and shows the fix. |

## Project layout

```
app/src/main/java/.../phoneagent/   the app: chat UI, setup wizard, ADB pairing, bridge client
app/src/main/assets/bridge.py       the bridge (copied into Termux on start)
app/src/main/assets/setup.sh        the setup steps the wizard runs in Termux
docs/ARCHITECTURE.md                how it all fits together
```

## License

[Apache License 2.0](LICENSE). Copyright 2026 Vivek.

PhoneAgent is an independent project, not affiliated with or endorsed by Anthropic.
Claude and Claude Code are trademarks of Anthropic.
