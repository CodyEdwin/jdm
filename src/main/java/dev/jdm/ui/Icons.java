package dev.jdm.ui;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Component;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.RenderingHints;
import java.awt.geom.Arc2D;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.imageio.ImageIO;
import javax.swing.Icon;

/** Vector toolbar icons and coloured file-type badges drawn with Java2D (no external icon assets). */
final class Icons {
    private Icons() {}

    private static final Set<String> VIDEO = Set.of("mp4", "mkv", "avi", "mov", "webm", "wmv", "flv", "m4v", "mpg", "mpeg");
    private static final Set<String> AUDIO = Set.of("mp3", "flac", "wav", "ogg", "m4a", "aac", "opus", "wma");
    private static final Set<String> IMAGE = Set.of("png", "jpg", "jpeg", "gif", "bmp", "webp", "svg", "ico", "tiff", "heic");
    private static final Set<String> ARCHIVE = Set.of("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "tgz", "iso");
    private static final Set<String> DOCUMENT = Set.of("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "epub", "rtf");
    private static final Set<String> APP = Set.of("exe", "msi", "deb", "rpm", "apk", "dmg", "pkg", "appimage", "jar", "bin", "run");
    private static final Set<String> CODE = Set.of("java", "js", "ts", "py", "html", "css", "json", "xml", "sh", "c", "cpp", "go", "rs");

    static Icon of(String name, int size, Color color) {
        return new VectorIcon(name, size, color);
    }

    static Icon fileIcon(String fileName, int size) {
        return new FileBadgeIcon(fileName, size);
    }

    static Image appImage(int size) {
        try (var in = Icons.class.getResourceAsStream("/dev/jdm/icons/jdm-" + size + ".png")) {
            if (in != null) {
                return ImageIO.read(in);
            }
        } catch (Exception ignored) {
            // Fall through to a scaled available icon.
        }
        for (int fallback : new int[] {128, 64, 48, 32, 16}) {
            try (var in = Icons.class.getResourceAsStream("/dev/jdm/icons/jdm-" + fallback + ".png")) {
                if (in != null) {
                    return ImageIO.read(in);
                }
            } catch (Exception ignored) {
                // Try next size.
            }
        }
        return null;
    }

    static List<Image> windowIcons() {
        List<Image> icons = new ArrayList<>();
        for (int size : new int[] {16, 32, 48, 64, 128}) {
            Image image = appImage(size);
            if (image != null) {
                icons.add(image);
            }
        }
        return icons;
    }

    private static final class VectorIcon implements Icon {
        private final String name;
        private final int size;
        private final Color color;

        VectorIcon(String name, int size, Color color) {
            this.name = name;
            this.size = size;
            this.color = color;
        }

        @Override
        public int getIconWidth() {
            return size;
        }

        @Override
        public int getIconHeight() {
            return size;
        }

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
                g2.translate(x, y);
                double scale = size / 24.0;
                g2.scale(scale, scale);
                g2.setColor(color);
                g2.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                drawGlyph(g2, name);
            } finally {
                g2.dispose();
            }
        }
    }

    private static void drawGlyph(Graphics2D g, String name) {
        switch (name) {
            case "plus" -> {
                g.draw(new Line2D.Double(12, 5, 12, 19));
                g.draw(new Line2D.Double(5, 12, 19, 12));
            }
            case "download" -> {
                g.draw(new Line2D.Double(12, 4, 12, 15));
                g.draw(new Path2D.Double() {{
                    moveTo(7, 10.5);
                    lineTo(12, 15.5);
                    lineTo(17, 10.5);
                }});
                g.draw(new Line2D.Double(5, 20, 19, 20));
            }
            case "pause" -> {
                g.fill(new RoundRectangle2D.Double(7, 5, 3.6, 14, 2.4, 2.4));
                g.fill(new RoundRectangle2D.Double(13.4, 5, 3.6, 14, 2.4, 2.4));
            }
            case "play" -> {
                Path2D p = new Path2D.Double();
                p.moveTo(7.5, 4.8);
                p.lineTo(19.5, 12);
                p.lineTo(7.5, 19.2);
                p.closePath();
                g.fill(p);
            }
            case "retry" -> {
                g.draw(new Arc2D.Double(5, 5, 14, 14, 50, 280, Arc2D.OPEN));
                Path2D head = new Path2D.Double();
                head.moveTo(15.5, 4.2);
                head.lineTo(18.8, 8.2);
                head.lineTo(13.6, 9.4);
                g.draw(head);
            }
            case "trash" -> {
                g.draw(new Line2D.Double(4.5, 7, 19.5, 7));
                g.draw(new Line2D.Double(9, 7, 9.8, 4.5));
                g.draw(new Line2D.Double(15, 7, 14.2, 4.5));
                g.draw(new Line2D.Double(9.8, 4.5, 14.2, 4.5));
                g.draw(new RoundRectangle2D.Double(6.5, 7, 11, 13, 2.2, 2.2));
                g.draw(new Line2D.Double(10, 10.5, 10, 16.5));
                g.draw(new Line2D.Double(14, 10.5, 14, 16.5));
            }
            case "folder" -> {
                Path2D p = new Path2D.Double();
                p.moveTo(3.5, 7.5);
                p.lineTo(3.5, 18);
                p.quadTo(3.5, 20, 5.5, 20);
                p.lineTo(18.5, 20);
                p.quadTo(20.5, 20, 20.5, 18);
                p.lineTo(20.5, 9.5);
                p.quadTo(20.5, 8, 18.8, 8);
                p.lineTo(11.8, 8);
                p.lineTo(9.8, 5.5);
                p.lineTo(5.3, 5.5);
                p.quadTo(3.5, 5.5, 3.5, 7.5);
                g.draw(p);
            }
            case "file" -> {
                Path2D p = new Path2D.Double();
                p.moveTo(6, 3.5);
                p.lineTo(13.5, 3.5);
                p.lineTo(18.5, 8.5);
                p.lineTo(18.5, 19);
                p.quadTo(18.5, 20.5, 17, 20.5);
                p.lineTo(6, 20.5);
                p.quadTo(5.5, 20.5, 5.5, 20);
                p.lineTo(5.5, 4);
                p.quadTo(5.5, 3.5, 6, 3.5);
                p.closePath();
                g.draw(p);
                g.draw(new Line2D.Double(13.5, 3.5, 13.5, 8.5));
                g.draw(new Line2D.Double(13.5, 8.5, 18.5, 8.5));
            }
            case "settings" -> {
                g.draw(new Ellipse2D.Double(8.4, 8.4, 7.2, 7.2));
                for (int i = 0; i < 8; i++) {
                    double angle = Math.PI / 4 * i;
                    double cx = 12, cy = 12;
                    g.draw(new Line2D.Double(cx + Math.cos(angle) * 6.2, cy + Math.sin(angle) * 6.2,
                            cx + Math.cos(angle) * 8.6, cy + Math.sin(angle) * 8.6));
                }
            }
            case "search" -> {
                g.draw(new Ellipse2D.Double(4, 4, 11.5, 11.5));
                g.draw(new Line2D.Double(14, 14, 20, 20));
            }
            case "check" -> {
                g.draw(new Path2D.Double() {{
                    moveTo(5, 12.5);
                    lineTo(10, 17.3);
                    lineTo(19, 7);
                }});
            }
            case "alert" -> {
                Path2D p = new Path2D.Double();
                p.moveTo(12, 3.8);
                p.lineTo(21.2, 19.4);
                p.lineTo(2.8, 19.4);
                p.closePath();
                g.draw(p);
                g.draw(new Line2D.Double(12, 9.5, 12, 14));
                g.fill(new Ellipse2D.Double(11, 16, 2, 2));
            }
            case "globe" -> {
                g.draw(new Ellipse2D.Double(3.5, 3.5, 17, 17));
                g.draw(new Ellipse2D.Double(8.2, 3.5, 7.6, 17));
                g.draw(new Line2D.Double(3.8, 12, 20.2, 12));
                g.draw(new Arc2D.Double(4.5, 4.5, 15, 8, 180, 180, Arc2D.OPEN));
            }
            case "copy" -> {
                g.draw(new RoundRectangle2D.Double(8.5, 8.5, 11, 11.5, 2.4, 2.4));
                Path2D p = new Path2D.Double();
                p.moveTo(15.5, 6);
                p.lineTo(15.5, 5.5);
                p.quadTo(15.5, 4, 14, 4);
                p.lineTo(6, 4);
                p.quadTo(4.5, 4, 4.5, 5.5);
                p.lineTo(4.5, 15);
                p.quadTo(4.5, 16.5, 6, 16.5);
                p.lineTo(6.2, 16.5);
                g.draw(p);
            }
            case "x" -> {
                g.draw(new Line2D.Double(6, 6, 18, 18));
                g.draw(new Line2D.Double(18, 6, 6, 18));
            }
            case "info" -> {
                g.draw(new Ellipse2D.Double(3.5, 3.5, 17, 17));
                g.fill(new Ellipse2D.Double(10.9, 7, 2.2, 2.2));
                g.draw(new Line2D.Double(12, 11, 12, 17));
            }
            case "external" -> {
                g.draw(new Path2D.Double() {{
                    moveTo(13, 5);
                    lineTo(19, 5);
                    lineTo(19, 11);
                }});
                g.draw(new Line2D.Double(19, 5, 11, 13));
                g.draw(new Path2D.Double() {{
                    moveTo(10, 6.5);
                    lineTo(6.5, 6.5);
                    lineTo(6.5, 17.5);
                    lineTo(17.5, 17.5);
                    lineTo(17.5, 14);
                }});
            }
            case "clock" -> {
                g.draw(new Ellipse2D.Double(3.5, 3.5, 17, 17));
                g.draw(new Line2D.Double(12, 7.5, 12, 12));
                g.draw(new Line2D.Double(12, 12, 15.5, 14));
            }
            case "zap" -> {
                Path2D p = new Path2D.Double();
                p.moveTo(13.5, 2.8);
                p.lineTo(5.5, 13.3);
                p.lineTo(11.2, 13.3);
                p.lineTo(10.3, 21.2);
                p.lineTo(18.5, 10.2);
                p.lineTo(12.6, 10.2);
                p.closePath();
                g.fill(p);
            }
            case "tray" -> {
                g.draw(new Line2D.Double(12, 4, 12, 14));
                g.draw(new Path2D.Double() {{
                    moveTo(8, 10.5);
                    lineTo(12, 14.5);
                    lineTo(16, 10.5);
                }});
                g.draw(new Path2D.Double() {{
                    moveTo(4, 15);
                    lineTo(4, 19);
                    lineTo(20, 19);
                    lineTo(20, 15);
                }});
            }
            default -> {
                g.draw(new Line2D.Double(5, 12, 19, 12));
            }
        }
    }

    private enum Category {
        ARCHIVE, VIDEO, AUDIO, IMAGE, DOCUMENT, APP, CODE, OTHER
    }

    private static Category category(String fileName) {
        if (fileName == null) {
            return Category.OTHER;
        }
        int dot = fileName.lastIndexOf('.');
        String ext = dot >= 0 ? fileName.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        if (ARCHIVE.contains(ext)) return Category.ARCHIVE;
        if (VIDEO.contains(ext)) return Category.VIDEO;
        if (AUDIO.contains(ext)) return Category.AUDIO;
        if (IMAGE.contains(ext)) return Category.IMAGE;
        if (DOCUMENT.contains(ext)) return Category.DOCUMENT;
        if (APP.contains(ext)) return Category.APP;
        if (CODE.contains(ext)) return Category.CODE;
        return Category.OTHER;
    }

    private static Color categoryColor(Category category) {
        return switch (category) {
            case ARCHIVE -> new Color(0xD97706);
            case VIDEO -> new Color(0x7C3AED);
            case AUDIO -> new Color(0xDB2777);
            case IMAGE -> new Color(0x059669);
            case DOCUMENT -> new Color(0xDC2626);
            case APP -> new Color(0x2563EB);
            case CODE -> new Color(0x0891B2);
            case OTHER -> new Color(0x64748B);
        };
    }

    private static final class FileBadgeIcon implements Icon {
        private final String fileName;
        private final int size;

        FileBadgeIcon(String fileName, int size) {
            this.fileName = fileName;
            this.size = size;
        }

        @Override
        public int getIconWidth() {
            return size;
        }

        @Override
        public int getIconHeight() {
            return size;
        }

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
                Category cat = category(fileName);
                Color strong = categoryColor(cat);
                Color fill = new Color(strong.getRed(), strong.getGreen(), strong.getBlue(), UiTheme.dark() ? 52 : 32);
                g2.translate(x, y);
                g2.setColor(fill);
                g2.fill(new RoundRectangle2D.Double(1, 1, size - 2, size - 2, size * 0.28, size * 0.28));
                double scale = size * 0.56 / 24.0;
                g2.translate(size * 0.22, size * 0.22);
                g2.scale(scale, scale);
                g2.setColor(strong);
                g2.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                drawCategoryGlyph(g2, cat);
            } finally {
                g2.dispose();
            }
        }

        private static void drawCategoryGlyph(Graphics2D g, Category category) {
            switch (category) {
                case VIDEO -> {
                    Path2D p = new Path2D.Double();
                    p.moveTo(7, 4.5);
                    p.lineTo(20, 12);
                    p.lineTo(7, 19.5);
                    p.closePath();
                    g.fill(p);
                }
                case AUDIO -> {
                    g.draw(new Line2D.Double(9, 17, 9, 5));
                    g.draw(new Line2D.Double(9, 5, 19, 3.5));
                    g.draw(new Line2D.Double(19, 3.5, 19, 15));
                    g.fill(new Ellipse2D.Double(4.8, 15, 5, 4.2));
                    g.fill(new Ellipse2D.Double(14.8, 13, 5, 4.2));
                }
                case IMAGE -> {
                    g.draw(new RoundRectangle2D.Double(3.5, 5, 17, 14, 2.5, 2.5));
                    g.fill(new Ellipse2D.Double(7, 8, 3, 3));
                    g.draw(new Path2D.Double() {{
                        moveTo(4.5, 17);
                        lineTo(9.5, 12.5);
                        lineTo(13, 15.5);
                        lineTo(16, 12.8);
                        lineTo(19.5, 16.2);
                    }});
                }
                case ARCHIVE -> {
                    g.draw(new RoundRectangle2D.Double(4.5, 4, 15, 16.5, 2.5, 2.5));
                    g.draw(new Line2D.Double(12, 4, 12, 8));
                    g.draw(new Line2D.Double(12, 10, 12, 12.5));
                    g.draw(new Line2D.Double(12, 14.5, 12, 20.5));
                    g.draw(new Line2D.Double(10, 6.2, 14, 6.2));
                    g.draw(new Line2D.Double(10, 8.4, 14, 8.4));
                }
                case DOCUMENT -> {
                    g.draw(new Path2D.Double() {{
                        moveTo(6, 3.5);
                        lineTo(13.5, 3.5);
                        lineTo(18.5, 8.5);
                        lineTo(18.5, 20.5);
                        lineTo(6, 20.5);
                        closePath();
                    }});
                    g.draw(new Line2D.Double(13.5, 3.5, 13.5, 8.5));
                    g.draw(new Line2D.Double(13.5, 8.5, 18.5, 8.5));
                    g.draw(new Line2D.Double(9, 12.5, 15.5, 12.5));
                    g.draw(new Line2D.Double(9, 16, 15.5, 16));
                }
                case APP -> {
                    g.draw(new RoundRectangle2D.Double(3.5, 4.5, 17, 15, 3, 3));
                    g.draw(new Line2D.Double(3.5, 9, 20.5, 9));
                    g.fill(new Ellipse2D.Double(6.2, 6.1, 1.8, 1.8));
                    g.fill(new Ellipse2D.Double(9.2, 6.1, 1.8, 1.8));
                    Path2D arrow = new Path2D.Double();
                    arrow.moveTo(12, 11.5);
                    arrow.lineTo(12, 16.5);
                    arrow.moveTo(9.8, 14.5);
                    arrow.lineTo(12, 16.8);
                    arrow.lineTo(14.2, 14.5);
                    g.draw(arrow);
                }
                case CODE -> {
                    g.draw(new Path2D.Double() {{
                        moveTo(9, 7);
                        lineTo(4, 12);
                        lineTo(9, 17);
                    }});
                    g.draw(new Path2D.Double() {{
                        moveTo(15, 7);
                        lineTo(20, 12);
                        lineTo(15, 17);
                    }});
                    g.draw(new Line2D.Double(13.5, 5.5, 10.5, 18.5));
                }
                default -> {
                    Path2D p = new Path2D.Double();
                    p.moveTo(6.5, 3.5);
                    p.lineTo(13.5, 3.5);
                    p.lineTo(18.5, 8.5);
                    p.lineTo(18.5, 20.5);
                    p.lineTo(6.5, 20.5);
                    p.closePath();
                    g.draw(p);
                    g.draw(new Line2D.Double(13.5, 3.5, 13.5, 8.5));
                    g.draw(new Line2D.Double(13.5, 8.5, 18.5, 8.5));
                }
            }
        }
    }
}
