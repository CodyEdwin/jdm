package dev.jdm.ui;

import dev.jdm.api.ApiServer;
import dev.jdm.core.AppConfig;
import dev.jdm.core.AppPaths;
import dev.jdm.core.Download;
import dev.jdm.core.DownloadSnapshot;
import dev.jdm.core.DownloadStatus;
import dev.jdm.core.SegmentSnapshot;
import dev.jdm.engine.DownloadManager;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import javax.swing.JDialog;
import javax.swing.JTable;
import javax.swing.SwingUtilities;

/**
 * Generates the README screenshots directly from the real Swing components, rendered offscreen into
 * PNGs. Seeded in-memory download records keep the screenshots deterministic (no network, no real
 * downloads) while still exercising the production MainFrame, SettingsDialog and AddDownloadDialog.
 *
 * Run through scripts/generate-screenshots.sh.
 */
public final class ScreenshotGenerator {
    private ScreenshotGenerator() {}

    public static void main(String[] args) throws Exception {
        Path outDir = Path.of(args.length > 0 ? args[0] : "docs/assets/screenshots");
        Files.createDirectories(outDir);
        renderMain(outDir.resolve("main-light.png"), "light", true, "holiday-video-4k.mp4");
        renderMain(outDir.resolve("main-dark.png"), "dark", true, "holiday-video-4k.mp4");
        renderMain(outDir.resolve("main-empty-light.png"), "light", false, null);
        renderDialogs(outDir, "light");
        renderDialogs(outDir, "dark");
        System.out.println("Screenshots written to " + outDir.toAbsolutePath());
        System.exit(0);
    }

    // ------------------------------------------------------------------ main window

    private static void renderMain(Path out, String theme, boolean seeded, String selectedFile) throws Exception {
        Path root = Files.createTempDirectory("jdm-screenshot-");
        Path downloads = root.resolve("jdm-ui-downloads");
        Files.createDirectories(downloads);

        AppConfig config = AppConfig.defaults();
        config.downloadDirectory = downloads.toString();
        config.apiPort = 7391;
        config.apiToken = "ui-smoke-token-0123456789abcdef";
        config.theme = theme;
        config.maxConcurrentDownloads = 2;
        config.minimizeToTray = false;
        config.notifications = false;

        SwingUtilities.invokeAndWait(() -> {
            try {
                MainFrame.setupLookAndFeel(theme);
                AppPaths paths = new AppPaths(root.resolve("home"));
                DownloadManager manager = new DownloadManager(paths, config);
                if (seeded) {
                    seed(manager, downloads);
                }
                ApiServer api = new ApiServer(manager, config.apiToken, 0);
                MainFrame frame = new MainFrame(manager, paths, config, api, null);
                frame.setUndecorated(true);
                int width = 1420;
                int height = 930;
                frame.setSize(width, height);
                frame.addNotify();
                frame.validate();
                frame.getRootPane().setSize(width, height);
                frame.getRootPane().validate();

                JTable table = findTable(frame.getContentPane());
                if (table != null && selectedFile != null) {
                    int row = 0;
                    for (int i = 0; i < table.getRowCount(); i++) {
                        DownloadSnapshot d = (DownloadSnapshot) table.getValueAt(i, 0);
                        if (d.fileName().equals(selectedFile)) {
                            row = i;
                            break;
                        }
                    }
                    table.setRowSelectionInterval(row, row);
                    table.scrollRectToVisible(table.getCellRect(row, 0, true));
                }
                frame.doLayout();
                layout(frame.getRootPane());
                Thread.sleep(700); // let the refresh timer apply seeded state and selection
                frame.getRootPane().validate();
                layout(frame.getRootPane());

                BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
                Graphics2D g = image.createGraphics();
                g.setColor(UiTheme.bg());
                g.fillRect(0, 0, width, height);
                frame.getRootPane().printAll(g);
                g.dispose();
                ImageIO.write(image, "png", out.toFile());
                frame.dispose();
                api.close();
                manager.shutdown();
                System.out.println("  wrote " + out.getFileName());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    private static JTable findTable(Container container) {
        for (Component c : container.getComponents()) {
            if (c instanceof JTable table) {
                return table;
            }
            if (c instanceof Container child) {
                JTable found = findTable(child);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static void layout(Component component) {
        component.doLayout();
        if (component instanceof Container container) {
            for (Component child : container.getComponents()) {
                layout(child);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void seed(DownloadManager manager, Path downloads) throws Exception {
        Field field = DownloadManager.class.getDeclaredField("downloads");
        field.setAccessible(true);
        Map<String, Download> map = (Map<String, Download>) field.get(manager);
        long now = System.currentTimeMillis();
        String dir = downloads.toString();
        List<DownloadSnapshot> rows = new ArrayList<>();

        Files.writeString(downloads.resolve("annual-report-2025.pdf"), "pdf");
        Files.writeString(downloads.resolve("project-assets-2026.zip"), "zip");
        Files.writeString(downloads.resolve("sample-song-master.flac"), "flac");
        Files.writeString(downloads.resolve("holiday-video-4k.mp4"), "video");

        rows.add(completed("a0000000-0000-4000-8000-000000000001", "http://127.0.0.1:8765/files/annual-report-2025.pdf",
                "annual-report-2025.pdf", dir, 3_355_443, 4, now - 13 * 60_000L, now - 12 * 60_000L,
                "9d4e1c2b7a6f8091a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f70819"));
        rows.add(completed("a0000000-0000-4000-8000-000000000002", "http://127.0.0.1:8765/files/project-assets-2026.zip",
                "project-assets-2026.zip", dir, 18_874_368, 4, now - 12 * 60_000L, now - 11 * 60_000L,
                "3c1f5e7a9b2d4f6081a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f7082"));
        rows.add(completed("a0000000-0000-4000-8000-000000000003", "http://127.0.0.1:8765/files/sample-song-master.flac",
                "sample-song-master.flac", dir, 9_437_184, 4, now - 11 * 60_000L, now - 10 * 60_000L,
                "5e7a9b2d4f6081a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f708192a3"));
        rows.add(completed("a0000000-0000-4000-8000-000000000004", "http://127.0.0.1:8765/files/holiday-video-4k.mp4",
                "holiday-video-4k.mp4", dir, 44_040_192, 4, now - 10 * 60_000L, now - 9 * 60_000L,
                "8f29337bebabe6b0a92e7e74b9e9a71ebf3e5a5a2f7c1d3e1e3f6b9b1e2c3d4e5"));

        rows.add(new DownloadSnapshot("a0000000-0000-4000-8000-000000000005",
                "http://127.0.0.1:8765/files/ubuntu-24.04.2-desktop-amd64.iso?rate=420000",
                "ubuntu-24.04.2-desktop-amd64.iso", null, dir, dir + "/ubuntu-24.04.2-desktop-amd64.iso",
                100_663_296, 27_869_184, DownloadStatus.DOWNLOADING, null, now - 4 * 60_000L, 0,
                "\"iso-etag\"", null, true, Map.of(), null, null, 4, 1_625_000L,
                List.of(new SegmentSnapshot(0, 0, 25_165_823, 9_300_000),
                        new SegmentSnapshot(1, 25_165_824, 50_331_647, 8_100_000),
                        new SegmentSnapshot(2, 50_331_648, 75_497_471, 5_900_000),
                        new SegmentSnapshot(3, 75_497_472, 100_663_295, 4_569_184))));
        rows.add(new DownloadSnapshot("a0000000-0000-4000-8000-000000000006",
                "http://127.0.0.1:8765/files/design-system-kit.fig?rate=250000",
                "design-system-kit.fig", null, dir, dir + "/design-system-kit.fig",
                12_582_912, 2_359_296, DownloadStatus.PAUSED, null, now - 3 * 60_000L, 0,
                "\"fig-etag\"", null, true, Map.of(), null, null, 4, 0,
                List.of(new SegmentSnapshot(0, 0, 3_145_727, 1_200_000),
                        new SegmentSnapshot(1, 3_145_728, 6_291_455, 700_000),
                        new SegmentSnapshot(2, 6_291_456, 9_437_183, 300_000),
                        new SegmentSnapshot(3, 9_437_184, 12_582_911, 159_296))));
        rows.add(new DownloadSnapshot("a0000000-0000-4000-8000-000000000007",
                "http://127.0.0.1:8765/files/product-photos.zip?rate=300000",
                "product-photos.zip", null, dir, dir + "/product-photos.zip",
                15_728_640, 7_471_104, DownloadStatus.DOWNLOADING, null, now - 2 * 60_000L, 0,
                "\"photos-etag\"", null, true, Map.of(), null, null, 4, 1_250_000L,
                List.of(new SegmentSnapshot(0, 0, 3_932_159, 2_100_000),
                        new SegmentSnapshot(1, 3_932_160, 7_864_319, 1_900_000),
                        new SegmentSnapshot(2, 7_864_320, 11_796_479, 1_800_000),
                        new SegmentSnapshot(3, 11_796_480, 15_728_639, 1_671_104))));
        rows.add(new DownloadSnapshot("a0000000-0000-4000-8000-000000000008",
                "http://127.0.0.1:8765/files/website-source-code.tar.gz",
                "website-source-code.tar.gz", null, dir, null, -1, 0, DownloadStatus.QUEUED, null,
                now - 60_000L, 0, null, null, false, Map.of(), null, null, 0, 0, List.of()));
        rows.add(new DownloadSnapshot("a0000000-0000-4000-8000-000000000009",
                "http://127.0.0.1:8765/files/missing-file.zip",
                "missing-file.zip", null, dir, null, -1, 0, DownloadStatus.FAILED,
                "HTTP 404 Not Found (127.0.0.1)", now - 14 * 60_000L, 0,
                null, null, false, Map.of(), null, null, 0, 0, List.of()));

        for (DownloadSnapshot snapshot : rows) {
            map.put(snapshot.id(), Download.restore(snapshot));
        }
    }

    private static DownloadSnapshot completed(String id, String url, String fileName, String dir, long size,
                                              int segments, long createdAt, long completedAt, String sha) {
        return new DownloadSnapshot(id, url, fileName, null, dir, dir + "/" + fileName, size, size,
                DownloadStatus.COMPLETED, null, createdAt, completedAt,
                "\"etag-" + id.substring(id.length() - 2) + "\"", null, true, Map.of(), sha, null, segments, 0, List.of());
    }

    // ------------------------------------------------------------------ dialogs

    private static void renderDialogs(Path outDir, String theme) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            try {
                MainFrame.setupLookAndFeel(theme);
                AppConfig config = AppConfig.defaults();
                config.apiPort = 7391;
                config.apiToken = "ui-smoke-token-0123456789abcdef";
                config.downloadDirectory = "/home/you/Downloads";
                config.theme = theme;
                renderDialog(new SettingsDialog(null, config, true, null, 0, c -> null), outDir.resolve("settings-general-" + theme + ".png"));
                renderDialog(new SettingsDialog(null, config, true, null, 1, c -> null), outDir.resolve("settings-integration-" + theme + ".png"));
                renderDialog(new AddDownloadDialog(null, config.downloadDirectory,
                        "https://example.com/files/ubuntu-24.04.2-desktop-amd64.iso"), outDir.resolve("add-download-" + theme + ".png"));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    private static void renderDialog(JDialog dialog, Path out) throws Exception {
        dialog.setModal(false);
        dialog.pack();
        Dimension size = dialog.getSize();
        dialog.addNotify();
        Container content = dialog.getContentPane();
        content.setSize(size);
        content.doLayout();
        layout(content);
        BufferedImage image = new BufferedImage(size.width, size.height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, size.width, size.height);
        content.printAll(g);
        g.dispose();
        ImageIO.write(image, "png", out.toFile());
        System.out.println("  wrote " + out.getFileName());
        dialog.dispose();
    }
}
