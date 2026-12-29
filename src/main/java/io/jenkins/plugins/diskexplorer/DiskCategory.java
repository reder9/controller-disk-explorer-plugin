package io.jenkins.plugins.diskexplorer;

import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * Categories of controller disk usage tracked by Controller Disk Explorer.
 */
public enum DiskCategory {
    JOB("Jobs"),
    WORKSPACE("Workspaces"),
    TOOL("Tools"),
    CACHE("Caches"),
    OTHER("Other");

    private final String displayName;

    DiskCategory(@NonNull String displayName) {
        this.displayName = displayName;
    }

    @NonNull
    public String getDisplayName() {
        return displayName;
    }
}
