#!/bin/bash
# For the iPhone simulator test on GitHub's Mac: builds MBSI, runs it on 127.0.0.1:8799 with
# https://127.0.0.1:8443 in front (a test certificate the simulator is told to trust), adds a
# student and an iPhone, and saves the install link for the UI test. Every password here is
# random and lives only for this run.
set -euo pipefail
cd "$(dirname "$0")"
WORK=${RUNNER_TEMP:-/tmp}/mbsi-ios
rm -rf "$WORK" && mkdir -p "$WORK/classes/web" "$WORK/data"
javac --release 17 -encoding UTF-8 -nowarn -d "$WORK/classes" ../pc-admin/*.java
cp ../pc-admin/admin.html ../pc-admin/user.html ../pc-admin/logo.png ../pc-admin/favicon.ico "$WORK/classes/web/"
javac -d "$WORK" TlsProxy.java

KP=$(openssl rand -hex 12)
keytool -genkeypair -alias mbsi -keyalg RSA -keysize 2048 -validity 3 -dname CN=127.0.0.1 \
    -ext SAN=ip:127.0.0.1,dns:localhost -ext BC:c=ca:true -ext KU=digitalSignature,keyCertSign,keyEncipherment \
    -ext EKU=serverAuth -storetype PKCS12 -keystore "$WORK/tls.p12" -storepass "$KP" -keypass "$KP" >/dev/null 2>&1
keytool -exportcert -rfc -alias mbsi -keystore "$WORK/tls.p12" -storepass "$KP" >"$WORK/tls.pem"

ADMIN_PW=$(openssl rand -hex 16)
(cd "$WORK/data" && CURBOX_DATA_DIR="$WORK/data" CURBOX_PORT=8799 CURBOX_NO_WINDOW=1 CURBOX_ADMIN_USER=admin \
    CURBOX_ADMIN_PASSWORD="$ADMIN_PW" CURBOX_PUBLIC_URL=https://127.0.0.1:8443 \
    nohup java -Djava.awt.headless=true -cp "$WORK/classes" CurboxAdmin >"$WORK/server.log" 2>&1 &)
(nohup java -cp "$WORK" TlsProxy "$WORK/tls.p12" "$KP" >"$WORK/proxy.log" 2>&1 &)
for _ in $(seq 60); do curl -sf -o /dev/null http://127.0.0.1:8799/ && break; sleep 1; done
for _ in $(seq 30); do curl -sfk -o /dev/null https://127.0.0.1:8443/ && break; sleep 1; done

C="$WORK/cookies"
j() { curl -sf -b "$C" -c "$C" -H 'Content-Type: application/json' --data-binary "$2" "http://127.0.0.1:8799$1"; }
j /api/admin/login "{\"username\":\"admin\",\"password\":\"$ADMIN_PW\"}" >/dev/null
j /api/admin/users/add '{"username":"simtest","fullName":"Sim Test","group":"CI"}' >/dev/null
R=$(j /api/admin/ios/add '{"username":"simtest","name":"Simulator iPhone"}')
URL=$(echo "$R" | python3 -c 'import json,sys; print(json.load(sys.stdin)["url"])')
ID=$(echo "$R" | python3 -c 'import json,sys; print(json.load(sys.stdin)["deviceId"])')
j /api/admin/rules "{\"deviceId\":\"$ID\",\"blockedSites\":[\"youtube.com\"]}" >/dev/null

curl -sfk "$URL" -o "$WORK/MBSI.mobileconfig"
plutil -lint "$WORK/MBSI.mobileconfig"
echo "::notice title=iPhone profile::The server made a valid profile (plutil -lint passed)."
{
    echo "MBSI_WORK=$WORK"
    echo "MBSI_PROFILE_URL=$URL"
    echo "MBSI_DEVICE=$ID"
} >>"${GITHUB_ENV:-/dev/null}"
echo "Profile link: $URL"
