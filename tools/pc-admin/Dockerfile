# MBSI server in a container, for Render (see render.yaml at the repository root).
# Build context: tools/pc-admin. Works the same on any host that runs Docker.
FROM eclipse-temurin:17-jdk AS build
WORKDIR /src
COPY *.java admin.html agent.html user.html logo.png favicon.ico ./
RUN mkdir -p classes/web \
 && javac --release 17 -encoding UTF-8 -d classes *.java \
 && java -cp classes PcSelfTest \
 && cp admin.html agent.html user.html logo.png favicon.ico classes/web/ \
 && jar --create --file mbsi-server.jar --main-class CurboxAdmin -C classes .

# The Linux computer app (mbsi_amd64.deb), built from the same code on every deploy, so the
# download is always the current version. A failure here only leaves the .deb out.
FROM eclipse-temurin:17-jdk AS linux
WORKDIR /src
COPY *.java admin.html agent.html user.html logo.png favicon.ico build-linux.sh build-linux-portable.sh build-mac-portable.sh ./
RUN (sed -i 's/\r$//' build-linux.sh && bash build-linux.sh) || echo "Linux package was not built"; mkdir -p dist
# For Omarchy, Arch and any Linux with systemd: the app on the computer's own Java.
RUN (sed -i 's/\r$//' build-linux-portable.sh && bash build-linux-portable.sh) || echo "Portable Linux package was not built"
# For Macs (macOS 12+): the same app; its install.sh fetches a checked Java on the Mac.
RUN (sed -i 's/\r$//' build-mac-portable.sh && bash build-mac-portable.sh) || echo "Mac package was not built"

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /src/mbsi-server.jar ./
COPY server/mbsi.apk ./mbsi.apk
# The Windows installer, served at /download/mbsi-pc.exe from the data folder.
COPY server/MBSI-PC-Setup.exe ./MBSI-PC-Setup.exe
# The Linux package, served at /download/mbsi.deb.
COPY --from=linux /src/dist/ ./linux/
# /data is the persistent disk: accounts, devices and rules live there.
ENV CURBOX_DATA_DIR=/data \
    CURBOX_NO_WINDOW=1 \
    CURBOX_BIND_ALL=1
CMD mkdir -p "$CURBOX_DATA_DIR/downloads" \
 && cp -f /app/mbsi.apk "$CURBOX_DATA_DIR/mbsi.apk" \
 && cp -f /app/MBSI-PC-Setup.exe "$CURBOX_DATA_DIR/downloads/MBSI-PC-Setup.exe" \
 && { cp -f /app/linux/mbsi_amd64.deb "$CURBOX_DATA_DIR/downloads/mbsi_amd64.deb" 2>/dev/null || true; } \
 && { cp -f /app/linux/mbsi-linux.tar.gz "$CURBOX_DATA_DIR/downloads/mbsi-linux.tar.gz" 2>/dev/null || true; } \
 && { cp -f /app/linux/mbsi-mac.tar.gz "$CURBOX_DATA_DIR/downloads/mbsi-mac.tar.gz" 2>/dev/null || true; } \
 && CURBOX_PORT="${PORT:-8787}" exec java -Djava.awt.headless=true -Xmx256m -jar /app/mbsi-server.jar
