package dev.jdm.ui;

import com.formdev.flatlaf.FlatClientProperties;
import dev.jdm.core.AppConfig;
import dev.jdm.util.PairingCode;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Window;
import java.awt.event.KeyEvent;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTabbedPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.SpinnerNumberModel;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

/** Tabbed settings dialog for general behaviour and browser-integration pairing. */
final class SettingsDialog extends JDialog {
    interface Applier {
        /** Applies the settings and returns null on success or a human-readable error message. */
        String apply(AppConfig updated);
    }

    private final AppConfig original;
    private final Applier applier;
    private final boolean apiRunning;
    private final String startupError;

    private final JTextField directoryField = new JTextField(36);
    private final JSpinner connectionsSpinner;
    private final JSpinner concurrentSpinner;
    private final JSpinner speedSpinner;
    private final JCheckBox autoResumeBox = new JCheckBox("Resume unfinished downloads when JDM starts");
    private final JCheckBox clipboardBox = new JCheckBox("Monitor the clipboard for download links");
    private final JCheckBox trayBox = new JCheckBox("Minimize to the system tray when closing the window");
    private final JCheckBox notificationsBox = new JCheckBox("Show desktop notifications when downloads finish or fail");
    private final JComboBox<String> themeCombo = new JComboBox<>(new String[] {"Light", "Dark"});

    private final JLabel integrationStatus = new JLabel();
    private final JCheckBox apiEnabledBox = new JCheckBox("Enable browser integration (localhost API)");
    private final JSpinner portSpinner;
    private final JTextField tokenField = new JTextField(32);
    private final JTextArea pairingArea = new JTextArea(2, 40);
    private final JButton regenerateButton = new JButton("Regenerate token");
    private final JButton copyTokenButton = new JButton("Copy token");
    private final JButton copyPairingButton = new JButton("Copy pairing code");
    private final JLabel errorLabel = new JLabel(" ");
    private String token;

    SettingsDialog(Window owner, AppConfig config, boolean apiRunning, String startupError, int selectedTab,
                   Applier applier) {
        super(owner, "JDM Settings", ModalityType.APPLICATION_MODAL);
        this.original = config.copy();
        this.applier = applier;
        this.apiRunning = apiRunning;
        this.startupError = startupError;
        this.token = config.apiToken;

        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setResizable(false);

        connectionsSpinner = new JSpinner(new SpinnerNumberModel(config.connectionsPerDownload, 1, 16, 1));
        concurrentSpinner = new JSpinner(new SpinnerNumberModel(config.maxConcurrentDownloads, 1, 10, 1));
        long speedModel = Math.min(config.speedLimitKbps, 10_000_000L);
        speedSpinner = new JSpinner(new SpinnerNumberModel(speedModel, 0L, 10_000_000L, 64L));
        portSpinner = new JSpinner(new SpinnerNumberModel(config.apiPort, 1, 65535, 1));

        JTabbedPane tabs = new JTabbedPane();
        tabs.putClientProperty(FlatClientProperties.TABBED_PANE_TAB_TYPE, FlatClientProperties.TABBED_PANE_TAB_TYPE_UNDERLINED);
        tabs.putClientProperty(FlatClientProperties.TABBED_PANE_SHOW_CONTENT_SEPARATOR, false);
        tabs.addTab("General", buildGeneralTab());
        tabs.addTab("Browser integration", buildIntegrationTab());
        tabs.setBorder(new EmptyBorder(8, 16, 0, 16));

        errorLabel.setFont(UiTheme.font(Font.BOLD, 12.5f));
        errorLabel.setForeground(UiTheme.danger());

        JPanel footer = new JPanel(new BorderLayout(12, 0));
        footer.setBorder(new EmptyBorder(10, 24, 18, 24));
        footer.setOpaque(false);
        footer.add(errorLabel, BorderLayout.CENTER);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.setOpaque(false);
        JButton cancel = new JButton("Cancel");
        cancel.setFocusable(false);
        cancel.addActionListener(e -> dispose());
        JButton save = new JButton("Save changes");
        UiTheme.styleAccent(save);
        save.addActionListener(e -> save());
        buttons.add(cancel);
        buttons.add(save);
        footer.add(buttons, BorderLayout.EAST);

        JPanel root = new JPanel(new BorderLayout());
        root.setBorder(new EmptyBorder(14, 0, 0, 0));
        root.add(tabs, BorderLayout.CENTER);
        root.add(footer, BorderLayout.SOUTH);
        setContentPane(root);
        getRootPane().setDefaultButton(save);
        getRootPane().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                .put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "close-dialog");
        getRootPane().getActionMap().put("close-dialog", new AbstractAction() {
            @Override
            public void actionPerformed(java.awt.event.ActionEvent e) {
                dispose();
            }
        });
        tabs.setSelectedIndex(Math.max(0, Math.min(1, selectedTab)));

        populateFields();
        wireIntegrationPreview();
        setMinimumSize(new Dimension(700, 640));
        pack();
        setLocationRelativeTo(owner);
    }

    private void populateFields() {
        directoryField.setText(original.downloadDirectory);
        directoryField.putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, "Folder for new downloads");
        directoryField.putClientProperty(FlatClientProperties.TEXT_FIELD_SHOW_CLEAR_BUTTON, true);
        autoResumeBox.setSelected(original.autoResume);
        clipboardBox.setSelected(original.clipboardMonitor);
        trayBox.setSelected(original.minimizeToTray);
        notificationsBox.setSelected(original.notifications);
        themeCombo.setSelectedIndex("dark".equalsIgnoreCase(original.theme) ? 1 : 0);
        apiEnabledBox.setSelected(original.apiEnabled);
        portSpinner.setValue(original.apiPort);
        tokenField.setText(token);
        tokenField.setEditable(false);
        tokenField.setBackground(UiTheme.surfaceAlt());
        tokenField.setForeground(UiTheme.text());
        tokenField.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        tokenField.setToolTipText("Generated automatically. Regenerate to revoke old pairings.");
        pairingArea.setEditable(false);
        pairingArea.setLineWrap(true);
        pairingArea.setWrapStyleWord(true);
        pairingArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        pairingArea.setRows(2);
        pairingArea.setBackground(UiTheme.surfaceAlt());
        pairingArea.setForeground(UiTheme.text());
        pairingArea.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(UiTheme.border()),
                new EmptyBorder(8, 10, 8, 10)));
    }

    private JPanel buildGeneralTab() {
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBorder(new EmptyBorder(20, 8, 16, 8));
        panel.setOpaque(false);

        panel.add(fieldLabel("Download folder"));
        panel.add(Box.createVerticalStrut(6));
        JPanel dirRow = new JPanel(new BorderLayout(8, 0));
        dirRow.setOpaque(false);
        dirRow.add(directoryField, BorderLayout.CENTER);
        JButton browse = new JButton("Browse…");
        browse.setFocusable(false);
        browse.addActionListener(e -> chooseDirectory());
        dirRow.add(browse, BorderLayout.EAST);
        dirRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        dirRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        panel.add(dirRow);
        panel.add(Box.createVerticalStrut(6));
        panel.add(hint("New downloads are saved here unless you pick another folder in the Add dialog."));
        panel.add(Box.createVerticalStrut(18));

        JPanel performance = new JPanel(new GridBagLayout());
        performance.setOpaque(false);
        performance.setAlignmentX(Component.LEFT_ALIGNMENT);
        performance.setMaximumSize(new Dimension(Integer.MAX_VALUE, 100));
        GridBagConstraints gc = new GridBagConstraints();
        gc.gridy = 0;
        gc.anchor = GridBagConstraints.WEST;
        gc.insets = new Insets(0, 0, 6, 24);
        gc.gridx = 0;
        performance.add(fieldLabel("Connections per download"), gc);
        gc.gridx = 1;
        gc.insets = new Insets(0, 0, 6, 0);
        performance.add(fieldLabel("Maximum concurrent downloads"), gc);
        gc.gridy = 1;
        gc.gridx = 0;
        gc.insets = new Insets(0, 0, 0, 24);
        connectionsSpinner.setPreferredSize(new Dimension(110, 34));
        performance.add(connectionsSpinner, gc);
        gc.gridx = 1;
        gc.insets = new Insets(0, 0, 0, 0);
        concurrentSpinner.setPreferredSize(new Dimension(110, 34));
        performance.add(concurrentSpinner, gc);
        panel.add(performance);
        panel.add(Box.createVerticalStrut(6));
        panel.add(hint("Segment-capable servers use parallel range requests per download; the queue runs up to the concurrent limit."));
        panel.add(Box.createVerticalStrut(18));

        panel.add(fieldLabel("Global speed limit (KB/s)"));
        panel.add(Box.createVerticalStrut(6));
        speedSpinner.setPreferredSize(new Dimension(140, 34));
        speedSpinner.setMaximumSize(new Dimension(140, 34));
        speedSpinner.setAlignmentX(Component.LEFT_ALIGNMENT);
        panel.add(speedSpinner);
        panel.add(Box.createVerticalStrut(6));
        panel.add(hint("0 means unlimited. A limit of e.g. 2048 caps JDM at about 2 MB/s overall."));
        panel.add(Box.createVerticalStrut(20));

        for (JCheckBox box : new JCheckBox[] {autoResumeBox, clipboardBox, trayBox, notificationsBox}) {
            box.setOpaque(false);
            box.setFont(UiTheme.font(Font.PLAIN, 13f));
            box.setForeground(UiTheme.text());
            box.setAlignmentX(Component.LEFT_ALIGNMENT);
            box.setBorder(new EmptyBorder(4, 0, 4, 0));
            panel.add(box);
        }
        panel.add(Box.createVerticalStrut(12));

        JPanel themeRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        themeRow.setOpaque(false);
        themeRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel themeLabel = fieldLabel("Appearance");
        themeLabel.setBorder(new EmptyBorder(0, 0, 0, 14));
        themeRow.add(themeLabel);
        themeCombo.setPreferredSize(new Dimension(150, 34));
        themeCombo.setFocusable(false);
        themeRow.add(themeCombo);
        panel.add(themeRow);
        return panel;
    }

    private JPanel buildIntegrationTab() {
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBorder(new EmptyBorder(20, 8, 16, 8));
        panel.setOpaque(false);

        integrationStatus.setFont(UiTheme.font(Font.BOLD, 13f));
        integrationStatus.setAlignmentX(Component.LEFT_ALIGNMENT);
        integrationStatus.setBorder(new EmptyBorder(0, 0, 14, 0));
        updateIntegrationStatus();
        panel.add(integrationStatus);

        apiEnabledBox.setOpaque(false);
        apiEnabledBox.setFont(UiTheme.font(Font.BOLD, 13f));
        apiEnabledBox.setForeground(UiTheme.text());
        apiEnabledBox.setAlignmentX(Component.LEFT_ALIGNMENT);
        panel.add(apiEnabledBox);
        panel.add(Box.createVerticalStrut(6));
        panel.add(hint("JDM listens only on 127.0.0.1. Every request must present the token below."));
        panel.add(Box.createVerticalStrut(16));

        JPanel portRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        portRow.setOpaque(false);
        portRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel portLabel = fieldLabel("Port");
        portLabel.setBorder(new EmptyBorder(0, 0, 0, 14));
        portRow.add(portLabel);
        portSpinner.setPreferredSize(new Dimension(110, 34));
        portRow.add(portSpinner);
        portRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        panel.add(portRow);
        panel.add(Box.createVerticalStrut(14));

        panel.add(fieldLabel("API token"));
        panel.add(Box.createVerticalStrut(6));
        JPanel tokenRow = new JPanel(new BorderLayout(8, 0));
        tokenRow.setOpaque(false);
        tokenRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        tokenRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        tokenRow.add(tokenField, BorderLayout.CENTER);
        JPanel tokenButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        tokenButtons.setOpaque(false);
        regenerateButton.setFocusable(false);
        copyTokenButton.setFocusable(false);
        tokenButtons.add(copyTokenButton);
        tokenButtons.add(regenerateButton);
        tokenRow.add(tokenButtons, BorderLayout.EAST);
        panel.add(tokenRow);
        panel.add(Box.createVerticalStrut(14));

        panel.add(fieldLabel("Pairing code"));
        panel.add(Box.createVerticalStrut(6));
        JPanel pairingRow = new JPanel(new BorderLayout(8, 0));
        pairingRow.setOpaque(false);
        pairingRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        pairingRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 76));
        JScrollPane pairingScroll = new JScrollPane(pairingArea);
        pairingScroll.setBorder(BorderFactory.createEmptyBorder());
        pairingScroll.setPreferredSize(new Dimension(420, 62));
        pairingRow.add(pairingScroll, BorderLayout.CENTER);
        copyPairingButton.setFocusable(false);
        JPanel copyWrap = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
        copyWrap.setOpaque(false);
        copyWrap.add(copyPairingButton);
        pairingRow.add(copyWrap, BorderLayout.EAST);
        panel.add(pairingRow);
        panel.add(Box.createVerticalStrut(8));
        panel.add(hint("Paste this code into the JDM Firefox extension's Options page to connect it."));
        panel.add(Box.createVerticalStrut(16));

        JTextArea instructions = new JTextArea("""
                Firefox setup
                1. Open about:debugging#/runtime/this-firefox in Firefox.
                2. Click “Load Temporary Add-on…” and choose extension/manifest.json from the JDM folder or unpacked release archive.
                3. Open the JDM extension's Options page, paste the pairing code, and save.
                4. Automatic capture is on by default. If JDM is offline, Firefox keeps the original download.

                The extension also adds “Download with JDM” to link context menus and a toolbar popup for manual handoff.""");
        instructions.setEditable(false);
        instructions.setOpaque(false);
        instructions.setLineWrap(true);
        instructions.setWrapStyleWord(true);
        instructions.setFont(UiTheme.font(Font.PLAIN, 12.5f));
        instructions.setForeground(UiTheme.muted());
        instructions.setBorder(null);
        instructions.setAlignmentX(Component.LEFT_ALIGNMENT);
        instructions.setMaximumSize(new Dimension(Integer.MAX_VALUE, 170));
        panel.add(instructions);
        return panel;
    }

    private void wireIntegrationPreview() {
        apiEnabledBox.addActionListener(e -> updateIntegrationControls());
        portSpinner.addChangeListener(e -> updatePairingPreview());
        tokenField.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                updatePairingPreview();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                updatePairingPreview();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                updatePairingPreview();
            }
        });
        regenerateButton.addActionListener(e -> {
            token = AppConfig.generateToken();
            tokenField.setText(token);
            updatePairingPreview();
        });
        copyTokenButton.addActionListener(e -> {
            ClipboardSupport.writeText(token);
            copyTokenButton.setText("Copied!");
        });
        copyPairingButton.addActionListener(e -> {
            ClipboardSupport.writeText(pairingArea.getText());
            copyPairingButton.setText("Copied!");
        });
        updateIntegrationControls();
    }

    private void updateIntegrationControls() {
        boolean enabled = apiEnabledBox.isSelected();
        portSpinner.setEnabled(enabled);
        tokenField.setEnabled(enabled);
        regenerateButton.setEnabled(enabled);
        copyTokenButton.setEnabled(enabled);
        copyPairingButton.setEnabled(enabled);
        pairingArea.setEnabled(enabled);
        updatePairingPreview();
    }

    private void updatePairingPreview() {
        if (!apiEnabledBox.isSelected()) {
            pairingArea.setText("Browser integration is disabled.");
            return;
        }
        try {
            int port = (Integer) portSpinner.getValue();
            pairingArea.setText(PairingCode.encode(port, token));
            pairingArea.setCaretPosition(0);
        } catch (RuntimeException e) {
            pairingArea.setText("Pairing code unavailable");
        }
    }

    private void updateIntegrationStatus() {
        if (!original.apiEnabled) {
            integrationStatus.setText("● Offline — browser integration is disabled");
            integrationStatus.setForeground(UiTheme.muted());
        } else if (apiRunning) {
            integrationStatus.setText("● Online — listening on 127.0.0.1:" + original.apiPort);
            integrationStatus.setForeground(UiTheme.success());
        } else {
            String detail = startupError == null || startupError.isBlank() ? "API server not running" : startupError;
            integrationStatus.setText("● Offline — " + detail);
            integrationStatus.setForeground(UiTheme.warning());
        }
    }

    private void chooseDirectory() {
        JFileChooser chooser = new JFileChooser();
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setDialogTitle("Choose default download folder");
        chooser.setAcceptAllFileFilterUsed(false);
        Path current = safePath(directoryField.getText().trim());
        if (current != null && Files.isDirectory(current)) {
            chooser.setCurrentDirectory(current.toFile());
        }
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            File selected = chooser.getSelectedFile();
            if (selected != null) {
                directoryField.setText(selected.getAbsolutePath());
            }
        }
    }

    private static Path safePath(String text) {
        try {
            return text == null || text.isBlank() ? null : Paths.get(text);
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private void save() {
        String directory = directoryField.getText().trim();
        if (directory.isEmpty()) {
            showError("Choose a download folder.");
            return;
        }
        Path path = safePath(directory);
        if (path == null) {
            showError("The download folder is not a valid path.");
            return;
        }
        path = path.toAbsolutePath().normalize();
        if (Files.exists(path) && !Files.isDirectory(path)) {
            showError("The download folder path is a file, not a folder.");
            return;
        }
        AppConfig draft = original.copy();
        draft.downloadDirectory = path.toString();
        draft.connectionsPerDownload = (Integer) connectionsSpinner.getValue();
        draft.maxConcurrentDownloads = (Integer) concurrentSpinner.getValue();
        draft.speedLimitKbps = ((Number) speedSpinner.getValue()).longValue();
        draft.autoResume = autoResumeBox.isSelected();
        draft.clipboardMonitor = clipboardBox.isSelected();
        draft.minimizeToTray = trayBox.isSelected();
        draft.notifications = notificationsBox.isSelected();
        draft.theme = themeCombo.getSelectedIndex() == 1 ? "dark" : "light";
        draft.apiEnabled = apiEnabledBox.isSelected();
        draft.apiPort = (Integer) portSpinner.getValue();
        draft.apiToken = token;
        draft.normalize();
        String error = applier.apply(draft);
        if (error != null) {
            showError(error);
            return;
        }
        dispose();
    }

    private void showError(String message) {
        errorLabel.setText(message);
        errorLabel.setToolTipText(message);
    }

    private static JLabel fieldLabel(String text) {
        JLabel label = new JLabel(text);
        label.setFont(UiTheme.font(Font.BOLD, 13f));
        label.setForeground(UiTheme.text());
        label.setAlignmentX(Component.LEFT_ALIGNMENT);
        return label;
    }

    private static JLabel hint(String text) {
        JLabel label = new JLabel("<html><body style='width: 520px'>" + text + "</body></html>");
        label.setFont(UiTheme.font(Font.PLAIN, 12f));
        label.setForeground(UiTheme.muted());
        label.setAlignmentX(Component.LEFT_ALIGNMENT);
        return label;
    }
}
