import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The admin features of the computer agent from version 3.1: messages, live view, asking for
 * more time and asking for a new program. The agent (as the system) talks to the admin; the
 * helper in the user's session shows the windows and takes the screen pictures, and reaches
 * these parts only through the agent, so it never holds the device token.
 */
final class PcFeatures {

    /** What this version tells the admin it can do. */
    static final List<String> FEATURES = List.of("messages", "liveView", "timeRequest", "installRequest");

    static final int MAX_FRAME_BYTES = 800_000;
    static final long FRAME_MIN_GAP_MS = 700L;
    /** A held program is shown to its user this long after it was last stopped. */
    static final long HELD_SHOW_MS = 10 * 60_000L;

    /** Messages the admin sent that no helper has shown yet. */
    static volatile List<Map<String, Object>> messages = new ArrayList<>();
    /** Messages a helper showed; sent to the admin with the next sync. */
    static final Set<String> seenMessages = ConcurrentHashMap.newKeySet();
    static volatile boolean liveView = false;
    static volatile long lastFrameMs = 0L;
    /** "Ask the admin" for new programs is on. */
    static volatile boolean installApproval = false;
    /** Local clock time until which new programs may start and are remembered. */
    static volatile long installAllowUntil = 0L;
    /** Programs the admin said yes to, by key. */
    static volatile Set<String> allowedPrograms = new LinkedHashSet<>();
    /** Last answer to a time request: "", "pending", "too_many" or "failed". */
    static volatile String timeRequestStatus = "";
    static volatile long timeRequestAt = 0L;

    /** Programs stopped because nobody approved them yet, by key. */
    static final Map<String, Map<String, Object>> held = new ConcurrentHashMap<>();
    /** Full paths of programs from user folders that may run: running when approval was turned on, or started while installs were allowed. */
    static final Set<String> knownPaths = ConcurrentHashMap.newKeySet();
    private static boolean knownLoaded = false;
    private static final Object KNOWN_LOCK = new Object();
    private static final Map<String, byte[]> images = new ConcurrentHashMap<>();

    /** Programs users install for themselves that Windows needs: never held. */
    static final Set<String> NEVER_HELD = Set.of(
        "onedrive.exe", "filecoauth.exe", "microsoft.sharepoint.exe", "ms-teams.exe", "teams.exe", "msedgewebview2.exe"
    );

    private PcFeatures() {
    }

    // ------------------------------------------------------------ sync with the admin

    /** Adds what the admin needs from this computer to a sync; returns the message ids sent as seen. */
    static Set<String> addToSync(Map<String, Object> body) {
        body.put("features", FEATURES);
        Set<String> seen = new LinkedHashSet<>(seenMessages);
        if (!seen.isEmpty()) body.put("seenMessages", new ArrayList<>(seen));
        return seen;
    }

    /** Reads the admin's answer to a sync. */
    static void readSync(Map<String, Object> parsed, Set<String> sentSeen) {
        seenMessages.removeAll(sentSeen);
        List<Map<String, Object>> fresh = new ArrayList<>();
        if (parsed.get("messages") instanceof List) {
            for (Object o : (List<?>) parsed.get("messages")) {
                if (!(o instanceof Map) || fresh.size() >= 10) continue;
                Map<?, ?> m = (Map<?, ?>) o;
                String id = String.valueOf(m.get("id"));
                if (!id.matches("[0-9a-f]{4,40}") || seenMessages.contains(id)) continue;
                Map<String, Object> copy = new LinkedHashMap<>();
                copy.put("id", id);
                copy.put("text", CurboxAdmin.limit(String.valueOf(m.get("text") == null ? "" : m.get("text")), 500));
                copy.put("image", Boolean.TRUE.equals(m.get("image")));
                fresh.add(copy);
            }
        }
        messages = fresh;
        liveView = Boolean.TRUE.equals(parsed.get("liveView"));
        long allowLeft = CurboxAdmin.num(parsed, "installAllowLeftMs");
        installAllowUntil = allowLeft > 0 ? System.currentTimeMillis() + Math.min(allowLeft, 2 * 3600_000L) : 0L;
        Set<String> allowed = new LinkedHashSet<>();
        for (String key : PcUser.stringList(parsed.get("allowedPrograms"))) allowed.add(key.toLowerCase(Locale.ROOT));
        allowedPrograms = allowed;
        for (String key : allowed) held.remove(key);
        setInstallApproval(Boolean.TRUE.equals(parsed.get("installApproval")));
    }

    /** The agent was released or removed: nothing more to show or send. */
    static void unlinked() {
        messages = new ArrayList<>();
        liveView = false;
        held.clear();
        setInstallApproval(false);
    }

    // ------------------------------------------------------------ new programs

    static Path knownFile() {
        return PcUser.agentDir().resolve("known-programs.json");
    }

    /** Turning approval on remembers what already runs from user folders; turning it off forgets. */
    static void setInstallApproval(boolean on) {
        synchronized (KNOWN_LOCK) {
            if (!knownLoaded) {
                knownLoaded = true;
                try {
                    if (Files.exists(knownFile())) {
                        Map<String, Object> saved = PcUser.parseObject(new String(Files.readAllBytes(knownFile()), StandardCharsets.UTF_8));
                        if (saved != null) knownPaths.addAll(PcUser.stringList(saved.get("paths")));
                    }
                } catch (IOException e) {
                    System.out.println("Could not read the known programs: " + e);
                }
            }
            boolean was = installApproval;
            installApproval = on;
            if (on && !was && !Files.exists(knownFile())) {
                ProcessHandle.allProcesses().forEach(p -> {
                    String path = userFolderPath(p);
                    if (path != null) knownPaths.add(path);
                });
                saveKnown();
                System.out.println("New programs now wait for the admin; " + knownPaths.size() + " running programs from user folders are kept.");
            } else if (!on && was) {
                knownPaths.clear();
                held.clear();
                try {
                    Files.deleteIfExists(knownFile());
                } catch (IOException ignored) {
                    // written again next time
                }
                System.out.println("New programs no longer wait for the admin.");
            }
        }
    }

    static void saveKnown() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> paths = new ArrayList<>(knownPaths);
        java.util.Collections.sort(paths);
        out.put("paths", paths);
        try {
            PcUser.writeAtomic(knownFile(), CurboxAdmin.Json.write(out));
        } catch (IOException e) {
            System.out.println("Could not save the known programs: " + e);
        }
    }

    /** The lower case path of a program outside the folders only admins can change; null otherwise. */
    static String userFolderPath(ProcessHandle process) {
        String path = process.info().command().orElse(null);
        if (path == null || path.isEmpty()) return null;
        if (PcUser.os().adminInstalled(path)) return null;
        return path.toLowerCase(Locale.ROOT);
    }

    /**
     * From the agent's two second check: true when this process is a program nobody approved,
     * started from a folder users can write to. It is stopped and its user can ask for it.
     */
    static boolean shouldHold(ProcessHandle process, String key, long now) {
        if (!installApproval || NEVER_HELD.contains(key) || allowedPrograms.contains(key)) return false;
        String path = userFolderPath(process);
        if (path == null || knownPaths.contains(path)) return false;
        if (now < installAllowUntil) {
            // An approved install: the installer and what it installs may run from now on.
            if (knownPaths.add(path)) {
                saveKnown();
                System.out.println("Kept " + key + ", started while installs were allowed.");
            }
            return false;
        }
        String user = PcUser.userKey(process.info().user().orElse(""));
        Map<String, Object> h = held.computeIfAbsent(key, k -> {
            Map<String, Object> entry = new ConcurrentHashMap<>();
            entry.put("pkg", k);
            entry.put("label", labelOf(path));
            entry.put("firstAt", now);
            entry.put("status", "");
            System.out.println("Holding new program " + k + " (" + path + ") for the admin.");
            return entry;
        });
        if (!user.isEmpty()) h.put("user", user);
        h.put("lastAt", now);
        return true;
    }

    /** "C:\Users\ali\Downloads\Game Setup.exe" -> "Game Setup". */
    static String labelOf(String path) {
        String name = path.substring(Math.max(path.lastIndexOf('\\'), path.lastIndexOf('/')) + 1);
        if (name.toLowerCase(Locale.ROOT).endsWith(".exe")) name = name.substring(0, name.length() - 4);
        return CurboxAdmin.limit(name, 80);
    }

    // ------------------------------------------------------------ helper routes

    /** What the helper of this user shows now. */
    static void addToPoll(Map<String, Object> out, String user) {
        out.put("messages", messages);
        out.put("liveView", liveView);
        out.put("limit", PcUser.limitState);
        out.put("timeRequest", System.currentTimeMillis() - timeRequestAt < 30 * 60_000L ? timeRequestStatus : "");
        List<Object> mine = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (Map<String, Object> h : held.values()) {
            if (now - CurboxAdmin.num(h, "lastAt") > HELD_SHOW_MS) continue;
            String owner = CurboxAdmin.str(h, "user");
            if (owner.isEmpty() || owner.equals(user)) mine.add(new LinkedHashMap<>(h));
        }
        out.put("held", mine);
    }

    /** Helper routes beyond poll and usage; false when the path is not one of them. */
    static boolean handle(HttpExchange ex, String method, String path) throws IOException {
        if ("POST".equals(method) && "/helper/seen".equals(path)) {
            Map<String, Object> body = CurboxAdmin.readJsonObject(ex);
            for (String id : PcUser.stringList(body.get("ids"))) {
                if (!id.matches("[0-9a-f]{4,40}")) continue;
                seenMessages.add(id);
                messages = new ArrayList<>(messages);
                messages.removeIf(m -> id.equals(m.get("id")));
            }
            CurboxAdmin.sendJson(ex, 200, CurboxAdmin.ok());
            return true;
        }
        if ("GET".equals(method) && "/helper/message-image".equals(path)) {
            sendImage(ex, CurboxAdmin.query(ex).getOrDefault("id", ""));
            return true;
        }
        if ("POST".equals(method) && "/helper/frame".equals(path)) {
            byte[] frame = CurboxAdmin.readBody(ex, MAX_FRAME_BYTES);
            long now = System.currentTimeMillis();
            boolean jpeg = frame.length > 3 && frame[0] == (byte) 0xFF && frame[1] == (byte) 0xD8;
            if (!liveView || !jpeg || now - lastFrameMs < FRAME_MIN_GAP_MS) {
                CurboxAdmin.sendJson(ex, 200, Map.of("ok", true, "liveView", liveView));
                return true;
            }
            lastFrameMs = now;
            int code = toAdmin("/api/device/screen-frame", frame, "image/jpeg").code;
            CurboxAdmin.sendJson(ex, code == 200 ? 200 : 502, Map.of("ok", code == 200, "liveView", liveView));
            return true;
        }
        if ("POST".equals(method) && "/helper/ask-time".equals(path)) {
            Map<String, Object> body = CurboxAdmin.readJsonObject(ex);
            long minutes = CurboxAdmin.num(body, "minutes");
            Map<String, Object> ask = new LinkedHashMap<>();
            ask.put("minutes", minutes >= 5 && minutes <= 60 ? minutes : 15);
            PcUser.Response r = toAdmin("/api/device/time-request", CurboxAdmin.Json.write(ask).getBytes(StandardCharsets.UTF_8), "application/json");
            timeRequestStatus = r.code == 200 ? "pending" : r.code == 429 ? "too_many" : "failed";
            timeRequestAt = System.currentTimeMillis();
            CurboxAdmin.sendJson(ex, 200, Map.of("ok", r.code == 200, "status", timeRequestStatus));
            return true;
        }
        if ("POST".equals(method) && "/helper/ask-install".equals(path)) {
            Map<String, Object> body = CurboxAdmin.readJsonObject(ex);
            Map<String, Object> h = held.get(CurboxAdmin.str(body, "pkg").toLowerCase(Locale.ROOT));
            if (h == null) {
                CurboxAdmin.sendJson(ex, 404, CurboxAdmin.error("not_held"));
                return true;
            }
            Map<String, Object> ask = new LinkedHashMap<>();
            ask.put("label", h.get("label"));
            ask.put("pkg", h.get("pkg"));
            PcUser.Response r = toAdmin("/api/device/install-request", CurboxAdmin.Json.write(ask).getBytes(StandardCharsets.UTF_8), "application/json");
            Map<String, Object> answer = r.code == 200 ? PcUser.parseObject(r.body) : null;
            String status = answer != null ? CurboxAdmin.str(answer, "status") : r.code == 429 ? "too_many" : "failed";
            h.put("status", status);
            if ("approved".equals(status)) held.remove(CurboxAdmin.str(h, "pkg"));
            CurboxAdmin.sendJson(ex, 200, Map.of("ok", r.code == 200, "status", status));
            return true;
        }
        return false;
    }

    /** A message picture, fetched from the admin once and kept while the message waits. */
    static void sendImage(HttpExchange ex, String id) throws IOException {
        boolean waiting = id.matches("[0-9a-f]{4,40}") && messages.stream().anyMatch(m -> id.equals(m.get("id")));
        if (!waiting) {
            CurboxAdmin.sendJson(ex, 404, CurboxAdmin.error("no_image"));
            return;
        }
        byte[] bytes = images.get(id);
        if (bytes == null) {
            Map<String, Object> current = PcUser.readLinkSnapshot();
            if (current == null) {
                CurboxAdmin.sendJson(ex, 409, CurboxAdmin.error("not_linked"));
                return;
            }
            HttpURLConnection c = (HttpURLConnection) new URL(CurboxAdmin.str(current, "serverUrl")
                + "/api/device/message-image?id=" + URLEncoder.encode(id, "UTF-8")).openConnection();
            try {
                c.setConnectTimeout(6000);
                c.setReadTimeout(10000);
                c.setRequestProperty("X-Device-Token", CurboxAdmin.str(current, "deviceToken"));
                if (c.getResponseCode() != 200) {
                    CurboxAdmin.sendJson(ex, 404, CurboxAdmin.error("no_image"));
                    return;
                }
                try (InputStream in = c.getInputStream()) {
                    bytes = in.readNBytes(CurboxAdmin.MAX_MESSAGE_IMAGE_BYTES + 1);
                }
            } finally {
                c.disconnect();
            }
            if (bytes.length > CurboxAdmin.MAX_MESSAGE_IMAGE_BYTES) {
                CurboxAdmin.sendJson(ex, 413, CurboxAdmin.error("too_big"));
                return;
            }
            if (images.size() > 10) images.clear();
            images.put(id, bytes);
        }
        boolean png = bytes.length > 3 && bytes[0] == (byte) 0x89 && bytes[1] == 'P';
        ex.getResponseHeaders().set("Content-Type", png ? "image/png" : "image/jpeg");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    /** POST to the admin with this computer's token; code 0 when it is out of reach. */
    static PcUser.Response toAdmin(String path, byte[] body, String type) {
        Map<String, Object> current = PcUser.readLinkSnapshot();
        if (current == null) return new PcUser.Response(409, "");
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(CurboxAdmin.str(current, "serverUrl") + path).openConnection();
            try {
                c.setRequestMethod("POST");
                c.setConnectTimeout(6000);
                c.setReadTimeout(10000);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", type);
                c.setRequestProperty("X-Device-Token", CurboxAdmin.str(current, "deviceToken"));
                try (OutputStream os = c.getOutputStream()) {
                    os.write(body);
                }
                int code = c.getResponseCode();
                InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
                String text = "";
                if (in != null) {
                    try (InputStream stream = in) {
                        text = new String(stream.readNBytes(64_000), StandardCharsets.UTF_8);
                    }
                }
                return new PcUser.Response(code, text);
            } finally {
                c.disconnect();
            }
        } catch (IOException e) {
            return new PcUser.Response(0, "");
        }
    }
}
