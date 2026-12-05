#!/bin/bash
# End-to-end check on a Mac where MBSI was just installed (GitHub's macOS runner): runs a
# local server, adds a student, links this Mac with a link key, then checks what the linked
# agent really does: blocks, lock, restart, reset guard, release and removal. Prints a table
# (also to $GITHUB_STEP_SUMMARY) with the share of checks that passed; exits 1 if any failed.
# Every password and key here is random and lives only for this run.
set -u
JAVA=/Library/MBSI/jre/Contents/Home/bin/java
JAR=/Library/MBSI/lib/mbsi.jar
PORT=8799
URL=http://127.0.0.1:$PORT
WORK=$(mktemp -d)
COOKIES=$WORK/cookies
ADMIN_PW=$(openssl rand -hex 16)
STUDENT_PW=$(openssl rand -hex 8)
CODE=$(printf '%06d' $(( $(od -An -N4 -tu4 /dev/urandom) % 900000 + 100000 )))
PASS=0
FAIL=0
ROWS=""
KEY=""

# Logs go to a public page: the run's secrets never do.
mask() {
    local args=() s
    for s in "$ADMIN_PW" "$STUDENT_PW" "$KEY" "$CODE"; do
        [ -n "$s" ] && args+=(-e "s/$s/***/g")
    done
    sed "${args[@]}"
}

check() {
    local name=$1
    shift
    if "$@" >/dev/null 2>&1; then
        PASS=$((PASS + 1)); ROWS+="| pass | $name |"$'\n'; echo "PASS  $name"
    else
        FAIL=$((FAIL + 1)); ROWS+="| FAIL | $name |"$'\n'; echo "FAIL  $name"
        # Annotations show on the run's page without a GitHub sign in; the summary does not.
        [ -n "${GITHUB_ACTIONS:-}" ] && echo "::error title=Mac check failed::$name"
    fi
    return 0
}

# annotate LEVEL TITLE: stdin as one annotation, line breaks kept.
annotate() {
    [ -n "${GITHUB_ACTIONS:-}" ] || return 0
    local text
    text=$(tail -c 3500 | sed -e 's/%/%25/g' -e 's/\r//g' | awk '{printf "%s%%0A", $0}')
    echo "::$1 title=$2::$text"
}

# wait_for SECONDS COMMAND...: true as soon as the command is.
wait_for() {
    local t=$1
    shift
    for _ in $(seq "$t"); do
        "$@" >/dev/null 2>&1 && return 0
        sleep 1
    done
    return 1
}

api() { # api PATH JSON -> response body on stdout
    curl -s -b "$COOKIES" -c "$COOKIES" -H 'Content-Type: application/json' --data-binary "$2" "$URL$1"
}

state() { curl -s -b "$COOKIES" "$URL/api/admin/overview"; }

# device FIELD: the Mac's field in the admin state (python3 ships with the runner's Xcode tools).
device() {
    state | python3 -c '
import json, sys
f = sys.argv[1]
for d in json.load(sys.stdin).get("devices", []):
    if d.get("platform") == "mac":
        v = d.get(f)
        print(json.dumps(v) if isinstance(v, (list, dict, bool)) else v)
        break
' "$1"
}

running() { pgrep -f "$1" >/dev/null; }
mac_online() { test "$(device online)" = true; }
apps_have_safari() { device apps | grep -qi safari; }
rules_received() { test "$(device received)" = true; }
resolves_blocked() {
    python3 -c 'import socket, sys; sys.exit(0 if socket.gethostbyname(sys.argv[1]) in ("0.0.0.0", "127.0.0.1") else 1)' "$1"
}
hosts_has() { grep -q "$1" /etc/hosts; }
not() { ! "$@"; }

echo "Starting a local MBSI server..."
mkdir -p "$WORK/server" "$WORK/link"
(cd "$WORK/server" && CURBOX_DATA_DIR="$WORK/server" CURBOX_PORT=$PORT CURBOX_NO_WINDOW=1 \
    CURBOX_ADMIN_USER=admin CURBOX_ADMIN_PASSWORD="$ADMIN_PW" \
    exec "$JAVA" -Djava.awt.headless=true -cp "$JAR" CurboxAdmin >"$WORK/server.log" 2>&1) &
SERVER=$!
check "local server starts" wait_for 60 curl -sf "$URL/"

api /api/admin/login "{\"username\":\"admin\",\"password\":\"$ADMIN_PW\"}" >/dev/null
api /api/admin/users/add "{\"username\":\"mactest\",\"password\":\"$STUDENT_PW\",\"fullName\":\"Mac Test\",\"group\":\"CI\"}" >/dev/null
api /api/admin/release-code "{\"code\":\"$CODE\"}" >/dev/null
KEY=$(api /api/admin/link-key '{"username":"mactest","days":1}' | python3 -c 'import json,sys; print(json.load(sys.stdin).get("key",""))')
check "admin signs in, adds a student, makes a link key" test -n "$KEY"
printf 'server=%s\nkey=%s\n' "$URL" "$KEY" >"$WORK/link/mbsi-link.txt"

echo "Linking this Mac..."
check "sudo mbsi --link-file links the Mac" sudo /Library/MBSI/bin/mbsi --link-file "$WORK/link/mbsi-link.txt"
check "agent runs as a launchd daemon" sudo launchctl print system/uz.mbsi.agent
check "agent process is up" wait_for 30 running "mbsi.jar --agent"
check "Mac shows in the admin panel as mac, online" wait_for 40 mac_online
check "helper starts in the signed-in user's session" wait_for 60 running "mbsi.jar --helper"
check "programs list reaches the panel (safari in it)" wait_for 90 apps_have_safari

ID=$(device id)
echo "Blocking example.com and TextEdit..."
api /api/admin/rules "{\"deviceId\":\"$ID\",\"blockedApps\":[\"textedit\"],\"blockedSites\":[\"example.com\"]}" >/dev/null
check "rules reach the Mac (panel says received)" wait_for 60 rules_received
check "site goes into /etc/hosts" wait_for 30 hosts_has example.com
check "blocked site resolves to nothing" resolves_blocked example.com
check "Chrome policy: URLBlocklist written" wait_for 20 grep -q example.com "/Library/Managed Preferences/com.google.Chrome.plist"
check "Chrome policy: DNS over HTTPS off" grep -q DnsOverHttpsMode "/Library/Managed Preferences/com.google.Chrome.plist"
check "Firefox policy: WebsiteFilter written" grep -q WebsiteFilter "/Library/Managed Preferences/org.mozilla.firefox.plist"
check "policy files are valid plists" plutil -lint "/Library/Managed Preferences/com.google.Chrome.plist" "/Library/Managed Preferences/org.mozilla.firefox.plist"
open -a TextEdit
check "blocked app (TextEdit) is closed" wait_for 20 not running "TextEdit.app/Contents/MacOS/TextEdit"
sleep 5
check "blocked app stays closed" not running "TextEdit.app/Contents/MacOS/TextEdit"

echo "Lock and restart..."
check "app folder is locked (schg): root cannot delete mbsi.jar" not sudo rm -f /Library/MBSI/lib/mbsi.jar
check "mbsi.jar still there" test -f /Library/MBSI/lib/mbsi.jar
sudo pkill -9 -f "mbsi.jar --agent"
check "launchd brings a killed agent back" wait_for 40 running "mbsi.jar --agent"
check "blocks still on after the restart" wait_for 30 hosts_has example.com

echo "Reset guard..."
if [ -d "/System/Library/CoreServices/Erase Assistant.app" ]; then
    open -a "/System/Library/CoreServices/Erase Assistant.app"
    check "Erase Assistant is closed without the admin code" wait_for 20 not running "Erase Assistant.app/Contents/MacOS"
fi

echo "Lifting the blocks..."
api /api/admin/rules "{\"deviceId\":\"$ID\",\"blockedApps\":[],\"blockedSites\":[]}" >/dev/null
check "unblocked site leaves /etc/hosts" wait_for 60 not hosts_has example.com
open -a TextEdit
sleep 8
check "unblocked app stays open" running "TextEdit.app/Contents/MacOS/TextEdit"
osascript -e 'quit app "TextEdit"' 2>/dev/null

echo "Uninstall with the admin's code..."
WRONG=$(printf '%06d' $(( (10#$CODE + 1) % 1000000 )))
curl -s -H 'Content-Type: application/json' --data-binary "{\"code\":\"$WRONG\"}" http://127.0.0.1:8788/local/uninstall >/dev/null
sleep 3
check "wrong code does not remove MBSI" test -f /Library/MBSI/lib/mbsi.jar
ANSWER=$(curl -s -H 'Content-Type: application/json' --data-binary "{\"code\":\"$CODE\"}" http://127.0.0.1:8788/local/uninstall)
answer_ok() { echo "$ANSWER" | grep -q '"ok":true'; }
check "right code is accepted" answer_ok
check "MBSI folder removed" wait_for 60 not test -e /Library/MBSI
check "agent daemon removed" wait_for 30 not test -e /Library/LaunchDaemons/uz.mbsi.agent.plist
check "helper agent removed" not test -e /Library/LaunchAgents/uz.mbsi.helper.plist
check "MBSI's browser policies removed" not test -e "/Library/Managed Preferences/.mbsi-com.google.Chrome"
check "no MBSI process left" wait_for 30 not running "mbsi.jar --"

kill "$SERVER" 2>/dev/null
TOTAL=$((PASS + FAIL))
PERCENT=$((PASS * 100 / TOTAL))
REPORT="### MBSI on a real Mac: $PASS of $TOTAL checks passed ($PERCENT%)

$(sw_vers -productName) $(sw_vers -productVersion), $(uname -m)

| | Check |
|---|---|
$ROWS"
if [ "$FAIL" -gt 0 ]; then
    REPORT+="
<details><summary>Agent log (last 60 lines)</summary>

\`\`\`
$(sudo tail -n 60 /var/log/mbsi-agent.log 2>/dev/null | mask)
\`\`\`
</details>
<details><summary>Server log (last 30 lines)</summary>

\`\`\`
$(tail -n 30 "$WORK/server.log" | mask)
\`\`\`
</details>"
fi
echo "$REPORT"
[ -n "${GITHUB_STEP_SUMMARY:-}" ] && echo "$REPORT" >>"$GITHUB_STEP_SUMMARY"
[ -n "${GITHUB_ACTIONS:-}" ] && echo "::notice title=MBSI on a real Mac::$PASS of $TOTAL checks passed ($PERCENT%)"
if [ "$FAIL" -gt 0 ]; then
    sudo tail -n 40 /var/log/mbsi-agent.log 2>/dev/null | mask | annotate warning "Agent log"
    tail -n 25 "$WORK/server.log" | mask | annotate warning "Server log"
fi
[ "$FAIL" -eq 0 ]
