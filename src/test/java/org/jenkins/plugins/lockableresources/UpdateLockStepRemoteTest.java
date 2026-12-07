package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import hudson.model.Result;
import hudson.model.User;
import java.util.List;
import java.util.function.BooleanSupplier;
import jenkins.model.Jenkins;
import jenkins.security.ApiTokenProperty;
import net.sf.json.JSONObject;
import org.jenkins.plugins.lockableresources.actions.LockableResourcesRootAction;
import org.jenkins.plugins.lockableresources.remote.RemoteServerFixture;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * {@code updateLock(serverId: ...)}: the {@code updateLock} step for the resource that the enclosing remote
 * {@code lock()} holds on a server.
 *
 * <p>Most tests script the server with {@link RemoteServerFixture}, which is the way to see exactly what the
 * client sends and how it reacts to each answer. The last ones run against a real server (the controller itself):
 * a scripted server can not show that a resource really stays out of reach of a build that was already waiting
 * for it, nor that an update has the same effect on the server as the same update has locally.
 */
@WithJenkins
class UpdateLockStepRemoteTest {

    private static final String ACQUIRED_PLC_01 =
            "{\"lockId\":\"lock-1\",\"state\":\"ACQUIRED\",\"resources\":[\"plc-01\"]}";

    /** Runs {@code body}, and says in the log whether the step took it or what it was refused with. */
    private static final String ATTEMPT = """
            def attempt = { String what, Closure body ->
                try {
                    body()
                    echo "ACCEPTED ${what}"
                } catch (e) {
                    echo "REFUSED ${what}: ${e.message}"
                }
            }
            """;

    private static RemoteServerFixture startServer(String acquireStatus) throws Exception {
        RemoteServerFixture remote = new RemoteServerFixture();
        if (acquireStatus != null) {
            remote.setAcquireStatusResponse(acquireStatus);
        }
        remote.start();
        configureClient(remote);
        return remote;
    }

    private static void configureClient(RemoteServerFixture remote) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemotes(List.of(new RemoteConnection("server-a", remote.baseUrl(), "")));
        manager.setClientId("client-jenkins-a");
    }

    private static WorkflowRun run(JenkinsRule j, String name, String script) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(script, true));
        return job.scheduleBuild2(0).waitForStart();
    }

    @Test
    void updateLockDisablesTheResourceOnTheServer(JenkinsRule j) throws Exception {
        RemoteServerFixture remote = startServer(ACQUIRED_PLC_01);
        try {
            // a local resource of the same name is not the one that is meant
            LockableResourcesManager.get().createResource("plc-01");

            WorkflowRun run = run(j, "disable", """
                    lock(resource: 'plc-01', serverId: 'server-a') {
                        updateLock(serverId: 'server-a', resource: 'plc-01', disabledCause: 'tests crashed')
                        echo 'after update'
                    }
                    """);
            j.assertBuildStatusSuccess(j.waitForCompletion(run));

            assertEquals(1, remote.updateRequests.get());
            JSONObject sent = JSONObject.fromObject(remote.lastUpdateBody.get());
            assertEquals("plc-01", sent.getString("resource"));
            assertEquals("tests crashed", sent.getString("disabledCause"));
            assertEquals(2, sent.size(), "only what the step was given goes over the wire: " + sent);
            j.assertLogContains("Resource [plc-01] disabled on server [server-a]: tests crashed", run);
            j.assertLogContains("after update", run);
            assertEquals(1, remote.releaseRequests.get(), "the lock is still released as usual");
            assertFalse(LockableResourcesManager.get().fromName("plc-01").isDisabled());
        } finally {
            remote.stop();
        }
    }

    @Test
    void everyOptionIsSentAsItWasGiven(JenkinsRule j) throws Exception {
        RemoteServerFixture remote = startServer(ACQUIRED_PLC_01);
        try {
            WorkflowRun run = run(j, "options", """
                    lock(resource: 'plc-01', serverId: 'server-a') {
                        updateLock(serverId: 'server-a', resource: 'plc-01', createResource: true,
                                   addLabels: 'a b', removeLabels: 'c', setNote: 'checked', disabledCause: 'x')
                        updateLock(serverId: 'server-a', resource: 'plc-01', setLabels: 'p q')
                        updateLock(serverId: 'server-a', resource: 'plc-01', deleteResource: true)
                    }
                    """);
            j.assertBuildStatusSuccess(j.waitForCompletion(run));

            assertEquals(3, remote.updateBodies.size());
            assertEquals(
                    JSONObject.fromObject("{\"resource\":\"plc-01\",\"createResource\":true,\"addLabels\":\"a b\","
                            + "\"removeLabels\":\"c\",\"setNote\":\"checked\",\"disabledCause\":\"x\"}"),
                    JSONObject.fromObject(remote.updateBodies.get(0)));
            assertEquals(
                    JSONObject.fromObject("{\"resource\":\"plc-01\",\"setLabels\":\"p q\"}"),
                    JSONObject.fromObject(remote.updateBodies.get(1)));
            assertEquals(
                    JSONObject.fromObject("{\"resource\":\"plc-01\",\"deleteResource\":true}"),
                    JSONObject.fromObject(remote.updateBodies.get(2)));
        } finally {
            remote.stop();
        }
    }

    @Test
    void disabledCauseKeepsItsMeaningOverTheWire(JenkinsRule j) throws Exception {
        // For the step, a cause that is not given leaves the resource alone, while null, empty and blank all
        // enable it. The request must keep that difference: "not given" goes without the field, "enable" with null.
        RemoteServerFixture remote = startServer(ACQUIRED_PLC_01);
        try {
            WorkflowRun run = run(j, "cause", """
                    lock(resource: 'plc-01', serverId: 'server-a') {
                        updateLock(serverId: 'server-a', resource: 'plc-01', disabledCause: 'boom')
                        updateLock(serverId: 'server-a', resource: 'plc-01', disabledCause: null)
                        updateLock(serverId: 'server-a', resource: 'plc-01', disabledCause: '')
                        updateLock(serverId: 'server-a', resource: 'plc-01', disabledCause: '   ')
                        updateLock(serverId: 'server-a', resource: 'plc-01')
                    }
                    """);
            j.assertBuildStatusSuccess(j.waitForCompletion(run));

            List<String> bodies = remote.updateBodies;
            assertEquals(5, bodies.size());
            assertEquals("boom", JSONObject.fromObject(bodies.get(0)).getString("disabledCause"));
            for (int i = 1; i <= 3; i++) {
                JSONObject body = JSONObject.fromObject(bodies.get(i));
                assertTrue(body.containsKey("disabledCause"), "enable is sent: " + body);
                assertTrue(body.get("disabledCause") instanceof net.sf.json.JSONNull, "as null: " + body);
            }
            assertFalse(JSONObject.fromObject(bodies.get(4)).containsKey("disabledCause"), bodies.get(4));
            j.assertLogContains("Resource [plc-01] enabled on server [server-a].", run);
        } finally {
            remote.stop();
        }
    }

    @Test
    void theStepsOwnRulesApplyBeforeAnythingIsSent(JenkinsRule j) throws Exception {
        RemoteServerFixture remote = startServer(ACQUIRED_PLC_01);
        try {
            WorkflowRun run = run(j, "rules", ATTEMPT + """
                    lock(resource: 'plc-01', serverId: 'server-a') {
                        attempt('set and add') {
                            updateLock(serverId: 'server-a', resource: 'plc-01', setLabels: 'a', addLabels: 'b')
                        }
                        attempt('delete with note') {
                            updateLock(serverId: 'server-a', resource: 'plc-01', deleteResource: true, setNote: 'n')
                        }
                    }
                    """);
            j.assertBuildStatusSuccess(j.waitForCompletion(run));

            j.assertLogContains("REFUSED set and add: " + Messages.UpdateLockStep_error_setLabelsConflict(), run);
            j.assertLogContains(
                    "REFUSED delete with note: " + Messages.UpdateLockStep_error_deleteWithOtherOptions(), run);
            j.assertLogNotContains("ACCEPTED", run);
            assertEquals(0, remote.updateRequests.get(), "a request the step refuses is not sent");
        } finally {
            remote.stop();
        }
    }

    @Test
    void updateLockNeedsARemoteLockOfThisBuildOnThatResource(JenkinsRule j) throws Exception {
        RemoteServerFixture remote = startServer(ACQUIRED_PLC_01);
        try {
            WorkflowRun run = run(j, "not-held", ATTEMPT + """
                    attempt('outside') {
                        updateLock(serverId: 'server-a', resource: 'plc-01', disabledCause: 'boom')
                    }
                    lock(resource: 'plc-01', serverId: 'server-a') {
                        attempt('other resource') {
                            updateLock(serverId: 'server-a', resource: 'other', disabledCause: 'boom')
                        }
                        attempt('create') {
                            updateLock(serverId: 'server-a', resource: 'brand-new', createResource: true)
                        }
                    }
                    """);
            j.assertBuildStatusSuccess(j.waitForCompletion(run));

            j.assertLogContains(
                    "REFUSED outside: This build does not hold [plc-01] on the remote server server-a", run);
            j.assertLogContains(
                    "REFUSED other resource: This build does not hold [other] on the remote server server-a", run);
            j.assertLogContains(
                    "REFUSED create: This build does not hold [brand-new] on the remote server server-a", run);
            j.assertLogContains("A remote updateLock never creates a resource on the server.", run);
            j.assertLogNotContains("ACCEPTED", run);
            assertEquals(0, remote.updateRequests.get(), "nothing to ask the server when the build holds nothing");
        } finally {
            remote.stop();
        }
    }

    @Test
    void whenTheNamesAreNotKnownTheServerSaysWhichLockHoldsTheResource(JenkinsRule j) throws Exception {
        // an older server, or a build that was resumed, does not tell what its lock holds
        RemoteServerFixture remote = startServer("{\"lockId\":\"lock-1\",\"state\":\"ACQUIRED\"}");
        try {
            remote.setUpdateResponse(404, "{\"errorCode\":\"RESOURCE_NOT_HELD\",\"message\":\"not held\"}");
            WorkflowRun run = run(j, "unnamed", ATTEMPT + """
                    lock(resource: 'plc-01', serverId: 'server-a') {
                        attempt('update') {
                            updateLock(serverId: 'server-a', resource: 'plc-01', disabledCause: 'boom')
                        }
                    }
                    """);
            j.assertBuildStatusSuccess(j.waitForCompletion(run));

            assertEquals(1, remote.updateRequests.get(), "the server is asked, as the client can not tell");
            j.assertLogContains("REFUSED update: This build does not hold [plc-01] on the remote server server-a", run);
        } finally {
            remote.stop();
        }
    }

    @Test
    void aServerWithoutUpdateIsReportedAsSuch(JenkinsRule j) throws Exception {
        RemoteServerFixture remote = new RemoteServerFixture();
        remote.setAcquireStatusResponse(ACQUIRED_PLC_01);
        remote.setUpdateSupported(false);
        remote.start();
        configureClient(remote);
        try {
            WorkflowRun run = run(j, "old-server", ATTEMPT + """
                    lock(resource: 'plc-01', serverId: 'server-a') {
                        attempt('update') {
                            updateLock(serverId: 'server-a', resource: 'plc-01', disabledCause: 'boom')
                        }
                    }
                    """);
            j.assertBuildStatusSuccess(j.waitForCompletion(run));

            // a bare 404 is the route missing, not a wrong resource: the hint must not be "check exposeLabel"
            j.assertLogContains("REFUSED update: The remote server server-a does not support updateLock", run);
            j.assertLogContains("Update the Lockable Resources plugin on that server", run);
        } finally {
            remote.stop();
        }
    }

    @Test
    void aLockThatIsOverIsReported(JenkinsRule j) throws Exception {
        RemoteServerFixture remote = startServer(ACQUIRED_PLC_01);
        try {
            remote.setUpdateResponse(410, "{\"errorCode\":\"LOCK_NOT_FOUND\",\"message\":\"gone\"}");
            WorkflowRun run = run(j, "over", ATTEMPT + """
                    lock(resource: 'plc-01', serverId: 'server-a') {
                        attempt('update') {
                            updateLock(serverId: 'server-a', resource: 'plc-01', disabledCause: 'boom')
                        }
                    }
                    """);
            j.assertBuildStatusSuccess(j.waitForCompletion(run));

            j.assertLogContains("REFUSED update: The remote lock on the server server-a is no longer active", run);
        } finally {
            remote.stop();
        }
    }

    @Test
    void aRefusalOfTheServerFailsTheStepWithItsReason(JenkinsRule j) throws Exception {
        // fail closed, like the remote lock(): a change that was not made must not look as if it was
        RemoteServerFixture remote = startServer(ACQUIRED_PLC_01);
        try {
            remote.setUpdateResponse(
                    409,
                    "{\"errorCode\":\"UPDATE_REJECTED\",\"message\":\"Resource plc-01 is currently locked or queued"
                            + " and cannot be deleted.\"}");
            WorkflowRun run = run(j, "rejected", """
                    lock(resource: 'plc-01', serverId: 'server-a') {
                        updateLock(serverId: 'server-a', resource: 'plc-01', deleteResource: true)
                    }
                    """);
            j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(run));

            j.assertLogContains("errorCode=UPDATE_REJECTED", run);
            j.assertLogContains("is currently locked or queued and cannot be deleted", run);
            assertEquals(1, remote.releaseRequests.get(), "the lock is released although the step failed");
        } finally {
            remote.stop();
        }
    }

    @Test
    void aForcedServerIdSendsUpdateLockToTheServerToo(JenkinsRule j) throws Exception {
        // Delegated mode: no local resource can be reached from a pipeline, lock() included, so an
        // updateLock without any serverId must follow lock() instead of changing a local resource.
        RemoteServerFixture remote = startServer(ACQUIRED_PLC_01);
        try {
            LockableResourcesManager manager = LockableResourcesManager.get();
            manager.setForcedServerId("server-a");
            manager.createResource("plc-01");

            WorkflowRun run = run(j, "delegated", """
                    lock(resource: 'plc-01') {
                        updateLock(resource: 'plc-01', disabledCause: 'boom', setNote: 'n')
                    }
                    """);
            j.assertBuildStatusSuccess(j.waitForCompletion(run));

            assertEquals(1, remote.updateRequests.get());
            JSONObject sent = JSONObject.fromObject(remote.lastUpdateBody.get());
            assertEquals("boom", sent.getString("disabledCause"));
            assertEquals("n", sent.getString("setNote"));
            LockableResource local = manager.fromName("plc-01");
            assertFalse(local.isDisabled(), "the local resource of that name is not touched");
            assertEquals("", local.getNote());
        } finally {
            remote.stop();
        }
    }

    @Test
    void eachServerIdReachesItsOwnServer(JenkinsRule j) throws Exception {
        // Locks on two servers at once, with a resource of the same name on each: only the serverId tells the
        // updates apart. The step never guesses the server from the enclosing lock(), so a resource held on A and
        // named with B's serverId is refused, not sent to A.
        RemoteServerFixture serverA = new RemoteServerFixture("lock-a");
        RemoteServerFixture serverB = new RemoteServerFixture("lock-b");
        serverA.setAcquireStatusResponse(
                "{\"lockId\":\"lock-a\",\"state\":\"ACQUIRED\",\"resources\":[\"plc-01\",\"a-only\"]}");
        serverB.setAcquireStatusResponse("{\"lockId\":\"lock-b\",\"state\":\"ACQUIRED\",\"resources\":[\"plc-01\"]}");
        serverA.start();
        serverB.start();
        try {
            LockableResourcesManager manager = LockableResourcesManager.get();
            manager.setRemotes(List.of(
                    new RemoteConnection("server-a", serverA.baseUrl(), ""),
                    new RemoteConnection("server-b", serverB.baseUrl(), "")));
            manager.setClientId("client-jenkins-a");

            WorkflowRun run = run(j, "two-servers", ATTEMPT + """
                    lock(resource: 'plc-01', serverId: 'server-a', extra: [[resource: 'a-only']]) {
                        lock(resource: 'plc-01', serverId: 'server-b') {
                            updateLock(serverId: 'server-a', resource: 'plc-01', setNote: 'via a')
                            updateLock(serverId: 'server-b', resource: 'plc-01', disabledCause: 'via b')
                            attempt('a-only via b') {
                                updateLock(serverId: 'server-b', resource: 'a-only', setNote: 'must not land')
                            }
                        }
                    }
                    """);
            j.assertBuildStatusSuccess(j.waitForCompletion(run));

            assertEquals(
                    List.of(JSONObject.fromObject("{\"resource\":\"plc-01\",\"setNote\":\"via a\"}")),
                    serverA.updateBodies.stream().map(JSONObject::fromObject).toList(),
                    "server A gets its own update, and only that");
            assertEquals(
                    List.of(JSONObject.fromObject("{\"resource\":\"plc-01\",\"disabledCause\":\"via b\"}")),
                    serverB.updateBodies.stream().map(JSONObject::fromObject).toList(),
                    "server B gets its own update, and only that");
            j.assertLogContains(
                    "REFUSED a-only via b: This build does not hold [a-only] on the remote server server-b", run);
            j.assertLogNotContains("ACCEPTED a-only via b", run);
            assertEquals(1, serverA.releaseRequests.get());
            assertEquals(1, serverB.releaseRequests.get());
        } finally {
            serverA.stop();
            serverB.stop();
        }
    }

    // -----------------------------------------------------------------------
    // Against a real server
    // -----------------------------------------------------------------------

    /** This controller as its own server: {@code serverId: 'self'} reaches the resources defined here. */
    private static LockableResourcesManager selfServer(JenkinsRule j, String... resources) throws Exception {
        // A real client authenticates with an API token, which needs no crumb; this one is anonymous.
        j.jenkins.setCrumbIssuer(null);
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("exposed");
        for (String name : resources) {
            manager.createResourceWithLabel(name, "exposed");
        }
        manager.setRemotes(List.of(new RemoteConnection("self", j.getURL().toString(), "")));
        manager.setClientId("client-a");
        return manager;
    }

    @Test
    void aResourceDisabledInsideTheLockIsNotHandedToAWaitingBuild(JenkinsRule j) throws Exception {
        // A build holds plc-01 remotely, and another one is already waiting for it when the holder finds it
        // broken: it disables the resource from its catch block and fails. When the lock is released the waiter
        // must not get the resource, and must get it as soon as somebody enables it. This is the case the
        // feature was asked for.
        LockableResourcesManager manager = selfServer(j, "plc-01");

        WorkflowRun holder = run(j, "holder", """
                lock(resource: 'plc-01', serverId: 'self') {
                    try {
                        semaphore 'inside'
                        error 'tests crashed'
                    } catch (e) {
                        updateLock(serverId: 'self', resource: 'plc-01', disabledCause: "crashed: ${e.message}")
                        throw e
                    }
                }
                """);
        SemaphoreStep.waitForStart("inside/1", holder);

        WorkflowRun waiter = run(j, "waiter", """
                lock('plc-01') {
                    echo 'second inside'
                }
                """);
        j.waitForMessage("is not free, waiting for execution", waiter);

        SemaphoreStep.success("inside/1", null);
        j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(holder));
        j.assertLogContains("tests crashed", holder);
        j.assertLogContains("Resource [plc-01] disabled on server [self]", holder);

        LockableResource resource = manager.fromName("plc-01");
        assertNotNull(resource);
        awaitTrue(() -> resource.isFree(), "the remote lock is released");
        assertEquals("[remote: client-a] crashed: tests crashed", resource.getDisabledCause());

        // give the queue the time it would need to hand the resource over, if it were going to
        Thread.sleep(2000);
        assertTrue(waiter.isBuilding(), "the waiter must not run on a disabled resource");
        j.assertLogNotContains("second inside", waiter);
        assertTrue(resource.isFree());

        // an administrator's way back
        manager.setDisabledCause(resource, null);
        j.assertBuildStatusSuccess(j.waitForCompletion(waiter));
        j.assertLogContains("second inside", waiter);
    }

    @Test
    void aRemoteUpdateHasTheEffectOfTheSameLocalOne(JenkinsRule j) throws Exception {
        // The same updateLock, once for a local resource and once through the remote API for a held one, must
        // leave the two resources the same - apart from the origin the server puts in front of a remote cause.
        LockableResourcesManager manager = selfServer(j, "plc-01", "local-01");
        for (String name : List.of("plc-01", "local-01")) {
            manager.fromName(name).setLabelsFromString("exposed old keep");
        }

        WorkflowRun run = run(j, "same", ATTEMPT + """
                def options = [addLabels: 'new more', removeLabels: 'old', setNote: 'checked', disabledCause: 'broken']
                updateLock([resource: 'local-01'] + options)
                lock(resource: 'plc-01', serverId: 'self') {
                    updateLock([serverId: 'self', resource: 'plc-01'] + options)
                    attempt('delete while held') {
                        updateLock(serverId: 'self', resource: 'plc-01', deleteResource: true)
                    }
                }
                """);
        j.assertBuildStatusSuccess(j.waitForCompletion(run));

        LockableResource remote = manager.fromName("plc-01");
        LockableResource local = manager.fromName("local-01");
        assertNotNull(remote, "deleting a resource that is held is refused, as it is locally");
        assertNotNull(local);
        assertEquals(local.getLabelsAsList(), remote.getLabelsAsList());
        assertEquals(List.of("exposed", "keep", "new", "more"), remote.getLabelsAsList());
        assertEquals(local.getNote(), remote.getNote());
        assertEquals("broken", local.getDisabledCause());
        assertEquals("[remote: client-a] broken", remote.getDisabledCause());
        j.assertLogContains("REFUSED delete while held: ", run);
        j.assertLogContains("is currently locked or queued and cannot be deleted", run);
    }

    @Test
    void theServerChecksThePermissionOfTheClientsUser(JenkinsRule j) throws Exception {
        // The client authenticates with a user's API token, and the server checks for that user what its resources
        // page checks for the same change: without Disable the step fails and the resource stays enabled.
        LockableResourcesManager manager = selfServer(j, "plc-01");
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ, LockableResourcesRootAction.REMOTE)
                .everywhere()
                .to("lr-client"));
        String token = User.getById("lr-client", true)
                .getProperty(ApiTokenProperty.class)
                .generateNewToken("remote client")
                .plainValue;
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new UsernamePasswordCredentialsImpl(
                        CredentialsScope.GLOBAL, "lr-client-token", "server user", "lr-client", token));
        manager.setRemotes(List.of(new RemoteConnection("self", j.getURL().toString(), "lr-client-token")));
        String script = ATTEMPT + """
                lock(resource: 'plc-01', serverId: 'self') {
                    attempt('disable') {
                        updateLock(serverId: 'self', resource: 'plc-01', disabledCause: 'broken')
                    }
                }
                """;

        WorkflowRun refused = run(j, "refused", script);
        j.assertBuildStatusSuccess(j.waitForCompletion(refused));
        j.assertLogContains("REFUSED disable: ", refused);
        j.assertLogContains("errorCode=MISSING_PERMISSION", refused);
        j.assertLogContains("Lockable Resources/Disable (disabledCause)", refused);
        assertFalse(manager.fromName("plc-01").isDisabled());

        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ, LockableResourcesRootAction.REMOTE, LockableResourcesRootAction.DISABLE)
                .everywhere()
                .to("lr-client"));
        WorkflowRun accepted = run(j, "accepted", script);
        j.assertBuildStatusSuccess(j.waitForCompletion(accepted));
        j.assertLogContains("ACCEPTED disable", accepted);
        assertEquals("[remote: client-a] broken", manager.fromName("plc-01").getDisabledCause());
    }

    private static void awaitTrue(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 20_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("Timed out waiting until: " + what);
            }
            Thread.sleep(100);
        }
    }
}
