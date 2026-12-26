package dev.jdm.ui;

import com.formdev.flatlaf.FlatClientProperties;
import dev.jdm.engine.HttpSupport;
import dev.jdm.util.Hashing;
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
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;

/** Modal dialog for adding one or more download URLs with an optional folder, filename and checksum. */
final class AddDownloadDialog extends JDialog {
    record Request(String url, String directory, String sha256) {}

    private final JTextArea urlsArea = new JTextArea(5, 50);
    private final JTextField directoryField = new JTextField(34);
    private final JTextField shaField = new JTextField(34);
    private final JLabel errorLabel = new JLabel(" ");
    private List<Request> requests = List.of();

    AddDownloadDialog(Window owner, String defaultDirectory, String clipboardUrl) {
        super(owner, "Add downloads", ModalityType.APPLICATION_MODAL);
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setResizable(true);
        JPanel content = new JPanel(new BorderLayout());
        content.setBorder(new EmptyBorder(22, 24, 18, 24));
        content.setBackground(UiTheme.surface());

        JPanel form = new JPanel();
        form.setOpaque(false);
        form.setLayout(new BoxLayout(form, BoxLayout.Y_AXIS));

        JLabel title = new JLabel("Add downloads");
        title.setFont(UiTheme.font(Font.BOLD, 20f));
        title.setForeground(UiTheme.text());
        title.setAlignmentX(Component.LEFT_ALIGNMENT);
        form.add(title);
        form.add(Box.createVerticalStrut(4));

        JLabel subtitle = new JLabel("Paste one URL per line. JDM will probe each link and pick the fastest safe strategy.");
        subtitle.setFont(UiTheme.font(Font.PLAIN, 12.5f));
        subtitle.setForeground(UiTheme.muted());
        subtitle.setAlignmentX(Component.LEFT_ALIGNMENT);
        form.add(subtitle);
        form.add(Box.createVerticalStrut(18));

        form.add(sectionLabel("Download URLs"));
        form.add(Box.createVerticalStrut(6));
        urlsArea.setLineWrap(false);
        urlsArea.setWrapStyleWord(false);
        urlsArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
        urlsArea.setText(clipboardUrl == null ? "" : clipboardUrl);
        urlsArea.setToolTipText("One http:// or https:// URL per line");
        JScrollPane urlScroll = new JScrollPane(urlsArea);
        urlScroll.setAlignmentX(Component.LEFT_ALIGNMENT);
        urlScroll.setBorder(BorderFactory.createLineBorder(UiTheme.border()));
        urlScroll.setPreferredSize(new Dimension(560, 126));
        urlScroll.setMaximumSize(new Dimension(Integer.MAX_VALUE, 140));
        form.add(urlScroll);
        form.add(Box.createVerticalStrut(14));

        JPanel dirRow = new JPanel(new BorderLayout(8, 0));
        dirRow.setOpaque(false);
        dirRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        directoryField.setText(defaultDirectory);
        directoryField.putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, "Folder to save downloads into");
        JButton browse = new JButton("Browse…");
        browse.setFocusable(false);
        browse.addActionListener(e -> chooseDirectory());
        dirRow.add(directoryField, BorderLayout.CENTER);
        dirRow.add(browse, BorderLayout.EAST);
        dirRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        form.add(sectionLabel("Save to"));
        form.add(Box.createVerticalStrut(6));
        form.add(dirRow);
        form.add(Box.createVerticalStrut(14));

        form.add(sectionLabel("Expected SHA-256 (optional)"));
        form.add(Box.createVerticalStrut(6));
        shaField.putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, "64 hexadecimal characters");
        shaField.setToolTipText("Optional integrity check. Allowed only when adding a single URL.");
        shaField.setAlignmentX(Component.LEFT_ALIGNMENT);
        shaField.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        form.add(shaField);
        form.add(Box.createVerticalStrut(4));
        JLabel shaHint = new JLabel("If provided, the download fails unless its SHA-256 matches this value.");
        shaHint.setFont(UiTheme.font(Font.PLAIN, 12f));
        shaHint.setForeground(UiTheme.muted());
        shaHint.setAlignmentX(Component.LEFT_ALIGNMENT);
        form.add(shaHint);
        form.add(Box.createVerticalStrut(12));

        errorLabel.setFont(UiTheme.font(Font.BOLD, 12.5f));
        errorLabel.setForeground(UiTheme.danger());
        errorLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        form.add(errorLabel);

        content.add(form, BorderLayout.CENTER);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.setOpaque(false);
        buttons.setBorder(new EmptyBorder(12, 0, 0, 0));
        JButton cancel = new JButton("Cancel");
        cancel.setFocusable(false);
        cancel.addActionListener(e -> dispose());
        JButton add = new JButton("Add downloads", Icons.of("download", 16, Color.WHITE));
        UiTheme.styleAccent(add);
        add.setIconTextGap(8);
        add.addActionListener(e -> submit());
        buttons.add(cancel);
        buttons.add(add);
        content.add(buttons, BorderLayout.SOUTH);

        setContentPane(content);
        getRootPane().setDefaultButton(add);
        getRootPane().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                .put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "close-dialog");
        getRootPane().getActionMap().put("close-dialog", new AbstractAction() {
            @Override
            public void actionPerformed(java.awt.event.ActionEvent e) {
                dispose();
            }
        });
        setMinimumSize(new Dimension(620, 520));
        pack();
        setLocationRelativeTo(owner);
        SwingUtilities.invokeLater(() -> {
            urlsArea.requestFocusInWindow();
            urlsArea.setCaretPosition(urlsArea.getText().length());
        });
    }

    private static JLabel sectionLabel(String text) {
        JLabel label = new JLabel(text);
        label.setFont(UiTheme.font(Font.BOLD, 13f));
        label.setForeground(UiTheme.text());
        label.setAlignmentX(Component.LEFT_ALIGNMENT);
        return label;
    }

    private void chooseDirectory() {
        JFileChooser chooser = new JFileChooser();
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setDialogTitle("Choose download folder");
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

    private void submit() {
        Set<String> urls = new LinkedHashSet<>();
        for (String line : urlsArea.getText().split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                urls.add(HttpSupport.validateHttpUrl(trimmed).toString());
            } catch (IllegalArgumentException e) {
                showError("Invalid URL: " + trimmed);
                urlsArea.requestFocusInWindow();
                return;
            }
        }
        if (urls.isEmpty()) {
            showError("Enter at least one http:// or https:// URL.");
            urlsArea.requestFocusInWindow();
            return;
        }
        String directory = directoryField.getText().trim();
        if (directory.isEmpty()) {
            showError("Choose a folder to save downloads into.");
            return;
        }
        Path dirPath = safePath(directory);
        if (dirPath == null) {
            showError("The download folder is not a valid path.");
            return;
        }
        dirPath = dirPath.toAbsolutePath().normalize();
        if (Files.exists(dirPath) && !Files.isDirectory(dirPath)) {
            showError("The download folder path is a file, not a folder.");
            return;
        }
        String sha;
        try {
            sha = Hashing.normalizeOptional(shaField.getText());
        } catch (IllegalArgumentException e) {
            showError("SHA-256 must be exactly 64 hexadecimal characters.");
            shaField.requestFocusInWindow();
            return;
        }
        if (sha != null && urls.size() > 1) {
            showError("An expected SHA-256 can only be used with a single URL.");
            return;
        }
        List<Request> result = new ArrayList<>();
        for (String url : urls) {
            result.add(new Request(url, dirPath.toString(), sha));
        }
        this.requests = List.copyOf(result);
        dispose();
    }

    private void showError(String message) {
        errorLabel.setText(message);
        errorLabel.setToolTipText(message);
    }

    List<Request> showDialog() {
        setVisible(true);
        return requests;
    }

    @SuppressWarnings("unused")
    private static GridBagConstraints gbc(int x, int y) {
        GridBagConstraints c = new GridBagConstraints();
        c.gridx = x;
        c.gridy = y;
        c.insets = new Insets(0, 0, 0, 8);
        c.anchor = GridBagConstraints.WEST;
        return c;
    }
}
