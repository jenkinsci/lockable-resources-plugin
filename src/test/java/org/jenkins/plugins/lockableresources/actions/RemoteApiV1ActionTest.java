package org.jenkins.plugins.lockableresources.actions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import java.io.BufferedReader;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.htmlunit.html.HtmlPage;
import org.jenkins.plugins.lockableresources.LockableResource;
import org.jenkins.plugins.lockableresources.LockableResourcesManager;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.StaplerResponse2;
import org.kohsuke.stapler.verb.GET;

@WithJenkins
class RemoteApiV1ActionTest {

    @Test
    void acquireJsonGroupOnlyExtraInheritsMainGroup(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("exposed");
        manager.createResourceWithLabel("protected-one", "exposed");
        manager.fromName("protected-one").setGroup("production");
        manager.createResourceWithLabel("protected-two", "exposed");
        manager.fromName("protected-two").setGroup("production");
        manager.createResourceWithLabel("hidden", "");
        manager.fromName("hidden").setGroup("production");
        manager.createResourceWithLabel("ordinary", "exposed");
        RemoteApiV1Action action = new RemoteApiV1Action();

        assertJsonError(
                invokeAcquire(action, "{\"lockRequest\":{\"extra\":[{\"quantity\":1}]}}"), 400, "INVALID_EXTRA");
        assertJsonError(
                invokeAcquire(action, "{\"lockRequest\":{\"group\":\"missing\",\"extra\":[{\"quantity\":1}]}}"),
                404,
                "UNKNOWN_GROUP");
        ResponseCapture result = invokeAcquire(action, """
                {"lockRequest":{"group":"production","extra":[{"quantity":1}]}}
                """);
        assertEquals(202, result.status());
        assertEquals("ACQUIRED", result.json().getString("state"));
        assertNotNull(manager.fromName("protected-one").getRemoteLockedBy());
        assertTrue(manager.fromName("protected-two").isFree());
        assertTrue(manager.fromName("hidden").isFree());
        assertTrue(manager.fromName("ordinary").isFree());
        invokeRelease(result.json().getString("lockId"));
    }

    @Test
    void acquireJsonGroupAndInheritedExtraAreEnforced(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("exposed");
        manager.createResourceWithLabel("ordinary", "device exposed");
        manager.createResourceWithLabel("protected", "device exposed");
        manager.fromName("protected").setGroup("production");
        manager.createResourceWithLabel("extra-protected", "exposed");
        manager.fromName("extra-protected").setGroup("production");
        RemoteApiV1Action action = new RemoteApiV1Action();
        assertJsonError(
                invokeAcquire(action, "{\"lockRequest\":{\"resource\":\"protected\"}}"), 400, "INVALID_REQUEST");
        assertJsonError(
                invokeAcquire(action, "{\"lockRequest\":{\"label\":\"device\",\"group\":\"missing\"}}"),
                404,
                "UNKNOWN_LABEL");
        ResponseCapture result = invokeAcquire(action, """
                {"lockRequest":{"label":"device","group":"production","quantity":1,
                  "extra":[{"resource":"extra-protected"},{"resource":"ordinary","group":"common"}]}}
                """);
        assertEquals(202, result.status());
        assertEquals("ACQUIRED", result.json().getString("state"));
        assertNotNull(manager.fromName("protected").getRemoteLockedBy());
        assertNotNull(manager.fromName("extra-protected").getRemoteLockedBy());
        assertNotNull(manager.fromName("ordinary").getRemoteLockedBy());
        invokeRelease(result.json().getString("lockId"));
    }

    @BeforeEach
    void setUp() {
        System.setProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE, "true");
    }

    @Test
    void remoteApiContract(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        RemoteApiV1Action action = new RemoteApiV1Action();

        manager.setRemoteApiEnabled(false);
        assertJsonError(invokeAcquire(action, jsonBody("resource", "resource-1")), 403, "REMOTE_API_DISABLED");
        assertJsonError(invokeAcquireStatus("lock-1"), 403, "REMOTE_API_DISABLED");
        assertJsonError(invokeHeartbeat("lock-1"), 403, "REMOTE_API_DISABLED");
        assertJsonError(invokeRelease("lock-1"), 403, "REMOTE_API_DISABLED");

        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("");
        manager.createResource("resource-1");
        // M1E: an unexposed/unknown resource is rejected up front with a uniform 404 (admission).
        assertJsonError(invokeAcquire(action, jsonBody("resource", "resource-1")), 404, "UNKNOWN_RESOURCE");

        manager.setExposeLabel("remote-enabled");
        manager.createResourceWithLabel("resource-2", "different-label");
        assertJsonError(invokeAcquire(action, jsonBody("resource", "resource-2")), 404, "UNKNOWN_RESOURCE");

        manager.createResourceWithLabel("resource-3", "remote-enabled");
        assertJsonError(
                invokeAcquire(action, "{\"lockRequest\":{\"resource\":\"resource-3\"},\"heartbeatIntervalSeconds\":0}"),
                400,
                "INVALID_HEARTBEAT_INTERVAL");
        assertJsonError(
                invokeAcquire(
                        action, "{\"lockRequest\":{\"resource\":\"resource-3\"},\"heartbeatIntervalSeconds\":-1}"),
                400,
                "INVALID_HEARTBEAT_INTERVAL");
        assertJsonError(
                invokeAcquire(
                        action, "{\"lockRequest\":{\"resource\":\"resource-3\"},\"heartbeatIntervalSeconds\":\"abc\"}"),
                400,
                "INVALID_HEARTBEAT_INTERVAL");

        ResponseCapture acquire = invokeAcquire(
                action, "{\"lockRequest\":{\"resource\":\"resource-3\"},\"clientId\":\"http://client-a/\"}");
        assertEquals(202, acquire.status());
        JSONObject payload = acquire.json();
        assertEquals("ACQUIRED", payload.getString("state"));
        assertFalse(payload.getString("lockId").isEmpty());

        assertNotNull(new LockableResourcesRootAction().getDynamic("remote"));
    }

    @Test
    void acquireReturns400WhenBothResourceAndLabelAreAbsent(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().setRemoteApiEnabled(true);
        LockableResourcesManager.get().setAllowEmptyOrNullValues(false);

        assertJsonError(invokeAcquire(new RemoteApiV1Action(), "{\"lockRequest\":{}}"), 400, "INVALID_REQUEST");
    }

    @Test
    void acquireAcceptsAnEmptyRequestWhenEmptyValuesAreAllowed(JenkinsRule j) throws Exception {
        // The boundary used to reject a target-less request unconditionally, while a local lock() honours
        // allowEmptyOrNullValues - so the same call behaved differently over the bridge.
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setAllowEmptyOrNullValues(true);

        ResponseCapture result = invokeAcquire(new RemoteApiV1Action(), "{\"lockRequest\":{}}");
        assertEquals(202, result.status.get());
    }

    @Test
    void acquireRejectsResourceAndLabelTogether(JenkinsRule j) throws Exception {
        // Canonical lock() refuses this combination; the bridge used to accept it (M1E-2).
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");

        assertJsonError(
                invokeAcquire(new RemoteApiV1Action(), "{\"lockRequest\":{\"resource\":\"board-1\",\"label\":\"hw\"}}"),
                400,
                "INVALID_REQUEST");
    }

    @Test
    void acquireRejectsPriorityCombinedWithInversePrecedence(JenkinsRule j) throws Exception {
        // Canonical lock() refuses this combination too; the bridge used to accept it silently.
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");

        assertJsonError(
                invokeAcquire(
                        new RemoteApiV1Action(),
                        "{\"lockRequest\":{\"resource\":\"board-1\",\"priority\":5,\"inversePrecedence\":true}}"),
                400,
                "INVALID_REQUEST");
    }

    @Test
    void acquireByLabelSucceedsWhenExposed(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");

        ResponseCapture result =
                invokeAcquire(new RemoteApiV1Action(), "{\"lockRequest\":{\"label\":\"hw\",\"quantity\":1}}");
        assertEquals(202, result.status());
        assertEquals("ACQUIRED", result.json().getString("state"));
    }

    @Test
    void acquireStatusIncludesLockEnvVarsWhenVariableIsSet(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");

        ResponseCapture acquire = invokeAcquire(
                new RemoteApiV1Action(), "{\"lockRequest\":{\"resource\":\"board-1\",\"variable\":\"MY_RES\"}}");
        assertEquals(202, acquire.status());
        String lockId = acquire.json().getString("lockId");

        ResponseCapture status = invokeAcquireStatus(lockId);
        assertEquals(200, status.status());
        assertEquals("ACQUIRED", status.json().getString("state"));
        net.sf.json.JSONObject envVars = status.json().optJSONObject("lockEnvVars");
        assertNotNull(envVars);
        assertEquals("board-1", envVars.getString("MY_RES"));
        assertEquals("board-1", envVars.getString("MY_RES0"));
    }

    @Test
    void acquireWithExtraResourceSucceeds(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");
        manager.createResourceWithLabel("board-2", "hw");

        ResponseCapture result = invokeAcquire(
                new RemoteApiV1Action(),
                "{\"lockRequest\":{\"resource\":\"board-1\"," + "\"extra\":[{\"resource\":\"board-2\"}]}}");
        assertEquals(202, result.status());
        assertEquals("ACQUIRED", result.json().getString("state"));
    }

    @Test
    void acquireWithExtraUnexposedResourceReturns404(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");
        manager.createResource("internal-resource");

        // M1E: an unexposed extra selector fails admission → the whole request is rejected (404),
        // uniform with the unknown-resource case; nothing is partially locked.
        assertJsonError(
                invokeAcquire(
                        new RemoteApiV1Action(),
                        "{\"lockRequest\":{\"resource\":\"board-1\","
                                + "\"extra\":[{\"resource\":\"internal-resource\"}]}}"),
                404,
                "UNKNOWN_RESOURCE");
    }

    @Test
    void acquireWithInvalidSelectStrategyReturns400(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");

        // L-4: an unrecognised resourceSelectStrategy is a client error → 400.
        assertJsonError(
                invokeAcquire(
                        new RemoteApiV1Action(),
                        "{\"lockRequest\":{\"resource\":\"board-1\",\"resourceSelectStrategy\":\"BOGUS\"}}"),
                400,
                "INVALID_REQUEST");
    }

    @Test
    void acquireRejectsFieldValuesItCannotInterpret(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");
        RemoteApiV1Action action = new RemoteApiV1Action();

        // A quantity that is not a number used to read as 0, and 0 on a label means "every match" -
        // so a typo asked for the whole group instead of the one machine that was meant.
        assertJsonError(
                invokeAcquire(action, "{\"lockRequest\":{\"label\":\"hw\",\"quantity\":\"abc\"}}"),
                400,
                "INVALID_FIELD_VALUE");
        assertJsonError(
                invokeAcquire(action, "{\"lockRequest\":{\"label\":\"hw\",\"quantity\":true}}"),
                400,
                "INVALID_FIELD_VALUE");
        assertJsonError(
                invokeAcquire(action, "{\"lockRequest\":{\"resource\":\"board-1\",\"priority\":\"high\"}}"),
                400,
                "INVALID_FIELD_VALUE");

        // A timeout that cannot be read used to disable the deadline rather than be refused, which
        // turned a bounded wait into an unbounded one with nothing to see from the caller's side.
        assertJsonError(
                invokeAcquire(
                        action, "{\"lockRequest\":{\"resource\":\"board-1\",\"timeoutForAllocateResource\":\"soon\"}}"),
                400,
                "INVALID_FIELD_VALUE");
        // MINUTE for MINUTES: the local step rejects this in setTimeoutUnit, and now so does the wire.
        assertJsonError(
                invokeAcquire(
                        action,
                        "{\"lockRequest\":{\"resource\":\"board-1\",\"timeoutForAllocateResource\":5,\"timeoutUnit\":\"MINUTE\"}}"),
                400,
                "INVALID_FIELD_VALUE");

        // The same rule inside an extra entry, which is parsed separately.
        assertJsonError(
                invokeAcquire(
                        action,
                        "{\"lockRequest\":{\"resource\":\"board-1\",\"extra\":[{\"label\":\"hw\",\"quantity\":\"all\"}]}}"),
                400,
                "INVALID_FIELD_VALUE");
    }

    @Test
    void acquireStillAcceptsTheLooseFormsClientsActuallySend(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");
        manager.createResourceWithLabel("board-2", "hw");
        RemoteApiV1Action action = new RemoteApiV1Action();

        // Strict parsing must not mean brittle parsing. json-lib reads a numeric string as a number
        // and clients in the wild send one, so "1" has to keep working.
        ResponseCapture numericString =
                invokeAcquire(action, "{\"lockRequest\":{\"label\":\"hw\",\"quantity\":\"1\"}}");
        assertEquals(202, numericString.status());
        assertEquals("ACQUIRED", numericString.json().getString("state"));

        // An explicit null is how serialisers spell "not set"; refusing it would break callers over
        // nothing. It means the same as leaving the field out.
        ResponseCapture explicitNulls = invokeAcquire(
                action,
                "{\"lockRequest\":{\"resource\":\"board-2\",\"quantity\":null,\"priority\":null,"
                        + "\"timeoutForAllocateResource\":null,\"timeoutUnit\":null}}");
        assertEquals(202, explicitNulls.status());
        assertEquals("ACQUIRED", explicitNulls.json().getString("state"));

        // A blank unit falls back to the default, as LockStep#setTimeoutUnit does; lower case is
        // accepted and normalised, again matching the local step.
        manager.createResourceWithLabel("board-3", "hw");
        ResponseCapture blankUnit = invokeAcquire(
                action,
                "{\"lockRequest\":{\"resource\":\"board-3\",\"timeoutForAllocateResource\":5,\"timeoutUnit\":\"  \"}}");
        assertEquals(202, blankUnit.status());

        manager.createResourceWithLabel("board-4", "hw");
        ResponseCapture lowerCaseUnit = invokeAcquire(
                action,
                "{\"lockRequest\":{\"resource\":\"board-4\",\"timeoutForAllocateResource\":5,\"timeoutUnit\":\"seconds\"}}");
        assertEquals(202, lowerCaseUnit.status());

        // Zero and negative keep their existing meanings. Both are expressible through a local
        // lock() and mean "no limit" there, so this endpoint is not the place to start refusing them.
        manager.createResourceWithLabel("board-5", "hw");
        ResponseCapture negative = invokeAcquire(
                action,
                "{\"lockRequest\":{\"resource\":\"board-5\",\"quantity\":-1,\"timeoutForAllocateResource\":-5}}");
        assertEquals(202, negative.status());

        // A null selector is no selector. json-lib hands back the string "null" for a JSON null, so
        // this used to go looking for a resource actually named "null" and report it missing - an
        // answer that sends the caller hunting for the wrong problem.
        assertJsonError(invokeAcquire(action, "{\"lockRequest\":{\"resource\":null}}"), 400, "INVALID_REQUEST");

        // Same for variable: an unset one must not export an environment variable called "null".
        manager.createResourceWithLabel("board-6", "hw");
        ResponseCapture nullVariable =
                invokeAcquire(action, "{\"lockRequest\":{\"resource\":\"board-6\",\"variable\":null}}");
        assertEquals(202, nullVariable.status());
        JSONObject status =
                invokeAcquireStatus(nullVariable.json().getString("lockId")).json();
        assertFalse(status.containsKey("lockEnvVars"), "no variable was asked for, so none is exported");
    }

    @Test
    void pausedServerRefusesNewAcquiresButKeepsLeasesWorking(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");
        manager.createResourceWithLabel("board-2", "hw");

        ResponseCapture acquired = invokeAcquire(new RemoteApiV1Action(), jsonBody("resource", "board-1"));
        assertEquals(202, acquired.status.get());
        String lockId =
                net.sf.json.JSONObject.fromObject(acquired.body.toString()).getString("lockId");

        manager.setAcceptNewAcquires(false);

        // New acquires are refused with a "come back later", not an error the client should give up on.
        assertJsonError(
                invokeAcquire(new RemoteApiV1Action(), jsonBody("resource", "board-2")), 503, "ACQUIRES_PAUSED");

        // Everything the lease in flight needs keeps working.
        assertEquals(200, invokeAcquireStatus(lockId).status.get());
        assertEquals(204, invokeHeartbeat(lockId).status.get());
        assertEquals(204, invokeRelease(lockId).status.get());

        manager.setAcceptNewAcquires(true);
        assertEquals(
                202,
                invokeAcquire(new RemoteApiV1Action(), jsonBody("resource", "board-2"))
                        .status
                        .get());
    }

    @Test
    void resourcesListsExposedResourcesWithTheirState(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");
        manager.createResourceWithLabel("board-2", "hw");
        manager.createResourceWithLabel("internal-1", "secret");

        ResponseCapture acquire = invokeAcquire(new RemoteApiV1Action(), jsonBody("resource", "board-1"));
        assertEquals(202, acquire.status.get());

        ResponseCapture result = invokeResources();
        assertEquals(200, result.status.get());
        net.sf.json.JSONObject payload = net.sf.json.JSONObject.fromObject(result.body.toString());
        assertTrue(payload.getBoolean("acceptNewAcquires"));

        net.sf.json.JSONArray resources = payload.getJSONArray("resources");
        assertEquals(2, resources.size(), "only exposed resources are listed");

        net.sf.json.JSONObject held = resources.getJSONObject(0);
        assertEquals("board-1", held.getString("name"));
        assertEquals("LOCKED", held.getString("state"));
        assertEquals("REMOTE_CLIENT", held.getString("heldByKind"));

        assertEquals("FREE", resources.getJSONObject(1).getString("state"));
    }

    @Test
    void resourcesDoesNotLeakHolderDetails(JenkinsRule j) throws Exception {
        // The server's admin exposed resources, not the names of the builds using them, and this list is
        // rendered on a controller whose viewers may have no account here.
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");

        LockableResource resource = manager.fromName("board-1");
        resource.setNote("internal note");
        resource.setLockReason("because of ticket 1234");
        manager.reserve(java.util.List.of(resource), "operator-a");

        String body = invokeResources().body.toString();
        assertFalse(body.contains("internal note"), body);
        assertFalse(body.contains("ticket 1234"), body);
        assertFalse(body.contains("operator-a"), body);
        assertTrue(body.contains("\"heldByKind\":\"ADMIN\""), body);
    }

    @Test
    void resourcesReportsThePausedServerWhileStatesStayTruthful(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");
        manager.setAcceptNewAcquires(false);

        net.sf.json.JSONObject payload =
                net.sf.json.JSONObject.fromObject(invokeResources().body.toString());
        assertFalse(payload.getBoolean("acceptNewAcquires"));
        // A free resource is still reported as free: "you cannot take it right now" is the page's job.
        assertEquals("FREE", payload.getJSONArray("resources").getJSONObject(0).getString("state"));
    }

    @Test
    void resourcesReportsDisabledResourcesWithoutChangingTheirState(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");
        manager.createResourceWithLabel("board-2", "hw");
        manager.createResourceWithLabel("board-3", "hw");
        manager.setDisabledCause(manager.fromName("board-1"), "Broken power supply");

        // a disabled resource that is still held keeps its LOCKED state
        ResponseCapture acquire = invokeAcquire(new RemoteApiV1Action(), jsonBody("resource", "board-3"));
        assertEquals(202, acquire.status.get());
        manager.setDisabledCause(manager.fromName("board-3"), "Retire after this run");

        net.sf.json.JSONArray resources = net.sf.json.JSONObject.fromObject(
                        invokeResources().body.toString())
                .getJSONArray("resources");
        assertEquals(3, resources.size());

        net.sf.json.JSONObject disabled = resources.getJSONObject(0);
        assertEquals("board-1", disabled.getString("name"));
        assertEquals("FREE", disabled.getString("state"));
        assertTrue(disabled.getBoolean("disabled"));

        net.sf.json.JSONObject enabled = resources.getJSONObject(1);
        assertEquals("board-2", enabled.getString("name"));
        assertEquals("FREE", enabled.getString("state"));
        assertFalse(enabled.getBoolean("disabled"));

        net.sf.json.JSONObject held = resources.getJSONObject(2);
        assertEquals("board-3", held.getString("name"));
        assertEquals("LOCKED", held.getString("state"));
        assertTrue(held.getBoolean("disabled"));

        // the cause is free text written by an administrator, like the note: it is not disclosed
        String body = invokeResources().body.toString();
        assertFalse(body.contains("disabledCause"), body);
        assertFalse(body.contains("Broken power supply"), body);
        assertFalse(body.contains("Retire after this run"), body);

        manager.setDisabledCause(manager.fromName("board-1"), null);
        net.sf.json.JSONObject reEnabled = net.sf.json.JSONObject.fromObject(
                        invokeResources().body.toString())
                .getJSONArray("resources")
                .getJSONObject(0);
        assertFalse(reEnabled.getBoolean("disabled"));
    }

    @Test
    void resourcesIsRefusedWhileTheRemoteApiIsDisabled(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().setRemoteApiEnabled(false);

        assertJsonError(invokeResources(), 403, "REMOTE_API_DISABLED");
    }

    @Test
    void acquireWithOversizedBodyReturns413(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);

        // M1F L-c: a body larger than the cap is rejected with 413 instead of being read unbounded.
        StringBuilder huge = new StringBuilder(RemoteApiV1Action.MAX_BODY_CHARS + 4096);
        huge.append("{\"lockRequest\":{\"resource\":\"board-1\",\"reason\":\"");
        while (huge.length() <= RemoteApiV1Action.MAX_BODY_CHARS) {
            huge.append("xxxxxxxxxxxxxxxx");
        }
        huge.append("\"}}");

        assertJsonError(invokeAcquire(new RemoteApiV1Action(), huge.toString()), 413, "PAYLOAD_TOO_LARGE");
    }

    @Test
    void acquireWithInvalidExtraEntryReturns400(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");

        assertJsonError(
                invokeAcquire(
                        new RemoteApiV1Action(), "{\"lockRequest\":{\"resource\":\"board-1\"," + "\"extra\":[{}]}}"),
                400,
                "INVALID_EXTRA");
    }

    @Test
    void acquireWithExtraLabelEntrySucceedsAndLocksLabelResource(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");
        manager.createResourceWithLabel("gpu-1", "gpu hw");

        // lock(resource: 'board-1', extra: [[label: 'gpu', quantity: 1]])
        ResponseCapture result = invokeAcquire(
                new RemoteApiV1Action(),
                "{\"lockRequest\":{\"resource\":\"board-1\"," + "\"extra\":[{\"label\":\"gpu\",\"quantity\":1}]}}");
        assertEquals(202, result.status());
        assertEquals("ACQUIRED", result.json().getString("state"));
        // The label-based extra resource must actually be locked (M1B dropped it silently).
        assertNotNull(manager.fromName("gpu-1").getRemoteLockedBy());
    }

    @Test
    void acquireByLabelWithoutQuantityLocksAll(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");
        manager.createResourceWithLabel("board-2", "hw");

        // No "quantity" field → must mean ALL (local "0 means all"), not 1.
        ResponseCapture result = invokeAcquire(new RemoteApiV1Action(), "{\"lockRequest\":{\"label\":\"hw\"}}");
        assertEquals(202, result.status());
        assertEquals("ACQUIRED", result.json().getString("state"));
        assertNotNull(manager.fromName("board-1").getRemoteLockedBy());
        assertNotNull(manager.fromName("board-2").getRemoteLockedBy());
    }

    @Test
    void acquireExtraOnlySucceeds(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");

        // lock(extra: [[resource: 'board-1']]) — no main resource/label (local lock() allows this)
        ResponseCapture result =
                invokeAcquire(new RemoteApiV1Action(), "{\"lockRequest\":{\"extra\":[{\"resource\":\"board-1\"}]}}");
        assertEquals(202, result.status());
        assertEquals("ACQUIRED", result.json().getString("state"));
    }

    @Test
    void remoteEndpointsRequireDedicatedPermission(JenkinsRule j) throws Exception {
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new org.jvnet.hudson.test.MockAuthorizationStrategy()
                .grant(jenkins.model.Jenkins.READ)
                .everywhere()
                .to("reader")
                .grant(jenkins.model.Jenkins.READ, LockableResourcesRootAction.REMOTE)
                .everywhere()
                .to("remote-client"));

        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-enabled");
        manager.createResourceWithLabel("resource-perm", "remote-enabled");

        RemoteApiV1Action action = new RemoteApiV1Action();

        // Plain READ must NOT be enough for any remote endpoint (review finding 5-1)
        try (hudson.security.ACLContext ignored = hudson.security.ACL.as2(
                hudson.model.User.getById("reader", true).impersonate2())) {
            org.junit.jupiter.api.Assertions.assertThrows(
                    org.springframework.security.access.AccessDeniedException.class,
                    () -> invokeAcquire(action, jsonBody("resource", "resource-perm")));
            org.junit.jupiter.api.Assertions.assertThrows(
                    org.springframework.security.access.AccessDeniedException.class,
                    () -> invokeAcquireStatus("any-lock-id"));
            org.junit.jupiter.api.Assertions.assertThrows(
                    org.springframework.security.access.AccessDeniedException.class,
                    () -> invokeHeartbeat("any-lock-id"));
            org.junit.jupiter.api.Assertions.assertThrows(
                    org.springframework.security.access.AccessDeniedException.class,
                    () -> invokeRelease("any-lock-id"));
        }

        // A user holding the dedicated REMOTE permission can acquire
        try (hudson.security.ACLContext ignored = hudson.security.ACL.as2(
                hudson.model.User.getById("remote-client", true).impersonate2())) {
            ResponseCapture acquire = invokeAcquire(action, jsonBody("resource", "resource-perm"));
            assertEquals(202, acquire.status());
            assertEquals("ACQUIRED", acquire.json().getString("state"));
        }
    }

    @Test
    void acquireStatusEndpointIsExplicitlyGetAnnotated() throws Exception {
        Method doIndex = RemoteApiV1Action.AcquireStatusResource.class.getDeclaredMethod(
                "doIndex", StaplerRequest2.class, StaplerResponse2.class);
        assertNotNull(doIndex.getAnnotation(GET.class));
    }

    @Test
    void resourcesEndpointIsExplicitlyGetAnnotated() throws Exception {
        // Without a verb annotation Stapler routes any method here, which the Jenkins security scan
        // reports as a CSRF risk. The endpoint is read-only, so GET is the honest restriction.
        Method doIndex = RemoteApiV1Action.ResourcesResource.class.getDeclaredMethod(
                "doIndex", StaplerRequest2.class, StaplerResponse2.class);
        assertNotNull(doIndex.getAnnotation(GET.class));
    }

    @Test
    void overviewQueueItemsCountsTheSameRowsAsTheQueueTab(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("overview-r1", "remote-ok");
        manager.createResourceWithLabel("overview-r2", "remote-ok");

        RemoteApiV1Action remoteApi = new RemoteApiV1Action();
        LockableResourcesRootAction page = new LockableResourcesRootAction();
        String holderId = null;
        String firstWaiterId = null;
        String secondWaiterId = null;
        WorkflowRun localWaiter = null;
        try {
            ResponseCapture holder = invokeAcquire(remoteApi, """
                    {"lockRequest":{"resource":"overview-r1","extra":[{"resource":"overview-r2"}]},"clientId":"holder"}
                    """);
            assertEquals(202, holder.status());
            holderId = holder.json().getString("lockId");
            assertEquals("ACQUIRED", invokeAcquireStatus(holderId).json().getString("state"));

            ResponseCapture firstWaiter = invokeAcquire(remoteApi, """
                    {"lockRequest":{"resource":"overview-r1"},"clientId":"waiter-one"}
                    """);
            assertEquals(202, firstWaiter.status());
            firstWaiterId = firstWaiter.json().getString("lockId");
            assertEquals("QUEUED", invokeAcquireStatus(firstWaiterId).json().getString("state"));

            // one remote request for two resources is still one row on the Queue tab
            ResponseCapture secondWaiter = invokeAcquire(remoteApi, """
                    {"lockRequest":{"resource":"overview-r1","extra":[{"resource":"overview-r2"}]},"clientId":"waiter-two"}
                    """);
            assertEquals(202, secondWaiter.status());
            secondWaiterId = secondWaiter.json().getString("lockId");
            assertEquals("QUEUED", invokeAcquireStatus(secondWaiterId).json().getString("state"));

            assertEquals(2, page.getQueue().getAll().size(), "the Queue tab shows both remote requests");
            assertEquals(2, page.getSummary().getQueueItems(), "the Overview counts the remote requests");
            HtmlPage overview = j.createWebClient().goTo("lockable-resources/");
            assertNull(
                    overview.querySelector(".lr-queue-details"),
                    "no empty details box when no waiting build can be linked");

            // a local Pipeline waiting next to the remote requests adds its own row
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "local-waiter");
            p.setDefinition(new CpsFlowDefinition("lock('overview-r1') { echo 'got it' }", true));
            localWaiter = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("is not free, waiting for execution", localWaiter);

            assertEquals(3, page.getQueue().getAll().size(), "the Queue tab shows local and remote requests");
            assertEquals(3, page.getSummary().getQueueItems(), "the Overview counts local and remote requests");
            assertNotNull(
                    j.createWebClient().goTo("lockable-resources/").querySelector(".lr-queue-details"),
                    "the details box links the waiting build");
            ResponseCapture queuePage = new ResponseCapture();
            page.doGetQueuePage(mock(StaplerRequest2.class), queuePage.response());
            assertEquals(3, queuePage.json().getInt("total"), "the Queue API returns the same rows");
        } finally {
            if (firstWaiterId != null) invokeRelease(firstWaiterId);
            if (secondWaiterId != null) invokeRelease(secondWaiterId);
            if (holderId != null) invokeRelease(holderId);
            if (localWaiter != null) j.waitForCompletion(localWaiter);
        }
    }

    // -----------------------------------------------------------------------
    // POST /lease/{lockId}/update
    // -----------------------------------------------------------------------

    private static String acquireHolding(RemoteApiV1Action action, String resource, String clientId) throws Exception {
        ResponseCapture acquired = invokeAcquire(
                action, "{\"lockRequest\":{\"resource\":\"" + resource + "\"},\"clientId\":\"" + clientId + "\"}");
        assertEquals("ACQUIRED", acquired.json().getString("state"));
        return acquired.json().getString("lockId");
    }

    private static LockableResourcesManager exposedServer(String... resources) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("exposed");
        for (String name : resources) {
            manager.createResourceWithLabel(name, "exposed");
        }
        return manager;
    }

    @Test
    void updateContract(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        String valid = "{\"resource\":\"r1\",\"disabledCause\":\"boom\"}";

        manager.setRemoteApiEnabled(false);
        assertJsonError(invokeUpdate("lock-1", valid), 403, "REMOTE_API_DISABLED");

        manager.setRemoteApiEnabled(true);
        assertJsonError(invokeUpdate("lock-1", "not json"), 400, "INVALID_JSON");
        assertJsonError(invokeUpdate("no-such-lock", valid), 410, "LOCK_NOT_FOUND");
    }

    @Test
    void updateDisablesTheResourceTheLockHolds(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = exposedServer("r1");
        RemoteApiV1Action action = new RemoteApiV1Action();
        String lockId = acquireHolding(action, "r1", "client-a");

        // the cause is trimmed, like the step's, and says where it came from
        assertEquals(
                204,
                invokeUpdate(lockId, "{\"resource\":\"r1\",\"disabledCause\":\"  boom  \"}")
                        .status());

        LockableResource resource = manager.fromName("r1");
        assertEquals("[remote: client-a] boom", resource.getDisabledCause());
        assertNotNull(resource.getRemoteLockedBy(), "the holder keeps the resource until it releases it");

        // clients see that the resource is disabled, but not why: the cause is free text, like the note
        ResponseCapture listed = invokeResources();
        assertTrue(
                listed.json().toString().contains("\"disabled\":true"),
                listed.json().toString());
        assertFalse(listed.json().toString().contains("boom"), listed.json().toString());

        invokeRelease(lockId);
        assertTrue(resource.isFree());
        assertTrue(resource.isDisabled());
    }

    @Test
    void updateTakesDisabledCauseAsTheStepDoes(JenkinsRule j) throws Exception {
        // For the step, "not given" leaves the resource alone, while null and blank mean "enable". The JSON
        // has to keep exactly that difference - absent is not null here - or a client could not say one of them.
        LockableResourcesManager manager = exposedServer("r1");
        String lockId = acquireHolding(new RemoteApiV1Action(), "r1", "client-a");
        LockableResource resource = manager.fromName("r1");
        String disable = "{\"resource\":\"r1\",\"disabledCause\":\"boom\"}";

        assertEquals(204, invokeUpdate(lockId, disable).status());
        assertEquals(204, invokeUpdate(lockId, "{\"resource\":\"r1\"}").status());
        assertTrue(resource.isDisabled(), "a cause that is not given changes nothing");

        String[] enable = {
            "{\"resource\":\"r1\",\"disabledCause\":null}",
            "{\"resource\":\"r1\",\"disabledCause\":\"\"}",
            "{\"resource\":\"r1\",\"disabledCause\":\"   \"}"
        };
        for (String body : enable) {
            assertEquals(204, invokeUpdate(lockId, disable).status());
            assertTrue(resource.isDisabled());
            assertEquals(204, invokeUpdate(lockId, body).status());
            assertFalse(resource.isDisabled(), body);
        }

        // a value that is not text is refused instead of being turned into some other cause
        String[] notACause = {
            "{\"resource\":\"r1\",\"disabledCause\":5}",
            "{\"resource\":\"r1\",\"disabledCause\":true}",
            "{\"resource\":\"r1\",\"disabledCause\":{\"a\":1}}",
            "{\"resource\":\"r1\",\"disabledCause\":[\"x\"]}"
        };
        for (String body : notACause) {
            assertJsonError(invokeUpdate(lockId, body), 400, "INVALID_FIELD_VALUE");
            assertFalse(resource.isDisabled(), body);
        }
    }

    @Test
    void updateNeedsWhatTheResourcesPageNeedsForTheSameChange(JenkinsRule j) throws Exception {
        // An update changes the resource beyond the lock, so besides RemoteUse the user the client authenticates as
        // needs the permission the resources page checks for the same change.
        exposedServer("r1");
        LockableResource resource = LockableResourcesManager.get().fromName("r1");
        String lockId = acquireHolding(new RemoteApiV1Action(), "r1", "client-a");
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ, LockableResourcesRootAction.REMOTE)
                .everywhere()
                .to("remote-only")
                .grant(Jenkins.READ, LockableResourcesRootAction.REMOTE, LockableResourcesRootAction.DISABLE)
                .everywhere()
                .to("disabler")
                .grant(Jenkins.READ, LockableResourcesRootAction.REMOTE, LockableResourcesRootAction.CONFIGURE)
                .everywhere()
                .to("configurer")
                .grant(Jenkins.READ, LockableResourcesRootAction.REMOTE, LockableResourcesRootAction.RESERVE)
                .everywhere()
                .to("reserver"));
        String disable = "{\"resource\":\"r1\",\"disabledCause\":\"boom\"}";
        String enable = "{\"resource\":\"r1\",\"disabledCause\":null}";
        String labels = "{\"resource\":\"r1\",\"addLabels\":\"extra\"}";
        String note = "{\"resource\":\"r1\",\"setNote\":\"checked\"}";
        String delete = "{\"resource\":\"r1\",\"deleteResource\":true}";

        as("remote-only", () -> {
            ResponseCapture refused = invokeUpdate(lockId, disable);
            assertJsonError(refused, 403, "MISSING_PERMISSION");
            String message = refused.json().getString("message");
            assertTrue(message.contains("remote-only"), message);
            assertTrue(message.contains("Lockable Resources/Disable (disabledCause)"), message);
            assertJsonError(invokeUpdate(lockId, labels), 403, "MISSING_PERMISSION");
            assertJsonError(invokeUpdate(lockId, note), 403, "MISSING_PERMISSION");
            assertJsonError(invokeUpdate(lockId, delete), 403, "MISSING_PERMISSION");
            // only the options given count: naming the resource alone changes nothing and needs nothing more
            assertEquals(204, invokeUpdate(lockId, "{\"resource\":\"r1\"}").status());
            // checked before the lock is looked at, so an unknown lock is not told apart
            assertJsonError(invokeUpdate("no-such-lock", disable), 403, "MISSING_PERMISSION");
        });
        assertFalse(resource.isDisabled());
        assertFalse(resource.getLabelsAsList().contains("extra"));
        assertNotEquals("checked", resource.getNote());

        as("disabler", () -> {
            assertEquals(204, invokeUpdate(lockId, disable).status());
            assertTrue(resource.isDisabled());
            assertEquals(204, invokeUpdate(lockId, enable).status());
            assertFalse(resource.isDisabled());
            assertJsonError(invokeUpdate(lockId, labels), 403, "MISSING_PERMISSION");
        });

        // Configure implies Disable, but not Reserve
        as("configurer", () -> {
            assertEquals(204, invokeUpdate(lockId, labels).status());
            assertEquals(204, invokeUpdate(lockId, disable).status());
            assertJsonError(invokeUpdate(lockId, note), 403, "MISSING_PERMISSION");
        });
        assertTrue(resource.getLabelsAsList().contains("extra"));
        assertTrue(resource.isDisabled());

        as("reserver", () -> {
            assertEquals(204, invokeUpdate(lockId, note).status());
            assertJsonError(invokeUpdate(lockId, enable), 403, "MISSING_PERMISSION");
        });
        assertEquals("checked", resource.getNote());
        assertTrue(resource.isDisabled());
    }

    /** A body that may throw, for {@link #as}. */
    private interface Body {
        void run() throws Exception;
    }

    /** Runs {@code body} as {@code user}, as a request with that user's API token is. */
    private static void as(String user, Body body) throws Exception {
        try (ACLContext ignored = ACL.as2(User.getById(user, true).impersonate2())) {
            body.run();
        }
    }

    @Test
    void updateAppliesTheOtherOptionsAsTheStepDoes(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = exposedServer("r1");
        String lockId = acquireHolding(new RemoteApiV1Action(), "r1", "client-a");
        LockableResource resource = manager.fromName("r1");

        assertEquals(
                204,
                invokeUpdate(lockId, "{\"resource\":\"r1\",\"addLabels\":\"a b\",\"setNote\":\"checked\"}")
                        .status());
        assertEquals(List.of("exposed", "a", "b"), resource.getLabelsAsList());
        assertEquals("checked", resource.getNote());

        assertEquals(
                204,
                invokeUpdate(lockId, "{\"resource\":\"r1\",\"removeLabels\":\"a\"}")
                        .status());
        assertEquals(List.of("exposed", "b"), resource.getLabelsAsList());

        assertEquals(
                204,
                invokeUpdate(lockId, "{\"resource\":\"r1\",\"setLabels\":\"exposed c\"}")
                        .status());
        assertEquals(List.of("exposed", "c"), resource.getLabelsAsList());

        // createResource is a no-op for a resource that exists - and one the lock holds always does
        assertEquals(
                204,
                invokeUpdate(lockId, "{\"resource\":\"r1\",\"createResource\":true,\"setNote\":\"again\"}")
                        .status());
        assertEquals("again", resource.getNote());
    }

    @Test
    void updateRefusesWhatTheStepRefuses(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = exposedServer("r1");
        String lockId = acquireHolding(new RemoteApiV1Action(), "r1", "client-a");

        // the step's rules on how options combine
        assertJsonError(
                invokeUpdate(lockId, "{\"resource\":\"r1\",\"setLabels\":\"a\",\"addLabels\":\"b\"}"),
                400,
                "INVALID_REQUEST");
        assertJsonError(
                invokeUpdate(lockId, "{\"resource\":\"r1\",\"createResource\":true,\"deleteResource\":true}"),
                400,
                "INVALID_REQUEST");
        assertJsonError(
                invokeUpdate(lockId, "{\"resource\":\"r1\",\"deleteResource\":true,\"setNote\":\"n\"}"),
                400,
                "INVALID_REQUEST");

        // and what the step fails with on this resource: it is locked, so it can not be deleted
        ResponseCapture delete = invokeUpdate(lockId, "{\"resource\":\"r1\",\"deleteResource\":true}");
        assertJsonError(delete, 409, "UPDATE_REJECTED");
        assertTrue(
                delete.json().getString("message").contains("currently locked"),
                delete.json().toString());
        assertNotNull(manager.fromName("r1"));

        // types are not guessed: a boolean is a JSON boolean, a text is a string
        assertJsonError(
                invokeUpdate(lockId, "{\"resource\":\"r1\",\"deleteResource\":\"true\"}"), 400, "INVALID_FIELD_VALUE");
        assertJsonError(invokeUpdate(lockId, "{\"resource\":\"r1\",\"setNote\":5}"), 400, "INVALID_FIELD_VALUE");
        assertEquals("", manager.fromName("r1").getNote());
    }

    @Test
    void updateRefusesAFieldItDoesNotKnow(JenkinsRule j) throws Exception {
        // Ignoring it would report success for a change that never happened - say an option of a newer
        // updateLock that this server does not have yet.
        LockableResourcesManager manager = exposedServer("r1");
        String lockId = acquireHolding(new RemoteApiV1Action(), "r1", "client-a");

        ResponseCapture response = invokeUpdate(
                lockId, "{\"resource\":\"r1\",\"disabledCause\":\"boom\",\"somethingNew\":1,\"otherNew\":2}");

        assertJsonError(response, 400, "UNSUPPORTED_FIELD");
        assertTrue(
                response.json().getString("message").contains("somethingNew, otherNew"),
                response.json().toString());
        assertFalse(manager.fromName("r1").isDisabled(), "nothing may change when a field is refused");
    }

    @Test
    void updateNeedsTheNameOfTheResource(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = exposedServer("r1");
        String lockId = acquireHolding(new RemoteApiV1Action(), "r1", "client-a");

        String[] noResource = {
            "{\"disabledCause\":\"boom\"}",
            "{\"resource\":null,\"disabledCause\":\"boom\"}",
            "{\"resource\":\"  \",\"disabledCause\":\"boom\"}"
        };
        for (String body : noResource) {
            assertJsonError(invokeUpdate(lockId, body), 400, "MISSING_RESOURCE");
        }
        assertFalse(manager.fromName("r1").isDisabled());
    }

    @Test
    void updateOnlyReachesWhatTheLockHolds(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = exposedServer("r1", "r2");
        String lockId = acquireHolding(new RemoteApiV1Action(), "r1", "client-a");

        assertJsonError(
                invokeUpdate(lockId, "{\"resource\":\"r2\",\"disabledCause\":\"boom\"}"), 404, "RESOURCE_NOT_HELD");
        assertFalse(manager.fromName("r2").isDisabled(), "r2 is exposed, but this lock does not hold it");

        // a remote request never creates a resource on the server
        assertJsonError(
                invokeUpdate(lockId, "{\"resource\":\"brand-new\",\"createResource\":true}"), 404, "RESOURCE_NOT_HELD");
        assertNull(manager.fromName("brand-new"));

        invokeRelease(lockId);
        assertJsonError(
                invokeUpdate(lockId, "{\"resource\":\"r1\",\"disabledCause\":\"boom\"}"), 410, "LOCK_NOT_FOUND");
        assertFalse(manager.fromName("r1").isDisabled());
    }

    private static ResponseCapture invokeAcquire(RemoteApiV1Action action, String body) throws Exception {
        StaplerRequest2 req = mockJsonRequest(body);
        ResponseCapture response = new ResponseCapture();
        new RemoteApiV1Action.AcquireRouter().doIndex(req, response.response());
        return response;
    }

    private static ResponseCapture invokeResources() throws Exception {
        ResponseCapture response = new ResponseCapture();
        new RemoteApiV1Action.ResourcesResource().doIndex(mock(StaplerRequest2.class), response.response());
        return response;
    }

    private static ResponseCapture invokeAcquireStatus(String lockId) throws Exception {
        ResponseCapture response = new ResponseCapture();
        new RemoteApiV1Action.AcquireStatusResource(lockId).doIndex(mock(StaplerRequest2.class), response.response());
        return response;
    }

    private static ResponseCapture invokeHeartbeat(String lockId) throws Exception {
        ResponseCapture response = new ResponseCapture();
        new RemoteApiV1Action.LeaseResource(lockId).doHeartbeat(mock(StaplerRequest2.class), response.response());
        return response;
    }

    private static ResponseCapture invokeRelease(String lockId) throws Exception {
        ResponseCapture response = new ResponseCapture();
        new RemoteApiV1Action.LeaseResource(lockId).doRelease(mock(StaplerRequest2.class), response.response());
        return response;
    }

    private static ResponseCapture invokeUpdate(String lockId, String body) throws Exception {
        ResponseCapture response = new ResponseCapture();
        new RemoteApiV1Action.LeaseResource(lockId).doUpdate(mockJsonRequest(body), response.response());
        return response;
    }

    private static StaplerRequest2 mockJsonRequest(String body) throws Exception {
        StaplerRequest2 request = mock(StaplerRequest2.class);
        when(request.getReader()).thenReturn(new BufferedReader(new StringReader(body)));
        return request;
    }

    private static void assertJsonError(ResponseCapture response, int expectedStatus, String expectedCode) {
        assertEquals(expectedStatus, response.status());
        assertEquals(expectedCode, response.json().getString("errorCode"));
    }

    private static String jsonBody(String key, String value) {
        return "{\"lockRequest\":{\"" + key + "\":\"" + value + "\"}}";
    }

    private static final class ResponseCapture {
        private final AtomicInteger status = new AtomicInteger();
        private final StringWriter body = new StringWriter();
        private final StaplerResponse2 response = mock(StaplerResponse2.class);

        private ResponseCapture() throws Exception {
            doAnswer(invocation -> {
                        status.set(invocation.getArgument(0));
                        return null;
                    })
                    .when(response)
                    .setStatus(anyInt());
            when(response.getWriter()).thenReturn(new PrintWriter(body));
        }

        private StaplerResponse2 response() {
            return response;
        }

        private int status() {
            return status.get();
        }

        private JSONObject json() {
            return JSONObject.fromObject(body.toString());
        }
    }
}
