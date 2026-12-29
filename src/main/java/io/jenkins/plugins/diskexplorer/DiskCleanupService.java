package io.jenkins.plugins.diskexplorer;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.FilePath;
import hudson.model.Computer;
import hudson.model.Executor;
import hudson.model.Job;
import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;

/**
 * Provides safe, administrator-only deletion of eligible controller disk entries under
 * {@code JENKINS_HOME} with strict path canonicalization, containment checks,
 * active-build/workspace-lease guards, and audit logging.
 */
@Extension
public class DiskCleanupService {

    private static final Logger LOGGER = Logger.getLogger(DiskCleanupService.class.getName());

    @NonNull
    public static DiskCleanupService get() {
        return ExtensionList.lookupSingleton(DiskCleanupService.class);
    }

    /**
     * Safely deletes the file or directory at {@code relativePath} (relative to {@code JENKINS_HOME}).
     * Requires {@link Jenkins#ADMINISTER}.
     */
    @NonNull
    public CleanupResult deleteEntry(@NonNull String relativePath) {
        Jenkins jenkins = Jenkins.get();
        jenkins.checkPermission(Jenkins.ADMINISTER);

        String actor = Jenkins.getAuthentication2().getName();
        String normalizedInput = normalizeRelativePath(relativePath);
        if (normalizedInput == null) {
            LOGGER.log(Level.WARNING, "Rejected unsafe disk cleanup path from user={0}: {1}", new Object[] {
                actor, relativePath
            });
            return new CleanupResult(false, relativePath, 0L, 0L, "Invalid or unsafe relative path.");
        }

        Path jenkinsHome;
        try {
            jenkinsHome = jenkins.getRootDir().toPath().toRealPath();
        } catch (IOException e) {
            return new CleanupResult(
                    false, normalizedInput, 0L, 0L, "Unable to resolve JENKINS_HOME: " + e.getMessage());
        }

        Path candidate = jenkinsHome.resolve(normalizedInput).normalize();
        if (!Files.exists(candidate)) {
            return new CleanupResult(false, normalizedInput, 0L, 0L, "Target path does not exist.");
        }
        if (Files.isSymbolicLink(candidate)) {
            LOGGER.log(Level.WARNING, "Rejected symlink cleanup attempt from user={0}: {1}", new Object[] {
                actor, normalizedInput
            });
            return new CleanupResult(false, normalizedInput, 0L, 0L, "Refusing to delete symbolic link target.");
        }

        Path realTarget;
        try {
            realTarget = candidate.toRealPath();
        } catch (IOException e) {
            return new CleanupResult(
                    false, normalizedInput, 0L, 0L, "Unable to canonicalize target path: " + e.getMessage());
        }

        if (!isAllowedTarget(jenkinsHome, realTarget)) {
            LOGGER.log(Level.WARNING, "Rejected disallowed disk cleanup target from user={0}: {1}", new Object[] {
                actor, normalizedInput
            });
            return new CleanupResult(
                    false,
                    normalizedInput,
                    0L,
                    0L,
                    "Target path is outside allowed cleanup directories (jobs, workspace, tools, caches, plugins/*.bak).");
        }

        String inUseReason = checkInUse(jenkins, jenkinsHome, realTarget);
        if (inUseReason != null) {
            LOGGER.log(Level.WARNING, "Blocked cleanup of in-use path from user={0}, path={1}: {2}", new Object[] {
                actor, normalizedInput, inUseReason
            });
            return new CleanupResult(false, normalizedInput, 0L, 0L, inUseReason);
        }

        AtomicLong freedBytes = new AtomicLong(0L);
        AtomicLong filesDeleted = new AtomicLong(0L);
        try {
            if (Files.isRegularFile(realTarget)) {
                long size = Files.size(realTarget);
                Files.delete(realTarget);
                freedBytes.set(size);
                filesDeleted.set(1L);
            } else {
                Files.walkFileTree(
                        realTarget,
                        EnumSet.noneOf(FileVisitOption.class),
                        Integer.MAX_VALUE,
                        new SimpleFileVisitor<>() {
                            @Override
                            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                                if (attrs.isSymbolicLink() || Files.isSymbolicLink(dir)) {
                                    return FileVisitResult.SKIP_SUBTREE;
                                }
                                return FileVisitResult.CONTINUE;
                            }

                            @Override
                            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                                long size = attrs.isSymbolicLink() ? 0L : attrs.size();
                                if (Files.deleteIfExists(file)) {
                                    freedBytes.addAndGet(size);
                                    filesDeleted.incrementAndGet();
                                }
                                return FileVisitResult.CONTINUE;
                            }

                            @Override
                            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                                if (exc != null) {
                                    throw exc;
                                }
                                Files.deleteIfExists(dir);
                                return FileVisitResult.CONTINUE;
                            }
                        });
            }
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Disk cleanup failed for user=" + actor + ", path=" + normalizedInput, e);
            return new CleanupResult(
                    false, normalizedInput, freedBytes.get(), filesDeleted.get(), "Deletion failed: " + e.getMessage());
        }

        LOGGER.log(Level.INFO, "AUDIT: user={0} deleted path={1} freedBytes={2} filesDeleted={3}", new Object[] {
            actor, normalizedInput, freedBytes.get(), filesDeleted.get()
        });

        return new CleanupResult(
                true,
                normalizedInput,
                freedBytes.get(),
                filesDeleted.get(),
                "Deleted " + normalizedInput + " (" + filesDeleted.get() + " files, " + freedBytes.get() + " bytes).");
    }

    /**
     * Triggers Jenkins' configured build retention ({@link Job#logRotate()}) for a job.
     * Requires {@link Jenkins#ADMINISTER}.
     */
    @NonNull
    public CleanupResult runLogRotation(@NonNull String jobFullName) {
        Jenkins jenkins = Jenkins.get();
        jenkins.checkPermission(Jenkins.ADMINISTER);

        String actor = Jenkins.getAuthentication2().getName();
        String trimmed = jobFullName.trim();
        if (trimmed.isEmpty()) {
            return new CleanupResult(false, "", 0L, 0L, "Missing job full name.");
        }

        Job<?, ?> job = jenkins.getItemByFullName(trimmed, Job.class);
        if (job == null) {
            return new CleanupResult(false, trimmed, 0L, 0L, "Job not found: " + trimmed);
        }
        if (job.isBuilding()) {
            return new CleanupResult(
                    false, trimmed, 0L, 0L, "Cannot run build retention while '" + trimmed + "' is building.");
        }

        try {
            job.logRotate();
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LOGGER.log(Level.WARNING, "Build retention failed for user=" + actor + ", job=" + trimmed, e);
            return new CleanupResult(false, trimmed, 0L, 0L, "Build retention failed: " + e.getMessage());
        }

        LOGGER.log(Level.INFO, "AUDIT: user={0} ran logRotate on job={1}", new Object[] {actor, trimmed});
        return new CleanupResult(true, trimmed, 0L, 0L, "Completed build retention (logRotate) for " + trimmed + ".");
    }

    static String normalizeRelativePath(String rawPath) {
        if (rawPath == null) {
            return null;
        }
        String trimmed = rawPath.trim().replace('\\', '/');
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.contains(":")) {
            return null;
        }
        String[] segments = trimmed.split("/");
        StringBuilder sb = new StringBuilder();
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                return null;
            }
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(seg);
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    private static boolean isAllowedTarget(Path jenkinsHome, Path realTarget) {
        if (realTarget.equals(jenkinsHome) || !realTarget.startsWith(jenkinsHome)) {
            return false;
        }

        if (isStrictlyInside(jenkinsHome.resolve("jobs"), realTarget)) {
            return true;
        }

        Path wsRoot = realPathOrNull(jenkinsHome.resolve("workspace"));
        if (wsRoot != null && realTarget.startsWith(wsRoot) && !realTarget.equals(wsRoot)) {
            Path wsTxt = wsRoot.resolve("workspaces.txt");
            return !realTarget.equals(wsTxt);
        }

        if (isStrictlyInside(jenkinsHome.resolve("tools"), realTarget)) {
            return true;
        }

        if (isStrictlyInside(jenkinsHome.resolve("caches"), realTarget)) {
            return true;
        }

        Path pluginsRoot = realPathOrNull(jenkinsHome.resolve("plugins"));
        Path parent = realTarget.getParent();
        if (pluginsRoot != null && parent != null && parent.equals(pluginsRoot) && Files.isRegularFile(realTarget)) {
            Path fileName = realTarget.getFileName();
            return fileName != null
                    && fileName.toString().toLowerCase(Locale.ROOT).endsWith(".bak");
        }

        return false;
    }

    private static boolean isStrictlyInside(Path rawRoot, Path realTarget) {
        Path realRoot = realPathOrNull(rawRoot);
        return realRoot != null && realTarget.startsWith(realRoot) && !realTarget.equals(realRoot);
    }

    private static Path realPathOrNull(Path path) {
        if (!Files.exists(path)) {
            return null;
        }
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return null;
        }
    }

    private static String checkInUse(Jenkins jenkins, Path jenkinsHome, Path realTarget) {
        for (Computer computer : jenkins.getComputers()) {
            String busyReason = checkExecutors(computer.getExecutors(), realTarget);
            if (busyReason != null) {
                return busyReason;
            }
            busyReason = checkExecutors(computer.getOneOffExecutors(), realTarget);
            if (busyReason != null) {
                return busyReason;
            }
        }

        Path jobsRoot = realPathOrNull(jenkinsHome.resolve("jobs"));
        if (jobsRoot != null && realTarget.startsWith(jobsRoot)) {
            for (Job<?, ?> job : jenkins.getAllItems(Job.class)) {
                if (!job.isBuilding()) {
                    continue;
                }
                Path jobDir = realPathOrNull(job.getRootDir().toPath());
                if (jobDir != null && (realTarget.startsWith(jobDir) || jobDir.startsWith(realTarget))) {
                    return "Refusing to delete: job '" + job.getFullName() + "' is currently building.";
                }
            }
        }

        return null;
    }

    private static String checkExecutors(List<? extends Executor> executors, Path realTarget) {
        for (Executor exec : executors) {
            if (!exec.isBusy()) {
                continue;
            }
            FilePath ws = exec.getCurrentWorkspace();
            if (ws != null && !ws.isRemote()) {
                Path wsPath = realPathOrNull(Path.of(ws.getRemote()));
                if (wsPath != null && (wsPath.startsWith(realTarget) || realTarget.startsWith(wsPath))) {
                    return "Refusing to delete: workspace is currently in use by an active build.";
                }
            }
        }
        return null;
    }
}
