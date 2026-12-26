import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

/**
 * Generates the JDM application and Firefox extension icons without any external tooling.
 *
 * Usage: java scripts/IconGenerator.java
 */
public final class IconGenerator {
    private IconGenerator() {}

    public static void main(String[] args) throws Exception {
        int[] appSizes = {16, 32, 48, 64, 128, 256};
        int[] extensionSizes = {16, 32, 48, 96, 128};
        File resources = new File("src/main/resources/dev/jdm/icons");
        File extension = new File("extension/icons");
        File docs = new File("docs/assets");
        resources.mkdirs();
        extension.mkdirs();
        docs.mkdirs();
        for (int size : appSizes) {
            write(render(size, true), new File(resources, "jdm-" + size + ".png"));
        }
        for (int size : extensionSizes) {
            write(render(size, true), new File(extension, "icon-" + size + ".png"));
        }
        write(render(256, true), new File(docs, "icon-256.png"));
        System.out.println("Generated icons in " + resources + ", " + extension + " and " + docs);
    }

    private static void write(BufferedImage image, File file) throws Exception {
        ImageIO.write(image, "png", file);
    }

    private static BufferedImage render(int size, boolean withBackground) {
        BufferedImage image = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        double s = size;

        if (withBackground) {
            double inset = Math.max(0.5, s * 0.025);
            RoundRectangle2D tile = new RoundRectangle2D.Double(inset, inset, s - 2 * inset, s - 2 * inset, s * 0.42, s * 0.42);
            g.setPaint(new GradientPaint(0, 0, new Color(0x38, 0x8B, 0xFD), size, size, new Color(0x1D, 0x4E, 0xD8)));
            g.fill(tile);

            // Soft highlight in the top-left corner.
            g.setColor(new Color(255, 255, 255, 34));
            g.fill(new RoundRectangle2D.Double(s * 0.09, s * 0.08, s * 0.82, s * 0.38, s * 0.3, s * 0.3));
        }

        // Download arrow.
        g.setColor(Color.WHITE);
        double shaftX = s * 0.5;
        double shaftTop = s * 0.20;
        double shaftBottom = s * 0.57;
        double headHalfWidth = s * 0.195;
        double headY = s * 0.455;
        double tipY = s * 0.705;
        double stroke = Math.max(1.6, s * 0.105);
        g.setStroke(new BasicStroke((float) stroke, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(new java.awt.geom.Line2D.Double(shaftX, shaftTop, shaftX, shaftBottom));

        Path2D head = new Path2D.Double();
        head.moveTo(shaftX - headHalfWidth, headY);
        head.lineTo(shaftX, tipY);
        head.lineTo(shaftX + headHalfWidth, headY);
        g.draw(head);

        // Tray / base line.
        double trayY = s * 0.80;
        double trayHalf = s * 0.285;
        g.setStroke(new BasicStroke((float) stroke, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(new java.awt.geom.Line2D.Double(shaftX - trayHalf, trayY, shaftX + trayHalf, trayY));

        g.dispose();
        return image;
    }
}
