/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Result;
import hudson.model.queue.QueueTaskFuture;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.scriptsecurity.scripts.ScriptApproval;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Tests the pattern of {@code src/doc/examples/check-a-resource-before-use.md}: lock one of the candidates, check
 * it, and when the check fails disable it and lock the next one.
 */
@WithJenkins
class CheckResourceBeforeUseTest {

    /** A build that takes longer is stuck, so fail instead of waiting for it. */
    private static final int BUILD_TIMEOUT_SECONDS = 120;

    @BeforeEach
    void setUp() {
        // to speed up the test
        System.setProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE, "true");
    }

    private static void createDevices() {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("dev1", "device");
        lrm.createResourceWithLabel("dev2", "device");
        lrm.createResourceWithLabel("dev3", "device");
        lrm.createResourceWithLabel("other", "misc");
    }

    private static LockableResource resource(String name) {
        return LockableResourcesManager.get().fromName(name);
    }

    /**
     * The Pipeline of the example. Only the health check differs: instead of a ping it fails for the given
     * devices.
     */
    private static String pipeline(String... failingDevices) {
        String failing = Arrays.stream(failingDevices).map(d -> "'" + d + "'").collect(Collectors.joining(", "));
        return """
                def isHealthy(String device) {
                    echo "Checking ${device}"
                    return ![%s].contains(device)
                }

                def tried = []
                def done = false
                while (!done) {
                    def names = findLockableResources(label: 'device')
                        .findAll { r -> !r.disabled && !tried.contains(r.name) }
                        .collect { r -> r.name }
                    if (names.isEmpty()) {
                        error("No usable resource with label 'device' is left. Failed the health check in this build: ${tried}")
                    }

                    lock(candidates: names, quantity: 1, variable: 'DEVICE') {
                        def device = env.DEVICE
                        tried.add(device)
                        if (isHealthy(device)) {
                            echo "Using ${device}"
                            done = true
                        } else {
                            updateLock(resource: device, disabledCause: "Health check failed in ${env.BUILD_URL}")
                        }
                    }
                }
                """.formatted(failing);
    }

    /** Runs the Pipeline in the sandbox. Fails with a timeout instead of hanging when the build does not end. */
    private static WorkflowRun run(JenkinsRule j, String script) throws Exception {
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(script, true));
        QueueTaskFuture<WorkflowRun> future = p.scheduleBuild2(0);
        WorkflowRun b = future.waitForStart();
        try {
            return future.get(BUILD_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } finally {
            if (b.isBuilding()) {
                b.doStop();
            }
        }
    }

    private static void assertNothingLockedOrQueued() {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        assertTrue(lrm.getCurrentQueuedContext().isEmpty(), "queued: " + lrm.getCurrentQueuedContext());
        for (LockableResource r : lrm.getResources()) {
            assertFalse(r.isLocked(), r.getName() + " is still locked");
            assertFalse(r.isQueued(), r.getName() + " is still queued");
        }
    }

    private static void assertNoPendingScriptApprovals() {
        assertTrue(
                ScriptApproval.get().getPendingSignatures().isEmpty(),
                Arrays.toString(ScriptApproval.get().getPendingSignatures().toArray()));
    }

    @Test
    @Issue("690")
    void failedCheckDisablesResourceAndNextOneIsUsed(JenkinsRule j) throws Exception {
        createDevices();

        WorkflowRun b = run(j, pipeline("dev1"));

        j.assertBuildStatusSuccess(b);
        j.assertLogContains("Checking dev1", b);
        j.assertLogContains("Checking dev2", b);
        j.assertLogContains("Using dev2", b);
        j.assertLogNotContains("Using dev1", b);
        j.assertLogNotContains("Checking dev3", b);

        String cause = "Health check failed in " + j.getURL() + b.getUrl();
        assertEquals(cause, resource("dev1").getDisabledCause());
        j.assertLogContains("Resource [dev1] disabled: " + cause, b);
        assertFalse(resource("dev2").isDisabled());
        assertFalse(resource("dev3").isDisabled());
        assertNothingLockedOrQueued();
        assertNoPendingScriptApprovals();
    }

    @Test
    @Issue("690")
    void buildFailsWhenEveryResourceFailsTheCheck(JenkinsRule j) throws Exception {
        createDevices();

        WorkflowRun b = run(j, pipeline("dev1", "dev2", "dev3"));

        j.assertBuildStatus(Result.FAILURE, b);
        j.assertLogContains(
                "No usable resource with label 'device' is left."
                        + " Failed the health check in this build: [dev1, dev2, dev3]",
                b);
        j.assertLogNotContains("Using dev", b);
        for (String name : List.of("dev1", "dev2", "dev3")) {
            assertEquals(
                    "Health check failed in " + j.getURL() + b.getUrl(),
                    resource(name).getDisabledCause(),
                    name);
        }
        // a resource with another label is not touched
        assertFalse(resource("other").isDisabled());
        assertNothingLockedOrQueued();
        assertNoPendingScriptApprovals();
    }

    @Test
    @Issue("690")
    void resourceDisabledBeforeTheBuildIsNeverTried(JenkinsRule j) throws Exception {
        createDevices();
        resource("dev1").setDisabledCause("broken");

        WorkflowRun b = run(j, pipeline());

        j.assertBuildStatusSuccess(b);
        j.assertLogNotContains("Checking dev1", b);
        j.assertLogContains("Checking dev2", b);
        j.assertLogContains("Using dev2", b);
        assertEquals("broken", resource("dev1").getDisabledCause());
        assertNull(resource("dev2").getDisabledCause());
        assertNothingLockedOrQueued();
    }

    @Test
    @Issue("690")
    void buildFailsAtOnceWhenEveryResourceIsAlreadyDisabled(JenkinsRule j) throws Exception {
        createDevices();
        for (String name : List.of("dev1", "dev2", "dev3")) {
            resource(name).setDisabledCause("broken");
        }

        WorkflowRun b = run(j, pipeline());

        j.assertBuildStatus(Result.FAILURE, b);
        j.assertLogContains(
                "No usable resource with label 'device' is left. Failed the health check in this build: []", b);
        j.assertLogNotContains("Checking dev", b);
        assertNothingLockedOrQueued();
    }
}
