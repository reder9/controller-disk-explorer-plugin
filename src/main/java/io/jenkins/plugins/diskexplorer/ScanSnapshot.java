package io.jenkins.plugins.diskexplorer;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable snapshot of controller disk usage produced by {@link ControllerDiskScanner}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class ScanSnapshot {

    private final long timestampMillis;
    private final long durationMillis;
    private final long totalBytes;
    private final long totalFiles;
    private final long usableSpaceBytes;
    private final long totalPartitionBytes;
    private final Map<DiskCategory, Long> categoryTotals;
    private final Map<DiskCategory, Long> categoryFileCounts;
    private final long orphanedBytes;
    private final int orphanedCount;
    private final List<DiskEntry> entries;
    private final List<String> warnings;
    private final boolean cancelled;

    @JsonCreator
    public ScanSnapshot(
            @JsonProperty("timestampMillis") long timestampMillis,
            @JsonProperty("durationMillis") long durationMillis,
            @JsonProperty("totalBytes") long totalBytes,
            @JsonProperty("totalFiles") long totalFiles,
            @JsonProperty("usableSpaceBytes") long usableSpaceBytes,
            @JsonProperty("totalPartitionBytes") long totalPartitionBytes,
            @JsonProperty("categoryTotals") @CheckForNull Map<DiskCategory, Long> categoryTotals,
            @JsonProperty("categoryFileCounts") @CheckForNull Map<DiskCategory, Long> categoryFileCounts,
            @JsonProperty("orphanedBytes") long orphanedBytes,
            @JsonProperty("orphanedCount") int orphanedCount,
            @JsonProperty("entries") @CheckForNull List<DiskEntry> entries,
            @JsonProperty("warnings") @CheckForNull List<String> warnings,
            @JsonProperty("cancelled") boolean cancelled) {
        this.timestampMillis = Math.max(0L, timestampMillis);
        this.durationMillis = Math.max(0L, durationMillis);
        this.totalBytes = Math.max(0L, totalBytes);
        this.totalFiles = Math.max(0L, totalFiles);
        this.usableSpaceBytes = Math.max(0L, usableSpaceBytes);
        this.totalPartitionBytes = Math.max(0L, totalPartitionBytes);
        this.categoryTotals = copyCategoryMap(categoryTotals);
        this.categoryFileCounts = copyCategoryMap(categoryFileCounts);
        this.orphanedBytes = Math.max(0L, orphanedBytes);
        this.orphanedCount = Math.max(0, orphanedCount);
        this.entries = entries == null || entries.isEmpty()
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(entries));
        this.warnings = warnings == null || warnings.isEmpty()
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(warnings));
        this.cancelled = cancelled;
        linkParents();
    }

    private static Map<DiskCategory, Long> copyCategoryMap(@CheckForNull Map<DiskCategory, Long> source) {
        EnumMap<DiskCategory, Long> copy = new EnumMap<>(DiskCategory.class);
        for (DiskCategory cat : DiskCategory.values()) {
            long val = source != null && source.get(cat) != null ? source.get(cat) : 0L;
            copy.put(cat, Math.max(0L, val));
        }
        return Collections.unmodifiableMap(copy);
    }

    private void linkParents() {
        for (DiskEntry entry : entries) {
            entry.linkParents(null);
        }
    }

    public long getTimestampMillis() {
        return timestampMillis;
    }

    public long getDurationMillis() {
        return durationMillis;
    }

    public long getTotalBytes() {
        return totalBytes;
    }

    public long getTotalFiles() {
        return totalFiles;
    }

    public long getUsableSpaceBytes() {
        return usableSpaceBytes;
    }

    public long getTotalPartitionBytes() {
        return totalPartitionBytes;
    }

    @NonNull
    public Map<DiskCategory, Long> getCategoryTotals() {
        return categoryTotals;
    }

    @NonNull
    public Map<DiskCategory, Long> getCategoryFileCounts() {
        return categoryFileCounts;
    }

    public long getOrphanedBytes() {
        return orphanedBytes;
    }

    public int getOrphanedCount() {
        return orphanedCount;
    }

    @NonNull
    public List<DiskEntry> getEntries() {
        return entries;
    }

    @NonNull
    public List<String> getWarnings() {
        return warnings;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    @CheckForNull
    public DiskEntry findByRelativePath(@NonNull String relativePath) {
        for (DiskEntry entry : entries) {
            DiskEntry found = entry.findByRelativePath(relativePath);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    @JsonIgnore
    @NonNull
    public List<DiskEntry> getOrphanedEntries() {
        List<DiskEntry> orphaned = new ArrayList<>();
        for (DiskEntry entry : entries) {
            entry.collectOrphaned(orphaned);
        }
        orphaned.sort(Comparator.comparingLong(DiskEntry::getSizeBytes).reversed());
        return Collections.unmodifiableList(orphaned);
    }

    @JsonIgnore
    @NonNull
    public List<DiskEntry> getLargestLeafEntries(int limit) {
        List<DiskEntry> all = new ArrayList<>();
        for (DiskEntry entry : entries) {
            entry.collectAll(all);
        }
        List<DiskEntry> leaves = new ArrayList<>();
        for (DiskEntry entry : all) {
            if (entry.getChildren().isEmpty() && entry.getSizeBytes() > 0) {
                leaves.add(entry);
            }
        }
        leaves.sort(Comparator.comparingLong(DiskEntry::getSizeBytes).reversed());
        if (limit > 0 && leaves.size() > limit) {
            return Collections.unmodifiableList(new ArrayList<>(leaves.subList(0, limit)));
        }
        return Collections.unmodifiableList(leaves);
    }
}
