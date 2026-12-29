package io.jenkins.plugins.diskexplorer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.FilePath;
import hudson.model.AsyncPeriodicWork;
import hudson.model.Computer;
import hudson.model.Executor;
import hudson.model.Item;
import hudson.model.ItemGroup;
import hudson.model.Job;
import hudson.model.TaskListener;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;

/**
 * Periodically and asynchronously scans {@code JENKINS_HOME} using throttled Java NIO
 * {@link Files#walkFileTree} (without following symlinks) and persists the resulting
 * {@link ScanSnapshot} to {@code $JENKINS_HOME/controller-disk-explorer-cache.json}.
 */
@Extension
public class ControllerDiskScanner extends AsyncPeriodicWork {

    private static final Logger LOGGER = Logger.getLogger(ControllerDiskScanner.class.getName());
    private static final String CACHE_FILE_NAME = "controller-disk-explorer-cache.json";
    private static final int THROTTLE_FILE_INTERVAL = 512;
    private static final long THROTTLE_SLEEP_MILLIS = 1L;
    private static final Pattern WORKSPACE_SUFFIX_PATTERN = Pattern.compile("^(.*?)@(libs|tmp|script|\\d+)$");

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private final AtomicBoolean scanning = new AtomicBoolean(false);
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
    private final AtomicLong startedAtMillis = new AtomicLong(0L);
    private final AtomicLong filesScanned = new AtomicLong(0L);
    private final AtomicLong bytesScanned = new AtomicLong(0L);
    private final AtomicReference<String> currentPath = new AtomicReference<>("");
    private final AtomicReference<String> lastError = new AtomicReference<>(null);
    private final AtomicReference<ScanSnapshot> latestSnapshot = new AtomicReference<>(null);

    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "controller-disk-explorer-scanner");
        thread.setDaemon(true);
        return thread;
    });

    public ControllerDiskScanner() {
        super("ControllerDiskScanner");
    }

    @NonNull
    public static ControllerDiskScanner get() {
        return ExtensionList.lookupSingleton(ControllerDiskScanner.class);
    }

    @Override
    public long getRecurrencePeriod() {
        return TimeUnit.HOURS.toMillis(6);
    }

    @Override
    protected void execute(TaskListener listener) {
        if (!scanning.compareAndSet(false, true)) {
            listener.getLogger().println("Controller Disk Explorer scan already in progress; skipping.");
            return;
        }
        try {
            runScanInternal();
        } finally {
            scanning.set(false);
        }
    }

    /**
     * Triggers an asynchronous scan if one is not already running.
     *
     * @return {@code true} if a new scan was started, {@code false} if one is already running.
     */
    public boolean triggerScan() {
        if (!scanning.compareAndSet(false, true)) {
            return false;
        }
        executor.execute(() -> {
            try {
                runScanInternal();
            } finally {
                scanning.set(false);
            }
        });
        return true;
    }

    /**
     * Requests cancellation of the currently running scan, if any.
     *
     * @return {@code true} if a scan is running and cancellation was requested.
     */
    public boolean cancelScan() {
        if (!scanning.get()) {
            return false;
        }
        cancelRequested.set(true);
        return true;
    }

    public boolean isScanning() {
        return scanning.get();
    }

    @NonNull
    public ScanProgress getProgress() {
        return new ScanProgress(
                scanning.get(),
                cancelRequested.get(),
                startedAtMillis.get(),
                filesScanned.get(),
                bytesScanned.get(),
                currentPath.get(),
                lastError.get());
    }

    @CheckForNull
    public ScanSnapshot getLatestSnapshot() {
        ScanSnapshot snapshot = latestSnapshot.get();
        if (snapshot == null) {
            snapshot = loadPersistedSnapshot();
            if (snapshot != null) {
                latestSnapshot.compareAndSet(null, snapshot);
            }
        }
        return latestSnapshot.get();
    }

    private void runScanInternal() {
        long start = System.currentTimeMillis();
        startedAtMillis.set(start);
        filesScanned.set(0L);
        bytesScanned.set(0L);
        currentPath.set("");
        cancelRequested.set(false);
        lastError.set(null);

        Jenkins jenkins = Jenkins.getInstanceOrNull();
        if (jenkins == null) {
            lastError.set("Jenkins instance is not available");
            return;
        }

        Path jenkinsHome = jenkins.getRootDir().toPath().toAbsolutePath().normalize();
        List<String> warnings = new ArrayList<>();

        long usableSpace = 0L;
        long totalPartition = 0L;
        try {
            FileStore store = Files.getFileStore(jenkinsHome);
            usableSpace = store.getUsableSpace();
            totalPartition = store.getTotalSpace();
        } catch (IOException e) {
            usableSpace = jenkinsHome.toFile().getUsableSpace();
            totalPartition = jenkinsHome.toFile().getTotalSpace();
        }

        Set<String> activeJobNames = collectActiveJobFullNames(jenkins);
        Set<Path> activeWorkspaces = collectActiveWorkspacePaths(jenkins);
        Map<String, String> workspacesTxt = loadWorkspacesTxt(jenkinsHome, warnings);

        List<DiskEntry> rootEntries = new ArrayList<>();
        EnumMap<DiskCategory, Long> categoryTotals = new EnumMap<>(DiskCategory.class);
        EnumMap<DiskCategory, Long> categoryFileCounts = new EnumMap<>(DiskCategory.class);
        for (DiskCategory cat : DiskCategory.values()) {
            categoryTotals.put(cat, 0L);
            categoryFileCounts.put(cat, 0L);
        }

        try {
            DiskEntry jobsEntry = scanJobsRoot(jenkins, jenkinsHome, activeJobNames, warnings);
            if (jobsEntry != null) {
                rootEntries.add(jobsEntry);
                accumulateCategory(categoryTotals, categoryFileCounts, DiskCategory.JOB, jobsEntry);
            }

            DiskEntry workspaceEntry =
                    scanWorkspaceRoot(jenkins, jenkinsHome, workspacesTxt, activeJobNames, activeWorkspaces, warnings);
            if (workspaceEntry != null) {
                rootEntries.add(workspaceEntry);
                accumulateCategory(categoryTotals, categoryFileCounts, DiskCategory.WORKSPACE, workspaceEntry);
            }

            DiskEntry toolsEntry = scanGenericRoot(jenkinsHome, "tools", "Tools", DiskCategory.TOOL, 2, warnings);
            if (toolsEntry != null) {
                rootEntries.add(toolsEntry);
                accumulateCategory(categoryTotals, categoryFileCounts, DiskCategory.TOOL, toolsEntry);
            }

            DiskEntry cachesEntry = scanGenericRoot(jenkinsHome, "caches", "Caches", DiskCategory.CACHE, 1, warnings);
            if (cachesEntry != null) {
                rootEntries.add(cachesEntry);
                accumulateCategory(categoryTotals, categoryFileCounts, DiskCategory.CACHE, cachesEntry);
            }

            DiskEntry pluginBackupsEntry = scanPluginBackups(jenkinsHome, warnings);
            if (pluginBackupsEntry != null) {
                rootEntries.add(pluginBackupsEntry);
                accumulateCategory(categoryTotals, categoryFileCounts, DiskCategory.OTHER, pluginBackupsEntry);
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Unexpected error during controller disk scan", e);
            lastError.set(e.getMessage());
            warnings.add("Scan error: " + e.getMessage());
        }

        long totalBytes = 0L;
        long totalFiles = 0L;
        for (DiskEntry root : rootEntries) {
            totalBytes += root.getSizeBytes();
            totalFiles += root.getFileCount();
        }

        List<DiskEntry> orphanedEntries = new ArrayList<>();
        for (DiskEntry root : rootEntries) {
            root.collectOrphaned(orphanedEntries);
        }
        long orphanedBytes = 0L;
        for (DiskEntry orphaned : orphanedEntries) {
            orphanedBytes += orphaned.getSizeBytes();
        }

        long duration = System.currentTimeMillis() - start;
        ScanSnapshot snapshot = new ScanSnapshot(
                System.currentTimeMillis(),
                duration,
                totalBytes,
                totalFiles,
                usableSpace,
                totalPartition,
                categoryTotals,
                categoryFileCounts,
                orphanedBytes,
                orphanedEntries.size(),
                rootEntries,
                warnings,
                cancelRequested.get());

        latestSnapshot.set(snapshot);
        persistSnapshot(jenkinsHome, snapshot);
    }

    private static void accumulateCategory(
            Map<DiskCategory, Long> totals, Map<DiskCategory, Long> counts, DiskCategory category, DiskEntry entry) {
        totals.put(category, totals.get(category) + entry.getSizeBytes());
        counts.put(category, counts.get(category) + entry.getFileCount());
    }

    @CheckForNull
    private DiskEntry scanJobsRoot(
            Jenkins jenkins, Path jenkinsHome, Set<String> activeJobNames, List<String> warnings) {
        Path jobsDir = jenkinsHome.resolve("jobs");
        if (!Files.isDirectory(jobsDir) || Files.isSymbolicLink(jobsDir)) {
            return null;
        }
        return scanJobsDirectory(jenkins, jenkinsHome, jobsDir, "", activeJobNames, warnings);
    }

    @NonNull
    private DiskEntry scanJobsDirectory(
            Jenkins jenkins,
            Path jenkinsHome,
            Path dir,
            String folderFullName,
            Set<String> activeJobNames,
            List<String> warnings) {
        List<DiskEntry> children = new ArrayList<>();
        long totalSize = 0L;
        long totalFiles = 0L;
        long latestModified = getLastModified(dir);

        List<Path> subDirs = listImmediateEntries(dir, warnings);
        for (Path entry : subDirs) {
            if (isCancelled()) {
                break;
            }
            if (Files.isSymbolicLink(entry)) {
                continue;
            }
            String name = getFileNameString(entry);
            if (Files.isDirectory(entry)) {
                String itemFullName = folderFullName.isEmpty() ? name : folderFullName + "/" + name;
                Path nestedJobs = entry.resolve("jobs");
                if (Files.isDirectory(nestedJobs) && !Files.isSymbolicLink(nestedJobs)) {
                    // Folder item containing nested jobs
                    DiskEntry nestedJobsEntry =
                            scanJobsDirectory(jenkins, jenkinsHome, nestedJobs, itemFullName, activeJobNames, warnings);
                    WalkStats otherStats =
                            walkDirectoryShallowExcluding(jenkinsHome, entry, Collections.singleton("jobs"), warnings);
                    long folderSize = nestedJobsEntry.getSizeBytes() + otherStats.sizeBytes;
                    long folderFiles = nestedJobsEntry.getFileCount() + otherStats.fileCount;
                    long folderMod = Math.max(nestedJobsEntry.getLastModifiedMillis(), otherStats.lastModifiedMillis);
                    DiskEntry folderEntry = new DiskEntry(
                            toRelativePath(jenkinsHome, entry),
                            name,
                            DiskCategory.JOB,
                            folderSize,
                            folderFiles,
                            folderMod,
                            false,
                            itemFullName,
                            false,
                            true,
                            nestedJobsEntry.getChildren());
                    children.add(folderEntry);
                    totalSize += folderSize;
                    totalFiles += folderFiles;
                    latestModified = Math.max(latestModified, folderMod);
                } else {
                    // Leaf job directory
                    List<DiskEntry> jobChildren = new ArrayList<>();
                    Path buildsDir = entry.resolve("builds");
                    long jobSize = 0L;
                    long jobFiles = 0L;
                    long jobMod = getLastModified(entry);
                    if (Files.isDirectory(buildsDir) && !Files.isSymbolicLink(buildsDir)) {
                        WalkStats buildsStats = walkDirectory(jenkinsHome, buildsDir, warnings);
                        jobChildren.add(new DiskEntry(
                                toRelativePath(jenkinsHome, buildsDir),
                                "builds",
                                DiskCategory.JOB,
                                buildsStats.sizeBytes,
                                buildsStats.fileCount,
                                buildsStats.lastModifiedMillis,
                                false,
                                itemFullName,
                                activeJobNames.contains(itemFullName),
                                true,
                                null));
                        jobSize += buildsStats.sizeBytes;
                        jobFiles += buildsStats.fileCount;
                        jobMod = Math.max(jobMod, buildsStats.lastModifiedMillis);
                    }
                    WalkStats otherStats = walkDirectoryShallowExcluding(
                            jenkinsHome, entry, Collections.singleton("builds"), warnings);
                    jobSize += otherStats.sizeBytes;
                    jobFiles += otherStats.fileCount;
                    jobMod = Math.max(jobMod, otherStats.lastModifiedMillis);

                    Item item = jenkins.getItemByFullName(itemFullName);
                    String resolvedOwner = item != null ? item.getFullName() : itemFullName;
                    boolean inUse = activeJobNames.contains(resolvedOwner);

                    children.add(new DiskEntry(
                            toRelativePath(jenkinsHome, entry),
                            name,
                            DiskCategory.JOB,
                            jobSize,
                            jobFiles,
                            jobMod,
                            false,
                            resolvedOwner,
                            inUse,
                            true,
                            jobChildren));
                    totalSize += jobSize;
                    totalFiles += jobFiles;
                    latestModified = Math.max(latestModified, jobMod);
                }
            } else if (Files.isRegularFile(entry)) {
                long size = getFileSize(entry);
                long mod = getLastModified(entry);
                totalSize += size;
                totalFiles += 1L;
                latestModified = Math.max(latestModified, mod);
                recordScannedFile(jenkinsHome, entry, size);
            }
        }

        children.sort(Comparator.comparingLong(DiskEntry::getSizeBytes).reversed());
        String relPath = toRelativePath(jenkinsHome, dir);
        String displayName = folderFullName.isEmpty() ? "Jobs" : getFileNameString(dir);
        return new DiskEntry(
                relPath,
                displayName,
                DiskCategory.JOB,
                totalSize,
                totalFiles,
                latestModified,
                false,
                folderFullName.isEmpty() ? null : folderFullName,
                false,
                true,
                children);
    }

    @CheckForNull
    private DiskEntry scanWorkspaceRoot(
            Jenkins jenkins,
            Path jenkinsHome,
            Map<String, String> workspacesTxt,
            Set<String> activeJobNames,
            Set<Path> activeWorkspaces,
            List<String> warnings) {
        Path wsRoot = jenkinsHome.resolve("workspace");
        if (!Files.isDirectory(wsRoot) || Files.isSymbolicLink(wsRoot)) {
            return null;
        }
        return scanWorkspaceDirectory(
                jenkins, jenkinsHome, wsRoot, wsRoot, workspacesTxt, activeJobNames, activeWorkspaces, warnings, true);
    }

    @NonNull
    private DiskEntry scanWorkspaceDirectory(
            Jenkins jenkins,
            Path jenkinsHome,
            Path wsRoot,
            Path dir,
            Map<String, String> workspacesTxt,
            Set<String> activeJobNames,
            Set<Path> activeWorkspaces,
            List<String> warnings,
            boolean isRoot) {
        List<DiskEntry> children = new ArrayList<>();
        long totalSize = 0L;
        long totalFiles = 0L;
        long latestModified = getLastModified(dir);

        for (Path entry : listImmediateEntries(dir, warnings)) {
            if (isCancelled()) {
                break;
            }
            if (Files.isSymbolicLink(entry)) {
                continue;
            }
            String name = getFileNameString(entry);
            if (Files.isRegularFile(entry)) {
                long size = getFileSize(entry);
                long mod = getLastModified(entry);
                totalSize += size;
                totalFiles += 1L;
                latestModified = Math.max(latestModified, mod);
                recordScannedFile(jenkinsHome, entry, size);
                continue;
            }
            if (!Files.isDirectory(entry)) {
                continue;
            }

            String relUnderWs = toRelativePath(wsRoot, entry);
            String baseName = stripWorkspaceSuffix(relUnderWs);
            String mappedOwner = resolveWorkspaceOwner(relUnderWs, name, baseName, workspacesTxt);
            Item mappedItem = mappedOwner != null ? jenkins.getItemByFullName(mappedOwner) : null;

            // Treat directory as a folder container if it maps to an ItemGroup (Folder / MultiBranchProject)
            // or if workspaces.txt / Jenkins items reference nested paths underneath it (e.g. PRESERVE_FOLDERS).
            boolean isFolderContainer = !relUnderWs.contains("@")
                    && (mappedItem instanceof ItemGroup<?>
                            || hasNestedWorkspaceReference(relUnderWs, workspacesTxt, jenkins));
            if (isFolderContainer) {
                DiskEntry folderNode = scanWorkspaceDirectory(
                        jenkins,
                        jenkinsHome,
                        wsRoot,
                        entry,
                        workspacesTxt,
                        activeJobNames,
                        activeWorkspaces,
                        warnings,
                        false);
                children.add(folderNode);
                totalSize += folderNode.getSizeBytes();
                totalFiles += folderNode.getFileCount();
                latestModified = Math.max(latestModified, folderNode.getLastModifiedMillis());
            } else {
                WalkStats stats = walkDirectory(jenkinsHome, entry, warnings);
                boolean orphaned = mappedItem == null;
                String owningJob = mappedItem != null ? mappedItem.getFullName() : mappedOwner;
                boolean inUse = isWorkspaceInUse(entry, owningJob, activeJobNames, activeWorkspaces);

                children.add(new DiskEntry(
                        toRelativePath(jenkinsHome, entry),
                        name,
                        DiskCategory.WORKSPACE,
                        stats.sizeBytes,
                        stats.fileCount,
                        stats.lastModifiedMillis,
                        orphaned,
                        owningJob,
                        inUse,
                        true,
                        null));
                totalSize += stats.sizeBytes;
                totalFiles += stats.fileCount;
                latestModified = Math.max(latestModified, stats.lastModifiedMillis);
            }
        }

        children.sort(Comparator.comparingLong(DiskEntry::getSizeBytes).reversed());
        return new DiskEntry(
                toRelativePath(jenkinsHome, dir),
                isRoot ? "Workspaces" : getFileNameString(dir),
                DiskCategory.WORKSPACE,
                totalSize,
                totalFiles,
                latestModified,
                false,
                null,
                false,
                true,
                children);
    }

    @CheckForNull
    private DiskEntry scanGenericRoot(
            Path jenkinsHome,
            String subDirName,
            String displayName,
            DiskCategory category,
            int maxChildDepth,
            List<String> warnings) {
        Path root = jenkinsHome.resolve(subDirName);
        if (!Files.isDirectory(root) || Files.isSymbolicLink(root)) {
            return null;
        }
        return scanGenericDirectory(jenkinsHome, root, displayName, category, maxChildDepth, warnings);
    }

    @NonNull
    private DiskEntry scanGenericDirectory(
            Path jenkinsHome,
            Path dir,
            String displayName,
            DiskCategory category,
            int remainingDepth,
            List<String> warnings) {
        if (remainingDepth <= 0) {
            WalkStats stats = walkDirectory(jenkinsHome, dir, warnings);
            return new DiskEntry(
                    toRelativePath(jenkinsHome, dir),
                    displayName,
                    category,
                    stats.sizeBytes,
                    stats.fileCount,
                    stats.lastModifiedMillis,
                    false,
                    null,
                    false,
                    true,
                    null);
        }

        List<DiskEntry> children = new ArrayList<>();
        long totalSize = 0L;
        long totalFiles = 0L;
        long latestModified = getLastModified(dir);

        for (Path entry : listImmediateEntries(dir, warnings)) {
            if (isCancelled()) {
                break;
            }
            if (Files.isSymbolicLink(entry)) {
                continue;
            }
            String name = getFileNameString(entry);
            if (Files.isDirectory(entry)) {
                DiskEntry child =
                        scanGenericDirectory(jenkinsHome, entry, name, category, remainingDepth - 1, warnings);
                children.add(child);
                totalSize += child.getSizeBytes();
                totalFiles += child.getFileCount();
                latestModified = Math.max(latestModified, child.getLastModifiedMillis());
            } else if (Files.isRegularFile(entry)) {
                long size = getFileSize(entry);
                long mod = getLastModified(entry);
                children.add(new DiskEntry(
                        toRelativePath(jenkinsHome, entry),
                        name,
                        category,
                        size,
                        1L,
                        mod,
                        false,
                        null,
                        false,
                        false,
                        null));
                totalSize += size;
                totalFiles += 1L;
                latestModified = Math.max(latestModified, mod);
                recordScannedFile(jenkinsHome, entry, size);
            }
        }

        children.sort(Comparator.comparingLong(DiskEntry::getSizeBytes).reversed());
        return new DiskEntry(
                toRelativePath(jenkinsHome, dir),
                displayName,
                category,
                totalSize,
                totalFiles,
                latestModified,
                false,
                null,
                false,
                true,
                children);
    }

    @CheckForNull
    private DiskEntry scanPluginBackups(Path jenkinsHome, List<String> warnings) {
        Path pluginsDir = jenkinsHome.resolve("plugins");
        if (!Files.isDirectory(pluginsDir) || Files.isSymbolicLink(pluginsDir)) {
            return null;
        }
        List<DiskEntry> children = new ArrayList<>();
        long totalSize = 0L;
        long totalFiles = 0L;
        long latestModified = getLastModified(pluginsDir);

        for (Path entry : listImmediateEntries(pluginsDir, warnings)) {
            if (isCancelled()) {
                break;
            }
            if (Files.isSymbolicLink(entry) || !Files.isRegularFile(entry)) {
                continue;
            }
            String name = getFileNameString(entry);
            if (name.toLowerCase(Locale.ROOT).endsWith(".bak")) {
                long size = getFileSize(entry);
                long mod = getLastModified(entry);
                children.add(new DiskEntry(
                        toRelativePath(jenkinsHome, entry),
                        name,
                        DiskCategory.OTHER,
                        size,
                        1L,
                        mod,
                        false,
                        null,
                        false,
                        false,
                        null));
                totalSize += size;
                totalFiles += 1L;
                latestModified = Math.max(latestModified, mod);
                recordScannedFile(jenkinsHome, entry, size);
            }
        }

        if (children.isEmpty()) {
            return null;
        }
        children.sort(Comparator.comparingLong(DiskEntry::getSizeBytes).reversed());
        return new DiskEntry(
                "plugins",
                "Plugin Backups (*.bak)",
                DiskCategory.OTHER,
                totalSize,
                totalFiles,
                latestModified,
                false,
                null,
                false,
                true,
                children);
    }

    private WalkStats walkDirectory(Path jenkinsHome, Path rootDir, List<String> warnings) {
        WalkStats stats = new WalkStats();
        try {
            Files.walkFileTree(
                    rootDir, EnumSet.noneOf(FileVisitOption.class), Integer.MAX_VALUE, new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                            if (isCancelled()) {
                                return FileVisitResult.TERMINATE;
                            }
                            if (attrs.isSymbolicLink() || Files.isSymbolicLink(dir)) {
                                return FileVisitResult.SKIP_SUBTREE;
                            }
                            stats.lastModifiedMillis = Math.max(
                                    stats.lastModifiedMillis,
                                    attrs.lastModifiedTime().toMillis());
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (isCancelled()) {
                                return FileVisitResult.TERMINATE;
                            }
                            if (attrs.isSymbolicLink() || Files.isSymbolicLink(file)) {
                                return FileVisitResult.CONTINUE;
                            }
                            long size = attrs.size();
                            stats.sizeBytes += size;
                            stats.fileCount += 1L;
                            stats.lastModifiedMillis = Math.max(
                                    stats.lastModifiedMillis,
                                    attrs.lastModifiedTime().toMillis());
                            if (!recordScannedFile(jenkinsHome, file, size)) {
                                return FileVisitResult.TERMINATE;
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException exc) {
                            warnings.add(
                                    "Failed to read " + toRelativePath(jenkinsHome, file) + ": " + exc.getMessage());
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException e) {
            warnings.add("Failed to walk " + toRelativePath(jenkinsHome, rootDir) + ": " + e.getMessage());
        }
        return stats;
    }

    private WalkStats walkDirectoryShallowExcluding(
            Path jenkinsHome, Path dir, Set<String> excludedSubdirs, List<String> warnings) {
        WalkStats total = new WalkStats();
        for (Path entry : listImmediateEntries(dir, warnings)) {
            if (isCancelled()) {
                break;
            }
            if (Files.isSymbolicLink(entry)) {
                continue;
            }
            String name = getFileNameString(entry);
            if (excludedSubdirs.contains(name)) {
                continue;
            }
            if (Files.isDirectory(entry)) {
                WalkStats sub = walkDirectory(jenkinsHome, entry, warnings);
                total.sizeBytes += sub.sizeBytes;
                total.fileCount += sub.fileCount;
                total.lastModifiedMillis = Math.max(total.lastModifiedMillis, sub.lastModifiedMillis);
            } else if (Files.isRegularFile(entry)) {
                long size = getFileSize(entry);
                total.sizeBytes += size;
                total.fileCount += 1L;
                total.lastModifiedMillis = Math.max(total.lastModifiedMillis, getLastModified(entry));
                recordScannedFile(jenkinsHome, entry, size);
            }
        }
        return total;
    }

    private boolean recordScannedFile(Path jenkinsHome, Path file, long sizeBytes) {
        long count = filesScanned.incrementAndGet();
        bytesScanned.addAndGet(sizeBytes);
        if ((count & (THROTTLE_FILE_INTERVAL - 1)) == 0L) {
            currentPath.set(toRelativePath(jenkinsHome, file));
            try {
                Thread.sleep(THROTTLE_SLEEP_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return !isCancelled();
    }

    private boolean isCancelled() {
        return cancelRequested.get() || Thread.currentThread().isInterrupted();
    }

    private static Set<String> collectActiveJobFullNames(Jenkins jenkins) {
        Set<String> active = new HashSet<>();
        for (Job<?, ?> job : jenkins.getAllItems(Job.class)) {
            if (job.isBuilding()) {
                active.add(job.getFullName());
            }
        }
        return active;
    }

    private static Set<Path> collectActiveWorkspacePaths(Jenkins jenkins) {
        Set<Path> activePaths = new HashSet<>();
        for (Computer computer : jenkins.getComputers()) {
            collectExecutorWorkspaces(computer.getExecutors(), activePaths);
            collectExecutorWorkspaces(computer.getOneOffExecutors(), activePaths);
        }
        return activePaths;
    }

    private static void collectExecutorWorkspaces(List<? extends Executor> executors, Set<Path> out) {
        for (Executor exec : executors) {
            if (exec.isBusy()) {
                FilePath ws = exec.getCurrentWorkspace();
                if (ws != null && !ws.isRemote()) {
                    try {
                        out.add(Path.of(ws.getRemote()).toAbsolutePath().normalize());
                    } catch (RuntimeException ignored) {
                        // Ignore malformed remote path
                    }
                }
            }
        }
    }

    private static boolean isWorkspaceInUse(
            Path wsDir,
            @CheckForNull String owningJobFullName,
            Set<String> activeJobNames,
            Set<Path> activeWorkspaces) {
        if (owningJobFullName != null && activeJobNames.contains(owningJobFullName)) {
            return true;
        }
        Path normalized = wsDir.toAbsolutePath().normalize();
        for (Path active : activeWorkspaces) {
            if (active.startsWith(normalized) || normalized.startsWith(active)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasNestedWorkspaceReference(
            String relUnderWs, Map<String, String> workspacesTxt, Jenkins jenkins) {
        String prefix = relUnderWs + "/";
        for (String wsPath : workspacesTxt.keySet()) {
            if (wsPath.startsWith(prefix)) {
                return true;
            }
        }
        Item direct = jenkins.getItemByFullName(relUnderWs);
        return direct instanceof ItemGroup<?>;
    }

    private static Map<String, String> loadWorkspacesTxt(Path jenkinsHome, List<String> warnings) {
        Map<String, String> map = new HashMap<>();
        Path wsTxt = jenkinsHome.resolve("workspace").resolve("workspaces.txt");
        if (!Files.isRegularFile(wsTxt)) {
            wsTxt = jenkinsHome.resolve("workspaces.txt");
        }
        if (!Files.isRegularFile(wsTxt) || Files.isSymbolicLink(wsTxt)) {
            return map;
        }
        try {
            List<String> lines = Files.readAllLines(wsTxt, StandardCharsets.UTF_8);
            List<String> nonCommentLines = new ArrayList<>();
            for (String rawLine : lines) {
                String line = rawLine.trim();
                if (!line.isEmpty() && !line.startsWith("#")) {
                    nonCommentLines.add(line);
                }
            }
            int i = 0;
            while (i < nonCommentLines.size()) {
                String line = nonCommentLines.get(i);
                int eqIdx = line.indexOf('=');
                if (eqIdx > 0 && eqIdx < line.length() - 1) {
                    String key = line.substring(0, eqIdx).trim().replace('\\', '/');
                    String val = line.substring(eqIdx + 1).trim();
                    if (!key.isEmpty() && !val.isEmpty()) {
                        map.put(key, val);
                    }
                    i++;
                    continue;
                }
                // branch-api WorkspaceLocatorImpl format: alternating pairs of lines
                // line 1 = TopLevelItem#getFullName, line 2 = workspace-relative path
                if (i + 1 < nonCommentLines.size()) {
                    String nextLine = nonCommentLines.get(i + 1).replace('\\', '/');
                    if (nextLine.indexOf('=') < 0) {
                        map.put(nextLine, line);
                        i += 2;
                        continue;
                    }
                }
                int spaceIdx = line.indexOf(' ');
                if (spaceIdx > 0 && spaceIdx < line.length() - 1) {
                    String key = line.substring(0, spaceIdx).trim().replace('\\', '/');
                    String val = line.substring(spaceIdx + 1).trim();
                    if (!key.isEmpty() && !val.isEmpty()) {
                        map.put(key, val);
                    }
                }
                i++;
            }
        } catch (IOException e) {
            warnings.add("Failed to read workspaces.txt: " + e.getMessage());
        }
        return map;
    }

    @CheckForNull
    private static String resolveWorkspaceOwner(
            String relUnderWs, String dirName, String baseName, Map<String, String> workspacesTxt) {
        String mapped = workspacesTxt.get(relUnderWs);
        if (mapped != null) {
            return mapped;
        }
        mapped = workspacesTxt.get(dirName);
        if (mapped != null) {
            return mapped;
        }
        mapped = workspacesTxt.get(baseName);
        if (mapped != null) {
            return mapped;
        }
        return baseName.isEmpty() ? null : baseName;
    }

    @NonNull
    static String stripWorkspaceSuffix(@NonNull String name) {
        Matcher matcher = WORKSPACE_SUFFIX_PATTERN.matcher(name);
        if (matcher.matches()) {
            return matcher.group(1);
        }
        return name;
    }

    private static List<Path> listImmediateEntries(Path dir, List<String> warnings) {
        List<Path> result = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            stream.forEach(result::add);
        } catch (IOException e) {
            warnings.add("Failed to list " + dir.getFileName() + ": " + e.getMessage());
        }
        return result;
    }

    private static String getFileNameString(Path path) {
        Path fileName = path.getFileName();
        return fileName != null ? fileName.toString() : "";
    }

    private static long getFileSize(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return 0L;
        }
    }

    private static long getLastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static String toRelativePath(Path base, Path target) {
        return base.relativize(target).toString().replace('\\', '/');
    }

    private void persistSnapshot(Path jenkinsHome, ScanSnapshot snapshot) {
        Path cacheFile = jenkinsHome.resolve(CACHE_FILE_NAME);
        Path tmpFile = jenkinsHome.resolve(CACHE_FILE_NAME + ".tmp");
        try {
            OBJECT_MAPPER.writeValue(tmpFile.toFile(), snapshot);
            try {
                Files.move(tmpFile, cacheFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicEx) {
                Files.move(tmpFile, cacheFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Failed to persist disk scan cache to " + cacheFile, e);
            try {
                Files.deleteIfExists(tmpFile);
            } catch (IOException ignored) {
                // Ignore cleanup failure
            }
        }
    }

    @CheckForNull
    private ScanSnapshot loadPersistedSnapshot() {
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        if (jenkins == null) {
            return null;
        }
        Path cacheFile = jenkins.getRootDir().toPath().resolve(CACHE_FILE_NAME);
        if (!Files.isRegularFile(cacheFile) || Files.isSymbolicLink(cacheFile)) {
            return null;
        }
        try {
            return OBJECT_MAPPER.readValue(cacheFile.toFile(), ScanSnapshot.class);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Failed to load persisted disk scan cache from " + cacheFile, e);
            return null;
        }
    }

    private static final class WalkStats {
        long sizeBytes;
        long fileCount;
        long lastModifiedMillis;
    }
}
