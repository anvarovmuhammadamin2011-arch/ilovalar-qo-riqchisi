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
