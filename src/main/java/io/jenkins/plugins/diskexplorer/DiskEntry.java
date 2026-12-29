package io.jenkins.plugins.diskexplorer;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Represents a directory or file entry under {@code JENKINS_HOME} with aggregated size,
 * file count, ownership, and hierarchy metadata.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class DiskEntry {

    private final String path;
    private final String displayName;
    private final DiskCategory category;
    private final long sizeBytes;
    private final long fileCount;
    private final long lastModifiedMillis;
    private final boolean orphaned;
    private final String owningJobFullName;
    private final boolean inUse;
    private final boolean directory;
    private final List<DiskEntry> children;

    @JsonIgnore
    private transient DiskEntry parent;

    @JsonCreator
    public DiskEntry(
            @JsonProperty("path") @NonNull String path,
            @JsonProperty("displayName") @NonNull String displayName,
            @JsonProperty("category") @NonNull DiskCategory category,
            @JsonProperty("sizeBytes") long sizeBytes,
            @JsonProperty("fileCount") long fileCount,
            @JsonProperty("lastModifiedMillis") long lastModifiedMillis,
            @JsonProperty("orphaned") boolean orphaned,
            @JsonProperty("owningJobFullName") @CheckForNull String owningJobFullName,
            @JsonProperty("inUse") boolean inUse,
            @JsonProperty("directory") boolean directory,
            @JsonProperty("children") @CheckForNull List<DiskEntry> children) {
        this.path = Objects.requireNonNull(path, "path");
        this.displayName = Objects.requireNonNull(displayName, "displayName");
        this.category = Objects.requireNonNull(category, "category");
        this.sizeBytes = Math.max(0L, sizeBytes);
        this.fileCount = Math.max(0L, fileCount);
        this.lastModifiedMillis = Math.max(0L, lastModifiedMillis);
        this.orphaned = orphaned;
        this.owningJobFullName = owningJobFullName;
        this.inUse = inUse;
        this.directory = directory;
        this.children = children == null || children.isEmpty()
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(children));
    }

    @NonNull
    public String getPath() {
        return path;
    }

    @NonNull
    public String getDisplayName() {
        return displayName;
    }

    @NonNull
    public DiskCategory getCategory() {
        return category;
    }

    public long getSizeBytes() {
        return sizeBytes;
    }

    public long getFileCount() {
        return fileCount;
    }

    public long getLastModifiedMillis() {
        return lastModifiedMillis;
    }

    public boolean isOrphaned() {
        return orphaned;
    }

    @CheckForNull
    public String getOwningJobFullName() {
        return owningJobFullName;
    }

    public boolean isInUse() {
        return inUse;
    }

    public boolean isDirectory() {
        return directory;
    }

    @NonNull
    public List<DiskEntry> getChildren() {
        return children;
    }

    @JsonIgnore
    @CheckForNull
    public DiskEntry getParent() {
        return parent;
    }

    void linkParents(@CheckForNull DiskEntry parentEntry) {
        this.parent = parentEntry;
        for (DiskEntry child : children) {
            child.linkParents(this);
        }
    }

    @CheckForNull
    public DiskEntry findByRelativePath(@NonNull String relativePath) {
        if (path.equals(relativePath)) {
            return this;
        }
        for (DiskEntry child : children) {
            DiskEntry found = child.findByRelativePath(relativePath);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    public void collectOrphaned(@NonNull List<DiskEntry> out) {
        if (orphaned) {
            out.add(this);
        }
        for (DiskEntry child : children) {
            child.collectOrphaned(out);
        }
    }

    public void collectAll(@NonNull List<DiskEntry> out) {
        out.add(this);
        for (DiskEntry child : children) {
            child.collectAll(out);
        }
    }
}
