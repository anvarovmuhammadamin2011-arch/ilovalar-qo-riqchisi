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
        linkFile();
        resetGuard();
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
