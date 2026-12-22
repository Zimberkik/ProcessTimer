import java.awt.*;
import java.awt.event.*;
import java.awt.font.FontRenderContext;
import java.awt.font.TextAttribute;
import java.awt.font.TextLayout;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.text.AttributedString;
import java.util.*;
import java.util.List;
import javax.sound.sampled.*;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.plaf.basic.BasicScrollBarUI;

import static java.lang.foreign.ValueLayout.*;

/**
 * Process Timer 2.1 — три независимых таймера в одном окне.
 *
 * Главное отличие от 1.x: НИ ОДНОГО дочернего процесса.
 * Список окон берётся через Win32 EnumWindows (проект Panama / FFM, Java 22+),
 * закрытие — PostMessage(WM_CLOSE) + ProcessHandle.destroyForcibly().
 * Никаких powershell / taskkill → нет мигающих консолей вообще.
 */
public class ProcessTimer {

    // ------------------------------------------------------------------ пути / конфиг
    private static final String CONFIG_DIR = System.getenv("APPDATA") + "\\ProcessTimer";
    private static final String CONFIG_FILE = CONFIG_DIR + "\\config.properties";
    private static final String SOUND_WAV = CONFIG_DIR + "\\sound.wav";

    // ------------------------------------------------------------------ фильтры
    private static final Set<String> PROC_BLACKLIST = Set.of(
            "cmd", "swusb", "textinputhost", "conhost", "applicationframehost",
            "searchapp", "searchhost", "startmenuexperiencehost", "shellexperiencehost",
            "gameinputredistservice", "sx3helper", "rtwlan", "rtl818x",
            "explorer", "taskmgr", "powershell", "pwsh", "wmiprvse", "dwm", "rundll32",
            "processtimer", "notepad", "systemsettings", "lockapp"
    );
    private static final Set<String> TITLE_BLACKLIST = Set.of(
            "process timer", "clockoverlay", "clock overlay"
    );

    // ------------------------------------------------------------------ палитра
    private static final Color BG      = new Color(0x0B0C10);
    private static final Color CARD    = new Color(0x14161C);
    private static final Color CARD_HI = new Color(0x1A1D25);
    private static final Color FIELD   = new Color(0x101219);
    private static final Color BORDER  = new Color(0x252830);
    private static final Color TEXT    = new Color(0xF2F4F8);
    private static final Color MUTED   = new Color(0x7C8494);
    private static final Color DIM     = new Color(0x474D59);
    private static final Color GREEN   = new Color(0x2FE0A1);
    private static final Color PURPLE  = new Color(0xA06BFF);
    private static final Color AMBER   = new Color(0xFFB86B);
    private static final Color RED     = new Color(0xFF5C68);
    private static final Color ICON    = new Color(0xFF9A3C);   // оранжевый — цвет иконки (exe + трей), в UI акцент остаётся зелёным
    private static final Color[] ACCENT = {GREEN, PURPLE, AMBER};

    private static final String FF = "Segoe UI";

    // ------------------------------------------------------------------ состояние
    private JFrame frame;
    private JPanel root;
    private JPanel headerBar;
    private JLabel statusLabel;
    private JLabel hintLabel;
    private JTextField searchField; // не используется
    private JList<Proc> list;
    private DefaultListModel<Proc> listModel = new DefaultListModel<>();
    private JScrollPane listScroll;
    private JLabel targetHint;
    private int hoverIndex = -1;

    private final List<Proc> allProcs = new ArrayList<>();
    @SuppressWarnings("unchecked")
    private final Set<Long>[] sel = (Set<Long>[]) new Set<?>[]{new HashSet<Long>(), new HashSet<Long>(), new HashSet<Long>()};
    private int active = 0;

    private final TState[] t = new TState[]{new TState(), new TState(), new TState()};
    private final TimerCard[] cards = new TimerCard[3];

    private javax.swing.Timer ticker;
    private javax.swing.Timer scanner;
    private volatile boolean scanning = false;
    private int aliveTick = 0;      // счётчик тиков: раз в секунду проверяем, живы ли цели

    private JWindow hud;
    private JPanel hudBox;
    private int hudX = 100, hudY = 100;
    private boolean hudOn = false;
    private Point hudDrag = null;

    private Pill hudBtn;                       // кнопка HUD в шапке — синхронизируется с галочкой в трее
    private CheckboxMenuItem hudTrayItem;      // галочка «HUD» в меню трея

    private TrayIcon tray;
    private boolean soundOn = true;
    private Clip clip;
    private javax.swing.Timer toastClear;

    // =================================================================== модели
    static final class Proc {
        final long pid;
        final String display;
        final String title;
        Proc(long pid, String display, String title) {
            this.pid = pid; this.display = display; this.title = title;
        }
    }

    static final class TState {
        int seconds = 900;
        boolean running = false;
        boolean closedFlash = false;
        long endMs = 0;
        long totalMs = 0;
        final List<Long> pids = new ArrayList<>();
        final List<String> names = new ArrayList<>();
    }

    // =================================================================== Win32 (FFM)
    static final class W {
        final long hwnd;
        final int pid;
        final String title;
        W(long hwnd, int pid, String title) { this.hwnd = hwnd; this.pid = pid; this.title = title; }
    }

    /** Тонкая обёртка над user32 через java.lang.foreign — без JNA и без процессов. */
    static final class Win32 {
        private static final Arena ARENA = Arena.ofShared();
        private static final Linker LINK = Linker.nativeLinker();
        private static final SymbolLookup USER32 = SymbolLookup.libraryLookup("user32", ARENA);

        private static final MethodHandle MH_ENUM, MH_VISIBLE, MH_TEXTLEN, MH_TEXT,
                MH_PIDOF, MH_EXSTYLE, MH_POST;
        private static final MemorySegment STUB;
        private static final MemorySegment TBUF = ARENA.allocate(4096); // 2048 WCHAR
        private static final MemorySegment PBUF = ARENA.allocate(8);

        private static final List<W> OUT = new ArrayList<>();
        private static int MODE = 0;     // 0 = сбор списка, 1 = рассылка WM_CLOSE
        private static long CLOSE_PID = -1;

        static {
            MethodHandle e, v, tl, tx, po, ex, ps;
            try {
                e  = LINK.downcallHandle(USER32.find("EnumWindows").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
                v  = LINK.downcallHandle(USER32.find("IsWindowVisible").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS));
                tl = LINK.downcallHandle(USER32.find("GetWindowTextLengthW").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS));
                tx = LINK.downcallHandle(USER32.find("GetWindowTextW").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
                po = LINK.downcallHandle(USER32.find("GetWindowThreadProcessId").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
                ex = LINK.downcallHandle(USER32.find("GetWindowLongW").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
                ps = LINK.downcallHandle(USER32.find("PostMessageW").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));
                MethodHandle cb = MethodHandles.lookup().findStatic(Win32.class, "callback",
                        MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class));
                STUB = LINK.upcallStub(cb, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS), ARENA);
            } catch (Throwable ex2) {
                throw new ExceptionInInitializerError(ex2);
            }
            MH_ENUM = e; MH_VISIBLE = v; MH_TEXTLEN = tl; MH_TEXT = tx;
            MH_PIDOF = po; MH_EXSTYLE = ex; MH_POST = ps;
        }

        static int callback(MemorySegment hwnd, MemorySegment lparam) {
            try {
                int pid = pidOf(hwnd);
                if (pid > 0 && isVisible(hwnd)) {
                    if (MODE == 0) {
                        String title = text(hwnd);
                        if (!title.isEmpty()) {
                            int ex = (int) MH_EXSTYLE.invokeExact(hwnd, -20); // GWL_EXSTYLE
                            if ((ex & 0x00000080) == 0) {                     // не WS_EX_TOOLWINDOW
                                OUT.add(new W(hwnd.address(), pid, title));
                            }
                        }
                    } else if (pid == CLOSE_PID) {
                        int ignored = (int) MH_POST.invokeExact(hwnd, 0x0010, MemorySegment.NULL, MemorySegment.NULL); // WM_CLOSE
                    }
                }
            } catch (Throwable ignored) {}
            return 1; // продолжаем перечисление
        }

        private static boolean isVisible(MemorySegment h) {
            try { return ((int) MH_VISIBLE.invokeExact(h)) != 0; } catch (Throwable e) { return false; }
        }

        private static int pidOf(MemorySegment h) {
            try {
                int ignored = (int) MH_PIDOF.invokeExact(h, PBUF);
                return PBUF.get(JAVA_INT, 0);
            } catch (Throwable e) { return -1; }
        }

        private static String text(MemorySegment h) {
            try {
                int len = (int) MH_TEXTLEN.invokeExact(h);
                if (len <= 0) return "";
                if (len > 1023) len = 1023;
                int got = (int) MH_TEXT.invokeExact(h, TBUF, len + 1);
                if (got <= 0) return "";
                StringBuilder sb = new StringBuilder(got);
                for (int i = 0; i < got; i++) {
                    char c = (char) TBUF.get(JAVA_SHORT, (long) i * 2L);
                    sb.append(c);
                }
                return sb.toString().trim();
            } catch (Throwable e) { return ""; }
        }

        /** Список видимых окон с заголовком. */
        static synchronized List<W> windows() {
            OUT.clear();
            MODE = 0;
            try {
                int ignored = (int) MH_ENUM.invokeExact(STUB, MemorySegment.NULL);
            } catch (Throwable ignored) {}
            List<W> copy = new ArrayList<>(OUT);
            OUT.clear();
            return copy;
        }

        /** Мягкое закрытие: WM_CLOSE всем окнам процесса (как Alt+F4, а не taskkill /F). */
        static synchronized void closeWindows(long pid) {
            CLOSE_PID = pid;
            MODE = 1;
            try {
                int ignored = (int) MH_ENUM.invokeExact(STUB, MemorySegment.NULL);
            } catch (Throwable ignored) {}
            CLOSE_PID = -1;
            MODE = 0;
        }
    }

    // =================================================================== main
    public static void main(String[] args) {
        boolean hidden = false;
        for (String a : args) if ("--startup".equalsIgnoreCase(a)) hidden = true;
        if ("1".equals(System.getenv("PROCESSTIMER_STARTUP"))) hidden = true;

        System.setProperty("awt.useSystemAAFontSettings", "on");
        System.setProperty("swing.aatext", "true");
        System.setProperty("sun.java2d.uiScale.enabled", "true");

        final boolean h = hidden;
        SwingUtilities.invokeLater(() -> new ProcessTimer().start(h));
    }

    private void start(boolean hidden) {
        if (!singleInstance()) return;
        loadConfig();
        buildUI();
        buildHud();
        updateHud();
        setupTray();

        scanner = new javax.swing.Timer(5000, e -> scan());
        scanner.setInitialDelay(300);
        scanner.start();

        ticker = new javax.swing.Timer(200, e -> tick());
        ticker.start();

        if (!hidden || !SystemTray.isSupported()) {
            frame.setVisible(true);
            frame.toFront();
        }
    }

    // =================================================================== UI: каркас
    private void buildUI() {
        frame = new JFrame("Process Timer");
        frame.setUndecorated(true);
        frame.setBackground(new Color(0, 0, 0, 0));
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.setSize(1040, 720);
        frame.setIconImage(appIcon(64));
        frame.setLocationRelativeTo(null);

        root = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(BG);
                g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 22, 22);
                g2.setColor(new Color(0x2A2E38));
                g2.setStroke(new BasicStroke(1f));
                g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 22, 22);
                g2.dispose();
            }
        };
        root.setOpaque(false);
        root.setBorder(new EmptyBorder(16, 16, 14, 16));

        root.add(buildHeader(), BorderLayout.NORTH);

        JPanel body = new JPanel(new BorderLayout(0, 12));
        body.setOpaque(false);
        body.setBorder(new EmptyBorder(12, 0, 0, 0));

        JPanel row = new JPanel(new GridLayout(1, 3, 14, 0));
        row.setOpaque(false);
        row.setPreferredSize(new Dimension(0, 252));
        for (int i = 0; i < 3; i++) {
            cards[i] = new TimerCard(i);
            row.add(cards[i]);
        }
        body.add(row, BorderLayout.NORTH);
        body.add(buildProcessCard(), BorderLayout.CENTER);

        root.add(body, BorderLayout.CENTER);

        JPanel foot = new JPanel(new BorderLayout(8, 0));
        foot.setOpaque(false);
        foot.setBorder(new EmptyBorder(10, 2, 0, 2));

        statusLabel = new JLabel("Готов");
        statusLabel.setFont(new Font(FF, Font.PLAIN, 12));
        statusLabel.setForeground(DIM);
        foot.add(statusLabel, BorderLayout.WEST);

        hintLabel = new JLabel("общий список  ·  процесс живёт только в одном таймере  ·  время: 30 / 30:15 / 1:30:00 / 1ч 20м");
        hintLabel.setFont(new Font(FF, Font.PLAIN, 12));
        hintLabel.setForeground(new Color(0x3A3F4A));
        hintLabel.setHorizontalAlignment(SwingConstants.RIGHT);
        foot.add(hintLabel, BorderLayout.EAST);

        root.add(foot, BorderLayout.SOUTH);

        frame.setContentPane(root);
        frame.getRootPane().putClientProperty("Window.shadow", Boolean.TRUE);

        // перетаскивание окна за шапку
        MouseAdapter drag = new MouseAdapter() {
            Point press;
            @Override public void mousePressed(MouseEvent e) {
                press = e.getLocationOnScreen();
            }
            @Override public void mouseDragged(MouseEvent e) {
                if (press == null) return;
                Point now = e.getLocationOnScreen();
                frame.setLocation(frame.getX() + now.x - press.x, frame.getY() + now.y - press.y);
                press = now;
            }
        };
        headerBar.addMouseListener(drag);
        headerBar.addMouseMotionListener(drag);
    }

    private JPanel buildHeader() {
        headerBar = new JPanel(new BorderLayout(12, 0));
        headerBar.setOpaque(false);
        headerBar.setPreferredSize(new Dimension(0, 46));

        JPanel left = new JPanel(new BorderLayout(10, 0));
        left.setOpaque(false);
        JComponent mark = new JComponent() {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(new Color(GREEN.getRed(), GREEN.getGreen(), GREEN.getBlue(), 38));
                g2.fillOval(0, 0, 26, 26);
                g2.setColor(GREEN);
                g2.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g2.drawOval(7, 7, 12, 12);
                g2.drawLine(13, 3, 13, 9);
                g2.dispose();
            }
            @Override public Dimension getPreferredSize() { return new Dimension(26, 26); }
        };
        JPanel markWrap = new JPanel(new GridBagLayout());
        markWrap.setOpaque(false);
        markWrap.add(mark);
        left.add(markWrap, BorderLayout.WEST);

        TrackLabel big = new TrackLabel("PROCESS TIMER", 15f, Font.BOLD, TEXT, 0.16f);
        JPanel titleWrap = new JPanel(new GridBagLayout());
        titleWrap.setOpaque(false);
        GridBagConstraints tgc = new GridBagConstraints();
        tgc.anchor = GridBagConstraints.WEST;
        tgc.weightx = 1;
        titleWrap.add(big, tgc);
        left.add(titleWrap, BorderLayout.CENTER);

        headerBar.add(left, BorderLayout.WEST);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 6));
        right.setOpaque(false);

        hudBtn = new Pill("HUD", hudOn ? GREEN : MUTED, CARD, 10);
        hudBtn.setFont(new Font(FF, Font.BOLD, 11));
        hudBtn.setPreferredSize(new Dimension(56, 30));
        hudBtn.setToolTipText("Мини-плашка поверх всех окон с обратным отсчётом");
        hudBtn.addActionListener(e -> setHud(!hudOn));
        right.add(hudBtn);

        Pill min = new Pill("–", MUTED, CARD, 10);
        min.setFont(new Font(FF, Font.BOLD, 15));
        min.setPreferredSize(new Dimension(34, 30));
        min.addActionListener(e -> frame.setState(Frame.ICONIFIED));
        right.add(min);

        Pill close = new Pill("✕", MUTED, CARD, 10);
        close.setFont(new Font(FF, Font.BOLD, 12));
        close.setPreferredSize(new Dimension(34, 30));
        close.setHoverColor(RED);
        close.addActionListener(e -> hideToTray());
        right.add(close);

        headerBar.add(right, BorderLayout.EAST);
        return headerBar;
    }

    private JPanel buildProcessCard() {
        RPanel card = new RPanel(CARD, BORDER, 16);
        card.setLayout(new BorderLayout(0, 10));
        card.setBorder(new EmptyBorder(14, 16, 14, 16));

        JPanel top = new JPanel(new BorderLayout(10, 0));
        top.setOpaque(false);

        JPanel leftTop = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        leftTop.setOpaque(false);
        leftTop.add(new TrackLabel("ПРОЦЕССЫ С ОКНОМ", 10.5f, Font.BOLD, MUTED, 0.18f));
        targetHint = new JLabel();
        targetHint.setFont(new Font(FF, Font.BOLD, 11));
        leftTop.add(targetHint);
        top.add(leftTop, BorderLayout.WEST);

        JPanel rightTop = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        rightTop.setOpaque(false);

        Pill refresh = new Pill("ОБНОВИТЬ", TEXT, new Color(0x232733), 10);
        refresh.setFont(new Font(FF, Font.BOLD, 10));
        refresh.setPreferredSize(new Dimension(96, 28));
        refresh.addActionListener(e -> scan());
        rightTop.add(refresh);

        top.add(rightTop, BorderLayout.EAST);
        card.add(top, BorderLayout.NORTH);

        list = new JList<>(listModel);
        list.setOpaque(false);
        list.setFixedCellHeight(34);
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setSelectionBackground(new Color(0, 0, 0, 0));
        list.setCellRenderer(new ProcRenderer());
        list.setFocusable(false);

        list.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) {
                int i = list.locationToIndex(e.getPoint());
                if (i < 0) return;
                Rectangle b = list.getCellBounds(i, i);
                if (b == null || !b.contains(e.getPoint())) return;
                Proc p = listModel.get(i);
                int owner = ownerOf(p.pid);
                if (owner == active) {
                    if (t[active].running) {
                        // снимаем цель на ходу: процесс освобождается и уже не будет закрыт
                        int idx = t[active].pids.indexOf(p.pid);
                        if (idx >= 0) {
                            t[active].pids.remove(idx);
                            if (idx < t[active].names.size()) t[active].names.remove(idx);
                        }
                        sel[active].remove(p.pid);
                        if (t[active].pids.isEmpty()) {
                            cancelTimer(active);
                            list.repaint();
                            return;
                        }
                        toast("«" + p.display + "» снят с таймера " + (active + 1) + " — процесс свободен · осталось: " + t[active].pids.size());
                        refreshCardCounts();
                        updateHud();
                    } else {
                        sel[active].remove(p.pid);
                    }
                } else if (owner >= 0) {
                    toast("«" + p.display + "» уже в таймере " + (owner + 1) + " — сначала освободи там");
                    return;
                } else {
                    if (t[active].running) {
                        toast("Таймер " + (active + 1) + " уже идёт — новые цели только после остановки");
                        return;
                    }
                    sel[active].add(p.pid);
                }
                refreshCardCounts();
                list.repaint();
            }
            @Override public void mouseExited(MouseEvent e) {
                hoverIndex = -1;
                list.repaint();
            }
        });
        list.addMouseMotionListener(new MouseMotionAdapter() {
            @Override public void mouseMoved(MouseEvent e) {
                int i = list.locationToIndex(e.getPoint());
                Rectangle b = i >= 0 ? list.getCellBounds(i, i) : null;
                int n = (b != null && b.contains(e.getPoint())) ? i : -1;
                if (n != hoverIndex) { hoverIndex = n; list.repaint(); }
            }
        });

        listScroll = new JScrollPane(list);
        listScroll.setOpaque(false);
        listScroll.getViewport().setOpaque(false);
        listScroll.setBorder(null);
        listScroll.getVerticalScrollBar().setUnitIncrement(24);
        listScroll.getVerticalScrollBar().setOpaque(false);
        listScroll.getVerticalScrollBar().setPreferredSize(new Dimension(8, 0));
        listScroll.getVerticalScrollBar().setUI(new ThinBar());
        listScroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        card.add(listScroll, BorderLayout.CENTER);

        refreshCardCounts();
        return card;
    }

    // =================================================================== карточка таймера
    private final class TimerCard extends RPanel {
        final int idx;
        final Color accent;
        final JLabel count;
        final JLabel targets;
        final JLabel state;
        final RField timeField;
        final JComponent bar;
        final Pill startBtn;

        TimerCard(int i) {
            super(CARD, BORDER, 16);
            this.idx = i;
            this.accent = ACCENT[i];
            setLayout(new BorderLayout(0, 8));
            setBorder(new EmptyBorder(13, 15, 13, 15));

            // ---- шапка
            JPanel top = new JPanel(new BorderLayout(8, 0));
            top.setOpaque(false);

            JPanel l = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
            l.setOpaque(false);
            l.add(new Badge(i + 1, accent));
            l.add(new TrackLabel("ТАЙМЕР " + (i + 1), 10.5f, Font.BOLD, MUTED, 0.16f));
            top.add(l, BorderLayout.WEST);

            state = new JLabel("ожидание");
            state.setFont(new Font(FF, Font.BOLD, 10));
            state.setForeground(DIM);
            top.add(state, BorderLayout.EAST);

            toplisten(top);
            add(top, BorderLayout.NORTH);

            // ---- центр
            JPanel mid = new JPanel();
            mid.setOpaque(false);
            mid.setLayout(new BoxLayout(mid, BoxLayout.Y_AXIS));

            count = new JLabel("30:00");
            count.setFont(new Font(FF, Font.BOLD, 40));
            count.setForeground(MUTED);
            count.setAlignmentX(LEFT_ALIGNMENT);

            targets = new JLabel("целей: 0");
            targets.setFont(new Font(FF, Font.PLAIN, 11));
            targets.setForeground(DIM);
            targets.setAlignmentX(LEFT_ALIGNMENT);

            bar = new JComponent() {
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    int w = getWidth(), hgt = getHeight();
                    double v = progress(idx);
                    g2.setColor(new Color(0x1F222A));
                    g2.fill(new RoundRectangle2D.Float(0, 0, w, hgt, hgt, hgt));
                    int fw = (int) Math.round(w * Math.max(0, Math.min(1, v)));
                    if (fw > 1) {
                        g2.setColor(accent);
                        g2.fill(new RoundRectangle2D.Float(0, 0, fw, hgt, hgt, hgt));
                    }
                    g2.dispose();
                }
            };
            bar.setAlignmentX(LEFT_ALIGNMENT);
            bar.setPreferredSize(new Dimension(10, 5));
            bar.setMaximumSize(new Dimension(Integer.MAX_VALUE, 5));
            bar.setMinimumSize(new Dimension(10, 5));

            mid.add(Box.createVerticalStrut(4));
            mid.add(count);
            mid.add(Box.createVerticalStrut(2));
            mid.add(targets);
            mid.add(Box.createVerticalStrut(9));
            mid.add(bar);
            add(mid, BorderLayout.CENTER);

            // ---- низ
            JPanel bottom = new JPanel();
            bottom.setOpaque(false);
            bottom.setLayout(new BoxLayout(bottom, BoxLayout.Y_AXIS));

            JPanel presets = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 0));
            presets.setOpaque(false);
            presets.setAlignmentX(LEFT_ALIGNMENT);
            for (int m : new int[]{5, 15, 30, 60}) {
                Pill p = new Pill(m + "м", MUTED, FIELD, 9);
                p.setFont(new Font(FF, Font.BOLD, 10));
                p.setPreferredSize(new Dimension(40, 22));
                p.addActionListener(e -> {
                    if (t[idx].running) return;
                    t[idx].seconds = m * 60;
                    commitTime(idx);
                });
                presets.add(p);
            }
            bottom.add(presets);
            bottom.add(Box.createVerticalStrut(7));

            JPanel actions = new JPanel(new BorderLayout(6, 0));
            actions.setOpaque(false);
            actions.setAlignmentX(LEFT_ALIGNMENT);

            JPanel stepper = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
            stepper.setOpaque(false);
            Pill minus = new Pill("−", MUTED, FIELD, 9);
            minus.setFont(new Font(FF, Font.BOLD, 13));
            minus.setBorder(new EmptyBorder(0, 0, 1, 0));
            minus.setPreferredSize(new Dimension(30, 30));
            minus.addActionListener(e -> bumpTime(idx, -300));
            Pill plus = new Pill("+", MUTED, FIELD, 9);
            plus.setFont(new Font(FF, Font.BOLD, 13));
            plus.setBorder(new EmptyBorder(0, 0, 1, 0));
            plus.setPreferredSize(new Dimension(30, 30));
            plus.addActionListener(e -> bumpTime(idx, +300));

            timeField = new RField();
            timeField.putClientProperty("pt.placeholder", "");
            timeField.setFont(new Font(FF, Font.BOLD, 12));
            timeField.setForeground(TEXT);
            timeField.setCaretColor(TEXT);
            timeField.setBorder(new EmptyBorder(4, 6, 4, 6));
            timeField.setPreferredSize(new Dimension(86, 30));
            timeField.setHorizontalAlignment(SwingConstants.CENTER);
            timeField.setText(fmt2(t[i].seconds));
            timeField.addActionListener(e -> commitTime(i));
            timeField.addFocusListener(new FocusAdapter() {
                @Override public void focusLost(FocusEvent e) { commitTime(i); }
            });

            stepper.add(minus);
            stepper.add(timeField);
            stepper.add(plus);
            actions.add(stepper, BorderLayout.WEST);

            startBtn = new Pill("СТАРТ", new Color(0x08110E), accent, 10);
            startBtn.setFont(new Font(FF, Font.BOLD, 11));
            startBtn.setPreferredSize(new Dimension(88, 30));
            startBtn.addActionListener(e -> toggleTimer(idx));
            actions.add(startBtn, BorderLayout.EAST);

            bottom.add(actions);
            add(bottom, BorderLayout.SOUTH);

            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            toplisten(this);
        }

        private void toplisten(Component c) {
            MouseAdapter a = new MouseAdapter() {
                @Override public void mousePressed(MouseEvent e) { setActive(idx); }
            };
            c.addMouseListener(a);
            if (c instanceof Container) {
                for (Component ch : ((Container) c).getComponents()) {
                    ch.addMouseListener(a);
                    if (ch instanceof Container) {
                        for (Component g : ((Container) ch).getComponents()) g.addMouseListener(a);
                    }
                }
            }
        }
    }

    private int ownerOf(long pid) {
        for (int k = 0; k < 3; k++) if (sel[k].contains(pid)) return k;
        return -1;
    }

    private void bumpTime(int i, int d) {
        if (t[i].running) return;
        t[i].seconds = Math.max(5, Math.min(86400, t[i].seconds + d));
        commitTime(i);
    }

    /** Ручной ввод: 30 → 30 мин, 30:15 → 30 мин 15 с, 1:30:00 → 1 ч 30 мин, 1ч 20м → то же. */
    private void commitTime(int i) {
        if (t[i].running) return;
        RField f = cards[i].timeField;
        int sec = parseTime(f.getText());
        if (sec < 1) {
            f.setText(fmt2(t[i].seconds));
            toast("Не понял время · примеры: 30, 30:15, 1:30:00, 1ч 20м");
            return;
        }
        t[i].seconds = Math.min(sec, 86400);
        f.setText(fmt2(t[i].seconds));
        refreshCardCounts();
    }

    static int parseTime(String raw) {
        if (raw == null) return -1;
        String s = raw.trim().toLowerCase(Locale.ROOT)
                .replace("ч", "h").replace("м", "m").replace("с", "s").replace(" ", "");
        if (s.isEmpty()) return -1;
        try {
            if (s.contains(":")) {
                String[] p = s.split(":");
                if (p.length == 2) return (int) Math.round(Double.parseDouble(p[0].replace(',', '.')) * 60
                        + Double.parseDouble(p[1].replace(',', '.')));
                if (p.length == 3) return (int) Math.round(Double.parseDouble(p[0].replace(',', '.')) * 3600
                        + Double.parseDouble(p[1].replace(',', '.')) * 60
                        + Double.parseDouble(p[2].replace(',', '.')));
                return -1;
            }
            if (s.matches(".*[hms].*")) {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("(\\d+(?:[.,]\\d+)?)([hms])").matcher(s);
                int total = 0, found = 0;
                while (m.find()) {
                    double v = Double.parseDouble(m.group(1).replace(',', '.'));
                    switch (m.group(2)) {
                        case "h": total += (int) Math.round(v * 3600); break;
                        case "m": total += (int) Math.round(v * 60); break;
                        default: total += (int) Math.round(v);
                    }
                    found++;
                }
                return found == 0 ? -1 : total;
            }
            return (int) Math.round(Double.parseDouble(s.replace(',', '.')) * 60);
        } catch (Exception e) {
            return -1;
        }
    }

    private void setActive(int i) {
        if (active == i) return;
        active = i;
        for (int k = 0; k < 3; k++) cards[k].setBorderColor(k == active ? ACCENT[k] : BORDER);
        refreshCardCounts();
        list.repaint();
    }

    private void refreshCardCounts() {
        for (int i = 0; i < 3; i++) {
            TimerCard c = cards[i];
            if (c == null) continue;
            int n = sel[i].size();
            c.targets.setText(n == 0 ? "целей: 0" : "целей: " + n);
            c.targets.setForeground(n == 0 ? DIM : ACCENT[i]);
            if (!c.timeField.isFocusOwner()) c.timeField.setText(fmt2(t[i].seconds));
            c.timeField.setEnabled(!t[i].running);
            if (!t[i].running) {
                c.count.setText(fmt2(t[i].seconds));
                c.count.setForeground(active == i ? TEXT : MUTED);
                c.startBtn.setText("СТАРТ");
                if (!t[i].closedFlash) {
                    c.state.setText("ожидание");
                    c.state.setForeground(DIM);
                }
            }
            c.setBorderColor(i == active ? ACCENT[i] : BORDER);
            c.bar.repaint();
        }
        targetHint.setText("·  выбор целей для ТАЙМЕРА " + (active + 1));
        targetHint.setForeground(ACCENT[active]);
    }

    private double progress(int i) {
        TState s = t[i];
        if (!s.running || s.totalMs <= 0) return s.closedFlash ? 1 : 0;
        long left = s.endMs - System.currentTimeMillis();
        return 1.0 - (double) Math.max(0, left) / (double) s.totalMs;
    }

    // =================================================================== логика таймеров
    private void toggleTimer(int i) {
        TState s = t[i];
        if (s.running) {
            s.running = false;
            s.closedFlash = false;
            s.pids.clear();
            s.names.clear();
            toast("Таймер " + (i + 1) + ": остановлен");
            refreshCardCounts();
            updateHud();
            return;
        }

        if (sel[i].isEmpty()) {
            toast("Таймер " + (i + 1) + ": выбери хотя бы один процесс");
            setActive(i);
            return;
        }

        s.pids.clear();
        s.names.clear();
        for (Proc p : allProcs) {
            if (sel[i].contains(p.pid) && ProcessHandle.of(p.pid).isPresent()) {
                s.pids.add(p.pid);
                s.names.add(p.display);
            }
        }
        // на всякий случай: цели не могут быть в двух таймерах сразу
        for (int k = 0; k < 3; k++) {
            if (k != i) for (long pid : s.pids) sel[k].remove(pid);
        }
        if (s.pids.isEmpty()) {
            toast("Таймер " + (i + 1) + ": выбранные процессы уже закрыты");
            sel[i].clear();
            refreshCardCounts();
            return;
        }

        s.totalMs = s.seconds * 1000L;
        s.endMs = System.currentTimeMillis() + s.totalMs;
        s.running = true;
        s.closedFlash = false;
        toast("Таймер " + (i + 1) + " запущен на " + fmt2(s.seconds) + " · процессов: " + s.pids.size());
        refreshCardCounts();
        updateHud();
    }

    /** Отмена идущего таймера: все цели сняты — таймер просто выключается без закрытия процессов. */
    private void cancelTimer(int i) {
        cancelTimer(i, "цели сняты, ничего не закрыто");
    }

    private void cancelTimer(int i, String reason) {
        TState s = t[i];
        s.running = false;
        s.closedFlash = false;
        s.endMs = 0;
        s.totalMs = 0;
        s.pids.clear();
        s.names.clear();
        sel[i].clear();
        TimerCard c = cards[i];
        c.bar.repaint();
        refreshCardCounts();
        c.state.setText("отменён");
        c.state.setForeground(AMBER);
        toast("Таймер " + (i + 1) + ": отменён — " + reason);
        updateHud();
    }

    private static boolean isAlive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    private boolean anyRunning() {
        for (TState s : t) if (s.running) return true;
        return false;
    }

    /**
     * Цель закрылась сама, пока таймер тикал. Убираем её из списка целей.
     * Если целей не осталось — таймер отменяется (закрывать уже нечего).
     *
     * @return true, если таймер был отменён
     */
    private boolean pruneDeadTargets(int i) {
        TState s = t[i];
        int before = s.pids.size();
        for (int k = s.pids.size() - 1; k >= 0; k--) {
            long pid = s.pids.get(k);
            if (!isAlive(pid)) {
                s.pids.remove(k);
                if (k < s.names.size()) s.names.remove(k);
                sel[i].remove(pid);
            }
        }
        if (s.pids.size() == before) return false;
        if (s.pids.isEmpty()) {
            cancelTimer(i, "цель закрылась раньше времени, закрывать нечего");
            return true;
        }
        refreshCardCounts();
        list.repaint();
        updateHud();
        toast("Таймер " + (i + 1) + ": часть целей закрылась сама · осталось: " + s.pids.size());
        return false;
    }

    private void tick() {
        long now = System.currentTimeMillis();
        boolean checkAlive = (++aliveTick % 5) == 0;   // ~ раз в секунду
        for (int i = 0; i < 3; i++) {
            TState s = t[i];
            TimerCard c = cards[i];
            if (s.running) {
                // цель закрылась сама до нуля? убираем её; если целей не осталось — таймер снимается
                if (checkAlive && pruneDeadTargets(i)) continue;
                long left = s.endMs - now;
                if (left <= 0) {
                    left = 0;
                    s.running = false;
                    c.count.setText("00:00");
                    c.count.setForeground(RED);
                    c.state.setText("закрываю...");
                    c.state.setForeground(AMBER);
                    c.startBtn.setText("СБРОС");
                    final int fi = i;
                    fire(fi);
                } else {
                    String txt = fmt2(left / 1000L + (left % 1000 > 0 ? 1 : 0));
                    if (!txt.equals(c.count.getText())) c.count.setText(txt);
                    c.count.setForeground(ACCENT[i]);
                    c.state.setText("идёт");
                    c.state.setForeground(ACCENT[i]);
                    c.startBtn.setText("СТОП");
                }
                c.bar.repaint();
            }
        }
        if (hudOn) updateHud();
    }

    private void fire(int i) {
        TState s = t[i];
        final List<Long> pids = new ArrayList<>(s.pids);
        final List<String> names = new ArrayList<>(s.names);

        new Thread(() -> {
            for (long pid : pids) Win32.closeWindows(pid);
            int closed = 0;
            for (long pid : pids) {
                Optional<ProcessHandle> ph = ProcessHandle.of(pid);
                if (ph.isEmpty() || !ph.get().isAlive()) { closed++; continue; }
                // мягко ждём закрытия окна
                for (int k = 0; k < 12; k++) {
                    sleep(100);
                    if (!ph.get().isAlive()) break;
                }
                if (ph.get().isAlive()) {
                    try {
                        ph.get().descendants().forEach(ProcessHandle::destroy);
                        ph.get().destroy();
                        sleep(150);
                        if (ph.get().isAlive()) ph.get().destroyForcibly();
                        closed++;
                    } catch (Exception ignored) {}
                } else {
                    closed++;
                }
            }
            final int ok = closed;
            SwingUtilities.invokeLater(() -> {
                s.pids.clear();
                s.names.clear();
                s.closedFlash = true;
                sel[i].clear();
                TimerCard c = cards[i];
                refreshCardCounts();
                c.count.setText("готово");
                c.count.setForeground(ACCENT[i]);
                c.state.setText("закрыто: " + ok);
                c.state.setForeground(AMBER);
                c.startBtn.setText("СТАРТ");
                toast("Таймер " + (i + 1) + ": закрыто процессов — " + ok);
                if (soundOn) playSound();
                updateHud();
            });
        }, "pt-close-" + (i + 1)).start();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    private void playSound() {
        Thread th = new Thread(() -> {
            File wav = new File(SOUND_WAV);
            if (!wav.isFile()) {
                try { Toolkit.getDefaultToolkit().beep(); } catch (Exception ignored) {}
                return;
            }
            try {
                if (clip != null && clip.isRunning()) { clip.stop(); clip.close(); }
                AudioInputStream ais = AudioSystem.getAudioInputStream(wav);
                clip = AudioSystem.getClip();
                clip.open(ais);
                clip.start();
            } catch (Exception e) {
                try { Toolkit.getDefaultToolkit().beep(); } catch (Exception ignored) {}
            }
        }, "pt-sound");
        th.setDaemon(true);
        th.start();
    }

    // =================================================================== сканирование процессов
    private void scan() {
        if (scanning) return;
        scanning = true;
        new Thread(() -> {
            List<Proc> found = new ArrayList<>();
            long self = ProcessHandle.current().pid();
            long parent = ProcessHandle.current().parent().map(ProcessHandle::pid).orElse(-1L);
            Set<String> seenNames = new HashSet<>();
            try {
                for (W w : Win32.windows()) {
                    if (w.pid == self || w.pid == parent) continue;
                    String titleLower = w.title.toLowerCase(Locale.ROOT);
                    boolean ours = false;
                    for (String kw : TITLE_BLACKLIST) if (titleLower.contains(kw)) { ours = true; break; }
                    if (ours) continue;

                    String exe = exeName(w.pid);   // без .exe, нижний регистр
                    if (exe.isEmpty()) continue;
                    if (PROC_BLACKLIST.contains(exe)) continue;

                    String display;
                    if (exe.equals("javaw") || exe.equals("java")) {
                        display = w.title.length() > 58 ? w.title.substring(0, 55) + "..." : w.title;
                    } else {
                        display = exe;
                    }
                    if (!seenNames.add(display)) display = display + " [" + w.pid + "]";
                    found.add(new Proc(w.pid, display, w.title));
                }
            } catch (Throwable ignored) {}

            found.sort(Comparator.comparing(p -> p.display));
            SwingUtilities.invokeLater(() -> {
                allProcs.clear();
                allProcs.addAll(found);
                pruneDeadSelections();
                rebuildModel();
                scanning = false;
            });
        }, "pt-scan").start();
    }

    private static String exeName(long pid) {
        return ProcessHandle.of(pid)
                .flatMap(h -> h.info().command())
                .map(c -> {
                    int i = c.lastIndexOf('\\');
                    String n = (i >= 0 ? c.substring(i + 1) : c).toLowerCase(Locale.ROOT);
                    return n.endsWith(".exe") ? n.substring(0, n.length() - 4) : n;
                })
                .orElse("");
    }

    /** Мёртвые процессы уходят из выбора, чтобы счётчик целей не врал. */
    private void pruneDeadSelections() {
        boolean changed = false;
        for (int k = 0; k < 3; k++) {
            Iterator<Long> it = sel[k].iterator();
            while (it.hasNext()) {
                long pid = it.next();
                // у идущего таймера этим занимается pruneDeadTargets
                if (t[k].pids.contains(pid)) continue;
                if (!isAlive(pid)) { it.remove(); changed = true; }
            }
        }
        if (changed) {
            refreshCardCounts();
            if (list != null) list.repaint();
        }
    }

    private void rebuildModel() {
        int keep = listScroll == null ? 0 : listScroll.getVerticalScrollBar().getValue();
        listModel.clear();
        for (Proc p : allProcs) listModel.addElement(p);
        if (listScroll != null) SwingUtilities.invokeLater(() -> listScroll.getVerticalScrollBar().setValue(keep));
    }

    // =================================================================== HUD
    private void buildHud() {
        hud = new JWindow();
        hud.setBackground(new Color(0, 0, 0, 0));
        hud.setAlwaysOnTop(true);
        hud.setFocusableWindowState(false);

        hudBox = new JPanel() {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(new Color(0, 0, 0, 190));
                g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 10, 10);
                g2.setColor(new Color(255, 255, 255, 22));
                g2.setStroke(new BasicStroke(1f));
                g2.drawRoundRect(0, 0, getWidth() - 2, getHeight() - 2, 10, 10);
                g2.dispose();
                super.paintComponent(g);
            }
        };
        hudBox.setOpaque(false);
        hudBox.setLayout(new BoxLayout(hudBox, BoxLayout.Y_AXIS));
        hudBox.setBorder(new EmptyBorder(4, 7, 4, 7));

        MouseAdapter mh = new MouseAdapter() {
            Point off;
            @Override public void mousePressed(MouseEvent e) { off = e.getPoint(); }
            @Override public void mouseDragged(MouseEvent e) {
                if (off == null) return;
                hudX = e.getXOnScreen() - off.x;
                hudY = e.getYOnScreen() - off.y;
                hud.setLocation(hudX, hudY);
            }
            @Override public void mouseReleased(MouseEvent e) { saveConfig(); off = null; }
        };
        hudBox.addMouseListener(mh);
        hudBox.addMouseMotionListener(mh);

        hud.setContentPane(hudBox);
        hud.setLocation(hudX, hudY);
        hud.setVisible(false);
    }

    private void updateHud() {
        if (hud == null) return;
        hudBox.removeAll();
        long now = System.currentTimeMillis();
        int shown = 0;
        for (int i = 0; i < 3; i++) {
            TState s = t[i];
            if (!s.running) continue;
            long left = Math.max(0, s.endMs - now) / 1000L + 1;
            JLabel l = new JLabel(String.format(Locale.ROOT, "%d  %s", i + 1, fmt2(left)));
            l.setFont(new Font("Consolas", Font.BOLD, 10));
            l.setForeground(ACCENT[i]);
            l.setAlignmentX(Component.LEFT_ALIGNMENT);
            hudBox.add(l);
            shown++;
        }
        // ни один таймер не идёт — плашки нет вообще (появится, когда запустится таймер)
        if (shown == 0) {
            hudBox.revalidate();
            hudBox.repaint();
            hud.setVisible(false);
            return;
        }
        hudBox.revalidate();
        hudBox.repaint();
        hud.pack();
        clampHudToScreen();
        hud.setLocation(hudX, hudY);
        hud.setVisible(hudOn);
    }

    private void clampHudToScreen() {
        Rectangle all = null;
        for (GraphicsDevice gd : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
            Rectangle r = gd.getDefaultConfiguration().getBounds();
            all = (all == null) ? r : all.union(r);
        }
        if (all == null) return;
        if (!all.contains(hudX + 12, hudY + 12)) { hudX = all.x + 100; hudY = all.y + 100; }
        int w = hud.getWidth(), h = hud.getHeight();
        if (hudX + w > all.x + all.width) hudX = all.x + all.width - w;
        if (hudY + h > all.y + all.height) hudY = all.y + all.height - h;
        if (hudX < all.x) hudX = all.x;
        if (hudY < all.y) hudY = all.y;
    }

    // =================================================================== трей
    private void setupTray() {
        if (!SystemTray.isSupported()) return;
        try {
            TrayIcon icon = new TrayIcon(trayIcon(32), "Process Timer", null);
            icon.setImageAutoSize(true);

            PopupMenu menu = new PopupMenu();
            MenuItem show = new MenuItem("Открыть");
            show.addActionListener(e -> SwingUtilities.invokeLater(() -> { frame.setVisible(true); frame.toFront(); }));
            menu.add(show);

            CheckboxMenuItem hudItem = new CheckboxMenuItem("HUD");
            hudItem.setState(hudOn);
            hudItem.addItemListener(e -> SwingUtilities.invokeLater(() -> setHud(hudItem.getState())));
            hudTrayItem = hudItem;
            menu.add(hudItem);

            MenuItem stopAll = new MenuItem("Отключить все таймеры");
            stopAll.addActionListener(e -> SwingUtilities.invokeLater(this::stopAllTimers));
            menu.add(stopAll);

            menu.addSeparator();
            MenuItem exit = new MenuItem("Выход");
            exit.addActionListener(e -> { saveConfig(); System.exit(0); });
            menu.add(exit);
            icon.setPopupMenu(menu);
            icon.addActionListener(e -> SwingUtilities.invokeLater(() -> { frame.setVisible(true); frame.toFront(); }));

            SystemTray.getSystemTray().add(icon);
            tray = icon;
        } catch (Exception ignored) {}
    }

    /** Включить/выключить HUD из любого места: кнопка в шапке или галочка в трее. */
    private void setHud(boolean on) {
        hudOn = on;
        if (hudBtn != null) {
            hudBtn.setForeground(hudOn ? GREEN : MUTED);
            hudBtn.repaint();
        }
        if (hudTrayItem != null && hudTrayItem.getState() != hudOn) hudTrayItem.setState(hudOn);
        updateHud();
        saveConfig();
        if (!hudOn) toast("HUD выключен");
        else if (!anyRunning()) toast("HUD включён — плашка появится, когда запустится таймер");
        else toast("HUD включён — плашка поверх окон, тащи её мышью");
    }

    /** Трей: снять все идущие таймеры, ничего не закрывая. */
    private void stopAllTimers() {
        int n = 0;
        for (int i = 0; i < 3; i++) {
            if (t[i].running) { cancelTimer(i); n++; }
        }
        if (n == 0) toast("Активных таймеров нет");
        else toast("Отключено таймеров: " + n + " — процессы не закрыты");
    }

    private void hideToTray() {
        frame.setVisible(false);
        if (tray != null) tray.displayMessage("Process Timer", "Свернуто в трей. Двойной клик — открыть.", TrayIcon.MessageType.NONE);
    }

    private void toast(String msg) {
        if (statusLabel == null) return;
        statusLabel.setText(msg);
        statusLabel.setForeground(MUTED);
        if (toastClear != null) toastClear.stop();
        toastClear = new javax.swing.Timer(6000, e -> {
            statusLabel.setText("Готов");
            statusLabel.setForeground(DIM);
        });
        toastClear.setRepeats(false);
        toastClear.start();
    }

    private static FileChannel lockChannel;

    /** Одна копия приложения на сессию: второй запуск молча выходит. */
    private static boolean singleInstance() {
        try {
            Files.createDirectories(Paths.get(CONFIG_DIR));
            lockChannel = FileChannel.open(Paths.get(CONFIG_DIR + "\\.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            if (lockChannel.tryLock() == null) {
                lockChannel.close();
                // уже есть копия — молча выходим, чтобы не висели фоновые процессы
                System.exit(0);
                return false;
            }
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try { lockChannel.close(); } catch (Exception ignored) {}
            }));
            return true;
        } catch (Exception e) {
            return true; // не смогли поставить защиту — просто запускаемся
        }
    }

    private static String fmt2(long totalSec) {
        long h = totalSec / 3600, m = (totalSec % 3600) / 60, s = totalSec % 60;
        if (h > 0) return String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.ROOT, "%02d:%02d", m, s);
    }

    // =================================================================== иконки
    static Image appIcon(int size) {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(0x0D, 0x11, 0x0F));
        g.fillRoundRect(0, 0, size, size, size / 4, size / 4);
        g.setColor(ICON);
        g.setStroke(new BasicStroke(size / 12f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.drawOval(size / 5, size / 5, size * 3 / 5, size * 3 / 5);
        g.drawLine(size / 2, size / 10, size / 2, size / 3);
        g.dispose();
        return img;
    }

    static Image trayIcon(int size) {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(ICON);
        g.fillOval(1, 1, size - 2, size - 2);
        g.setColor(new Color(0x0B0C10));
        g.setStroke(new BasicStroke(size / 9f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.drawLine(size / 2, size / 5, size / 2, size / 2);
        g.drawLine(size / 2, size / 2, size * 3 / 4, size * 3 / 5);
        g.dispose();
        return img;
    }

    // =================================================================== конфиг
    private void loadConfig() {
        Properties p = new Properties();
        try {
            Path path = Paths.get(CONFIG_FILE);
            if (Files.exists(path)) {
                try (InputStream in = Files.newInputStream(path)) { p.load(in); }
                for (int i = 0; i < 3; i++) {
                    t[i].seconds = Math.max(5, Math.min(86400, Integer.parseInt(p.getProperty("t" + i + "seconds", "900"))));
                }
                hudOn = Boolean.parseBoolean(p.getProperty("hudOn", "false"));
                hudX = Integer.parseInt(p.getProperty("hudX", "100"));
                hudY = Integer.parseInt(p.getProperty("hudY", "100"));
                soundOn = Boolean.parseBoolean(p.getProperty("soundOn", "true"));
            }
        } catch (Exception ignored) {}
    }

    private void saveConfig() {
        try {
            Files.createDirectories(Paths.get(CONFIG_DIR));
            Properties p = new Properties();
            for (int i = 0; i < 3; i++) p.setProperty("t" + i + "seconds", String.valueOf(t[i].seconds));
            p.setProperty("hudOn", String.valueOf(hudOn));
            p.setProperty("hudX", String.valueOf(hudX));
            p.setProperty("hudY", String.valueOf(hudY));
            p.setProperty("soundOn", String.valueOf(soundOn));
            try (OutputStream out = Files.newOutputStream(Paths.get(CONFIG_FILE))) {
                p.store(out, "ProcessTimer 2.0");
            }
        } catch (IOException ignored) {}
    }

    // =================================================================== компоненты
    /** Панель со скруглением и рамкой. */
    static class RPanel extends JPanel {
        private Color fill, line;
        private final int radius;

        RPanel(Color fill, Color line, int radius) {
            this.fill = fill; this.line = line; this.radius = radius;
            setOpaque(false);
        }

        void setBorderColor(Color c) { this.line = c; repaint(); }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(fill);
            g2.fill(new RoundRectangle2D.Float(0, 0, getWidth() - 1, getHeight() - 1, radius, radius));
            g2.setColor(line);
            g2.setStroke(new BasicStroke(1f));
            g2.draw(new RoundRectangle2D.Float(0.5f, 0.5f, getWidth() - 2, getHeight() - 2, radius, radius));
            g2.dispose();
            super.paintComponent(g);
        }
    }

    /** Кнопка-пилюля с ручной отрисовкой. */
    static class Pill extends JButton {
        private final int radius;
        private Color bg;
        private Color hover;

        Pill(String text, Color fg, Color bg, int radius) {
            super(text);
            this.bg = bg;
            this.hover = brighten(bg, 26);
            this.radius = radius;
            setForeground(fg);
            setFont(new Font(FF, Font.BOLD, 11));
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setOpaque(false);
            setRolloverEnabled(true);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setBorder(new EmptyBorder(4, 10, 4, 10));
        }

        void setHoverColor(Color c) { this.hover = c; }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            Color base = getModel().isRollover() ? hover : bg;
            if (!isEnabled()) base = new Color(0x1A1C22);
            g2.setColor(base);
            g2.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), radius, radius));
            g2.dispose();
            super.paintComponent(g);
        }

        static Color brighten(Color c, int d) {
            return new Color(Math.min(255, c.getRed() + d), Math.min(255, c.getGreen() + d), Math.min(255, c.getBlue() + d));
        }
    }

    /** Метка с трекингом букв (как в референсах). */
    static class TrackLabel extends JComponent {
        private final TextLayout layout;
        private final Color color;
        private final float size;

        TrackLabel(String text, float size, int style, Color color, float tracking) {
            this.color = color;
            this.size = size;
            Font f = new Font(FF, style, 1).deriveFont(size);
            Map<TextAttribute, Object> at = new HashMap<>();
            at.put(TextAttribute.FONT, f);
            at.put(TextAttribute.TRACKING, tracking);
            AttributedString as = new AttributedString(text, at);
            layout = new TextLayout(as.getIterator(), new FontRenderContext(null, true, true));
            setOpaque(false);
        }

        @Override public Dimension getPreferredSize() {
            return new Dimension((int) Math.ceil(layout.getAdvance()) + 2, (int) Math.ceil(size * 1.7f));
        }

        @Override public Dimension getMinimumSize() { return getPreferredSize(); }
        @Override public Dimension getMaximumSize() { return getPreferredSize(); }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g2.setColor(color);
            layout.draw(g2, 0, layout.getAscent() + 1);
            g2.dispose();
        }
    }

    /** Номер таймера в кружке. */
    static class Badge extends JComponent {
        private final int n;
        private final Color accent;

        Badge(int n, Color accent) { this.n = n; this.accent = accent; setOpaque(false); }

        @Override public Dimension getPreferredSize() { return new Dimension(20, 20); }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g2.setColor(new Color(accent.getRed(), accent.getGreen(), accent.getBlue(), 34));
            g2.fillOval(0, 0, 20, 20);
            g2.setColor(accent);
            g2.setFont(new Font(FF, Font.BOLD, 10));
            FontMetrics fm = g2.getFontMetrics();
            String s = String.valueOf(n);
            g2.drawString(s, (20 - fm.stringWidth(s)) / 2, 14);
            g2.dispose();
        }
    }

    /** Поле поиска со скруглением. */
    static class RField extends JTextField {
        RField() {
            setOpaque(false);
            setBorder(new EmptyBorder(4, 10, 4, 10));
            setSelectionColor(new Color(0x2B3A34));
            setSelectedTextColor(TEXT);
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(FIELD);
            g2.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), 10, 10));
            g2.setColor(new Color(0x22262E));
            g2.draw(new RoundRectangle2D.Float(0.5f, 0.5f, getWidth() - 1, getHeight() - 1, 10, 10));
            g2.dispose();
            super.paintComponent(g);
            Object ph = getClientProperty("pt.placeholder");
            String placeholder = ph == null ? "поиск..." : ph.toString();
            if (getText().isEmpty() && !isFocusOwner() && !placeholder.isEmpty()) {
                Graphics2D g3 = (Graphics2D) g.create();
                g3.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g3.setColor(DIM);
                g3.setFont(getFont());
                g3.drawString(placeholder, 11, getHeight() / 2 + 4);
                g3.dispose();
            }
        }
    }

    /** Тонкий скроллбар. */
    static class ThinBar extends BasicScrollBarUI {
        @Override protected void configureScrollBarColors() {
            thumbColor = new Color(0x2C303A);
            trackColor = new Color(0, 0, 0, 0);
        }

        @Override protected JButton createDecreaseButton(int o) { return zero(); }
        @Override protected JButton createIncreaseButton(int o) { return zero(); }

        private JButton zero() {
            JButton b = new JButton();
            b.setPreferredSize(new Dimension(0, 0));
            b.setMinimumSize(new Dimension(0, 0));
            b.setMaximumSize(new Dimension(0, 0));
            return b;
        }

        @Override protected void paintThumb(Graphics g, JComponent c, Rectangle r) {
            if (r.isEmpty()) return;
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(thumbColor);
            g2.fillRoundRect(r.x + 2, r.y + 2, r.width - 4, r.height - 4, 6, 6);
            g2.dispose();
        }

        @Override protected void paintTrack(Graphics g, JComponent c, Rectangle r) { }
    }

    /** Строка списка процессов: чекбокс + имя + PID. */
    private final class ProcRenderer extends JComponent implements ListCellRenderer<Proc> {
        private Proc value;
        private boolean checked;
        private boolean hover;
        private int index;
        private int owner = -1;

        @Override public Component getListCellRendererComponent(JList<? extends Proc> l, Proc v, int i,
                                                               boolean isSel, boolean hasFocus) {
            this.value = v;
            this.index = i;
            this.hover = i == hoverIndex;
            this.owner = -1;
            if (v != null) {
                for (int k = 0; k < 3; k++) {
                    if (sel[k].contains(v.pid)) { owner = k; break; }
                }
            }
            this.checked = owner == active;
            return this;
        }

        @Override protected void paintComponent(Graphics g) {
            if (value == null) return;
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            int w = getWidth(), h = getHeight();
            Color ac = ACCENT[active];

            if (hover || owner >= 0) {
                Color own = owner >= 0 ? ACCENT[owner] : null;
                g2.setColor(checked ? new Color(ac.getRed(), ac.getGreen(), ac.getBlue(), 20)
                                    : (own != null ? new Color(own.getRed(), own.getGreen(), own.getBlue(), 12) : CARD_HI));
                g2.fill(new RoundRectangle2D.Float(0, 2, w - 1, h - 5, 10, 10));
            }

            // чекбокс
            int bs = 16, bx = 10, by = (h - bs) / 2;
            if (checked) {
                g2.setColor(ac);
                g2.fill(new RoundRectangle2D.Float(bx, by, bs, bs, 5, 5));
                g2.setColor(new Color(0x08110E));
                g2.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g2.drawLine(bx + 4, by + 8, bx + 7, by + 11);
                g2.drawLine(bx + 7, by + 11, bx + 12, by + 5);
            } else {
                g2.setColor(new Color(0x2B2F39));
                g2.setStroke(new BasicStroke(1.4f));
                g2.draw(new RoundRectangle2D.Float(bx + 0.5f, by + 0.5f, bs - 1, bs - 1, 5, 5));
            }

            String pidTxt = String.valueOf(value.pid);
            g2.setFont(new Font(FF, Font.PLAIN, 11));
            FontMetrics fmPid = g2.getFontMetrics();
            int pidW = fmPid.stringWidth(pidTxt);

            // отметка «занято другим таймером»
            int badgeW = 0;
            if (owner >= 0 && owner != active) {
                Color own = ACCENT[owner];
                g2.setFont(new Font(FF, Font.BOLD, 9));
                String bt = "ТАЙМЕР " + (owner + 1);
                FontMetrics bfm = g2.getFontMetrics();
                badgeW = bfm.stringWidth(bt) + 16;
                int bx2 = w - pidW - 12 - badgeW - 10;
                g2.setColor(new Color(own.getRed(), own.getGreen(), own.getBlue(), 40));
                g2.fill(new RoundRectangle2D.Float(bx2, h / 2f - 9, badgeW, 18, 7, 7));
                g2.setColor(own);
                g2.drawString(bt, bx2 + 8, h / 2f + bfm.getAscent() / 2f - 1);
            }

            g2.setFont(new Font(FF, Font.BOLD, 12).deriveFont(12.5f));
            FontMetrics fm = g2.getFontMetrics();
            int maxName = w - bx - bs - 14 - pidW - 30 - badgeW;
            String name = value.display;
            if (fm.stringWidth(name) > maxName) {
                while (name.length() > 3 && fm.stringWidth(name + "…") > maxName) name = name.substring(0, name.length() - 1);
                name = name + "…";
            }
            g2.setColor(checked ? TEXT : (owner >= 0 ? new Color(0x9AA3AE) : new Color(0xC9CFD9)));
            g2.drawString(name, bx + bs + 10, h / 2 + fm.getAscent() / 2 - 1);

            g2.setFont(new Font(FF, Font.PLAIN, 11));
            g2.setColor(DIM);
            g2.drawString(pidTxt, w - pidW - 12, h / 2 + 4);

            g2.dispose();
        }
    }
}
