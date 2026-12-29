package io.jenkins.plugins.diskexplorer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.ManagementLink;
import hudson.security.Permission;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import jenkins.model.Jenkins;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.StaplerResponse2;
import org.kohsuke.stapler.interceptor.RequirePOST;
import org.kohsuke.stapler.verb.GET;

/**
 * Manage Jenkins entry point and Stapler JSON API controller for Controller Disk Explorer.
 */
@Extension
public class ControllerDiskExplorerManagementLink extends ManagementLink {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final int MAX_TOP_CULPRITS = 1000;

    @Override
    public String getIconFileName() {
        return "symbol-pie-chart-outline plugin-ionicons-api";
    }

    @Override
    public String getDisplayName() {
        return "Controller Disk Explorer";
    }

    @Override
    public String getDescription() {
        return "Inspect disk usage across jobs, workspaces, tools, caches, and plugin backups on the Jenkins controller, and safely reclaim orphaned space.";
    }

    @Override
    public String getUrlName() {
        return "controller-disk-explorer";
    }

    @NonNull
    @Override
    public Category getCategory() {
        return Category.STATUS;
    }

    @NonNull
    @Override
    public Permission getRequiredPermission() {
        return Jenkins.SYSTEM_READ;
    }

    /**
     * Returns the latest cached {@link ScanSnapshot} summary, top culprits, root entries,
     * current {@link ScanProgress}, live controller disk space, and {@code canAdminister} flag.
     */
    @GET
    @SuppressWarnings("lgtm[jenkins/csrf]")
    public void doSnapshot(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException {
        Jenkins jenkins = Jenkins.get();
        jenkins.checkPermission(Jenkins.SYSTEM_READ);

        ControllerDiskScanner scanner = ControllerDiskScanner.get();
        ScanSnapshot snapshot = scanner.getLatestSnapshot();
        ScanProgress progress = scanner.getProgress();
        boolean canAdminister = jenkins.hasPermission(Jenkins.ADMINISTER);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("canAdminister", canAdminister);
        payload.put("diskSpace", readControllerDiskSpace(jenkins));
        payload.put("progress", progress);

        if (snapshot != null) {
            Map<String, Object> snapshotSummary = new LinkedHashMap<>();
            snapshotSummary.put("timestampMillis", snapshot.getTimestampMillis());
            snapshotSummary.put("durationMillis", snapshot.getDurationMillis());
            snapshotSummary.put("totalBytes", snapshot.getTotalBytes());
            snapshotSummary.put("totalFiles", snapshot.getTotalFiles());
            snapshotSummary.put("usableSpaceBytes", snapshot.getUsableSpaceBytes());
            snapshotSummary.put("totalPartitionBytes", snapshot.getTotalPartitionBytes());
            snapshotSummary.put("categoryTotals", snapshot.getCategoryTotals());
            snapshotSummary.put("categoryFileCounts", snapshot.getCategoryFileCounts());
            snapshotSummary.put("orphanedBytes", snapshot.getOrphanedBytes());
            snapshotSummary.put("orphanedCount", snapshot.getOrphanedCount());
            snapshotSummary.put("warnings", snapshot.getWarnings());
            snapshotSummary.put("cancelled", snapshot.isCancelled());
            snapshotSummary.put("rootEntries", toShallowList(snapshot.getEntries()));
            snapshotSummary.put("topCulprits", toShallowList(snapshot.getLargestLeafEntries(MAX_TOP_CULPRITS)));
            payload.put("snapshot", snapshotSummary);
        } else {
            payload.put("snapshot", null);
        }

        writeJson(rsp, payload);
    }

    /**
     * Returns direct children and breadcrumbs for a given relative path in the latest snapshot.
     */
    @GET
    @SuppressWarnings("lgtm[jenkins/csrf]")
    public void doChildren(StaplerRequest2 req, StaplerResponse2 rsp, @QueryParameter(required = false) String path)
            throws IOException {
        Jenkins.get().checkPermission(Jenkins.SYSTEM_READ);

        ScanSnapshot snapshot = ControllerDiskScanner.get().getLatestSnapshot();
        Map<String, Object> payload = new LinkedHashMap<>();

        if (snapshot == null) {
            payload.put("found", false);
            payload.put("path", "");
            payload.put("entry", null);
            payload.put("breadcrumbs", Collections.emptyList());
            payload.put("children", Collections.emptyList());
            writeJson(rsp, payload);
            return;
        }

        String trimmed = path == null ? "" : path.trim();
        if (trimmed.isEmpty()) {
            payload.put("found", true);
            payload.put("path", "");
            payload.put("entry", null);
            payload.put("breadcrumbs", Collections.emptyList());
            payload.put("children", toShallowList(snapshot.getEntries()));
            writeJson(rsp, payload);
            return;
        }

        DiskEntry target = snapshot.findByRelativePath(trimmed);
        if (target == null) {
            rsp.sendError(HttpServletResponse.SC_NOT_FOUND, "Path not found in current snapshot.");
            return;
        }

        payload.put("found", true);
        payload.put("path", target.getPath());
        payload.put("entry", toShallowMap(target));
        payload.put("breadcrumbs", buildBreadcrumbs(target));
        payload.put("children", toShallowList(target.getChildren()));
        writeJson(rsp, payload);
    }

    /**
     * Returns the current {@link ScanProgress} of {@link ControllerDiskScanner}.
     */
    @GET
    @SuppressWarnings("lgtm[jenkins/csrf]")
    public void doStatus(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException {
        Jenkins.get().checkPermission(Jenkins.SYSTEM_READ);
        writeJson(rsp, ControllerDiskScanner.get().getProgress());
    }

    /**
     * Triggers an asynchronous controller disk scan. Requires {@link Jenkins#ADMINISTER}.
     */
    @RequirePOST
    public void doScan(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);

        ControllerDiskScanner scanner = ControllerDiskScanner.get();
        boolean started = scanner.triggerScan();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("started", started);
        payload.put("progress", scanner.getProgress());
        writeJson(rsp, payload);
    }

    /**
     * Requests cancellation of an in-progress controller disk scan. Requires {@link Jenkins#ADMINISTER}.
     */
    @RequirePOST
    public void doCancel(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);

        ControllerDiskScanner scanner = ControllerDiskScanner.get();
        boolean cancelled = scanner.cancelScan();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("cancelled", cancelled);
        payload.put("progress", scanner.getProgress());
        writeJson(rsp, payload);
    }

    /**
     * Triggers configured build retention ({@code logRotate()}) for a job. Requires {@link Jenkins#ADMINISTER}.
     */
    @RequirePOST
    public void doLogRotate(StaplerRequest2 req, StaplerResponse2 rsp, @QueryParameter(required = false) String job)
            throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);

        String targetJob = job;
        if ((targetJob == null || targetJob.isBlank()) && isJsonRequest(req)) {
            JsonNode body = OBJECT_MAPPER.readTree(req.getReader());
            if (body != null && body.hasNonNull("job")) {
                targetJob = body.get("job").asText();
            }
        }

        if (targetJob == null || targetJob.isBlank()) {
            rsp.sendError(HttpServletResponse.SC_BAD_REQUEST, "Missing required 'job' parameter.");
            return;
        }

        CleanupResult result = DiskCleanupService.get().runLogRotation(targetJob);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", result.isSuccess());
        payload.put("result", result);
        writeJson(rsp, payload);
    }

    /**
     * Safely deletes a single relative path under {@code JENKINS_HOME}. Requires {@link Jenkins#ADMINISTER}.
     */
    @RequirePOST
    public void doDelete(StaplerRequest2 req, StaplerResponse2 rsp, @QueryParameter(required = false) String path)
            throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);

        String targetPath = path;
        if ((targetPath == null || targetPath.isBlank()) && isJsonRequest(req)) {
            JsonNode body = OBJECT_MAPPER.readTree(req.getReader());
            if (body != null && body.hasNonNull("path")) {
                targetPath = body.get("path").asText();
            }
        }

        if (targetPath == null || targetPath.isBlank()) {
            rsp.sendError(HttpServletResponse.SC_BAD_REQUEST, "Missing required 'path' parameter.");
            return;
        }

        CleanupResult result = DiskCleanupService.get().deleteEntry(targetPath);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", result.isSuccess());
        payload.put("result", result);
        writeJson(rsp, payload);
    }

    /**
     * Safely deletes multiple relative paths under {@code JENKINS_HOME}. Requires {@link Jenkins#ADMINISTER}.
     */
    @RequirePOST
    public void doBulkDelete(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);

        Set<String> paths = extractBulkPaths(req);
        if (paths.isEmpty()) {
            rsp.sendError(HttpServletResponse.SC_BAD_REQUEST, "Missing required 'paths' list.");
            return;
        }

        DiskCleanupService cleanupService = DiskCleanupService.get();
        List<CleanupResult> results = new ArrayList<>(paths.size());
        long totalFreedBytes = 0L;
        long totalFilesDeleted = 0L;
        int successCount = 0;
        int failureCount = 0;

        for (String p : paths) {
            CleanupResult result = cleanupService.deleteEntry(p);
            results.add(result);
            if (result.isSuccess()) {
                successCount++;
                totalFreedBytes += result.getFreedBytes();
                totalFilesDeleted += result.getFilesDeleted();
            } else {
                failureCount++;
            }
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", failureCount == 0);
        payload.put("successCount", successCount);
        payload.put("failureCount", failureCount);
        payload.put("totalFreedBytes", totalFreedBytes);
        payload.put("totalFilesDeleted", totalFilesDeleted);
        payload.put("results", results);
        writeJson(rsp, payload);
    }

    private static Set<String> extractBulkPaths(StaplerRequest2 req) throws IOException {
        Set<String> paths = new LinkedHashSet<>();
        if (isJsonRequest(req)) {
            JsonNode body = OBJECT_MAPPER.readTree(req.getReader());
            if (body != null && body.has("paths") && body.get("paths").isArray()) {
                for (JsonNode node : body.get("paths")) {
                    if (node != null && node.isTextual()) {
                        String val = node.asText().trim();
                        if (!val.isEmpty()) {
                            paths.add(val);
                        }
                    }
                }
            }
        }
        String[] paramValues = req.getParameterValues("paths");
        if (paramValues != null) {
            for (String val : paramValues) {
                if (val != null && !val.trim().isEmpty()) {
                    paths.add(val.trim());
                }
            }
        }
        return paths;
    }

    private static boolean isJsonRequest(StaplerRequest2 req) {
        String contentType = req.getContentType();
        return contentType != null && contentType.toLowerCase(Locale.ROOT).contains("application/json");
    }

    private static Map<String, Long> readControllerDiskSpace(Jenkins jenkins) {
        Path jenkinsHome = jenkins.getRootDir().toPath().toAbsolutePath().normalize();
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
        Map<String, Long> stats = new LinkedHashMap<>();
        stats.put("usableSpaceBytes", Math.max(0L, usableSpace));
        stats.put("totalPartitionBytes", Math.max(0L, totalPartition));
        return stats;
    }

    private static List<Map<String, Object>> toShallowList(List<DiskEntry> entries) {
        List<Map<String, Object>> list = new ArrayList<>(entries.size());
        for (DiskEntry entry : entries) {
            list.add(toShallowMap(entry));
        }
        return list;
    }

    private static Map<String, Object> toShallowMap(DiskEntry entry) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("path", entry.getPath());
        map.put("displayName", entry.getDisplayName());
        map.put("category", entry.getCategory().name());
        map.put("categoryDisplayName", entry.getCategory().getDisplayName());
        map.put("sizeBytes", entry.getSizeBytes());
        map.put("fileCount", entry.getFileCount());
        map.put("lastModifiedMillis", entry.getLastModifiedMillis());
        map.put("orphaned", entry.isOrphaned());
        map.put("owningJobFullName", entry.getOwningJobFullName());
        map.put("inUse", entry.isInUse());
        map.put("directory", entry.isDirectory());
        map.put("childCount", entry.getChildren().size());
        map.put("hasChildren", !entry.getChildren().isEmpty());
        return map;
    }

    private static List<Map<String, String>> buildBreadcrumbs(@CheckForNull DiskEntry target) {
        List<Map<String, String>> crumbs = new ArrayList<>();
        DiskEntry current = target;
        while (current != null) {
            Map<String, String> crumb = new LinkedHashMap<>();
            crumb.put("path", current.getPath());
            crumb.put("displayName", current.getDisplayName());
            crumbs.add(crumb);
            current = current.getParent();
        }
        Collections.reverse(crumbs);
        return crumbs;
    }

    private static void writeJson(StaplerResponse2 rsp, Object payload) throws IOException {
        rsp.setContentType("application/json; charset=UTF-8");
        rsp.setCharacterEncoding(StandardCharsets.UTF_8.name());
        rsp.setHeader("Cache-Control", "no-store");
        OBJECT_MAPPER.writeValue(rsp.getWriter(), payload);
    }
}
