package dev.jdm.core;

/** Receives engine state changes. Callbacks may run on engine threads, never assume the EDT. */
public interface DownloadListener {
    default void onDownloadUpdated(DownloadSnapshot download) {}

    default void onDownloadCompleted(DownloadSnapshot download) {}

    default void onDownloadFailed(DownloadSnapshot download) {}
}
