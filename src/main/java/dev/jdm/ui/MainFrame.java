package dev.jdm.ui;

import com.formdev.flatlaf.FlatClientProperties;
import com.formdev.flatlaf.FlatDarkLaf;
import com.formdev.flatlaf.FlatLaf;
import com.formdev.flatlaf.FlatLightLaf;
import dev.jdm.api.ApiServer;
import dev.jdm.core.AppConfig;
import dev.jdm.core.AppPaths;
import dev.jdm.core.DownloadListener;
import dev.jdm.core.DownloadSnapshot;
import dev.jdm.core.DownloadStatus;
import dev.jdm.core.JdmInfo;
import dev.jdm.engine.DownloadManager;
import dev.jdm.util.Formats;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.GridLayout;
import java.awt.Image;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.awt.SystemTray;
import java.awt.Toolkit;
import java.awt.TrayIcon;
import java.awt.Window;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.geom.RoundRectangle2D;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ButtonGroup;
import javax.swing.Icon;
import javax.swing.ImageIcon;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.JToggleButton;
import javax.swing.KeyStroke;
import javax.swing.ListSelectionModel;
import javax.swing.ScrollPaneConstants;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.UIManager;
import javax.swing.border.Border;
import javax.swing.border.EmptyBorder;
import javax.swing.border.MatteBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.JTableHeader;
import javax.swing.table.TableCellRenderer;
import javax.swing.table.TableColumnModel;

/**
 * Main JDM desktop window: toolbar, filter chips, search, download table, details pane and status
 * bar. All engine calls are made on the Swing event dispatch thread; the engine itself is
 * thread-safe.
 */
public final class MainFrame extends JFrame {
    private static final System.Logger LOG = System.getLogger(MainFrame.class.getName());

    private final DownloadManager manager;
    private final AppPaths paths;
    private volatile AppConfig config;
    private volatile ApiServer apiServer;
    private volatile String apiError;

    private final DownloadTableModel tableModel = new DownloadTableModel();
    private final List<DownloadSnapshot> allDownloads = new ArrayList<>();
    private final Map<String, FilterChip> chips = new LinkedHashMap<>();
    private String activeFilter = "all";
    private String searchText = "";
    private String pendingSelectionId;
    private boolean updatingTable;
    private boolean built;

    private JTable table;
    private JTextField searchField;
    private JButton addButton;
    private JButton pauseResumeButton;
    private JButton retryButton;
    private JButton removeButton;
    private JButton openFileButton;
    private JButton openFolderButton;
    private JButton settingsButton;
    private JLabel summaryLabel;
    private JLabel speedSummaryLabel;
    private JLabel integrationStatusLabel;
    private JLabel emptyTitleLabel;
    private JLabel emptyHintLabel;
    private JButton emptyAddButton;
    private CardLayout cardLayout;
    private JPanel cardPanel;
    private JLabel detailIcon;
    private JLabel detailName;
    private JLabel detailUrl;
    private JLabel detailPath;
    private JLabel detailMeta;
    private JLabel detailChecksum;

    private final Timer refreshTimer;
    private final Timer clipboardTimer;
    private volatile TrayIcon trayIcon;
    private boolean trayNoticeShown;
    private boolean exiting;
    private String lastClipboardUrl;

    private final DownloadListener downloadListener = new DownloadListener() {
        @Override
        public void onDownloadCompleted(DownloadSnapshot download) {
            if (config.notifications) {
                showTrayMessage("Download complete", ellipsize(download.fileName(), 70) + " is ready.",
                        TrayIcon.MessageType.INFO);
            }
        }

        @Override
        public void onDownloadFailed(DownloadSnapshot download) {
            if (config.notifications) {
                String reason = download.error() == null ? "Unknown error" : download.error();
                showTrayMessage("Download failed", ellipsize(download.fileName(), 50) + ": " + ellipsize(reason, 110),
                        TrayIcon.MessageType.ERROR);
            }
        }
    };

    public MainFrame(DownloadManager manager, AppPaths paths, AppConfig config, ApiServer apiServer, String apiError) {
        super("JDM — Java Download Manager");
        this.manager = manager;
        this.paths = paths;
        this.config = config.copy();
        this.apiServer = apiServer;
        this.apiError = apiError;

        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        List<Image> icons = Icons.windowIcons();
        if (!icons.isEmpty()) {
            setIconImages(icons);
        }
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                onWindowClosing();
            }
        });

        buildUi();
        refreshData();
        setupTray();
        manager.addListener(downloadListener);

        refreshTimer = new Timer(500, e -> refreshData());
        refreshTimer.setCoalesce(true);
        refreshTimer.start();
        clipboardTimer = new Timer(1400, e -> pollClipboard());
        clipboardTimer.setCoalesce(true);
        clipboardTimer.start();

        setMinimumSize(new Dimension(940, 620));
        setSize(1180, 760);
        setLocationRelativeTo(null);
    }

    // ------------------------------------------------------------------ theme

    public static void setupLookAndFeel(String theme) {
        FlatLaf.setup("dark".equalsIgnoreCase(theme) ? new FlatDarkLaf() : new FlatLightLaf());
        applyGlobalUiDefaults();
    }

    private static void applyGlobalUiDefaults() {
        UIManager.put("Component.arc", 12);
        UIManager.put("Button.arc", 10);
        UIManager.put("TextComponent.arc", 10);
        UIManager.put("ScrollBar.thumbArc", 999);
        UIManager.put("ScrollBar.width", 12);
        UIManager.put("ScrollBar.showButtons", false);
        UIManager.put("TabbedPane.showTabSeparators", true);
        UIManager.put("Table.showHorizontalLines", false);
        UIManager.put("Table.showVerticalLines", false);
        UIManager.put("Table.intercellSpacing", new Dimension(0, 0));
        UIManager.put("MenuBar.background", UiTheme.bg());
        UIManager.put("MenuBar.foreground", UiTheme.text());
        UIManager.put("Menu.foreground", UiTheme.text());
        UIManager.put("Menu.selectionForeground", UiTheme.text());
        FlatLaf.updateUI();
    }

    private void switchThemeAndRebuild(String theme) {
        pendingSelectionId = selectedId();
        FlatLaf.setup("dark".equalsIgnoreCase(theme) ? new FlatDarkLaf() : new FlatLightLaf());
        applyGlobalUiDefaults();
        rebuildUi();
    }

    private void rebuildUi() {
        if (!built) {
            return;
        }
        built = false;
        getContentPane().removeAll();
        chips.clear();
        buildUi();
        refreshData();
    }

    // ------------------------------------------------------------------ layout

    private void buildUi() {
        JPanel root = new JPanel(new BorderLayout());
        root.setBackground(UiTheme.bg());
        root.setBorder(new EmptyBorder(16, 22, 8, 22));
        root.add(buildTopArea(), BorderLayout.NORTH);
        root.add(buildCard(), BorderLayout.CENTER);
        root.add(buildStatusBar(), BorderLayout.SOUTH);
        setContentPane(root);
        setJMenuBar(buildMenuBar());
        installGlobalKeyBindings(root);
        built = true;
    }

    private JPanel buildTopArea() {
        JPanel top = new JPanel();
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        top.setOpaque(false);
        JPanel header = buildHeader();
        JPanel toolbar = buildToolbar();
        JPanel filterRow = buildFilterRow();
        top.add(header);
        top.add(Box.createVerticalStrut(14));
        top.add(toolbar);
        top.add(Box.createVerticalStrut(12));
        top.add(filterRow);
        top.add(Box.createVerticalStrut(12));
        return top;
    }

    private JPanel buildHeader() {
        JPanel header = new JPanel(new BorderLayout(10, 0));
        header.setOpaque(false);
        header.setAlignmentX(Component.LEFT_ALIGNMENT);
        header.setMaximumSize(new Dimension(Integer.MAX_VALUE, 54));

        JPanel brand = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        brand.setOpaque(false);
        Image image = Icons.appImage(48);
        JLabel logo = image == null
                ? new JLabel(Icons.of("download", 34, UiTheme.primary()))
                : new JLabel(new ImageIcon(image));
        brand.add(logo);
        JPanel titles = new JPanel();
        titles.setOpaque(false);
        titles.setLayout(new BoxLayout(titles, BoxLayout.Y_AXIS));
        JLabel title = new JLabel("JDM");
        title.setFont(UiTheme.font(Font.BOLD, 23f));
        title.setForeground(UiTheme.text());
        JLabel subtitle = new JLabel("Java Download Manager");
        subtitle.setFont(UiTheme.font(Font.PLAIN, 12.5f));
        subtitle.setForeground(UiTheme.muted());
        titles.add(title);
        titles.add(subtitle);
        brand.add(titles);
        header.add(brand, BorderLayout.WEST);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 15));
        right.setOpaque(false);
        JLabel version = new JLabel("v" + JdmInfo.VERSION + "  ·  local-first");
        version.setFont(UiTheme.font(Font.PLAIN, 12f));
        version.setForeground(UiTheme.muted());
        right.add(version);
        header.add(right, BorderLayout.EAST);
        return header;
    }

    private JPanel buildToolbar() {
        JPanel toolbar = new JPanel(new BorderLayout());
        toolbar.setOpaque(false);
        toolbar.setAlignmentX(Component.LEFT_ALIGNMENT);
        toolbar.setMaximumSize(new Dimension(Integer.MAX_VALUE, 42));

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.LEFT, 3, 0));
        actions.setOpaque(false);
        addButton = new JButton("Add URL", Icons.of("plus", 16, Color.WHITE));
        addButton.setIconTextGap(7);
        UiTheme.styleAccent(addButton);
        addButton.setMargin(new Insets(9, 15, 9, 16));
        addButton.setToolTipText("Add one or more download URLs (" + shortcutLabel(KeyEvent.VK_N) + ")");
        addButton.addActionListener(e -> showAddDialog());

        pauseResumeButton = toolbarButton("Pause", "pause", "Pause or resume the selected download (Space)");
        pauseResumeButton.addActionListener(e -> toggleSelected());
        retryButton = toolbarButton("Retry", "retry", "Retry the selected failed download");
        retryButton.addActionListener(e -> retrySelected());
        removeButton = toolbarButton("Remove", "trash", "Remove the selected download (Delete)");
        removeButton.addActionListener(e -> removeSelected());
        openFileButton = toolbarButton("Open file", "external", "Open the completed file");
        openFileButton.addActionListener(e -> openSelectedFile());
        openFolderButton = toolbarButton("Open folder", "folder", "Open the folder containing the file");
        openFolderButton.addActionListener(e -> openSelectedFolder());
        settingsButton = toolbarButton("Settings", "settings", "Settings and browser integration (" + shortcutLabel(KeyEvent.VK_COMMA) + ")");
        settingsButton.addActionListener(e -> showSettings(0));

        actions.add(addButton);
        actions.add(Box.createHorizontalStrut(8));
        actions.add(pauseResumeButton);
        actions.add(retryButton);
        actions.add(removeButton);
        actions.add(Box.createHorizontalStrut(6));
        actions.add(toolbarSeparator());
        actions.add(Box.createHorizontalStrut(6));
        actions.add(openFileButton);
        actions.add(openFolderButton);
        actions.add(Box.createHorizontalStrut(6));
        actions.add(toolbarSeparator());
        actions.add(Box.createHorizontalStrut(6));
        actions.add(settingsButton);
        toolbar.add(actions, BorderLayout.WEST);

        JLabel hint = new JLabel("Multi-segment  ·  Resumable  ·  Local-first");
        hint.setFont(UiTheme.font(Font.PLAIN, 12f));
        hint.setForeground(UiTheme.muted());
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 9));
        right.setOpaque(false);
        right.add(hint);
        toolbar.add(right, BorderLayout.EAST);
        return toolbar;
    }

    private JButton toolbarButton(String text, String icon, String tooltip) {
        JButton button = new JButton(text, Icons.of(icon, 16, UiTheme.text()));
        button.setIconTextGap(6);
        UiTheme.styleToolbar(button);
        button.setFont(UiTheme.font(Font.PLAIN, 13f));
        button.setMargin(new Insets(7, 10, 7, 10));
        button.setToolTipText(tooltip);
        return button;
    }

    private static JComponent toolbarSeparator() {
        JPanel separator = new JPanel();
        separator.setBackground(UiTheme.border());
        separator.setPreferredSize(new Dimension(1, 22));
        return separator;
    }

    private JPanel buildFilterRow() {
        JPanel row = new JPanel(new BorderLayout(12, 0));
        row.setOpaque(false);
        row.setAlignmentX(Component.LEFT_ALIGNMENT);
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 40));

        JPanel chipPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        chipPanel.setOpaque(false);
        ButtonGroup group = new ButtonGroup();
        String[][] filters = {
                {"all", "All"}, {"downloading", "Downloading"}, {"queued", "Queued"},
                {"paused", "Paused"}, {"completed", "Completed"}, {"failed", "Failed"}};
        for (String[] filter : filters) {
            FilterChip chip = new FilterChip(filter[1]);
            chip.setSelected(filter[0].equals(activeFilter));
            chip.addActionListener(e -> {
                activeFilter = filter[0];
                if (built) {
                    refreshData();
                }
            });
            group.add(chip);
            chips.put(filter[0], chip);
            chipPanel.add(chip);
        }
        row.add(chipPanel, BorderLayout.WEST);

        JPanel searchWrap = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 1));
        searchWrap.setOpaque(false);
        searchField = new JTextField(searchText, 24);
        searchField.putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, "Search downloads");
        searchField.putClientProperty(FlatClientProperties.TEXT_FIELD_LEADING_ICON, Icons.of("search", 16, UiTheme.muted()));
        searchField.putClientProperty(FlatClientProperties.TEXT_FIELD_SHOW_CLEAR_BUTTON, true);
        searchField.setPreferredSize(new Dimension(260, 36));
        searchField.setToolTipText("Search by filename, URL, folder or error (" + shortcutLabel(KeyEvent.VK_F) + ")");
        searchField.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                onSearchChanged();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                onSearchChanged();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                onSearchChanged();
            }
        });
        searchWrap.add(searchField);
        row.add(searchWrap, BorderLayout.EAST);
        return row;
    }

    private void onSearchChanged() {
        if (searchField == null) {
            return;
        }
        searchText = searchField.getText();
        if (built) {
            refreshData();
        }
    }

    private JPanel buildCard() {
        RoundedPanel card = new RoundedPanel(new BorderLayout(), 18, UiTheme.surface(), UiTheme.border());
        card.setBorder(new EmptyBorder(0, 0, 0, 0));

        table = createTable();
        JScrollPane scrollPane = new JScrollPane(table);
        scrollPane.setBorder(BorderFactory.createEmptyBorder());
        scrollPane.getViewport().setBackground(UiTheme.surface());
        scrollPane.setBackground(UiTheme.surface());
        scrollPane.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scrollPane.getVerticalScrollBar().setUnitIncrement(18);
        scrollPane.setPreferredSize(new Dimension(1000, 330));

        cardLayout = new CardLayout();
        cardPanel = new JPanel(cardLayout);
        cardPanel.setOpaque(false);
        cardPanel.add(scrollPane, "table");
        cardPanel.add(buildEmptyPanel(), "empty");

        card.add(cardPanel, BorderLayout.CENTER);
        card.add(buildDetailsPanel(), BorderLayout.SOUTH);
        return card;
    }

    private JTable createTable() {
        JTable t = new JTable(tableModel);
        t.setRowHeight(58);
        t.setShowGrid(false);
        t.setShowHorizontalLines(false);
        t.setShowVerticalLines(false);
        t.setIntercellSpacing(new Dimension(0, 0));
        t.setFillsViewportHeight(true);
        t.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        t.setRowSelectionAllowed(true);
        t.setFocusable(true);
        t.setBackground(UiTheme.surface());
        t.setForeground(UiTheme.text());
        t.setSelectionBackground(UiTheme.selection());
        t.setSelectionForeground(UiTheme.text());
        t.setFont(UiTheme.font(Font.PLAIN, 13f));
        t.setAutoResizeMode(JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS);
        t.setDefaultRenderer(Object.class, new TextCellRenderer(SwingConstants.LEFT, false));

        JTableHeader header = t.getTableHeader();
        header.setReorderingAllowed(false);
        header.setResizingAllowed(false);
        header.setPreferredSize(new Dimension(0, 40));
        header.setBackground(UiTheme.surface());
        header.setDefaultRenderer(new HeaderRenderer());

        TableColumnModel columns = t.getColumnModel();
        columns.getColumn(DownloadTableModel.COL_FILE).setCellRenderer(new FileCellRenderer());
        columns.getColumn(DownloadTableModel.COL_SIZE).setCellRenderer(new TextCellRenderer(SwingConstants.RIGHT, false));
        columns.getColumn(DownloadTableModel.COL_PROGRESS).setCellRenderer(new ProgressRenderer());
        columns.getColumn(DownloadTableModel.COL_SPEED).setCellRenderer(new TextCellRenderer(SwingConstants.RIGHT, true));
        columns.getColumn(DownloadTableModel.COL_ETA).setCellRenderer(new TextCellRenderer(SwingConstants.RIGHT, true));
        columns.getColumn(DownloadTableModel.COL_STATUS).setCellRenderer(new StatusRenderer());
        columns.getColumn(DownloadTableModel.COL_FILE).setPreferredWidth(360);
        columns.getColumn(DownloadTableModel.COL_FILE).setMinWidth(260);
        columns.getColumn(DownloadTableModel.COL_SIZE).setPreferredWidth(92);
        columns.getColumn(DownloadTableModel.COL_PROGRESS).setPreferredWidth(190);
        columns.getColumn(DownloadTableModel.COL_SPEED).setPreferredWidth(102);
        columns.getColumn(DownloadTableModel.COL_ETA).setPreferredWidth(88);
        columns.getColumn(DownloadTableModel.COL_STATUS).setPreferredWidth(126);
        columns.getColumn(DownloadTableModel.COL_STATUS).setMinWidth(112);

        t.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting() && !updatingTable) {
                updateSelectionUi();
            }
        });
        t.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (SwingUtilities.isLeftMouseButton(e) && e.getClickCount() == 2) {
                    DownloadSnapshot selected = selectedSnapshot();
                    if (selected != null) {
                        if (selected.status() == DownloadStatus.COMPLETED) {
                            openSelectedFile();
                        } else {
                            toggleSelected();
                        }
                    }
                }
            }

            @Override
            public void mousePressed(MouseEvent e) {
                maybeShowPopup(e);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                maybeShowPopup(e);
            }
        });
        bindTableKey(t, KeyEvent.VK_DELETE, "jdm-remove", this::removeSelected);
        bindTableKey(t, KeyEvent.VK_SPACE, "jdm-toggle", this::toggleSelected);
        bindTableKey(t, KeyEvent.VK_ENTER, "jdm-open", () -> {
            DownloadSnapshot selected = selectedSnapshot();
            if (selected != null && selected.status() == DownloadStatus.COMPLETED) {
                openSelectedFile();
            } else if (selected != null) {
                toggleSelected();
            }
        });
        return t;
    }

    private static void bindTableKey(JTable table, int keyCode, String name, Runnable action) {
        table.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(keyCode, 0), name);
        table.getActionMap().put(name, new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                action.run();
            }
        });
    }

    private void maybeShowPopup(MouseEvent e) {
        if (!e.isPopupTrigger()) {
            return;
        }
        int row = table.rowAtPoint(e.getPoint());
        if (row < 0) {
            return;
        }
        table.setRowSelectionInterval(row, row);
        JPopupMenu popup = buildPopupMenu();
        if (popup.getComponentCount() > 0) {
            popup.show(table, e.getX(), e.getY());
        }
    }

    private JPopupMenu buildPopupMenu() {
        DownloadSnapshot selected = selectedSnapshot();
        JPopupMenu menu = new JPopupMenu();
        if (selected == null) {
            return menu;
        }
        DownloadStatus status = selected.status();
        if (status == DownloadStatus.DOWNLOADING || status == DownloadStatus.QUEUED) {
            popupItem(menu, "Pause", "pause", true, this::toggleSelected);
        } else if (status == DownloadStatus.PAUSED) {
            popupItem(menu, "Resume", "play", true, this::toggleSelected);
        }
        if (status == DownloadStatus.FAILED) {
            popupItem(menu, "Retry", "retry", true, this::retrySelected);
        }
        if (status == DownloadStatus.COMPLETED) {
            popupItem(menu, "Open file", "external", Files.exists(Path.of(selected.filePath())), this::openSelectedFile);
        }
        popupItem(menu, "Open folder", "folder", true, this::openSelectedFolder);
        menu.addSeparator();
        popupItem(menu, "Copy source URL", "copy", true, this::copySelectedUrl);
        if (selected.checksumSha256() != null && !selected.checksumSha256().isBlank()) {
            popupItem(menu, "Copy SHA-256", "copy", true, this::copySelectedChecksum);
        }
        menu.addSeparator();
        popupItem(menu, "Remove…", "trash", true, this::removeSelected);
        return menu;
    }

    private static void popupItem(JPopupMenu menu, String text, String icon, boolean enabled, Runnable action) {
        JMenuItem item = new JMenuItem(text, Icons.of(icon, 15, UiTheme.text()));
        item.setEnabled(enabled);
        item.addActionListener(e -> action.run());
        menu.add(item);
    }

    private JPanel buildEmptyPanel() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBackground(UiTheme.surface());
        JPanel box = new JPanel();
        box.setOpaque(false);
        box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));

        RoundedPanel iconWrap = new RoundedPanel(new GridBagLayout(), 72, UiTheme.primarySoft(), null);
        iconWrap.setPreferredSize(new Dimension(72, 72));
        iconWrap.setMinimumSize(new Dimension(72, 72));
        iconWrap.setMaximumSize(new Dimension(72, 72));
        iconWrap.setAlignmentX(Component.CENTER_ALIGNMENT);
        iconWrap.add(new JLabel(Icons.of("download", 34, UiTheme.primary())));
        box.add(iconWrap);
        box.add(Box.createVerticalStrut(18));

        emptyTitleLabel = new JLabel("No downloads yet");
        emptyTitleLabel.setFont(UiTheme.font(Font.BOLD, 17f));
        emptyTitleLabel.setForeground(UiTheme.text());
        emptyTitleLabel.setAlignmentX(Component.CENTER_ALIGNMENT);
        box.add(emptyTitleLabel);
        box.add(Box.createVerticalStrut(6));

        emptyHintLabel = new JLabel();
        emptyHintLabel.setFont(UiTheme.font(Font.PLAIN, 13f));
        emptyHintLabel.setForeground(UiTheme.muted());
        emptyHintLabel.setHorizontalAlignment(SwingConstants.CENTER);
        emptyHintLabel.setAlignmentX(Component.CENTER_ALIGNMENT);
        box.add(emptyHintLabel);
        box.add(Box.createVerticalStrut(18));

        emptyAddButton = new JButton("Add your first download", Icons.of("plus", 16, Color.WHITE));
        emptyAddButton.setIconTextGap(7);
        UiTheme.styleAccent(emptyAddButton);
        emptyAddButton.setMargin(new Insets(10, 18, 10, 20));
        emptyAddButton.setAlignmentX(Component.CENTER_ALIGNMENT);
        emptyAddButton.addActionListener(e -> showAddDialog());
        box.add(emptyAddButton);

        panel.add(box);
        return panel;
    }

    private JPanel buildDetailsPanel() {
        JPanel panel = new JPanel(new BorderLayout(12, 0));
        panel.setBackground(UiTheme.surfaceAlt());
        panel.setBorder(BorderFactory.createCompoundBorder(
                new MatteBorder(1, 0, 0, 0, UiTheme.border()),
                new EmptyBorder(12, 16, 12, 16)));

        detailIcon = new JLabel(Icons.fileIcon("download", 38));
        panel.add(detailIcon, BorderLayout.WEST);

        JPanel text = new JPanel();
        text.setOpaque(false);
        text.setLayout(new BoxLayout(text, BoxLayout.Y_AXIS));
        detailName = new JLabel("Select a download to see details");
        detailName.setFont(UiTheme.font(Font.BOLD, 14f));
        detailName.setForeground(UiTheme.text());
        detailUrl = new JLabel(" ");
        detailUrl.setFont(UiTheme.font(Font.PLAIN, 12f));
        detailUrl.setForeground(UiTheme.muted());
        detailPath = new JLabel(" ");
        detailPath.setFont(UiTheme.font(Font.PLAIN, 12f));
        detailPath.setForeground(UiTheme.muted());
        detailName.setAlignmentX(Component.LEFT_ALIGNMENT);
        detailUrl.setAlignmentX(Component.LEFT_ALIGNMENT);
        detailPath.setAlignmentX(Component.LEFT_ALIGNMENT);
        text.add(detailName);
        text.add(Box.createVerticalStrut(2));
        text.add(detailUrl);
        text.add(Box.createVerticalStrut(2));
        text.add(detailPath);
        panel.add(text, BorderLayout.CENTER);

        JPanel meta = new JPanel();
        meta.setOpaque(false);
        meta.setLayout(new BoxLayout(meta, BoxLayout.Y_AXIS));
        meta.setPreferredSize(new Dimension(330, 56));
        detailMeta = new JLabel(" ");
        detailMeta.setFont(UiTheme.font(Font.PLAIN, 12f));
        detailMeta.setForeground(UiTheme.muted());
        detailMeta.setAlignmentX(Component.RIGHT_ALIGNMENT);
        detailMeta.setHorizontalAlignment(SwingConstants.RIGHT);
        detailChecksum = new JLabel(" ");
        detailChecksum.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        detailChecksum.setForeground(UiTheme.muted());
        detailChecksum.setAlignmentX(Component.RIGHT_ALIGNMENT);
        detailChecksum.setHorizontalAlignment(SwingConstants.RIGHT);
        meta.add(Box.createVerticalStrut(3));
        meta.add(detailMeta);
        meta.add(Box.createVerticalStrut(5));
        meta.add(detailChecksum);
        panel.add(meta, BorderLayout.EAST);
        return panel;
    }

    private JPanel buildStatusBar() {
        JPanel bar = new JPanel(new BorderLayout(12, 0));
        bar.setOpaque(false);
        bar.setBorder(new EmptyBorder(9, 4, 2, 4));

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        left.setOpaque(false);
        summaryLabel = new JLabel("0 active  ·  0 queued");
        summaryLabel.setFont(UiTheme.font(Font.BOLD, 12.5f));
        summaryLabel.setForeground(UiTheme.text());
        speedSummaryLabel = new JLabel("Idle");
        speedSummaryLabel.setFont(UiTheme.font(Font.PLAIN, 12.5f));
        speedSummaryLabel.setForeground(UiTheme.muted());
        left.add(summaryLabel);
        left.add(dotLabel());
        left.add(speedSummaryLabel);
        bar.add(left, BorderLayout.WEST);

        integrationStatusLabel = new JLabel(" ");
        integrationStatusLabel.setFont(UiTheme.font(Font.BOLD, 12.5f));
        integrationStatusLabel.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        integrationStatusLabel.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                showSettings(1);
            }
        });
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        right.setOpaque(false);
        right.add(integrationStatusLabel);
        bar.add(right, BorderLayout.EAST);
        return bar;
    }

    private static JLabel dotLabel() {
        JLabel dot = new JLabel("•");
        dot.setForeground(UiTheme.border());
        return dot;
    }

    private JMenuBar buildMenuBar() {
        int mask = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
        JMenuBar bar = new JMenuBar();

        JMenu file = new JMenu("File");
        file.setMnemonic(KeyEvent.VK_F);
        menuItem(file, "Add URL…", KeyStroke.getKeyStroke(KeyEvent.VK_N, mask), this::showAddDialog);
        menuItem(file, "Add URL from clipboard", KeyStroke.getKeyStroke(KeyEvent.VK_V, mask | InputEvent.SHIFT_DOWN_MASK),
                this::addFromClipboard);
        file.addSeparator();
        menuItem(file, "Settings…", KeyStroke.getKeyStroke(KeyEvent.VK_COMMA, mask), () -> showSettings(0));
        file.addSeparator();
        JMenuItem exit = new JMenuItem("Exit");
        exit.addActionListener(e -> exitApp());
        file.add(exit);
        bar.add(file);

        JMenu downloads = new JMenu("Downloads");
        downloads.setMnemonic(KeyEvent.VK_D);
        menuItem(downloads, "Pause / Resume", KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), this::toggleSelected);
        menuItem(downloads, "Pause all", null, this::pauseAll);
        menuItem(downloads, "Resume all", null, this::resumeAll);
        downloads.addSeparator();
        menuItem(downloads, "Retry", null, this::retrySelected);
        menuItem(downloads, "Remove…", KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), this::removeSelected);
        downloads.addSeparator();
        menuItem(downloads, "Open file", null, this::openSelectedFile);
        menuItem(downloads, "Open folder", null, this::openSelectedFolder);
        downloads.addSeparator();
        menuItem(downloads, "Copy source URL", null, this::copySelectedUrl);
        menuItem(downloads, "Copy SHA-256", null, this::copySelectedChecksum);
        bar.add(downloads);

        JMenu view = new JMenu("View");
        view.setMnemonic(KeyEvent.VK_V);
        javax.swing.JCheckBoxMenuItem light = new javax.swing.JCheckBoxMenuItem("Light theme", !UiTheme.dark());
        light.addActionListener(e -> applyThemeFromMenu("light"));
        javax.swing.JCheckBoxMenuItem dark = new javax.swing.JCheckBoxMenuItem("Dark theme", UiTheme.dark());
        dark.addActionListener(e -> applyThemeFromMenu("dark"));
        view.add(light);
        view.add(dark);
        view.addSeparator();
        menuItem(view, "Refresh", KeyStroke.getKeyStroke(KeyEvent.VK_F5, 0), this::refreshData);
        bar.add(view);

        JMenu tools = new JMenu("Tools");
        tools.setMnemonic(KeyEvent.VK_T);
        menuItem(tools, "Firefox extension setup…", null, () -> showSettings(1));
        bar.add(tools);

        JMenu help = new JMenu("Help");
        help.setMnemonic(KeyEvent.VK_H);
        menuItem(help, "About JDM", null, this::showAbout);
        bar.add(help);
        return bar;
    }

    private static void menuItem(JMenu menu, String text, KeyStroke accelerator, Runnable action) {
        JMenuItem item = new JMenuItem(text);
        if (accelerator != null) {
            item.setAccelerator(accelerator);
        }
        item.addActionListener(e -> action.run());
        menu.add(item);
    }

    private void installGlobalKeyBindings(JComponent root) {
        int mask = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
        bindGlobal(root, KeyStroke.getKeyStroke(KeyEvent.VK_N, mask), "jdm-add", this::showAddDialog);
        bindGlobal(root, KeyStroke.getKeyStroke(KeyEvent.VK_F, mask), "jdm-search", () -> {
            if (searchField != null) {
                searchField.requestFocusInWindow();
                searchField.selectAll();
            }
        });
        bindGlobal(root, KeyStroke.getKeyStroke(KeyEvent.VK_COMMA, mask), "jdm-settings", () -> showSettings(0));
        bindGlobal(root, KeyStroke.getKeyStroke(KeyEvent.VK_F5, 0), "jdm-refresh", this::refreshData);
    }

    private static void bindGlobal(JComponent root, KeyStroke key, String name, Runnable action) {
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(key, name);
        root.getActionMap().put(name, new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                action.run();
            }
        });
    }

    // ------------------------------------------------------------------ periodic refresh

    private void refreshData() {
        if (!built || table == null) {
            return;
        }
        List<DownloadSnapshot> fresh = new ArrayList<>(manager.list());
        fresh.sort(Comparator.comparingLong(DownloadSnapshot::createdAt).reversed()
                .thenComparing(DownloadSnapshot::id));
        allDownloads.clear();
        allDownloads.addAll(fresh);
        updateChipCounts();

        String selectedId = pendingSelectionId != null ? pendingSelectionId : selectedId();
        pendingSelectionId = null;
        String query = searchText == null ? "" : searchText.trim().toLowerCase(Locale.ROOT);
        List<DownloadSnapshot> filtered = new ArrayList<>();
        for (DownloadSnapshot d : allDownloads) {
            if (matchesFilter(d) && matchesSearch(d, query)) {
                filtered.add(d);
            }
        }

        updatingTable = true;
        tableModel.setDownloads(filtered);
        int restoreRow = -1;
        if (selectedId != null) {
            for (int i = 0; i < filtered.size(); i++) {
                if (filtered.get(i).id().equals(selectedId)) {
                    restoreRow = i;
                    break;
                }
            }
        }
        if (restoreRow >= 0) {
            table.setRowSelectionInterval(restoreRow, restoreRow);
        } else {
            table.clearSelection();
        }
        updatingTable = false;

        if (cardLayout != null) {
            cardLayout.show(cardPanel, filtered.isEmpty() ? "empty" : "table");
        }
        updateEmptyState(filtered.isEmpty());
        updateSelectionUi();
        updateStatusBar();
    }

    private boolean matchesFilter(DownloadSnapshot d) {
        return switch (activeFilter) {
            case "downloading" -> d.status() == DownloadStatus.DOWNLOADING;
            case "queued" -> d.status() == DownloadStatus.QUEUED;
            case "paused" -> d.status() == DownloadStatus.PAUSED;
            case "completed" -> d.status() == DownloadStatus.COMPLETED;
            case "failed" -> d.status() == DownloadStatus.FAILED;
            default -> true;
        };
    }

    private static boolean matchesSearch(DownloadSnapshot d, String query) {
        if (query.isEmpty()) {
            return true;
        }
        return contains(d.fileName(), query) || contains(d.url(), query) || contains(d.filePath(), query)
                || contains(d.directory(), query) || contains(d.error(), query)
                || contains(UiTheme.statusLabel(d.status()), query);
    }

    private static boolean contains(String value, String query) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(query);
    }

    private void updateChipCounts() {
        int downloading = 0;
        int queued = 0;
        int paused = 0;
        int completed = 0;
        int failed = 0;
        for (DownloadSnapshot d : allDownloads) {
            switch (d.status()) {
                case DOWNLOADING -> downloading++;
                case QUEUED -> queued++;
                case PAUSED -> paused++;
                case COMPLETED -> completed++;
                case FAILED -> failed++;
            }
        }
        setChip("all", "All", allDownloads.size());
        setChip("downloading", "Downloading", downloading);
        setChip("queued", "Queued", queued);
        setChip("paused", "Paused", paused);
        setChip("completed", "Completed", completed);
        setChip("failed", "Failed", failed);
    }

    private void setChip(String key, String label, int count) {
        FilterChip chip = chips.get(key);
        if (chip != null) {
            chip.setText(label + " " + count);
        }
    }

    private void updateEmptyState(boolean empty) {
        if (!empty || emptyTitleLabel == null) {
            return;
        }
        if (allDownloads.isEmpty()) {
            emptyTitleLabel.setText("No downloads yet");
            emptyHintLabel.setText("<html><div style='text-align:center; width:420px'>Add a URL above, or connect the Firefox extension to "
                    + "capture browser downloads automatically. JDM splits large files across connections, resumes after pauses "
                    + "and verifies what it saves.</div></html>");
            emptyAddButton.setText("Add your first download");
        } else {
            emptyTitleLabel.setText("Nothing matches this view");
            emptyHintLabel.setText("<html><div style='text-align:center; width:420px'>Try a different filter or clear the search box to "
                    + "see all of your downloads.</div></html>");
            emptyAddButton.setText("Add another download");
        }
    }

    private void updateStatusBar() {
        int downloading = 0;
        int queued = 0;
        int failed = 0;
        long totalSpeed = 0;
        for (DownloadSnapshot d : allDownloads) {
            if (d.status() == DownloadStatus.DOWNLOADING) {
                downloading++;
                totalSpeed += Math.max(0, d.speedBps());
            } else if (d.status() == DownloadStatus.QUEUED) {
                queued++;
            } else if (d.status() == DownloadStatus.FAILED) {
                failed++;
            }
        }
        String summary = downloading + " active  ·  " + queued + " queued";
        if (failed > 0) {
            summary += "  ·  " + failed + " failed";
        }
        summaryLabel.setText(summary);
        if (totalSpeed > 0) {
            speedSummaryLabel.setText("↓ " + Formats.speed(totalSpeed));
            speedSummaryLabel.setForeground(UiTheme.primary());
        } else {
            speedSummaryLabel.setText(allDownloads.isEmpty() ? "Ready" : "Idle");
            speedSummaryLabel.setForeground(UiTheme.muted());
        }

        ApiServer server = apiServer;
        if (server != null) {
            integrationStatusLabel.setText("● Browser bridge online  ·  127.0.0.1:" + server.port());
            integrationStatusLabel.setForeground(UiTheme.success());
            integrationStatusLabel.setToolTipText("Firefox extension API is listening. Click to view pairing settings.");
        } else if (!config.apiEnabled) {
            integrationStatusLabel.setText("○ Browser bridge disabled");
            integrationStatusLabel.setForeground(UiTheme.muted());
            integrationStatusLabel.setToolTipText("Enable browser integration in Settings. Click to configure.");
        } else {
            integrationStatusLabel.setText("● Browser bridge offline — click to configure");
            integrationStatusLabel.setForeground(UiTheme.warning());
            integrationStatusLabel.setToolTipText("Click to configure the browser integration.");
        }
    }

    // ------------------------------------------------------------------ selection-driven UI

    private String selectedId() {
        DownloadSnapshot selected = selectedSnapshot();
        return selected == null ? null : selected.id();
    }

    private DownloadSnapshot selectedSnapshot() {
        if (table == null || updatingTable) {
            return null;
        }
        int viewRow = table.getSelectedRow();
        if (viewRow < 0) {
            return null;
        }
        int modelRow = table.convertRowIndexToModel(viewRow);
        if (modelRow < 0 || modelRow >= tableModel.getRowCount()) {
            return null;
        }
        return tableModel.getDownloadAt(modelRow);
    }

    private void updateSelectionUi() {
        DownloadSnapshot selected = selectedSnapshot();
        if (pauseResumeButton == null) {
            return;
        }
        if (selected == null) {
            setActionEnabled(pauseResumeButton, false);
            setActionEnabled(retryButton, false);
            setActionEnabled(removeButton, false);
            setActionEnabled(openFileButton, false);
            setActionEnabled(openFolderButton, false);
            pauseResumeButton.setText("Pause");
            pauseResumeButton.setIcon(Icons.of("pause", 16, UiTheme.text()));
            updateDetails(null);
            return;
        }
        DownloadStatus status = selected.status();
        boolean canToggle = status == DownloadStatus.DOWNLOADING || status == DownloadStatus.QUEUED
                || status == DownloadStatus.PAUSED;
        setActionEnabled(pauseResumeButton, canToggle);
        pauseResumeButton.setText(status == DownloadStatus.PAUSED ? "Resume" : "Pause");
        pauseResumeButton.setIcon(Icons.of(status == DownloadStatus.PAUSED ? "play" : "pause", 16, UiTheme.text()));
        setActionEnabled(retryButton, status == DownloadStatus.FAILED);
        setActionEnabled(removeButton, true);
        setActionEnabled(openFileButton, status == DownloadStatus.COMPLETED
                && selected.filePath() != null && Files.exists(Paths.get(selected.filePath())));
        setActionEnabled(openFolderButton, true);
        updateDetails(selected);
    }

    private static void setActionEnabled(JButton button, boolean enabled) {
        button.setEnabled(enabled);
    }

    private void updateDetails(DownloadSnapshot d) {
        if (detailName == null) {
            return;
        }
        if (d == null) {
            detailIcon.setIcon(Icons.fileIcon("download", 38));
            detailName.setText("Select a download to see details");
            detailName.setForeground(UiTheme.text());
            detailUrl.setText("Source URL, save path and checksum appear here.");
            detailUrl.setToolTipText(null);
            detailPath.setText(" ");
            detailPath.setToolTipText(null);
            detailMeta.setText(" ");
            detailMeta.setForeground(UiTheme.muted());
            detailChecksum.setText(" ");
            detailChecksum.setToolTipText(null);
            return;
        }
        detailIcon.setIcon(Icons.fileIcon(d.fileName(), 38));
        detailName.setText(ellipsize(d.fileName(), 64));
        detailName.setForeground(UiTheme.text());
        detailName.setToolTipText(d.fileName());
        detailUrl.setText(ellipsize(d.url(), 86));
        detailUrl.setToolTipText(d.url());
        String location = d.filePath() != null ? d.filePath() : "Folder: " + d.directory();
        detailPath.setText(ellipsize(location, 86));
        detailPath.setToolTipText(location);

        detailMeta.setForeground(UiTheme.muted());
        switch (d.status()) {
            case COMPLETED -> {
                detailMeta.setText("Saved " + Formats.dateTime(d.completedAt()) + "  ·  " + Formats.bytes(d.size())
                        + "  ·  " + (d.connectionCount() <= 1 ? "single stream" : d.connectionCount() + " segments"));
                detailMeta.setToolTipText(null);
            }
            case DOWNLOADING -> {
                String pct = d.progress() >= 0 ? Formats.percent(d.progress()) + "  ·  " : "";
                detailMeta.setText(pct + Formats.bytes(d.downloaded()) + (d.size() >= 0 ? " of " + Formats.bytes(d.size()) : "")
                        + "  ·  " + (d.segments().size() <= 1 ? "1 connection" : d.segments().size() + " connections"));
                detailMeta.setToolTipText(null);
            }
            case QUEUED -> {
                detailMeta.setText("Waiting for a free slot  ·  limit " + config.maxConcurrentDownloads + " at once");
                detailMeta.setToolTipText(null);
            }
            case PAUSED -> {
                detailMeta.setText("Paused at " + Formats.percent(d.progress()) + "  ·  " + Formats.bytes(d.downloaded())
                        + (d.size() >= 0 ? " of " + Formats.bytes(d.size()) : ""));
                detailMeta.setToolTipText(null);
            }
            case FAILED -> {
                String error = d.error() == null ? "Download failed" : d.error();
                detailMeta.setText("Failed: " + ellipsize(error, 58));
                detailMeta.setForeground(UiTheme.danger());
                detailMeta.setToolTipText(error);
            }
        }
        if (d.checksumSha256() != null && !d.checksumSha256().isBlank()) {
            String checksum = "SHA-256  " + d.checksumSha256();
            detailChecksum.setText(ellipsize(checksum, 44));
            detailChecksum.setToolTipText(checksum);
        } else if (d.expectedSha256() != null) {
            detailChecksum.setText("Expecting  " + ellipsize(d.expectedSha256(), 32));
            detailChecksum.setToolTipText("Expected SHA-256: " + d.expectedSha256());
        } else {
            detailChecksum.setText(" ");
            detailChecksum.setToolTipText(null);
        }
    }

    // ------------------------------------------------------------------ actions

    private void showAddDialog() {
        if (exiting) {
            return;
        }
        AddDownloadDialog dialog = new AddDownloadDialog(this, config.downloadDirectory, ClipboardSupport.readSingleUrl());
        List<AddDownloadDialog.Request> requests = dialog.showDialog();
        if (requests.isEmpty()) {
            return;
        }
        String lastId = null;
        List<String> errors = new ArrayList<>();
        for (AddDownloadDialog.Request request : requests) {
            try {
                DownloadSnapshot added = manager.enqueue(request.url(), null, request.directory(), null, request.sha256());
                lastId = added.id();
            } catch (IllegalArgumentException | IOException e) {
                errors.add(request.url() + " — " + e.getMessage());
            }
        }
        if (lastId != null) {
            pendingSelectionId = lastId;
        }
        refreshData();
        if (!errors.isEmpty()) {
            showError("Some downloads could not be added:\n\n" + String.join("\n", errors));
        }
    }

    private void addFromClipboard() {
        String url = ClipboardSupport.readSingleUrl();
        if (url == null) {
            JOptionPane.showMessageDialog(this, "The clipboard does not contain a single http:// or https:// URL.",
                    "Add from clipboard", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        try {
            DownloadSnapshot added = manager.enqueue(url, null, null, null, null);
            pendingSelectionId = added.id();
            refreshData();
        } catch (IllegalArgumentException | IOException e) {
            showError("Could not add the URL from the clipboard: " + e.getMessage());
        }
    }

    private void toggleSelected() {
        DownloadSnapshot selected = selectedSnapshot();
        if (selected == null) {
            return;
        }
        try {
            switch (selected.status()) {
                case DOWNLOADING, QUEUED -> manager.pause(selected.id());
                case PAUSED -> manager.resume(selected.id());
                default -> {
                    return;
                }
            }
        } catch (IOException e) {
            showError("Could not change the download state: " + e.getMessage());
        }
        refreshData();
    }

    private void retrySelected() {
        DownloadSnapshot selected = selectedSnapshot();
        if (selected == null || selected.status() != DownloadStatus.FAILED) {
            return;
        }
        try {
            manager.retry(selected.id());
        } catch (IOException e) {
            showError("Could not retry the download: " + e.getMessage());
        }
        refreshData();
    }

    private void removeSelected() {
        DownloadSnapshot selected = selectedSnapshot();
        if (selected == null) {
            return;
        }
        boolean completed = selected.status() == DownloadStatus.COMPLETED;
        JPanel message = new JPanel();
        message.setOpaque(false);
        message.setLayout(new BoxLayout(message, BoxLayout.Y_AXIS));
        String headline;
        String detail;
        if (completed) {
            headline = "Remove “" + ellipsize(selected.fileName(), 50) + "” from JDM?";
            detail = "The downloaded file stays on disk unless you tick the box below.";
        } else if (selected.status() == DownloadStatus.DOWNLOADING || selected.status() == DownloadStatus.QUEUED) {
            headline = "Cancel and remove “" + ellipsize(selected.fileName(), 50) + "”?";
            detail = "The transfer stops immediately and all temporary data is deleted.";
        } else {
            headline = "Remove “" + ellipsize(selected.fileName(), 50) + "”?";
            detail = completed ? "" : "Temporary download data is deleted. This cannot be undone.";
        }
        JLabel headlineLabel = new JLabel(headline);
        headlineLabel.setFont(UiTheme.font(Font.BOLD, 13.5f));
        JLabel detailLabel = new JLabel("<html><body style='width: 380px'>" + detail + "</body></html>");
        detailLabel.setForeground(UiTheme.muted());
        message.add(headlineLabel);
        message.add(Box.createVerticalStrut(6));
        message.add(detailLabel);
        JCheckBox deleteFileBox = null;
        if (completed) {
            deleteFileBox = new JCheckBox("Also delete the downloaded file from disk");
            deleteFileBox.setOpaque(false);
            message.add(Box.createVerticalStrut(10));
            message.add(deleteFileBox);
        }
        int choice = JOptionPane.showOptionDialog(this, message, "Remove download", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.QUESTION_MESSAGE, null, new Object[] {"Remove", "Cancel"}, "Cancel");
        if (choice != 0) {
            return;
        }
        try {
            manager.remove(selected.id(), deleteFileBox != null && deleteFileBox.isSelected());
        } catch (IOException e) {
            showError("Could not remove the download: " + e.getMessage());
        }
        refreshData();
    }

    private void pauseAll() {
        try {
            manager.pauseAll();
        } catch (IOException e) {
            showError("Could not pause all downloads: " + e.getMessage());
        }
        refreshData();
    }

    private void resumeAll() {
        try {
            manager.resumeAll();
        } catch (IOException e) {
            showError("Could not resume downloads: " + e.getMessage());
        }
        refreshData();
    }

    private void openSelectedFile() {
        DownloadSnapshot selected = selectedSnapshot();
        if (selected == null || selected.filePath() == null) {
            return;
        }
        Path file = Paths.get(selected.filePath());
        if (!Files.exists(file)) {
            showError("The file no longer exists at:\n" + file);
            return;
        }
        openWithDesktop(file);
    }

    private void openSelectedFolder() {
        DownloadSnapshot selected = selectedSnapshot();
        if (selected == null) {
            return;
        }
        Path directory;
        if (selected.filePath() != null) {
            Path parent = Paths.get(selected.filePath()).toAbsolutePath().getParent();
            directory = parent != null ? parent : Paths.get(selected.directory());
        } else {
            directory = Paths.get(selected.directory());
        }
        if (!Files.isDirectory(directory)) {
            showError("The folder does not exist yet:\n" + directory);
            return;
        }
        openWithDesktop(directory);
    }

    private void openWithDesktop(Path path) {
        if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
            showError("Desktop opening is not supported in this environment.\n\nPath: " + path);
            return;
        }
        try {
            Desktop.getDesktop().open(path.toFile());
        } catch (IOException | UnsupportedOperationException e) {
            showError("Could not open:\n" + path + "\n\n" + e.getMessage());
        }
    }

    private void copySelectedUrl() {
        DownloadSnapshot selected = selectedSnapshot();
        if (selected != null) {
            ClipboardSupport.writeText(selected.url());
        }
    }

    private void copySelectedChecksum() {
        DownloadSnapshot selected = selectedSnapshot();
        if (selected != null && selected.checksumSha256() != null) {
            ClipboardSupport.writeText(selected.checksumSha256());
        }
    }

    private void showSettings(int tab) {
        if (exiting) {
            return;
        }
        SettingsDialog dialog = new SettingsDialog(this, config, apiServer != null, apiError, tab, this::applySettings);
        dialog.setVisible(true);
    }

    private String applySettings(AppConfig draft) {
        AppConfig previous = config;
        boolean themeChanged = !previous.theme.equalsIgnoreCase(draft.theme);
        boolean apiSettingsChanged = previous.apiEnabled != draft.apiEnabled
                || previous.apiPort != draft.apiPort || !previous.apiToken.equals(draft.apiToken);

        ApiServer running = apiServer;
        ApiServer fresh = running;
        ApiServer createdFresh = null;
        boolean rotateTokenInPlace = false;
        if (apiSettingsChanged) {
            boolean sameListeningPort = running != null && previous.apiEnabled && draft.apiEnabled
                    && previous.apiPort == draft.apiPort;
            if (!draft.apiEnabled) {
                fresh = null;
            } else if (sameListeningPort) {
                // Only the token can differ here: rotate it on the existing socket instead of
                // trying to bind the same port a second time.
                rotateTokenInPlace = true;
            } else {
                try {
                    createdFresh = new ApiServer(manager, draft.apiToken, draft.apiPort);
                    fresh = createdFresh;
                } catch (IOException e) {
                    String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    return "Could not start browser integration on 127.0.0.1:" + draft.apiPort + " (" + detail
                            + "). Is another application using that port?";
                }
            }
        }

        AppConfig applied;
        try {
            applied = manager.updateConfig(draft);
            applied.save(paths.configFile());
        } catch (IOException e) {
            manager.updateConfig(previous);
            if (createdFresh != null) {
                createdFresh.close();
            }
            return "Could not save settings: " + e.getMessage();
        }
        config = applied;
        if (apiSettingsChanged) {
            if (rotateTokenInPlace) {
                running.updateToken(applied.apiToken);
            } else {
                apiServer = fresh;
                apiError = null;
                if (running != null && running != fresh) {
                    running.close();
                }
            }
        }
        if (!previous.clipboardMonitor && applied.clipboardMonitor) {
            lastClipboardUrl = null;
        }
        if (themeChanged) {
            switchThemeAndRebuild(applied.theme);
        } else {
            refreshData();
        }
        return null;
    }

    private void applyThemeFromMenu(String theme) {
        AppConfig draft = config.copy();
        if (theme.equals(draft.theme)) {
            return;
        }
        draft.theme = theme;
        String error = applySettings(draft);
        if (error != null) {
            showError(error);
        }
    }

    private void showAbout() {
        Image image = Icons.appImage(64);
        JPanel panel = new JPanel(new BorderLayout(14, 0));
        panel.setOpaque(false);
        if (image != null) {
            panel.add(new JLabel(new ImageIcon(image)), BorderLayout.WEST);
        }
        JLabel text = new JLabel("<html><body style='width: 340px'>"
                + "<b style='font-size:12pt'>JDM — Java Download Manager</b><br>Version " + JdmInfo.VERSION + "<br><br>"
                + "A local-first, resumable, multi-segment download manager with a Firefox browser bridge.<br><br>"
                + "Licensed under the MIT License.<br>Built with Java 21, Swing and FlatLaf."
                + "</body></html>");
        panel.add(text, BorderLayout.CENTER);
        JOptionPane.showMessageDialog(this, panel, "About JDM", JOptionPane.PLAIN_MESSAGE);
    }

    private void showError(String message) {
        JOptionPane.showMessageDialog(this, message, "JDM", JOptionPane.ERROR_MESSAGE);
    }

    // ------------------------------------------------------------------ clipboard, tray, lifecycle

    private void pollClipboard() {
        if (exiting || !config.clipboardMonitor) {
            return;
        }
        String url = ClipboardSupport.readSingleUrl();
        if (url == null || url.equals(lastClipboardUrl)) {
            return;
        }
        lastClipboardUrl = url;
        for (DownloadSnapshot d : manager.list()) {
            if (d.url().equals(url)) {
                return;
            }
        }
        try {
            DownloadSnapshot added = manager.enqueue(url, null, null, null, null);
            pendingSelectionId = added.id();
            refreshData();
            showTrayMessage("Added from clipboard", ellipsize(added.fileName(), 70) + " was added to JDM.",
                    TrayIcon.MessageType.INFO);
        } catch (IllegalArgumentException | IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Could not add clipboard URL " + url, e);
        }
    }

    private void setupTray() {
        if (!SystemTray.isSupported()) {
            return;
        }
        try {
            Image image = Icons.appImage(128);
            if (image == null) {
                return;
            }
            java.awt.PopupMenu popup = new java.awt.PopupMenu();
            java.awt.MenuItem open = new java.awt.MenuItem("Open JDM");
            open.addActionListener(e -> showFromTray());
            java.awt.MenuItem pause = new java.awt.MenuItem("Pause all");
            pause.addActionListener(e -> SwingUtilities.invokeLater(this::pauseAll));
            java.awt.MenuItem resume = new java.awt.MenuItem("Resume all");
            resume.addActionListener(e -> SwingUtilities.invokeLater(this::resumeAll));
            java.awt.MenuItem exit = new java.awt.MenuItem("Exit");
            exit.addActionListener(e -> SwingUtilities.invokeLater(this::exitApp));
            popup.add(open);
            popup.addSeparator();
            popup.add(pause);
            popup.add(resume);
            popup.addSeparator();
            popup.add(exit);
            TrayIcon icon = new TrayIcon(image, "JDM — Java Download Manager", popup);
            icon.setImageAutoSize(true);
            icon.addActionListener(e -> showFromTray());
            SystemTray.getSystemTray().add(icon);
            trayIcon = icon;
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING, "System tray is unavailable", e);
            trayIcon = null;
        }
    }

    private void showFromTray() {
        SwingUtilities.invokeLater(() -> {
            setVisible(true);
            int state = getExtendedState();
            if ((state & ICONIFIED) != 0) {
                setExtendedState(state & ~ICONIFIED);
            }
            toFront();
            requestFocus();
        });
    }

    private void showTrayMessage(String title, String message, TrayIcon.MessageType type) {
        SwingUtilities.invokeLater(() -> {
            TrayIcon icon = trayIcon;
            if (icon != null && config.notifications) {
                icon.displayMessage(title, message, type);
            }
        });
    }

    private void onWindowClosing() {
        if (!exiting && config.minimizeToTray && trayIcon != null) {
            setVisible(false);
            if (!trayNoticeShown) {
                trayNoticeShown = true;
                trayIcon.displayMessage("JDM is still running",
                        "Downloads continue in the background. Use the tray icon to reopen or exit JDM.",
                        TrayIcon.MessageType.INFO);
            }
            return;
        }
        exitApp();
    }

    private void exitApp() {
        if (exiting) {
            return;
        }
        exiting = true;
        refreshTimer.stop();
        clipboardTimer.stop();
        manager.removeListener(downloadListener);
        ApiServer server = apiServer;
        apiServer = null;
        if (server != null) {
            server.close();
        }
        try {
            manager.shutdown();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Error while shutting down downloads", e);
        }
        TrayIcon icon = trayIcon;
        trayIcon = null;
        if (icon != null) {
            try {
                SystemTray.getSystemTray().remove(icon);
            } catch (RuntimeException ignored) {
                // Tray may already be gone during logout.
            }
        }
        dispose();
        System.exit(0);
    }

    // ------------------------------------------------------------------ formatting helpers

    static String ellipsize(String value, int maxLength) {
        if (value == null) {
            return "";
        }
        String singleLine = value.replace('\n', ' ').replace('\r', ' ').trim();
        if (singleLine.length() <= maxLength) {
            return singleLine;
        }
        return singleLine.substring(0, Math.max(0, maxLength - 1)).stripTrailing() + "…";
    }

    private static String hostOf(String url) {
        try {
            String host = URI.create(url).getHost();
            return host == null ? url : host;
        } catch (RuntimeException e) {
            return url;
        }
    }

    private static String folderName(String filePath) {
        if (filePath == null || filePath.isBlank()) {
            return "";
        }
        try {
            Path parent = Paths.get(filePath).getParent();
            if (parent == null) {
                return "";
            }
            Path name = parent.getFileName();
            return name == null ? parent.toString() : name.toString();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static String shortcutLabel(int keyCode) {
        return "Ctrl+" + KeyEvent.getKeyText(keyCode);
    }

    // ------------------------------------------------------------------ components

    private final class FilterChip extends JToggleButton {
        FilterChip(String text) {
            super(text);
            setContentAreaFilled(false);
            setFocusPainted(false);
            setBorderPainted(false);
            setOpaque(false);
            setFont(UiTheme.font(Font.BOLD, 12.5f));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setBorder(new EmptyBorder(7, 13, 7, 13));
            setFocusable(false);
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                if (isSelected()) {
                    g2.setColor(UiTheme.primaryStrong());
                } else if (getModel().isRollover()) {
                    g2.setColor(UiTheme.primarySoft());
                } else {
                    g2.setColor(UiTheme.slateSoft());
                }
                g2.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), 30, 30));
            } finally {
                g2.dispose();
            }
            setForeground(isSelected() ? Color.WHITE : UiTheme.text());
            super.paintComponent(g);
        }
    }

    private static final class HeaderRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected, boolean hasFocus,
                                                       int row, int column) {
            super.getTableCellRendererComponent(table, value, false, false, row, column);
            setOpaque(true);
            setBackground(table.getBackground());
            setForeground(UiTheme.muted());
            setFont(UiTheme.font(Font.BOLD, 12f));
            setHorizontalAlignment(SwingConstants.LEFT);
            setBorder(BorderFactory.createCompoundBorder(
                    new MatteBorder(0, 0, 1, 0, UiTheme.border()),
                    new EmptyBorder(0, 14, 0, 10)));
            return this;
        }
    }

    private static final class TextCellRenderer extends DefaultTableCellRenderer {
        private final int alignment;
        private final boolean accent;

        TextCellRenderer(int alignment, boolean accent) {
            this.alignment = alignment;
            this.accent = accent;
        }

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected, boolean hasFocus,
                                                       int row, int column) {
            super.getTableCellRendererComponent(table, value, isSelected, false, row, column);
            setHorizontalAlignment(alignment);
            setBorder(new EmptyBorder(0, 12, 0, 14));
            setFont(UiTheme.font(Font.PLAIN, 13f));
            Color bg = isSelected ? table.getSelectionBackground() : table.getBackground();
            setBackground(bg);
            Color fg = isSelected ? table.getSelectionForeground() : (accent ? UiTheme.muted() : UiTheme.text());
            setForeground(fg);
            return this;
        }
    }

    private static final class FileCellRenderer extends JPanel implements TableCellRenderer {
        private final JLabel icon = new JLabel();
        private final JLabel name = new JLabel();
        private final JLabel sub = new JLabel();

        FileCellRenderer() {
            super(new BorderLayout(12, 0));
            setOpaque(true);
            setBorder(new EmptyBorder(8, 14, 8, 8));
            add(icon, BorderLayout.WEST);
            JPanel text = new JPanel(new GridLayout(2, 1, 0, 0));
            text.setOpaque(false);
            name.setFont(UiTheme.font(Font.BOLD, 13f));
            sub.setFont(UiTheme.font(Font.PLAIN, 11.5f));
            name.setVerticalAlignment(SwingConstants.BOTTOM);
            sub.setVerticalAlignment(SwingConstants.TOP);
            text.add(name);
            text.add(sub);
            add(text, BorderLayout.CENTER);
        }

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected, boolean hasFocus,
                                                       int row, int column) {
            DownloadSnapshot d = (DownloadSnapshot) value;
            Color bg = isSelected ? table.getSelectionBackground() : table.getBackground();
            setBackground(bg);
            icon.setIcon(Icons.fileIcon(d.fileName(), 36));
            name.setForeground(isSelected ? table.getSelectionForeground() : UiTheme.text());
            name.setText(ellipsize(d.fileName(), 58));
            String secondary;
            Color subColor;
            if (d.status() == DownloadStatus.FAILED && d.error() != null && !d.error().isBlank()) {
                secondary = "Failed: " + ellipsize(d.error(), 64);
                subColor = isSelected ? table.getSelectionForeground() : UiTheme.danger();
            } else if (d.status() == DownloadStatus.COMPLETED) {
                secondary = hostOf(d.url()) + "  ·  completed " + Formats.dateTime(d.completedAt());
                subColor = isSelected ? table.getSelectionForeground() : UiTheme.muted();
            } else if (d.status() == DownloadStatus.PAUSED) {
                secondary = hostOf(d.url()) + "  ·  paused at " + Formats.percent(d.progress()) + "  ·  ready to resume";
                subColor = isSelected ? table.getSelectionForeground() : UiTheme.muted();
            } else if (d.status() == DownloadStatus.QUEUED) {
                secondary = hostOf(d.url()) + "  ·  waiting in queue";
                subColor = isSelected ? table.getSelectionForeground() : UiTheme.muted();
            } else {
                String connections = d.segments().size() > 1
                        ? d.segments().size() + " connections" : "1 connection";
                String folder = folderName(d.filePath() != null ? d.filePath() : d.directory());
                secondary = hostOf(d.url()) + "  ·  " + connections + (folder.isEmpty() ? "" : "  ·  " + folder);
                subColor = isSelected ? table.getSelectionForeground() : UiTheme.muted();
            }
            sub.setText(ellipsize(secondary, 70));
            sub.setForeground(subColor);
            String tooltip = d.url() + (d.error() != null ? "\n" + d.error() : "");
            setToolTipText(tooltip);
            return this;
        }
    }

    private static final class ProgressRenderer extends JPanel implements TableCellRenderer {
        private DownloadSnapshot snapshot;
        private boolean selected;
        private Color tableBackground = Color.WHITE;
        private Color tableForeground = Color.BLACK;
        private Color selectionBackground = Color.BLUE;
        private Color selectionForeground = Color.WHITE;

        ProgressRenderer() {
            setOpaque(true);
        }

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected, boolean hasFocus,
                                                       int row, int column) {
            this.snapshot = ((DownloadSnapshot) table.getValueAt(row, DownloadTableModel.COL_FILE));
            this.selected = isSelected;
            this.tableBackground = table.getBackground();
            this.tableForeground = table.getForeground();
            this.selectionBackground = table.getSelectionBackground();
            this.selectionForeground = table.getSelectionForeground();
            return this;
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g2.setColor(selected ? selectionBackground : tableBackground);
                g2.fillRect(0, 0, getWidth(), getHeight());
                if (snapshot == null) {
                    return;
                }
                int x = 14;
                int right = 12;
                int textWidth = 46;
                int barWidth = Math.max(24, getWidth() - x - right - textWidth - 8);
                int barHeight = 8;
                int barY = (getHeight() - barHeight) / 2;
                g2.setColor(UiTheme.track());
                g2.fillRoundRect(x, barY, barWidth, barHeight, barHeight, barHeight);

                double progress = snapshot.progress();
                Color fillColor = switch (snapshot.status()) {
                    case COMPLETED -> UiTheme.success();
                    case FAILED -> UiTheme.danger();
                    case PAUSED -> UiTheme.warning();
                    default -> UiTheme.primary();
                };
                double fraction;
                if (progress < 0) {
                    // Unknown total size: only an actively streaming download shows indeterminate activity.
                    fraction = snapshot.status() == DownloadStatus.DOWNLOADING ? 0.32 : 0.0;
                } else {
                    fraction = Math.max(0, Math.min(1, progress));
                }
                int fillWidth = (int) Math.round(barWidth * fraction);
                if (fraction > 0) {
                    fillWidth = Math.max(barHeight, fillWidth);
                }
                if (fillWidth > 0) {
                    g2.setColor(fillColor);
                    g2.fillRoundRect(x, barY, Math.min(barWidth, fillWidth), barHeight, barHeight, barHeight);
                }

                String text;
                if (snapshot.status() == DownloadStatus.COMPLETED) {
                    text = "100%";
                } else if (progress < 0) {
                    text = snapshot.status() == DownloadStatus.DOWNLOADING ? "…" : "—";
                } else {
                    text = Formats.percent(progress);
                }
                g2.setFont(UiTheme.font(Font.BOLD, 12f));
                g2.setColor(selected ? selectionForeground : tableForeground);
                int textX = x + barWidth + 8;
                int textBaseline = (getHeight() - g2.getFontMetrics().getHeight()) / 2 + g2.getFontMetrics().getAscent();
                g2.drawString(text, textX, textBaseline);
            } finally {
                g2.dispose();
            }
        }
    }

    private static final class StatusRenderer extends JPanel implements TableCellRenderer {
        private DownloadSnapshot snapshot;
        private boolean selected;
        private Color tableBackground = Color.WHITE;
        private Color selectionBackground = Color.BLUE;

        StatusRenderer() {
            setOpaque(true);
        }

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected, boolean hasFocus,
                                                       int row, int column) {
            this.snapshot = ((DownloadSnapshot) table.getValueAt(row, DownloadTableModel.COL_FILE));
            this.selected = isSelected;
            this.tableBackground = table.getBackground();
            this.selectionBackground = table.getSelectionBackground();
            setToolTipText(snapshot.error());
            return this;
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g2.setColor(selected ? selectionBackground : tableBackground);
                g2.fillRect(0, 0, getWidth(), getHeight());
                if (snapshot == null) {
                    return;
                }
                DownloadStatus status = snapshot.status();
                Color strong = UiTheme.statusColor(status);
                Color soft = UiTheme.statusSoft(status);
                String label = UiTheme.statusLabel(status);
                g2.setFont(UiTheme.font(Font.BOLD, 12f));
                FontMetrics fm = g2.getFontMetrics();
                int dot = 7;
                int gap = 6;
                int padX = 10;
                int badgeHeight = 26;
                int badgeWidth = padX + dot + gap + fm.stringWidth(label) + padX;
                int badgeX = 12;
                int badgeY = (getHeight() - badgeHeight) / 2;
                g2.setColor(soft);
                g2.fillRoundRect(badgeX, badgeY, badgeWidth, badgeHeight, badgeHeight, badgeHeight);
                g2.setColor(strong);
                g2.fillOval(badgeX + padX, badgeY + (badgeHeight - dot) / 2, dot, dot);
                g2.drawString(label, badgeX + padX + dot + gap, badgeY + (badgeHeight - fm.getHeight()) / 2 + fm.getAscent());
            } finally {
                g2.dispose();
            }
        }
    }
}
