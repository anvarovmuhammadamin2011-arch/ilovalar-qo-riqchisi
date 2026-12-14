# Curbox Admin (PC)

A small admin server for Windows (any OS with Java 17+ works). Phones running the
`full` flavor of Curbox link to it over the local WiFi. The admin can then see each
phone's apps and block apps and websites on it.

## Run

Double click `Start Curbox Admin.bat`. It finds a JDK (`JAVA_HOME`, then
`%USERPROFILE%\jdks\jdk-*`, then `PATH`), starts the server on port 8787 and opens
`http://localhost:8787`. Or, from this folder: `javac -d build/run *.java` then `java -cp build/run CurboxAdmin`.

A new data file starts with the admin account `admin` / `admin123` and one user
`anvarov` / `anvarov`. Change the admin password on the page (Admin account), and
add, delete or reset users under Users. Windows Firewall asks whether Java may use
the network the first time: allow it on **private** networks, or phones cannot
connect.

## Run on an internet server

Devices then connect from any WiFi or mobile data, not only the school WiFi. On a Linux
server with an HTTPS proxy (nginx) in front, from the `tools/pc-admin` folder:

    bash server/build.sh    # downloads a JDK 17 once into ~/mbsi/jdk, builds the jar
    bash server/start.sh    # serves on 127.0.0.1:$PORT; data lives in ~/mbsi/data

Settings, from the environment or a `.env` file next to `CurboxAdmin.java`:

- `CURBOX_PUBLIC_URL` (required): the HTTPS address, for example `https://mbsi.example.uz`.
- `CURBOX_ADMIN_PASSWORD`: the admin password for the very first start, 8 or more
  characters. In internet mode there is no `admin123` and no starting user.
- `PORT`: the port the proxy forwards to (default 8787).

In this mode the server listens on loopback only, marks the login cookie `Secure`, and
shows the public address and QR code on the admin page. `server/mbsi.apk` is copied to
the data folder at every start, so phones download the app from `/download/mbsi.apk`.
Phones and PCs type the address without `https://`: a domain name means HTTPS, while an
IP address still means the admin computer on the WiFi.

### On Render

`render.yaml` at the repository root is a Render Blueprint: Render builds
`tools/pc-admin/Dockerfile`, gives the service an https address (passed to the server as
`RENDER_EXTERNAL_URL`), and asks for `CURBOX_ADMIN_PASSWORD` when the Blueprint is created.
The data lives on a 1 GB persistent disk at `/data`, which needs a paid plan.

A device token the server does not know (for example after its data was lost) gets 409,
so devices keep their rules; only a device the admin removed gets 401 and lifts its blocks.

Every deploy also serves the computer apps from the server, always the current version:
`/download/mbsi-pc.exe` (the Windows installer committed as `server/MBSI-PC-Setup.exe`,
replace it after `build-windows.ps1`) and `/download/mbsi.deb` (built by the Dockerfile's
`linux` stage from the same code).

### Moving to another server

The Dockerfile runs on any host with Docker (Railway, Fly.io, a VPS): build context
`tools/pc-admin`, a persistent volume at `/data`, the port in `PORT`, and
`CURBOX_ADMIN_USER` / `CURBOX_ADMIN_PASSWORD` set as secrets. Then:

1. In the old admin panel, Settings → Backup: download the backup. Restore it in the new
   panel, so users, devices, rules and codes come along.
2. On the OLD server set `CURBOX_MOVED_TO=https://new-address` and redeploy. Every
   device that syncs there (Android 10+, PC 3.2.0+) is told the new address, checks
   that the new server accepts its key, and only then switches; nobody signs in again.
   If the new server does not answer yet, the device stays on the old one and tries
   again a minute later. The old panel's dashboard shows "Devices moved: N / M"; keep
   the old server running until it says it can be shut down (devices that are off move
   the next time they come online). Do not change rules on the old server meanwhile:
   the new one only has what the backup had.
3. Computers never show or ask for the server address. New installs use the server in
   `mbsi-link.txt` (downloaded from the new panel, so it already names the new server),
   or the built in default: build with the new address (`PcUser.defaultServerUrl()`
   for computers, `./gradlew :app:assembleFullRelease -PmbsiServer=https://new-address`
   for Android) and put the new `MBSI-PC-Setup.exe` and APK in `server/` so the new
   panel serves them.

## Share with other computers

`build-windows.ps1` also makes `dist\MBSI PC V3.exe`, a small installer window
(`MbsiInstaller.cs`, compiled with the C# compiler that ships with Windows) that holds
the app. It installs for the current Windows user without admin rights, into the same
folder as earlier versions, so data and the agent task keep working, and adds "MBSI PC"
shortcuts.

The exe is not code signed. A copy that came from a browser or a messenger carries the
"downloaded from the internet" mark, so SmartScreen shows "Windows protected your PC":
click "More info", then "Run anyway", or tick "Unblock" in the file's Properties. A copy
from a USB stick has no mark and opens without the warning. Only a paid code signing
certificate removes the warning everywhere.

## Link a phone

1. On the phone open Curbox and tap **User**.
2. Type the address shown on the admin page, then a user's login and password.
3. Accept the consent dialog, then turn on Curbox's accessibility permission.

Later sign ins on that phone only ask for the password and check it on the phone.
Tapping **Admin** on a phone opens this admin page inside the app.

The phone syncs every 10 seconds and reports its app list every 5 minutes. Blocks
are cached on the phone, so they keep working while the PC is off. Removing the
phone on the admin page lifts its blocks.

## Manage a computer

Install Curbox for PC on the computer to manage, pick **User**, type the admin
address, a login and its password, and accept the consent. Windows asks for admin
permission once; that registers the agent (`Curbox for PC.exe --agent`) as the task
"Curbox for PC Agent", which runs as SYSTEM at start up and serves its status page
on `127.0.0.1:8788`. The agent:

- syncs every 10 seconds and sends the programs found in every Start menu every
  10 minutes (`p` is the exe file name, for example `telegram.exe`);
- closes blocked programs every 2 seconds (Windows system processes and Curbox
  itself are never closed);
- blocks websites in its own marked part of the hosts file (`domain`, `www.` and
  `m.`). Only plain domains are written; paths like `youtube.com/shorts` only work on
  phones. Browsers with their own secure DNS may skip the hosts file;
- closes "Reset this PC" (`systemreset.exe`) and System Restore (`rstrui.exe`) within 2
  seconds, since both remove MBSI, sends the admin a `reset_blocked` alert and opens its page at
  `#reset`. The admin's six digit code (checked against the `releaseVerifier` hash from sync, 5
  tries, then 15 minutes locked) allows both for 15 minutes without removing MBSI. While linked
  it keeps the recovery environment off (`reagentc /disable`, only when `/info` says Enabled), so
  Shift+Restart has no reset either; the code's 15 minutes, unlinking and the uninstall turn it
  back on;
- lifts every block when the admin removes the computer.

Link data for the agent lives in `%ProgramData%\Curbox for PC`. The choice of
Admin or User is kept per Windows user in `%APPDATA%\Curbox for PC\mode.txt`; the
admin tray menu has "Change role". Test overrides: `CURBOX_PORT`,
`CURBOX_AGENT_PORT`, `CURBOX_SETUP_PORT`, `CURBOX_DATA_DIR`, `CURBOX_AGENT_DIR`,
`CURBOX_HOSTS_FILE`, `CURBOX_NO_WINDOW=1`.

## Install many computers from a USB drive

In the admin panel, **Add a computer** → **Install many computers from a USB drive**,
pick the user and how long the file works (1, 7 or 30 days), and download
`mbsi-link.txt`. Put it next to `MBSI-PC-Setup.exe` on the drive. On each computer
run the installer as an administrator: it sees the file, installs, then runs
`Curbox for PC.exe --link-file mbsi-link.txt`, which links the computer under its
own name to that user and turns protection on. Nothing is typed.

The file holds `server=` and `key=` lines. The server keeps only the key's SHA-256,
with its user, expiry and the number of computers it linked; **Cancel all** in the
same place stops every file at once, and computers already linked stay linked.
`--link-file` exits 0 when linked, 2 for a missing or broken file, 3 for an unknown or
expired key, 4 when the server cannot be reached and 5 when the agent could not be
installed. On Linux: `sudo mbsi --link-file mbsi-link.txt`.

## Manage a Linux computer (Ubuntu, Debian)

`bash build-linux.sh` on Linux (JDK 17+ with jpackage, `dpkg-deb`) makes
`dist/mbsi_amd64.deb`. On the computer to manage:

    sudo apt install ./mbsi_amd64.deb
    sudo mbsi --link

`--link` asks for the server address (Enter keeps the internet server), a login and
its password, then runs the agent as the systemd service `mbsi-agent` (root,
`Restart=always`). The agent keeps its link and usage in `/var/lib/mbsi`, readable
only by root, writes its marked part of `/etc/hosts`, finds programs in the
`.desktop` files of the system, snaps, flatpaks and every user, and matches running
programs by the file name of `/proc/<pid>/exe`. The helper starts from
`/etc/xdg/autostart/mbsi-helper.desktop` in each desktop session; the agent starts it
again with `systemd-run` when it goes quiet.

The window in front, idle time and live view need Xorg (`xprop`, `xprintidle` or
GNOME's idle monitor). The package sets `WaylandEnable=false` in
`/etc/gdm3/custom.conf` (kept as `custom.conf.mbsi-backup`); on desktops without
Xorg the agent still blocks programs and websites. Removing the package lifts the
blocks.

## Omarchy, Arch and other Linux

`bash build-linux-portable.sh` (JDK 17+; works in Git Bash on Windows too) makes
`dist/mbsi-linux.tar.gz`, served at `/download/mbsi-linux.tar.gz`. It runs on the
computer's own Java:

    tar xzf mbsi-linux.tar.gz
    sudo bash mbsi/install.sh
    sudo mbsi --link

`install.sh` installs Java 17+ with its desktop part if it is missing (`pacman -S
jre-openjdk`, apt, dnf or zypper), puts the app in `/opt/mbsi` and links
`/usr/bin/mbsi`. With `mbsi-link.txt` next to it, it links the computer. On Hyprland
(Omarchy) the helper reads the window in front with `hyprctl -j activewindow`,
counts the computer idle while `hyprlock` runs or logind's `IdleHint` is set, and
takes the live view with `grim`. The agent finds `WAYLAND_DISPLAY` and
`HYPRLAND_INSTANCE_SIGNATURE` in `/run/user/<uid>`. Hyprland, Waybar, Mako, Walker,
uwsm and the portals are never blocked.

## Mac (macOS 12 or newer)

`bash build-mac-portable.sh` (JDK 17+; works in Git Bash on Windows too) makes
`dist/mbsi-mac.tar.gz`, served at `/download/mbsi-mac.tar.gz`. In Terminal on the Mac:

    tar xzf mbsi-mac.tar.gz
    sudo bash mbsi/install.sh
    sudo mbsi --link

`install.sh` puts the app in `/Library/MBSI` with its own Java 17 in
`/Library/MBSI/jre`, downloaded from Eclipse Adoptium and checked against its published
SHA-256 (or taken from `jre-aarch64.tar.gz` / `jre-x64.tar.gz` next to it). The agent
is the launchd daemon `uz.mbsi.agent`; the helper is the launch agent `uz.mbsi.helper`
in every user's session. Programs are keyed by their app name ("google chrome" for all
of Google Chrome.app). Website blocks go in `/etc/hosts` and, for Chrome, Edge, Brave,
Yandex and Firefox, in `/Library/Managed Preferences` (a policy file MBSI did not write is
left alone). A linked Mac keeps the app and its launchd files `chflags schg` and closes
Erase Assistant ("Erase All Content and Settings") and the macOS installers without the
admin's code. Students must use Standard accounts. Live view needs Screen Recording for
`java`; Safari with iCloud Private Relay can skip `/etc/hosts`.

The workflow `.github/workflows/mac-pc.yml` builds the same package and `MBSI-Mac.pkg`
on a real Mac, installs it there and runs the self test with live Mac checks. Then
`test-mac-e2e.sh` links that Mac to a local server and checks blocks, lock, restart,
reset guard and removal; the share that passed shows as a notice on the run's page.

## iPhone and iPad

iOS lets no app close other apps or change the hosts file, so the server is the device's
own encrypted DNS instead (`IosDns.java`). Needs the server on the internet (https, like
Render). On a user, **Add iPhone or iPad** gives a link and QR code valid for 7 days; on
the iPhone it opens in Safari and offers a profile (`com.apple.dnsSettings.managed`) whose
DNS server is `/dns/<device token>` (DNS over HTTPS, RFC 8484). Blocked websites, from the
device's own rules, profiles, every-device websites and schedules, get `0.0.0.0`; all
other names go on to Cloudflare (or Google) and back. `mask.icloud.com` gets no address,
which turns iCloud Private Relay off so Safari cannot skip the blocks. The iPhone counts as
online while it looks names up (10 minutes). Website paths (`youtube.com/shorts`), apps,
time limits, messages and live view are not possible this way. On a personal iPhone the
student can delete the profile (the device then goes offline in the panel); on a
supervised iPad (Apple Configurator, Apple School Manager) it cannot be removed. iOS refuses
`ProhibitDisablement` in a profile installed by hand, so the profile leaves it out. A device
removed in the panel keeps resolving names, unfiltered, until its profile is deleted.

## Notes

- Plain HTTP on the local network only. Do not expose port 8787 to the internet.
- Data lives in `curbox-admin-data.json` next to the script (ignored by git).
- Website blocking relies on Curbox's website usage tracking, which reads the URL
  bar of supported browsers (`hardcoded/BrowserUrlBarIds.kt`).
- API: `POST /api/device/login`, `POST /api/device/sync` (header `X-Device-Token`)
  for phones; `/api/admin/*` for the page, behind the admin login.

## Security

What the server already does, so a scan report can be read against it:

- Every `/api/admin/*` route except `state`, `login` and `logout` calls `requireAdmin` and
  answers `401 {"error":"login_required"}` without a session. `state` says only
  `{"loggedIn":false}`.
- A login locks after 5 wrong tries and answers `429` with `retryAfter`
  (`CURBOX_LOCKOUT_SEC`, 300 s; the release code uses `CURBOX_RELEASE_LOCKOUT_SEC`).
  This covers `/api/admin/login`, `/api/device/login` and `/api/device/release`.
- Sessions are 24 random bytes kept in memory. There is no JWT, so a token cannot be
  forged or replayed after a restart. The cookie is `HttpOnly; SameSite=Strict`, plus
  `Secure` in internet mode.
- Passwords and the release code are PBKDF2-HMAC-SHA256, 210 000 rounds.
- Every answer carries `X-Content-Type-Options`, `X-Frame-Options`, `Referrer-Policy` and
  a content security policy. Internet mode adds `Strict-Transport-Security`; plain WiFi
  does not, since a browser ignores it over http.
- Errors are short codes such as `{"error":"server_error"}`. A stack trace goes to the
  console log only.
- `admin.html`, `user.html` and `agent.html` never use `innerHTML`, `eval` or
  `document.write`: server data goes in with `textContent`, so a device name cannot
  inject script.
- There is no SQL: the data is one JSON file, so injection findings do not apply.
- `PcSelfTest` checks the headers and the lockout, so `java -cp build/classes PcSelfTest`
  fails if a change weakens either one.

## Usage and reports

- Phones add `"usage": [{"date","totalMs","apps":[{"p","ms"}]}]` for today and
  yesterday to a sync at most every 5 minutes. The numbers use the same filters as
  the phone's Usage tab.
- On a managed computer the SYSTEM agent cannot see the window in front, so a small
  helper (`Curbox for PC.exe --tracker`) starts at every Windows sign in (the agent
  adds it to `HKLM\...\Run`). Every 5 seconds it counts the program in front, skips
  time with no keyboard or mouse use for 2 minutes, and saves once a minute to
  `%ProgramData%\Curbox for PC\usage\<user>.json`. The agent sends only days the
  helper measured. The helper needs read access to the install folder, so on a PC
  with several Windows accounts it may only run for the account that installed it.
- The server keeps 35 days per device in `usage\usage-<deviceId>.json` next to the
  data file. Device totals and app totals are stored apart and never added together.
- `GET /api/admin/usage?from=&to=&device=&user=` (at most 92 days) feeds the
  dashboard and the Reports page; `GET /api/admin/usage.csv` with the same filters
  downloads a UTF-8 CSV for Excel, and `GET /api/admin/usage.xlsx` downloads the
  same report as an Excel workbook (summary, users, devices, apps, and one row per
  device, day and app). A report needs no printing: the workbook keeps the numbers
  as numbers, so they can be sorted, added up and charted.

## Daily limits and schedules

- Per device: `dailyLimitMinutes` (0 = none), `warningMinutes` (default 60, 30, 10)
  and up to 20 `schedules` ({id, name, days 1 = Monday to 7, start, end "HH:MM" in
  the device's local time, an end before the start runs past midnight, blockApps,
  blockSites, blockAllApps, enabled}). All are added to the sync response.
- `POST /api/admin/limits` ({deviceIds or all, dailyLimitMinutes and/or
  warningMinutes}), `POST /api/admin/schedules/save` (one device's whole list) and
  `POST /api/admin/schedules/add` ({deviceIds or all, schedule}).
- Each device gets a rules version on every change. Devices send the version they
  last received in their next sync, and the panel shows "Received" or "Waiting for
  the device".
- Phones: the limit counts the same use as the Usage tab; warnings fire once per
  threshold per day; at the limit, or in a "block all apps" schedule, everything is
  blocked except Curbox, the home screen, keyboard, calls, emergency, alarms and
  settings. Rules are checked every 30 seconds and when they change.
- Computers: schedules close programs and rewrite the hosts section at their start
  and end (checked every 30 seconds). "Block all" means every Start menu program.
  The daily limit only works where the usage helper runs; computers show no
  warnings.

## Groups, profiles and approval

- Groups (`POST /api/admin/groups/save`, the whole list) hold devices; a device can
  be in several groups.
- Profiles (`POST /api/admin/profiles/save`, the whole list) hold apps (each named
  once with its Android packages and Windows programs; a small built in list covers
  common apps), websites, an allow list (phones only), a daily limit, and either
  "always" or time windows. A profile is given to devices, users or groups.
- The effective rules of a device: blocks are its own rules plus every profile it
  gets; the daily limit is the smallest one set; schedules are all enabled ones;
  where a site is both allowed and blocked, blocked wins. The panel shows each rule
  with its source, like "Study Mode via group Class 8A". The sync response carries
  the effective rules, and their hash bumps the device's rules version when a
  profile or group changes.
- "Approve new devices" (Settings, off by default): a device that signs in for the
  first time gets `"pending": true` and no rules until the admin approves it on the
  Dashboard. Phones show "Waiting for your admin"; computers show it on their
  status page.

## Protection, notifications, settings and language

- Release code: five wrong tries lock that device out for 15 minutes
  (`CURBOX_RELEASE_LOCKOUT_SEC`). The panel shows the date it was set. The sync
  response carries `releaseVerifier` (the PBKDF2 hash, never the code): a phone can
  turn on uninstall protection that only the admin's code turns off (Protection
  screen, needs Android's device admin consent).
- Managed computers: the status page has "Leave management" (the admin's computer
  checks the code); choosing Admin in setup is refused while the computer is linked.
  A Windows administrator account can still stop the agent.
- Uninstall only with the release code (3.3.0). While linked, the agent denies
  INTERACTIVE (everyone signed in at the computer, elevated administrators too)
  deleting or writing in the install folder and `%ProgramData%\Curbox for PC`; the
  SYSTEM agent lacks that group, so it still writes. Apps & features lists
  "MBSI PC" (`HKLM\...\Uninstall\MBSI PC`, `"Curbox for PC.exe" --uninstall`), which
  opens the status page's Uninstall card. The code goes to `/api/device/release`;
  on success the agent unlinks, lifts the lock and starts the one-shot SYSTEM task
  "MBSI Remove" (its script is in the task, not in a file), which waits for the agent
  to exit and removes the tasks, Run value, folders, shortcuts and the Uninstall
  key. An unlinked computer uninstalls without a code (`--uninstall-now`, elevated).
  The installer lifts the lock before updating, so 3.3 updates itself; an older
  installer cannot update a locked 3.3. On Linux the same is `chattr +i` on
  `/opt/mbsi`, the service and the autostart file, and removal runs through
  `systemd-run`. A Windows administrator or a sudo user can still take the folder
  back by hand (`icacls`, `chattr -i`): students should use standard accounts.
- Devices send a small `protection` report (service, permissions, uninstall
  protection, device owner; for computers the agent, usage helper and hosts file)
  shown on each device's Protection tab, and `failedSyncs` after failed tries.
- Notifications (the bell): new device or approval request, offline for over
  10 minutes (`CURBOX_OFFLINE_ALERT_SEC`), new app, daily limit reached, and many
  failed syncs. Each type can be turned off or also shown as a Windows message.
- Settings: start with Windows (installed app only), backup download
  (`/api/admin/backup`, holds password hashes) and restore (`/api/admin/restore`;
  the old file is kept as `curbox-admin-data.before-restore.json`).
- admin.html and user.html speak English and Uzbek: an inline dictionary follows
  the browser language, and a button switches it.

## Admin agent (AI)

The panel's **AI agent** button opens the agent page (`/agent`) in its own window. Write a
command in Uzbek, English or Russian ("most used apps today", "block Telegram on this phone",
"offline devices") and the agent runs it: reports read the same usage data, blocking uses the
same rules and activity log as the panel buttons.

With `OPENROUTER_API_KEY` set in the server environment (never in this repo) the agent talks
to OpenRouter and chooses its tools itself: model `OPENROUTER_MODEL` (default
`meta/muse-ember-1.1:free`), address `OPENROUTER_BASE_URL` (default
`https://openrouter.ai/api/v1`). On Render: dashboard, service mbsi-server, Environment, add
`OPENROUTER_API_KEY`, then redeploy. Without a key the built in phrase agent answers the
common commands on its own.

## Rules, activity log and release code

- Website rules are checked on the server: lowercase, no scheme, no `www.`, and
  only `domain` or `domain/path`. Anything else gets `400 {"error":"bad_site"}`.
  Path rules only work on phones; computers block whole domains.
- Essential apps (Android launcher, dialer, settings, keyboard, Curbox; the agent's
  `ESSENTIAL` Windows programs) are never stored as blocked.
- Apps a device reports after its first list are tagged new for 24 hours. Each
  device has a "new apps" setting (allow or block, default allow).
- `/api/device/sync` also returns `policyVersion` (grows on every rule change) and
  `releaseCodeSet`. Old clients ignore both.
- Removed devices wait in `removedDevices` until they sync once and get `401`.
- `admin-activity.log` (JSON lines, next to the data file) records sign ins, user
  and password changes, rule changes, links, removals, new apps and release
  attempts. At 5 MB it moves to `admin-activity.log.1`; only two files are kept.
- Release code: the admin sets six digits in Settings (stored as PBKDF2, never
  shown again). A phone sends it to `POST /api/device/release`; five wrong tries
  lock that device out for 5 minutes. On a normal phone this only ends management
  inside Curbox; Android still lets the owner uninstall the app. Only a phone made
  device owner on a fresh reset (`adb shell dpm set-device-owner
  neth.iecal.curbox/neth.iecal.curbox.receivers.AdminReceiver`) blocks uninstalling
  until the release.
