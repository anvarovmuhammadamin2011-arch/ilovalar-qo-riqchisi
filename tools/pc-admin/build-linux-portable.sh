#!/usr/bin/env bash
# Builds dist/mbsi-linux.tar.gz: the MBSI computer app for any Linux with systemd, made for
# Omarchy (Arch, Hyprland) and also Arch, Fedora, Ubuntu and Debian. It runs on the computer's
# own Java 17 or newer, which install.sh installs with the system's package manager if missing.
# Needs only a JDK 17+ here, so it builds on Linux or in Git Bash on Windows:
#     bash build-linux-portable.sh
# On the computer: tar xzf mbsi-linux.tar.gz && sudo bash mbsi/install.sh
set -euo pipefail
cd "$(dirname "$0")"

VERSION="3.7.0"
JDK="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
for tool in javac java jar; do
    [ -x "$JDK/bin/$tool" ] || [ -x "$JDK/bin/$tool.exe" ] || { echo "No $tool in $JDK/bin. Install JDK 17+ or set JAVA_HOME." >&2; exit 1; }
done

OUT=build/portable
rm -rf "$OUT" && mkdir -p "$OUT/classes/web" "$OUT/mbsi/bin" "$OUT/mbsi/lib" "$OUT/mbsi/share" dist
echo "Compiling..."
"$JDK/bin/javac" --release 17 -encoding UTF-8 -nowarn -d "$OUT/classes" ./*.java
"$JDK/bin/java" -cp "$OUT/classes" PcSelfTest
cp admin.html agent.html user.html logo.png favicon.ico "$OUT/classes/web/"
"$JDK/bin/jar" --create --file "$OUT/mbsi/lib/mbsi.jar" --main-class CurboxAdmin -C "$OUT/classes" .
cp logo.png "$OUT/mbsi/share/mbsi.png"
printf '%s\n' "$VERSION" > "$OUT/mbsi/VERSION"

# The command every part runs (service, helper, menu). jpackage.app-path tells the app where it is.
cat > "$OUT/mbsi/bin/mbsi" <<'EOF'
#!/bin/sh
# MBSI for Linux: the app on this computer's Java (17 or newer).
JAVA=java
[ -x /usr/lib/jvm/default/bin/java ] && JAVA=/usr/lib/jvm/default/bin/java
exec "$JAVA" -Djpackage.app-path=/opt/mbsi/bin/mbsi -Xmx256m -jar /opt/mbsi/lib/mbsi.jar "$@"
EOF

cat > "$OUT/mbsi/install.sh" <<'EOF'
#!/bin/bash
# MBSI for Linux (Omarchy, Arch, Fedora, Ubuntu, Debian): sudo bash install.sh
# Installs or updates /opt/mbsi. A computer that was linked stays linked. With mbsi-link.txt
# from the admin panel next to this file, the computer links itself.
set -e
cd "$(dirname "$(readlink -f "$0")")"
if [ "$(id -u)" != 0 ]; then
    echo "Administrator kerak. Bunday ishga tushiring: sudo bash install.sh"
    exit 1
fi
command -v systemctl >/dev/null 2>&1 || { echo "Bu Linuxda systemd yo'q: MBSI ishlay olmaydi."; exit 1; }

# Java 17 or newer with its desktop part (the helper shows the teacher's messages).
java_ok() {
    local j v
    j=$(command -v java 2>/dev/null) || return 1
    v=$("$j" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.specification.version = \([0-9][0-9]*\).*/\1/p')
    [ -n "$v" ] && [ "$v" -ge 17 ] || return 1
    [ -n "$(find "$(dirname "$(readlink -f "$j")")/.." -name 'libawt_xawt.so' -print -quit 2>/dev/null)" ]
}
if ! java_ok; then
    echo "Java o'rnatilmoqda..."
    if command -v pacman >/dev/null 2>&1; then
        pacman -S --needed --noconfirm jre-openjdk
    elif command -v apt-get >/dev/null 2>&1; then
        apt-get update && apt-get install -y openjdk-17-jre
    elif command -v dnf >/dev/null 2>&1; then
        dnf install -y java-17-openjdk
    elif command -v zypper >/dev/null 2>&1; then
        zypper --non-interactive install java-17-openjdk
    fi
    java_ok || { echo "Java 17 yoki yangisini o'rnatib bo'lmadi. Uni o'rnatib, qayta urinib ko'ring."; exit 1; }
fi

# An update: a linked computer locks MBSI against deleting (chattr +i).
chattr -R -i /opt/mbsi 2>/dev/null || true
chattr -i /etc/systemd/system/mbsi-agent.service /etc/xdg/autostart/mbsi-helper.desktop 2>/dev/null || true

mkdir -p /opt/mbsi/bin /opt/mbsi/lib /etc/xdg/autostart /usr/share/applications /usr/share/pixmaps
install -m 0644 lib/mbsi.jar /opt/mbsi/lib/mbsi.jar
install -m 0755 bin/mbsi /opt/mbsi/bin/mbsi
install -m 0644 VERSION /opt/mbsi/VERSION
install -m 0644 share/mbsi.png /usr/share/pixmaps/mbsi.png
ln -sf /opt/mbsi/bin/mbsi /usr/bin/mbsi

# The helper in every desktop session (Hyprland with uwsm, GNOME, KDE, XFCE): counts use,
# shows the teacher's messages. The agent also starts it when it goes quiet.
cat > /etc/xdg/autostart/mbsi-helper.desktop <<'DESKTOP'
[Desktop Entry]
Type=Application
Name=MBSI yordamchi
Comment=O‘qituvchi xabarlari va foydalanish vaqti
Exec=/opt/mbsi/bin/mbsi --helper
NoDisplay=true
X-GNOME-Autostart-enabled=true
DESKTOP

cat > /usr/share/applications/mbsi.desktop <<'DESKTOP'
[Desktop Entry]
Type=Application
Name=MBSI
Comment=Kompyuter himoyasi holati
Exec=/opt/mbsi/bin/mbsi
Icon=mbsi
Categories=Utility;
Actions=uninstall;

[Desktop Action uninstall]
Name=MBSI ni o‘chirish (admin kodi bilan)
Exec=/opt/mbsi/bin/mbsi --uninstall
DESKTOP

# A linked computer's agent moves to this version.
/opt/mbsi/bin/mbsi --reinstall-agent || true

if [ -f mbsi-link.txt ]; then
    echo "Kompyuter o'qituvchi paneliga ulanmoqda..."
    if /opt/mbsi/bin/mbsi --link-file "$PWD/mbsi-link.txt"; then
        echo "Tayyor: kompyuter ulandi va himoya yoqildi."
        exit 0
    fi
    echo "mbsi-link.txt bilan ulab bo'lmadi. Qo'lda ulang: sudo mbsi --link"
    exit 1
fi
if systemctl is-enabled --quiet mbsi-agent 2>/dev/null; then
    echo "MBSI yangilandi. Kompyuter ulangan holda qoldi."
else
    echo "MBSI o'rnatildi. Kompyuterni ulash: sudo mbsi --link"
fi
EOF

cat > "$OUT/mbsi/O'QING.txt" <<'EOF'
MBSI - Linux uchun (Omarchy, Arch, Fedora, Ubuntu, Debian)

O'rnatish (terminalda, shu papka turgan joyda):
    tar xzf mbsi-linux.tar.gz
    sudo bash mbsi/install.sh
    sudo mbsi --link            (o'quvchi login va paroli bilan ulash)

Admin paneldan olingan mbsi-link.txt ni mbsi/ papkasiga qo'ysangiz,
install.sh kompyuterni o'zi ulaydi.

O'chirish faqat admin kodi bilan: menyudagi MBSI -> "MBSI ni o'chirish",
yoki terminalda: mbsi --uninstall
EOF

# The tar entries get Unix rights here, whatever the file system the build ran on.
tar --owner=0 --group=0 --mode='u+rwX,go+rX,go-w' -czf dist/mbsi-linux.tar.gz -C "$OUT" mbsi
echo "Built dist/mbsi-linux.tar.gz ($VERSION)"
