import com.sun.net.httpserver.HttpExchange;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * iPhone and iPad. iOS lets no app close other apps or change the hosts file, so this
 * server becomes the device's own encrypted DNS (DNS over HTTPS): the admin adds an
 * iPhone to a student, the iPhone opens a link and installs a profile, and from then on
 * every name it looks up comes here as /dns/&lt;device token&gt;. Blocked websites get no
 * address; everything else is passed to Cloudflare (or Google) and back. The rules are the
 * same as the student's other devices: own blocks, profiles, websites for every device and
 * schedules. The device counts as online while it uses the internet.
 * On a supervised iPad (Apple Configurator, Apple School Manager) the profile cannot be
 * removed; on a personal iPhone it can, and the device then goes offline in the panel.
 */
final class IosDns {
    private IosDns() {
    }

    static final String PLATFORM = "ios";
    static final long INSTALL_LINK_MS = 7L * 24 * 3600_000L;
    /** An iPhone looks names up only when it uses the internet. */
    static final long ONLINE_WINDOW_MS = 10 * 60_000L;
    static final long RULES_CACHE_MS = 15_000L;
    static final String[] UPSTREAMS = {"https://cloudflare-dns.com/dns-query", "https://dns.google/dns-query"};
    /**
     * iCloud Private Relay would send Safari around this DNS. Apple's documented switch for a
     * network that filters: no address for these names, and Safari turns Private Relay off.
     */
    static final Set<String> PRIVATE_RELAY = Set.of("mask.icloud.com", "mask-h2.icloud.com");

    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();

    private static final class Rules {
        final long at;
        final Set<String> domains;

        Rules(long at, Set<String> domains) {
            this.at = at;
            this.domains = domains;
        }
    }

    private static final Map<String, Rules> CACHE = new ConcurrentHashMap<>();
    /** The rules of an iPhone removed in the panel: nothing filtered. */
    private static final Set<String> REMOVED = new HashSet<>();

    static boolean isIos(Map<String, Object> device) {
        return PLATFORM.equals(CurboxAdmin.str(device, "platform"));
    }

    // ------------------------------------------------------------- admin side

    /**
     * {username, name} adds an iPhone or iPad to the student; {deviceId} makes a new install
     * link for one already added. Returns the link and its QR code: the iPhone opens it in
     * Safari, which offers the profile.
     */
    static void adminAdd(HttpExchange ex) throws IOException {
        Map<String, Object> body = CurboxAdmin.readJsonObject(ex);
        if (!CurboxAdmin.PUBLIC_URL.startsWith("https://")) {
            CurboxAdmin.sendJson(ex, 409, CurboxAdmin.error("needs_https"));
            return;
        }
        String key = CurboxAdmin.randomHex(16);
        long now = System.currentTimeMillis();
        Map<String, Object> device;
        synchronized (CurboxAdmin.LOCK) {
            String deviceId = CurboxAdmin.str(body, "deviceId");
            if (!deviceId.isEmpty()) {
                device = CurboxAdmin.findIn(CurboxAdmin.devices, "id", deviceId);
                if (device == null || !isIos(device)) {
                    CurboxAdmin.sendJson(ex, 404, CurboxAdmin.error("no_device"));
                    return;
                }
            } else {
                String username = CurboxAdmin.normalizeUsername(CurboxAdmin.str(body, "username"));
                if (CurboxAdmin.findIn(CurboxAdmin.users, "username", username) == null) {
                    CurboxAdmin.sendJson(ex, 404, CurboxAdmin.error("no_user"));
                    return;
                }
                String name = CurboxAdmin.limit(CurboxAdmin.str(body, "name").trim().replaceAll("\\s+", " "), 60);
                device = new LinkedHashMap<>();
                device.put("id", "ios" + CurboxAdmin.randomHex(8));
                device.put("user", username);
                device.put("platform", PLATFORM);
                device.put("name", name.isEmpty() ? "iPhone" : name);
                device.put("token", CurboxAdmin.randomHex(16));
                device.put("apps", new ArrayList<>());
                device.put("blockedApps", new ArrayList<>());
                device.put("blockedSites", new ArrayList<>());
                device.put("linkedAt", now);
                device.put("lastSeen", 0L);
                device.put("osVersion", "iOS");
                CurboxAdmin.devices.add(device);
            }
            device.put("installKeyHash", CurboxAdmin.sha256(key));
            device.put("installKeyUntil", now + INSTALL_LINK_MS);
            CurboxAdmin.save();
        }
        CurboxAdmin.logActivity(CurboxAdmin.actor(), "ios_profile_link", CurboxAdmin.str(device, "name"), "ok", device);
        String url = CurboxAdmin.PUBLIC_URL + "/ios/" + key + ".mobileconfig";
        Map<String, Object> out = CurboxAdmin.ok();
        out.put("deviceId", device.get("id"));
        out.put("url", url);
        out.put("expiresAt", now + INSTALL_LINK_MS);
        out.put("qr", "data:image/png;base64," + Base64.getEncoder().encodeToString(Qr.png(Qr.encode(url), 8)));
        CurboxAdmin.sendJson(ex, 200, out);
    }

    // ------------------------------------------------------------ the profile

    /** GET /ios/&lt;key&gt;.mobileconfig: the profile, while the link is valid. */
    static void profile(HttpExchange ex, String path) throws IOException {
        String key = path.substring("/ios/".length()).replaceFirst("\\.mobileconfig$", "");
        if (!key.matches("[0-9a-f]{32}")) {
            CurboxAdmin.sendJson(ex, 404, CurboxAdmin.error("not_found"));
            return;
        }
        String hash = CurboxAdmin.sha256(key);
        String id;
        String token;
        String name;
        synchronized (CurboxAdmin.LOCK) {
            Map<String, Object> device = CurboxAdmin.findIn(CurboxAdmin.devices, "installKeyHash", hash);
            if (device == null || CurboxAdmin.num(device, "installKeyUntil") < System.currentTimeMillis()) {
                CurboxAdmin.sendJson(ex, 410, CurboxAdmin.error("link_expired"));
                return;
            }
            id = CurboxAdmin.str(device, "id");
            token = CurboxAdmin.str(device, "token");
            name = CurboxAdmin.str(device, "name");
        }
        byte[] bytes = profileXml(CurboxAdmin.PUBLIC_URL, id, token, name).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/x-apple-aspen-config");
        ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"MBSI.mobileconfig\"");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    static String xml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** The same identifiers every time, so installing a new link replaces the old profile. */
    static String profileXml(String base, String id, String token, String name) {
        String dnsUuid = UUID.nameUUIDFromBytes(("mbsi-dns-" + id).getBytes(StandardCharsets.UTF_8)).toString().toUpperCase(Locale.ROOT);
        String uuid = UUID.nameUUIDFromBytes(("mbsi-profile-" + id).getBytes(StandardCharsets.UTF_8)).toString().toUpperCase(Locale.ROOT);
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
            + "<plist version=\"1.0\">\n<dict>\n"
            + "  <key>PayloadContent</key>\n  <array>\n    <dict>\n"
            + "      <key>PayloadType</key>\n      <string>com.apple.dnsSettings.managed</string>\n"
            + "      <key>PayloadIdentifier</key>\n      <string>uz.mbsi.dns." + xml(id) + "</string>\n"
            + "      <key>PayloadUUID</key>\n      <string>" + dnsUuid + "</string>\n"
            + "      <key>PayloadVersion</key>\n      <integer>1</integer>\n"
            + "      <key>PayloadDisplayName</key>\n      <string>MBSI DNS</string>\n"
            + "      <key>DNSSettings</key>\n      <dict>\n"
            + "        <key>DNSProtocol</key>\n        <string>HTTPS</string>\n"
            + "        <key>ServerURL</key>\n        <string>" + xml(base + "/dns/" + token) + "</string>\n"
            + "      </dict>\n"
            // No ProhibitDisablement: it is for supervised devices only, and iOS refuses a
            // profile installed by hand that has it ("contains an invalid value").
            + "    </dict>\n  </array>\n"
            + "  <key>PayloadDisplayName</key>\n  <string>MBSI · " + xml(name) + "</string>\n"
            + "  <key>PayloadDescription</key>\n  <string>MBSI maktab nazorati: bloklangan saytlar bu qurilmada ochilmaydi.</string>\n"
            + "  <key>PayloadIdentifier</key>\n  <string>uz.mbsi.profile." + xml(id) + "</string>\n"
            + "  <key>PayloadOrganization</key>\n  <string>MBSI</string>\n"
            // Honoured on supervised devices only.
            + "  <key>PayloadRemovalDisallowed</key>\n  <true/>\n"
            + "  <key>PayloadType</key>\n  <string>Configuration</string>\n"
            + "  <key>PayloadUUID</key>\n  <string>" + uuid + "</string>\n"
            + "  <key>PayloadVersion</key>\n  <integer>1</integer>\n"
            + "</dict>\n</plist>\n";
    }

    // ------------------------------------------------------------------- DNS

    /** GET ?dns=&lt;base64url&gt; or POST application/dns-message (RFC 8484). */
    static void dns(HttpExchange ex, String path) throws IOException {
        String token = path.substring("/dns/".length());
        byte[] query;
        if ("POST".equals(ex.getRequestMethod())) {
            try (InputStream in = ex.getRequestBody()) {
                query = in.readNBytes(4097);
            }
        } else {
            String param = CurboxAdmin.query(ex).getOrDefault("dns", "");
            try {
                query = Base64.getUrlDecoder().decode(param);
            } catch (IllegalArgumentException e) {
                query = new byte[0];
            }
        }
        if (!token.matches("[0-9a-f]{32}") || query.length < 17 || query.length > 4096) {
            ex.sendResponseHeaders(400, -1);
            ex.close();
            return;
        }
        Set<String> blocked;
        synchronized (CurboxAdmin.LOCK) {
            Map<String, Object> device = CurboxAdmin.findIn(CurboxAdmin.devices, "token", token);
            if (device != null && isIos(device)) {
                blocked = blockedDomains(device, token);
            } else if (CurboxAdmin.findIn(CurboxAdmin.removedDevices, "token", token) != null) {
                // Removed in the panel: the profile may still be on the phone, so it keeps working, unfiltered.
                blocked = REMOVED;
            } else {
                blocked = null;
            }
        }
        if (blocked == null) {
            ex.sendResponseHeaders(404, -1);
            ex.close();
            return;
        }
        byte[] answer;
        Question q = Question.parse(query);
        boolean managed = blocked != REMOVED;
        if (q != null && managed && PRIVATE_RELAY.contains(q.name)) {
            answer = blockedAnswer(query, q, true);
        } else if (q != null && isBlocked(q.name, blocked)) {
            answer = blockedAnswer(query, q, false);
        } else {
            answer = forward(query);
        }
        if (answer == null) {
            ex.sendResponseHeaders(502, -1);
            ex.close();
            return;
        }
        ex.getResponseHeaders().set("Content-Type", "application/dns-message");
        ex.getResponseHeaders().set("Cache-Control", "max-age=0");
        ex.sendResponseHeaders(200, answer.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(answer);
        }
    }

    /**
     * Call with LOCK held. The websites the device may not open right now; worked out again
     * every few seconds, not for every name. Also marks the device online and its rules received.
     */
    static Set<String> blockedDomains(Map<String, Object> device, String token) {
        long now = System.currentTimeMillis();
        device.put("lastSeen", now);
        Rules cached = CACHE.get(token);
        long version = CurboxAdmin.rulesVersion(device);
        if (cached != null && now - cached.at < RULES_CACHE_MS && CurboxAdmin.num(device, "ackVersion") == version) {
            return cached.domains;
        }
        Map<String, Object> rules = CurboxAdmin.sentRules(device);
        Set<String> domains = new HashSet<>();
        for (String site : CurboxAdmin.strings(rules.get("blockedSites"))) addDomain(domains, site);
        java.time.LocalDateTime t = ZonedDateTime.now(CurboxAdmin.deviceZone(device)).toLocalDateTime();
        for (Map<String, Object> s : CurboxAdmin.mapsOf(rules.get("schedules"))) {
            if (!PcUser.scheduleActive(s, t)) continue;
            for (String site : CurboxAdmin.strings(s.get("blockSites"))) addDomain(domains, site);
        }
        device.put("ackVersion", version);
        device.put("policyHash", CurboxAdmin.policyHash(rules));
        CACHE.put(token, new Rules(now, domains));
        return domains;
    }

    /** "youtube.com" blocks the name and every name under it; "youtube.com/shorts" needs a browser rule, so DNS leaves it. */
    static void addDomain(Set<String> domains, String site) {
        String s = site.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty() || s.contains("/")) return;
        if (s.startsWith("www.")) s = s.substring(4);
        domains.add(s);
    }

    static boolean isBlocked(String name, Set<String> domains) {
        String n = name.startsWith("www.") ? name.substring(4) : name;
        while (true) {
            if (domains.contains(n)) return true;
            int dot = n.indexOf('.');
            if (dot < 0) return false;
            n = n.substring(dot + 1);
        }
    }

    /** The first question of a DNS message: lower case name, type, and where the question ends. */
    static final class Question {
        final String name;
        final int type;
        final int end;

        Question(String name, int type, int end) {
            this.name = name;
            this.type = type;
            this.end = end;
        }

        static Question parse(byte[] m) {
            if (m.length < 17 || ((m[4] & 0xff) << 8 | (m[5] & 0xff)) < 1) return null;
            StringBuilder name = new StringBuilder();
            int i = 12;
            while (true) {
                if (i >= m.length) return null;
                int len = m[i] & 0xff;
                if (len == 0) {
                    i++;
                    break;
                }
                // Queries never compress their name, and labels are at most 63 bytes.
                if (len > 63 || i + 1 + len > m.length || name.length() > 253) return null;
                if (name.length() > 0) name.append('.');
                name.append(new String(m, i + 1, len, StandardCharsets.ISO_8859_1));
                i += 1 + len;
            }
            if (i + 4 > m.length) return null;
            int type = (m[i] & 0xff) << 8 | (m[i + 1] & 0xff);
            return new Question(name.toString().toLowerCase(Locale.ROOT), type, i + 4);
        }
    }

    /**
     * The answer for a name that is blocked: 0.0.0.0 (or ::) for an address question, no
     * records for other types, or NXDOMAIN. A short TTL, so lifting a block works soon.
     */
    static byte[] blockedAnswer(byte[] query, Question q, boolean nxdomain) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean address = !nxdomain && (q.type == 1 || q.type == 28);
        out.write(query[0]);
        out.write(query[1]);
        out.write(0x80 | (query[2] & 0x01)); // a response; the query's "recursion desired" bit
        out.write(0x80 | (nxdomain ? 3 : 0)); // recursion available; NXDOMAIN or no error
        out.write(0);
        out.write(1); // one question
        out.write(0);
        out.write(address ? 1 : 0);
        out.write(0);
        out.write(0);
        out.write(0);
        out.write(0);
        out.write(query, 12, q.end - 12);
        if (address) {
            int len = q.type == 1 ? 4 : 16;
            out.write(0xc0); // the name: a pointer to the question
            out.write(12);
            out.write(q.type >> 8);
            out.write(q.type & 0xff);
            out.write(0);
            out.write(1); // class IN
            out.write(0);
            out.write(0);
            out.write(0);
            out.write(60); // TTL 60 s
            out.write(0);
            out.write(len);
            out.write(new byte[len], 0, len);
        }
        return out.toByteArray();
    }

    /** Passes the query on and returns the answer as it is; null when no upstream answered. */
    static byte[] forward(byte[] query) {
        for (String upstream : UPSTREAMS) {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(upstream))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/dns-message")
                    .header("Accept", "application/dns-message")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(query))
                    .build();
                HttpResponse<byte[]> response = HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() == 200 && response.body().length >= 12) return response.body();
            } catch (IOException e) {
                // try the next one
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    /** For the self test: the profile and DNS answers, without a network. */
    static List<String> selfTest() {
        List<String> problems = new ArrayList<>();
        Set<String> d = new HashSet<>();
        addDomain(d, "www.YouTube.com");
        addDomain(d, "tiktok.com/foryou");
        if (!isBlocked("m.youtube.com", d) || !isBlocked("youtube.com", d) || isBlocked("notyoutube.com", d) || isBlocked("tiktok.com", d)) {
            problems.add("ios: domain matching");
        }
        byte[] q = {0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 1,
            7, 'y', 'o', 'u', 't', 'u', 'b', 'e', 3, 'c', 'o', 'm', 0, 0, 1, 0, 1,
            0, 0, 41, 0x10, 0, 0, 0, 0, 0, 0, 0};
        Question question = Question.parse(q);
        if (question == null || !"youtube.com".equals(question.name) || question.type != 1 || question.end != 29) {
            problems.add("ios: question parse");
        } else {
            byte[] a = blockedAnswer(q, question, false);
            if (a.length != 29 + 16 || a[0] != 0x12 || (a[2] & 0x80) == 0 || a[7] != 1 || a[11] != 0 || a[a.length - 1] != 0 || a[a.length - 5] != 4) {
                problems.add("ios: blocked answer");
            }
            byte[] nx = blockedAnswer(q, question, true);
            if (nx.length != 29 || (nx[3] & 0x0f) != 3 || nx[7] != 0) problems.add("ios: nxdomain answer");
        }
        String xml = profileXml("https://mbsi.example.uz", "ios0011", "ab".repeat(16), "Ali <iPad>");
        if (!xml.contains("<string>https://mbsi.example.uz/dns/" + "ab".repeat(16) + "</string>") || !xml.contains("Ali &lt;iPad&gt;")
            || !xml.contains("com.apple.dnsSettings.managed") || xml.contains("ProhibitDisablement") || !xml.equals(profileXml("https://mbsi.example.uz", "ios0011", "ab".repeat(16), "Ali <iPad>"))) {
            problems.add("ios: profile");
        }
        return problems;
    }
}
