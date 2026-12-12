/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources.actions;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.security.ACL;
import hudson.security.AuthorizationStrategy;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;
import org.everit.json.schema.Schema;
import org.everit.json.schema.ValidationException;
import org.everit.json.schema.loader.SchemaLoader;
import org.htmlunit.Page;
import org.jenkins.plugins.lockableresources.LockableResource;
import org.jenkins.plugins.lockableresources.LockableResourceProperty;
import org.jenkins.plugins.lockableresources.LockableResourcesManager;
import org.jenkins.plugins.lockableresources.remote.RemoteLockManager;
import org.jenkins.plugins.lockableresources.remote.RemoteLockRecord;
import org.jenkins.plugins.lockableresources.remote.RemoteLockRequest;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.json.JSONTokener;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Status and statistics fields of {@code /lockable-resources/api/json}. */
@WithJenkins
@Issue("https://github.com/jenkinsci/lockable-resources-plugin/issues/1043")
class ResourceStatusApiTest {

    private static final Path SCHEMA = Path.of("src", "doc", "api", "lockable-resources-api.schema.json");

    @BeforeEach
    void setUp() {
        System.setProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE, "true");
    }

    @Test
    void freeResourceHasStateDetailsAndEmptyStatistics(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("printer-1", "printer");
        LockableResource printer = lrm.fromName("printer-1");
        printer.setDescription("Color printer, floor 2");
        printer.setNote("Toner replaced on Monday");
        LockableResourceProperty ip = new LockableResourceProperty();
        ip.setName("IP");
        ip.setValue("10.0.0.7");
        printer.setProperties(List.of(ip));

        JSONObject r = resource(get(j), "printer-1");

        assertEquals("FREE", r.getString("state"));
        assertTrue(r.get("lockedBy") instanceof JSONNull, "a free resource has no holder");
        assertEquals("Color printer, floor 2", r.getString("description"));
        assertEquals("Toner replaced on Monday", r.getString("note"));
        JSONArray properties = r.getJSONArray("properties");
        assertEquals(1, properties.size());
        assertEquals("IP", properties.getJSONObject(0).getString("name"));
        assertEquals("10.0.0.7", properties.getJSONObject(0).getString("value"));

        JSONObject stats = r.getJSONObject("stats");
        assertEquals(0, stats.getLong("lockCount"));
        assertEquals(0, stats.getLong("unlockCount"));
        assertEquals(0, stats.getLong("totalLockMillis"));
        assertEquals(0, stats.getLong("averageLockMillis"));
        assertEquals(0, stats.getLong("queuedLockCount"));
        assertEquals(0, stats.getLong("totalQueueWaitMillis"));
        assertEquals(0, stats.getLong("averageQueueWaitMillis"));
        assertThat(stats.getLong("countingSince"), greaterThanOrEqualTo(1L));
        assertThat(stats.getLong("countingSince"), lessThanOrEqualTo(System.currentTimeMillis()));
    }

    @Test
    void resourceLockedByBuildNamesTheBuild(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("printer-1", "test");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "holder");
        p.setDefinition(new CpsFlowDefinition("lock('printer-1') { semaphore 'hold' }", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("hold/1", b1);

        JSONObject r = resource(get(j), "printer-1");
        assertEquals("LOCKED", r.getString("state"));
        JSONObject lockedBy = r.getJSONObject("lockedBy");
        assertFalse(lockedBy.getBoolean("remote"));
        assertEquals(b1.getFullDisplayName(), lockedBy.getString("build"));
        assertEquals(b1.getUrl(), lockedBy.getString("url"));
        assertTrue(lockedBy.get("clientId") instanceof JSONNull);
        assertThat(lockedBy.getLong("since"), greaterThanOrEqualTo(b1.getStartTimeInMillis()));
        assertEquals(1, r.getJSONObject("stats").getLong("lockCount"));
        assertEquals(0, r.getJSONObject("stats").getLong("unlockCount"));

        SemaphoreStep.success("hold/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));

        r = resource(get(j), "printer-1");
        assertEquals("FREE", r.getString("state"));
        assertTrue(r.get("lockedBy") instanceof JSONNull);
    }

    @Test
    void reservedResourceReportsReserved(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("printer-1", "test");
        lrm.reserve(List.of(lrm.fromName("printer-1")), "alice");

        JSONObject r = resource(get(j), "printer-1");
        assertEquals("RESERVED", r.getString("state"));
        assertEquals("alice", r.getString("reservedBy"));
        assertTrue(r.get("lockedBy") instanceof JSONNull, "a reservation is not a lock");
    }

    @Test
    void lockUnlockCyclesAndQueueWaitAreCounted(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("printer-1", "test");
        WorkflowJob first = j.jenkins.createProject(WorkflowJob.class, "first");
        first.setDefinition(new CpsFlowDefinition("lock('printer-1') { semaphore 'first' }", true));
        WorkflowJob second = j.jenkins.createProject(WorkflowJob.class, "second");
        second.setDefinition(new CpsFlowDefinition("lock('printer-1') { semaphore 'second' }", true));

        WorkflowRun b1 = first.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("first/1", b1);

        // the second build waits in the lock queue while the first one holds the resource
        WorkflowRun b2 = second.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[Resource: printer-1] is not free, waiting for execution ...", b2);
        Thread.sleep(300);
        assertEquals("LOCKED", resource(get(j), "printer-1").getString("state"));

        SemaphoreStep.success("first/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        SemaphoreStep.waitForStart("second/1", b2);

        JSONObject r = resource(get(j), "printer-1");
        assertEquals(b2.getFullDisplayName(), r.getJSONObject("lockedBy").getString("build"));
        JSONObject stats = r.getJSONObject("stats");
        assertEquals(2, stats.getLong("lockCount"));
        assertEquals(1, stats.getLong("unlockCount"));
        assertEquals(1, stats.getLong("queuedLockCount"));
        assertThat(stats.getLong("totalQueueWaitMillis"), greaterThanOrEqualTo(300L));
        assertEquals(stats.getLong("totalQueueWaitMillis"), stats.getLong("averageQueueWaitMillis"));

        Thread.sleep(200);
        SemaphoreStep.success("second/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));

        stats = resource(get(j), "printer-1").getJSONObject("stats");
        assertEquals(2, stats.getLong("lockCount"));
        assertEquals(2, stats.getLong("unlockCount"));
        // the first hold lasted at least the 300 ms queue wait of the second build, the second one 200 ms
        assertThat(stats.getLong("totalLockMillis"), greaterThanOrEqualTo(500L));
        assertEquals(stats.getLong("totalLockMillis") / 2, stats.getLong("averageLockMillis"));
        assertEquals(1, stats.getLong("queuedLockCount"));
    }

    @Test
    void remoteLockDescribesTheRemoteHolder(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setRemoteApiEnabled(true);
        lrm.setExposeLabel("hw");
        lrm.createResourceWithLabel("board-1", "hw");

        long before = System.currentTimeMillis();
        RemoteLockRecord holder = RemoteLockManager.get().enqueue(remoteRequest("board-1"), "client-a");
        RemoteLockRecord waiter = RemoteLockManager.get().enqueue(remoteRequest("board-1"), "client-b");
        assertEquals("QUEUED", waiter.getState().name());

        JSONObject r = resource(get(j), "board-1");
        assertEquals("LOCKED", r.getString("state"));
        JSONObject lockedBy = r.getJSONObject("lockedBy");
        assertTrue(lockedBy.getBoolean("remote"));
        assertEquals("client-a", lockedBy.getString("clientId"));
        assertTrue(lockedBy.get("build") instanceof JSONNull);
        assertTrue(lockedBy.get("url") instanceof JSONNull);
        assertThat(lockedBy.getLong("since"), greaterThanOrEqualTo(before));
        assertFalse(r.toString().contains(holder.getLockId()), "the lock id releases the lock; it is not shown");

        Thread.sleep(100);
        RemoteLockManager.get().release(holder.getLockId());
        assertEquals("ACQUIRED", waiter.getState().name());
        assertEquals(
                "client-b",
                resource(get(j), "board-1").getJSONObject("lockedBy").getString("clientId"));
        RemoteLockManager.get().release(waiter.getLockId());

        r = resource(get(j), "board-1");
        assertEquals("FREE", r.getString("state"));
        JSONObject stats = r.getJSONObject("stats");
        assertEquals(2, stats.getLong("lockCount"));
        assertEquals(2, stats.getLong("unlockCount"));
        assertEquals(1, stats.getLong("queuedLockCount"));
        assertThat(stats.getLong("totalQueueWaitMillis"), greaterThanOrEqualTo(100L));
        assertThat(stats.getLong("totalLockMillis"), greaterThanOrEqualTo(100L));
    }

    @Test
    void apiNeedsTheViewPermission(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("printer-1", "test");
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        // Overall/Read implies View in the usual strategies, so this strategy grants Read alone
        // to "reader" to prove that the endpoint checks View itself.
        j.jenkins.setAuthorizationStrategy(new ReadWithoutViewStrategy());

        JenkinsRule.WebClient wc = j.createWebClient().withThrowExceptionOnFailingStatusCode(false);
        wc.login("reader");
        assertEquals(403, status(wc, "lockable-resources/api/json"));
        assertEquals(403, status(wc, "plugin/lockable-resources/api/json"));

        j.jenkins.setAuthorizationStrategy(
                new MockAuthorizationStrategy().grant(Jenkins.READ).everywhere().to("viewer"));
        JenkinsRule.WebClient viewer = j.createWebClient().withThrowExceptionOnFailingStatusCode(false);
        Page anonymous = viewer.goTo("lockable-resources/api/json", null);
        assertFalse(
                anonymous.getWebResponse().getContentAsString().contains("printer-1"),
                "anonymous has no Read and gets no resources");
        viewer.login("viewer");
        assertEquals(200, status(viewer, "lockable-resources/api/json"));
    }

    @Test
    void responseMatchesThePublishedSchema(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setRemoteApiEnabled(true);
        lrm.setExposeLabel("hw");
        lrm.createResourceWithLabel("free-1", "test");
        lrm.createResourceWithLabel("reserved-1", "test");
        lrm.reserve(List.of(lrm.fromName("reserved-1")), "alice");
        lrm.createResourceWithLabel("board-1", "hw");
        RemoteLockManager.get().enqueue(remoteRequest("board-1"), "client-a");
        lrm.createResourceWithLabel("printer-1", "test");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "holder");
        p.setDefinition(new CpsFlowDefinition("lock('printer-1') { semaphore 'hold' }", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("hold/1", b1);

        Schema schema;
        try (InputStream in = Files.newInputStream(SCHEMA)) {
            schema = SchemaLoader.load(new org.json.JSONObject(new JSONTokener(in)));
        }
        String body = j.createWebClient()
                .goTo("lockable-resources/api/json", "application/json")
                .getWebResponse()
                .getContentAsString();
        try {
            schema.validate(new org.json.JSONObject(body));
        } catch (ValidationException e) {
            throw new AssertionError(String.join("\n", e.getAllMessages()) + "\n" + body, e);
        }

        SemaphoreStep.success("hold/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
    }

    // ---------------------------------------------------------------------------
    private static JSONObject get(JenkinsRule j) throws Exception {
        String body = j.createWebClient()
                .goTo("lockable-resources/api/json", "application/json")
                .getWebResponse()
                .getContentAsString();
        return JSONObject.fromObject(body);
    }

    private static JSONObject resource(JSONObject api, String name) {
        for (Object o : api.getJSONArray("resources")) {
            JSONObject r = (JSONObject) o;
            if (name.equals(r.getString("name"))) {
                return r;
            }
        }
        throw new AssertionError("resource " + name + " not in " + api);
    }

    private static int status(JenkinsRule.WebClient wc, String path) throws Exception {
        Page page = wc.goTo(path, null);
        return page.getWebResponse().getStatusCode();
    }

    private static RemoteLockRequest remoteRequest(String resource) {
        return new RemoteLockRequest(resource, null, 0, null, false, "SEQUENTIAL", false, null, 0, 0, "MINUTES", null);
    }

    /** Grants Overall/Read to "reader" and nothing else, not even the permissions Read usually implies. */
    private static final class ReadWithoutViewStrategy extends AuthorizationStrategy {
        @Override
        public ACL getRootACL() {
            return ACL.lambda2((auth, permission) -> permission == Jenkins.READ && "reader".equals(auth.getName()));
        }

        @Override
        public Collection<String> getGroups() {
            return List.of();
        }
    }
}
