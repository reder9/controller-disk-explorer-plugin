package io.jenkins.plugins.diskexplorer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import hudson.model.FreeStyleProject;
import hudson.model.TaskListener;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockFolder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class ControllerDiskScannerTest {

    @TempDir
    Path externalTempDir;

    @Test
    void stripWorkspaceSuffixHandlesStandardSuffixes() {
        assertEquals("my-job", ControllerDiskScanner.stripWorkspaceSuffix("my-job@libs"));
        assertEquals("my-job", ControllerDiskScanner.stripWorkspaceSuffix("my-job@tmp"));
        assertEquals("my-job", ControllerDiskScanner.stripWorkspaceSuffix("my-job@script"));
        assertEquals("my-job", ControllerDiskScanner.stripWorkspaceSuffix("my-job@2"));
        assertEquals("folder/my-job", ControllerDiskScanner.stripWorkspaceSuffix("folder/my-job@libs"));
        assertEquals("plain-job", ControllerDiskScanner.stripWorkspaceSuffix("plain-job"));
    }

    @Test
    void scansCategoriesOrphansWorkspacesTxtSymlinksAndPersistsSnapshot(JenkinsRule j) throws Exception {
        Path jenkinsHome = j.jenkins.getRootDir().toPath().toAbsolutePath().normalize();

        // Create real Jenkins jobs (top-level + nested folder)
        FreeStyleProject activeJob = j.createFreeStyleProject("active-job");
        MockFolder teamFolder = j.createFolder("team-alpha");
        FreeStyleProject nestedJob = teamFolder.createProject(FreeStyleProject.class, "nested-service");

        // Job build data
        writeFile(activeJob.getRootDir().toPath().resolve("builds/1/log"), 200);
        writeFile(nestedJob.getRootDir().toPath().resolve("builds/1/log"), 300);

        // Workspaces
        writeFile(jenkinsHome.resolve("workspace/active-job/data.bin"), 1024);
        writeFile(jenkinsHome.resolve("workspace/active-job@libs/lib.jar"), 512);
        writeFile(jenkinsHome.resolve("workspace/team-alpha/nested-service/out.bin"), 2048);
        writeFile(jenkinsHome.resolve("workspace/deleted-job/stale.bin"), 4096);
        writeFile(jenkinsHome.resolve("workspace/custom-mapped-ws/app.bin"), 256);
        writeFile(jenkinsHome.resolve("workspace/custom-orphaned-ws/old.bin"), 384);

        // workspaces.txt mapping
        Path wsTxt = jenkinsHome.resolve("workspace/workspaces.txt");
        Files.writeString(
                wsTxt,
                "# sample mapping\n"
                        + "custom-mapped-ws=active-job\n"
                        + "custom-orphaned-ws=removed-folder/removed-job\n",
                StandardCharsets.UTF_8);

        // Symlink inside workspace pointing to large external file (must be skipped)
        Path externalLarge = externalTempDir.resolve("external-huge.bin");
        writeFile(externalLarge, 50_000);
        Path symlinkPath = jenkinsHome.resolve("workspace/active-job/link-to-external.bin");
        boolean symlinkCreated = tryCreateSymbolicLink(symlinkPath, externalLarge);

        // Tools & caches
        writeFile(jenkinsHome.resolve("tools/hudson.tasks.Maven_MavenInstallation/mvn-3.9/lib.jar"), 1500);
        writeFile(jenkinsHome.resolve("caches/git/pack.idx"), 900);

        // Plugin backups (.bak tracked, .jpi ignored by backup scanner)
        writeFile(jenkinsHome.resolve("plugins/sample.bak"), 700);
        writeFile(jenkinsHome.resolve("plugins/sample.jpi"), 9000);

        ControllerDiskScanner scanner = ControllerDiskScanner.get();
        scanner.execute(TaskListener.NULL);

        ScanSnapshot snapshot = scanner.getLatestSnapshot();
        assertNotNull(snapshot, "Snapshot should be populated after execute()");
        assertFalse(snapshot.isCancelled());
        assertTrue(snapshot.getTotalBytes() > 0);
        assertTrue(snapshot.getTotalFiles() > 0);

        // Verify category totals
        assertTrue(snapshot.getCategoryTotals().get(DiskCategory.JOB) >= 500);
        assertTrue(snapshot.getCategoryTotals().get(DiskCategory.TOOL) >= 1500);
        assertTrue(snapshot.getCategoryTotals().get(DiskCategory.CACHE) >= 900);
        assertEquals(700L, snapshot.getCategoryTotals().get(DiskCategory.OTHER));

        // Verify active workspace is NOT orphaned and symlink was skipped
        DiskEntry activeWs = snapshot.findByRelativePath("workspace/active-job");
        assertNotNull(activeWs);
        assertFalse(activeWs.isOrphaned());
        assertEquals("active-job", activeWs.getOwningJobFullName());
        if (symlinkCreated) {
            assertEquals(1024L, activeWs.getSizeBytes(), "Symlink target must not be counted");
            assertEquals(1L, activeWs.getFileCount(), "Symlink must not be counted as a file");
        }

        // Verify @libs suffix resolved to active-job
        DiskEntry libsWs = snapshot.findByRelativePath("workspace/active-job@libs");
        assertNotNull(libsWs);
        assertFalse(libsWs.isOrphaned());
        assertEquals("active-job", libsWs.getOwningJobFullName());
        assertEquals(512L, libsWs.getSizeBytes());

        // Verify nested workspace under folder
        DiskEntry nestedWs = snapshot.findByRelativePath("workspace/team-alpha/nested-service");
        assertNotNull(nestedWs);
        assertFalse(nestedWs.isOrphaned());
        assertEquals("team-alpha/nested-service", nestedWs.getOwningJobFullName());
        assertEquals(2048L, nestedWs.getSizeBytes());

        // Verify orphaned workspace detection
        DiskEntry orphanedWs = snapshot.findByRelativePath("workspace/deleted-job");
        assertNotNull(orphanedWs);
        assertTrue(orphanedWs.isOrphaned());
        assertEquals(4096L, orphanedWs.getSizeBytes());

        // Verify workspaces.txt mappings
        DiskEntry mappedWs = snapshot.findByRelativePath("workspace/custom-mapped-ws");
        assertNotNull(mappedWs);
        assertFalse(mappedWs.isOrphaned());
        assertEquals("active-job", mappedWs.getOwningJobFullName());

        DiskEntry mappedOrphan = snapshot.findByRelativePath("workspace/custom-orphaned-ws");
        assertNotNull(mappedOrphan);
        assertTrue(mappedOrphan.isOrphaned());
        assertEquals("removed-folder/removed-job", mappedOrphan.getOwningJobFullName());

        // Verify plugin backup entry (only .bak, not .jpi)
        DiskEntry backupFile = snapshot.findByRelativePath("plugins/sample.bak");
        assertNotNull(backupFile);
        assertEquals(DiskCategory.OTHER, backupFile.getCategory());
        assertEquals(700L, backupFile.getSizeBytes());
        assertNull(snapshot.findByRelativePath("plugins/sample.jpi"));

        // Verify largest leaf entries & orphaned helpers
        List<DiskEntry> orphanedEntries = snapshot.getOrphanedEntries();
        assertEquals(2, orphanedEntries.size());
        assertEquals("workspace/deleted-job", orphanedEntries.get(0).getPath());
        assertEquals(4096L + 384L, snapshot.getOrphanedBytes());

        List<DiskEntry> topLeaves = snapshot.getLargestLeafEntries(3);
        assertEquals(3, topLeaves.size());
        assertTrue(topLeaves.get(0).getSizeBytes() >= topLeaves.get(1).getSizeBytes());

        // Verify JSON persistence & reload
        Path cacheFile = jenkinsHome.resolve("controller-disk-explorer-cache.json");
        assertTrue(Files.isRegularFile(cacheFile), "Cache JSON file should be persisted");

        ObjectMapper mapper = new ObjectMapper();
        ScanSnapshot reloaded = mapper.readValue(cacheFile.toFile(), ScanSnapshot.class);
        assertEquals(snapshot.getTotalBytes(), reloaded.getTotalBytes());
        assertEquals(snapshot.getOrphanedCount(), reloaded.getOrphanedCount());
        assertEquals(snapshot.getCategoryTotals(), reloaded.getCategoryTotals());

        DiskEntry reloadedNested = reloaded.findByRelativePath("workspace/team-alpha/nested-service");
        assertNotNull(reloadedNested);
        assertNotNull(reloadedNested.getParent(), "Parent links should be restored after JSON reload");
        assertEquals("workspace/team-alpha", reloadedNested.getParent().getPath());
    }

    @Test
    void triggerScanCompletesAsynchronously(JenkinsRule j) throws Exception {
        Path jenkinsHome = j.jenkins.getRootDir().toPath().toAbsolutePath().normalize();
        writeFile(jenkinsHome.resolve("caches/async-test/file.tmp"), 512);

        ControllerDiskScanner scanner = ControllerDiskScanner.get();
        boolean started = scanner.triggerScan();
        assertTrue(started);

        long deadline = System.currentTimeMillis() + 15_000L;
        while (scanner.isScanning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50L);
        }
        assertFalse(scanner.isScanning(), "Async scan should finish within timeout");

        ScanSnapshot snapshot = scanner.getLatestSnapshot();
        assertNotNull(snapshot);
        assertNotNull(snapshot.findByRelativePath("caches/async-test"));
    }

    @Test
    void parsesWorkspaceLocatorLinePairFormatAndFolderContainers(JenkinsRule j) throws Exception {
        Path jenkinsHome = j.jenkins.getRootDir().toPath().toAbsolutePath().normalize();
        MockFolder team = j.createFolder("team-z");
        team.createProject(FreeStyleProject.class, "svc");

        // PRESERVE_FOLDERS-style nested workspace directory + alternating line-pair workspaces.txt
        writeFile(jenkinsHome.resolve("workspace/team-z/svc/feature_one/code.bin"), 640);
        writeFile(jenkinsHome.resolve("workspace/team-z/svc/deleted_branch/old.bin"), 320);

        Path wsTxt = jenkinsHome.resolve("workspace/workspaces.txt");
        Files.writeString(
                wsTxt,
                "team-z/svc\nteam-z/svc/feature_one\n" + "team-z/deleted-job\nteam-z/svc/deleted_branch\n",
                StandardCharsets.UTF_8);

        ControllerDiskScanner scanner = ControllerDiskScanner.get();
        scanner.execute(TaskListener.NULL);

        ScanSnapshot snapshot = scanner.getLatestSnapshot();
        assertNotNull(snapshot);

        // team-z and team-z/svc must be treated as folder containers, NOT orphaned leaf workspaces
        DiskEntry teamDir = snapshot.findByRelativePath("workspace/team-z");
        assertNotNull(teamDir);
        assertFalse(teamDir.isOrphaned());
        assertFalse(teamDir.getChildren().isEmpty());

        DiskEntry activeBranch = snapshot.findByRelativePath("workspace/team-z/svc/feature_one");
        assertNotNull(activeBranch);
        assertFalse(activeBranch.isOrphaned());
        assertEquals("team-z/svc", activeBranch.getOwningJobFullName());

        DiskEntry deletedBranch = snapshot.findByRelativePath("workspace/team-z/svc/deleted_branch");
        assertNotNull(deletedBranch);
        assertTrue(deletedBranch.isOrphaned());
        assertEquals("team-z/deleted-job", deletedBranch.getOwningJobFullName());

        // Verify logRotate via DiskCleanupService
        CleanupResult missing = DiskCleanupService.get().runLogRotation("team-z/does-not-exist");
        assertFalse(missing.isSuccess());
        CleanupResult ok = DiskCleanupService.get().runLogRotation("team-z/svc");
        assertTrue(ok.isSuccess());
    }

    private static void writeFile(Path path, int sizeBytes) throws IOException {
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.write(path, new byte[sizeBytes]);
    }

    private static boolean tryCreateSymbolicLink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            return false;
        }
    }
}
