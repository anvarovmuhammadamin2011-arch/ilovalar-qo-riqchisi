import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import javax.imageio.ImageIO;
import java.awt.CheckboxMenuItem;
import java.awt.Desktop;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.BindException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.ZoneId;
import java.security.SecureRandom;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * The user side of Curbox for PC: a computer that an admin manages.
 *
 * Setup runs as the signed in Windows user on 127.0.0.1:8789. It asks Admin or User,
 * signs in to the admin's Curbox for PC, and then one Windows permission prompt
 * installs the agent.
 *
 * The agent runs as a Windows task under SYSTEM on 127.0.0.1:8788. It syncs with the
 * admin every 10 seconds, reports the programs in the Start menu, closes blocked
 * programs and blocks websites in its own marked part of the hosts file. Only the
 * admin can remove the link; removing it lifts every block.
 */
final class PcUser {

    static final String MODE_ADMIN = "admin";
    static final String MODE_USER = "user";
    static final String MODE_NONE = "none";
    static final String APP_VERSION = "3.4.0 (PC)";
    static final int AGENT_PORT = CurboxAdmin.envInt("CURBOX_AGENT_PORT", 8788);
    static final int SETUP_PORT = CurboxAdmin.envInt("CURBOX_SETUP_PORT", 8789);
    static final int DEFAULT_ADMIN_PORT = 8787;
    /** The MBSI server on the internet, used when nobody types another address. */
    static final String DEFAULT_SERVER_URL = defaultServerUrl();

    static String defaultServerUrl() {
        String url = System.getenv("CURBOX_DEFAULT_SERVER");
        return url == null || url.trim().isEmpty() ? "https://mbsi-server.onrender.com" : url.trim();
    }
    /**
     * CURBOX_DRY_RUN=1: the agent only logs what it would close, and touches the hosts file
     * only when CURBOX_HOSTS_FILE points somewhere else. For trying the agent on a work computer.
     */
    static final boolean DRY_RUN = "1".equals(System.getenv("CURBOX_DRY_RUN"));
    static final long SYNC_MS = 10_000L;
    static final long ENFORCE_MS = 2_000L;
    static final long PROGRAMS_MS = 10 * 60_000L;
    static final String HOSTS_START = "# >>> Curbox for PC: websites blocked by your admin";
    static final String HOSTS_END = "# <<< Curbox for PC";

    private static PcOs os;

    /** The operating system layer, picked on first use (the server never needs it). */
    static synchronized PcOs os() {
        if (os == null) os = PcOs.current();
        return os;
    }

    static final class Response {
        final int code;
        final String body;

        Response(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    // ------------------------------------------------------------ locations

    /** Per Windows user: role, sign in leftovers. Same folder as the admin data. */
    static Path userDir() {
        return CurboxAdmin.DATA_DIR;
    }

    /** Shared by the SYSTEM agent: the link to the admin and its log. */
    static Path agentDir() {
        String override = System.getenv("CURBOX_AGENT_DIR");
        if (override != null && !override.trim().isEmpty()) return Paths.get(override.trim());
        return os().defaultAgentDir();
    }

    static Path hostsFile() {
        String override = System.getenv("CURBOX_HOSTS_FILE");
        if (override != null && !override.trim().isEmpty()) return Paths.get(override.trim());
        return os().defaultHostsFile();
    }

    static Path modeFile() {
        return userDir().resolve("mode.txt");
    }

    static Path pendingFile() {
        return userDir().resolve("pending-link.json");
    }

    static Path linkFile() {
        return agentDir().resolve("agent-link.json");
    }

    static boolean modeFileExists() {
        return Files.exists(modeFile());
    }

    static String readMode() {
        try {
            return modeFileExists() ? new String(Files.readAllBytes(modeFile()), StandardCharsets.UTF_8).trim() : "";
        } catch (IOException e) {
            return "";
        }
    }

    static void writeMode(String mode) {
        try {
            Files.createDirectories(userDir());
            Files.write(modeFile(), mode.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            System.out.println("Could not save the role: " + e);
        }
    }

    static String computerName() {
        return os().computerName();
    }

    /** Stays the same across sign ins, so the admin keeps this computer's rules. */
    static String deviceId() throws IOException {
        Path file = userDir().resolve("device-id.txt");
        if (Files.exists(file)) {
            String id = new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim();
            if (!id.isEmpty()) return id;
        }
        String id = "pc-" + CurboxAdmin.randomHex(12);
        Files.createDirectories(userDir());
        Files.write(file, id.getBytes(StandardCharsets.UTF_8));
        return id;
    }

    static void writeAtomic(Path file, String text) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, text.getBytes(StandardCharsets.UTF_8));
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * "192.168.1.5" or "192.168.1.5:8787" becomes "http://192.168.1.5:8787": a computer on the WiFi.
     * A domain such as "mbsi.example.uz" is a server on the internet and becomes "https://mbsi.example.uz".
     * "" when unusable.
     */
    static String normalizeServerUrl(String input) {
        String text = input.trim();
        if (text.isEmpty()) return "";
        boolean hasScheme = text.startsWith("http://") || text.startsWith("https://");
        try {
            URI uri = URI.create(hasScheme ? text : "http://" + text);
            String host = uri.getHost();
            if (host == null) return "";
            boolean https = hasScheme ? "https".equals(uri.getScheme()) : !isLocalHost(host);
            if (uri.getPort() != -1) return (https ? "https" : "http") + "://" + host + ":" + uri.getPort();
            return https ? "https://" + host : "http://" + host + ":" + DEFAULT_ADMIN_PORT;
        } catch (Exception e) {
            return "";
        }
    }

    /** An IP address, "localhost" or a name without dots: the admin computer on the same network. */
    static boolean isLocalHost(String host) {
        return host.equalsIgnoreCase("localhost") || !host.contains(".") || host.toLowerCase(Locale.ROOT).endsWith(".local")
            || host.chars().allMatch(c -> Character.isDigit(c) || c == '.');
    }

    // ------------------------------------------------------------ http

    static Response httpPost(String url, String json, String token) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(6000);
            c.setReadTimeout(6000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            if (token != null && !token.isEmpty()) c.setRequestProperty("X-Device-Token", token);
            try (OutputStream os = c.getOutputStream()) {
                os.write(json.getBytes(StandardCharsets.UTF_8));
            }
            return readResponse(c);
        } finally {
            c.disconnect();
        }
    }

    static Response httpGet(String url, int timeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            return readResponse(c);
        } finally {
            c.disconnect();
        }
    }

    private static Response readResponse(HttpURLConnection c) throws IOException {
        int code = c.getResponseCode();
        InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
        String body = "";
        if (in != null) {
            try (InputStream stream = in) {
                body = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        return new Response(code, body);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> parseObject(String text) {
        try {
            Object parsed = CurboxAdmin.Json.parse(text);
            return parsed instanceof Map ? (Map<String, Object>) parsed : null;
        } catch (Exception e) {
            return null;
        }
    }

    static List<String> stringList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof List) {
            for (Object o : (List<?>) raw) {
                if (o != null && !String.valueOf(o).trim().isEmpty()) out.add(String.valueOf(o).trim());
            }
        }
        return out;
    }

    /**
     * The local pages only answer this computer's own pages: the Host must be the
     * local address (stops DNS rebinding) and changes need a same origin JSON request
     * (a website cannot send that without the browser asking us first).
     */
    static boolean isLocalRequest(HttpExchange ex, int port) {
        String host = CurboxAdmin.header(ex, "Host");
        if (!host.equals("127.0.0.1:" + port) && !host.equals("localhost:" + port)) return false;
        if (!"POST".equals(ex.getRequestMethod())) return true;
        String origin = CurboxAdmin.header(ex, "Origin");
        if (!origin.isEmpty() && !origin.equals("http://127.0.0.1:" + port) && !origin.equals("http://localhost:" + port)) {
            return false;
        }
        return CurboxAdmin.header(ex, "Content-Type").toLowerCase(Locale.ROOT).contains("application/json");
    }

    static boolean serveCommon(HttpExchange ex, String path) throws IOException {
        switch (path) {
            case "/":
            case "/index.html":
                CurboxAdmin.serveFile(ex, "user.html", "text/html; charset=utf-8");
                return true;
            case "/logo.png":
                CurboxAdmin.serveFile(ex, "logo.png", "image/png");
                return true;
            case "/favicon.ico":
                CurboxAdmin.serveFile(ex, "favicon.ico", "image/x-icon");
                return true;
            default:
                return false;
        }
    }

    static String localUrl(int port) {
        return "http://127.0.0.1:" + port + "/";
    }

    // ------------------------------------------------------------ setup (signed in user)

    /** choose, signin, installing, install_failed, done */
    static volatile String setupStatus = "choose";
    static volatile String setupNote = "";
    static HttpServer setupServer;

    /** Opens the Admin or User choice. [note] instead starts at sign in and says why. */
    /**
     * Opens straight on the login form: on a school computer the person in front of it is a
     * user. The admin's own computer is picked with a small link under the form.
     */
    static void runSetup(String note) {
        startSetup("signin", note == null ? "" : note, true);
    }

    static void startSetup(String status, String note, boolean openWindow) {
        setupStatus = status;
        setupNote = note;
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), SETUP_PORT), 0);
            server.createContext("/", PcUser::handleSetup);
            server.setExecutor(Executors.newCachedThreadPool());
            server.start();
            setupServer = server;
        } catch (BindException e) {
            System.out.println("Setup is already open.");
        } catch (IOException e) {
            System.out.println("Setup failed: " + e);
            return;
        }
        if (openWindow) CurboxAdmin.openWindow(localUrl(SETUP_PORT));
    }

    static void stopSetup() {
        HttpServer server = setupServer;
        setupServer = null;
        if (server != null) server.stop(0);
    }

    static void handleSetup(HttpExchange ex) throws IOException {
        try {
            if (!isLocalRequest(ex, SETUP_PORT)) {
                CurboxAdmin.sendJson(ex, 403, CurboxAdmin.error("forbidden"));
                return;
            }
            String path = ex.getRequestURI().getPath();
            if ("GET".equals(ex.getRequestMethod())) {
                if (serveCommon(ex, path)) return;
                if ("/local/state".equals(path)) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("screen", "setup");
                    out.put("status", setupStatus);
                    out.put("note", setupNote);
                    out.put("installed", CurboxAdmin.PACKAGED);
                    out.put("computerName", computerName());
                    // Nothing about the server or the admin: people at this computer never need it.
                    out.put("agentUrl", localUrl(AGENT_PORT));
                    CurboxAdmin.sendJson(ex, 200, out);
                    return;
                }
            } else if ("POST".equals(ex.getRequestMethod())) {
                switch (path) {
                    case "/local/choose":
                        setupChoose(ex);
                        return;
                    case "/local/signin":
                        setupSignIn(ex);
                        return;
                    case "/local/install":
                        setupInstall(ex);
                        return;
                    case "/local/cancel":
                        // "No" on the consent screen: the sign in is forgotten, nothing was installed.
                        if (!"installing".equals(setupStatus)) {
                            Files.deleteIfExists(pendingFile());
                            setupStatus = "signin";
                        }
                        CurboxAdmin.sendJson(ex, 200, CurboxAdmin.ok());
                        return;
                    default:
                        break;
                }
            }
            CurboxAdmin.sendJson(ex, 404, CurboxAdmin.error("not_found"));
        } catch (IllegalArgumentException e) {
            CurboxAdmin.sendJson(ex, 400, CurboxAdmin.error("bad_request"));
        } catch (Exception e) {
            System.out.println("Setup request failed: " + e);
            CurboxAdmin.sendJson(ex, 500, CurboxAdmin.error("server_error"));
        } finally {
            ex.close();
        }
    }

    static void setupChoose(HttpExchange ex) throws IOException {
        String role = CurboxAdmin.str(CurboxAdmin.readJsonObject(ex), "role");
        if (MODE_ADMIN.equals(role) && isManaged()) {
            // A managed computer leaves management with the admin's code first.
            CurboxAdmin.sendJson(ex, 409, CurboxAdmin.error("managed"));
            return;
        }
        if (MODE_ADMIN.equals(role)) {
            writeMode(MODE_ADMIN);
            Map<String, Object> out = CurboxAdmin.ok();
            // The setup window turns into the admin page; no second window.
            out.put("next", "http://localhost:" + CurboxAdmin.PORT);
            CurboxAdmin.sendJson(ex, 200, out);
            new Thread(() -> {
                try {
                    CurboxAdmin.startAdmin(true, false);
                    Thread.sleep(1500);
                } catch (Exception e) {
                    System.out.println("Could not start admin: " + e);
                }
                stopSetup();
            }).start();
            return;
        }
        if (MODE_USER.equals(role)) {
            setupStatus = "signin";
            CurboxAdmin.sendJson(ex, 200, CurboxAdmin.ok());
            return;
        }
        throw new IllegalArgumentException("Unknown role");
    }

    static void setupSignIn(HttpExchange ex) throws IOException {
        Map<String, Object> body = CurboxAdmin.readJsonObject(ex);
        String problem = linkWithAdmin(CurboxAdmin.str(body, "address"), CurboxAdmin.str(body, "username"), CurboxAdmin.str(body, "password"));
        if (!problem.isEmpty()) {
            CurboxAdmin.sendJson(ex, statusFor(problem), CurboxAdmin.error(problem));
            return;
        }
        setupStatus = "install";
        CurboxAdmin.sendJson(ex, 200, CurboxAdmin.ok());
    }

    static int statusFor(String problem) {
        switch (problem) {
            case "wrong_login":
                return 403;
            case "locked":
                return 429;
            case "unreachable":
                return 502;
            default:
                return 400;
        }
    }

    /**
     * Signs in to the admin with a user login and saves the link for the agent install.
     * Returns "" on success, or the problem: bad_address, missing, unreachable, wrong_login, locked.
     */
    static String linkWithAdmin(String address, String usernameInput, String password) throws IOException {
        return link(address, CurboxAdmin.normalizeUsername(usernameInput), password, "");
    }

    /** Same as linkWithAdmin, with a link key from mbsi-link.txt instead of a login. */
    static String linkWithKey(String address, String key) throws IOException {
        return link(address, "", "", key);
    }

    static String link(String address, String usernameInput, String password, String linkKey) throws IOException {
        String url = normalizeServerUrl(address == null || address.trim().isEmpty() ? DEFAULT_SERVER_URL : address);
        String username = usernameInput;
        if (url.isEmpty()) return "bad_address";
        if (linkKey.isEmpty() && (username.isEmpty() || password.isEmpty())) return "missing";

        String deviceId = deviceId();
        Map<String, Object> request = new LinkedHashMap<>();
        if (linkKey.isEmpty()) {
            request.put("username", username);
            request.put("password", password);
        } else {
            request.put("linkKey", linkKey);
        }
        request.put("deviceId", deviceId);
        request.put("deviceName", computerName());
        request.put("platform", os().platform());
        request.put("osVersion", os().osVersion());

        Response response;
        try {
            response = httpPost(url + "/api/device/login", CurboxAdmin.Json.write(request), null);
        } catch (IOException e) {
            return "unreachable";
        }
        if (response.code == 403) return "wrong_login";
        if (response.code == 429) return "locked";
        Map<String, Object> parsed = response.code == 200 ? parseObject(response.body) : null;
        String token = parsed == null ? "" : CurboxAdmin.str(parsed, "token");
        if (token.isEmpty()) return "unreachable";
        // With a key the server says which user it links to.
        if (!linkKey.isEmpty()) username = CurboxAdmin.normalizeUsername(CurboxAdmin.str(parsed, "username"));

        Map<String, Object> link = new LinkedHashMap<>();
        link.put("serverUrl", url);
        link.put("deviceId", deviceId);
        link.put("deviceToken", token);
        link.put("deviceName", computerName());
        link.put("username", username);
        link.put("blockedApps", new ArrayList<>());
        link.put("blockedSites", new ArrayList<>());
        Files.createDirectories(userDir());
        writeAtomic(pendingFile(), CurboxAdmin.Json.write(link));
        // Earlier versions kept the server address here, where the user could read it.
        Files.deleteIfExists(userDir().resolve("last-address.txt"));
        return "";
    }

    static void setupInstall(HttpExchange ex) throws IOException {
        if (!CurboxAdmin.PACKAGED) {
            CurboxAdmin.sendJson(ex, 409, CurboxAdmin.error("not_installed"));
            return;
        }
        if (!Files.exists(pendingFile())) {
            CurboxAdmin.sendJson(ex, 409, CurboxAdmin.error("no_signin"));
            return;
        }
        setupStatus = "installing";
        CurboxAdmin.sendJson(ex, 200, CurboxAdmin.ok());

        new Thread(() -> {
            int code = os().runElevated(CurboxAdmin.APP_PATH, "--install-agent", pendingFile().toString());
            if (code != 0) {
                System.out.println("Agent install ended with " + code);
                setupStatus = "install_failed";
                return;
            }
            writeMode(MODE_USER);
            startHelper();
            try {
                Files.deleteIfExists(pendingFile());
            } catch (IOException ignored) {
            }
            setupStatus = "done";
            try {
                Thread.sleep(5000); // lets the page read "done" and move to the agent page
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            stopSetup();
            System.exit(0);
        }).start();
    }

    /**
     * "sudo mbsi --link" on Linux, or any computer without the setup window: asks for the
     * server, login and password in the terminal, then installs the agent. 0 on success.
     */
    static int linkFromConsole() {
        java.io.Console console = System.console();
        if (console == null) {
            System.out.println("Buni terminalda ishga tushiring: sudo mbsi --link");
            return 2;
        }
        if (CurboxAdmin.APP_PATH == null) {
            System.out.println("Avval MBSI ni o‘rnating (.deb paket), so‘ng: sudo mbsi --link");
            return 2;
        }
        if (!"windows".equals(os().platform()) && !"root".equals(System.getProperty("user.name"))) {
            System.out.println("Administrator huquqi kerak: sudo mbsi --link");
            return 2;
        }
        System.out.println("MBSI: bu kompyuterni o‘qituvchi paneliga ulash");
        String address = console.readLine("Server manzili [Enter: %s]: ", DEFAULT_SERVER_URL);
        String username = console.readLine("Login: ");
        char[] password = console.readPassword("Parol: ");
        if (address == null || username == null || password == null) return 2;
        String problem;
        try {
            problem = linkWithAdmin(address.trim(), username, new String(password));
        } catch (IOException e) {
            problem = "unreachable";
        } finally {
            java.util.Arrays.fill(password, ' ');
        }
        switch (problem) {
            case "":
                break;
            case "wrong_login":
                System.out.println("Login yoki parol noto‘g‘ri.");
                return 3;
            case "locked":
                System.out.println("Juda ko‘p urinish. Bir necha daqiqadan keyin qayta urinib ko‘ring.");
                return 3;
            case "unreachable":
                System.out.println("Serverga ulanib bo‘lmadi. Manzil va internetni tekshiring.");
                return 3;
            default:
                System.out.println("Manzil, login va parolni to‘liq kiriting.");
                return 3;
        }
        int code = finishLink();
        if (code != 0) {
            System.out.println("Himoyani o‘rnatib bo‘lmadi (kod " + code + ").");
            return code;
        }
        System.out.println("Tayyor: kompyuter ulandi. U o‘qituvchi panelida ko‘rinadi.");
        System.out.println("Ish stolida qayta kirgan foydalanuvchilarda yordamchi o‘zi ishga tushadi.");
        return 0;
    }

    /** The file the admin panel gives for installing many computers. */
    static final String LINK_FILE_NAME = "mbsi-link.txt";

    /** Exit codes of --link-file; the Windows installer turns them into its message. */
    static final int LINK_OK = 0;
    static final int LINK_BAD_FILE = 2;
    static final int LINK_BAD_KEY = 3;
    static final int LINK_UNREACHABLE = 4;
    static final int LINK_INSTALL_FAILED = 5;

    /**
     * "--link-file mbsi-link.txt", with admin rights: links this computer with the server and
     * key in the file and turns protection on, with nothing to type. The Windows installer runs
     * it when the file is next to it, so a USB drive installs a whole classroom.
     */
    static int linkFromFile(String path) {
        if (CurboxAdmin.APP_PATH == null) {
            System.out.println("Avval MBSI ni o‘rnating.");
            return LINK_BAD_FILE;
        }
        if (!"windows".equals(os().platform()) && !"root".equals(System.getProperty("user.name"))) {
            System.out.println("Administrator huquqi kerak: sudo mbsi --link-file " + LINK_FILE_NAME);
            return LINK_BAD_FILE;
        }
        Map<String, String> file;
        try {
            file = parseLinkFile(new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8));
        } catch (Exception e) {
            System.out.println(LINK_FILE_NAME + " ni o‘qib bo‘lmadi: " + e.getMessage());
            return LINK_BAD_FILE;
        }
        String key = file.getOrDefault("key", "");
        if (!key.matches("mbsi-[0-9a-f]{32}")) {
            System.out.println(LINK_FILE_NAME + " ichida ulash kaliti yo‘q. Uni admin paneldan qayta yuklab oling.");
            return LINK_BAD_FILE;
        }
        String problem;
        try {
            problem = linkWithKey(file.getOrDefault("server", ""), key);
        } catch (IOException e) {
            problem = "unreachable";
        }
        switch (problem) {
            case "":
                break;
            case "wrong_login":
                System.out.println("Ulash kaliti noto‘g‘ri yoki muddati o‘tgan. Admin paneldan yangisini yuklab oling.");
                return LINK_BAD_KEY;
            case "bad_address":
                System.out.println(LINK_FILE_NAME + " dagi server manzili noto‘g‘ri.");
                return LINK_BAD_FILE;
            default:
                System.out.println("Serverga ulanib bo‘lmadi. Internetni tekshiring.");
                return LINK_UNREACHABLE;
        }
        if (finishLink() != 0) {
            System.out.println("Himoyani yoqib bo‘lmadi.");
            return LINK_INSTALL_FAILED;
        }
        System.out.println("Tayyor: " + computerName() + " ulandi.");
        return LINK_OK;
    }

    /** "server=..." and "key=..." lines; "#" starts a comment. */
    static Map<String, String> parseLinkFile(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : text.replace("﻿", "").split("\r?\n")) {
            String l = line.trim();
            int eq = l.indexOf('=');
            if (l.isEmpty() || l.startsWith("#") || eq <= 0) continue;
            out.put(l.substring(0, eq).trim().toLowerCase(Locale.ROOT), l.substring(eq + 1).trim());
        }
        return out;
    }

    /** After a link: the agent from the saved sign in, then the helper for every desktop user. */
    static int finishLink() {
        int code = installAgent(pendingFile().toString());
        try {
            Files.deleteIfExists(pendingFile());
        } catch (IOException ignored) {
            // written again at the next link
        }
        if (code != 0) return code;
        os().setUpHelper(CurboxAdmin.APP_PATH);
        os().startHelpers();
        return 0;
    }

    /**
     * Elevated: saves the link for the agent and registers it as a Windows task that
     * starts with the computer, then starts it. Returns 0 on success.
     */
    static int installAgent(String pendingPath) {
        try {
            if (CurboxAdmin.APP_PATH == null) return 2;
            Map<String, Object> link = parseObject(new String(Files.readAllBytes(Paths.get(pendingPath)), StandardCharsets.UTF_8));
            if (link == null || CurboxAdmin.str(link, "deviceToken").isEmpty()) return 3;

            Files.createDirectories(agentDir());
            writeAtomic(linkFile(), CurboxAdmin.Json.write(link));

            return os().installAgentService(CurboxAdmin.APP_PATH, agentDir());
        } catch (Exception e) {
            System.out.println("Agent install failed: " + e);
            return 1;
        }
    }

    // ------------------------------------------------------------ usage (counted by PcHelper, kept by the agent)

    static final long USAGE_SEND_MS = 5 * 60_000L;
    static volatile long lastUsageMs = 0L;
    static volatile int failedSyncs = 0;
    static volatile boolean hostsOk = true;

    /** One file per user, written only by the agent. */
    static Path usageDir() {
        return agentDir().resolve("usage");
    }

    static Map<String, Map<String, Long>> readUsageFile(Path file) {
        Map<String, Map<String, Long>> days = new java.util.TreeMap<>();
        Map<String, Object> root = null;
        try {
            if (Files.exists(file)) root = parseObject(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        } catch (IOException e) {
            System.out.println("Could not read " + file + ": " + e);
        }
        Object raw = root == null ? null : root.get("days");
        if (raw instanceof Map) {
            for (Map.Entry<?, ?> day : ((Map<?, ?>) raw).entrySet()) {
                if (!(day.getValue() instanceof Map)) continue;
                Map<String, Long> apps = new java.util.TreeMap<>();
                for (Map.Entry<?, ?> app : ((Map<?, ?>) day.getValue()).entrySet()) {
                    if (app.getValue() instanceof Number) apps.put(String.valueOf(app.getKey()), ((Number) app.getValue()).longValue());
                }
                days.put(String.valueOf(day.getKey()), apps);
            }
        }
        return days;
    }

    /** Keeps three days; the agent only sends today and yesterday. */
    static void saveUsageFile(Path file, String user, Map<String, Map<String, Long>> days) {
        String oldest = LocalDate.now().minusDays(2).toString();
        days.keySet().removeIf(date -> date.compareTo(oldest) < 0);
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("user", user);
        root.put("days", days);
        try {
            Files.createDirectories(file.getParent());
            writeAtomic(file, CurboxAdmin.Json.write(root));
        } catch (IOException e) {
            System.out.println("Could not save usage: " + e);
        }
    }

    /**
     * Today and yesterday for the sync body, summed over every Windows user's file, or
     * null when no helper has written anything (the panel then says usage is not available).
     */
    static List<Object> collectUsage() {
        Path dir = usageDir();
        if (!Files.isDirectory(dir)) return null;
        LocalDate today = LocalDate.now();
        Map<String, Map<String, Long>> sums = new LinkedHashMap<>();
        boolean any = false;
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            for (Path file : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".json"))::iterator) {
                any = true;
                Map<String, Map<String, Long>> days = readUsageFile(file);
                for (int ago = 0; ago <= 1; ago++) {
                    String date = today.minusDays(ago).toString();
                    Map<String, Long> apps = days.get(date);
                    if (apps == null) continue;
                    Map<String, Long> sum = sums.computeIfAbsent(date, k -> new LinkedHashMap<>());
                    apps.forEach((exe, ms) -> sum.merge(exe, ms, Long::sum));
                }
            }
        } catch (IOException e) {
            System.out.println("Could not read usage: " + e);
            return null;
        }
        if (!any) return null;
        List<Object> out = new ArrayList<>();
        for (int ago = 0; ago <= 1; ago++) {
            String date = today.minusDays(ago).toString();
            // A day the helper did not run is unknown, not zero, so it is not sent.
            Map<String, Long> apps = sums.get(date);
            if (apps == null) continue;
            List<Object> list = new ArrayList<>();
            long total = 0;
            for (Map.Entry<String, Long> e : apps.entrySet()) {
                Map<String, Object> app = new LinkedHashMap<>();
                app.put("p", e.getKey());
                app.put("ms", e.getValue());
                list.add(app);
                total += e.getValue();
            }
            Map<String, Object> day = new LinkedHashMap<>();
            day.put("date", date);
            // Only the program in front is counted, so the programs never overlap.
            day.put("totalMs", total);
            day.put("apps", list);
            out.add(day);
        }
        return out;
    }

    /** Run by the agent at start: the helper starts in every user's session. Only for the installed app. */
    static void setUpHelper() {
        if (!CurboxAdmin.PACKAGED || DRY_RUN) return;
        os().setUpHelper(CurboxAdmin.APP_PATH);
    }

    /** Starts the helper in this user's session now, instead of at the next sign in. */
    static void startHelper() {
        if (!CurboxAdmin.PACKAGED) return;
        try {
            new ProcessBuilder(CurboxAdmin.APP_PATH, "--helper").directory(CurboxAdmin.neutralDir()).start();
        } catch (IOException e) {
            System.out.println("Could not start the helper: " + e);
        }
    }

    // ------------------------------------------------------------ helper channel (agent side)

    /** A helper silent this long counts as gone: the agent counts the time and starts it again. */
    static final long HELPER_STALE_MS = 2 * 60_000L;
    static final long HELPER_RESTART_MS = 5 * 60_000L;
    static final long HELPER_CHECK_MS = 60_000L;
    /** Usage key for time a user was signed in with no helper counting. */
    static final String UNTRACKED = "untracked";
    /** Most one report may add for one program: a little more than the helper's report interval. */
    static final long MAX_REPORT_MS = 15 * 60_000L;
    static final java.util.regex.Pattern USAGE_KEY = java.util.regex.Pattern.compile("[a-z0-9 ._+()-]{1,120}");
    static final java.util.regex.Pattern DATE = java.util.regex.Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    static volatile String helperKey = null;
    static volatile boolean helpersOk = true;

    // ------------------------------------------------------------ guard (agent side)

    static final long GUARD_MS = 10 * 60_000L;
    /** Last answers of guard(); null until it has run or when the system could not tell. */
    static volatile Boolean browserDnsOk = null;
    static volatile Boolean startupOk = null;
    static volatile Boolean standardAccount = null;

    /**
     * Keeps a linked computer protected: browsers use the hosts file, the start up entries
     * that a Windows admin could delete come back, and the admin hears when the person at
     * the computer is a Windows administrator (who could remove MBSI altogether).
     */
    static void guard() {
        boolean linked;
        synchronized (AGENT_LOCK) {
            linked = link != null;
        }
        if (!linked || !CurboxAdmin.PACKAGED || DRY_RUN) return;
        browserDnsOk = os().browserPolicies(true);
        // Put back a block list someone deleted from the browsers' settings.
        List<String> sites = browserSites;
        if (sites != null) browserBlockOk = os().browserBlocklist(blocklistRules(sites));
        startupOk = os().repairAgentService(CurboxAdmin.APP_PATH, agentDir());
        // Only Uninstall with the admin's code takes MBSI away, not deleting its folders.
        os().lockInstall(installDir(), agentDir(), true);
        os().registerUninstall(CurboxAdmin.APP_PATH);
        // Checked again even without a change: a Windows admin may have turned it back on.
        recoveryApplied = null;
        guardRecovery();
        Boolean admin = os().adminSignedIn(os().signedInUsers());
        standardAccount = admin == null ? null : !admin;
    }

    /** After the admin removes or releases this computer: browsers go back to their own settings. */
    static void unguard() {
        browserDnsOk = null;
        startupOk = null;
        standardAccount = null;
        resetAllowedUntil = 0L;
        recoveryApplied = null;
        if (CurboxAdmin.PACKAGED && !DRY_RUN) {
            os().lockInstall(installDir(), agentDir(), false);
            os().browserPolicies(false);
            os().browserBlocklist(new ArrayList<>());
            // Reset this PC from the start up menu works again once nobody manages the computer.
            if (!os().resetPrograms().isEmpty()) os().recoveryEnvironment(true);
        }
        browserSites = new ArrayList<>();
        browserBlockOk = null;
    }

    // ------------------------------------------------------------ reset guard (agent side)

    static final long RESET_WINDOW_MS = 15 * 60_000L;
    /** A helper that polls later than this after a stopped reset opens no page for it. */
    static final long RESET_PROMPT_SHOW_MS = 60_000L;
    static final long RESET_ALERT_GAP_MS = 2 * 60_000L;
    /** Until then the admin's code allows reset and restore; 0 when it did not. */
    static volatile long resetAllowedUntil = 0L;
    static volatile long resetPromptAt = 0L;
    static volatile String resetPromptUser = "";
    static volatile long lastResetAlertMs = 0L;
    /** The stopped program not yet reported to the admin (offline); null when none waits. */
    static volatile String resetAlertPending = null;
    /** What the recovery environment was last set to while linked; null: look again. */
    static volatile Boolean recoveryApplied = null;
    static final CodeTries RESET_TRIES = new CodeTries();

    /** Reset and restore are stopped on a linked computer, except in the window the admin's code opened. */
    static boolean resetGuarded(boolean linked, long now, long allowedUntil) {
        return linked && now >= allowedUntil;
    }

    /**
     * Reset this PC or System Restore would take MBSI away: it is closed, the code page opens
     * for the person who started it, and the admin hears of it.
     */
    static void stopReset(ProcessHandle process, String exe, long now) {
        String user = userKey(process.info().user().orElse(""));
        if (!DRY_RUN && !process.destroyForcibly()) return;
        Long previous = lastClosed.put(exe, now);
        if (previous == null || now - previous > 30_000L) {
            System.out.println((DRY_RUN ? "Dry run: would stop " : "Stopped ") + exe + ": a reset needs the admin's code.");
        }
        // One page per try, not one every two seconds while the person starts it again.
        if (now - resetPromptAt > 10_000L) {
            resetPromptUser = user;
            resetPromptAt = now;
        }
        if (now - lastResetAlertMs >= RESET_ALERT_GAP_MS) {
            lastResetAlertMs = now;
            resetAlertPending = exe;
            // Not in the two second check: the server may take seconds to answer.
            Thread t = new Thread(() -> safely("reset alert", PcUser::sendResetAlert), "reset-alert");
            t.setDaemon(true);
            t.start();
        }
    }

    /** The stopped reset as a "reset_blocked" alert; kept for the next sync while the server is away. */
    static void sendResetAlert() {
        String program = resetAlertPending;
        Map<String, Object> current = readLinkSnapshot();
        if (program == null || current == null) return;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "reset_blocked");
        body.put("program", program);
        Response r;
        try {
            r = httpPost(CurboxAdmin.str(current, "serverUrl") + "/api/device/alert",
                CurboxAdmin.Json.write(body), CurboxAdmin.str(current, "deviceToken"));
        } catch (IOException e) {
            return;
        }
        // A 4xx (a server without this alert, a removed computer) would not take it later either.
        if (r.code < 500) resetAlertPending = null;
        if (r.code != 200) System.out.println("The server did not take the reset alert: " + r.code + ".");
    }

    /** When the helper of [user] should open the code page: the time of the stopped reset, or 0. */
    static long resetPromptFor(String user, String owner, long promptAt, long now) {
        if (promptAt <= 0 || now - promptAt >= RESET_PROMPT_SHOW_MS) return 0L;
        return owner.isEmpty() || owner.equals(user) ? promptAt : 0L;
    }

    /**
     * While linked, the recovery environment (Shift+Restart > Troubleshoot > Reset this PC) is
     * off, except in the minutes the admin's code allowed. Its tool is slow, so it only runs on a
     * change, and from guard() every 10 minutes. unguard() turns it on when the link ends.
     */
    static synchronized void guardRecovery() {
        if (readLinkSnapshot() == null || os().resetPrograms().isEmpty()) return;
        boolean want = !resetGuarded(true, System.currentTimeMillis(), resetAllowedUntil);
        Boolean applied = recoveryApplied;
        if (applied != null && applied == want) return;
        recoveryApplied = want;
        if (DRY_RUN) {
            if (applied != null) System.out.println("Dry run: would turn the recovery environment " + (want ? "on." : "off."));
            return;
        }
        if (!CurboxAdmin.PACKAGED) return;
        Boolean state = os().recoveryEnvironment(want);
        if (applied != null || (state != null && state != want)) {
            System.out.println("Recovery environment: asked " + (want ? "on" : "off") + ", now "
                + (state == null ? "unknown" : state ? "on" : "off") + ".");
        }
    }

    /**
     * The page a stopped reset opened: the admin's six digit code allows Reset this PC and
     * System Restore for 15 minutes and turns the recovery environment back on. MBSI stays.
     * The server's own check (release) would also end the link, so the code is checked here
     * against the slow hash the server sends with each sync, as phones do offline.
     */
    static void agentResetAllow(HttpExchange ex) throws IOException {
        String code = CurboxAdmin.str(CurboxAdmin.readJsonObject(ex), "code").trim();
        if (!code.matches("[0-9]{6}")) throw new IllegalArgumentException();
        Map<String, Object> current = readLinkSnapshot();
        if (current == null) {
            CurboxAdmin.sendJson(ex, 409, CurboxAdmin.error("not_linked"));
            return;
        }
        if (!current.containsKey("releaseVerifier")) {
            // No sync since this version came: the code cannot be checked yet.
            CurboxAdmin.sendJson(ex, 503, CurboxAdmin.error("offline"));
            return;
        }
        String verifier = CurboxAdmin.str(current, "releaseVerifier");
        if (verifier.isEmpty()) {
            CurboxAdmin.sendJson(ex, 409, CurboxAdmin.error("no_code"));
            return;
        }
        long now = System.currentTimeMillis();
        // One check at a time, so tries cannot run side by side.
        synchronized (RESET_TRIES) {
            long locked = RESET_TRIES.lockedSeconds(now);
            if (locked > 0) {
                CurboxAdmin.sendJson(ex, 429, CurboxAdmin.lockedError(locked));
                return;
            }
            if (!CurboxAdmin.verifyPassword(code, verifier)) {
                int left = RESET_TRIES.fail(now);
                if (left == 0) {
                    CurboxAdmin.sendJson(ex, 429, CurboxAdmin.lockedError(RESET_TRIES.lockedSeconds(now)));
                } else {
                    Map<String, Object> out = CurboxAdmin.error("wrong_code");
                    out.put("attemptsLeft", left);
                    CurboxAdmin.sendJson(ex, 403, out);
                }
                return;
            }
            RESET_TRIES.clear();
        }
        resetAllowedUntil = now + RESET_WINDOW_MS;
        System.out.println("Reset and restore allowed for 15 minutes with the admin's code.");
        safely("recovery", PcUser::guardRecovery);
        Map<String, Object> out = CurboxAdmin.ok();
        out.put("allowedLeftMs", RESET_WINDOW_MS);
        CurboxAdmin.sendJson(ex, 200, out);
    }

    /** Wrong codes on this computer: five in a row lock the check for 15 minutes, like the server. */
    static final class CodeTries {
        static final int MAX = CurboxAdmin.MAX_LOGIN_FAILURES;
        static final long LOCK_MS = 15 * 60_000L;
        private int wrong = 0;
        private long lockedUntil = 0L;

        synchronized long lockedSeconds(long now) {
            long left = lockedUntil - now;
            return left > 0 ? (left + 999) / 1000 : 0;
        }

        /** Counts a wrong code: the tries left, 0 when the check is now locked. */
        synchronized int fail(long now) {
            if (lockedUntil != 0 && lockedUntil <= now) {
                lockedUntil = 0;
                wrong = 0;
            }
            wrong++;
            if (wrong >= MAX) {
                wrong = 0;
                lockedUntil = now + LOCK_MS;
                return 0;
            }
            return MAX - wrong;
        }

        synchronized void clear() {
            wrong = 0;
            lockedUntil = 0;
        }
    }

    static volatile long agentStartedMs = 0L;
    static volatile long lastHelperStartMs = 0L;
    static final Map<String, Long> helperSeen = new ConcurrentHashMap<>();
    static final Map<String, Long> helperSeq = new ConcurrentHashMap<>();
    static final Object USAGE_LOCK = new Object();

    /** The only part of the agent's folder users may read. */
    static Path publicDir() {
        return agentDir().resolve("public");
    }

    static Path helperKeyFile() {
        return publicDir().resolve("helper.key");
    }

    /** Says "this computer is managed" to the user side, which cannot read the link itself. */
    static Path managedMarker() {
        return publicDir().resolve("managed");
    }

    /** "PC\\Ali" or "ali" -> "ali": the same name from the helper and from the system. */
    static String userKey(String name) {
        String n = name == null ? "" : name.trim();
        n = n.substring(Math.max(n.lastIndexOf('\\'), n.lastIndexOf('/')) + 1);
        return CurboxAdmin.limit(n.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "_"), 64);
    }

    static void newHelperKey() throws IOException {
        String key = CurboxAdmin.randomHex(24);
        Files.createDirectories(publicDir());
        writeAtomic(helperKeyFile(), key);
        os().makeReadable(helperKeyFile());
        helperKey = key;
    }

    static void markManaged(boolean managed) {
        try {
            if (managed) {
                Files.createDirectories(publicDir());
                writeAtomic(managedMarker(), "1");
                os().makeReadable(managedMarker());
            } else {
                Files.deleteIfExists(managedMarker());
            }
        } catch (IOException e) {
            System.out.println("Could not mark the computer as managed: " + e);
        }
    }

    /** True on a linked computer, read as a normal user. */
    static boolean isManaged() {
        if (Files.exists(managedMarker()) || Files.exists(linkFile())) return true;
        Map<String, Object> state = agentState();
        return state != null && Boolean.TRUE.equals(state.get("linked"));
    }

    /**
     * Only a program on this computer that can read the helper key gets in. A web page cannot:
     * it sends an Origin, and it cannot set the key header without the agent's permission.
     */
    static boolean helperAllowed(HttpExchange ex) {
        if (!ex.getRemoteAddress().getAddress().isLoopbackAddress()) return false;
        String host = CurboxAdmin.header(ex, "Host");
        if (!host.equals("127.0.0.1:" + AGENT_PORT) && !host.equals("localhost:" + AGENT_PORT)) return false;
        if (!CurboxAdmin.header(ex, "Origin").isEmpty()) return false;
        String key = helperKey;
        String given = CurboxAdmin.header(ex, "X-Helper-Key");
        return key != null && !given.isEmpty()
            && java.security.MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
    }

    static void handleHelper(HttpExchange ex, String path) throws IOException {
        if (!helperAllowed(ex)) {
            CurboxAdmin.sendJson(ex, 403, CurboxAdmin.error("forbidden"));
            return;
        }
        String method = ex.getRequestMethod();
        long now = System.currentTimeMillis();
        if ("GET".equals(method) && "/helper/poll".equals(path)) {
            String user = userKey(CurboxAdmin.query(ex).getOrDefault("user", ""));
            if (user.isEmpty()) throw new IllegalArgumentException("No user");
            helperSeen.put(user, now);
            Map<String, Object> out = CurboxAdmin.ok();
            out.put("linked", readLinkSnapshot() != null);
            out.put("state", syncState);
            PcFeatures.addToPoll(out, user);
            // The agent cannot open windows on the desktop; the helper opens the code page.
            long prompt = resetPromptFor(user, resetPromptUser, resetPromptAt, now);
            if (prompt > 0) out.put("resetPrompt", prompt);
            CurboxAdmin.sendJson(ex, 200, out);
            return;
        }
        if ("POST".equals(method) && "/helper/usage".equals(path)) {
            Map<String, Object> body = CurboxAdmin.readJsonObject(ex);
            String user = userKey(CurboxAdmin.str(body, "user"));
            String id = CurboxAdmin.str(body, "helperId");
            long seq = CurboxAdmin.num(body, "seq");
            if (user.isEmpty() || !id.matches("[0-9a-f]{1,40}") || seq <= 0) throw new IllegalArgumentException("Bad report");
            // A report sent again after a lost answer is not counted twice.
            Long last = helperSeq.get(id);
            if (last == null || seq > last) {
                helperSeq.put(id, seq);
                addUsage(user, body.get("days"));
            }
            helperSeen.put(user, now);
            CurboxAdmin.sendJson(ex, 200, CurboxAdmin.ok());
            return;
        }
        if (PcFeatures.handle(ex, method, path)) return;
        CurboxAdmin.sendJson(ex, 404, CurboxAdmin.error("not_found"));
    }

    static Map<String, Object> readLinkSnapshot() {
        synchronized (AGENT_LOCK) {
            return link;
        }
    }

    /** Adds a helper's report {date: {program: ms}} to the user's file; only today and the two days before. */
    static void addUsage(String user, Object rawDays) {
        if (!(rawDays instanceof Map)) throw new IllegalArgumentException("Bad days");
        LocalDate today = LocalDate.now();
        Map<String, Map<String, Long>> add = new LinkedHashMap<>();
        for (Map.Entry<?, ?> day : ((Map<?, ?>) rawDays).entrySet()) {
            String date = String.valueOf(day.getKey());
            if (!DATE.matcher(date).matches() || !(day.getValue() instanceof Map)) continue;
            LocalDate d;
            try {
                d = LocalDate.parse(date);
            } catch (Exception e) {
                continue;
            }
            if (d.isAfter(today) || d.isBefore(today.minusDays(2))) continue;
            for (Map.Entry<?, ?> app : ((Map<?, ?>) day.getValue()).entrySet()) {
                String key = String.valueOf(app.getKey()).toLowerCase(Locale.ROOT);
                if (!USAGE_KEY.matcher(key).matches() || !(app.getValue() instanceof Number)) continue;
                long ms = Math.max(0L, Math.min(MAX_REPORT_MS, ((Number) app.getValue()).longValue()));
                if (ms > 0) add.computeIfAbsent(date, k -> new LinkedHashMap<>()).merge(key, ms, Long::sum);
            }
        }
        if (add.isEmpty()) return;
        synchronized (USAGE_LOCK) {
            Path file = usageDir().resolve(user + ".json");
            Map<String, Map<String, Long>> days = readUsageFile(file);
            add.forEach((date, apps) -> {
                Map<String, Long> into = days.computeIfAbsent(date, k -> new java.util.TreeMap<>());
                apps.forEach((key, ms) -> {
                    if (into.size() < 300 || into.containsKey(key)) into.merge(key, ms, Long::sum);
                });
            });
            saveUsageFile(file, user, days);
        }
    }

    /**
     * Every minute: a signed in user whose helper is silent gets the minute counted as
     * "untracked" (closing the helper does not stop the clock), and the helpers are started again.
     */
    static void checkHelpers() {
        long now = System.currentTimeMillis();
        if (now - agentStartedMs < HELPER_STALE_MS) return; // helpers have not had time to say hello
        boolean ok = true;
        boolean linked = readLinkSnapshot() != null;
        for (String user : os().signedInUsers()) {
            Long seen = helperSeen.get(user);
            if (seen != null && now - seen <= HELPER_STALE_MS) continue;
            ok = false;
            if (linked) {
                Map<String, Object> minute = new LinkedHashMap<>();
                Map<String, Object> apps = new LinkedHashMap<>();
                apps.put(UNTRACKED, HELPER_CHECK_MS);
                minute.put(LocalDate.now().toString(), apps);
                addUsage(user, minute);
            }
        }
        if (ok != helpersOk) System.out.println(ok ? "Every signed in user has a helper." : "A signed in user has no helper.");
        helpersOk = ok;
        if (!ok && !DRY_RUN && CurboxAdmin.PACKAGED && now - lastHelperStartMs >= HELPER_RESTART_MS) {
            lastHelperStartMs = now;
            os().startHelpers();
        }
    }

    /** Elevated, from the installer: a linked computer's agent task moves to the new install. */
    static int reinstallAgent() {
        if (CurboxAdmin.APP_PATH == null) return 2;
        if (!Files.exists(linkFile())) return 0;
        return os().installAgentService(CurboxAdmin.APP_PATH, agentDir());
    }

    /** Desktop shortcut on a managed PC: show the agent's status, or sign in again if needed. */
    static void openUserWindow() {
        startHelper();
        Map<String, Object> state = agentState();
        if (state == null) {
            os().startAgentService();
            for (int i = 0; i < 10 && state == null; i++) {
                try {
                    Thread.sleep(700);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                state = agentState();
            }
        }
        if (state == null) {
            runSetup("Protection is not running on this computer. Sign in again to turn it back on.");
            return;
        }
        if (!Boolean.TRUE.equals(state.get("linked"))) {
            runSetup("This computer is not linked to an admin. Sign in to link it.");
            return;
        }
        CurboxAdmin.openWindow(localUrl(AGENT_PORT));
    }

    /**
     * "Leave management" on the status page: the admin's computer checks the six digit
     * code. Only its yes lifts the blocks; offline, nothing changes.
     */
    static void agentRelease(HttpExchange ex) throws IOException {
        String code = CurboxAdmin.str(CurboxAdmin.readJsonObject(ex), "code").trim();
        if (!code.matches("[0-9]{6}")) throw new IllegalArgumentException();
        Map<String, Object> current;
        synchronized (AGENT_LOCK) {
            current = link;
        }
        if (current == null) {
            CurboxAdmin.sendJson(ex, 409, CurboxAdmin.error("not_linked"));
            return;
        }
        if (releaseWithCode(ex, current, code)) CurboxAdmin.sendJson(ex, 200, CurboxAdmin.ok());
    }

    /**
     * "Uninstall" from Windows' list of programs. A managed computer needs the admin's six
     * digit code, checked by the server like "Leave management"; one the admin already removed
     * or released needs none. Then this agent takes MBSI away and ends.
     */
    static void agentUninstall(HttpExchange ex) throws IOException {
        String code = CurboxAdmin.str(CurboxAdmin.readJsonObject(ex), "code").trim();
        if (CurboxAdmin.APP_PATH == null || DRY_RUN) {
            CurboxAdmin.sendJson(ex, 409, CurboxAdmin.error("not_installed"));
            return;
        }
        Map<String, Object> current;
        synchronized (AGENT_LOCK) {
            current = link;
        }
        if (current != null) {
            if (!code.matches("[0-9]{6}")) {
                CurboxAdmin.sendJson(ex, 400, CurboxAdmin.error("code_needed"));
                return;
            }
            if (!releaseWithCode(ex, current, code)) return;
        }
        os().lockInstall(installDir(), agentDir(), false);
        if (!os().removeEverything(CurboxAdmin.APP_PATH, agentDir())) {
            CurboxAdmin.sendJson(ex, 500, CurboxAdmin.error("remove_failed"));
            return;
        }
        System.out.println("Uninstalling MBSI PC.");
        CurboxAdmin.sendJson(ex, 200, CurboxAdmin.ok());
        // The removal task waits for this process to end.
        Thread end = new Thread(() -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) {
            }
            System.exit(0);
        });
        end.setDaemon(true);
        end.start();
    }

    /** The folder the installed app runs from; null when run from source. */
    static Path installDir() {
        return CurboxAdmin.APP_PATH == null ? null : Paths.get(CurboxAdmin.APP_PATH).getParent();
    }

    /** Elevated setup steps (link, update) write into the locked folders: open them first. */
    static void unlockForSetup() {
        if (CurboxAdmin.APP_PATH != null && !DRY_RUN) os().lockInstall(installDir(), agentDir(), false);
    }

    /**
     * "Uninstall" in Windows' list of programs, as the signed in user: the agent's page asks
     * for the code. Without an agent, a computer that is not managed is removed with the
     * administrator rights Windows asks for; a managed one waits until protection runs again.
     */
    static void openUninstallWindow() {
        Map<String, Object> state = agentState();
        if (state == null && isManaged()) {
            os().startAgentService();
            for (int i = 0; i < 15 && state == null; i++) {
                try {
                    Thread.sleep(700);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                state = agentState();
            }
        }
        if (state != null) {
            CurboxAdmin.openWindow(localUrl(AGENT_PORT) + "#uninstall");
            return;
        }
        if (isManaged()) {
            showMessage("MBSI PC is protecting this computer, but its protection is not running right now.\n"
                + "Restart the computer, then try Uninstall again.\n\n"
                + "MBSI PC bu kompyuterni himoya qilmoqda, lekin himoya hozir ishlamayapti.\n"
                + "Kompyuterni qayta yoqing, keyin yana o‘chirib ko‘ring.");
            return;
        }
        if (CurboxAdmin.APP_PATH != null) os().runElevated(CurboxAdmin.APP_PATH, "--uninstall-now", "");
    }

    /** Elevated: removes an install that no admin manages (no link). Refused on a linked computer. */
    static int uninstallNow() {
        if (CurboxAdmin.APP_PATH == null) return 2;
        if (Files.exists(linkFile())) return 3;
        unlockForSetup();
        return os().removeEverything(CurboxAdmin.APP_PATH, agentDir()) ? 0 : 4;
    }

    static void showMessage(String text) {
        try {
            javax.swing.JOptionPane.showMessageDialog(null, text, "MBSI PC", javax.swing.JOptionPane.INFORMATION_MESSAGE);
        } catch (Throwable t) {
            System.out.println(text);
        }
    }

    /**
     * Checks the six digit code with the server; on yes (or a computer the admin already
     * removed) the link ends and the blocks are lifted. Otherwise the server's answer is sent.
     */
    static boolean releaseWithCode(HttpExchange ex, Map<String, Object> current, String code) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        Response r;
        try {
            r = httpPost(CurboxAdmin.str(current, "serverUrl") + "/api/device/release",
                CurboxAdmin.Json.write(body), CurboxAdmin.str(current, "deviceToken"));
        } catch (IOException e) {
            CurboxAdmin.sendJson(ex, 503, CurboxAdmin.error("offline"));
            return false;
        }
        if (r.code == 200 || r.code == 401) {
            synchronized (AGENT_LOCK) {
                link = null;
            }
            Files.deleteIfExists(linkFile());
            markManaged(false);
            PcFeatures.unlinked();
            unguard();
            applyRules();
            syncState = "removed";
            System.out.println("Released with the admin's code; blocks lifted.");
            return true;
        }
        // Wrong code, lock or no code set: pass the server's answer on.
        Map<String, Object> answer = parseObject(r.body);
        CurboxAdmin.sendJson(ex, r.code, answer == null ? CurboxAdmin.error("failed") : answer);
        return false;
    }

    static Map<String, Object> agentState() {
        try {
            Response r = httpGet(localUrl(AGENT_PORT) + "local/state", 2000);
            return r.code == 200 ? parseObject(r.body) : null;
        } catch (IOException e) {
            return null;
        }
    }

    // ------------------------------------------------------------ agent (SYSTEM)

    static final Object AGENT_LOCK = new Object();
    static Map<String, Object> link;
    /** starting, connected, offline, removed, not_linked */
    static volatile String syncState = "starting";
    static volatile long lastSyncMs = 0L;
    static volatile long lastProgramsMs = 0L;
    static volatile List<Map<String, Object>> programs = new ArrayList<>();
    static volatile Set<String> blockedExes = new LinkedHashSet<>();
    static final Map<String, Long> lastClosed = new ConcurrentHashMap<>();

    static void runAgent() throws IOException {
        Files.createDirectories(agentDir());
        Files.createDirectories(usageDir());
        Files.createDirectories(publicDir());
        if (CurboxAdmin.PACKAGED) CurboxAdmin.redirectLogs(agentDir(), "curbox-agent.log");
        // A failure here must not stop protection; it is only written to the log.
        if (CurboxAdmin.PACKAGED && !DRY_RUN) safely("lock folder", () -> os().secureAgentDir(agentDir(), publicDir()));
        agentStartedMs = System.currentTimeMillis();
        newHelperKey();
        // A restart (new link, update) ends the old agent just before this one starts; its port
        // can stay taken for a few seconds, so wait for it instead of quitting at once.
        HttpServer server = null;
        for (int tries = 0; server == null; tries++) {
            try {
                server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), AGENT_PORT), 0);
            } catch (BindException e) {
                if (tries >= 30) {
                    System.out.println("The agent is already running.");
                    return;
                }
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException stop) {
                    return;
                }
            }
        }
        server.createContext("/", PcUser::handleAgent);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();

        synchronized (AGENT_LOCK) {
            link = readLink();
        }
        syncState = link == null ? "not_linked" : "starting";
        markManaged(link != null);
        safely("apply rules", PcUser::applyRules);
        safely("helper setup", PcUser::setUpHelper);

        ScheduledExecutorService timer = Executors.newScheduledThreadPool(3);
        // A thrown error would silently stop a scheduled task, so each run is guarded.
        timer.scheduleWithFixedDelay(() -> safely("sync", PcUser::sync), 0, SYNC_MS, TimeUnit.MILLISECONDS);
        timer.scheduleWithFixedDelay(() -> safely("enforce", PcUser::enforce), 1000, ENFORCE_MS, TimeUnit.MILLISECONDS);
        timer.scheduleWithFixedDelay(() -> safely("schedules", PcUser::applyRules), 30, 30, TimeUnit.SECONDS);
        timer.scheduleWithFixedDelay(() -> safely("helpers", PcUser::checkHelpers), HELPER_CHECK_MS, HELPER_CHECK_MS, TimeUnit.MILLISECONDS);
        timer.scheduleWithFixedDelay(() -> safely("guard", PcUser::guard), 20_000L, GUARD_MS, TimeUnit.MILLISECONDS);
        // Turns the recovery environment off again when the 15 minutes the code allowed are over.
        timer.scheduleWithFixedDelay(() -> safely("recovery", PcUser::guardRecovery), 30, 30, TimeUnit.SECONDS);
        System.out.println("Agent running. Linked: " + (link != null) + ". Hosts: " + hostsFile());
    }

    interface Step {
        void run() throws Exception;
    }

    static void safely(String name, Step step) {
        try {
            step.run();
        } catch (Throwable t) {
            System.out.println("Agent " + name + " failed: " + t);
        }
    }

    static Map<String, Object> readLink() {
        try {
            return Files.exists(linkFile())
                ? parseObject(new String(Files.readAllBytes(linkFile()), StandardCharsets.UTF_8))
                : null;
        } catch (IOException e) {
            return null;
        }
    }

    static void sync() throws IOException {
        Map<String, Object> current;
        synchronized (AGENT_LOCK) {
            current = link;
        }
        if (current == null) {
            if (!"removed".equals(syncState)) syncState = "not_linked";
            return;
        }

        long now = System.currentTimeMillis();
        boolean sendPrograms = now - lastProgramsMs >= PROGRAMS_MS;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("deviceName", computerName());
        body.put("appVersion", APP_VERSION);
        body.put("platform", os().platform());
        body.put("osVersion", os().osVersion());
        // Tells the admin which rules this computer has.
        body.put("policyVersion", CurboxAdmin.num(current, "policyVersion"));
        if (sendPrograms) {
            programs = scanPrograms();
            body.put("apps", programs);
        }
        if (sendPrograms) {
            Map<String, Object> protection = new LinkedHashMap<>();
            protection.put("agent", true);
            protection.put("usageHelper", helpersOk);
            protection.put("hostsFile", hostsOk);
            if (browserDnsOk != null) protection.put("browserDns", browserDnsOk);
            if (browserBlockOk != null) protection.put("browserBlock", browserBlockOk);
            if (startupOk != null) protection.put("startupEntry", startupOk);
            if (standardAccount != null) protection.put("standardAccount", standardAccount);
            body.put("protection", protection);
        }
        if (failedSyncs > 0) body.put("failedSyncs", failedSyncs);
        Set<String> sentSeen = PcFeatures.addToSync(body);
        boolean sendUsage = now - lastUsageMs >= USAGE_SEND_MS;
        if (sendUsage) {
            List<Object> usage = collectUsage();
            if (usage != null) body.put("usage", usage);
        }

        Response r;
        try {
            r = httpPost(CurboxAdmin.str(current, "serverUrl") + "/api/device/sync",
                CurboxAdmin.Json.write(body), CurboxAdmin.str(current, "deviceToken"));
        } catch (IOException e) {
            // The admin computer is off or out of reach. The last rules keep working.
            syncState = "offline";
            failedSyncs++;
            return;
        }
        if (r.code == 401) {
            // The admin removed this computer, which lifts its blocks.
            synchronized (AGENT_LOCK) {
                link = null;
            }
            Files.deleteIfExists(linkFile());
            markManaged(false);
            PcFeatures.unlinked();
            unguard();
            applyRules();
            syncState = "removed";
            System.out.println("Removed by the admin; blocks lifted.");
            return;
        }
        if (r.code == 409) {
            // The server no longer knows this key (for example after a second sign in elsewhere).
            // The last rules keep working; the status page says what to do.
            syncState = "unknown";
            failedSyncs++;
            return;
        }
        Map<String, Object> parsed = r.code == 200 ? parseObject(r.body) : null;
        if (parsed == null) {
            syncState = "offline";
            return;
        }
        if (sendPrograms) lastProgramsMs = now;
        failedSyncs = 0;
        // Not approved yet: the server sends no rules, and the page says why.
        boolean pending = Boolean.TRUE.equals(parsed.get("pending"));
        if (sendUsage) lastUsageMs = now;
        PcFeatures.readSync(parsed, sentSeen);

        List<String> apps = stringList(parsed.get("blockedApps"));
        List<String> sites = stringList(parsed.get("blockedSites"));
        Map<String, Object> rules = new LinkedHashMap<>();
        rules.put("blockedApps", apps);
        rules.put("blockedSites", sites);
        rules.put("dailyLimitMinutes", CurboxAdmin.num(parsed, "dailyLimitMinutes"));
        rules.put("schedules", parsed.get("schedules") instanceof List ? parsed.get("schedules") : new ArrayList<>());
        rules.put("policyVersion", CurboxAdmin.num(parsed, "policyVersion"));
        // The slow hash of the admin's code, never the code: checks the code that allows a reset.
        String verifier = parsed.containsKey("releaseVerifier") ? CurboxAdmin.str(parsed, "releaseVerifier") : null;
        boolean changed = false;
        synchronized (AGENT_LOCK) {
            if (link == null) return;
            for (Map.Entry<String, Object> e : rules.entrySet()) {
                if (!CurboxAdmin.sameJson(e.getValue(), link.get(e.getKey()))) {
                    link.put(e.getKey(), e.getValue());
                    changed = true;
                }
            }
            boolean newVerifier = verifier != null && !verifier.equals(link.get("releaseVerifier"));
            if (newVerifier) link.put("releaseVerifier", verifier);
            if (changed || newVerifier) writeAtomic(linkFile(), CurboxAdmin.Json.write(link));
        }
        if (changed) {
            applyRules();
            System.out.println("New rules: " + apps.size() + " programs, " + sites.size() + " websites, "
                + ((List<?>) rules.get("schedules")).size() + " schedules, limit " + rules.get("dailyLimitMinutes") + " min.");
        }
        lastSyncMs = now;
        syncState = pending ? "pending" : "connected";
        if (resetAlertPending != null) sendResetAlert();
        followMove(CurboxAdmin.str(parsed, "moveTo"), current);
    }

    static volatile long lastMoveTryMs = 0L;
    static final long MOVE_RETRY_MS = 60_000L;

    /**
     * The admin moved the server: the old one names the new address. This computer goes there
     * only once the new server accepts its key, so a server not ready yet loses no computer.
     * Then the link keeps the new address, and every later sync goes there.
     */
    static void followMove(String moveTo, Map<String, Object> current) {
        String to = moveTo == null ? "" : moveTo.trim().replaceAll("/+$", "");
        if (to.isEmpty() || !CurboxAdmin.safeMoveUrl(to)) return;
        if (to.equals(CurboxAdmin.str(current, "serverUrl"))) return;
        long now = System.currentTimeMillis();
        if (now - lastMoveTryMs < MOVE_RETRY_MS) return;
        lastMoveTryMs = now;
        Response r;
        try {
            Map<String, Object> hello = new LinkedHashMap<>();
            hello.put("deviceName", computerName());
            hello.put("appVersion", APP_VERSION);
            hello.put("platform", os().platform());
            r = httpPost(to + "/api/device/sync", CurboxAdmin.Json.write(hello), CurboxAdmin.str(current, "deviceToken"));
        } catch (IOException e) {
            System.out.println("Moving to " + to + " waits: the new server is out of reach.");
            return;
        }
        if (r.code != 200 || parseObject(r.body) == null) {
            System.out.println("Moving to " + to + " waits: the new server answered " + r.code + ".");
            return;
        }
        synchronized (AGENT_LOCK) {
            if (link == null || !CurboxAdmin.str(link, "serverUrl").equals(CurboxAdmin.str(current, "serverUrl"))) return;
            link.put("serverUrl", to);
            try {
                writeAtomic(linkFile(), CurboxAdmin.Json.write(link));
            } catch (IOException e) {
                System.out.println("Could not save the new server address: " + e);
                link.put("serverUrl", CurboxAdmin.str(current, "serverUrl"));
                return;
            }
        }
        System.out.println("Moved to the new server.");
    }

    /** Sites last written to the hosts file; null until the first write after start. */
    static List<String> hostsSites = null;
    static volatile String limitState = "none";
    static volatile List<String> activeScheduleNames = new ArrayList<>();

    /**
     * Base blocks plus the schedules active right now; at the daily limit, or in a
     * "block all" schedule, every program from the Start menu too. Runs after each rule
     * change and every 30 seconds, so schedules start and end on time.
     */
    static synchronized void applyRules() throws IOException {
        List<String> apps;
        List<String> sites;
        long limit;
        List<?> schedules;
        synchronized (AGENT_LOCK) {
            apps = link == null ? new ArrayList<>() : stringList(link.get("blockedApps"));
            sites = link == null ? new ArrayList<>() : stringList(link.get("blockedSites"));
            limit = link == null ? 0 : CurboxAdmin.num(link, "dailyLimitMinutes");
            schedules = link != null && link.get("schedules") instanceof List ? (List<?>) link.get("schedules") : new ArrayList<>();
        }
        Set<String> appSet = new LinkedHashSet<>(apps);
        Set<String> siteSet = new LinkedHashSet<>(sites);
        boolean blockAll = false;
        List<String> active = new ArrayList<>();
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        for (Object o : schedules) {
            if (!(o instanceof Map) || !scheduleActive((Map<?, ?>) o, now)) continue;
            Map<?, ?> schedule = (Map<?, ?>) o;
            active.add(String.valueOf(schedule.get("name")));
            appSet.addAll(stringList(schedule.get("blockApps")));
            siteSet.addAll(stringList(schedule.get("blockSites")));
            if (Boolean.TRUE.equals(schedule.get("blockAllApps"))) blockAll = true;
        }
        activeScheduleNames = active;
        if (limit > 0) {
            Long used = usedTodayMs();
            if (used == null) {
                // Without the usage helper there is nothing to measure, so the limit cannot apply.
                limitState = "no_usage";
            } else if (used >= limit * 60_000L) {
                limitState = "reached";
                blockAll = true;
            } else {
                limitState = "ok";
            }
        } else {
            limitState = "none";
        }
        if (blockAll) {
            for (Map<String, Object> program : programs) appSet.add(String.valueOf(program.get("p")));
        }

        Set<String> exes = new LinkedHashSet<>();
        for (String app : appSet) {
            String exe = os().blockKey(app);
            if (!os().essential().contains(exe)) exes.add(exe);
        }
        blockedExes = exes;
        List<String> siteList = new ArrayList<>(siteSet);
        if (!siteList.equals(hostsSites)) {
            try {
                writeHosts(siteList);
                hostsOk = true;
            } catch (IOException e) {
                hostsOk = false;
                throw e;
            }
            hostsSites = siteList;
        }
        // The hosts file blocks whole domains for every program; browsers also get the list,
        // which is how parts of a site (youtube.com/shorts) are blocked on a computer.
        if (CurboxAdmin.PACKAGED && !DRY_RUN && !siteList.equals(browserSites)) {
            browserBlockOk = os().browserBlocklist(blocklistRules(siteList));
            browserSites = siteList;
        }
    }

    /** Sites last given to the browsers; null until the first time after start. */
    static volatile List<String> browserSites = null;
    static volatile Boolean browserBlockOk = null;

    static final java.util.regex.Pattern BLOCK_RULE = java.util.regex.Pattern.compile(
        "[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+(/[a-z0-9._~%/+=&?-]*)?");

    /**
     * The admin's sites as browser rules: "youtube.com" or "youtube.com/shorts", lower case,
     * without "http://" or "www.". Anything else (quotes, spaces, wildcards) is left out, so
     * admin text can never become another registry value or policy.
     */
    static List<String> blocklistRules(List<String> sites) {
        Set<String> rules = new LinkedHashSet<>();
        for (String site : sites) {
            String rule = site.trim().toLowerCase(Locale.ROOT).replaceFirst("^[a-z]+://", "");
            if (rule.startsWith("www.")) rule = rule.substring(4);
            while (rule.endsWith("/")) rule = rule.substring(0, rule.length() - 1);
            if (rule.length() <= 200 && BLOCK_RULE.matcher(rule).matches()) rules.add(rule);
            if (rules.size() >= 500) break;
        }
        return new ArrayList<>(rules);
    }

    /** Firefox wants a match pattern; "*." also covers the domain itself. */
    static String firefoxPattern(String rule) {
        int slash = rule.indexOf('/');
        String host = slash < 0 ? rule : rule.substring(0, slash);
        String path = slash < 0 ? "/" : rule.substring(slash);
        return "*://*." + host + path + "*";
    }

    /** Days 1 (Monday) to 7; an end before the start means the schedule runs past midnight. */
    static boolean scheduleActive(Map<?, ?> schedule, java.time.LocalDateTime at) {
        if (Boolean.FALSE.equals(schedule.get("enabled"))) return false;
        Set<Integer> days = new LinkedHashSet<>();
        if (schedule.get("days") instanceof List) {
            for (Object d : (List<?>) schedule.get("days")) if (d instanceof Number) days.add(((Number) d).intValue());
        }
        int start = minuteOfDay(String.valueOf(schedule.get("start")));
        int end = minuteOfDay(String.valueOf(schedule.get("end")));
        if (start < 0 || end < 0 || start == end) return false;
        int day = at.getDayOfWeek().getValue();
        int previous = day == 1 ? 7 : day - 1;
        int minute = at.getHour() * 60 + at.getMinute();
        if (start < end) return days.contains(day) && minute >= start && minute < end;
        return (days.contains(day) && minute >= start) || (days.contains(previous) && minute < end);
    }

    static int minuteOfDay(String hhmm) {
        if (!CurboxAdmin.HHMM.matcher(hhmm).matches()) return -1;
        return Integer.parseInt(hhmm.substring(0, 2)) * 60 + Integer.parseInt(hhmm.substring(3));
    }

    /** Use measured on this computer today, or null when no usage helper has written anything. */
    static Long usedTodayMs() {
        List<Object> usage = collectUsage();
        if (usage == null) return null;
        String today = LocalDate.now().toString();
        for (Object o : usage) {
            Map<?, ?> day = (Map<?, ?>) o;
            if (today.equals(day.get("date")) && day.get("totalMs") instanceof Number) return ((Number) day.get("totalMs")).longValue();
        }
        return 0L;
    }

    /**
     * Closes running blocked programs, new ones that wait for the admin, and on a linked
     * computer a reset or restore without the admin's code. Runs every two seconds.
     */
    static void enforce() {
        Set<String> blocked = blockedExes;
        long now = System.currentTimeMillis();
        Set<String> resets = resetGuarded(readLinkSnapshot() != null, now, resetAllowedUntil) ? os().resetPrograms() : Set.of();
        if (blocked.isEmpty() && !PcFeatures.installApproval && resets.isEmpty()) return;
        long self = ProcessHandle.current().pid();
        ProcessHandle.allProcesses().forEach(process -> {
            try {
                if (process.pid() == self) return;
                String exe = os().processKey(process);
                if (exe == null || os().essential().contains(exe)) return;
                if (resets.contains(exe)) {
                    stopReset(process, exe, now);
                    return;
                }
                if (!blocked.contains(exe) && !PcFeatures.shouldHold(process, exe, now)) return;
                if (DRY_RUN) {
                    Long previous = lastClosed.put(exe, now);
                    if (previous == null || now - previous > 30_000L) System.out.println("Dry run: would close " + exe);
                    return;
                }
                if (process.destroyForcibly()) {
                    Long previous = lastClosed.put(exe, now);
                    if (previous == null || now - previous > 30_000L) System.out.println("Closed blocked program " + exe);
                }
            } catch (Exception ignored) {
                // Some system processes cannot be read; they are never blocked anyway.
            }
        });
    }

    /**
     * Rewrites only the marked Curbox part of the hosts file. A name goes in only if it
     * looks like a plain domain, so admin text can never add other lines to the file.
     */
    static void writeHosts(List<String> sites) throws IOException {
        Path hosts = hostsFile();
        String original = Files.exists(hosts) ? new String(Files.readAllBytes(hosts), StandardCharsets.ISO_8859_1) : "";
        String updated = hostsText(original, sites, os().hostsNewline());
        if (updated.equals(original)) return;
        String override = System.getenv("CURBOX_HOSTS_FILE");
        if (DRY_RUN && (override == null || override.trim().isEmpty())) {
            System.out.println("Dry run: would update " + hosts + " for " + sites.size() + " websites.");
            return;
        }
        Files.write(hosts, updated.getBytes(StandardCharsets.ISO_8859_1));
        if (!DRY_RUN) os().flushDns();
        System.out.println("Hosts file updated for " + sites.size() + " websites.");
    }

    /** The hosts file text with MBSI's marked part replaced by these sites (none: removed). */
    static String hostsText(String original, List<String> sites, String nl) {
        String kept = removeHostsSection(original).replaceAll("[\\r\\n]+$", "");

        Set<String> names = new LinkedHashSet<>();
        for (String site : sites) {
            String domain = site.trim().toLowerCase(Locale.ROOT);
            // Paths like youtube.com/shorts cannot be blocked for a whole computer.
            if (!domain.matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+")) continue;
            String bare = domain.startsWith("www.") ? domain.substring(4) : domain;
            names.add(bare);
            names.add("www." + bare);
            names.add("m." + bare);
        }

        StringBuilder sb = new StringBuilder(kept);
        if (!names.isEmpty()) {
            sb.append(nl).append(nl).append(HOSTS_START).append(nl);
            for (String name : names) sb.append("0.0.0.0 ").append(name).append(nl);
            sb.append(HOSTS_END);
        }
        sb.append(nl);
        return sb.toString();
    }

    static String removeHostsSection(String text) {
        int start = text.indexOf(HOSTS_START);
        if (start < 0) return text;
        int end = text.indexOf(HOSTS_END, start);
        String after = end < 0 ? "" : text.substring(end + HOSTS_END.length());
        return text.substring(0, start) + after.replaceFirst("^\\r?\\n", "");
    }

    /** Programs people can start here, as [{"p": "telegram.exe", "l": "Telegram"}]; the last list if the scan fails. */
    static List<Map<String, Object>> scanPrograms() {
        List<Map<String, Object>> found = os().scanPrograms(agentDir());
        return found == null ? programs : found;
    }

    /** {key: label} as the sorted list the server expects. */
    static List<Map<String, Object>> programList(Map<String, String> byKey) {
        List<Map<String, Object>> list = new ArrayList<>();
        byKey.forEach((key, label) -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("p", key);
            entry.put("l", label);
            list.add(entry);
        });
        list.sort((a, b) -> String.valueOf(a.get("l")).compareToIgnoreCase(String.valueOf(b.get("l"))));
        return list;
    }

    static void handleAgent(HttpExchange ex) throws IOException {
        try {
            String requested = ex.getRequestURI().getPath();
            if (requested.startsWith("/helper/")) {
                handleHelper(ex, requested);
                return;
            }
            if (!isLocalRequest(ex, AGENT_PORT)) {
                CurboxAdmin.sendJson(ex, 403, CurboxAdmin.error("forbidden"));
                return;
            }
            String path = ex.getRequestURI().getPath();
            if ("POST".equals(ex.getRequestMethod())) {
                if ("/local/release".equals(path)) {
                    agentRelease(ex);
                } else if ("/local/uninstall".equals(path)) {
                    agentUninstall(ex);
                } else if ("/local/reset-allow".equals(path)) {
                    agentResetAllow(ex);
                } else {
                    CurboxAdmin.sendJson(ex, 404, CurboxAdmin.error("not_found"));
                }
                return;
            }
            if (!"GET".equals(ex.getRequestMethod())) {
                CurboxAdmin.sendJson(ex, 405, CurboxAdmin.error("method_not_allowed"));
                return;
            }
            if (serveCommon(ex, path)) return;
            if (!"/local/state".equals(path)) {
                CurboxAdmin.sendJson(ex, 404, CurboxAdmin.error("not_found"));
                return;
            }
            Map<String, Object> current;
            synchronized (AGENT_LOCK) {
                current = link == null ? null : new LinkedHashMap<>(link);
            }
            Map<String, String> labels = new LinkedHashMap<>();
            for (Map<String, Object> program : programs) {
                labels.put(String.valueOf(program.get("p")), String.valueOf(program.get("l")));
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("screen", "agent");
            out.put("linked", current != null);
            out.put("state", syncState);
            out.put("lastSyncMs", lastSyncMs);
            out.put("computerName", computerName());
            if (current != null) {
                out.put("username", CurboxAdmin.str(current, "username"));
                List<Object> blockedPrograms = new ArrayList<>();
                for (String exe : blockedExes) blockedPrograms.add(labels.getOrDefault(exe, exe));
                out.put("blockedPrograms", blockedPrograms);
                out.put("blockedSites", stringList(current.get("blockedSites")));
                out.put("resetAllowedLeftMs", Math.max(0L, resetAllowedUntil - System.currentTimeMillis()));
            }
            CurboxAdmin.sendJson(ex, 200, out);
        } catch (IllegalArgumentException e) {
            CurboxAdmin.sendJson(ex, 400, CurboxAdmin.error("bad_request"));
        } catch (Exception e) {
            System.out.println("Agent page failed: " + e);
            CurboxAdmin.sendJson(ex, 500, CurboxAdmin.error("server_error"));
        } finally {
            ex.close();
        }
    }
}
