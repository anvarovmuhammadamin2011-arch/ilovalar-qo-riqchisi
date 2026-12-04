import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Linux parts of the computer agent, for Ubuntu, Debian and Arch (Omarchy): a systemd service
 * as root, /etc/hosts, programs from .desktop files, sessions from loginctl, and a helper started
 * by the desktop's autostart in each user's session. The front window comes from Xorg (xprop)
 * or Hyprland (hyprctl); the screen from Xorg or grim on Wayland.
 */
final class PcLinux implements PcOs {

    static final PcLinux INSTANCE = new PcLinux();

    static final String SERVICE = "mbsi-agent";
    static final Path SERVICE_FILE = Paths.get("/etc/systemd/system/" + SERVICE + ".service");
    static final Path AUTOSTART_FILE = Paths.get("/etc/xdg/autostart/mbsi-helper.desktop");

    /** Never closed, even when an admin blocks them: the desktop, sign in, sound and MBSI itself. */
    static final Set<String> ESSENTIAL = Set.of(
        "mbsi", "java", "systemd", "dbus-daemon", "dbus-broker", "xorg", "xwayland", "gdm3", "gdm", "lightdm",
        "gnome-shell", "gnome-session-binary", "gnome-settings-daemon", "nautilus", "xfce4-session", "xfwm4",
        "xfce4-panel", "xfdesktop", "thunar", "cinnamon", "cinnamon-session", "nemo", "mate-session", "marco",
        "mate-panel", "caja", "plasmashell", "kwin_x11", "kwin_wayland", "dolphin", "pipewire", "wireplumber",
        "pulseaudio", "ibus-daemon", "polkitd", "networkmanager", "nm-applet", "sudo", "pkexec", "bash", "sh",
        "xprop", "xprintidle", "gdbus", "sleep", "readlink", "awk", "loginctl", "systemd-run", "systemctl",
        // Hyprland desktops such as Omarchy.
        "hyprland", "hyprctl", "hypridle", "hyprlock", "hyprpaper", "hyprsunset", "hyprpolkitagent", "waybar", "mako",
        "walker", "elephant", "swaybg", "swayosd-server", "uwsm", "sddm", "xdg-desktop-portal",
        "xdg-desktop-portal-hyprland", "xdg-desktop-portal-gtk", "grim", "pgrep", "sed", "fcitx5"
    );

    /** Screen lockers in front mean nobody is using the computer. */
    static final Set<String> TRACK_SKIP = Set.of(
        "gnome-screensaver", "xfce4-screensaver", "light-locker", "xscreensaver", "i3lock", "cinnamon-screensaver",
        "mate-screensaver", "kscreenlocker_greet", "hyprlock"
    );

    /** Folders only root can change: what is in them was installed by an admin. */
    static final List<String> ADMIN_FOLDERS = List.of(
        "/usr/", "/bin/", "/sbin/", "/lib/", "/lib64/", "/opt/", "/snap/", "/var/lib/flatpak/", "/var/lib/snapd/", "/etc/"
    );

    /** Launchers whose program runs under another name. */
    static final Map<String, String> ALIASES = Map.of(
        "google-chrome", "chrome", "google-chrome-stable", "chrome", "chromium-browser", "chromium",
        "microsoft-edge", "msedge", "microsoft-edge-stable", "msedge"
    );

    /**
     * Prints "pid|idle ms|program" every 5 seconds for the window in front: Hyprland (Omarchy)
     * through hyprctl, else Xorg through xprop. Idle time from xprintidle or GNOME's idle
     * monitor; on Hyprland a locked screen (hyprlock) or logind's idle hint counts as idle.
     * Ends when the helper stops reading.
     */
    static final String TRACKER_SCRIPT = String.join("\n",
        "if [ -z \"$HYPRLAND_INSTANCE_SIGNATURE\" ] && [ -d \"$XDG_RUNTIME_DIR/hypr\" ]; then",
        "  HYPRLAND_INSTANCE_SIGNATURE=$(ls -t \"$XDG_RUNTIME_DIR/hypr\" 2>/dev/null | head -n 1)",
        "  export HYPRLAND_INSTANCE_SIGNATURE",
        "fi",
        "uid=$(id -u)",
        "while true; do",
        "  pid=''; name=''; idle=''",
        "  if [ -n \"$HYPRLAND_INSTANCE_SIGNATURE\" ] && command -v hyprctl >/dev/null 2>&1; then",
        "    pid=$(hyprctl -j activewindow 2>/dev/null | sed -n 's/^.*\"pid\": *\\([0-9][0-9]*\\).*$/\\1/p' | head -n 1)",
        "    if pgrep -x hyprlock >/dev/null 2>&1; then idle=600000;",
        "    elif [ \"$(loginctl show-user \"$uid\" -p IdleHint --value 2>/dev/null)\" = yes ]; then idle=600000;",
        "    else idle=0; fi",
        "  else",
        "    w=$(xprop -root _NET_ACTIVE_WINDOW 2>/dev/null | awk '{print $NF}')",
        "    case \"$w\" in 0x*) pid=$(xprop -id \"$w\" _NET_WM_PID 2>/dev/null | awk '{print $NF}');; esac",
        "  fi",
        "  case \"$pid\" in ''|*[!0-9]*) pid='';; *) name=$(basename \"$(readlink /proc/$pid/exe 2>/dev/null)\" 2>/dev/null);; esac",
        "  [ -z \"$idle\" ] && idle=$(xprintidle 2>/dev/null)",
        "  if [ -z \"$idle\" ]; then",
        "    idle=$(gdbus call --session --dest org.gnome.Mutter.IdleMonitor --object-path /org/gnome/Mutter/IdleMonitor/Core"
            + " --method org.gnome.Mutter.IdleMonitor.GetIdletime 2>/dev/null | tr -dc '0-9 ' | awk '{print $NF}')",
        "  fi",
        "  echo \"$pid|${idle:-0}|$name\" || exit 0",
        "  sleep 5",
        "done");

    private PcLinux() {
    }

    @Override
    public String platform() {
        return "linux";
    }

    /** "Ubuntu 24.04.1 LTS" from /etc/os-release. */
    @Override
    public String osVersion() {
        try {
            return CurboxAdmin.limit(osRelease(new String(Files.readAllBytes(Paths.get("/etc/os-release")), StandardCharsets.UTF_8)), 40);
        } catch (IOException e) {
            return "Linux";
        }
    }

    static String osRelease(String text) {
        for (String line : text.split("\n")) {
            if (line.startsWith("PRETTY_NAME=")) {
                String v = line.substring(12).trim().replaceAll("^\"|\"$", "");
                if (!v.isEmpty()) return v;
            }
        }
        return "Linux";
    }

    @Override
    public String computerName() {
        try {
            String name = new String(Files.readAllBytes(Paths.get("/etc/hostname")), StandardCharsets.UTF_8).trim();
            if (!name.isEmpty()) return CurboxAdmin.limit(name, 60);
        } catch (IOException ignored) {
            // below
        }
        String env = System.getenv("HOSTNAME");
        return env == null || env.trim().isEmpty() ? "Computer" : env.trim();
    }

    @Override
    public Path defaultAgentDir() {
        return Paths.get("/var/lib/mbsi");
    }

    @Override
    public Path defaultHostsFile() {
        return Paths.get("/etc/hosts");
    }

    @Override
    public String hostsNewline() {
        return "\n";
    }

    /** systemd-resolved keeps answers for a while; other setups read /etc/hosts each time. */
    @Override
    public void flushDns() {
        if (CurboxAdmin.runQuietly("resolvectl", "flush-caches") != 0) CurboxAdmin.runQuietly("systemd-resolve", "--flush-caches");
    }

    @Override
    public Set<String> essential() {
        return ESSENTIAL;
    }

    /** "/usr/bin/Telegram" or "Telegram" -> "telegram". */
    @Override
    public String blockKey(String app) {
        String name = app.trim();
        name = name.substring(name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return ALIASES.getOrDefault(name, name);
    }

    @Override
    public boolean adminInstalled(String path) {
        return adminFolder(path);
    }

    static boolean adminFolder(String path) {
        if (!path.startsWith("/") || path.contains("/../")) return false;
        for (String folder : ADMIN_FOLDERS) if (path.startsWith(folder)) return true;
        return false;
    }

    /** The file name of what runs, from /proc/<pid>/exe; null when it cannot be read. */
    @Override
    public String processKey(ProcessHandle process) {
        Optional<String> command = process.info().command();
        if (!command.isPresent()) return null;
        String path = command.get();
        // A program replaced while running shows as "name (deleted)".
        if (path.endsWith(" (deleted)")) path = path.substring(0, path.length() - 10);
        return path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------ programs

    /** Application menus of the system, snaps, flatpaks and every user. */
    static List<Path> desktopFolders() {
        List<Path> folders = new ArrayList<>();
        for (String f : new String[] {"/usr/share/applications", "/usr/local/share/applications",
            "/var/lib/snapd/desktop/applications", "/var/lib/flatpak/exports/share/applications"}) {
            folders.add(Paths.get(f));
        }
        try (Stream<Path> homes = Files.list(Paths.get("/home"))) {
            homes.forEach(h -> {
                folders.add(h.resolve(".local/share/applications"));
                folders.add(h.resolve(".local/share/flatpak/exports/share/applications"));
            });
        } catch (IOException ignored) {
            // no /home
        }
        return folders;
    }

    @Override
    public List<Map<String, Object>> scanPrograms(Path workDir) {
        Map<String, String> byKey = new LinkedHashMap<>();
        for (Path folder : desktopFolders()) {
            if (!Files.isDirectory(folder)) continue;
            try (Stream<Path> files = Files.list(folder)) {
                for (Path file : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".desktop"))::iterator) {
                    String[] entry;
                    try {
                        entry = desktopEntry(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
                    } catch (IOException e) {
                        continue;
                    }
                    if (entry == null) continue;
                    String key = blockKey(entry[1]);
                    if (key.isEmpty() || ESSENTIAL.contains(key)) continue;
                    byKey.putIfAbsent(key, entry[0]);
                }
            } catch (IOException e) {
                System.out.println("Could not read " + folder + ": " + e);
            }
        }
        return PcUser.programList(byKey);
    }

    /**
     * {name, program} of a menu entry people can start, or null. The program is the command
     * of Exec without its arguments, env settings or the flatpak and snap wrappers.
     */
    static String[] desktopEntry(String text) {
        String name = "";
        String exec = "";
        boolean inEntry = false;
        boolean app = false;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("[")) {
                inEntry = line.equals("[Desktop Entry]");
                continue;
            }
            if (!inEntry) continue;
            if (line.equals("Type=Application")) app = true;
            if (line.equals("NoDisplay=true") || line.equals("Hidden=true") || line.equals("Terminal=true")) return null;
            if (line.startsWith("Name=") && name.isEmpty()) name = line.substring(5).trim();
            if (line.startsWith("Exec=") && exec.isEmpty()) exec = line.substring(5).trim();
        }
        if (!app || name.isEmpty() || exec.isEmpty()) return null;
        String program = execProgram(exec);
        return program.isEmpty() ? null : new String[] {CurboxAdmin.limit(name, 80), program};
    }

    static String execProgram(String exec) {
        List<String> words = new ArrayList<>();
        for (String w : exec.split("\\s+")) {
            String t = w.replaceAll("^[\"']|[\"']$", "");
            if (!t.isEmpty()) words.add(t);
        }
        int i = 0;
        if (i < words.size() && (words.get(i).equals("env") || words.get(i).endsWith("/env"))) i++;
        while (i < words.size() && words.get(i).matches("[A-Za-z_][A-Za-z0-9_]*=.*")) i++;
        if (i >= words.size()) return "";
        String program = words.get(i);
        String base = program.substring(program.lastIndexOf('/') + 1);
        if (base.equals("flatpak")) {
            for (String w : words) if (w.startsWith("--command=")) return w.substring(10);
            // "flatpak run [options] org.mozilla.firefox ...": the app id's last part.
            int run = words.indexOf("run");
            for (int j = run < 0 ? i + 1 : run + 1; j < words.size(); j++) {
                String w = words.get(j);
                if (!w.startsWith("-")) return w.substring(w.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
            }
            return "";
        }
        if (program.startsWith("/snap/bin/")) {
            // "/snap/bin/telegram-desktop" or "/snap/bin/foo.bar": the snap's own command.
            return base.substring(base.lastIndexOf('.') + 1);
        }
        return base;
    }

    // ------------------------------------------------------------ install and service

    /** pkexec asks for an admin's password in the desktop's own window. */
    @Override
    public int runElevated(String exe, String flag, String argument) {
        return CurboxAdmin.runQuietly("pkexec", exe, flag, argument);
    }

    static String serviceUnit(String appPath) {
        return "[Unit]\n"
            + "Description=MBSI: applies the programs and websites blocked by the admin\n"
            + "After=network-online.target\n"
            + "Wants=network-online.target\n\n"
            + "[Service]\n"
            + "ExecStart=" + appPath + " --agent\n"
            + "Restart=always\n"
            + "RestartSec=5\n"
            // Files the agent makes are its own: the link and usage stay private.
            + "UMask=0077\n\n"
            + "[Install]\n"
            + "WantedBy=multi-user.target\n";
    }

    @Override
    public int installAgentService(String appPath, Path agentDir) {
        try {
            Files.write(SERVICE_FILE, serviceUnit(appPath).getBytes(StandardCharsets.UTF_8));
            Files.setPosixFilePermissions(SERVICE_FILE, PosixFilePermissions.fromString("rw-r--r--"));
        } catch (IOException e) {
            System.out.println("Could not write the service: " + e);
            return 4;
        }
        CurboxAdmin.runQuietly("systemctl", "daemon-reload");
        if (CurboxAdmin.runQuietly("systemctl", "enable", SERVICE) != 0) return 4;
        // Restart a running agent so it reads the new link.
        return CurboxAdmin.runQuietly("systemctl", "restart", SERVICE) == 0 ? 0 : 5;
    }

    @Override
    public void startAgentService() {
        CurboxAdmin.runQuietly("systemctl", "start", SERVICE);
    }

    /** Chromium browsers read every file in their managed policy folder; MBSI writes only its own. */
    static final String[] CHROMIUM_POLICY_DIRS = {
        "/etc/opt/chrome/policies/managed", "/etc/chromium/policies/managed", "/etc/chromium-browser/policies/managed",
        "/etc/opt/edge/policies/managed", "/etc/brave/policies/managed", "/etc/opt/yandex/browser/policies/managed",
    };
    static final String POLICY_FILE = "mbsi.json";

    /** What MBSI last asked browsers for; one file per browser holds both. */
    private boolean dohOff = false;
    private List<String> blockRules = new ArrayList<>();

    @Override
    public boolean browserPolicies(boolean on) {
        dohOff = on;
        return writeBrowserPolicies() && on;
    }

    @Override
    public boolean browserBlocklist(List<String> rules) {
        blockRules = new ArrayList<>(rules);
        return writeBrowserPolicies();
    }

    /** Marks the Firefox policies file as MBSI's own, so a file someone else wrote is never touched. */
    static final Path FIREFOX_POLICIES = Paths.get("/etc/firefox/policies/policies.json");
    static final Path FIREFOX_MINE = Paths.get("/etc/firefox/policies/.mbsi");

    private boolean writeBrowserPolicies() {
        boolean any = dohOff || !blockRules.isEmpty();
        StringBuilder chromium = new StringBuilder("{");
        if (dohOff) chromium.append("\"DnsOverHttpsMode\": \"off\"");
        if (!blockRules.isEmpty()) {
            if (dohOff) chromium.append(", ");
            chromium.append("\"URLBlocklist\": ").append(jsonList(blockRules));
        }
        chromium.append("}\n");
        boolean ok = true;
        for (String dir : CHROMIUM_POLICY_DIRS) {
            Path file = Paths.get(dir, POLICY_FILE);
            try {
                if (any) {
                    Files.createDirectories(file.getParent());
                    Files.write(file, chromium.toString().getBytes(StandardCharsets.UTF_8));
                    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
                } else {
                    Files.deleteIfExists(file);
                }
            } catch (IOException e) {
                ok = false;
            }
        }
        List<String> patterns = new ArrayList<>();
        for (String rule : blockRules) patterns.add(PcUser.firefoxPattern(rule));
        StringBuilder firefox = new StringBuilder("{\"policies\": {");
        if (dohOff) firefox.append("\"DNSOverHTTPS\": {\"Enabled\": false, \"Locked\": true}");
        if (!patterns.isEmpty()) {
            if (dohOff) firefox.append(", ");
            firefox.append("\"WebsiteFilter\": {\"Block\": ").append(jsonList(patterns)).append("}");
        }
        firefox.append("}}\n");
        try {
            boolean mine = Files.exists(FIREFOX_MINE);
            if (any && (mine || !Files.exists(FIREFOX_POLICIES))) {
                Files.createDirectories(FIREFOX_POLICIES.getParent());
                Files.write(FIREFOX_POLICIES, firefox.toString().getBytes(StandardCharsets.UTF_8));
                Files.write(FIREFOX_MINE, new byte[0]);
            } else if (!any && mine) {
                Files.deleteIfExists(FIREFOX_POLICIES);
                Files.deleteIfExists(FIREFOX_MINE);
            }
        } catch (IOException e) {
            ok = false;
        }
        return ok;
    }

    /** The rules are plain domains and paths (checked before), so no escaping is needed. */
    static String jsonList(List<String> items) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) sb.append(i == 0 ? "" : ", ").append('"').append(items.get(i)).append('"');
        return sb.append(']').toString();
    }

    @Override
    public boolean repairAgentService(String appPath, Path agentDir) {
        boolean ok = true;
        if (!Files.exists(SERVICE_FILE)) {
            ok = false;
            installAgentService(appPath, agentDir);
        } else if (CurboxAdmin.runQuietly("systemctl", "is-enabled", "--quiet", SERVICE) != 0) {
            ok = false;
            CurboxAdmin.runQuietly("systemctl", "enable", SERVICE);
        }
        if (!Files.exists(AUTOSTART_FILE)) {
            ok = false;
            setUpHelper(appPath);
        }
        return ok;
    }

    /** sudo, wheel and admin are the groups that may run anything as root on common systems. */
    @Override
    public Boolean adminSignedIn(Set<String> users) {
        for (String user : users) {
            String groups = run("id", "-nG", user);
            if (groups.isEmpty()) return null;
            for (String g : groups.trim().split("\\s+")) {
                if (g.equals("sudo") || g.equals("wheel") || g.equals("admin")) return true;
            }
        }
        return false;
    }

    /**
     * Only root may read the agent's folder; users may pass through it to the public folder
     * and read that. The service's UMask keeps new files private.
     */
    @Override
    public void secureAgentDir(Path agentDir, Path publicDir) {
        try {
            try (Stream<Path> children = Files.list(agentDir)) {
                for (Path child : (Iterable<Path>) children::iterator) {
                    if (child.equals(publicDir)) continue;
                    setPrivate(child);
                }
            }
            Files.setPosixFilePermissions(agentDir, PosixFilePermissions.fromString("rwx--x--x"));
            Files.createDirectories(publicDir);
            Files.setPosixFilePermissions(publicDir, PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (IOException e) {
            System.out.println("Could not lock the agent folder: " + e);
        }
    }

    static void setPrivate(Path path) throws IOException {
        if (Files.isDirectory(path)) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
            try (Stream<Path> children = Files.list(path)) {
                for (Path child : (Iterable<Path>) children::iterator) setPrivate(child);
            }
        } else {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        }
    }

    @Override
    public void makeReadable(Path file) {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        } catch (IOException | UnsupportedOperationException e) {
            System.out.println("Could not share " + file + ": " + e);
        }
    }

    static String autostartEntry(String appPath) {
        return "[Desktop Entry]\n"
            + "Type=Application\n"
            + "Name=MBSI yordamchi\n"
            + "Comment=O‘qituvchi xabarlari va foydalanish vaqti\n"
            + "Exec=" + appPath + " --helper\n"
            + "NoDisplay=true\n"
            + "X-GNOME-Autostart-enabled=true\n";
    }

    /** The desktop starts the helper at every sign in; the .deb puts the same file in place. */
    @Override
    public void setUpHelper(String appPath) {
        try {
            String text = autostartEntry(appPath);
            if (Files.exists(AUTOSTART_FILE) && new String(Files.readAllBytes(AUTOSTART_FILE), StandardCharsets.UTF_8).equals(text)) return;
            Files.createDirectories(AUTOSTART_FILE.getParent());
            Files.write(AUTOSTART_FILE, text.getBytes(StandardCharsets.UTF_8));
            Files.setPosixFilePermissions(AUTOSTART_FILE, PosixFilePermissions.fromString("rw-r--r--"));
        } catch (IOException e) {
            System.out.println("Could not set up the helper: " + e);
        }
    }

    /** Starts the helper in each desktop session; a second copy for a user ends on its own. */
    @Override
    public void startHelpers() {
        String app = CurboxAdmin.APP_PATH;
        if (app == null) return;
        for (Map<String, String> s : desktopSessions()) {
            String uid = s.getOrDefault("User", "");
            if (!uid.matches("\\d+") || "0".equals(uid)) continue;
            String runtime = "/run/user/" + uid;
            List<String> cmd = new ArrayList<>(List.of("systemd-run", "--quiet", "--collect", "--uid=" + uid,
                "--unit=mbsi-helper-" + uid + "-" + (System.currentTimeMillis() / 1000),
                "--setenv=XDG_RUNTIME_DIR=" + runtime,
                "--setenv=DBUS_SESSION_BUS_ADDRESS=unix:path=" + runtime + "/bus"));
            String display = s.getOrDefault("Display", "");
            // Hyprland (Omarchy) has no display in loginctl; its XWayland is :0, for the helper's windows.
            if (display.isEmpty() && Files.exists(Paths.get("/tmp/.X11-unix/X0"))) display = ":0";
            if (!display.isEmpty()) cmd.add("--setenv=DISPLAY=" + display);
            Path gdmAuth = Paths.get(runtime, "gdm", "Xauthority");
            String home = s.getOrDefault("Home", "");
            if (Files.exists(gdmAuth)) cmd.add("--setenv=XAUTHORITY=" + gdmAuth);
            else if (!home.isEmpty() && Files.exists(Paths.get(home, ".Xauthority"))) cmd.add("--setenv=XAUTHORITY=" + home + "/.Xauthority");
            String wayland = newestEntry(Paths.get(runtime), "wayland-[0-9]+", false);
            if (!wayland.isEmpty()) cmd.add("--setenv=WAYLAND_DISPLAY=" + wayland);
            else if ("wayland".equals(s.get("Type"))) cmd.add("--setenv=WAYLAND_DISPLAY=wayland-0");
            String hyprland = newestEntry(Paths.get(runtime, "hypr"), "[A-Za-z0-9_]{1,128}", true);
            if (!hyprland.isEmpty()) cmd.add("--setenv=HYPRLAND_INSTANCE_SIGNATURE=" + hyprland);
            cmd.add(app);
            cmd.add("--helper");
            CurboxAdmin.runQuietly(cmd.toArray(new String[0]));
        }
    }

    /** The newest file (or folder) in dir whose name matches: a Wayland socket, Hyprland's instance. */
    static String newestEntry(Path dir, String pattern, boolean folders) {
        String best = "";
        long bestTime = Long.MIN_VALUE;
        try (Stream<Path> list = Files.list(dir)) {
            for (Path p : (Iterable<Path>) list::iterator) {
                String name = p.getFileName().toString();
                if (!name.matches(pattern) || Files.isDirectory(p) != folders) continue;
                long time = Files.getLastModifiedTime(p).toMillis();
                if (time > bestTime) {
                    bestTime = time;
                    best = name;
                }
            }
        } catch (IOException e) {
            return "";
        }
        return best;
    }

    // ------------------------------------------------------------ lock and removal

    /** /opt/mbsi for both the .deb (/opt/mbsi/bin/mbsi) and the portable package. */
    static Path appRoot(Path dir) {
        if (dir == null) return null;
        Path root = dir.getFileName() != null && "bin".equals(dir.getFileName().toString()) ? dir.getParent() : dir;
        return root != null && root.startsWith("/opt/") ? root : null;
    }

    /**
     * Immutable (chattr +i): not even root deletes or changes the app or its service until
     * the flag is taken off, which an update or Uninstall with the admin's code does. A root
     * user who knows chattr can still take it off; the panel says when such a user signs in.
     */
    @Override
    public void lockInstall(Path installDir, Path agentDir, boolean on) {
        Path root = appRoot(installDir);
        if (root == null || !Files.isDirectory(root)) return;
        String flag = on ? "+i" : "-i";
        CurboxAdmin.runQuietly("chattr", "-R", flag, root.toString());
        if (Files.exists(SERVICE_FILE)) CurboxAdmin.runQuietly("chattr", flag, SERVICE_FILE.toString());
        if (Files.exists(AUTOSTART_FILE)) CurboxAdmin.runQuietly("chattr", flag, AUTOSTART_FILE.toString());
    }

    /**
     * Runs as its own systemd unit, so it outlives the agent that it stops: the service, the
     * helpers, the package (dpkg) or the copied files, the data and MBSI's part of /etc/hosts.
     */
    static String removalScript(Path root, Path agentDir) {
        return String.join("\n",
            "sleep 2",
            "R=" + root,
            "chattr -R -i \"$R\" 2>/dev/null",
            "chattr -i " + SERVICE_FILE + " " + AUTOSTART_FILE + " 2>/dev/null",
            "systemctl disable --now " + SERVICE + " 2>/dev/null",
            // [/] keeps this script's own command line from matching.
            "pkill -f '[/]opt/mbsi/' 2>/dev/null",
            "if command -v dpkg >/dev/null 2>&1 && dpkg -s mbsi >/dev/null 2>&1; then dpkg -r mbsi; fi",
            "rm -rf \"$R\" " + agentDir,
            "rm -f /usr/bin/mbsi " + AUTOSTART_FILE + " /usr/share/applications/mbsi.desktop /usr/share/pixmaps/mbsi.png " + SERVICE_FILE,
            "sed -i '/^# >>> Curbox for PC: websites blocked by your admin/,/^# <<< Curbox for PC/d' /etc/hosts",
            "systemctl daemon-reload",
            "exit 0");
    }

    @Override
    public boolean removeEverything(String appPath, Path agentDir) {
        Path root = appRoot(appPath == null ? null : Paths.get(appPath).getParent());
        if (root == null || !agentDir.startsWith("/var/lib/")) return false;
        return CurboxAdmin.runQuietly("systemd-run", "--quiet", "--collect",
            "--unit=mbsi-remove-" + (System.currentTimeMillis() / 1000), "sh", "-c", removalScript(root, agentDir)) == 0;
    }

    @Override
    public Set<String> signedInUsers() {
        Set<String> users = new TreeSet<>();
        for (Map<String, String> s : desktopSessions()) users.add(PcUser.userKey(s.getOrDefault("Name", "")));
        users.remove("");
        return users;
    }

    /** loginctl's graphical sessions of real users, each as its properties. */
    static List<Map<String, String>> desktopSessions() {
        List<Map<String, String>> out = new ArrayList<>();
        for (String id : sessionIds(run("loginctl", "list-sessions", "--no-legend"))) {
            Map<String, String> s = properties(run("loginctl", "show-session", id,
                "-p", "Name", "-p", "User", "-p", "Type", "-p", "Class", "-p", "State", "-p", "Display", "-p", "Remote"));
            if (!isDesktop(s)) continue;
            String home = run("getent", "passwd", s.getOrDefault("Name", ""));
            String[] parts = home.trim().split(":");
            if (parts.length >= 6) s.put("Home", parts[5]);
            out.add(s);
        }
        return out;
    }

    static List<String> sessionIds(String listing) {
        List<String> ids = new ArrayList<>();
        for (String line : listing.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            String id = t.split("\\s+")[0];
            if (id.matches("[A-Za-z0-9_-]{1,32}")) ids.add(id);
        }
        return ids;
    }

    static Map<String, String> properties(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) out.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
        }
        return out;
    }

    /** A person at the screen: a user session on Xorg or Wayland that is not closing. */
    static boolean isDesktop(Map<String, String> s) {
        String type = s.getOrDefault("Type", "");
        return "user".equals(s.get("Class")) && ("x11".equals(type) || "wayland".equals(type))
            && !"closing".equals(s.get("State")) && !"yes".equals(s.get("Remote"));
    }

    static String run(String... command) {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null && sb.length() < 100_000) sb.append(line).append('\n');
            }
            if (!p.waitFor(10, TimeUnit.SECONDS)) p.destroyForcibly();
            return p.exitValue() == 0 ? sb.toString() : "";
        } catch (Exception e) {
            return "";
        }
    }

    // ------------------------------------------------------------ helper side

    @Override
    public ProcessBuilder frontWindowReader() {
        return new ProcessBuilder("sh", "-c", TRACKER_SCRIPT);
    }

    @Override
    public String usageKey(String program) {
        return blockKey(program);
    }

    @Override
    public Set<String> idleFrontPrograms() {
        return TRACK_SKIP;
    }
}
