package io.jenkins.plugins.diskexplorer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.security.ACL;
import hudson.security.ACLContext;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

@WithJenkins
class DiskCleanupServiceTest {

    @TempDir
    Path externalTempDir;

    @Test
    void normalizeRelativePathRejectsUnsafeInputs() {
        assertNull(DiskCleanupService.normalizeRelativePath(null));
        assertNull(DiskCleanupService.normalizeRelativePath(""));
        assertNull(DiskCleanupService.normalizeRelativePath("   "));
        assertNull(DiskCleanupService.normalizeRelativePath("."));
        assertNull(DiskCleanupService.normalizeRelativePath(".."));
        assertNull(DiskCleanupService.normalizeRelativePath("/etc/passwd"));
        assertNull(DiskCleanupService.normalizeRelativePath("C:\\Windows\\System32"));
        assertNull(DiskCleanupService.normalizeRelativePath("workspace/../config.xml"));
        assertNull(DiskCleanupService.normalizeRelativePath("workspace/./foo"));
        assertNull(DiskCleanupService.normalizeRelativePath("workspace//foo"));

        assertEquals("workspace/old-job", DiskCleanupService.normalizeRelativePath("workspace/old-job"));
        assertEquals("workspace/team/old-job", DiskCleanupService.normalizeRelativePath("workspace\\team\\old-job"));
    }

    @Test
    void rejectsForbiddenPathsAndSymlinks(JenkinsRule j) throws Exception {
        Path jenkinsHome = j.jenkins.getRootDir().toPath().toRealPath();
        DiskCleanupService service = DiskCleanupService.get();

        // Prepare files that must NEVER be deletable
        writeFile(jenkinsHome.resolve("secrets/master.key"), 32);
        writeFile(jenkinsHome.resolve("plugins/keep-me.jpi"), 100);
        writeFile(jenkinsHome.resolve("plugins/keep-me.hpi"), 100);
        writeFile(jenkinsHome.resolve("workspace/workspaces.txt"), 64);
        Files.createDirectories(jenkinsHome.resolve("jobs"));
        Files.createDirectories(jenkinsHome.resolve("tools"));
        Files.createDirectories(jenkinsHome.resolve("caches"));

        String[] forbidden = {
            "",
            ".",
            "/",
            "config.xml",
            "secrets/master.key",
            "plugins/keep-me.jpi",
            "plugins/keep-me.hpi",
            "workspace/../config.xml",
            "../outside",
            "workspace/workspaces.txt",
            "jobs",
            "workspace",
            "tools",
            "caches",
            "plugins"
        };

        for (String path : forbidden) {
            CleanupResult result = service.deleteEntry(path);
            assertFalse(result.isSuccess(), "Should reject forbidden path: " + path);
        }

        // Verify forbidden files still exist
        assertTrue(Files.exists(jenkinsHome.resolve("config.xml")));
        assertTrue(Files.exists(jenkinsHome.resolve("secrets/master.key")));
        assertTrue(Files.exists(jenkinsHome.resolve("plugins/keep-me.jpi")));
        assertTrue(Files.exists(jenkinsHome.resolve("workspace/workspaces.txt")));

        // Symlink directly inside workspace pointing outside
        Path outsideDir = externalTempDir.resolve("outside-secret");
        writeFile(outsideDir.resolve("data.txt"), 128);
        Path symlinkDir = jenkinsHome.resolve("workspace/evil-link");
        if (tryCreateSymbolicLink(symlinkDir, outsideDir)) {
            CleanupResult linkRes = service.deleteEntry("workspace/evil-link");
            assertFalse(linkRes.isSuccess(), "Should reject deleting symlink target");

            CleanupResult insideLinkRes = service.deleteEntry("workspace/evil-link/data.txt");
            assertFalse(insideLinkRes.isSuccess(), "Should reject deleting path escaping through symlink");

            assertTrue(Files.exists(outsideDir.resolve("data.txt")));
        }
    }

    @Test
    void deletesAllowedEntriesAndWritesAuditLog(JenkinsRule j) throws Exception {
        Path jenkinsHome = j.jenkins.getRootDir().toPath().toRealPath();
        DiskCleanupService service = DiskCleanupService.get();

        Path orphanedWs = jenkinsHome.resolve("workspace/orphaned-app");
        writeFile(orphanedWs.resolve("target/app.jar"), 1024);
        writeFile(orphanedWs.resolve("README.md"), 256);

        Path bakFile = jenkinsHome.resolve("plugins/old-plugin.bak");
        writeFile(bakFile, 512);

        Logger cleanupLogger = Logger.getLogger(DiskCleanupService.class.getName());
        List<String> logMessages = new ArrayList<>();
        Handler captureHandler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                logMessages.add(record.getMessage());
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        cleanupLogger.addHandler(captureHandler);
        try {
            CleanupResult wsResult = service.deleteEntry("workspace/orphaned-app");
            assertTrue(wsResult.isSuccess(), wsResult.getMessage());
            assertEquals(1280L, wsResult.getFreedBytes());
            assertEquals(2L, wsResult.getFilesDeleted());
            assertFalse(Files.exists(orphanedWs));

            CleanupResult bakResult = service.deleteEntry("plugins/old-plugin.bak");
            assertTrue(bakResult.isSuccess(), bakResult.getMessage());
            assertEquals(512L, bakResult.getFreedBytes());
            assertEquals(1L, bakResult.getFilesDeleted());
            assertFalse(Files.exists(bakFile));
        } finally {
            cleanupLogger.removeHandler(captureHandler);
        }

        boolean foundAuditLog = logMessages.stream().anyMatch(msg -> msg != null && msg.startsWith("AUDIT: user="));
        assertTrue(foundAuditLog, "Expected AUDIT log entry after successful deletion, got: " + logMessages);
    }

    @Test
    void blocksDeletionOfInUseJobAndWorkspace(JenkinsRule j) throws Exception {
        FreeStyleProject project = j.createFreeStyleProject("busy-job");
        BlockingBuilder builder = new BlockingBuilder();
        project.getBuildersList().add(builder);

        hudson.model.queue.QueueTaskFuture<FreeStyleBuild> future = project.scheduleBuild2(0);
        assertTrue(builder.started.await(15, TimeUnit.SECONDS), "Build should have started");

        try {
            DiskCleanupService service = DiskCleanupService.get();

            CleanupResult jobRes = service.deleteEntry("jobs/busy-job");
            assertFalse(jobRes.isSuccess(), "Should block deletion of currently building job");
            assertTrue(jobRes.getMessage().contains("currently building"), jobRes.getMessage());

            CleanupResult wsRes = service.deleteEntry("workspace/busy-job");
            assertFalse(wsRes.isSuccess(), "Should block deletion of active executor workspace");
            assertTrue(wsRes.getMessage().contains("in use"), wsRes.getMessage());
        } finally {
            builder.release.countDown();
            j.assertBuildStatusSuccess(future);
        }
    }

    @Test
    void enforcesAdministerPermissionOnDeleteEntry(JenkinsRule j) throws Exception {
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        MockAuthorizationStrategy auth = new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin")
                .grant(Jenkins.READ, Jenkins.SYSTEM_READ)
                .everywhere()
                .to("reader");
        j.jenkins.setAuthorizationStrategy(auth);

        Path jenkinsHome = j.jenkins.getRootDir().toPath().toRealPath();
        writeFile(jenkinsHome.resolve("caches/perm-test/item.bin"), 100);

        DiskCleanupService service = DiskCleanupService.get();

        // Anonymous denied
        try (ACLContext ignored = ACL.as2(Jenkins.ANONYMOUS2)) {
            assertThrows(AccessDeniedException.class, () -> service.deleteEntry("caches/perm-test"));
        }

        // SYSTEM_READ-only user denied
        try (ACLContext ignored = ACL.as2(new UsernamePasswordAuthenticationToken("reader", "reader", List.of()))) {
            assertThrows(AccessDeniedException.class, () -> service.deleteEntry("caches/perm-test"));
        }

        assertTrue(Files.exists(jenkinsHome.resolve("caches/perm-test/item.bin")));

        // Admin allowed
        try (ACLContext ignored = ACL.as2(new UsernamePasswordAuthenticationToken("admin", "admin", List.of()))) {
            CleanupResult result = service.deleteEntry("caches/perm-test");
            assertTrue(result.isSuccess(), result.getMessage());
        }
        assertFalse(Files.exists(jenkinsHome.resolve("caches/perm-test")));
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

    public static final class BlockingBuilder extends hudson.tasks.Builder {
        final transient CountDownLatch started = new CountDownLatch(1);
        final transient CountDownLatch release = new CountDownLatch(1);

        @Override
        public boolean perform(
                hudson.model.AbstractBuild<?, ?> build, hudson.Launcher launcher, hudson.model.BuildListener listener)
                throws InterruptedException {
            started.countDown();
            return release.await(30, TimeUnit.SECONDS);
        }

        @TestExtension("blocksDeletionOfInUseJobAndWorkspace")
        public static final class DescriptorImpl extends hudson.tasks.BuildStepDescriptor<hudson.tasks.Builder> {
            @Override
            public boolean isApplicable(Class<? extends hudson.model.AbstractProject> jobType) {
                return true;
            }
        }
    }
}
