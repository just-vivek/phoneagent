#!/data/data/com.termux/files/usr/bin/bash
# Copyright 2026 Vivek
# SPDX-License-Identifier: Apache-2.0
#
# PhoneAgent setup steps. The app copies this file into Termux and runs one
# step at a time through Termux's RUN_COMMAND, reading back the output and
# exit code. Every step checks first and skips work that's already done, so
# running setup again is safe.
#
#   bash phoneagent-setup.sh status     print what's installed, as key=value lines
#   bash phoneagent-setup.sh termux     Termux packages: proot-distro, android-tools
#   bash phoneagent-setup.sh debian     Debian (via proot-distro)
#   bash phoneagent-setup.sh packages   Python, ADB and tools inside Debian
#   bash phoneagent-setup.sh claude     Claude Code inside Debian (official installer)
#   bash phoneagent-setup.sh progress   what the running step is doing (for the progress bar)
#
# Signing in from the app (the app shows the link and takes the code; no Termux screen):
#   signin           runs Claude Code's "claude auth login" in a hidden terminal until it's done
#   signin-status    what sign-in is doing, as one line of JSON (state, sign-in link, last output)
#   signin-code B64  types the code from the sign-in page (base64-encoded) into it
#   signin-cancel    stops it
#
# Removing (Settings → Open setup → Remove setup), in the order the app runs them:
#   forget-chats     PhoneAgent's chat files in Debian: attachments and Claude Code's transcripts
#   signout          sign Claude Code out (deletes its saved login)
#   remove-debian    Debian with everything in it (Claude Code too) and PhoneAgent's files in Termux
#   disable-access   turn Termux's app access off again (must be last: PhoneAgent can't run
#                    anything in Termux afterwards)
# Termux's own packages and the ADB pairing key (~/.android) are left alone.

set -u
LOG="$HOME/.phoneagent-setup.log"
export DEBIAN_FRONTEND=noninteractive
# Retry downloads instead of failing on a brief connection drop, and report
# progress as machine-readable "dlstatus:"/"pmstatus:" lines (read by "progress").
APT_OPTS="-o Acquire::Retries=5 -o Acquire::http::Timeout=60 -o Acquire::https::Timeout=60 -o APT::Status-Fd=1"

# What the running step is doing, for the app's progress display (see "progress").
PROGRESS="$HOME/.phoneagent-progress"
BYTES="$HOME/.phoneagent-progress-bytes"
set_phase() {  # $1 = what's happening; $2 = bytes expected, if a watcher counts them
    printf 'phase=%s\ntotal=%s\n' "$1" "${2:-}" > "$PROGRESS"
    rm -f "$BYTES"
    printf '\n### %s\n' "$1"  # marks where this phase starts in the log
}

flag() { if "$@" >/dev/null 2>&1; then echo 1; else echo 0; fi; }

# What's installed inside Debian is checked from inside Debian, so it doesn't
# matter where proot-distro keeps its files (that differs between versions).
# Claude Code may live in Debian's home or, if Debian was entered with
# --termux-home, in Termux's home (mounted at the same path inside Debian).
INSIDE='
T=/data/data/com.termux/files/home
ok() { if "$@" >/dev/null 2>&1; then echo 1; else echo 0; fi; }
echo "packages=$(ok sh -c "command -v python3 && command -v curl && command -v adb")"
echo "claude=$(ok sh -c "[ -x /root/.local/bin/claude ] || [ -x $T/.local/bin/claude ]")"
echo "signed_in=$(ok sh -c "[ -s /root/.claude/.credentials.json ] || [ -s $T/.claude/.credentials.json ]")"
'
have_debian() {
    command -v proot-distro >/dev/null 2>&1 && proot-distro login debian -- true >/dev/null 2>&1
}
inside() {  # prints the key=value lines above, or nothing if Debian isn't there
    command -v proot-distro >/dev/null 2>&1 &&
        proot-distro login debian -- sh -c "$INSIDE" 2>/dev/null | grep -E '^[a-z_]+=[01]$'
}
have_packages() { inside | grep -qx 'packages=1'; }
have_claude() { inside | grep -qx 'claude=1'; }

# Long steps hold Termux's wake lock so the phone doesn't freeze Termux mid-install.
# Afterwards it's released, unless the bridge is running and still needs it.
bridge_running() { (exec 3<>/dev/tcp/127.0.0.1/8765) 2>/dev/null; }
release_lock() { bridge_running || termux-wake-unlock >/dev/null 2>&1; }

# Runs a step's commands with all output going to the log; on failure, prints the
# end of the log (that's what the app shows) and exits with the step's exit code.
run_logged() {
    termux-wake-lock >/dev/null 2>&1
    rm -f "$PROGRESS" "$BYTES"
    echo "=== $(date) : $1" >> "$LOG"
    "$2" >> "$LOG" 2>&1
    local code=$?
    release_lock
    rm -f "$PROGRESS" "$BYTES"
    if [ $code -ne 0 ]; then
        tail -n 25 "$LOG" | tr '\r' '\n' | grep -vE '^(dl|pm|media)status:' | tail -n 15
        exit $code
    fi
    echo "ok"
}

# ---- picking a download server

# Termux has many official mirrors; the default one can be very slow from some
# networks. Every mirror serves the same packages, signed with Termux's key, so
# apt checks them the same way whichever one is used.
SOURCES="$PREFIX/etc/apt/sources.list"
FALLBACK_MIRRORS="https://packages-cf.termux.dev/apt/termux-main https://packages.termux.dev/apt/termux-main
https://mirror.mwt.me/termux/main https://mirror.accum.se/mirror/termux.dev/termux-main"

# Download speed (bytes/s) of the first $2 bytes of mirror $1's package index,
# giving up after $3 seconds; 0 if it doesn't answer properly.
mirror_speed() {
    curl -s -o /dev/null -r "0-$(($2 - 1))" --max-time "$3" -w '%{http_code} %{speed_download}' \
        "$1/dists/stable/main/binary-$ARCH/Packages" 2>/dev/null |
        awk '($1 == 200 || $1 == 206) { printf "%d", $2; exit } { printf "0" }'
}

current_mirror() {
    sed -nE 's/^deb[[:space:]]+([^[:space:]]+)[[:space:]]+stable[[:space:]]+main.*/\1/p' "$SOURCES" 2>/dev/null | head -n 1
}

# Keeps the current mirror if it's reasonably fast; otherwise tries them all
# quickly at once, then the four quickest properly, and switches to the best.
SWITCHED=0
pick_mirror() {
    command -v curl >/dev/null 2>&1 || return 0
    ARCH=$(dpkg --print-architecture 2>/dev/null) || return 0
    local current speed best="" best_speed=0 m s
    current=$(current_mirror)
    speed=0
    [ -n "$current" ] && speed=$(mirror_speed "$current" 524288 10)
    echo "Current server: ${current:-none} ($((speed / 1024)) KB/s)"
    [ "$speed" -ge 300000 ] && return 0

    # Android 12+ kills background processes beyond a small limit shared by all
    # apps ("phantom processes"), so the quick round is a single curl process
    # fetching from many mirrors in parallel, not one process per mirror.
    local args=()
    for m in $( (grep -rhoE '^MAIN="[^"]+"' "$PREFIX/etc/termux/mirrors" 2>/dev/null | cut -d'"' -f2
                 printf '%s\n' $FALLBACK_MIRRORS) | sort -u); do
        args+=(-o /dev/null "$m/dists/stable/main/binary-$ARCH/Packages")
    done
    for m in $(curl -s -Z --parallel-max 16 -r 0-65535 -m 6 \
                   -w '%{http_code} %{speed_download} %{url_effective}\n' "${args[@]}" 2>/dev/null |
               awk '$1 == 200 || $1 == 206 { sub("/dists/stable/main/binary-[^/]*/Packages$", "", $3); print int($2), $3 }' |
               sort -rn | head -n 4 | cut -d' ' -f2); do
        s=$(mirror_speed "$m" 524288 10)
        echo "  $m: $((s / 1024)) KB/s"
        if [ "$s" -gt "$best_speed" ]; then best_speed=$s; best=$m; fi
    done
    if [ -n "$best" ] && [ "$best" != "$current" ] && [ "$best_speed" -gt "$speed" ]; then
        cp "$SOURCES" "$SOURCES.phoneagent-backup"
        printf '# Picked by PhoneAgent setup as the fastest mirror from this network.\ndeb %s stable main\n' \
            "$best" > "$SOURCES"
        SWITCHED=1
        echo "Using $best ($((best_speed / 1024)) KB/s)"
    fi
}

# ---- installing

step_termux() {
    set_phase "Finding the fastest download server"
    pick_mirror
    set_phase "Updating package lists"
    if ! apt-get $APT_OPTS update; then
        # A freshly picked mirror may be mid-sync; go back to the previous one.
        [ "$SWITCHED" = 1 ] || return 1
        echo "That server failed; going back to the previous one."
        mv -f "$SOURCES.phoneagent-backup" "$SOURCES"
        apt-get $APT_OPTS update || return 1
    fi
    set_phase "Updating Termux"
    apt-get $APT_OPTS -y -o Dpkg::Options::=--force-confnew full-upgrade || return 1
    set_phase "Installing proot-distro and ADB"
    # No "recommended" extras: they include a C compiler (clang, hundreds of MB) nobody here needs.
    apt-get $APT_OPTS -y --no-install-recommends -o Dpkg::Options::=--force-confnew install proot-distro android-tools
}

# proot-distro draws its progress bar only on a terminal; "script" gives it one.
proot_distro_tty() {
    if command -v script >/dev/null 2>&1; then
        script -qefc "stty cols 100 2>/dev/null; proot-distro $*" /dev/null </dev/null
    else
        proot-distro "$@"
    fi
}

step_debian() {
    set_phase "Downloading and unpacking Debian"
    # A dropped connection shouldn't end setup: try the download a few times.
    for attempt in 1 2 3; do
        proot_distro_tty install debian && return 0
        have_debian && return 0
        echo "Debian download failed (attempt $attempt of 3)"
        proot-distro remove debian >/dev/null 2>&1
        sleep 10
    done
    return 1
}

step_packages() {
    set_phase "Installing Python, ADB and tools"
    # zstd lets Claude Code's installer fetch a compressed download (much smaller).
    proot-distro login debian -- bash -c '
        export DEBIAN_FRONTEND=noninteractive
        o="-o Acquire::Retries=5 -o Acquire::http::Timeout=60 -o Acquire::https::Timeout=60 -o APT::Status-Fd=1"
        apt-get $o update &&
            apt-get $o install -y --no-install-recommends ca-certificates curl python3 adb git ripgrep procps zstd'
}

step_claude() {
    set_phase "Downloading Claude Code"
    # Runs inside Debian, which sees Termux's home at the same path, so it can
    # report progress: the download's expected size, then its size so far.
    proot-distro login debian -- bash -c '
        unset ANDROID_ROOT  # Bun 1.5 (Claude Code 2.1.347+) crashes under proot with it set
        T=/data/data/com.termux/files/home
        command -v zstd >/dev/null || apt-get install -y -qq zstd >/dev/null 2>&1
        base=https://downloads.claude.ai/claude-code-releases
        case $(uname -m) in aarch64|arm64) a=arm64 ;; x86_64|amd64) a=x64 ;; *) a=unknown ;; esac
        f=claude; command -v zstd >/dev/null && f=claude.zst
        v=$(curl -fsSL --max-time 30 "$base/latest" 2>/dev/null)
        size=$(curl -fsSIL --max-time 30 "$base/$v/linux-$a/$f" 2>/dev/null | tr -d "\r" |
            sed -n "s/^[Cc]ontent-[Ll]ength: *//p" | tail -n 1)
        printf "phase=Downloading Claude Code\ntotal=%s\n" "$size" > "$T/.phoneagent-progress"
        (
            while sleep 1; do
                d=$(ls ~/.claude/downloads/*.zst 2>/dev/null | head -n 1)
                [ -n "$d" ] || d=$(ls ~/.claude/downloads/claude-* 2>/dev/null | head -n 1)
                [ -n "$d" ] && stat -c %s "$d" > "$T/.phoneagent-progress-bytes" 2>/dev/null
            done
        ) &
        watcher=$!
        trap "kill $watcher 2>/dev/null" EXIT
        for attempt in 1 2 3; do
            curl -fsSL --retry 5 --retry-all-errors https://claude.ai/install.sh | bash && break
            [ $attempt = 3 ] && exit 1
            echo "Claude Code download failed (attempt $attempt of 3)"; sleep 10
        done
        # So "claude" also works when you open Debian yourself.
        grep -qs ".local/bin" ~/.bashrc || echo "export PATH=\"\$HOME/.local/bin:\$PATH\"" >> ~/.bashrc'
}

# What the running step is doing, as key=value lines: phase, and either
# done/total bytes, or percent and detail; plus the latest line of output.
show_progress() {
    [ -f "$PROGRESS" ] || return 0
    # Kept to a few processes (see pick_mirror): one tail and one awk.
    tail -c 32768 "$LOG" 2>/dev/null | awk -v progress="$PROGRESS" -v bytes="$BYTES" '
        BEGIN {
            while ((getline line < progress) > 0) {
                if (line ~ /^phase=/) phase = substr(line, 7)
                if (line ~ /^total=/) total = substr(line, 7)
            }
            if ((getline done < bytes) <= 0) done = ""
            RS = "[\r\n]"
        }
        { gsub(/\033\[[0-9;?]*[A-Za-z]/, "") }
        /^### / { status = ""; bar = ""; activity = ""; next }  # a new phase began
        /^(dl|pm)status:/ { status = $0; next }
        /^mediastatus:/ { next }
        /[0-9]%/ { bar = $0; next }
        /[^[:space:]]/ { activity = substr($0, 1, 120) }
        END {
            print "phase=" phase
            if (done != "") {
                print "done=" done; print "total=" total
            } else if (status != "") {
                split(status, f, ":")
                print "percent=" int(f[3])
                d = status; sub(/^[^:]*:[^:]*:[^:]*:/, "", d); print "detail=" d
            } else if (bar != "") {
                b = bar; match(b, /[0-9]+(\.[0-9]+)?%[^%]*$/)
                if (RSTART) { pct = substr(b, RSTART); d = pct; sub(/^[0-9.]+%[[:space:]]*/, "", d)
                              print "percent=" int(pct); print "detail=" d }
            }
            print "activity=" activity
        }'
}

# ---- signing in

SIGNIN_STATE="$HOME/.phoneagent-signin.json"
SIGNIN_IN="$HOME/.phoneagent-signin.in"
SIGNIN_CANCEL="$HOME/.phoneagent-signin.cancel"

# Runs inside Debian. Claude Code's sign-in is interactive, so it gets a
# pseudo-terminal (to Claude Code it's like someone typing). Its screen is read
# for the sign-in link; a code from the app is typed in; and the outcome is
# checked with "claude auth status". Termux's home is visible inside Debian at
# the same path, which is how the state and code files are shared.
SIGNIN_PY=$(cat <<'PY'
import fcntl, json, os, pty, re, select, signal, struct, subprocess, sys, termios, time

T = "/data/data/com.termux/files/home"
STATE, CODE_IN, CANCEL = T + "/.phoneagent-signin.json", T + "/.phoneagent-signin.in", T + "/.phoneagent-signin.cancel"

def save(**kw):
    tmp = STATE + ".tmp"
    with open(tmp, "w") as f:
        json.dump(kw, f)
    os.replace(tmp, STATE)

os.environ.pop("ANDROID_ROOT", None)  # Bun 1.5 (Claude Code 2.1.347+) crashes under proot with it set
home = next((h for h in ("/root", T) if os.access(h + "/.local/bin/claude", os.X_OK)), None)
if not home:
    save(state="failed", error="Claude Code isn't installed.")
    sys.exit(1)
claude = home + "/.local/bin/claude"
env = dict(os.environ, HOME=home, TERM="xterm-256color",
           PATH=home + "/.local/bin:" + os.environ.get("PATH", ""))

ANSI = re.compile(r"\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)|\x1b\[[0-9;?]*[ -/]*[@-~]|\x1b[()][A-Z0-9]|\x1b[=>78]")
def clean(raw):
    return ANSI.sub("", raw).replace("\r", "\n")

def signed_in():
    r = subprocess.run([claude, "auth", "status"], env=env, cwd=home,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=60)
    return r.returncode == 0

for f in (CODE_IN, CANCEL):
    try:
        os.remove(f)
    except OSError:
        pass

pid, fd = pty.fork()
if pid == 0:
    os.chdir(home)
    os.execve(claude, [claude, "auth", "login"], env)
# A very wide terminal, so the long sign-in link is never wrapped onto several lines.
fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", 50, 2000, 0, 0))

raw, url, state, error = "", None, "starting", None
pressed_menu = pressed_done = False
deadline = time.time() + 15 * 60
exit_code = None
while True:
    ready, _, _ = select.select([fd], [], [], 0.5)
    if ready:
        try:
            data = os.read(fd, 65536)
        except OSError:
            data = b""
        if data:
            raw = (raw + data.decode("utf-8", "replace"))[-300000:]
    text = clean(raw)
    links = re.findall(r"https://[^\s\"'<>]+", text)
    sign_in = [u for u in links if "oauth" in u or "authorize" in u]
    if sign_in and url is None:
        url, state = sign_in[-1], "waiting"
    # If it asks how to sign in, the first choice is the Claude subscription.
    if url is None and not pressed_menu and re.search(r"Claude account with subscription|login method", text, re.I):
        os.write(fd, b"\r")
        pressed_menu = True
    if os.path.exists(CODE_IN):
        with open(CODE_IN) as f:
            code = f.read().strip()
        os.remove(CODE_IN)
        if code:
            os.write(fd, code.encode() + b"\r")
            state = "checking"
    if re.search(r"Login successful|Logged in as|successfully (signed|logged) in", text, re.I):
        state = "checking"
        if not pressed_done:  # it may wait for Enter before exiting
            os.write(fd, b"\r")
            pressed_done = True
    if os.path.exists(CANCEL):
        error = "Cancelled."
        break
    if time.time() > deadline:
        error = "Sign-in took too long. Try again."
        break
    done, status = os.waitpid(pid, os.WNOHANG)
    if done:
        exit_code = os.waitstatus_to_exitcode(status)
        break
    lines = [l.strip() for l in text.split("\n") if l.strip()]
    save(state=state, url=url, output="\n".join(lines[-6:]))

if exit_code is None:
    try:
        os.kill(pid, signal.SIGTERM)
        time.sleep(1)
        os.kill(pid, signal.SIGKILL)
    except OSError:
        pass
lines = [l.strip() for l in clean(raw).split("\n") if l.strip()]
ok = error is None and signed_in()
save(state="done" if ok else "failed", url=url, output="\n".join(lines[-8:]),
     error=None if ok else (error or "Claude Code didn't finish signing in (exit code %s)." % exit_code))
sys.exit(0 if ok else 1)
PY
)

# ---- removing

# These run once for Debian's home (/root) and once for Termux's home, with the
# home as $1. Claude Code keeps a chat's transcript under ~/.claude/projects, in a
# folder named after the bridge's workspace, plus per-session folders elsewhere.
FORGET_CHATS='
h=$1; c=$h/.claude
for p in "$c"/projects/*claude-workspace*; do
    [ -d "$p" ] || continue
    for f in "$p"/*.jsonl; do
        [ -e "$f" ] || continue
        s=$(basename "$f" .jsonl)
        rm -rf "$c/session-env/$s" "$c/file-history/$s" "$c/todos/$s"*
    done
    rm -rf "$p"
done
rm -rf "$h/claude-workspace"
'
SIGN_OUT='
h=$1
rm -f "$h/.claude/.credentials.json"
# Also drop the saved account details (name, email), keeping other settings.
if [ -f "$h/.claude.json" ] && command -v python3 >/dev/null 2>&1; then
    python3 -c "import json, sys
p = sys.argv[1]
d = json.load(open(p))
if d.pop(\"oauthAccount\", None) is not None:
    json.dump(d, open(p, \"w\"), indent=2)" "$h/.claude.json" 2>/dev/null
fi
true
'
in_both_homes() {  # runs a script above for Termux's home, then (if it's there) Debian's
    sh -c "$1" _ "$HOME" || return 1
    if have_debian; then proot-distro login debian -- env -u ANDROID_ROOT sh -c "$1" _ /root || return 1; fi
}

step_remove_debian() {
    # A bridge the app lost touch with would keep Debian busy; end it by name.
    if pkill -f 'bridge[.]py --token'; then sleep 2; pkill -9 -f 'bridge[.]py --token'; fi
    if command -v proot-distro >/dev/null 2>&1; then
        proot-distro remove debian </dev/null
        if have_debian; then echo "Debian is still installed."; return 1; fi
    fi
    # What PhoneAgent put in Termux's home: the bridge, its caches, and Claude Code
    # if it was ever installed there.
    rm -f "$HOME/bridge.py" "$HOME/.phoneagent-models.json" "$HOME/.phoneagent-adb-port" \
        "$HOME/.local/bin/claude"
    rm -rf "$HOME/claude-workspace" "$HOME/.local/share/claude"
}

case "${1:-}" in
    progress)
        show_progress ;;
    status)
        echo "proot=$(flag command -v proot-distro)"
        echo "termux_adb=$(flag command -v adb)"
        found=$(inside)   # one login into Debian answers all the inside checks
        if [ -n "$found" ]; then
            echo "debian=1"
            echo "$found"
        else
            printf 'debian=0\npackages=0\nclaude=0\nsigned_in=0\n'
        fi
        echo "adb_key=$(flag test -s "$HOME/.android/adbkey")"
        ;;
    termux)
        if command -v proot-distro >/dev/null && command -v adb >/dev/null; then echo "ok"; exit 0; fi
        run_logged "Termux packages" step_termux ;;
    debian)
        if have_debian; then echo "ok"; exit 0; fi
        run_logged "Debian" step_debian ;;
    packages)
        if have_packages; then echo "ok"; exit 0; fi
        run_logged "Debian packages" step_packages ;;
    claude)
        if have_claude; then echo "ok"; exit 0; fi
        run_logged "Claude Code" step_claude ;;
    signin)
        rm -f "$SIGNIN_STATE"
        termux-wake-lock >/dev/null 2>&1
        proot-distro login debian -- python3 -c "$SIGNIN_PY"
        code=$?
        release_lock
        cat "$SIGNIN_STATE" 2>/dev/null
        exit $code ;;
    signin-status)
        cat "$SIGNIN_STATE" 2>/dev/null ;;
    signin-code)
        printf '%s' "${2:-}" | base64 -d > "$SIGNIN_IN.tmp" && mv -f "$SIGNIN_IN.tmp" "$SIGNIN_IN" ;;
    signin-cancel)
        touch "$SIGNIN_CANCEL" ;;
    forget-chats)
        in_both_homes "$FORGET_CHATS" && echo "ok" ;;
    signout)
        in_both_homes "$SIGN_OUT" && echo "ok" ;;
    remove-debian)
        run_logged "Remove Debian" step_remove_debian ;;
    disable-access)
        f="$HOME/.termux/termux.properties"
        [ -f "$f" ] && sed -i '/^[[:space:]]*allow-external-apps[[:space:]]*=/d' "$f"
        termux-reload-settings >/dev/null 2>&1
        echo "ok" ;;
    *)
        echo "usage: $0 status|progress|signin|signin-status|signin-code|signin-cancel|termux|debian|packages|claude|forget-chats|signout|remove-debian|disable-access" >&2
        exit 2 ;;
esac
