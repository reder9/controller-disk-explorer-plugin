package io.jenkins.plugins.diskexplorer;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * Current execution state of {@link ControllerDiskScanner}.
 */
public final class ScanProgress {

    private final boolean scanning;
    private final boolean cancelled;
    private final long startedAtMillis;
    private final long filesScanned;
    private final long bytesScanned;
    private final String currentPath;
    private final String lastError;

    public ScanProgress(
            boolean scanning,
            boolean cancelled,
            long startedAtMillis,
            long filesScanned,
            long bytesScanned,
            @NonNull String currentPath,
            @CheckForNull String lastError) {
        this.scanning = scanning;
        this.cancelled = cancelled;
        this.startedAtMillis = startedAtMillis;
        this.filesScanned = filesScanned;
        this.bytesScanned = bytesScanned;
        this.currentPath = currentPath;
        this.lastError = lastError;
    }

    public boolean isScanning() {
        return scanning;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    public long getStartedAtMillis() {
        return startedAtMillis;
    }

    public long getFilesScanned() {
        return filesScanned;
    }

    public long getBytesScanned() {
        return bytesScanned;
    }

    @NonNull
    public String getCurrentPath() {
        return currentPath;
    }

    @CheckForNull
    public String getLastError() {
        return lastError;
    }
}
