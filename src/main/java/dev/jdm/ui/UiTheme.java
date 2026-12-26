package dev.jdm.ui;

import com.formdev.flatlaf.FlatClientProperties;
import com.formdev.flatlaf.FlatLaf;
import dev.jdm.core.DownloadStatus;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Font;
import javax.swing.AbstractButton;
import javax.swing.UIManager;

/** Central colour and font palette that follows the active FlatLaf light/dark theme. */
final class UiTheme {
    private UiTheme() {}

    static boolean dark() {
        return FlatLaf.isLafDark();
    }

    static Color bg() {
        return dark() ? new Color(0x0B1220) : new Color(0xF4F6FB);
    }

    static Color surface() {
        return dark() ? new Color(0x111A2E) : Color.WHITE;
    }

    static Color surfaceAlt() {
        return dark() ? new Color(0x162238) : new Color(0xF8FAFC);
    }

    static Color border() {
        return dark() ? new Color(0x243247) : new Color(0xE2E8F0);
    }

    static Color text() {
        return dark() ? new Color(0xF1F5F9) : new Color(0x0F172A);
    }

    static Color muted() {
        return dark() ? new Color(0x94A3B8) : new Color(0x64748B);
    }

    static Color primary() {
        return dark() ? new Color(0x60A5FA) : new Color(0x2563EB);
    }

    static Color primaryStrong() {
        return dark() ? new Color(0x3B82F6) : new Color(0x1D4ED8);
    }

    static Color primarySoft() {
        return dark() ? new Color(0x1B3355) : new Color(0xDBEAFE);
    }

    static Color success() {
        return dark() ? new Color(0x4ADE80) : new Color(0x15803D);
    }

    static Color successSoft() {
        return dark() ? new Color(0x123A2B) : new Color(0xDCFCE7);
    }

    static Color warning() {
        return dark() ? new Color(0xFBBF24) : new Color(0xB45309);
    }

    static Color warningSoft() {
        return dark() ? new Color(0x3B2F14) : new Color(0xFEF3C7);
    }

    static Color danger() {
        return dark() ? new Color(0xF87171) : new Color(0xDC2626);
    }

    static Color dangerSoft() {
        return dark() ? new Color(0x3B1C1C) : new Color(0xFEE2E2);
    }

    static Color track() {
        return dark() ? new Color(0x1F2D42) : new Color(0xE2E8F0);
    }

    static Color selection() {
        return dark() ? new Color(0x1C3557) : new Color(0xEAF2FF);
    }

    static Color rowHover() {
        return dark() ? new Color(0x14203A) : new Color(0xF8FAFF);
    }

    static Color slateSoft() {
        return dark() ? new Color(0x243247) : new Color(0xF1F5F9);
    }

    static Font font(int style, float size) {
        Font base = UIManager.getFont("Label.font");
        if (base == null) {
            base = new Font(Font.SANS_SERIF, Font.PLAIN, 13);
        }
        return base.deriveFont(style, size);
    }

    static Color statusColor(DownloadStatus status) {
        return switch (status) {
            case DOWNLOADING -> primary();
            case QUEUED -> muted();
            case PAUSED -> warning();
            case COMPLETED -> success();
            case FAILED -> danger();
        };
    }

    static Color statusSoft(DownloadStatus status) {
        return switch (status) {
            case DOWNLOADING -> primarySoft();
            case QUEUED -> slateSoft();
            case PAUSED -> warningSoft();
            case COMPLETED -> successSoft();
            case FAILED -> dangerSoft();
        };
    }

    static String statusLabel(DownloadStatus status) {
        return switch (status) {
            case DOWNLOADING -> "Downloading";
            case QUEUED -> "Queued";
            case PAUSED -> "Paused";
            case COMPLETED -> "Completed";
            case FAILED -> "Failed";
        };
    }

    static void styleAccent(AbstractButton button) {
        button.putClientProperty(FlatClientProperties.STYLE, """
                background: #2563EB;
                foreground: #FFFFFF;
                hoverBackground: #1D4ED8;
                pressedBackground: #1E40AF;
                disabledBackground: #93C5FD;
                disabledText: #EFF6FF;
                """);
        button.setFont(font(Font.BOLD, 13f));
        button.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        button.setFocusable(false);
    }

    static void styleToolbar(AbstractButton button) {
        button.putClientProperty(FlatClientProperties.BUTTON_TYPE, FlatClientProperties.BUTTON_TYPE_TOOLBAR_BUTTON);
        button.setFocusable(false);
        button.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
    }
}
