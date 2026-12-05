import java.io.IOException;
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
import java.util.stream.Stream;

/**
 * macOS parts of the computer agent: a launchd daemon as root, /etc/hosts, programs from the
 * .app bundles in /Applications, signed in users from the console, and a launchd agent that
 * starts the helper in each user's session. Programs are keyed by their app's name ("google
 * chrome" for everything inside Google Chrome.app), so helpers of an app count as the app.
 */
final class PcMac implements PcOs {

    static final PcMac INSTANCE = new PcMac();

    /** The app, its own Java and the command every part runs. */
    static final Path APP_ROOT = Paths.get("/Library/MBSI");
    static final Path AGENT_DIR = Paths.get("/Library/Application Support/MBSI");
    static final String AGENT_LABEL = "uz.mbsi.agent";
    static final String HELPER_LABEL = "uz.mbsi.helper";
    static final Path AGENT_PLIST = Paths.get("/Library/LaunchDaemons/" + AGENT_LABEL + ".plist");
    static final Path HELPER_PLIST = Paths.get("/Library/LaunchAgents/" + HELPER_LABEL + ".plist");
    static final Path MANAGED_PREFS = Paths.get("/Library/Managed Preferences");

    /** Never closed, even when an admin blocks them: the desktop, sign in, MBSI and the tools it runs. */
    static final Set<String> ESSENTIAL = Set.of(
        "mbsi", "java", "launchd", "kernel_task", "windowserver", "loginwindow", "finder", "dock", "systemuiserver",
        "controlcenter", "notificationcenter", "spotlight", "securityagent", "coreauthd", "authorizationhost",
        "coreservicesuiagent", "universalaccessd", "textinputmenuagent", "screensaverengine", "cfprefsd",
        "sh", "bash", "zsh", "sudo", "osascript", "lsappinfo", "ioreg", "ps", "sleep", "awk", "sed", "launchctl"
    );

    /** A locked screen or the sign in window in front means nobody is using the computer. */
    static final Set<String> TRACK_SKIP = Set.of("loginwindow", "screensaverengine");

    /** Folders only admins can change: what is in them was installed by an admin. */
    static final List<String> ADMIN_FOLDERS = List.of(
        "/Applications/", "/System/", "/Library/", "/usr/", "/bin/", "/sbin/", "/opt/"
    );

    /**
     * Programs that wipe the Mac and MBSI with it: "Erase All Content and Settings" and the
     * full macOS installers (which can erase the disk). Keys of their .app bundles.
     */
    static final Set<String> RESET = Set.of(
        "erase assistant", "install macos tahoe", "install macos sequoia", "install macos sonoma", "install macos ventura",
        "install macos monterey", "install macos big sur", "startosinstall"
    );

    /** Chromium browsers read forced policies from their file in /Library/Managed Preferences. */
    static final String[] CHROMIUM_BUNDLES = {
        "com.google.Chrome", "org.chromium.Chromium", "com.microsoft.Edge", "com.brave.Browser", "ru.yandex.desktop.yandex-browser"
    };
    static final String FIREFOX_BUNDLE = "org.mozilla.firefox";

    /**
     * Prints "pid|idle ms|program" every 5 seconds for the app in front: lsappinfo names it,
     * ps gives its path and the HID system the time since the last key or mouse move.
     * Ends when the helper stops reading.
     */
    static final String TRACKER_SCRIPT = String.join("\n",
        "while true; do",
        "  pid=$(lsappinfo info -only pid \"$(lsappinfo front 2>/dev/null)\" 2>/dev/null | sed -n 's/.*=[^0-9]*\\([0-9][0-9]*\\).*/\\1/p' | head -n 1)",
        "  name=''",
        "  [ -n \"$pid\" ] && name=$(ps -o comm= -p \"$pid\" 2>/dev/null | tr -d '|')",
        "  idle=$(ioreg -c IOHIDSystem 2>/dev/null | awk '/HIDIdleTime/ {print int($NF/1000000); exit}')",
        "  echo \"$pid|${idle:-0}|$name\" || exit 0",
        "  sleep 5",
        "done");

    private PcMac() {
    }

    @Override
    public String platform() {
        return "mac";
    }

    /** "macOS 14.5". */
    @Override
    public String osVersion() {
        String v = PcLinux.run("sw_vers", "-productVersion").trim();
        return v.matches("[0-9][0-9.]{0,20}") ? "macOS " + v : "macOS";
    }

    @Override
    public String computerName() {
        String name = PcLinux.run("scutil", "--get", "ComputerName").trim();
        if (name.isEmpty()) name = PcLinux.run("hostname", "-s").trim();
        return name.isEmpty() ? "Mac" : CurboxAdmin.limit(name, 60);
    }

    @Override
    public Path defaultAgentDir() {
        return AGENT_DIR;
    }

    @Override
    public Path defaultHostsFile() {
        return Paths.get("/etc/hosts");
    }

    @Override
    public String hostsNewline() {
        return "\n";
    }

    @Override
    public void flushDns() {
        CurboxAdmin.runQuietly("dscacheutil", "-flushcache");
        CurboxAdmin.runQuietly("killall", "-HUP", "mDNSResponder");
    }

    @Override
    public Set<String> essential() {
        return ESSENTIAL;
    }

    /** "/Applications/Google Chrome.app", "Telegram.app" or "Steam" -> "google chrome", "telegram", "steam". */
    @Override
    public String blockKey(String app) {
        String name = app.trim();
        while (name.endsWith("/")) name = name.substring(0, name.length() - 1);
        String key = appKey(name);
        return key == null ? "" : key;
    }

    /**
     * The key of a program path: the name of the outermost .app it is inside, else the file
     * name, in lower case. Null for an empty path.
     */
    static String appKey(String path) {
        if (path == null) return null;
        String p = path.trim();
        if (p.isEmpty()) return null;
        for (String part : p.split("/")) {
            if (part.toLowerCase(Locale.ROOT).endsWith(".app") && part.length() > 4) {
                return part.substring(0, part.length() - 4).toLowerCase(Locale.ROOT);
            }
        }
        String name = p.substring(p.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return name.isEmpty() ? null : name;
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

    @Override
    public String processKey(ProcessHandle process) {
        Optional<String> command = process.info().command();
        return command.isPresent() ? appKey(command.get()) : null;
    }

    // ------------------------------------------------------------ programs

    static List<Path> appFolders() {
        List<Path> folders = new ArrayList<>(List.of(Paths.get("/Applications"), Paths.get("/Applications/Utilities"),
            Paths.get("/System/Applications"), Paths.get("/System/Applications/Utilities")));
        try (Stream<Path> homes = Files.list(Paths.get("/Users"))) {
            homes.forEach(h -> folders.add(h.resolve("Applications")));
        } catch (IOException ignored) {
            // no /Users
        }
        return folders;
    }

    @Override
    public List<Map<String, Object>> scanPrograms(Path workDir) {
        Map<String, String> byKey = new LinkedHashMap<>();
        for (Path folder : appFolders()) {
            if (!Files.isDirectory(folder)) continue;
            try (Stream<Path> files = Files.list(folder)) {
                for (Path app : (Iterable<Path>) files::iterator) {
                    String file = app.getFileName().toString();
                    if (!file.endsWith(".app") || file.startsWith(".")) continue;
                    String key = appKey(file);
                    if (key == null || ESSENTIAL.contains(key) || RESET.contains(key)) continue;
                    byKey.putIfAbsent(key, CurboxAdmin.limit(file.substring(0, file.length() - 4), 80));
                }
            } catch (IOException e) {
                System.out.println("Could not read " + folder + ": " + e);
            }
        }
        return PcUser.programList(byKey);
    }

    // ------------------------------------------------------------ install and service

    /** A path as macOS writes it, also when the self test runs on Windows. */
    static String unix(Path p) {
        return p.toString().replace('\\', '/');
    }

    /** Quotes a word for sh. */
    static String shQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /** macOS asks for an admin's name and password in its own window. */
    @Override
    public int runElevated(String exe, String flag, String argument) {
        StringBuilder cmd = new StringBuilder(shQuote(exe)).append(' ').append(shQuote(flag));
        if (argument != null && !argument.isEmpty()) cmd.append(' ').append(shQuote(argument));
        String script = "do shell script \"" + cmd.toString().replace("\\", "\\\\").replace("\"", "\\\"")
            + "\" with administrator privileges";
        return CurboxAdmin.runQuietly("osascript", "-e", script);
    }

    static String xml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    static String plistHead() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
            + "<plist version=\"1.0\">\n<dict>\n";
    }

    static String args(String... words) {
        StringBuilder sb = new StringBuilder("  <key>ProgramArguments</key>\n  <array>\n");
        for (String w : words) sb.append("    <string>").append(xml(w)).append("</string>\n");
        return sb.append("  </array>\n").toString();
    }

    /**
     * Started at boot and again whenever it ends. Files it makes stay private (Umask 077).
     * AbandonProcessGroup lets the removal script outlive the agent that started it.
     */
    static String agentPlist(String appPath) {
        return plistHead()
            + "  <key>Label</key>\n  <string>" + AGENT_LABEL + "</string>\n"
            + args(appPath, "--agent")
            + "  <key>RunAtLoad</key>\n  <true/>\n"
            + "  <key>KeepAlive</key>\n  <true/>\n"
            + "  <key>ThrottleInterval</key>\n  <integer>5</integer>\n"
            + "  <key>Umask</key>\n  <integer>63</integer>\n"
            + "  <key>AbandonProcessGroup</key>\n  <true/>\n"
            + "  <key>StandardOutPath</key>\n  <string>/var/log/mbsi-agent.log</string>\n"
            + "  <key>StandardErrorPath</key>\n  <string>/var/log/mbsi-agent.log</string>\n"
            + "</dict>\n</plist>\n";
    }

    /** Started in every user's desktop session at sign in. */
    static String helperPlist(String appPath) {
        return plistHead()
            + "  <key>Label</key>\n  <string>" + HELPER_LABEL + "</string>\n"
            + args(appPath, "--helper")
            + "  <key>RunAtLoad</key>\n  <true/>\n"
            + "  <key>LimitLoadToSessionType</key>\n  <string>Aqua</string>\n"
            + "  <key>ProcessType</key>\n  <string>Interactive</string>\n"
            + "</dict>\n</plist>\n";
    }

    /** Writes a root owned file readable by all; false when it failed. True also when it was already so. */
    static boolean writeSystemFile(Path file, String text) {
        try {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            if (Files.exists(file) && java.util.Arrays.equals(Files.readAllBytes(file), bytes)) return true;
            Files.createDirectories(file.getParent());
            Files.write(file, bytes);
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
            return true;
        } catch (IOException e) {
            System.out.println("Could not write " + file + ": " + e);
            return false;
        }
    }

    @Override
    public int installAgentService(String appPath, Path agentDir) {
        if (!writeSystemFile(AGENT_PLIST, agentPlist(appPath))) return 4;
        // A running agent moves to the new file: out first, then in again.
        CurboxAdmin.runQuietly("launchctl", "bootout", "system/" + AGENT_LABEL);
        int code = CurboxAdmin.runQuietly("launchctl", "bootstrap", "system", AGENT_PLIST.toString());
        CurboxAdmin.runQuietly("launchctl", "enable", "system/" + AGENT_LABEL);
        if (code != 0 && CurboxAdmin.runQuietly("launchctl", "print", "system/" + AGENT_LABEL) != 0) return 4;
        return CurboxAdmin.runQuietly("launchctl", "kickstart", "system/" + AGENT_LABEL) == 0 ? 0 : 5;
    }

    @Override
    public void startAgentService() {
        CurboxAdmin.runQuietly("launchctl", "kickstart", "system/" + AGENT_LABEL);
    }

    @Override
    public boolean repairAgentService(String appPath, Path agentDir) {
        boolean ok = true;
        if (!Files.exists(AGENT_PLIST)) {
            ok = false;
            writeSystemFile(AGENT_PLIST, agentPlist(appPath));
        }
        if (disabled(PcLinux.run("launchctl", "print-disabled", "system"))) {
            ok = false;
            CurboxAdmin.runQuietly("launchctl", "enable", "system/" + AGENT_LABEL);
        }
        if (!Files.exists(HELPER_PLIST)) {
            ok = false;
            setUpHelper(appPath);
        }
        return ok;
    }

    /** True when launchctl's list of disabled jobs turns the agent off ("disabled" or "true" by macOS version). */
    static boolean disabled(String listing) {
        for (String line : listing.split("\n")) {
            String t = line.trim();
            if (t.startsWith("\"" + AGENT_LABEL + "\"") && (t.endsWith("disabled") || t.endsWith("true"))) return true;
        }
        return false;
    }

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

    static String stringArray(List<String> items) {
        StringBuilder sb = new StringBuilder("<array>\n");
        for (String s : items) sb.append("    <string>").append(xml(s)).append("</string>\n");
        return sb.append("  </array>").toString();
    }

    static String chromiumPolicy(boolean dohOff, List<String> rules) {
        StringBuilder sb = new StringBuilder(plistHead());
        if (dohOff) sb.append("  <key>DnsOverHttpsMode</key>\n  <string>off</string>\n");
        if (!rules.isEmpty()) sb.append("  <key>URLBlocklist</key>\n  ").append(stringArray(rules)).append('\n');
        return sb.append("</dict>\n</plist>\n").toString();
    }

    static String firefoxPolicy(boolean dohOff, List<String> patterns) {
        StringBuilder sb = new StringBuilder(plistHead());
        sb.append("  <key>EnterprisePoliciesEnabled</key>\n  <true/>\n");
        if (dohOff) {
            sb.append("  <key>DNSOverHTTPS</key>\n  <dict>\n    <key>Enabled</key>\n    <false/>\n"
                + "    <key>Locked</key>\n    <true/>\n  </dict>\n");
        }
        if (!patterns.isEmpty()) {
            sb.append("  <key>WebsiteFilter</key>\n  <dict>\n    <key>Block</key>\n    ")
                .append(stringArray(patterns).replace("\n    <string>", "\n      <string>").replace("\n  </array>", "\n    </array>"))
                .append("\n  </dict>\n");
        }
        return sb.append("</dict>\n</plist>\n").toString();
    }

    /**
     * Only files MBSI made are changed or removed: a mark file next to each says so, and a
     * policy file someone else made (a school's MDM) is left alone.
     */
    private boolean writeBrowserPolicies() {
        boolean any = dohOff || !blockRules.isEmpty();
        List<String> patterns = new ArrayList<>();
        for (String rule : blockRules) patterns.add(PcUser.firefoxPattern(rule));
        boolean ok = true;
        boolean changed = false;
        Map<String, String> files = new LinkedHashMap<>();
        for (String bundle : CHROMIUM_BUNDLES) files.put(bundle, chromiumPolicy(dohOff, blockRules));
        files.put(FIREFOX_BUNDLE, firefoxPolicy(dohOff, patterns));
        for (Map.Entry<String, String> f : files.entrySet()) {
            Path file = MANAGED_PREFS.resolve(f.getKey() + ".plist");
            Path mine = MANAGED_PREFS.resolve(".mbsi-" + f.getKey());
            try {
                boolean ours = Files.exists(mine);
                if (any && (ours || !Files.exists(file))) {
                    String before = Files.exists(file) ? new String(Files.readAllBytes(file), StandardCharsets.UTF_8) : "";
                    if (!before.equals(f.getValue())) {
                        Files.createDirectories(MANAGED_PREFS);
                        Files.write(mine, new byte[0]);
                        if (!writeSystemFile(file, f.getValue())) ok = false;
                        changed = true;
                    }
                } else if (!any && ours) {
                    Files.deleteIfExists(file);
                    Files.deleteIfExists(mine);
                    changed = true;
                }
            } catch (IOException e) {
                ok = false;
            }
        }
        // The preferences daemon keeps managed files in memory: a new one reads them again.
        if (changed) CurboxAdmin.runQuietly("killall", "cfprefsd");
        return ok;
    }

    /** Members of the admin group may run anything as root. */
    @Override
    public Boolean adminSignedIn(Set<String> users) {
        for (String user : users) {
            if (!user.matches("[A-Za-z0-9._-]{1,64}")) return null;
            int code = CurboxAdmin.runQuietly("dseditgroup", "-o", "checkmember", "-m", user, "admin");
            if (code == 0) return true;
            if (code < 0) return null;
        }
        return false;
    }

    @Override
    public void secureAgentDir(Path agentDir, Path publicDir) {
        PcLinux.INSTANCE.secureAgentDir(agentDir, publicDir);
    }

    @Override
    public void makeReadable(Path file) {
        PcLinux.INSTANCE.makeReadable(file);
    }

    @Override
    public void setUpHelper(String appPath) {
        writeSystemFile(HELPER_PLIST, helperPlist(appPath));
    }

    /** Starts the helper in each signed in user's session; one already running is left alone. */
    @Override
    public void startHelpers() {
        if (!Files.exists(HELPER_PLIST)) return;
        for (String user : consoleUsers()) {
            String uid = PcLinux.run("id", "-u", user).trim();
            if (!uid.matches("\\d+") || "0".equals(uid)) continue;
            String target = "gui/" + uid + "/" + HELPER_LABEL;
            if (CurboxAdmin.runQuietly("launchctl", "print", target) != 0) {
                CurboxAdmin.runQuietly("launchctl", "bootstrap", "gui/" + uid, HELPER_PLIST.toString());
            }
            CurboxAdmin.runQuietly("launchctl", "kickstart", target);
        }
    }

    // ------------------------------------------------------------ lock and removal

    /** /Library/MBSI from its bin folder; null for anything else. */
    static Path appRoot(Path dir) {
        if (dir == null) return null;
        Path root = dir.getFileName() != null && "bin".equals(dir.getFileName().toString()) ? dir.getParent() : dir;
        return APP_ROOT.equals(root) ? root : null;
    }

    /**
     * System immutable (chflags schg): not even an admin deletes or changes the app or its
     * launchd files until the flag is taken off, which an update or Uninstall with the admin's
     * code does. An admin who knows chflags can take it off; the panel says when one signs in.
     */
    @Override
    public void lockInstall(Path installDir, Path agentDir, boolean on) {
        Path root = appRoot(installDir);
        if (root == null || !Files.isDirectory(root)) return;
        String flag = on ? "schg" : "noschg";
        CurboxAdmin.runQuietly("chflags", "-R", flag, root.toString());
        if (Files.exists(AGENT_PLIST)) CurboxAdmin.runQuietly("chflags", flag, AGENT_PLIST.toString());
        if (Files.exists(HELPER_PLIST)) CurboxAdmin.runQuietly("chflags", flag, HELPER_PLIST.toString());
    }

    @Override
    public Set<String> resetPrograms() {
        return RESET;
    }

    /**
     * Stops the agent and every helper, then removes the app, its launchd files, its data, its
     * browser policies and its part of /etc/hosts.
     */
    static String removalScript(Path root, Path agentDir) {
        StringBuilder prefs = new StringBuilder();
        List<String> bundles = new ArrayList<>(List.of(CHROMIUM_BUNDLES));
        bundles.add(FIREFOX_BUNDLE);
        for (String b : bundles) {
            String file = shQuote(unix(MANAGED_PREFS.resolve(b + ".plist")));
            String mine = shQuote(unix(MANAGED_PREFS.resolve(".mbsi-" + b)));
            prefs.append("[ -f ").append(mine).append(" ] && rm -f ").append(file).append(' ').append(mine).append('\n');
        }
        return String.join("\n",
            "sleep 2",
            "R=" + shQuote(unix(root)),
            "chflags -R noschg \"$R\" 2>/dev/null",
            "chflags noschg " + unix(AGENT_PLIST) + " " + unix(HELPER_PLIST) + " 2>/dev/null",
            "launchctl bootout system/" + AGENT_LABEL + " 2>/dev/null",
            "for u in $(who | awk '$2 == \"console\" {print $1}'); do",
            "  id=$(id -u \"$u\" 2>/dev/null) && launchctl bootout gui/$id/" + HELPER_LABEL + " 2>/dev/null",
            "done",
            // [/] keeps this script's own command line from matching.
            "pkill -f '[/]Library/MBSI/' 2>/dev/null",
            "rm -rf \"$R\" " + shQuote(unix(agentDir)),
            "rm -f /usr/local/bin/mbsi " + unix(AGENT_PLIST) + " " + unix(HELPER_PLIST),
            prefs.toString().trim(),
            "killall cfprefsd 2>/dev/null",
            "sed -i '' '/^# >>> Curbox for PC: websites blocked by your admin/,/^# <<< Curbox for PC/d' /etc/hosts",
            "dscacheutil -flushcache; killall -HUP mDNSResponder 2>/dev/null",
            "rm -f \"$0\" \"$0.plist\"",
            // Last: ends this script's own launchd job, and with it this script.
            "launchctl bootout system/" + REMOVER_LABEL + " 2>/dev/null",
            "exit 0");
    }

    static final String REMOVER_LABEL = "uz.mbsi.remove";

    /**
     * The removal as a launchd job of its own, run once. A child of the agent would not do:
     * "launchctl bootout" of the agent ends every process of its job, nohup or not.
     */
    static String removerPlist(String script) {
        return plistHead()
            + "  <key>Label</key>\n  <string>" + REMOVER_LABEL + "</string>\n"
            + args("/bin/sh", script)
            + "  <key>RunAtLoad</key>\n  <true/>\n"
            + "  <key>LaunchOnlyOnce</key>\n  <true/>\n"
            + "  <key>AbandonProcessGroup</key>\n  <true/>\n"
            + "</dict>\n</plist>\n";
    }

    @Override
    public boolean removeEverything(String appPath, Path agentDir) {
        Path root = appRoot(appPath == null ? null : Paths.get(appPath).getParent());
        if (root == null || !agentDir.equals(AGENT_DIR)) return false;
        try {
            Path script = Files.createTempFile("mbsi-remove", ".sh");
            Files.write(script, removalScript(root, agentDir).getBytes(StandardCharsets.UTF_8));
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
            Path plist = Paths.get(script + ".plist");
            Files.write(plist, removerPlist(script.toString()).getBytes(StandardCharsets.UTF_8));
            Files.setPosixFilePermissions(plist, PosixFilePermissions.fromString("rw-------"));
            PcLinux.run("launchctl", "bootout", "system/" + REMOVER_LABEL);
            Process p = new ProcessBuilder("launchctl", "bootstrap", "system", plist.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectErrorStream(true).start();
            if (p.waitFor() == 0) return true;
            // Not as root (a test run): the old way, which works while no agent job is booted out.
            new ProcessBuilder("/usr/bin/nohup", "/bin/sh", script.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectErrorStream(true).start();
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException e) {
            System.out.println("Could not start the removal: " + e);
            return false;
        }
    }

    /** Users at the screen: `who` lists each fast user switching session as "console". */
    static Set<String> consoleUsers() {
        return consoleUsers(PcLinux.run("who"));
    }

    static Set<String> consoleUsers(String who) {
        Set<String> users = new TreeSet<>();
        for (String line : who.split("\n")) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 2 || !"console".equals(parts[1])) continue;
            String name = parts[0];
            if (name.equals("root") || name.startsWith("_") || !name.matches("[A-Za-z0-9._-]{1,64}")) continue;
            users.add(name);
        }
        return users;
    }

    @Override
    public Set<String> signedInUsers() {
        Set<String> users = new TreeSet<>();
        for (String name : consoleUsers()) users.add(PcUser.userKey(name));
        users.remove("");
        return users;
    }

    // ------------------------------------------------------------ helper side

    @Override
    public ProcessBuilder frontWindowReader() {
        return new ProcessBuilder("/bin/sh", "-c", TRACKER_SCRIPT);
    }

    @Override
    public String usageKey(String program) {
        String key = appKey(program);
        return key == null ? "" : key;
    }

    @Override
    public Set<String> idleFrontPrograms() {
        return TRACK_SKIP;
    }
}
