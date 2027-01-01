# The AI Assistants screen's installer and launcher, run inside the app's PRoot rootfs.
#   assistants.sh install MB BINARY PACKAGE...   (as PRoot's fake root) Node.js if needed, then the npm packages
#   assistants.sh remove BINARY PACKAGE...    (as PRoot's fake root)
#   assistants.sh clean BINARY PACKAGE...     after a cancelled install
#   assistants.sh run BINARY                  (as the app user, on a terminal) the assistant itself
#   assistants.sh login BINARY                (the same) its own sign-in, and nothing else
#   assistants.sh chat BINARY [PORT]          (as the app user) the assistant for the app's own chat: Agent Client
#                                             Protocol on stdin and stdout, everything else on stderr. PORT: for
#                                             OpenCode's own server, whose password is then the first line of stdin
#   assistants.sh accounts ...                 (as the app user) which account an assistant uses: see ai-accounts.py
#   assistants.sh local find|save|saved       (as the app user) the user's own model server: see local-models.py
# Antigravity and Hermes Agent aren't on npm: "install MB agy" and the others without packages get their makers' builds.
# Lines starting with "@step " are what the screen shows as progress; everything else goes to its log.
export HOME=/root npm_config_prefix=/root/.npm-global npm_config_cache=/tmp/npm-cache
export npm_config_update_notifier=false npm_config_fund=false npm_config_audit=false
export PATH="/root/.npm-global/bin:/usr/local/bin:/usr/bin:/bin"

step() { echo "@step $*"; }
fail() { echo "@fail $*"; exit 1; }

# Runs, not just exists: an install cut short (app killed, phone off) left /usr/bin/node empty while XBPS
# listed nodejs as installed. The version has to be read: the shell runs an empty file as an empty script, exit 0.
version() { "$1" --version </dev/null 2>/dev/null | grep -m 1 '[0-9]\.[0-9]'; }
# Whether BINARY starts. A phone short of memory can end it right then: tried again, and what came instead is shown.
starts() {
    local out status try
    for try in 1 2 3; do
        out=$("$1" --version </dev/null 2>&1)
        status=$?
        ! printf '%s\n' "$out" | grep -q '[0-9]\.[0-9]' || [ $status != 0 ] || return 0
        [ $status = 137 ] && [ $try != 3 ] || break
        sleep 3
    done
    printf '%s\n' "$out"
    echo "$1 --version: exit $status"
    why=$(printf '%s\n' "$out" | grep -v '^[[:space:]]*\(at \|$\)' | grep -im 1 'error\|cannot\|not found\|denied\|missing' | cut -c1-200)
    case $status in
        137) why="Android stopped it, most likely to free memory. Close the open place and other apps, then try again." ;;
        132) why="It needs a newer processor than this device has." ;;
        *) why="It was downloaded but doesn't start on this device: ${why:-exit $status}" ;;
    esac
    return 1
}
node_works() { [ -n "$(version node)" ] && [ -n "$(version npm)" ]; }

# Of the packages Node.js needs, the installed ones whose files aren't what XBPS unpacked (same cut-short install:
# empty libraries). Only when Node.js doesn't start: a healthy one never gets here.
damaged() {
    local p
    for p in $(xbps-query --fulldeptree -x nodejs 2>/dev/null); do
        xbps-pkgdb "${p%-*}" >/dev/null 2>&1 || echo "${p%-*}"
    done
}

# What an install that was cancelled or cut short leaves behind: up to a few hundred MB.
clean() {
    rm -rf /tmp/npm-cache /tmp/npm-install.log /tmp/hermes-install.sh /root/.npm-global/bin/.agy-new
    find /root/.npm-global/lib/node_modules -maxdepth 2 -name '.*-*' -exec rm -rf {} + 2>/dev/null
}

# The assistants that don't speak the Agent Client Protocol themselves have an adapter from npm that does.
adapter_of() {
    case "$1" in
        claude) echo claude-agent-acp @agentclientprotocol/claude-agent-acp ;;
        codex) echo codex-acp @agentclientprotocol/codex-acp ;;
        pi) echo pi-acp pi-acp ;;
    esac
}

install_adapter() {
    set -- $(adapter_of "$1")
    [ -z "$1" ] && return 0
    local dir=/root/.npm-global/chat/$1
    rm -rf /tmp/npm-cache "$dir"   # (the cache: the assistant's own download, unpacked by now)
    mkdir -p "$dir"
    # Without the second copy of the assistant (300 MB) that comes with it as an optional package. npm only leaves
    # those out of a folder, not of a global (-g) install.
    npm install --prefix "$dir" --no-progress --omit=optional "$2" \
        && ln -sfn "../chat/$1/node_modules/.bin/$1" "/root/.npm-global/bin/$1"
}

remove_adapter() {
    set -- $(adapter_of "$1")
    [ -z "$1" ] || rm -rf "/root/.npm-global/chat/$1" "/root/.npm-global/bin/$1"
}

uninstall() {
    remove_adapter "$1"
    shift
    npm uninstall -g "$@"
}

# Google's build of Antigravity, checked against the checksum it publishes (what antigravity.google/cli/install.sh
# does, without its second unpacked copy: 360 MB).
install_agy() {
    local platform manifest url sum new=/root/.npm-global/bin/.agy-new
    case "$SD_ARCH" in aarch64) platform=linux_arm64 ;; *) platform=linux_amd64 ;; esac
    manifest=$(curl -fsSL --retry 2 "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/$platform.json") || return 1
    url=$(echo "$manifest" | sed -n 's/.*"url": *"\(https:[^"]*\)".*/\1/p')
    sum=$(echo "$manifest" | sed -n 's/.*"sha512": *"\([0-9a-f]*\)".*/\1/p')
    [ -n "$url" ] && [ -n "$sum" ] || return 1
    rm -rf "$new"
    mkdir -p "$new"
    curl -fsSL --retry 2 -o "$new/agy.tar.gz" "$url" \
        && echo "$sum  $new/agy.tar.gz" | sha512sum -c - \
        && tar -xzf "$new/agy.tar.gz" -C "$new" --no-same-owner antigravity \
        && chmod 755 "$new/antigravity" && mv -f "$new/antigravity" /root/.npm-global/bin/agy
    local status=$?
    rm -rf "$new"
    return $status
}

# Hermes Agent with its makers' installer: the only way they support (their PyPI package is no longer updated, and
# building one is refused). It brings its own Python and Node.js. Without what is no use here: a browser of its own,
# control of a desktop, a background service.
HERMES=/root/.hermes
unshare_files() {
    python3 - "$@" <<'EOF'
import os, shutil, stat, sys
for top in sys.argv[1:]:
    for folder, _, names in os.walk(top):
        for name in names:
            path = os.path.join(folder, name)
            info = os.lstat(path)
            if stat.S_ISREG(info.st_mode) and info.st_nlink > 1:
                shutil.copy2(path, path + '.part')
                os.replace(path + '.part', path)
EOF
}

install_hermes() {
    local script=/tmp/hermes-install.sh status
    # (The Node.js it brings needs libatomic.)
    if ! git --version >/dev/null 2>&1 || ! xbps-query libatomic >/dev/null 2>&1; then
        xbps_get git libatomic || return 1
    fi
    curl -fsSL --retry 2 -o "$script" https://hermesagent.com/install.sh || return 1
    env -u npm_config_prefix -u npm_config_cache \
        bash "$script" --non-interactive --skip-browser --skip-computer-use --no-gateway-service --verbose
    status=$?
    rm -f "$script"
    [ $status = 0 ] || return $status
    # The download caches (800 MB) can go once nothing shares its files with them. (Android has no hard links: PRoot
    # makes them links into the cache, and only their count tells.)
    unshare_files $HERMES/hermes-agent $HERMES/installs $HERMES/tools && rm -rf $HERMES/cache/uv $HERMES/cache/pnpm
    printf '#!/bin/sh\nexec %s/hermes-agent/.hermes/bin/hermes "$@"\n' $HERMES > /root/.npm-global/bin/hermes
    chmod 755 /root/.npm-global/bin/hermes
    # Left on, Hermes takes over the sign-ins of Claude Code and Codex when it has none of its own. Their makers don't
    # allow that, and it would sign those two out.
    hermes config set auth.adopt_external_logins false
}

# The assistants without npm packages. Removing leaves the user's own files (~/.hermes: settings, chats), as with npm's.
install_own() { case "$1" in agy) install_agy ;; hermes) install_hermes ;; *) return 1 ;; esac; }
remove_own() {
    rm -f "/root/.npm-global/bin/$1" || return 1
    [ "$1" != hermes ] || rm -rf $HERMES/hermes-agent $HERMES/installs $HERMES/tools $HERMES/cache $HERMES/runtime $HERMES/.hermes-clone-* \
        /root/.local/bin/hermes /root/.local/bin/hermes-acp /root/.local/bin/hermes-agent
}

# Hermes starts a chat without anything to answer it.
hermes_ready() {
    grep -qE '^  provider: *"?[a-z]' $HERMES/config.yaml 2>/dev/null \
        && ! grep -qE '^  provider: *"?auto"? *(#.*)?$' $HERMES/config.yaml && return 0
    ! hermes status </dev/null 2>/dev/null | grep -q 'none connected'
}

# Roblox Studio's tools for the assistants that read their MCP servers from a file.
STUDIO_MCP=/opt/studio-droid/scripts/studio-mcp.py
connect_studio() {
    case "$1" in
        agy)
            python3 - /root/.gemini/config/mcp_config.json "$STUDIO_MCP" <<'EOF'
import json, os, sys
path, script = sys.argv[1:]
try:
    data = json.load(open(path))
except FileNotFoundError:
    data = {}
except ValueError:
    sys.exit('left alone, not JSON: ' + path)
entry = {'command': 'python3', 'args': [script]}
servers = data.setdefault('mcpServers', {})
if any(servers.get('roblox-studio', {}).get(k) != v for k, v in entry.items()):
    servers['roblox-studio'] = dict(servers.get('roblox-studio', {}), **entry)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path + '.part', 'w') as f:
        json.dump(data, f, indent=2)
    os.replace(path + '.part', path)
EOF
            ;;
        pi) install -D -m 644 /opt/studio-droid/scripts/pi-roblox-studio.ts /root/.pi/agent/extensions/void-studio.ts ;;
        omp)
            mkdir -p .omp
            echo '{"mcpServers":{"roblox-studio":{"type":"stdio","command":"python3","args":["'$STUDIO_MCP'"]}}}' > .omp/mcp.json ;;
    esac
}

# What both the terminal and the chat need: a folder of their own (not /root, where Wine's files are) and sign-in pages
# opening in Android's browser. It is on this device, so it reaches the assistant's own localhost address too, and the
# sign-in finishes without a code to copy.
prepare() {
    mkdir -p /root/studio-assistant && cd /root/studio-assistant
    install -m 755 /opt/studio-droid/scripts/xdg-open /usr/local/bin/xdg-open 2>/dev/null
    # DISPLAY: Antigravity only opens a browser where there is one.
    export BROWSER=/usr/local/bin/xdg-open DISPLAY=:0 LANG=C.UTF-8 AGY_CLI_DISABLE_AUTO_UPDATE=1
    # (Kimi Code signs in at kimi.com or kimi.ai depending on it.)
    [ -z "$SD_TZ" ] || export TZ=$SD_TZ
    connect_studio "$1" >&2
    # The user's own model server, from the app (local-models.py). It comes on top of OpenCode's own settings.
    local=/root/.config/void-studio/local-models.json
    [ "$1" != opencode ] || [ ! -s "$local" ] || export OPENCODE_CONFIG=$local
}

xbps_get() {
    export XBPS_ARCH="$SD_ARCH" CONNECTION_TIMEOUT=60000 XBPS_SYSLOG=false
    # -f: also unpack it again when XBPS believes it is already there.
    if ! xbps-install -Syf "$@"; then
        # XBPS refuses while it is outdated itself, or when these need newer libraries than the installed ones.
        step "Updating Void Linux"
        xbps-install -Syu xbps && xbps-install -Syu && xbps-install -Syf "$@" || return 1
    fi
    rm -f /var/cache/xbps/*.xbps /var/cache/xbps/*.sig*
}

# Kimi Code needs at least this Node.js. (An older app installed an older one.)
node_new_enough() { [ "$1" != kimi ] || printf '%s\n' v24.15.0 "$(version node)" | sort -VC; }

need_node() {
    node_works && node_new_enough "$1" && return 0
    step "Installing Node.js"
    xbps_get nodejs $(damaged) || fail "Couldn't install Node.js. Check your connection and try again."
    node_works || fail "Node.js was installed but doesn't start on this device."
}

case "$1" in
install)
    need=$2 binary=$3
    shift 3
    clean
    free=$(df -Pm /root 2>/dev/null | awk 'NR == 2 { print $4 }')
    [ -z "$free" ] || [ "$free" -ge "$need" ] || fail "Not enough storage. It needs $need MB and $free MB is free."
    mkdir -p /root/.npm-global/bin
    if [ $# = 0 ]; then
        step "Downloading"
        had=$(version "$binary")
        install_own "$binary" || { [ -n "$had" ] || remove_own "$binary"; fail "The download didn't finish. Check your connection and storage and try again."; }
        step "Checking"
        starts "$binary" || { remove_own "$binary"; fail "$why"; }
        exit 0
    fi
    need_node "$binary"
    step "Downloading"
    log=/tmp/npm-install.log
    { npm install -g --no-progress "$@" && install_adapter "$binary"; } 2>&1 | tee "$log"
    status=${PIPESTATUS[0]}
    # npm only warns when the disk fills up while it unpacks, and still exits 0.
    full=; grep -q ENOSPC "$log" && full=1
    rm -rf /tmp/npm-cache "$log"
    if [ -n "$full" ]; then
        uninstall "$binary" "$@" >/dev/null 2>&1
        fail "The phone ran out of storage. Free up some space and try again."
    fi
    # (An update that didn't get through leaves the working version it was meant to replace.)
    [ "$status" = 0 ] || [ -n "$(version "$binary")" ] || uninstall "$binary" "$@" >/dev/null 2>&1
    [ "$status" = 0 ] || fail "The download didn't finish. Check your connection and try again."
    step "Checking"
    starts "$binary" || { uninstall "$binary" "$@" >/dev/null 2>&1; fail "$why"; }
    ;;
remove)
    binary=$2
    shift 2
    step "Removing"
    if [ $# = 0 ]; then
        remove_own "$binary" || fail "Couldn't remove it."
        exit 0
    fi
    need_node
    uninstall "$binary" "$@" || fail "Couldn't remove it."
    ;;
clean)
    binary=$2
    shift 2
    clean
    # Cut off between unpacking and linking, or while updating: gone entirely rather than half there.
    if [ -z "$(version "$binary")" ]; then
        remove_adapter "$binary"
        remove_own "$binary"
        for package in "$@"; do rm -rf "/root/.npm-global/lib/node_modules/$package"; done
    fi
    ;;
run)
    prepare "$2"
    export TERM=xterm-256color COLORTERM=truecolor
    case "$2" in
        claude) exec claude --mcp-config '{"mcpServers":{"roblox-studio":{"command":"python3","args":["'$STUDIO_MCP'"]}}}' ;;
        codex) exec codex -c 'mcp_servers.roblox-studio={command="python3",args=["'$STUDIO_MCP'"],tool_timeout_sec=180}' ;;
        opencode) export OPENCODE_CONFIG_CONTENT='{"mcp":{"roblox-studio":{"type":"local","command":["python3","'$STUDIO_MCP'"]}}}' ;;
    esac
    exec "$2"
    ;;
login)
    prepare "$2"
    export TERM=xterm-256color COLORTERM=truecolor
    case "$2" in
        claude) exec claude auth login ;;
        codex) exec codex login ;;
        # (These open the browser and end once signed in. Grok shows the code to compare with the page's.)
        copilot|grok|kimi) exec "$2" login ;;
        hermes) exec hermes model ;;
        # Qwen Code has no command for it: it asks when it starts.
    esac
    exec "$2"
    ;;
accounts) shift; exec python3 /opt/studio-droid/scripts/ai-accounts.py "$@" ;;
local) exec python3 /opt/studio-droid/scripts/local-models.py "$2" ;;
chat)
    port=
    [ "$2" != opencode ] || [ -z "$3" ] || { port=$3; IFS= read -r OPENCODE_SERVER_PASSWORD; export OPENCODE_SERVER_PASSWORD; }
    prepare "$2"
    set -- "$2" $(adapter_of "$2")
    # (installed by a version of the app without the chat)
    [ -z "$2" ] || [ -e "/root/.npm-global/bin/$2" ] || install_adapter "$1" >&2 \
        || { echo "Couldn't download the chat part. Check your connection and try again." >&2; exit 1; }
    key=/root/.config/void-studio/$1-key
    [ -s "$key" ] && key=$(cat "$key") || key=
    case "$1" in
        claude)
            # The installed Claude Code, unchanged, through its Agent SDK (what OpenCode does): it signs in itself
            # ("login" above) and keeps that to itself. An API key, if there is one, goes with settings of its own, so
            # that it never mixes with that account.
            export CLAUDE_CODE_EXECUTABLE=/root/.npm-global/bin/claude
            [ -z "$key" ] || export ANTHROPIC_API_KEY=$key CLAUDE_CONFIG_DIR=/root/.claude-chat
            exec claude-agent-acp ;;
        codex) export CODEX_PATH=/root/.npm-global/bin/codex; exec codex-acp ;;
        pi) exec pi-acp ;;
        agy) [ -z "$key" ] || export GEMINI_API_KEY=$key; exec agy acp ;;
        copilot|qwen) exec "$1" --acp ;;
        grok) exec grok agent stdio ;;
        hermes) hermes_ready || { echo "@setup" >&2; exit 1; }; exec hermes acp ;;
        opencode)
            # Version 1 says on its own server why nothing comes (AiOpenCodeStatus); 2 says it in the chat.
            [ -z "$port" ] || ! grep -q '"version": *"1[.]' /root/.npm-global/lib/node_modules/opencode-ai/package.json 2>/dev/null \
                || exec opencode acp --hostname 127.0.0.1 --port "$port"
            exec opencode acp ;;
        *) exec "$1" acp ;;   # omp, kimi
    esac
    ;;
esac
