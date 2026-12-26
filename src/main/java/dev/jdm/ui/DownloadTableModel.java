package dev.jdm.ui;

import dev.jdm.core.DownloadSnapshot;
import dev.jdm.core.DownloadStatus;
import dev.jdm.util.Formats;
import java.util.List;
import javax.swing.table.AbstractTableModel;

/** Table model exposing the current filtered list of download snapshots. */
final class DownloadTableModel extends AbstractTableModel {
    static final int COL_FILE = 0;
    static final int COL_SIZE = 1;
    static final int COL_PROGRESS = 2;
    static final int COL_SPEED = 3;
    static final int COL_ETA = 4;
    static final int COL_STATUS = 5;
    private static final String[] COLUMNS = {"File", "Size", "Progress", "Speed", "ETA", "Status"};

    private List<DownloadSnapshot> rows = List.of();

    void setDownloads(List<DownloadSnapshot> downloads) {
        this.rows = List.copyOf(downloads);
        fireTableDataChanged();
    }

    DownloadSnapshot getDownloadAt(int row) {
        return rows.get(row);
    }

    @Override
    public int getRowCount() {
        return rows.size();
    }

    @Override
    public int getColumnCount() {
        return COLUMNS.length;
    }

    @Override
    public String getColumnName(int column) {
        return COLUMNS[column];
    }

    @Override
    public Object getValueAt(int rowIndex, int columnIndex) {
        DownloadSnapshot d = rows.get(rowIndex);
        return switch (columnIndex) {
            case COL_FILE -> d;
            case COL_SIZE -> d.size() >= 0 ? Formats.bytes(d.size()) : "—";
            case COL_PROGRESS -> Formats.percent(d.progress());
            case COL_SPEED -> d.status() == DownloadStatus.DOWNLOADING && d.speedBps() > 0
                    ? Formats.speed(d.speedBps()) : "—";
            case COL_ETA -> d.status() == DownloadStatus.DOWNLOADING && d.etaSeconds() >= 0
                    ? Formats.eta(d.etaSeconds()) : "—";
            case COL_STATUS -> UiTheme.statusLabel(d.status());
            default -> "";
        };
    }
}
