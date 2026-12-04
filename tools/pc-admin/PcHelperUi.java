import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ImageIcon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JWindow;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The windows the helper shows in the user's session: admin messages, "time is up" with a
 * way to ask for more, programs that wait for the admin, and the notice while the admin
 * watches the screen. All text is Uzbek, like the rest of MBSI for students.
 */
final class PcHelperUi {

    static final long FRAME_MS = 1_500L;
    static final int FRAME_MAX_WIDTH = 1280;
    static final long LIMIT_SNOOZE_MS = 5 * 60_000L;

    private static final Color DARK = new Color(0x111827);
    private static final Color BLUE = new Color(0x1D4ED8);
    private static final Color RED = new Color(0xDC2626);
    private static final Font TEXT = new Font(Font.SANS_SERIF, Font.PLAIN, 18);
    private static final Font TITLE = new Font(Font.SANS_SERIF, Font.BOLD, 22);

    private static boolean enabled = !GraphicsEnvironment.isHeadless();

    // Everything below is touched on the Swing thread only.
    private static JFrame messageWindow;
    private static String messageShown = "";
    private static final Set<String> messagesDone = new LinkedHashSet<>();
    private static JFrame limitWindow;
    private static JLabel limitStatus;
    private static long limitSnoozedUntil = 0L;
    private static JFrame heldWindow;
    private static JPanel heldList;
    private static String heldShown = "";
    private static String heldSnoozed = "";
    private static JWindow liveNotice;

    private static volatile boolean liveOn = false;
    private static Thread liveThread;

    private PcHelperUi() {
    }

    /** Called with each answer to the helper's poll. */
    static void update(Map<String, Object> poll) {
        if (!enabled) return;
        boolean live = Boolean.TRUE.equals(poll.get("liveView"));
        setLive(live);
        SwingUtilities.invokeLater(() -> {
            try {
                showMessages(poll.get("messages"));
                showLimit(CurboxAdmin.str(poll, "limit"), CurboxAdmin.str(poll, "timeRequest"));
                showHeld(poll.get("held"));
                showLiveNotice(live);
            } catch (Throwable t) {
                System.out.println("Helper window failed: " + t);
            }
        });
    }

    // ------------------------------------------------------------ admin messages

    private static void showMessages(Object raw) {
        if (messageWindow != null) return; // one at a time; the next after OK
        if (!(raw instanceof List)) return;
        for (Object o : (List<?>) raw) {
            if (!(o instanceof Map)) continue;
            Map<?, ?> m = (Map<?, ?>) o;
            String id = String.valueOf(m.get("id"));
            if (messagesDone.contains(id)) continue;
            openMessage(id, String.valueOf(m.get("text") == null ? "" : m.get("text")), Boolean.TRUE.equals(m.get("image")));
            return;
        }
    }

    private static void openMessage(String id, String text, boolean hasImage) {
        messageShown = id;
        JFrame f = new JFrame("O‘qituvchidan xabar");
        f.setUndecorated(true);
        f.setAlwaysOnTop(true);
        f.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        JPanel root = new JPanel(new BorderLayout(0, 18));
        root.setBackground(DARK);
        root.setBorder(BorderFactory.createEmptyBorder(48, 64, 48, 64));
        JLabel title = label("O‘qituvchidan xabar", TITLE, Color.WHITE);
        title.setHorizontalAlignment(SwingConstants.CENTER);
        root.add(title, BorderLayout.NORTH);

        JPanel middle = new JPanel();
        middle.setOpaque(false);
        middle.setLayout(new BoxLayout(middle, BoxLayout.Y_AXIS));
        middle.add(Box.createVerticalGlue());
        if (!text.isEmpty()) {
            Rectangle screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
            JLabel body = html(text, Math.min(900, screen.width - 200), true);
            body.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 26));
            body.setForeground(Color.WHITE);
            body.setAlignmentX(Component.CENTER_ALIGNMENT);
            middle.add(body);
        }
        if (hasImage) {
            JLabel picture = new JLabel("Rasm yuklanmoqda…", SwingConstants.CENTER);
            picture.setForeground(Color.LIGHT_GRAY);
            picture.setAlignmentX(Component.CENTER_ALIGNMENT);
            middle.add(Box.createVerticalStrut(16));
            middle.add(picture);
            new Thread(() -> loadPicture(id, picture), "message-image").start();
        }
        middle.add(Box.createVerticalGlue());
        root.add(middle, BorderLayout.CENTER);

        JButton ok = button("Tushunarli", BLUE);
        ok.addActionListener(e -> {
            messagesDone.add(id);
            f.dispose();
            messageWindow = null;
            new Thread(() -> PcHelper.call("POST", "/helper/seen", json(Map.of("ids", List.of(id))), "application/json"), "message-seen").start();
        });
        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.CENTER));
        bottom.setOpaque(false);
        bottom.add(ok);
        root.add(bottom, BorderLayout.SOUTH);

        f.setContentPane(root);
        Rectangle screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        f.setBounds(screen);
        f.setVisible(true);
        f.toFront();
        ok.requestFocusInWindow();
        messageWindow = f;
    }

    private static void loadPicture(String id, JLabel target) {
        PcHelper.Reply r = PcHelper.call("GET", "/helper/message-image?id=" + id, null, null);
        Image image = null;
        if (r.code == 200) {
            try {
                image = ImageIO.read(new ByteArrayInputStream(r.body));
            } catch (IOException ignored) {
                // shown as missing below
            }
        }
        Image shown = image;
        SwingUtilities.invokeLater(() -> {
            if (shown == null) {
                target.setText("Rasmni yuklab bo‘lmadi.");
                return;
            }
            Rectangle screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
            int maxW = screen.width - 200;
            int maxH = screen.height / 2;
            int w = shown.getWidth(null);
            int h = shown.getHeight(null);
            double scale = Math.min(1.0, Math.min((double) maxW / w, (double) maxH / h));
            target.setText("");
            target.setIcon(new ImageIcon(shown.getScaledInstance((int) (w * scale), (int) (h * scale), Image.SCALE_SMOOTH)));
        });
    }

    // ------------------------------------------------------------ time is up

    private static void showLimit(String limit, String request) {
        boolean reached = "reached".equals(limit);
        if (!reached) {
            if (limitWindow != null) {
                limitWindow.dispose();
                limitWindow = null;
            }
            limitSnoozedUntil = 0L;
            return;
        }
        if (limitWindow == null) {
            if (System.currentTimeMillis() < limitSnoozedUntil) return;
            JFrame f = smallWindow("Vaqt tugadi");
            JPanel root = panel();
            root.add(label("Bugungi vaqtingiz tugadi", TITLE, DARK));
            root.add(Box.createVerticalStrut(8));
            root.add(wrapped("Dasturlar yopiladi. Kerak bo‘lsa, o‘qituvchidan qo‘shimcha 15 daqiqa so‘rang."));
            root.add(Box.createVerticalStrut(12));
            limitStatus = label(" ", TEXT, new Color(0x374151));
            root.add(limitStatus);
            root.add(Box.createVerticalStrut(12));
            JButton ask = button("15 daqiqa so‘rash", BLUE);
            ask.addActionListener(e -> {
                ask.setEnabled(false);
                limitStatus.setText("Yuborilmoqda…");
                new Thread(() -> {
                    PcHelper.Reply r = PcHelper.call("POST", "/helper/ask-time", json(Map.of("minutes", 15)), "application/json");
                    Map<String, Object> answer = r.code == 200 ? PcUser.parseObject(r.text()) : null;
                    String status = answer == null ? "failed" : CurboxAdmin.str(answer, "status");
                    SwingUtilities.invokeLater(() -> {
                        limitStatus.setText(timeText(status));
                        ask.setEnabled(!"pending".equals(status) && !"too_many".equals(status));
                    });
                }, "ask-time").start();
            });
            JButton later = button("Yopish", new Color(0x6B7280));
            later.addActionListener(e -> {
                limitSnoozedUntil = System.currentTimeMillis() + LIMIT_SNOOZE_MS;
                f.dispose();
                limitWindow = null;
            });
            root.add(buttons(ask, later));
            show(f, root);
            limitWindow = f;
        }
        if (limitStatus != null && !request.isEmpty()) limitStatus.setText(timeText(request));
    }

    static String timeText(String status) {
        switch (status) {
            case "pending":
                return "So‘rov yuborildi. O‘qituvchi javobini kuting.";
            case "too_many":
                return "Bugun boshqa so‘rab bo‘lmaydi.";
            case "failed":
                return "Yuborilmadi. Birozdan keyin qayta urinib ko‘ring.";
            default:
                return " ";
        }
    }

    // ------------------------------------------------------------ programs that wait

    private static void showHeld(Object raw) {
        List<Map<String, Object>> items = new ArrayList<>();
        if (raw instanceof List) {
            for (Object o : (List<?>) raw) {
                if (!(o instanceof Map)) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) m.put(String.valueOf(e.getKey()), e.getValue());
                items.add(m);
            }
        }
        StringBuilder keyBuilder = new StringBuilder();
        StringBuilder newest = new StringBuilder();
        for (Map<String, Object> m : items) {
            keyBuilder.append(CurboxAdmin.str(m, "pkg")).append('=').append(CurboxAdmin.str(m, "status")).append(';');
            newest.append(CurboxAdmin.str(m, "pkg")).append(CurboxAdmin.num(m, "lastAt") / 10_000L).append(';');
        }
        String key = keyBuilder.toString();
        if (items.isEmpty()) {
            if (heldWindow != null) {
                heldWindow.dispose();
                heldWindow = null;
            }
            heldShown = "";
            return;
        }
        // Closed with Yopish: shown again only when a program is started again.
        if (heldWindow == null && newest.toString().equals(heldSnoozed)) return;
        if (key.equals(heldShown) && heldWindow != null) return;
        heldShown = key;
        if (heldWindow == null) {
            JFrame f = smallWindow("Ruxsat kerak");
            JPanel root = panel();
            root.add(label("Bu dastur o‘qituvchi ruxsatini kutmoqda", TITLE, DARK));
            root.add(Box.createVerticalStrut(8));
            root.add(wrapped("Yangi dasturlar faqat o‘qituvchi ruxsat bergandan keyin ishlaydi."));
            root.add(Box.createVerticalStrut(12));
            heldList = new JPanel();
            heldList.setOpaque(false);
            heldList.setLayout(new BoxLayout(heldList, BoxLayout.Y_AXIS));
            heldList.setAlignmentX(Component.LEFT_ALIGNMENT);
            root.add(heldList);
            JButton close = button("Yopish", new Color(0x6B7280));
            String snoozeKey = newest.toString();
            close.addActionListener(e -> {
                heldSnoozed = snoozeKey;
                f.dispose();
                heldWindow = null;
            });
            root.add(Box.createVerticalStrut(12));
            root.add(buttons(close));
            show(f, root);
            heldWindow = f;
        }
        heldList.removeAll();
        for (Map<String, Object> m : items) {
            String pkg = CurboxAdmin.str(m, "pkg");
            String status = CurboxAdmin.str(m, "status");
            JPanel row = new JPanel(new BorderLayout(12, 0));
            row.setOpaque(false);
            row.setAlignmentX(Component.LEFT_ALIGNMENT);
            row.setBorder(BorderFactory.createEmptyBorder(4, 0, 4, 0));
            JLabel name = label(CurboxAdmin.str(m, "label"), TEXT.deriveFont(Font.BOLD), DARK);
            row.add(name, BorderLayout.CENTER);
            if (status.isEmpty() || "failed".equals(status)) {
                JButton ask = button("Ruxsat so‘rash", BLUE);
                ask.addActionListener(e -> {
                    ask.setEnabled(false);
                    new Thread(() -> PcHelper.call("POST", "/helper/ask-install", json(Map.of("pkg", pkg)), "application/json"), "ask-install").start();
                });
                row.add(ask, BorderLayout.EAST);
            } else {
                row.add(label(installText(status), TEXT, new Color(0x374151)), BorderLayout.EAST);
            }
            heldList.add(row);
        }
        heldList.revalidate();
        heldWindow.pack();
        heldWindow.repaint();
    }

    static String installText(String status) {
        switch (status) {
            case "pending":
                return "So‘raldi, javob kutilmoqda";
            case "approved":
                return "Ruxsat berildi";
            case "too_many":
                return "So‘rovlar juda ko‘p";
            default:
                return "Yuborilmadi";
        }
    }

    // ------------------------------------------------------------ live view

    private static void showLiveNotice(boolean live) {
        if (!live) {
            if (liveNotice != null) {
                liveNotice.dispose();
                liveNotice = null;
            }
            return;
        }
        if (liveNotice != null) return;
        JWindow w = new JWindow();
        w.setAlwaysOnTop(true);
        w.setFocusableWindowState(false);
        JLabel text = label("●  O‘qituvchi ekraningizni ko‘ryapti", new Font(Font.SANS_SERIF, Font.BOLD, 14), Color.WHITE);
        text.setOpaque(true);
        text.setBackground(RED);
        text.setBorder(BorderFactory.createEmptyBorder(6, 12, 6, 12));
        w.setContentPane(text);
        w.pack();
        Rectangle screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        w.setLocation(screen.x + screen.width - w.getWidth() - 16, screen.y + 16);
        w.setVisible(true);
        liveNotice = w;
    }

    private static synchronized void setLive(boolean on) {
        liveOn = on;
        if (!on || (liveThread != null && liveThread.isAlive())) return;
        liveThread = new Thread(PcHelperUi::sendFrames, "live-view");
        liveThread.setDaemon(true);
        liveThread.start();
    }

    /** While the admin watches: a picture of the screen every 1.5 seconds. */
    private static void sendFrames() {
        // On Wayland (Hyprland, Omarchy) Java sees only its own XWayland windows: grim reads the screen.
        boolean grim = waylandGrim();
        Robot robot = null;
        if (!grim) {
            try {
                robot = new Robot();
            } catch (Exception e) {
                System.out.println("Live view cannot read the screen: " + e);
                return;
            }
        }
        while (liveOn) {
            long started = System.currentTimeMillis();
            try {
                BufferedImage shot;
                if (grim) {
                    shot = grimShot();
                } else {
                    shot = robot.createScreenCapture(new Rectangle(Toolkit.getDefaultToolkit().getScreenSize()));
                }
                if (shot == null) throw new IOException("no picture of the screen");
                byte[] jpeg = jpeg(scaled(shot), 0.6f);
                PcHelper.Reply r = PcHelper.call("POST", "/helper/frame", jpeg, "image/jpeg");
                if (r.code == 200) {
                    Map<String, Object> answer = PcUser.parseObject(r.text());
                    if (answer != null && Boolean.FALSE.equals(answer.get("liveView"))) liveOn = false;
                }
            } catch (Throwable t) {
                System.out.println("Live view frame failed: " + t);
            }
            long wait = FRAME_MS - (System.currentTimeMillis() - started);
            if (wait > 0) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    static boolean waylandGrim() {
        String wayland = System.getenv("WAYLAND_DISPLAY");
        if (wayland == null || wayland.isEmpty()) return false;
        for (String dir : new String[] {"/usr/bin", "/usr/local/bin", "/bin"}) {
            if (new java.io.File(dir, "grim").canExecute()) return true;
        }
        return false;
    }

    /** One PNG of every screen from grim, read from its output. */
    static BufferedImage grimShot() throws IOException {
        Process p = new ProcessBuilder("grim", "-t", "png", "-").redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            BufferedImage image = ImageIO.read(p.getInputStream());
            p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            return image;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            p.destroy();
        }
    }

    static BufferedImage scaled(BufferedImage src) {
        if (src.getWidth() <= FRAME_MAX_WIDTH) return src;
        int w = FRAME_MAX_WIDTH;
        int h = (int) Math.round(src.getHeight() * ((double) w / src.getWidth()));
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(src, 0, 0, w, h, null);
        g.dispose();
        return out;
    }

    static byte[] jpeg(BufferedImage image, float quality) throws IOException {
        BufferedImage rgb = image;
        if (image.getType() != BufferedImage.TYPE_INT_RGB) {
            rgb = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D g = rgb.createGraphics();
            g.drawImage(image, 0, 0, null);
            g.dispose();
        }
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ImageOutputStream stream = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(stream);
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(quality);
            writer.write(null, new IIOImage(rgb, null, null), param);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------ small parts

    private static byte[] json(Map<String, Object> body) {
        return CurboxAdmin.Json.write(body).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static JFrame smallWindow(String title) {
        JFrame f = new JFrame("MBSI: " + title);
        f.setAlwaysOnTop(true);
        f.setResizable(false);
        f.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        return f;
    }

    private static JPanel panel() {
        JPanel root = new JPanel();
        root.setLayout(new BoxLayout(root, BoxLayout.Y_AXIS));
        root.setBackground(Color.WHITE);
        root.setBorder(BorderFactory.createEmptyBorder(24, 28, 24, 28));
        return root;
    }

    private static void show(JFrame f, JPanel root) {
        f.setContentPane(root);
        f.pack();
        f.setSize(Math.max(f.getWidth(), 520), f.getHeight());
        f.setLocationRelativeTo(null);
        f.setVisible(true);
        f.toFront();
    }

    private static JLabel label(String text, Font font, Color color) {
        JLabel l = new JLabel(text);
        l.setFont(font);
        l.setForeground(color);
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        return l;
    }

    private static JComponent wrapped(String text) {
        JLabel l = html(text, 440, false);
        l.setFont(TEXT);
        l.setForeground(new Color(0x374151));
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        return l;
    }

    /**
     * Text that wraps only between words, so "qo‘shimcha" stays whole (a text area breaks at
     * the ‘). The text is escaped: admin messages are shown as typed, never as markup.
     */
    static JLabel html(String text, int width, boolean center) {
        StringBuilder sb = new StringBuilder();
        // The ‘ of o‘ and g‘ counts as an opening quote, so lines break before it; the Uzbek
        // letter mark ʻ looks the same and keeps the word whole.
        String shown = text.replace('\u2018', '\u02BB').replace('\u2019', '\u02BC');
        for (char c : shown.toCharArray()) {
            switch (c) {
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '&': sb.append("&amp;"); break;
                case '"': sb.append("&quot;"); break;
                case '\n': sb.append("<br>"); break;
                case '\r': break;
                default: sb.append(c);
            }
        }
        JLabel l = new JLabel("<html><div style='width:" + width + "px" + (center ? ";text-align:center" : "") + "'>" + sb + "</div></html>");
        l.setHorizontalAlignment(center ? SwingConstants.CENTER : SwingConstants.LEFT);
        return l;
    }

    private static JButton button(String text, Color color) {
        JButton b = new JButton(text);
        b.setFont(TEXT.deriveFont(Font.BOLD, 16f));
        b.setForeground(Color.WHITE);
        b.setBackground(color);
        b.setOpaque(true);
        b.setBorderPainted(false);
        b.setFocusPainted(false);
        b.setBorder(BorderFactory.createEmptyBorder(10, 20, 10, 20));
        return b;
    }

    private static JPanel buttons(JButton... list) {
        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        row.setOpaque(false);
        row.setAlignmentX(Component.LEFT_ALIGNMENT);
        for (int i = 0; i < list.length; i++) {
            if (i > 0) row.add(Box.createHorizontalStrut(10));
            row.add(list[i]);
        }
        return row;
    }
}
