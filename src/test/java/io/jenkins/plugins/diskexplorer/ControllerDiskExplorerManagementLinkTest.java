package io.jenkins.plugins.diskexplorer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import hudson.model.TaskListener;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import jenkins.model.Jenkins;
import org.htmlunit.FailingHttpStatusCodeException;
import org.htmlunit.HttpMethod;
import org.htmlunit.Page;
import org.htmlunit.WebRequest;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class ControllerDiskExplorerManagementLinkTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void smokeTestAndPermissionsAcrossEndpoints(JenkinsRule j) throws Exception {
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        MockAuthorizationStrategy auth = new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin")
                .grant(Jenkins.READ, Jenkins.SYSTEM_READ)
                .everywhere()
                .to("reader")
                .grant(Jenkins.READ)
                .everywhere()
                .to("basic");
        j.jenkins.setAuthorizationStrategy(auth);

        Path jenkinsHome = j.jenkins.getRootDir().toPath().toRealPath();
        writeFile(jenkinsHome.resolve("workspace/orphan-one/file.bin"), 2048);
        writeFile(jenkinsHome.resolve("caches/temp-cache/data.bin"), 1024);
        writeFile(jenkinsHome.resolve("plugins/old.bak"), 256);

        ControllerDiskScanner.get().execute(TaskListener.NULL);

        // Anonymous denied on UI page and read endpoints
        try (JenkinsRule.WebClient anon = j.createWebClient()) {
            anon.getOptions().setThrowExceptionOnFailingStatusCode(false);
            anon.getOptions().setRedirectEnabled(false);
            assertDenied(anon.getPage(anon.getContextPath() + "manage/controller-disk-explorer/"));
            assertDenied(anon.getPage(anon.getContextPath() + "controller-disk-explorer/snapshot"));
            assertDenied(anon.getPage(anon.getContextPath() + "controller-disk-explorer/children"));
            assertDenied(anon.getPage(anon.getContextPath() + "controller-disk-explorer/status"));
            assertDenied(postPage(j, anon, "controller-disk-explorer/scan", null));
            assertDenied(postPage(j, anon, "controller-disk-explorer/cancel", null));
            assertDenied(postPage(j, anon, "controller-disk-explorer/delete?path=caches/temp-cache", null));
            assertDenied(
                    postPage(j, anon, "controller-disk-explorer/bulkDelete", "{\"paths\":[\"caches/temp-cache\"]}"));
        }

        // User with only READ (no SYSTEM_READ) denied
        try (JenkinsRule.WebClient basic = j.createWebClient()) {
            basic.login("basic", "basic");
            basic.getOptions().setThrowExceptionOnFailingStatusCode(false);
            assertEquals(
                    403,
                    basic.goTo("manage/controller-disk-explorer/")
                            .getWebResponse()
                            .getStatusCode());
            assertEquals(403, getStatus(basic, "controller-disk-explorer/snapshot"));
        }

        // SYSTEM_READ user can view UI + read endpoints, but denied on mutating endpoints
        try (JenkinsRule.WebClient reader = j.createWebClient()) {
            reader.login("reader", "reader");
            reader.getOptions().setThrowExceptionOnFailingStatusCode(false);

            Page uiPage = reader.goTo("manage/controller-disk-explorer/");
            assertEquals(200, uiPage.getWebResponse().getStatusCode());
            assertTrue(uiPage.getWebResponse().getContentAsString().contains("Controller Disk Explorer"));

            JsonNode snapshotJson = getJson(reader, "controller-disk-explorer/snapshot");
            assertFalse(snapshotJson.get("canAdminister").asBoolean());
            assertTrue(snapshotJson.hasNonNull("snapshot"));
            assertTrue(snapshotJson.get("snapshot").get("totalBytes").asLong() > 0);

            JsonNode childrenJson = getJson(reader, "controller-disk-explorer/children?path=workspace");
            assertTrue(childrenJson.get("found").asBoolean());
            assertTrue(childrenJson.get("children").isArray());

            assertEquals(404, getStatus(reader, "controller-disk-explorer/children?path=nonexistent/path"));

            JsonNode statusJson = getJson(reader, "controller-disk-explorer/status");
            assertFalse(statusJson.get("scanning").asBoolean());

            // POST mutations denied (403)
            assertEquals(403, postStatus(j, reader, "controller-disk-explorer/scan", null));
            assertEquals(403, postStatus(j, reader, "controller-disk-explorer/cancel", null));
            assertEquals(403, postStatus(j, reader, "controller-disk-explorer/delete?path=caches/temp-cache", null));
            assertEquals(
                    403,
                    postStatus(
                            j, reader, "controller-disk-explorer/bulkDelete", "{\"paths\":[\"caches/temp-cache\"]}"));
        }

        // ADMINISTER user: GET rejected on @RequirePOST endpoints, POST succeeds
        try (JenkinsRule.WebClient admin = j.createWebClient()) {
            admin.login("admin", "admin");
            admin.getOptions().setThrowExceptionOnFailingStatusCode(false);

            Page uiPage = admin.goTo("manage/controller-disk-explorer/");
            assertEquals(200, uiPage.getWebResponse().getStatusCode());

            // GET rejected on @RequirePOST endpoints (405)
            assertEquals(405, getStatus(admin, "controller-disk-explorer/scan"));
            assertEquals(405, getStatus(admin, "controller-disk-explorer/cancel"));
            assertEquals(405, getStatus(admin, "controller-disk-explorer/delete?path=caches/temp-cache"));
            assertEquals(405, getStatus(admin, "controller-disk-explorer/bulkDelete"));

            JsonNode snapshotJson = getJson(admin, "controller-disk-explorer/snapshot");
            assertTrue(snapshotJson.get("canAdminister").asBoolean());

            // Missing path returns 400
            assertEquals(400, postStatus(j, admin, "controller-disk-explorer/delete", null));
            assertEquals(400, postStatus(j, admin, "controller-disk-explorer/bulkDelete", "{\"paths\":[]}"));

            // Delete forbidden path returns success=false
            JsonNode forbiddenResp = postJson(j, admin, "controller-disk-explorer/delete", "{\"path\":\"config.xml\"}");
            assertFalse(forbiddenResp.get("success").asBoolean());

            // Delete valid path succeeds
            JsonNode deleteResp =
                    postJson(j, admin, "controller-disk-explorer/delete", "{\"path\":\"caches/temp-cache\"}");
            assertTrue(deleteResp.get("success").asBoolean());
            assertFalse(Files.exists(jenkinsHome.resolve("caches/temp-cache")));

            // Bulk delete partial success (one valid, one forbidden)
            JsonNode bulkResp = postJson(
                    j,
                    admin,
                    "controller-disk-explorer/bulkDelete",
                    "{\"paths\":[\"plugins/old.bak\",\"secrets/master.key\"]}");
            assertFalse(bulkResp.get("success").asBoolean());
            assertEquals(1, bulkResp.get("successCount").asInt());
            assertEquals(1, bulkResp.get("failureCount").asInt());
            assertFalse(Files.exists(jenkinsHome.resolve("plugins/old.bak")));

            // Scan & cancel endpoints respond cleanly
            JsonNode scanResp = postJson(j, admin, "controller-disk-explorer/scan", null);
            assertTrue(scanResp.has("started"));
            JsonNode cancelResp = postJson(j, admin, "controller-disk-explorer/cancel", null);
            assertTrue(cancelResp.has("cancelled"));

            // Wait for any background scan to finish before test teardown
            long deadline = System.currentTimeMillis() + 10_000L;
            while (ControllerDiskScanner.get().isScanning() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50L);
            }
        }
    }

    private static void assertDenied(Page page) {
        int code = page.getWebResponse().getStatusCode();
        String path = page.getUrl().getPath();
        assertTrue(
                code == 403 || code == 302 || path.endsWith("/login"),
                "Expected 403 Forbidden, 302 redirect, or /login page, got HTTP " + code + " for " + page.getUrl());
    }

    private static void addCrumbHeader(JenkinsRule.WebClient wc, WebRequest req) throws IOException {
        Page crumbPage = wc.getPage(wc.getContextPath() + "crumbIssuer/api/json");
        String contentType = crumbPage.getWebResponse().getContentType();
        if (crumbPage.getWebResponse().getStatusCode() == 200 && contentType != null && contentType.contains("json")) {
            JsonNode crumb = MAPPER.readTree(crumbPage.getWebResponse().getContentAsString(StandardCharsets.UTF_8));
            if (crumb.hasNonNull("crumbRequestField") && crumb.hasNonNull("crumb")) {
                req.setAdditionalHeader(
                        crumb.get("crumbRequestField").asText(),
                        crumb.get("crumb").asText());
            }
        }
    }

    private static Page postPage(JenkinsRule j, JenkinsRule.WebClient wc, String path, String jsonBody)
            throws IOException {
        WebRequest req = new WebRequest(URI.create(wc.getContextPath() + path).toURL(), HttpMethod.POST);
        addCrumbHeader(wc, req);
        if (jsonBody != null) {
            req.setAdditionalHeader("Content-Type", "application/json; charset=UTF-8");
            req.setRequestBody(jsonBody);
        }
        return wc.getPage(req);
    }

    private static int getStatus(JenkinsRule.WebClient wc, String path) throws IOException {
        return wc.getPage(wc.getContextPath() + path).getWebResponse().getStatusCode();
    }

    private static JsonNode getJson(JenkinsRule.WebClient wc, String path) throws IOException {
        Page page = wc.getPage(wc.getContextPath() + path);
        assertEquals(200, page.getWebResponse().getStatusCode(), "Expected 200 for " + path);
        return MAPPER.readTree(page.getWebResponse().getContentAsString());
    }

    private static int postStatus(JenkinsRule j, JenkinsRule.WebClient wc, String path, String jsonBody)
            throws IOException {
        WebRequest req = new WebRequest(URI.create(wc.getContextPath() + path).toURL(), HttpMethod.POST);
        addCrumbHeader(wc, req);
        if (jsonBody != null) {
            req.setAdditionalHeader("Content-Type", "application/json; charset=UTF-8");
            req.setRequestBody(jsonBody);
        }
        try {
            return wc.getPage(req).getWebResponse().getStatusCode();
        } catch (FailingHttpStatusCodeException e) {
            return e.getStatusCode();
        }
    }

    private static JsonNode postJson(JenkinsRule j, JenkinsRule.WebClient wc, String path, String jsonBody)
            throws IOException {
        WebRequest req = new WebRequest(URI.create(wc.getContextPath() + path).toURL(), HttpMethod.POST);
        addCrumbHeader(wc, req);
        if (jsonBody != null) {
            req.setAdditionalHeader("Content-Type", "application/json; charset=UTF-8");
            req.setRequestBody(jsonBody);
        }
        Page page = wc.getPage(req);
        assertEquals(200, page.getWebResponse().getStatusCode(), "Expected 200 POST for " + path);
        return MAPPER.readTree(page.getWebResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static void writeFile(Path path, int sizeBytes) throws IOException {
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.write(path, new byte[sizeBytes]);
    }
}
