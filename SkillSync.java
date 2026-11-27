import javax.swing.*;
import javax.swing.border.*;
import javax.swing.plaf.FontUIResource;
import javax.swing.table.*;
import java.awt.*;
import java.awt.event.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.*;

/* =====================================================================
   SKILLSYNC - Student Skill & Career Development Platform
   Entry point
   ===================================================================== */
public class SkillSync {
    public static void main(String[] args) {
        DataStore store = new DataStore();          // loads saved data
        SwingUtilities.invokeLater(() -> {          // all GUI work runs on the Swing thread
            Theme.install();
            new AppFrame(store).setVisible(true);
        });
    }
}

/* =====================================================================
   MODELS: small immutable classes (records) and an enum
   ===================================================================== */
enum Level {
    BEGINNER("Beginner", 33), INTERMEDIATE("Intermediate", 66), ADVANCED("Advanced", 100);

    final String label;
    final int percent;      // used to calculate average skill strength

    Level(String label, int percent) {
        this.label = label;
        this.percent = percent;
    }

    @Override
    public String toString() { return label; }
}

record Skill(String name, String category, Level level) { }
record Goal(String title, boolean done) { }
record Task(String title, LocalDate deadline, boolean done) { }
record User(String name, String email, String course, int year, String salt, String hash) { }

// Numbers shown on the dashboard, calculated in one place
record Stats(int skills, int goalsDone, int goalsTotal, int tasksDone, int tasksTotal,
             int skillPercent, int overall) {
    static int percent(int part, int total) { return total == 0 ? 0 : part * 100 / total; }
    int tasksPending() { return tasksTotal - tasksDone; }
    int goalsPercent() { return percent(goalsDone, goalsTotal); }
    int tasksPercent() { return percent(tasksDone, tasksTotal); }
}

// Everything that belongs to one logged-in student
class Profile {
    final User user;
    final List<Skill> skills = new ArrayList<>();
    final List<Goal> goals = new ArrayList<>();
    final List<Task> tasks = new ArrayList<>();
    final List<String> log = new ArrayList<>();     // recent activity, newest first

    Profile(User user) { this.user = user; }
}

/* =====================================================================
   BACKEND: password hashing
   ===================================================================== */
final class PasswordUtil {
    private static final SecureRandom RANDOM = new SecureRandom();

    // Random salt, so two students with the same password get different hashes
    static String newSalt() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    // SHA-256 of (salt + password), written as hex text
    static String hash(String salt, String password) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((salt + password).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    // Constant-time comparison
    static boolean matches(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}

/* =====================================================================
   BACKEND: DataStore - keeps all data in memory and saves it to a file
   ===================================================================== */
class DataStore {
    static final String[] CATEGORIES = {
        "Programming", "Web Development", "Database Management",
        "Artificial Intelligence", "Data Structures", "Communication"
    };

    private static final Path FILE = Paths.get("data", "skillsync.dat");
    private static final Pattern_Holder EMAIL = new Pattern_Holder();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("dd MMM, HH:mm", Locale.ENGLISH);
    private static final int MAX_LOG = 15;

    // email -> profile. A HashMap finds a student instantly, no matter how many exist.
    private final Map<String, Profile> profiles = new HashMap<>();

    // One background thread does the file writing, so the screen never freezes
    private final ExecutorService saver = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "saver");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean savePending = new AtomicBoolean(false);
    private final Object fileLock = new Object();

    DataStore() {
        load();
        // Make sure the latest data is written when the window is closed
        Runtime.getRuntime().addShutdownHook(new Thread(this::writeAll));
    }

    /* ---------- accounts ---------- */

    // Returns an error message, or empty if the account was created
    synchronized Optional<String> register(String name, String email, String course, int year,
                                           String password, String confirm) {
        name = clean(name);
        email = clean(email).toLowerCase();
        course = clean(course);

        if (name.length() < 2) return Optional.of("Please enter your full name.");
        if (!EMAIL.isValid(email)) return Optional.of("Please enter a valid email address.");
        if (course.isEmpty()) return Optional.of("Please enter your course.");
        if (password.length() < 6) return Optional.of("Password must be at least 6 characters.");
        if (!password.equals(confirm)) return Optional.of("Passwords do not match.");
        if (profiles.containsKey(email)) return Optional.of("This email is already registered.");

        String salt = PasswordUtil.newSalt();
        User user = new User(name, email, course, year, salt, PasswordUtil.hash(salt, password));
        Profile profile = new Profile(user);
        profiles.put(email, profile);
        log(profile, "Account created");
        requestSave();
        return Optional.empty();
    }

    synchronized Optional<Profile> login(String email, String password) {
        Profile profile = profiles.get(clean(email).toLowerCase());
        if (profile == null) return Optional.empty();
        String attempt = PasswordUtil.hash(profile.user.salt(), password);
        return PasswordUtil.matches(attempt, profile.user.hash()) ? Optional.of(profile) : Optional.empty();
    }

    /* ---------- skills ---------- */

    synchronized List<Skill> skills(Profile p) { return List.copyOf(p.skills); }

    synchronized Optional<String> addSkill(Profile p, Skill s) {
        Skill skill = new Skill(clean(s.name()), s.category(), s.level());
        Optional<String> problem = checkSkill(p, skill, -1);
        if (problem.isPresent()) return problem;
        p.skills.add(skill);
        log(p, "Added skill: " + skill.name());
        requestSave();
        return Optional.empty();
    }

    synchronized Optional<String> updateSkill(Profile p, int index, Skill s) {
        if (index < 0 || index >= p.skills.size()) return Optional.of("Select a skill from the table first.");
        Skill skill = new Skill(clean(s.name()), s.category(), s.level());
        Optional<String> problem = checkSkill(p, skill, index);
        if (problem.isPresent()) return problem;
        p.skills.set(index, skill);
        log(p, "Updated skill: " + skill.name());
        requestSave();
        return Optional.empty();
    }

    synchronized void deleteSkill(Profile p, int index) {
        if (index < 0 || index >= p.skills.size()) return;
        Skill removed = p.skills.remove(index);
        log(p, "Deleted skill: " + removed.name());
        requestSave();
    }

    // ignoreIndex lets an update keep its own name without counting as a duplicate
    private Optional<String> checkSkill(Profile p, Skill skill, int ignoreIndex) {
        if (skill.name().isEmpty()) return Optional.of("Skill name cannot be empty.");
        if (skill.name().length() > 50) return Optional.of("Skill name must be 50 characters or less.");
        boolean duplicate = IntStream.range(0, p.skills.size())
                .anyMatch(k -> k != ignoreIndex && p.skills.get(k).name().equalsIgnoreCase(skill.name()));
        return duplicate ? Optional.of("You have already added this skill.") : Optional.empty();
    }

    /* ---------- learning goals ---------- */

    synchronized List<Goal> goals(Profile p) { return List.copyOf(p.goals); }

    synchronized Optional<String> addGoal(Profile p, String title) {
        String t = clean(title);
        if (t.isEmpty()) return Optional.of("Goal title cannot be empty.");
        if (t.length() > 120) return Optional.of("Goal title must be 120 characters or less.");
        p.goals.add(new Goal(t, false));
        log(p, "Added goal: " + t);
        requestSave();
        return Optional.empty();
    }

    synchronized void toggleGoal(Profile p, int index) {
        if (index < 0 || index >= p.goals.size()) return;
        Goal old = p.goals.get(index);
        Goal updated = new Goal(old.title(), !old.done());
        p.goals.set(index, updated);
        log(p, (updated.done() ? "Completed goal: " : "Reopened goal: ") + updated.title());
        requestSave();
    }

    synchronized void deleteGoal(Profile p, int index) {
        if (index < 0 || index >= p.goals.size()) return;
        Goal removed = p.goals.remove(index);
        log(p, "Deleted goal: " + removed.title());
        requestSave();
    }

    /* ---------- daily tasks ---------- */

    synchronized List<Task> tasks(Profile p) { return List.copyOf(p.tasks); }

    synchronized Optional<String> addTask(Profile p, String title, LocalDate deadline) {
        String t = clean(title);
        if (t.isEmpty()) return Optional.of("Task title cannot be empty.");
        if (t.length() > 120) return Optional.of("Task title must be 120 characters or less.");
        p.tasks.add(new Task(t, deadline, false));
        p.tasks.sort(Comparator.comparing(Task::deadline));     // earliest deadline first
        log(p, "Added task: " + t);
        requestSave();
        return Optional.empty();
    }

    synchronized void toggleTask(Profile p, int index) {
        if (index < 0 || index >= p.tasks.size()) return;
        Task old = p.tasks.get(index);
        Task updated = new Task(old.title(), old.deadline(), !old.done());
        p.tasks.set(index, updated);
        log(p, (updated.done() ? "Completed task: " : "Reopened task: ") + updated.title());
        requestSave();
    }

    synchronized void deleteTask(Profile p, int index) {
        if (index < 0 || index >= p.tasks.size()) return;
        Task removed = p.tasks.remove(index);
        log(p, "Deleted task: " + removed.title());
        requestSave();
    }

    /* ---------- dashboard numbers and activity ---------- */

    synchronized Stats stats(Profile p) {
        int goalsDone = (int) p.goals.stream().filter(Goal::done).count();
        int tasksDone = (int) p.tasks.stream().filter(Task::done).count();
        int skillPercent = (int) Math.round(p.skills.stream().mapToInt(s -> s.level().percent).average().orElse(0));
        int total = p.goals.size() + p.tasks.size();
        int overall = Stats.percent(goalsDone + tasksDone, total);
        return new Stats(p.skills.size(), goalsDone, p.goals.size(), tasksDone, p.tasks.size(), skillPercent, overall);
    }

    synchronized List<String> activity(Profile p) { return List.copyOf(p.log); }

    private void log(Profile p, String message) {
        p.log.add(0, LocalDateTime.now().format(STAMP) + "  -  " + message);
        while (p.log.size() > MAX_LOG) p.log.remove(p.log.size() - 1);
    }

    // Tabs and line breaks would break the save file format, so remove them
    private static String clean(String text) {
        return text == null ? "" : text.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim();
    }

    /* ---------- saving and loading ---------- */

    // Many quick changes become one write: if a save is already waiting, do nothing
    private void requestSave() {
        if (savePending.compareAndSet(false, true)) {
            saver.execute(() -> {
                savePending.set(false);
                writeAll();
            });
        }
    }

    private void writeAll() {
        List<String> lines;
        synchronized (this) {                       // take a consistent snapshot
            lines = buildLines();
        }
        synchronized (fileLock) {                   // write to a temp file, then replace the real file
            try {
                Files.createDirectories(FILE.getParent());
                Path temp = FILE.resolveSibling("skillsync.tmp");
                Files.write(temp, lines, StandardCharsets.UTF_8);
                Files.move(temp, FILE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                System.out.println("Could not save data: " + e.getMessage());
            }
        }
    }

    private List<String> buildLines() {
        List<String> lines = new ArrayList<>();
        for (Profile p : profiles.values()) {
            User u = p.user;
            lines.add(String.join("\t", "USER", u.name(), u.email(), u.course(),
                    String.valueOf(u.year()), u.salt(), u.hash()));
            p.skills.forEach(s -> lines.add(String.join("\t", "SKILL", u.email(),
                    s.name(), s.category(), s.level().name())));
            p.goals.forEach(g -> lines.add(String.join("\t", "GOAL", u.email(),
                    g.title(), String.valueOf(g.done()))));
            p.tasks.forEach(t -> lines.add(String.join("\t", "TASK", u.email(),
                    t.title(), t.deadline().toString(), String.valueOf(t.done()))));
            p.log.forEach(m -> lines.add(String.join("\t", "LOG", u.email(), m)));
        }
        return lines;
    }

    private void load() {
        if (!Files.exists(FILE)) return;
        try {
            for (String line : Files.readAllLines(FILE, StandardCharsets.UTF_8)) {
                try {
                    readLine(line.split("\t", -1));
                } catch (RuntimeException e) {
                    System.out.println("Skipped a damaged line in the data file.");
                }
            }
        } catch (IOException e) {
            System.out.println("Could not read data file: " + e.getMessage());
        }
    }

    private void readLine(String[] f) {
        switch (f[0]) {
            case "USER" -> {
                User u = new User(f[1], f[2], f[3], Integer.parseInt(f[4]), f[5], f[6]);
                profiles.put(u.email(), new Profile(u));
            }
            case "SKILL" -> {
                Profile p = profiles.get(f[1]);
                if (p != null) p.skills.add(new Skill(f[2], f[3], Level.valueOf(f[4])));
            }
            case "GOAL" -> {
                Profile p = profiles.get(f[1]);
                if (p != null) p.goals.add(new Goal(f[2], Boolean.parseBoolean(f[3])));
            }
            case "TASK" -> {
                Profile p = profiles.get(f[1]);
                if (p != null) p.tasks.add(new Task(f[2], LocalDate.parse(f[3]), Boolean.parseBoolean(f[4])));
            }
            case "LOG" -> {
                Profile p = profiles.get(f[1]);
                if (p != null) p.log.add(f[2]);
            }
            default -> { }
        }
    }
}

// Small helper for email validation
class Pattern_Holder {
    private final java.util.regex.Pattern pattern =
            java.util.regex.Pattern.compile("^[\\w.+-]+@[\\w-]+(\\.[\\w-]+)+$");

    boolean isValid(String email) { return pattern.matcher(email).matches(); }
}

/* =====================================================================
   UI THEME: all colours and fonts in one place
   ===================================================================== */
final class Theme {
    static final Color NAVY = new Color(0x0F172A);
    static final Color NAVY_LIGHT = new Color(0x1E293B);
    static final Color BLUE = new Color(0x2563EB);
    static final Color BLUE_DARK = new Color(0x1D4ED8);
    static final Color BG = new Color(0xF1F5F9);
    static final Color WHITE = Color.WHITE;
    static final Color TEXT = new Color(0x0F172A);
    static final Color MUTED = new Color(0x64748B);
    static final Color BORDER = new Color(0xE2E8F0);
    static final Color INPUT_BORDER = new Color(0xCBD5E1);
    static final Color GREEN = new Color(0x16A34A);
    static final Color AMBER = new Color(0xD97706);
    static final Color RED = new Color(0xDC2626);

    static final Font BRAND = new Font("Segoe UI", Font.BOLD, 28);
    static final Font TITLE = new Font("Segoe UI", Font.BOLD, 26);
    static final Font HEADING_BIG = new Font("Segoe UI", Font.BOLD, 22);
    static final Font HEADING = new Font("Segoe UI", Font.BOLD, 16);
    static final Font BODY = new Font("Segoe UI", Font.PLAIN, 14);
    static final Font BODY_BOLD = new Font("Segoe UI", Font.BOLD, 14);
    static final Font SMALL = new Font("Segoe UI", Font.PLAIN, 12);
    static final Font SMALL_BOLD = new Font("Segoe UI", Font.BOLD, 12);
    static final Font BIG = new Font("Segoe UI", Font.BOLD, 34);
    static final Font NAV = new Font("Segoe UI", Font.PLAIN, 15);
    static final Font BUTTON = new Font("Segoe UI", Font.BOLD, 13);

    static final DateTimeFormatter LONG_DATE = DateTimeFormatter.ofPattern("EEEE, dd MMMM yyyy", Locale.ENGLISH);
    static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH);

    // Sets the look and feel and one default font for every Swing component
    static void install() {
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) { }
        for (Object key : Collections.list(UIManager.getDefaults().keys())) {
            if (UIManager.get(key) instanceof FontUIResource) {
                UIManager.put(key, new FontUIResource(BODY));
            }
        }
    }

    static JLabel label(String text, Font font, Color color) {
        JLabel l = new JLabel(text);
        l.setFont(font);
        l.setForeground(color);
        return l;
    }

    static JTextField field(int width) {
        JTextField f = new JTextField();
        styleInput(f, width);
        return f;
    }

    static JPasswordField passwordField(int width) {
        JPasswordField f = new JPasswordField();
        styleInput(f, width);
        return f;
    }

    private static void styleInput(JTextField f, int width) {
        f.setFont(BODY);
        f.setBorder(new CompoundBorder(new LineBorder(INPUT_BORDER, 1, true), new EmptyBorder(0, 12, 0, 12)));
        f.setPreferredSize(new Dimension(width, 40));
    }

    static <T> JComboBox<T> combo(T[] items, int width) {
        JComboBox<T> box = new JComboBox<>(items);
        box.setFont(BODY);
        box.setBackground(WHITE);
        box.setPreferredSize(new Dimension(width, 40));
        return box;
    }

    // One row of a single-column GridBagLayout form
    static GridBagConstraints row(int y, int top) {
        GridBagConstraints g = new GridBagConstraints();
        g.gridx = 0;
        g.gridy = y;
        g.weightx = 1;
        g.fill = GridBagConstraints.HORIZONTAL;
        g.anchor = GridBagConstraints.WEST;
        g.insets = new Insets(top, 0, 0, 0);
        return g;
    }

    // One cell of a two-column form (x = 0 or 1, span = 1 or 2)
    static GridBagConstraints cell(int x, int y, int span, int top) {
        GridBagConstraints g = new GridBagConstraints();
        g.gridx = x;
        g.gridy = y;
        g.gridwidth = span;
        g.weightx = 1;
        g.fill = GridBagConstraints.HORIZONTAL;
        g.anchor = GridBagConstraints.WEST;
        g.insets = new Insets(top, x == 1 ? 8 : 0, 0, (x == 0 && span == 1) ? 8 : 0);
        return g;
    }

    static DefaultTableModel model(String... columns) {
        return new DefaultTableModel(columns, 0) {
            @Override
            public boolean isCellEditable(int row, int column) { return false; }
        };
    }

    static String html(String text) {
        String safe = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        return "<html><body style='width:460px'>" + safe + "</body></html>";
    }

    static void styleTable(JTable table) {
        table.setRowHeight(42);
        table.setShowGrid(false);
        table.setIntercellSpacing(new Dimension(0, 0));
        table.setFillsViewportHeight(true);
        table.setFont(BODY);
        table.setSelectionBackground(new Color(0xDBEAFE));
        table.setSelectionForeground(TEXT);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setDefaultRenderer(Object.class, new CellRenderer());

        JTableHeader header = table.getTableHeader();
        header.setReorderingAllowed(false);
        header.setPreferredSize(new Dimension(0, 40));
        header.setDefaultRenderer(new DefaultTableCellRenderer() {
            @Override
            public Component getTableCellRendererComponent(JTable t, Object value, boolean selected,
                                                           boolean focus, int row, int col) {
                JLabel l = (JLabel) super.getTableCellRendererComponent(t, value, false, false, row, col);
                l.setBackground(new Color(0xF8FAFC));
                l.setForeground(MUTED);
                l.setFont(SMALL_BOLD);
                l.setBorder(new CompoundBorder(new MatteBorder(0, 0, 1, 0, BORDER), new EmptyBorder(0, 12, 0, 12)));
                return l;
            }
        });
    }

    // Draws table cells with padding and colours the status words
    static class CellRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object value, boolean selected,
                                                       boolean focus, int row, int col) {
            JLabel l = (JLabel) super.getTableCellRendererComponent(t, value, selected, false, row, col);
            String text = String.valueOf(value);
            Color color = TEXT;
            Font font = BODY;
            if (text.equals("Completed")) { color = GREEN; font = BODY_BOLD; }
            else if (text.equals("Pending")) { color = AMBER; font = BODY_BOLD; }
            else if (text.equals("Overdue")) { color = RED; font = BODY_BOLD; }
            l.setForeground(color);
            l.setFont(font);
            l.setBorder(new EmptyBorder(0, 12, 0, 12));
            return l;
        }
    }
}

/* =====================================================================
   CUSTOM COMPONENTS (drawn with AWT Graphics2D)
   ===================================================================== */

// A white panel with rounded corners and a thin border
class RoundedPanel extends JPanel {
    private final Color fill;
    private final int radius;

    RoundedPanel(Color fill, int radius) {
        this.fill = fill;
        this.radius = radius;
        setOpaque(false);
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setColor(fill);
        g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, radius, radius);
        g2.setColor(Theme.BORDER);
        g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, radius, radius);
        g2.dispose();
        super.paintComponent(g);
    }
}

// A rounded button that changes colour when the mouse is over it
class AppButton extends JButton {
    private final Color base;
    private final Color hoverColor;
    private boolean hover;

    AppButton(String text, Color base, Color hoverColor, Color textColor) {
        super(text);
        this.base = base;
        this.hoverColor = hoverColor;
        setForeground(textColor);
        setFont(Theme.BUTTON);
        setBorder(new EmptyBorder(11, 20, 11, 20));
        setContentAreaFilled(false);
        setBorderPainted(false);
        setFocusPainted(false);
        setOpaque(false);
        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        addMouseListener(new MouseAdapter() {
            @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
            @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
        });
    }

    static AppButton primary(String text) { return new AppButton(text, Theme.BLUE, Theme.BLUE_DARK, Color.WHITE); }
    static AppButton light(String text) { return new AppButton(text, new Color(0xE2E8F0), new Color(0xCBD5E1), Theme.TEXT); }
    static AppButton danger(String text) { return new AppButton(text, Theme.RED, new Color(0xB91C1C), Color.WHITE); }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setColor(hover ? hoverColor : base);
        g2.fillRoundRect(0, 0, getWidth(), getHeight(), 12, 12);
        g2.dispose();
        super.paintComponent(g);
    }
}

// Sidebar menu button, highlighted when its page is open
class NavButton extends JButton {
    private boolean active;
    private boolean hover;

    NavButton(String text) {
        super(text);
        setFont(Theme.NAV);
        setForeground(new Color(0xCBD5E1));
        setHorizontalAlignment(SwingConstants.LEFT);
        setBorder(new EmptyBorder(0, 16, 0, 16));
        setContentAreaFilled(false);
        setBorderPainted(false);
        setFocusPainted(false);
        setOpaque(false);
        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        setAlignmentX(Component.LEFT_ALIGNMENT);
        setPreferredSize(new Dimension(208, 44));
        setMaximumSize(new Dimension(Integer.MAX_VALUE, 44));
        addMouseListener(new MouseAdapter() {
            @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
            @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
        });
    }

    void setActive(boolean active) {
        this.active = active;
        setForeground(active ? Color.WHITE : new Color(0xCBD5E1));
        repaint();
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        if (active) {
            g2.setColor(Theme.BLUE);
            g2.fillRoundRect(0, 0, getWidth(), getHeight(), 12, 12);
        } else if (hover) {
            g2.setColor(Theme.NAVY_LIGHT);
            g2.fillRoundRect(0, 0, getWidth(), getHeight(), 12, 12);
        }
        g2.dispose();
        super.paintComponent(g);
    }
}

// Rounded progress bar (0 to 100)
class ProgressBar extends JComponent {
    private final Color color;
    private int value;

    ProgressBar(Color color) {
        this.color = color;
        setPreferredSize(new Dimension(100, 12));
    }

    void setValue(int value) {
        this.value = Math.max(0, Math.min(100, value));
        repaint();
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int h = getHeight();
        g2.setColor(Theme.BORDER);
        g2.fillRoundRect(0, 0, getWidth(), h, h, h);
        if (value > 0) {
            g2.setColor(color);
            g2.fillRoundRect(0, 0, Math.max(h, getWidth() * value / 100), h, h, h);
        }
        g2.dispose();
    }
}

// Circle with the student's first letter
class Avatar extends JComponent {
    private final String letter;

    Avatar(String name) {
        letter = name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase();
        setPreferredSize(new Dimension(84, 84));
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setColor(Theme.BLUE);
        g2.fillOval(0, 0, getWidth() - 1, getHeight() - 1);
        g2.setColor(Color.WHITE);
        g2.setFont(Theme.BIG);
        FontMetrics fm = g2.getFontMetrics();
        int x = (getWidth() - fm.stringWidth(letter)) / 2;
        int y = (getHeight() - fm.getHeight()) / 2 + fm.getAscent();
        g2.drawString(letter, x, y);
        g2.dispose();
    }
}

// Dashboard card: small title on top, big number below
class StatCard extends RoundedPanel {
    private final JLabel value = new JLabel("0");

    StatCard(String title, Color accent) {
        super(Theme.WHITE, 16);
        setLayout(new BorderLayout(0, 6));
        setBorder(new EmptyBorder(20, 22, 20, 22));
        value.setFont(Theme.BIG);
        value.setForeground(accent);
        add(Theme.label(title, Theme.SMALL, Theme.MUTED), BorderLayout.NORTH);
        add(value, BorderLayout.CENTER);
    }

    void setValue(String text) { value.setText(text); }
}

// A name on the left, detail text on the right, progress bar underneath
class BarRow extends JPanel {
    private final JLabel info = Theme.label("", Theme.SMALL, Theme.MUTED);
    private final ProgressBar bar;

    BarRow(String name, Color color) {
        setOpaque(false);
        setLayout(new BorderLayout(0, 8));
        bar = new ProgressBar(color);
        JPanel top = new JPanel(new BorderLayout());
        top.setOpaque(false);
        top.add(Theme.label(name, Theme.BODY_BOLD, Theme.TEXT), BorderLayout.WEST);
        top.add(info, BorderLayout.EAST);
        add(top, BorderLayout.NORTH);
        add(bar, BorderLayout.CENTER);
    }

    void set(int percent, String detail) {
        bar.setValue(percent);
        info.setText(detail);
    }
}

/* =====================================================================
   WINDOWS: main frame, login, register
   ===================================================================== */
class AppFrame extends JFrame {
    private final DataStore store;

    AppFrame(DataStore store) {
        super("SkillSync - Student Skill & Career Development Platform");
        this.store = store;
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setMinimumSize(new Dimension(1100, 660));
        setSize(1200, 720);
        setLocationRelativeTo(null);
        showLogin();
    }

    void showLogin() { swap(new LoginPanel(store, this)); }
    void showRegister() { swap(new RegisterPanel(store, this)); }
    void showMain(Profile profile) { swap(new MainView(store, profile, this)); }

    private void swap(JPanel panel) {
        setContentPane(panel);
        validate();
        repaint();
    }
}

class LoginPanel extends JPanel {
    private final DataStore store;
    private final AppFrame app;
    private final JTextField emailField = Theme.field(340);
    private final JPasswordField passwordField = Theme.passwordField(340);
    private final JLabel errorLabel = Theme.label(" ", Theme.SMALL, Theme.RED);

    LoginPanel(DataStore store, AppFrame app) {
        this.store = store;
        this.app = app;
        setLayout(new GridBagLayout());
        setBackground(Theme.NAVY);

        RoundedPanel card = new RoundedPanel(Theme.WHITE, 22);
        card.setLayout(new GridBagLayout());
        card.setBorder(new EmptyBorder(36, 40, 36, 40));

        AppButton loginButton = AppButton.primary("Log In");
        AppButton registerButton = new AppButton("Create a new account",
                new Color(0xEFF6FF), new Color(0xDBEAFE), Theme.BLUE);
        loginButton.addActionListener(e -> doLogin());
        registerButton.addActionListener(e -> app.showRegister());
        passwordField.addActionListener(e -> doLogin());     // Enter key logs in
        emailField.addActionListener(e -> passwordField.requestFocusInWindow());

        card.add(Theme.label("SkillSync", Theme.BRAND, Theme.BLUE), Theme.row(0, 0));
        card.add(Theme.label("Sign in to continue your learning journey", Theme.BODY, Theme.MUTED), Theme.row(1, 4));
        card.add(Theme.label("Email", Theme.BODY_BOLD, Theme.TEXT), Theme.row(2, 26));
        card.add(emailField, Theme.row(3, 6));
        card.add(Theme.label("Password", Theme.BODY_BOLD, Theme.TEXT), Theme.row(4, 16));
        card.add(passwordField, Theme.row(5, 6));
        card.add(errorLabel, Theme.row(6, 10));
        card.add(loginButton, Theme.row(7, 6));
        card.add(registerButton, Theme.row(8, 10));
        add(card);
    }

    private void doLogin() {
        String email = emailField.getText().trim();
        String password = new String(passwordField.getPassword());
        if (email.isEmpty() || password.isEmpty()) {
            errorLabel.setText("Please enter your email and password.");
            return;
        }
        Optional<Profile> profile = store.login(email, password);
        if (profile.isPresent()) {
            app.showMain(profile.get());
        } else {
            errorLabel.setText("Incorrect email or password.");
        }
    }
}

class RegisterPanel extends JPanel {
    private final DataStore store;
    private final AppFrame app;
    private final JTextField nameField = Theme.field(200);
    private final JTextField emailField = Theme.field(200);
    private final JTextField courseField = Theme.field(200);
    private final JComboBox<Integer> yearBox = Theme.combo(new Integer[]{1, 2, 3, 4}, 200);
    private final JPasswordField passwordField = Theme.passwordField(200);
    private final JPasswordField confirmField = Theme.passwordField(200);
    private final JLabel errorLabel = Theme.label(" ", Theme.SMALL, Theme.RED);

    RegisterPanel(DataStore store, AppFrame app) {
        this.store = store;
        this.app = app;
        setLayout(new GridBagLayout());
        setBackground(Theme.NAVY);
        courseField.setText("B.Tech CSE");

        RoundedPanel card = new RoundedPanel(Theme.WHITE, 22);
        card.setLayout(new GridBagLayout());
        card.setBorder(new EmptyBorder(32, 40, 32, 40));

        AppButton registerButton = AppButton.primary("Create Account");
        AppButton backButton = AppButton.light("Back to login");
        registerButton.addActionListener(e -> doRegister());
        backButton.addActionListener(e -> app.showLogin());

        card.add(Theme.label("Create your account", Theme.HEADING_BIG, Theme.BLUE), Theme.cell(0, 0, 2, 0));
        card.add(Theme.label("Join SkillSync and start tracking your skills", Theme.BODY, Theme.MUTED), Theme.cell(0, 1, 2, 4));
        card.add(Theme.label("Full name", Theme.BODY_BOLD, Theme.TEXT), Theme.cell(0, 2, 2, 20));
        card.add(nameField, Theme.cell(0, 3, 2, 6));
        card.add(Theme.label("Email", Theme.BODY_BOLD, Theme.TEXT), Theme.cell(0, 4, 2, 14));
        card.add(emailField, Theme.cell(0, 5, 2, 6));
        card.add(Theme.label("Course", Theme.BODY_BOLD, Theme.TEXT), Theme.cell(0, 6, 1, 14));
        card.add(Theme.label("Year of study", Theme.BODY_BOLD, Theme.TEXT), Theme.cell(1, 6, 1, 14));
        card.add(courseField, Theme.cell(0, 7, 1, 6));
        card.add(yearBox, Theme.cell(1, 7, 1, 6));
        card.add(Theme.label("Password", Theme.BODY_BOLD, Theme.TEXT), Theme.cell(0, 8, 1, 14));
        card.add(Theme.label("Confirm password", Theme.BODY_BOLD, Theme.TEXT), Theme.cell(1, 8, 1, 14));
        card.add(passwordField, Theme.cell(0, 9, 1, 6));
        card.add(confirmField, Theme.cell(1, 9, 1, 6));
        card.add(errorLabel, Theme.cell(0, 10, 2, 10));
        card.add(registerButton, Theme.cell(0, 11, 2, 6));
        card.add(backButton, Theme.cell(0, 12, 2, 10));
        add(card);
    }

    private void doRegister() {
        int year = (Integer) yearBox.getSelectedItem();
        Optional<String> error = store.register(nameField.getText(), emailField.getText(),
                courseField.getText(), year,
                new String(passwordField.getPassword()), new String(confirmField.getPassword()));
        if (error.isPresent()) {
            errorLabel.setText(error.get());
            return;
        }
        JOptionPane.showMessageDialog(this, "Account created successfully. Please log in.",
                "SkillSync", JOptionPane.INFORMATION_MESSAGE);
        app.showLogin();
    }
}

/* =====================================================================
   MAIN VIEW: sidebar + pages
   ===================================================================== */
class MainView extends JPanel {
    private final CardLayout cards = new CardLayout();
    private final JPanel content = new JPanel(cards);
    private final Map<String, Page> pages = new LinkedHashMap<>();
    private final Map<String, NavButton> navButtons = new LinkedHashMap<>();

    MainView(DataStore store, Profile profile, AppFrame app) {
        setLayout(new BorderLayout());
        content.setBackground(Theme.BG);

        pages.put("Dashboard", new DashboardPage(store, profile));
        pages.put("Skills", new SkillsPage(store, profile));
        pages.put("Learning Goals", new GoalsPage(store, profile));
        pages.put("Daily Tasks", new TasksPage(store, profile));
        pages.put("Profile", new ProfilePage(store, profile));
        pages.forEach((name, page) -> content.add(page, name));

        add(buildSidebar(profile, app), BorderLayout.WEST);
        add(content, BorderLayout.CENTER);
        open("Dashboard");
    }

    // Refreshes the page (so it shows the latest data) and then shows it
    private void open(String name) {
        pages.get(name).refresh();
        cards.show(content, name);
        navButtons.forEach((n, button) -> button.setActive(n.equals(name)));
    }

    private JPanel buildSidebar(Profile profile, AppFrame app) {
        JPanel side = new JPanel();
        side.setLayout(new BoxLayout(side, BoxLayout.Y_AXIS));
        side.setBackground(Theme.NAVY);
        side.setBorder(new EmptyBorder(28, 16, 24, 16));
        side.setPreferredSize(new Dimension(240, 0));

        JLabel brand = new JLabel("<html>Skill<font color='#3B82F6'>Sync</font></html>");
        brand.setFont(Theme.BRAND);
        brand.setForeground(Color.WHITE);
        brand.setBorder(new EmptyBorder(0, 8, 0, 0));
        brand.setAlignmentX(Component.LEFT_ALIGNMENT);
        side.add(brand);
        side.add(Box.createVerticalStrut(32));

        for (String name : pages.keySet()) {
            NavButton button = new NavButton(name);
            button.addActionListener(e -> open(name));
            navButtons.put(name, button);
            side.add(button);
            side.add(Box.createVerticalStrut(6));
        }

        side.add(Box.createVerticalGlue());

        JLabel userName = Theme.label(profile.user.name(), Theme.BODY_BOLD, Color.WHITE);
        JLabel userMail = Theme.label(profile.user.email(), Theme.SMALL, new Color(0x94A3B8));
        userName.setAlignmentX(Component.LEFT_ALIGNMENT);
        userMail.setAlignmentX(Component.LEFT_ALIGNMENT);
        userName.setBorder(new EmptyBorder(0, 8, 0, 0));
        userMail.setBorder(new EmptyBorder(2, 8, 0, 0));
        side.add(userName);
        side.add(userMail);
        side.add(Box.createVerticalStrut(14));

        AppButton logout = new AppButton("Logout", Theme.NAVY_LIGHT, new Color(0x334155), Color.WHITE);
        logout.setAlignmentX(Component.LEFT_ALIGNMENT);
        logout.setMaximumSize(new Dimension(Integer.MAX_VALUE, 42));
        logout.addActionListener(e -> app.showLogin());
        side.add(logout);
        return side;
    }
}

/* =====================================================================
   PAGES: every page extends Page (inheritance)
   ===================================================================== */
abstract class Page extends JPanel {
    private final JLabel titleLabel = Theme.label("", Theme.TITLE, Theme.TEXT);
    private final JLabel subtitleLabel = Theme.label("", Theme.BODY, Theme.MUTED);
    protected final JPanel body = new JPanel(new BorderLayout(0, 16));

    Page(String title, String subtitle) {
        setLayout(new BorderLayout(0, 20));
        setBackground(Theme.BG);
        setBorder(new EmptyBorder(28, 32, 28, 32));

        JPanel head = new JPanel(new GridLayout(2, 1, 0, 4));
        head.setOpaque(false);
        head.add(titleLabel);
        head.add(subtitleLabel);
        body.setOpaque(false);
        add(head, BorderLayout.NORTH);
        add(body, BorderLayout.CENTER);
        setHeading(title, subtitle);
    }

    // Each page reloads its data from the DataStore in this method
    abstract void refresh();

    protected final void setHeading(String title, String subtitle) {
        titleLabel.setText(title);
        subtitleLabel.setText(subtitle);
    }

    protected void showError(String message) {
        JOptionPane.showMessageDialog(this, message, "SkillSync", JOptionPane.WARNING_MESSAGE);
    }

    protected boolean confirm(String message) {
        return JOptionPane.showConfirmDialog(this, message, "Please confirm",
                JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION;
    }

    // Small grey caption above an input
    protected static JPanel labeled(String text, JComponent input) {
        JPanel p = new JPanel(new BorderLayout(0, 6));
        p.setOpaque(false);
        p.add(Theme.label(text, Theme.SMALL_BOLD, Theme.MUTED), BorderLayout.NORTH);
        p.add(input, BorderLayout.CENTER);
        return p;
    }

    // White rounded bar holding the input fields; "grow" takes the spare width
    protected static RoundedPanel formCard(JComponent grow, JComponent... fixed) {
        RoundedPanel p = new RoundedPanel(Theme.WHITE, 16);
        p.setLayout(new GridBagLayout());
        p.setBorder(new EmptyBorder(18, 20, 18, 20));
        GridBagConstraints g = new GridBagConstraints();
        g.gridy = 0;
        g.fill = GridBagConstraints.HORIZONTAL;
        g.insets = new Insets(0, 0, 0, 12);
        g.weightx = 1;
        p.add(grow, g);
        g.weightx = 0;
        for (int i = 0; i < fixed.length; i++) {
            g.insets = new Insets(0, 0, 0, i == fixed.length - 1 ? 0 : 12);
            p.add(fixed[i], g);
        }
        return p;
    }

    protected static RoundedPanel tableCard(JTable table) {
        RoundedPanel p = new RoundedPanel(Theme.WHITE, 16);
        p.setLayout(new BorderLayout());
        p.setBorder(new EmptyBorder(8, 8, 8, 8));
        JScrollPane scroll = new JScrollPane(table);
        scroll.setBorder(null);
        scroll.getViewport().setBackground(Theme.WHITE);
        p.add(scroll, BorderLayout.CENTER);
        return p;
    }
}

/* ---------------- Dashboard ---------------- */
class DashboardPage extends Page {
    private final DataStore store;
    private final Profile profile;

    private final StatCard skillsCard = new StatCard("Total Skills", Theme.BLUE);
    private final StatCard goalsCard = new StatCard("Completed Goals", Theme.GREEN);
    private final StatCard pendingCard = new StatCard("Pending Tasks", Theme.AMBER);
    private final StatCard overallCard = new StatCard("Overall Progress", Theme.BLUE);

    private final BarRow goalRow = new BarRow("Learning goals", Theme.BLUE);
    private final BarRow taskRow = new BarRow("Daily tasks", Theme.GREEN);
    private final BarRow skillRow = new BarRow("Skill strength", Theme.AMBER);
    private final BarRow overallRow = new BarRow("Overall progress", Theme.NAVY);

    private final JPanel activityList = new JPanel(new GridLayout(0, 1));

    DashboardPage(DataStore store, Profile profile) {
        super("Dashboard", "");
        this.store = store;
        this.profile = profile;

        JPanel cards = new JPanel(new GridLayout(1, 4, 16, 0));
        cards.setOpaque(false);
        cards.add(skillsCard);
        cards.add(goalsCard);
        cards.add(pendingCard);
        cards.add(overallCard);

        JPanel lower = new JPanel(new GridLayout(1, 2, 16, 0));
        lower.setOpaque(false);
        lower.add(buildProgressPanel());
        lower.add(buildActivityPanel());

        body.add(cards, BorderLayout.NORTH);
        body.add(lower, BorderLayout.CENTER);
    }

    private RoundedPanel buildProgressPanel() {
        RoundedPanel panel = new RoundedPanel(Theme.WHITE, 16);
        panel.setLayout(new BorderLayout(0, 20));
        panel.setBorder(new EmptyBorder(22, 24, 22, 24));
        panel.add(Theme.label("Learning Progress", Theme.HEADING, Theme.TEXT), BorderLayout.NORTH);

        JPanel rows = new JPanel(new GridLayout(0, 1, 0, 20));
        rows.setOpaque(false);
        rows.add(goalRow);
        rows.add(taskRow);
        rows.add(skillRow);
        rows.add(overallRow);
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setOpaque(false);
        wrap.add(rows, BorderLayout.NORTH);
        panel.add(wrap, BorderLayout.CENTER);
        return panel;
    }

    private RoundedPanel buildActivityPanel() {
        RoundedPanel panel = new RoundedPanel(Theme.WHITE, 16);
        panel.setLayout(new BorderLayout(0, 14));
        panel.setBorder(new EmptyBorder(22, 24, 22, 24));
        panel.add(Theme.label("Recent Activities", Theme.HEADING, Theme.TEXT), BorderLayout.NORTH);

        activityList.setOpaque(false);
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setOpaque(false);
        wrap.add(activityList, BorderLayout.NORTH);
        JScrollPane scroll = new JScrollPane(wrap);
        scroll.setBorder(null);
        scroll.setOpaque(false);
        scroll.getViewport().setOpaque(false);
        panel.add(scroll, BorderLayout.CENTER);
        return panel;
    }

    @Override
    void refresh() {
        Stats st = store.stats(profile);
        String firstName = profile.user.name().split(" ")[0];
        setHeading("Welcome back, " + firstName, LocalDate.now().format(Theme.LONG_DATE));

        skillsCard.setValue(String.valueOf(st.skills()));
        goalsCard.setValue(String.valueOf(st.goalsDone()));
        pendingCard.setValue(String.valueOf(st.tasksPending()));
        overallCard.setValue(st.overall() + "%");

        goalRow.set(st.goalsPercent(), st.goalsDone() + " of " + st.goalsTotal() + " completed");
        taskRow.set(st.tasksPercent(), st.tasksDone() + " of " + st.tasksTotal() + " completed");
        skillRow.set(st.skillPercent(), st.skills() + " skills");
        overallRow.set(st.overall(), st.overall() + "%");

        activityList.removeAll();
        List<String> activity = store.activity(profile);
        if (activity.isEmpty()) {
            activityList.add(Theme.label("No activity yet. Add a skill or task to get started.", Theme.BODY, Theme.MUTED));
        }
        for (int i = 0; i < Math.min(activity.size(), 8); i++) {
            JLabel item = Theme.label(activity.get(i), Theme.BODY, Theme.TEXT);
            item.setBorder(new CompoundBorder(new MatteBorder(0, 0, 1, 0, Theme.BORDER), new EmptyBorder(9, 0, 9, 0)));
            activityList.add(item);
        }
        activityList.revalidate();
        activityList.repaint();
    }
}

/* ---------------- Skills ---------------- */
class SkillsPage extends Page {
    private final DataStore store;
    private final Profile profile;
    private final JTextField nameField = Theme.field(200);
    private final JComboBox<String> categoryBox = Theme.combo(DataStore.CATEGORIES, 190);
    private final JComboBox<Level> levelBox = Theme.combo(Level.values(), 140);
    private final DefaultTableModel model = Theme.model("Skill", "Category", "Level");
    private final JTable table = new JTable(model);

    SkillsPage(DataStore store, Profile profile) {
        super("My Skills", "");
        this.store = store;
        this.profile = profile;
        Theme.styleTable(table);

        AppButton addButton = AppButton.primary("Add");
        AppButton updateButton = AppButton.light("Update");
        AppButton deleteButton = AppButton.danger("Delete");
        addButton.addActionListener(e -> addSkill());
        updateButton.addActionListener(e -> updateSkill());
        deleteButton.addActionListener(e -> deleteSkill());

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        buttons.setOpaque(false);
        buttons.add(addButton);
        buttons.add(updateButton);
        buttons.add(deleteButton);

        body.add(formCard(labeled("Skill name", nameField), labeled("Category", categoryBox),
                labeled("Level", levelBox), labeled("\u00A0", buttons)), BorderLayout.NORTH);
        body.add(tableCard(table), BorderLayout.CENTER);

        // Clicking a row copies it into the form so it can be updated
        table.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) fillForm();
        });
    }

    private Skill readForm() {
        return new Skill(nameField.getText(), (String) categoryBox.getSelectedItem(), (Level) levelBox.getSelectedItem());
    }

    private void fillForm() {
        int row = table.getSelectedRow();
        if (row < 0) return;
        Skill s = store.skills(profile).get(row);
        nameField.setText(s.name());
        categoryBox.setSelectedItem(s.category());
        levelBox.setSelectedItem(s.level());
    }

    private void addSkill() {
        store.addSkill(profile, readForm()).ifPresentOrElse(this::showError, () -> {
            nameField.setText("");
            refresh();
        });
    }

    private void updateSkill() {
        int row = table.getSelectedRow();
        if (row < 0) {
            showError("Select a skill from the table first.");
            return;
        }
        store.updateSkill(profile, row, readForm()).ifPresentOrElse(this::showError, this::refresh);
    }

    private void deleteSkill() {
        int row = table.getSelectedRow();
        if (row < 0) {
            showError("Select a skill from the table first.");
            return;
        }
        if (confirm("Delete this skill?")) {
            store.deleteSkill(profile, row);
            nameField.setText("");
            refresh();
        }
    }

    @Override
    void refresh() {
        List<Skill> skills = store.skills(profile);
        setHeading("My Skills", skills.size() + " skills added. Click a row to edit it.");
        model.setRowCount(0);
        for (Skill s : skills) {
            model.addRow(new Object[]{s.name(), s.category(), s.level().label});
        }
    }
}

/* ---------------- Learning goals ---------------- */
class GoalsPage extends Page {
    private final DataStore store;
    private final Profile profile;
    private final JTextField titleField = Theme.field(300);
    private final DefaultTableModel model = Theme.model("Learning goal", "Status");
    private final JTable table = new JTable(model);

    GoalsPage(DataStore store, Profile profile) {
        super("Learning Goals", "");
        this.store = store;
        this.profile = profile;
        Theme.styleTable(table);

        AppButton addButton = AppButton.primary("Add goal");
        AppButton toggleButton = AppButton.light("Done / Undo");
        AppButton deleteButton = AppButton.danger("Delete");
        addButton.addActionListener(e -> addGoal());
        toggleButton.addActionListener(e -> toggleGoal());
        deleteButton.addActionListener(e -> deleteGoal());
        titleField.addActionListener(e -> addGoal());

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        buttons.setOpaque(false);
        buttons.add(addButton);
        buttons.add(toggleButton);
        buttons.add(deleteButton);

        body.add(formCard(labeled("New goal (for example: Learn Java)", titleField),
                labeled("\u00A0", buttons)), BorderLayout.NORTH);
        body.add(tableCard(table), BorderLayout.CENTER);
    }

    private void addGoal() {
        store.addGoal(profile, titleField.getText()).ifPresentOrElse(this::showError, () -> {
            titleField.setText("");
            refresh();
        });
    }

    private void toggleGoal() {
        int row = table.getSelectedRow();
        if (row < 0) {
            showError("Select a goal from the table first.");
            return;
        }
        store.toggleGoal(profile, row);
        refresh();
    }

    private void deleteGoal() {
        int row = table.getSelectedRow();
        if (row < 0) {
            showError("Select a goal from the table first.");
            return;
        }
        if (confirm("Delete this goal?")) {
            store.deleteGoal(profile, row);
            refresh();
        }
    }

    @Override
    void refresh() {
        List<Goal> goals = store.goals(profile);
        long done = goals.stream().filter(Goal::done).count();
        setHeading("Learning Goals", done + " of " + goals.size() + " goals completed.");
        model.setRowCount(0);
        for (Goal g : goals) {
            model.addRow(new Object[]{g.title(), g.done() ? "Completed" : "Pending"});
        }
    }
}

/* ---------------- Daily tasks ---------------- */
class TasksPage extends Page {
    private final DataStore store;
    private final Profile profile;
    private final JTextField titleField = Theme.field(260);
    private final JTextField deadlineField = Theme.field(130);
    private final DefaultTableModel model = Theme.model("Task", "Deadline", "Status");
    private final JTable table = new JTable(model);

    TasksPage(DataStore store, Profile profile) {
        super("Daily Tasks", "");
        this.store = store;
        this.profile = profile;
        Theme.styleTable(table);
        deadlineField.setText(LocalDate.now().toString());

        AppButton addButton = AppButton.primary("Add task");
        AppButton toggleButton = AppButton.light("Done / Undo");
        AppButton deleteButton = AppButton.danger("Delete");
        addButton.addActionListener(e -> addTask());
        toggleButton.addActionListener(e -> toggleTask());
        deleteButton.addActionListener(e -> deleteTask());

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        buttons.setOpaque(false);
        buttons.add(addButton);
        buttons.add(toggleButton);
        buttons.add(deleteButton);

        body.add(formCard(labeled("Task", titleField),
                labeled("Deadline (yyyy-MM-dd)", deadlineField),
                labeled("\u00A0", buttons)), BorderLayout.NORTH);
        body.add(tableCard(table), BorderLayout.CENTER);
    }

    private void addTask() {
        LocalDate deadline;
        try {
            deadline = LocalDate.parse(deadlineField.getText().trim());
        } catch (DateTimeParseException e) {
            showError("Enter the deadline as yyyy-MM-dd, for example 2026-12-31.");
            return;
        }
        store.addTask(profile, titleField.getText(), deadline).ifPresentOrElse(this::showError, () -> {
            titleField.setText("");
            refresh();
        });
    }

    private void toggleTask() {
        int row = table.getSelectedRow();
        if (row < 0) {
            showError("Select a task from the table first.");
            return;
        }
        store.toggleTask(profile, row);
        refresh();
    }

    private void deleteTask() {
        int row = table.getSelectedRow();
        if (row < 0) {
            showError("Select a task from the table first.");
            return;
        }
        if (confirm("Delete this task?")) {
            store.deleteTask(profile, row);
            refresh();
        }
    }

    @Override
    void refresh() {
        List<Task> tasks = store.tasks(profile);
        long done = tasks.stream().filter(Task::done).count();
        setHeading("Daily Tasks", (tasks.size() - done) + " pending, " + done + " completed. Earliest deadline first.");
        model.setRowCount(0);
        LocalDate today = LocalDate.now();
        for (Task t : tasks) {
            String status = t.done() ? "Completed" : t.deadline().isBefore(today) ? "Overdue" : "Pending";
            model.addRow(new Object[]{t.title(), t.deadline().format(Theme.SHORT_DATE), status});
        }
    }
}

/* ---------------- Profile ---------------- */
class ProfilePage extends Page {
    private final DataStore store;
    private final Profile profile;
    private final JLabel emailValue = Theme.label("", Theme.BODY, Theme.TEXT);
    private final JLabel courseValue = Theme.label("", Theme.BODY, Theme.TEXT);
    private final JLabel yearValue = Theme.label("", Theme.BODY, Theme.TEXT);
    private final JLabel skillsValue = Theme.label("", Theme.BODY, Theme.TEXT);
    private final JLabel goalsValue = Theme.label("", Theme.BODY, Theme.TEXT);
    private final JLabel tasksValue = Theme.label("", Theme.BODY, Theme.TEXT);

    ProfilePage(DataStore store, Profile profile) {
        super("My Profile", "Your account details and learning summary.");
        this.store = store;
        this.profile = profile;

        RoundedPanel card = new RoundedPanel(Theme.WHITE, 16);
        card.setLayout(new BorderLayout(0, 20));
        card.setBorder(new EmptyBorder(28, 32, 28, 32));

        JPanel who = new JPanel(new GridLayout(2, 1, 0, 4));
        who.setOpaque(false);
        who.add(Theme.label(profile.user.name(), Theme.HEADING_BIG, Theme.TEXT));
        who.add(Theme.label(profile.user.email(), Theme.BODY, Theme.MUTED));

        JPanel head = new JPanel(new FlowLayout(FlowLayout.LEFT, 20, 0));
        head.setOpaque(false);
        head.add(new Avatar(profile.user.name()));
        head.add(who);

        JPanel details = new JPanel(new GridBagLayout());
        details.setOpaque(false);
        details.setBorder(new CompoundBorder(new MatteBorder(1, 0, 0, 0, Theme.BORDER), new EmptyBorder(14, 0, 0, 0)));
        addDetail(details, 0, "Email", emailValue);
        addDetail(details, 1, "Course", courseValue);
        addDetail(details, 2, "Year of study", yearValue);
        addDetail(details, 3, "Skills", skillsValue);
        addDetail(details, 4, "Learning goals", goalsValue);
        addDetail(details, 5, "Daily tasks", tasksValue);

        card.add(head, BorderLayout.NORTH);
        card.add(details, BorderLayout.CENTER);
        body.add(card, BorderLayout.NORTH);
    }

    private void addDetail(JPanel panel, int row, String name, JLabel value) {
        GridBagConstraints g = new GridBagConstraints();
        g.gridy = row;
        g.anchor = GridBagConstraints.NORTHWEST;
        g.insets = new Insets(8, 0, 8, 32);

        JLabel caption = Theme.label(name, Theme.BODY_BOLD, Theme.MUTED);
        caption.setPreferredSize(new Dimension(150, 22));
        g.gridx = 0;
        panel.add(caption, g);

        g.gridx = 1;
        g.weightx = 1;
        g.fill = GridBagConstraints.HORIZONTAL;
        panel.add(value, g);
    }

    @Override
    void refresh() {
        User u = profile.user;
        emailValue.setText(u.email());
        courseValue.setText(u.course());
        yearValue.setText("Year " + u.year());

        List<Skill> skills = store.skills(profile);
        String skillText = skills.isEmpty() ? "No skills added yet"
                : skills.stream().map(s -> s.name() + " (" + s.level().label + ")")
                        .collect(Collectors.joining(", "));
        skillsValue.setText(Theme.html(skillText));

        List<Goal> goals = store.goals(profile);
        String goalText = goals.isEmpty() ? "No goals added yet"
                : goals.stream().map(g -> g.title() + (g.done() ? " (done)" : ""))
                        .collect(Collectors.joining(", "));
        goalsValue.setText(Theme.html(goalText));

        Stats st = store.stats(profile);
        tasksValue.setText(st.tasksDone() + " completed, " + st.tasksPending() + " pending");
    }
}