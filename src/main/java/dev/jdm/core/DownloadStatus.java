package dev.jdm.core;

/** Lifecycle states of a download. */
public enum DownloadStatus {
    QUEUED,
    DOWNLOADING,
    PAUSED,
    COMPLETED,
    FAILED;

    public boolean isActive() {
        return this == QUEUED || this == DOWNLOADING;
    }

    public boolean isFinished() {
        return this == COMPLETED || this == FAILED;
    }
}
