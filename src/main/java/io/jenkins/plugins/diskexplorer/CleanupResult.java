package io.jenkins.plugins.diskexplorer;

import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * Outcome of a safe deletion request executed by {@link DiskCleanupService}.
 */
public final class CleanupResult {

    private final boolean success;
    private final String relativePath;
    private final long freedBytes;
    private final long filesDeleted;
    private final String message;

    public CleanupResult(
            boolean success,
            @NonNull String relativePath,
            long freedBytes,
            long filesDeleted,
            @NonNull String message) {
        this.success = success;
        this.relativePath = relativePath;
        this.freedBytes = Math.max(0L, freedBytes);
        this.filesDeleted = Math.max(0L, filesDeleted);
        this.message = message;
    }

    public boolean isSuccess() {
        return success;
    }

    @NonNull
    public String getRelativePath() {
        return relativePath;
    }

    public long getFreedBytes() {
        return freedBytes;
    }

    public long getFilesDeleted() {
        return filesDeleted;
    }

    @NonNull
    public String getMessage() {
        return message;
    }
}
