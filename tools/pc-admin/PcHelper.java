import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The helper in each signed in user's session. The agent runs as the system and cannot see
 * the user's desktop, so the helper does that part: it counts use of the program in front
 * and, from version 3.1, reports it to the agent on 127.0.0.1 instead of writing files.
 *
 * The helper runs as the student and could be closed or changed by them, so it never holds
 * the admin link: the agent checks the helper key, keeps the counts in its own folder, and
 * counts the time itself when no helper answers.
 */
final class PcHelper {

    static final long SAMPLE_MS = 5_000L;
    static final long IDLE_MS = 120_000L;
    static final long POLL_MS = 5_000L;
    static final long SEND_MS = 60_000L;

    private static final Object LOCK = new Object();
    /** Use counted since the last report the agent accepted: date -> program -> ms. */
    private static final Map<String, Map<String, Long>> unsent = new TreeMap<>();
    private static final String HELPER_ID = CurboxAdmin.randomHex(8);
    private static long seq = 0;
    private static String user = "";

    private PcHelper() {
    }

    static void run() throws IOException, InterruptedException {
        Files.createDirectories(CurboxAdmin.DATA_DIR);
        FileChannel channel = FileChannel.open(
            CurboxAdmin.DATA_DIR.resolve("usage-helper.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        if (channel.tryLock() == null) {
            System.out.println("The helper is already running for this user.");
            channel.close();
            return;
        }
        if (CurboxAdmin.PACKAGED) CurboxAdmin.redirectLogs(CurboxAdmin.DATA_DIR, "curbox-usage.log");
        user = PcUser.userKey(System.getProperty("user.name", "user"));
        System.out.println("Helper running for " + user + ", agent on port " + PcUser.AGENT_PORT + ".");

        ScheduledExecutorService timer = Executors.newScheduledThreadPool(1);
        timer.scheduleWithFixedDelay(() -> PcUser.safely("helper poll", PcHelper::poll), 0, POLL_MS, TimeUnit.MILLISECONDS);
        timer.scheduleWithFixedDelay(() -> PcUser.safely("helper report", PcHelper::report), SEND_MS, SEND_MS, TimeUnit.MILLISECONDS);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> PcUser.safely("last report", PcHelper::report)));
        readFrontWindow();
    }

    /** Counts 5 seconds for the program in front, unless nobody touched the keyboard or mouse for 2 minutes. */
    static void readFrontWindow() throws IOException, InterruptedException {
        PcOs os = PcUser.os();
        while (true) {
            Process p = os.frontWindowReader().redirectErrorStream(true).start();
            Thread stopReader = new Thread(p::destroyForcibly);
            Runtime.getRuntime().addShutdownHook(stopReader);
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String[] parts = line.trim().split("\\|", -1);
                    if (parts.length != 3) continue;
                    long idle;
                    try {
                        idle = Long.parseLong(parts[1]);
                    } catch (NumberFormatException e) {
                        continue;
                    }
                    String program = parts[2].trim();
                    if (program.isEmpty() || idle >= IDLE_MS) continue;
                    String key = os.usageKey(program);
                    if (os.idleFrontPrograms().contains(key)) continue;
                    synchronized (LOCK) {
                        unsent.computeIfAbsent(LocalDate.now().toString(), k -> new TreeMap<>()).merge(key, SAMPLE_MS, Long::sum);
                    }
                }
            }
            Runtime.getRuntime().removeShutdownHook(stopReader);
            System.out.println("The front window reader stopped; starting it again in 30 seconds.");
            Thread.sleep(30_000L);
        }
    }

    /** Tells the agent this user's helper is alive. Later versions also get messages here. */
    static void poll() throws IOException {
        call("GET", "/helper/poll?user=" + URLEncoder.encode(user, "UTF-8"), null);
    }

    /** Sends the use counted since the last accepted report; kept for the next try when the agent is away. */
    static void report() throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        synchronized (LOCK) {
            if (unsent.isEmpty()) return;
            Map<String, Object> days = new TreeMap<>();
            unsent.forEach((date, programs) -> days.put(date, new TreeMap<>(programs)));
            body.put("user", user);
            body.put("helperId", HELPER_ID);
            body.put("seq", ++seq);
            body.put("days", days);
        }
        int code = call("POST", "/helper/usage", CurboxAdmin.Json.write(body));
        if (code != 200) return;
        synchronized (LOCK) {
            // Subtract what was sent; anything counted meanwhile stays for the next report.
            @SuppressWarnings("unchecked")
            Map<String, Map<String, Long>> sent = (Map<String, Map<String, Long>>) (Map<?, ?>) body.get("days");
            sent.forEach((date, programs) -> {
                Map<String, Long> left = unsent.get(date);
                if (left == null) return;
                programs.forEach((program, ms) -> {
                    long rest = left.getOrDefault(program, 0L) - ms;
                    if (rest > 0) left.put(program, rest); else left.remove(program);
                });
                if (left.isEmpty()) unsent.remove(date);
            });
        }
    }

    /** The agent's key changes with each agent start, so it is read for every call. */
    static String helperKey() {
        try {
            return new String(Files.readAllBytes(PcUser.helperKeyFile()), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "";
        }
    }

    static int call(String method, String path, String json) throws IOException {
        String key = helperKey();
        if (key.isEmpty()) return 0;
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + PcUser.AGENT_PORT + path).openConnection();
        c.setConnectTimeout(3000);
        c.setReadTimeout(5000);
        c.setRequestMethod(method);
        c.setRequestProperty("X-Helper-Key", key);
        if (json != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = c.getOutputStream()) {
                out.write(json.getBytes(StandardCharsets.UTF_8));
            }
        }
        try {
            int code = c.getResponseCode();
            try (InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream()) {
                if (in != null) in.readAllBytes();
            }
            return code;
        } finally {
            c.disconnect();
        }
    }
}
