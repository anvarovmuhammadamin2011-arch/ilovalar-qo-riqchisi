#!/usr/bin/env bash
# Builds the MBSI computer app for Ubuntu and Debian as dist/mbsi_amd64.deb.
# Run on Linux from tools/pc-admin: bash build-linux.sh
# Needs a JDK 17 or newer with jpackage (JAVA_HOME, or javac on PATH) and dpkg-deb.
#
# The package puts the app in /opt/mbsi with its own Java, "mbsi" on the PATH, and the helper
# in every desktop session's autostart. Linking is a separate step: sudo mbsi --link
set -euo pipefail
cd "$(dirname "$0")"

VERSION="3.7.0"
JDK="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
for tool in javac java jar jpackage; do
    [ -x "$JDK/bin/$tool" ] || { echo "No $tool in $JDK/bin. Install JDK 17+ or set JAVA_HOME." >&2; exit 1; }
done
command -v dpkg-deb >/dev/null || { echo "dpkg-deb is missing." >&2; exit 1; }
"$JDK/bin/java" -version 2>&1 | head -1

echo "Compiling..."
rm -rf build/linux && mkdir -p build/linux/classes/web build/linux/input dist
"$JDK/bin/javac" --release 17 -encoding UTF-8 -d build/linux/classes ./*.java
"$JDK/bin/java" -cp build/linux/classes PcSelfTest
cp admin.html agent.html user.html logo.png favicon.ico build/linux/classes/web/
"$JDK/bin/jar" --create --file build/linux/input/mbsi.jar --main-class CurboxAdmin -C build/linux/classes .

echo "Packaging the app with its own Java..."
# jdk.crypto.ec: modern TLS to the internet server.
"$JDK/bin/jpackage" \
    --type app-image \
    --name mbsi \
    --app-version "$VERSION" \
    --vendor MBSI \
    --description "MBSI: o'qituvchi boshqaradigan maktab kompyuteri" \
    --input build/linux/input \
    --main-jar mbsi.jar \
    --main-class CurboxAdmin \
    --add-modules java.base,java.desktop,jdk.httpserver,jdk.crypto.ec \
    --jlink-options "--strip-debug --no-man-pages --no-header-files --compress=2" \
    --dest build/linux/image

ROOT=build/linux/deb
mkdir -p "$ROOT/opt" "$ROOT/DEBIAN" "$ROOT/etc/xdg/autostart" "$ROOT/usr/share/applications" "$ROOT/usr/share/pixmaps" "$ROOT/usr/bin"
cp -a build/linux/image/mbsi "$ROOT/opt/mbsi"
ln -s /opt/mbsi/bin/mbsi "$ROOT/usr/bin/mbsi"
cp logo.png "$ROOT/usr/share/pixmaps/mbsi.png"

# The helper in every user's desktop session: counts use, shows the admin's messages.
cat > "$ROOT/etc/xdg/autostart/mbsi-helper.desktop" <<'EOF'
[Desktop Entry]
Type=Application
Name=MBSI yordamchi
Comment=O‘qituvchi xabarlari va foydalanish vaqti
Exec=/opt/mbsi/bin/mbsi --helper
NoDisplay=true
X-GNOME-Autostart-enabled=true
EOF

# The menu entry: on a linked computer it shows the protection status.
cat > "$ROOT/usr/share/applications/mbsi.desktop" <<'EOF'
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
EOF

SIZE=$(du -sk "$ROOT" | cut -f1)
cat > "$ROOT/DEBIAN/control" <<EOF
Package: mbsi
Version: $VERSION
Section: admin
Priority: optional
Architecture: amd64
Installed-Size: $SIZE
Depends: systemd, libc6, libx11-6, libxext6, libxrender1, libxtst6, libxi6, libfreetype6, fontconfig
Recommends: x11-utils, xprintidle, policykit-1 | polkitd
Maintainer: MBSI <noreply@example.invalid>
Description: MBSI school computer protection
 Applies the programs, websites, time limits and schedules a teacher sets in
 the MBSI admin panel, shows the teacher's messages and lets students ask for
 more time or for a new program. Link with: sudo mbsi --link
EOF

cat > "$ROOT/DEBIAN/postinst" <<'EOF'
#!/bin/sh
set -e
if [ "$1" = "configure" ]; then
    # A linked computer's agent moves to the new version; an unlinked one waits for "sudo mbsi --link".
    /opt/mbsi/bin/mbsi --reinstall-agent || true
    # Live view and time per program need Xorg: GNOME's sign in screen is told not to use Wayland.
    conf=/etc/gdm3/custom.conf
    if [ -f "$conf" ] && ! grep -Eq '^[[:space:]]*WaylandEnable[[:space:]]*=' "$conf"; then
        cp "$conf" "$conf.mbsi-backup"
        if grep -q '^\[daemon\]' "$conf"; then
            sed -i '/^\[daemon\]/a WaylandEnable=false' "$conf"
        else
            printf '\n[daemon]\nWaylandEnable=false\n' >> "$conf"
        fi
        echo "MBSI: ish stoli Xorg rejimiga o'tkazildi; kompyuterni qayta ishga tushiring."
    fi
    echo "MBSI o'rnatildi. Kompyuterni ulash: sudo mbsi --link"
fi
exit 0
EOF

cat > "$ROOT/DEBIAN/preinst" <<'EOF'
#!/bin/sh
# A linked computer locks MBSI against deleting (chattr +i); an update may replace it.
if [ "$1" = "upgrade" ] || [ "$1" = "install" ]; then
    chattr -R -i /opt/mbsi 2>/dev/null || true
    chattr -i /etc/systemd/system/mbsi-agent.service /etc/xdg/autostart/mbsi-helper.desktop 2>/dev/null || true
fi
exit 0
EOF

cat > "$ROOT/DEBIAN/prerm" <<'EOF'
#!/bin/sh
set -e
if [ "$1" = "remove" ] || [ "$1" = "purge" ]; then
    # Locked by a linked computer: only Uninstall with the admin's code (mbsi --uninstall) unlocks it.
    if lsattr -d /opt/mbsi/bin 2>/dev/null | cut -d' ' -f1 | grep -q i; then
        echo "MBSI admin boshqaruvida: uni faqat admin kodi bilan o'chirish mumkin (mbsi --uninstall)." >&2
        exit 1
    fi
    systemctl disable --now mbsi-agent >/dev/null 2>&1 || true
fi
exit 0
EOF

cat > "$ROOT/DEBIAN/postrm" <<'EOF'
#!/bin/sh
set -e
if [ "$1" = "remove" ] || [ "$1" = "purge" ]; then
    rm -f /etc/systemd/system/mbsi-agent.service
    systemctl daemon-reload >/dev/null 2>&1 || true
    # The agent's part of /etc/hosts goes with it, so no website stays blocked.
    if [ -f /etc/hosts ]; then
        sed -i '/^# >>> Curbox for PC: websites blocked by your admin/,/^# <<< Curbox for PC/d' /etc/hosts
    fi
fi
if [ "$1" = "purge" ]; then
    rm -rf /var/lib/mbsi
    if [ -f /etc/gdm3/custom.conf.mbsi-backup ]; then
        mv /etc/gdm3/custom.conf.mbsi-backup /etc/gdm3/custom.conf
    fi
fi
exit 0
EOF
chmod 0755 "$ROOT/DEBIAN/preinst" "$ROOT/DEBIAN/postinst" "$ROOT/DEBIAN/prerm" "$ROOT/DEBIAN/postrm"

dpkg-deb --root-owner-group --build "$ROOT" "dist/mbsi_amd64.deb"
echo "Built dist/mbsi_amd64.deb"
