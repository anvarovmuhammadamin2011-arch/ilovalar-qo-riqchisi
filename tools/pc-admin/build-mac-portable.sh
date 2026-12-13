#!/usr/bin/env bash
# Builds dist/mbsi-mac.tar.gz: the MBSI computer app for macOS 12 or newer, Apple Silicon and
# Intel. It runs on its own Java 17 in /Library/MBSI/jre, which install.sh downloads from
# Eclipse Adoptium and checks against its published SHA-256 (or takes from a jre-<arch>.tar.gz
# put next to install.sh, for Macs without internet). Needs only a JDK 17+ here, so it builds
# on macOS, on Linux or in Git Bash on Windows:
#     bash build-mac-portable.sh
# On the Mac, in Terminal: tar xzf mbsi-mac.tar.gz && sudo bash mbsi/install.sh
set -euo pipefail
cd "$(dirname "$0")"

VERSION="3.7.0"
JDK="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
for tool in javac java jar; do
    [ -x "$JDK/bin/$tool" ] || [ -x "$JDK/bin/$tool.exe" ] || { echo "No $tool in $JDK/bin. Install JDK 17+ or set JAVA_HOME." >&2; exit 1; }
done

OUT=build/mac
rm -rf "$OUT" && mkdir -p "$OUT/classes/web" "$OUT/mbsi/bin" "$OUT/mbsi/lib" "$OUT/mbsi/share" dist
echo "Compiling..."
"$JDK/bin/javac" --release 17 -encoding UTF-8 -nowarn -d "$OUT/classes" ./*.java
"$JDK/bin/java" -cp "$OUT/classes" PcSelfTest
cp admin.html agent.html user.html logo.png favicon.ico "$OUT/classes/web/"
"$JDK/bin/jar" --create --file "$OUT/mbsi/lib/mbsi.jar" --main-class CurboxAdmin -C "$OUT/classes" .
cp logo.png "$OUT/mbsi/share/mbsi.png"
printf '%s\n' "$VERSION" > "$OUT/mbsi/VERSION"

# The command every part runs (daemon, helper, Terminal). jpackage.app-path tells the app where it is.
cat > "$OUT/mbsi/bin/mbsi" <<'EOF'
#!/bin/sh
# MBSI for macOS: the app on its own Java in /Library/MBSI/jre.
JAVA=/Library/MBSI/jre/Contents/Home/bin/java
if [ ! -x "$JAVA" ]; then
    HOME_17=$(/usr/libexec/java_home -v 17+ 2>/dev/null) && JAVA="$HOME_17/bin/java"
fi
# The agent and the helper stay out of the Dock; windows still show.
case "$1" in
    --agent|--helper) UI=-Dapple.awt.UIElement=true ;;
    *) UI=-Dapple.awt.application.name=MBSI ;;
esac
exec "$JAVA" -Djpackage.app-path=/Library/MBSI/bin/mbsi "$UI" -Xmx256m -jar /Library/MBSI/lib/mbsi.jar "$@"
EOF

cat > "$OUT/mbsi/install.sh" <<'EOF'
#!/bin/bash
# MBSI for macOS 12 or newer: sudo bash install.sh
# Installs or updates /Library/MBSI. A Mac that was linked stays linked. With mbsi-link.txt
# from the admin panel next to this file, the Mac links itself.
set -e
cd "$(dirname "$0")"
if [ "$(uname)" != Darwin ]; then
    echo "Bu paket faqat Mac uchun."
    exit 1
fi
if [ "$(id -u)" != 0 ]; then
    echo "Administrator kerak. Bunday ishga tushiring: sudo bash install.sh"
    exit 1
fi
MAJOR=$(sw_vers -productVersion | cut -d. -f1)
if [ "$MAJOR" -lt 12 ]; then
    echo "MBSI uchun macOS 12 (Monterey) yoki yangisi kerak."
    exit 1
fi
case "$(uname -m)" in
    arm64) ARCH=aarch64 ;;
    x86_64) ARCH=x64 ;;
    *) echo "Bu Mac protsessori qo'llab-quvvatlanmaydi: $(uname -m)"; exit 1 ;;
esac

ROOT=/Library/MBSI
AGENT_PLIST=/Library/LaunchDaemons/uz.mbsi.agent.plist
HELPER_PLIST=/Library/LaunchAgents/uz.mbsi.helper.plist

# An update: a linked Mac locks MBSI against deleting (chflags schg).
chflags -R noschg "$ROOT" 2>/dev/null || true
chflags noschg "$AGENT_PLIST" "$HELPER_PLIST" 2>/dev/null || true
mkdir -p "$ROOT/bin" "$ROOT/lib" "$ROOT/share" /usr/local/bin

java_ok() {
    [ -x "$ROOT/jre/Contents/Home/bin/java" ] && "$ROOT/jre/Contents/Home/bin/java" -version >/dev/null 2>&1
}
if ! java_ok; then
    TMP=$(mktemp -d)
    trap 'rm -rf "$TMP"' EXIT
    if [ -f "jre-$ARCH.tar.gz" ]; then
        echo "Java shu papkadan olinmoqda..."
        cp "jre-$ARCH.tar.gz" "$TMP/jre.tar.gz"
    else
        echo "Java 17 yuklab olinmoqda (Eclipse Adoptium)..."
        API="https://api.adoptium.net/v3/assets/latest/17/hotspot?architecture=$ARCH&image_type=jre&os=mac&vendor=eclipse"
        curl -fsSL "$API" -o "$TMP/assets.json" || { echo "Internetga ulanib bo'lmadi. Internetni tekshiring yoki jre-$ARCH.tar.gz ni shu papkaga qo'ying."; exit 1; }
        LINK=$(plutil -extract 0.binary.package.link raw -o - "$TMP/assets.json")
        SUM=$(plutil -extract 0.binary.package.checksum raw -o - "$TMP/assets.json")
        case "$LINK" in https://github.com/adoptium/*) ;; *) echo "Java manzili kutilmagan: $LINK"; exit 1 ;; esac
        curl -fsSL "$LINK" -o "$TMP/jre.tar.gz"
        GOT=$(shasum -a 256 "$TMP/jre.tar.gz" | cut -d' ' -f1)
        if [ "$GOT" != "$SUM" ]; then
            echo "Yuklangan Java tekshiruvdan o'tmadi (SHA-256 mos emas). Qayta urinib ko'ring."
            exit 1
        fi
    fi
    mkdir -p "$TMP/x"
    tar xzf "$TMP/jre.tar.gz" -C "$TMP/x"
    HOME_DIR=$(find "$TMP/x" -maxdepth 4 -type d -path '*/Contents/Home' | head -n 1)
    [ -n "$HOME_DIR" ] || { echo "Java arxivi noto'g'ri."; exit 1; }
    rm -rf "$ROOT/jre"
    mv "$(dirname "$(dirname "$HOME_DIR")")" "$ROOT/jre"
    java_ok || { echo "Java ishga tushmadi."; exit 1; }
fi

install -m 0644 lib/mbsi.jar "$ROOT/lib/mbsi.jar"
install -m 0755 bin/mbsi "$ROOT/bin/mbsi"
install -m 0644 VERSION "$ROOT/VERSION"
install -m 0644 share/mbsi.png "$ROOT/share/mbsi.png"
chown -R root:wheel "$ROOT"
chmod -R go-w "$ROOT"
# Downloaded with a browser: macOS would ask about each file the first time it runs.
xattr -dr com.apple.quarantine "$ROOT" 2>/dev/null || true
ln -sf "$ROOT/bin/mbsi" /usr/local/bin/mbsi

# The helper in every user's session (counts use, shows the teacher's messages); the agent
# also starts it in sessions that were open before.
cat > "$HELPER_PLIST" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key>
  <string>uz.mbsi.helper</string>
  <key>ProgramArguments</key>
  <array>
    <string>/Library/MBSI/bin/mbsi</string>
    <string>--helper</string>
  </array>
  <key>RunAtLoad</key>
  <true/>
  <key>LimitLoadToSessionType</key>
  <string>Aqua</string>
  <key>ProcessType</key>
  <string>Interactive</string>
</dict>
</plist>
PLIST
chown root:wheel "$HELPER_PLIST"
chmod 0644 "$HELPER_PLIST"

# A linked Mac's agent moves to this version.
"$ROOT/bin/mbsi" --reinstall-agent || true

if [ -f mbsi-link.txt ]; then
    echo "Mac o'qituvchi paneliga ulanmoqda..."
    if "$ROOT/bin/mbsi" --link-file "$PWD/mbsi-link.txt"; then
        echo "Tayyor: Mac ulandi va himoya yoqildi."
        exit 0
    fi
    echo "mbsi-link.txt bilan ulab bo'lmadi. Qo'lda ulang: sudo mbsi --link"
    exit 1
fi
if launchctl print system/uz.mbsi.agent >/dev/null 2>&1; then
    echo "MBSI yangilandi. Mac ulangan holda qoldi."
else
    echo "MBSI o'rnatildi. Mac'ni ulash: sudo mbsi --link"
fi
EOF

cat > "$OUT/mbsi/O'QING.txt" <<'EOF'
MBSI - Mac uchun (macOS 12 Monterey va yangi; Apple Silicon va Intel)

O'rnatish (Terminal ilovasida):
    cd ~/Downloads
    tar xzf mbsi-mac.tar.gz
    sudo bash mbsi/install.sh
    sudo mbsi --link            (o'quvchi login va paroli bilan ulash)

install.sh Java 17 ni Eclipse Adoptium'dan yuklab oladi (internet kerak). Internetsiz Mac uchun
jre-aarch64.tar.gz (Apple Silicon) yoki jre-x64.tar.gz (Intel) ni mbsi/ papkasiga qo'ying.

Admin paneldan olingan mbsi-link.txt ni mbsi/ papkasiga qo'ysangiz,
install.sh Mac'ni o'zi ulaydi.

Muhim:
  - O'quvchi hisobi "Standard" bo'lsin, "Administrator" emas: admin MBSI'ni to'xtata oladi.
  - Jonli ekran uchun: System Settings -> Privacy & Security -> Screen Recording -> java ni yoqing.
  - Safari'da iCloud Private Relay sayt bloklarini chetlab o'tishi mumkin: uni o'chiring
    yoki Safari'ni bloklang.
  - "Erase All Content and Settings" va macOS o'rnatuvchilari admin kodisiz yopiladi.
    Recovery (yoqilganda tugmani bosib turish) ni dastur to'xtata olmaydi: Apple Silicon'da
    u admin parolini so'raydi, Intel'da firmware parol qo'ying.

O'chirish faqat admin kodi bilan, Terminalda: mbsi --uninstall
EOF

# The tar entries get Unix rights here, whatever the file system the build ran on. GNU tar
# (Linux, Git Bash) sets them itself; the Mac's bsdtar takes them from the files.
chmod 0755 "$OUT/mbsi/bin/mbsi" "$OUT/mbsi/install.sh"
chmod -R u+rwX,go+rX,go-w "$OUT/mbsi"
if tar --version 2>/dev/null | grep -q 'GNU tar'; then
    tar --owner=0 --group=0 --mode='u+rwX,go+rX,go-w' -czf dist/mbsi-mac.tar.gz -C "$OUT" mbsi
else
    tar --uid 0 --gid 0 --uname root --gname wheel -czf dist/mbsi-mac.tar.gz -C "$OUT" mbsi
fi
echo "Built dist/mbsi-mac.tar.gz ($VERSION)"
