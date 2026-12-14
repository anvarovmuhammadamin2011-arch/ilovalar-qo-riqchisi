import com.sun.net.httpserver.HttpServer;

import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks for the computer agent's rule logic that need no admin rights and change nothing
 * on this computer. Run after building: java -cp <classes> PcSelfTest
 */
final class PcSelfTest {

    private static int failed = 0;
    private static int passed = 0;

    public static void main(String[] args) {
        hostsFile();
        schedules();
        windowsNames();
        programList();
        userNames();
        linuxParts();
        macParts();
        linkFile();
        resetGuard();
        reportWorkbook();
        agent();
        for (String problem : IosDns.selfTest()) check(problem, false);
        check("iPhone DNS and profile", IosDns.selfTest().isEmpty());
        securityHeaders();
        loginLockout();
        System.out.println(passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    static void hostsFile() {
        for (String nl : Arrays.asList("\r\n", "\n")) {
            String original = "127.0.0.1 localhost" + nl + "# keep me" + nl;
            List<String> sites = Arrays.asList("YouTube.com", "www.tiktok.com", "bad site", "x.com/path", "-bad.com");
            String added = PcUser.hostsText(original, sites, nl);
            check("hosts keeps other lines", added.startsWith("127.0.0.1 localhost" + nl + "# keep me" + nl));
            check("hosts blocks the domain", added.contains("0.0.0.0 youtube.com" + nl));
            check("hosts blocks www", added.contains("0.0.0.0 www.youtube.com" + nl));
            check("hosts blocks m", added.contains("0.0.0.0 m.youtube.com" + nl));
            check("hosts strips www from the bare name", added.contains("0.0.0.0 tiktok.com" + nl));
            check("hosts skips text that is not a domain", !added.contains("bad") && !added.contains("x.com"));
            check("hosts uses one kind of line break", nl.equals("\n") ? !added.contains("\r") : !added.replace("\r\n", "").contains("\n"));
            check("hosts rewrite is stable", PcUser.hostsText(added, sites, nl).equals(added));
            check("hosts with no sites removes MBSI's part", PcUser.hostsText(added, Collections.emptyList(), nl).equals(original));
        }
    }

    static void schedules() {
        Map<String, Object> morning = schedule(Arrays.asList(1), "09:00", "10:00");
        LocalDateTime monday = LocalDateTime.of(2026, 11, 30, 9, 30); // a Monday
        check("schedule on during its hours", PcUser.scheduleActive(morning, monday));
        check("schedule off at its end", !PcUser.scheduleActive(morning, monday.withHour(10).withMinute(0)));
        check("schedule off on other days", !PcUser.scheduleActive(morning, monday.plusDays(1)));
        Map<String, Object> night = schedule(Arrays.asList(1), "22:00", "06:00");
        check("overnight schedule runs past midnight", PcUser.scheduleActive(night, monday.plusDays(1).withHour(5)));
        check("overnight schedule ends in the morning", !PcUser.scheduleActive(night, monday.plusDays(1).withHour(6)));
        morning.put("enabled", false);
        check("disabled schedule is off", !PcUser.scheduleActive(morning, monday));
    }

    static void windowsNames() {
        PcWindows w = PcWindows.INSTANCE;
        check("windows key from a path", w.blockKey("C:\\Apps\\Telegram.EXE").equals("telegram.exe"));
        check("windows key adds .exe", w.blockKey("chrome").equals("chrome.exe"));
        check("windows usage key", w.usageKey("Code").equals("code.exe"));
        check("explorer is essential", w.essential().contains("explorer.exe"));
    }

    static void programList() {
        Map<String, String> byKey = new LinkedHashMap<>();
        byKey.put("zoom.exe", "Zoom");
        byKey.put("chrome.exe", "chrome");
        byKey.put("steam.exe", "Steam");
        List<Map<String, Object>> list = PcUser.programList(byKey);
        check("program list sorted by label", list.get(0).get("p").equals("chrome.exe") && list.get(2).get("l").equals("Zoom"));
    }

    static void userNames() {
        check("user key drops the computer name", PcUser.userKey("SCHOOL-PC\\Ali").equals("ali"));
        check("user key keeps a plain name", PcUser.userKey("ali").equals("ali"));
        check("user key makes odd names safe", PcUser.userKey("Ali Valiyev").equals("ali_valiyev"));
        check("user key of nothing is empty", PcUser.userKey(null).isEmpty());
    }

    static void linuxParts() {
        PcLinux l = PcLinux.INSTANCE;
        String telegram = "[Desktop Entry]\nType=Application\nName=Telegram Desktop\nName[uz]=Telegram\nExec=/usr/bin/Telegram -- %u\n";
        String[] e = PcLinux.desktopEntry(telegram);
        check("desktop entry name and program", e != null && e[0].equals("Telegram Desktop") && l.blockKey(e[1]).equals("telegram"));
        check("hidden desktop entry skipped", PcLinux.desktopEntry("[Desktop Entry]\nType=Application\nName=X\nExec=x\nNoDisplay=true\n") == null);
        check("terminal entry skipped", PcLinux.desktopEntry("[Desktop Entry]\nType=Application\nName=Top\nExec=htop\nTerminal=true\n") == null);
        check("action section ignored", PcLinux.desktopEntry("[Desktop Entry]\nType=Application\nName=Firefox\nExec=firefox %u\n[Desktop Action new]\nExec=other\n")[1].equals("firefox"));
        check("env before program", PcLinux.execProgram("env BAMF_DESKTOP_FILE_HINT=/x.desktop /snap/bin/telegram-desktop -- %u").equals("telegram-desktop"));
        check("flatpak command", PcLinux.execProgram("/usr/bin/flatpak run --branch=stable --arch=x86_64 --command=telegram-desktop org.telegram.desktop").equals("telegram-desktop"));
        check("flatpak app id", PcLinux.execProgram("/usr/bin/flatpak run org.mozilla.firefox @@u %u @@").equals("firefox"));
        check("chrome launcher means chrome", l.blockKey("google-chrome-stable").equals("chrome"));
        check("usr is admin installed", PcLinux.adminFolder("/usr/bin/firefox") && PcLinux.adminFolder("/snap/telegram-desktop/1/Telegram"));
        check("home and usb are not", !PcLinux.adminFolder("/home/ali/game/run") && !PcLinux.adminFolder("/media/ali/USB/game")
            && !PcLinux.adminFolder("/tmp/x") && !PcLinux.adminFolder("/usr/../home/ali/x"));
        check("session ids", PcLinux.sessionIds("     2 1000 ali  seat0 tty2\nc1 120 gdm seat0 tty1\n").equals(Arrays.asList("2", "c1")));
        Map<String, String> s = PcLinux.properties("Name=ali\nUser=1000\nType=x11\nClass=user\nState=active\nDisplay=:0\nRemote=no\n");
        check("desktop session", PcLinux.isDesktop(s) && s.get("Display").equals(":0"));
        s.put("Class", "greeter");
        check("greeter is not a person", !PcLinux.isDesktop(s));
        check("tty session is not a desktop", !PcLinux.isDesktop(PcLinux.properties("Name=ali\nType=tty\nClass=user\nState=active\n")));
        check("os release name", PcLinux.osRelease("NAME=\"Ubuntu\"\nPRETTY_NAME=\"Ubuntu 24.04.1 LTS\"\n").equals("Ubuntu 24.04.1 LTS"));
        String unit = PcLinux.serviceUnit("/opt/mbsi/bin/mbsi");
        check("service runs the agent privately", unit.contains("ExecStart=/opt/mbsi/bin/mbsi --agent") && unit.contains("UMask=0077") && unit.contains("Restart=always"));
        check("linux hosts use LF", PcUser.hostsText("127.0.0.1 localhost\n", Arrays.asList("tiktok.com"), l.hostsNewline()).indexOf('\r') < 0);
        check("mbsi itself is essential", l.essential().contains("mbsi") && CurboxAdmin.isEssentialApp("linux", "gnome-shell"));
    }

    static void macParts() {
        PcMac m = PcMac.INSTANCE;
        check("mac app key from bundle", PcMac.appKey("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome").equals("google chrome"));
        check("mac helper counts as its app", PcMac.appKey("/Applications/Google Chrome.app/Contents/Frameworks/X.framework/Helpers/Google Chrome Helper (Renderer).app/Contents/MacOS/Google Chrome Helper (Renderer)").equals("google chrome"));
        check("mac plain program", PcMac.appKey("/usr/bin/python3").equals("python3") && PcMac.appKey(" ") == null);
        check("mac block key from name", m.blockKey("Telegram.app").equals("telegram") && m.blockKey("/Applications/Steam.app/").equals("steam") && m.blockKey("Discord").equals("discord"));
        check("mac block keys pass the server check", CurboxAdmin.cleanAppKey("mac", m.blockKey("Google Chrome.app")).equals("google chrome")
            && CurboxAdmin.cleanAppKey("mac", "bad;name").isEmpty());
        check("mac admin folders", PcMac.adminFolder("/Applications/Steam.app/Contents/MacOS/steam_osx") && PcMac.adminFolder("/System/Library/CoreServices/Finder.app/x"));
        check("mac user folders are not", !PcMac.adminFolder("/Users/ali/Downloads/Game.app/Contents/MacOS/Game")
            && !PcMac.adminFolder("/private/var/folders/ab/T/AppTranslocation/X/d/Game.app/Contents/MacOS/Game")
            && !PcMac.adminFolder("/Volumes/USB/Game.app/x") && !PcMac.adminFolder("/Applications/../Users/ali/x"));
        check("mac erase is guarded", m.resetPrograms().contains(PcMac.appKey("/System/Library/CoreServices/Erase Assistant.app/Contents/MacOS/Erase Assistant"))
            && m.resetPrograms().contains(PcMac.appKey("/Applications/Install macOS Sonoma.app/Contents/MacOS/InstallAssistant")));
        check("mac guarded names are not essential", m.resetPrograms().stream().noneMatch(p -> m.essential().contains(p)));
        check("mac essentials", m.essential().contains("finder") && m.essential().contains("loginwindow") && CurboxAdmin.isEssentialApp("mac", "Dock"));
        check("mac console users", PcMac.consoleUsers("ali      console  Dec  4 10:00 \nali      ttys000  Dec  4 10:05 \n_mbsetupuser console Dec 4\nroot console Dec 4\nvali console Dec 4 11:00\n")
            .equals(new java.util.TreeSet<>(Arrays.asList("ali", "vali"))));
        String agent = PcMac.agentPlist("/Library/MBSI/bin/mbsi");
        check("mac agent plist", agent.contains("<string>/Library/MBSI/bin/mbsi</string>") && agent.contains("<string>--agent</string>")
            && agent.contains("<key>KeepAlive</key>") && agent.contains("<key>AbandonProcessGroup</key>") && agent.contains("<integer>63</integer>"));
        check("mac helper plist", PcMac.helperPlist("/Library/MBSI/bin/mbsi").contains("<string>Aqua</string>"));
        check("mac plist escapes", PcMac.agentPlist("/a&b<c>").contains("/a&amp;b&lt;c&gt;"));
        String chrome = PcMac.chromiumPolicy(true, Arrays.asList("youtube.com/shorts", "tiktok.com"));
        check("mac chrome policy", chrome.contains("<key>DnsOverHttpsMode</key>\n  <string>off</string>") && chrome.contains("<string>youtube.com/shorts</string>"));
        check("mac chrome policy empty list", !PcMac.chromiumPolicy(true, Collections.emptyList()).contains("URLBlocklist"));
        String ff = PcMac.firefoxPolicy(true, Arrays.asList("*://*.tiktok.com/*"));
        check("mac firefox policy", ff.contains("<key>EnterprisePoliciesEnabled</key>") && ff.contains("<key>WebsiteFilter</key>") && ff.contains("<key>Locked</key>"));
        check("mac app root", PcMac.APP_ROOT.equals(PcMac.appRoot(java.nio.file.Paths.get("/Library/MBSI/bin")))
            && PcMac.appRoot(java.nio.file.Paths.get("/Users/ali/bin")) == null && PcMac.appRoot(java.nio.file.Paths.get("/Library")) == null);
        String remove = PcMac.removalScript(PcMac.APP_ROOT, PcMac.AGENT_DIR);
        check("mac removal quotes the data folder", remove.contains("'/Library/Application Support/MBSI'") && remove.contains("launchctl bootout system/uz.mbsi.agent"));
        check("mac removal runs as its own launchd job", PcMac.removerPlist("/tmp/r.sh").contains("<string>uz.mbsi.remove</string>") && PcMac.removerPlist("/tmp/r.sh").contains("<key>LaunchOnlyOnce</key>") && remove.trim().endsWith("launchctl bootout system/uz.mbsi.remove 2>/dev/null\nexit 0"));
        check("mac removal keeps others' policies", remove.contains("[ -f '/Library/Managed Preferences/.mbsi-com.google.Chrome' ] && rm -f"));
        check("mac launchctl disabled", PcMac.disabled("disabled services = {\n\t\"uz.mbsi.agent\" => disabled\n}") && PcMac.disabled("\t\"uz.mbsi.agent\" => true")
            && !PcMac.disabled("\t\"uz.mbsi.agent\" => enabled") && !PcMac.disabled("\t\"other\" => disabled"));
        check("mac usage key", m.usageKey("/Applications/Telegram.app/Contents/MacOS/Telegram").equals("telegram") && m.idleFrontPrograms().contains("loginwindow"));
        check("mac sh quote", PcMac.shQuote("it's").equals("'it'\\''s'"));
        check("mac is a computer", CurboxAdmin.isPc("mac") && CurboxAdmin.normalizePlatform("Mac").equals("mac"));
        if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("mac")) {
            // On a real Mac (the build runner): the system answers as PcMac expects. Reads only.
            check("live: picked for this Mac", PcOs.current() == m);
            check("live: macOS version", m.osVersion().matches("macOS [0-9][0-9.]*"));
            check("live: computer name", !m.computerName().isEmpty());
            List<Map<String, Object>> programs = m.scanPrograms(null);
            check("live: programs found", programs != null && programs.stream().anyMatch(p -> "safari".equals(p.get("p"))));
            check("live: own process key", "java".equals(m.processKey(ProcessHandle.current())));
            check("live: hosts file", java.nio.file.Files.isRegularFile(m.defaultHostsFile()));
        }
    }

    static void linkFile() {
        Map<String, String> f = PcUser.parseLinkFile("﻿# MBSI\r\nserver=https://mbsi-server.onrender.com\r\n KEY = mbsi-0123456789abcdef0123456789abcdef \r\n\r\nnot a line\r\n");
        check("link file server", "https://mbsi-server.onrender.com".equals(f.get("server")));
        check("link file key, any case and spaces", "mbsi-0123456789abcdef0123456789abcdef".equals(f.get("key")));
        check("link file skips comments and junk", f.size() == 2);
        check("move to https", CurboxAdmin.safeMoveUrl("https://mbsi.example.uz"));
        check("move to local test server", CurboxAdmin.safeMoveUrl("http://127.0.0.1:8897"));
        check("no move to plain http", !CurboxAdmin.safeMoveUrl("http://evil.example.com"));
        check("no move to odd addresses", !CurboxAdmin.safeMoveUrl("https://a.uz\"x") && !CurboxAdmin.safeMoveUrl("https://user@a.uz") && !CurboxAdmin.safeMoveUrl("file:///c:/x"));

        // Uninstall only with the admin's code: the lock and the removal stay in MBSI's own places.
        check("linux app root from bin", java.nio.file.Paths.get("/opt/mbsi").equals(PcLinux.appRoot(java.nio.file.Paths.get("/opt/mbsi/bin"))));
        check("linux lock never outside /opt", PcLinux.appRoot(java.nio.file.Paths.get("/home/ali/bin")) == null);
        String linuxRemove = PcLinux.removalScript(java.nio.file.Paths.get("/opt/mbsi"), java.nio.file.Paths.get("/var/lib/mbsi"));
        check("linux removal spares its own script", linuxRemove.contains("pkill -f '[/]opt/mbsi/'") && !linuxRemove.contains("rm -rf /\n"));
        check("linux removal unlocks first", linuxRemove.indexOf("chattr -R -i") < linuxRemove.indexOf("rm -rf"));
        String winRemove = PcWindows.removalScript("C:\\Program Files\\Curbox for PC\\Curbox for PC.exe", java.nio.file.Paths.get("C:\\ProgramData\\Curbox for PC"), 42);
        check("windows removal waits for the agent", winRemove.startsWith("$ErrorActionPreference") && winRemove.contains("Wait-Process -Id 42"));
        check("windows removal quotes paths", winRemove.contains("'C:\\Program Files\\Curbox for PC'") && PcWindows.psQuote("it's").equals("'it''s'"));
        check("windows removal ends with its own task", winRemove.trim().endsWith("schtasks /Delete /TN 'MBSI Remove' /F | Out-Null"));
        PcLinux l = PcLinux.INSTANCE;
        check("hyprland and omarchy parts are essential", l.essential().contains("hyprland") && l.essential().contains("waybar") && l.idleFrontPrograms().contains("hyprlock"));
    }

    /** Reset this PC and System Restore need the admin's code on a linked Windows computer. */
    static void resetGuard() {
        PcWindows w = PcWindows.INSTANCE;
        check("reset and restore are guarded", w.resetPrograms().contains("systemreset.exe") && w.resetPrograms().contains("rstrui.exe"));
        check("guarded names are process keys", w.resetPrograms().stream().allMatch(p -> w.blockKey(p).equals(p) && !w.essential().contains(p)));
        check("linux guards nothing", PcLinux.INSTANCE.resetPrograms().isEmpty() && PcLinux.INSTANCE.recoveryEnvironment(false) == null);

        long now = 1_000_000_000L;
        check("guarded while linked", PcUser.resetGuarded(true, now, 0L));
        check("not guarded when not linked", !PcUser.resetGuarded(false, now, 0L));
        check("allowed inside the code's window", !PcUser.resetGuarded(true, now, now + PcUser.RESET_WINDOW_MS));
        check("guarded again when the window ends", PcUser.resetGuarded(true, now + PcUser.RESET_WINDOW_MS, now + PcUser.RESET_WINDOW_MS));

        check("page opens for the user who reset", PcUser.resetPromptFor("ali", "ali", now, now + 3000) == now);
        check("page not for another user", PcUser.resetPromptFor("vali", "ali", now, now + 3000) == 0);
        check("page for everyone when the owner is unknown", PcUser.resetPromptFor("vali", "", now, now + 3000) == now);
        check("old reset opens no page", PcUser.resetPromptFor("ali", "ali", now, now + PcUser.RESET_PROMPT_SHOW_MS) == 0
            && PcUser.resetPromptFor("ali", "ali", 0L, now) == 0);

        String en = "\r\nWindows Recovery Environment (Windows RE) and system reset configuration\r\nInformation:\r\n\r\n"
            + "    Windows RE status:         Enabled\r\n"
            + "    Windows RE location:       \\\\?\\GLOBALROOT\\device\\harddisk0\\partition4\\Recovery\\WindowsRE\r\n"
            + "    Boot Configuration Data (BCD) identifier: 5a8c1b2e-0000-11ee-9a0b-000000000000\r\n"
            + "    Recovery image location:   \r\n    Recovery image index:      0\r\n\r\nREAGENTC.EXE: Operation Successful.\r\n";
        check("reagentc enabled", Boolean.TRUE.equals(PcWindows.parseReagentInfo(en)));
        check("reagentc disabled", Boolean.FALSE.equals(PcWindows.parseReagentInfo(en.replace("Enabled", "Disabled")
            .replace("\\\\?\\GLOBALROOT\\device\\harddisk0\\partition4\\Recovery\\WindowsRE", ""))));
        check("reagentc russian words", Boolean.FALSE.equals(PcWindows.parseReagentInfo("Состояние среды восстановления Windows:  Отключено\n"))
            && Boolean.TRUE.equals(PcWindows.parseReagentInfo("Состояние среды восстановления Windows:  Включено\n")));
        check("reagentc unknown is never off", PcWindows.parseReagentInfo("REAGENTC.EXE: Access is denied.\r\n") == null
            && PcWindows.parseReagentInfo("") == null);

        PcUser.CodeTries tries = new PcUser.CodeTries();
        check("code tries count down", tries.fail(now) == 4 && tries.fail(now) == 3 && tries.lockedSeconds(now) == 0);
        tries.fail(now);
        tries.fail(now);
        check("fifth wrong code locks", tries.fail(now) == 0 && tries.lockedSeconds(now) == 15 * 60);
        check("lock ends", tries.lockedSeconds(now + PcUser.CodeTries.LOCK_MS) == 0 && tries.fail(now + PcUser.CodeTries.LOCK_MS) == 4);
        tries.clear();
        check("right code clears tries", tries.fail(now) == 4);
        String verifier = CurboxAdmin.hashPassword("482913");
        check("code checked against the server's hash", CurboxAdmin.verifyPassword("482913", verifier) && !CurboxAdmin.verifyPassword("482914", verifier));

        String winRemove = PcWindows.removalScript("C:\\Program Files\\Curbox for PC\\Curbox for PC.exe", java.nio.file.Paths.get("C:\\ProgramData\\Curbox for PC"), 42);
        check("windows removal turns recovery back on", winRemove.contains("reagentc /enable"));
    }

    /**
     * The report workbook is a zip of XML parts. Excel refuses a broken one, so check that every
     * part is there and that text is escaped.
     */
    static void reportWorkbook() {
        try {
            Xlsx book = Xlsx.create("Screen time");
            book.sheet("Summary").title("Curbox report").row("Alisher & <Malika>", 12.5).row("Nobody", null);
            Xlsx.Sheet users = book.sheet("Users").header("User", "Total (min)").row("Alisher", 12.5);
            users.freeze(1);
            check("xlsx keeps a sheet name", users.name.equals("Users"));
            check("xlsx renames a repeated sheet", book.sheet("Users").name.equals("Users 2"));
            check("xlsx makes a sheet name legal", book.sheet("A/B:C*D?E").name.equals("A B C D E"));

            Map<String, String> parts = unzip(book.bytes());
            check("xlsx has content types", parts.containsKey("[Content_Types].xml"));
            check("xlsx has a workbook and styles", parts.containsKey("xl/workbook.xml") && parts.containsKey("xl/styles.xml"));
            check("xlsx has one file per sheet", parts.containsKey("xl/worksheets/sheet1.xml")
                && parts.containsKey("xl/worksheets/sheet2.xml") && parts.containsKey("xl/worksheets/sheet3.xml")
                && parts.containsKey("xl/worksheets/sheet4.xml"));
            String summary = parts.get("xl/worksheets/sheet1.xml");
            check("xlsx escapes text", summary.contains("Alisher &amp; &lt;Malika&gt;"));
            check("xlsx writes numbers as numbers", summary.contains("<v>12.5</v>"));
            check("xlsx skips empty cells", !summary.contains("r=\"B3\""));
            check("xlsx names columns", Xlsx.colName(0).equals("A") && Xlsx.colName(25).equals("Z") && Xlsx.colName(26).equals("AA"));
            check("xlsx keeps whole numbers whole", Xlsx.number(12.0).equals("12") && Xlsx.number(12.5).equals("12.5"));
            check("report minutes are minutes", CurboxAdmin.minutesOf(60_000) == 1.0 && CurboxAdmin.minutesOf(3_600_000) == 60.0);
        } catch (Exception e) {
            check("report workbook: " + e, false);
        }
    }

    static Map<String, String> unzip(byte[] bytes) throws Exception {
        Map<String, String> parts = new LinkedHashMap<>();
        try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(bytes))) {
            for (java.util.zip.ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                parts.put(entry.getName(), new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        return parts;
    }

    /** The agent's command reading: Uzbek and English phrases land on the right action. */
    static void agent() {
        check("agent most used apps (uz)", CurboxAdmin.agentIntent(CurboxAdmin.agentNormalize(
            "eng ko'p ishlatiladigan ilovalarni chiqar")) == CurboxAdmin.AgentIntent.TOP_APPS);
        check("agent most used apps (en)", CurboxAdmin.agentIntent(CurboxAdmin.agentNormalize(
            "show most used apps")) == CurboxAdmin.AgentIntent.TOP_APPS);
        check("agent top devices", CurboxAdmin.agentIntent(CurboxAdmin.agentNormalize(
            "bugun kim ko'p ishlatdi")) == CurboxAdmin.AgentIntent.TOP_DEVICES);
        check("agent block app", CurboxAdmin.agentIntent(CurboxAdmin.agentNormalize(
            "telegramni blokla")) == CurboxAdmin.AgentIntent.BLOCK_APP);
        check("agent unblock app", CurboxAdmin.agentIntent(CurboxAdmin.agentNormalize(
            "telegramga ruxsat ber")) == CurboxAdmin.AgentIntent.UNBLOCK_APP);
        check("agent block site", CurboxAdmin.agentIntent(CurboxAdmin.agentNormalize(
            "youtube.com saytini blokla")) == CurboxAdmin.AgentIntent.BLOCK_SITE);
        check("agent bare domain is a site", CurboxAdmin.agentIntent(CurboxAdmin.agentNormalize(
            "youtube.com ni blokla")) == CurboxAdmin.AgentIntent.BLOCK_SITE);
        check("agent package is not a site", CurboxAdmin.agentIntent(CurboxAdmin.agentNormalize(
            "com.whatsapp ni blokla")) == CurboxAdmin.AgentIntent.BLOCK_APP);
        check("agent online", CurboxAdmin.agentIntent(CurboxAdmin.agentNormalize(
            "hozir onlayn qurilmalar")) == CurboxAdmin.AgentIntent.ONLINE);
        check("agent offline", CurboxAdmin.agentIntent(CurboxAdmin.agentNormalize(
            "ulanmagan qurilmalar")) == CurboxAdmin.AgentIntent.OFFLINE);
        check("agent pending", CurboxAdmin.agentIntent(CurboxAdmin.agentNormalize(
            "tasdiq kutayotgan qurilmalar")) == CurboxAdmin.AgentIntent.PENDING);
        check("agent help", CurboxAdmin.agentIntent(CurboxAdmin.agentNormalize("yordam"))
            == CurboxAdmin.AgentIntent.HELP);
        check("agent unknown", CurboxAdmin.agentIntent(CurboxAdmin.agentNormalize("ob-havo qanday"))
            == CurboxAdmin.AgentIntent.UNKNOWN);
        check("agent ranges", CurboxAdmin.agentRange("bugun")[1] == 1
            && CurboxAdmin.agentRange("kecha")[0] == 1 && CurboxAdmin.agentRange("kecha")[1] == 1
            && CurboxAdmin.agentRange("so'nggi 3 kun")[1] == 3
            && CurboxAdmin.agentRange("oxirgi oyda")[1] == 30
            && CurboxAdmin.agentRange("ilovalar")[1] == 7);
        check("agent candidate keeps the app name", CurboxAdmin.agentCandidate(
            CurboxAdmin.agentNormalize("hamma qurilmada telegramni blokla")).contains("telegram"));
        check("agent durations", CurboxAdmin.agentFmtMs(90 * 60000, true).equals("1 soat 30 daqiqa")
            && CurboxAdmin.agentFmtMs(5 * 60000, false).equals("5 min")
            && CurboxAdmin.agentFmtMs(3600000, false).equals("1 h"));

        String schemas = CurboxAdmin.Json.write(CurboxAdmin.agentToolSchemas());
        check("agent tools cover reports and blocking", schemas.contains("\"top_apps\"") && schemas.contains("\"top_devices\"")
            && schemas.contains("\"block_app\"") && schemas.contains("\"unblock_site\""));
        Map<String, Object> hello = new LinkedHashMap<>();
        hello.put("role", "user");
        hello.put("content", "salom");
        String request = CurboxAdmin.Json.write(CurboxAdmin.agentChatRequest(List.of(hello)));
        check("agent chat request carries model and tools", request.contains(CurboxAdmin.OPENROUTER_MODEL)
            && request.contains("\"tool_choice\":\"auto\"") && request.contains("salom"));
        check("agent model is set", !CurboxAdmin.OPENROUTER_MODEL.isEmpty());
    }

    /**
     * The headers every answer carries, over a real server on this computer, so a change in
     * securityHeaders is caught here instead of by a scan of the school computer.
     */
    static void securityHeaders() {
        HttpServer server = null;
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/lan", ex -> {
                CurboxAdmin.securityHeaders(ex, false);
                ex.sendResponseHeaders(204, -1);
                ex.close();
            });
            server.createContext("/web", ex -> {
                CurboxAdmin.securityHeaders(ex, true);
                ex.sendResponseHeaders(204, -1);
                ex.close();
            });
            server.start();
            int port = server.getAddress().getPort();

            HttpURLConnection lan = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/lan").toURL().openConnection();
            check("security: no type sniffing", "nosniff".equals(lan.getHeaderField("X-Content-Type-Options")));
            check("security: no framing", "DENY".equals(lan.getHeaderField("X-Frame-Options")));
            check("security: no referrer", "no-referrer".equals(lan.getHeaderField("Referrer-Policy")));
            check("security: content policy", String.valueOf(lan.getHeaderField("Content-Security-Policy"))
                .contains("frame-ancestors 'none'"));
            check("security: no HSTS on plain WiFi", lan.getHeaderField("Strict-Transport-Security") == null);
            check("security: no X-Powered-By", lan.getHeaderField("X-Powered-By") == null);
            lan.disconnect();

            HttpURLConnection web = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/web").toURL().openConnection();
            check("security: HSTS behind https", String.valueOf(web.getHeaderField("Strict-Transport-Security"))
                .startsWith("max-age="));
            web.disconnect();
        } catch (Exception e) {
            check("security headers server: " + e, false);
        } finally {
            if (server != null) server.stop(0);
        }
    }

    /** Wrong passwords lock the login, so nobody can guess at network speed. */
    static void loginLockout() {
        String key = "selftest:lockout";
        CurboxAdmin.clearFailures(key);
        for (int i = 1; i < CurboxAdmin.MAX_LOGIN_FAILURES; i++) CurboxAdmin.recordFailure(key);
        check("wrong logins stay open under the limit", CurboxAdmin.lockedSeconds(key) == 0);
        CurboxAdmin.recordFailure(key);
        check("the fifth wrong login locks", CurboxAdmin.lockedSeconds(key) > 0);
        check("the locked answer says 429 and how long", ((Number) CurboxAdmin.lockedError(300).get("retryAfter")).longValue() == 300);
        CurboxAdmin.clearFailures(key);
        check("a good login clears the lock", CurboxAdmin.lockedSeconds(key) == 0);
    }

    static Map<String, Object> schedule(List<Integer> days, String start, String end) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("days", days);
        s.put("start", start);
        s.put("end", end);
        return s;
    }

    static void check(String name, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + name);
        }
    }
}
