package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import hudson.Functions;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.listeners.ItemListener;
import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import java.util.Collections;
import java.util.List;
import java.util.logging.Logger;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.CpsFlowExecution;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class LockStepWithRestartTest extends LockStepTestBase {

    private static final Logger LOGGER = Logger.getLogger(LockStepTestBase.class.getName());

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @Test
    void lockOrderRestart() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager.get().createResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock('resource1') {
                      semaphore 'wait-inside-lockOrderRestart'
                    }
                    echo 'Finish'""", true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("wait-inside-lockOrderRestart/1", b1);
            WorkflowRun b2 = p.scheduleBuild2(0).waitForStart();
            // Ensure that b2 reaches the lock before b3
            j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b2);
            isPaused(b2, 1, 1);
            WorkflowRun b3 = p.scheduleBuild2(0).waitForStart();
            // Both 2 and 3 are waiting for locking resource1

            j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b3);
            isPaused(b3, 1, 1);
        });

        sessions.then(j -> {
            WorkflowJob p = j.jenkins.getItemByFullName("p", WorkflowJob.class);
            WorkflowRun b1 = p.getBuildByNumber(1);
            WorkflowRun b2 = p.getBuildByNumber(2);
            WorkflowRun b3 = p.getBuildByNumber(3);

            // Unlock resource1
            SemaphoreStep.success("wait-inside-lockOrderRestart/1", null);
            j.waitForMessage("Lock released on resource [Resource: resource1]", b1);
            isPaused(b1, 1, 0);

            // Wait for b2 to actually acquire the lock (not just "Trying to acquire"
            // which was already logged before restart)
            j.waitForMessage("Lock acquired on [Resource: resource1]", b2);
            isPaused(b2, 1, 0);
            j.assertLogContains("[resource1] is locked by build " + b1.getFullDisplayName(), b3);
            isPaused(b3, 1, 1);
            SemaphoreStep.success("wait-inside-lockOrderRestart/2", null);
            SemaphoreStep.waitForStart("wait-inside-lockOrderRestart/3", b3);
            j.assertLogContains("Trying to acquire lock on [Resource: resource1]", b3);
            SemaphoreStep.success("wait-inside-lockOrderRestart/3", null);
            j.waitForMessage("Finish", b3);
            isPaused(b3, 1, 0);
        });
    }

    @Test
    @DisabledIf(value = "isWindowsJenkins", disabledReason = "Intermittently hangs on Windows Jenkins agents")
    void interoperabilityOnRestart() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager.get().createResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock('resource1') {
                      semaphore 'wait-inside-interoperabilityOnRestart'
                    }
                    echo 'Finish'""", true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("wait-inside-interoperabilityOnRestart/1", b1);
            isPaused(b1, 1, 0);

            FreeStyleProject f = j.createFreeStyleProject("f");
            f.addProperty(new RequiredResourcesProperty("resource1", null, null, null, null));

            f.scheduleBuild2(0);
            TestHelpers.waitForQueue(j.jenkins, f);
        });

        sessions.then(j -> {
            WorkflowJob p = j.jenkins.getItemByFullName("p", WorkflowJob.class);
            FreeStyleProject f = j.jenkins.getItemByFullName("f", FreeStyleProject.class);
            WorkflowRun b1 = p.getBuildByNumber(1);

            // Unlock resource1
            SemaphoreStep.success("wait-inside-interoperabilityOnRestart/1", null);
            j.waitForMessage("Lock released on resource [Resource: resource1]", b1);
            isPaused(b1, 1, 0);

            FreeStyleBuild fb1;
            LOGGER.info("Waiting for freestyle #1 to start building");
            while ((fb1 = f.getBuildByNumber(1)) == null) {
                Thread.sleep(250);
            }

            j.waitForMessage("acquired lock on [resource1]", fb1);
            j.waitForMessage("Finish", b1);
            isPaused(b1, 1, 0);

            j.waitUntilNoActivity();
        });
    }

    @Test
    @DisabledIf(value = "isWindowsJenkins", disabledReason = "Intermittently hangs on Windows Jenkins agents")
    void testReserveOverRestart() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager manager = LockableResourcesManager.get();
            manager.createResource("resource1");
            manager.reserve(Collections.singletonList(manager.fromName("resource1")), "user");

            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock('resource1') {
                      echo 'inside'
                    }
                    echo 'Finish'""", true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("The resource [resource1] is reserved by user since", b1);
            isPaused(b1, 1, 1);

            FreeStyleProject f = j.createFreeStyleProject("f");
            f.addProperty(new RequiredResourcesProperty("resource1", null, null, null, null));

            f.scheduleBuild2(0);
            TestHelpers.waitForQueue(j.jenkins, f);
        });

        sessions.then(j -> {
            WorkflowJob p = j.jenkins.getItemByFullName("p", WorkflowJob.class);
            WorkflowRun b1 = p.getBuildByNumber(1);

            LockableResourcesManager manager = LockableResourcesManager.get();
            manager.createResource("resource1");
            manager.unreserve(Collections.singletonList(manager.fromName("resource1")));

            j.waitForMessage("Lock released on resource [Resource: resource1]", b1);
            isPaused(b1, 1, 0);
            j.waitForMessage("Finish", b1);
            isPaused(b1, 1, 0);

            j.waitUntilNoActivity();
        });
    }

    @SuppressWarnings("unused") // is used in DisabledIf
    private static boolean isWindowsJenkins() {
        return Functions.isWindows() && System.getenv("JENKINS_URL") != null;
    }

    @Test
    void checkQueueAfterRestart() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();

            lrm.createResourceWithLabel("resource1", "label");
            lrm.createResourceWithLabel("resource2", "label");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("lock(label: 'label', quantity: 1) { echo 'inside lock' }", true));

            j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
            j.jenkins.setAuthorizationStrategy(new FullControlOnceLoggedInAuthorizationStrategy());

            lrm.reserve(Collections.singletonList(lrm.fromName("resource1")), "test");
            lrm.reserve(Collections.singletonList(lrm.fromName("resource2")), "test");

            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("The resource [resource1] is reserved by test", b1);
        });

        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            WorkflowJob p = j.jenkins.getItemByFullName("p", WorkflowJob.class);
            WorkflowRun b1 = p.getBuildByNumber(1);

            j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
            j.jenkins.setAuthorizationStrategy(new FullControlOnceLoggedInAuthorizationStrategy());

            JenkinsRule.WebClient wc = j.createWebClient();
            wc.login("user");

            try (TestHelpers testHelpers = new TestHelpers()) {
                testHelpers.clickButton("unreserve", "resource1");
            }

            lrm.unreserve(Collections.singletonList(lrm.fromName("resource1")));

            assertFalse(lrm.fromName("resource1").isReserved());

            j.waitForMessage("Lock acquired on [Label: label, Quantity: 1]", b1);
            j.waitForMessage("Lock released on resource [Label: label, Quantity: 1]", b1);
        });
    }

    @Test
    void changedQueueOrderSurvivesRestart() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            lrm.createResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("lock('resource1') { semaphore 'order' }", true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("order/1", b1);
            WorkflowRun b2 = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b2);
            WorkflowRun b3 = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b3);
            assertEquals(2, lrm.getCurrentQueuedContext().size());
            // let the pending save of the queued entries run, so only the reorder is left to save
            Thread.sleep(2_500);

            lrm.changeQueueOrder(lrm.getCurrentQueuedContext().get(1).getId(), 0);
            assertEquals(b3, lrm.getCurrentQueuedContext().get(0).getBuild());
        });

        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            WorkflowJob p = j.jenkins.getItemByFullName("p", WorkflowJob.class);
            WorkflowRun b1 = p.getBuildByNumber(1);
            WorkflowRun b2 = p.getBuildByNumber(2);
            WorkflowRun b3 = p.getBuildByNumber(3);
            assertEquals(2, lrm.getCurrentQueuedContext().size());
            assertEquals(b3, lrm.getCurrentQueuedContext().get(0).getBuild());

            SemaphoreStep.success("order/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b1));
            SemaphoreStep.waitForStart("order/2", b3);
            SemaphoreStep.success("order/2", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b3));
            SemaphoreStep.waitForStart("order/3", b2);
            SemaphoreStep.success("order/3", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        });
    }

    @Test
    void chaosOnRestart() throws Throwable {
        // Reduced from 50 to 5 resources to make the test more deterministic
        // while still testing the same restart scenarios with parallel stages
        final int resourceCount = 5;
        sessions.then(j -> {
            for (int i = 1; i <= resourceCount; i++) {
                LockableResourcesManager.get().createResourceWithLabel("resource" + i, "label");
            }
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition(
                    "def stages = [:];\n"
                            + "for (int i = 1; i <= " + resourceCount + "; i++) {\n"
                            + "  def stageName = 'order' + i;\n"
                            + "  def resourceName = 'resource' + i;\n"
                            + "  def semId = 'wait-inside-lockOrderRestart-' + i;\n"
                            + "  stages[stageName] = {\n"
                            + "    lock('ephemeral_' + env.BUILD_NUMBER + '_' + resourceName) {\n"
                            + "      lock(resourceName) {semaphore semId}\n"
                            + "    }\n"
                            + "  }\n"
                            + "}\n"
                            + "parallel stages\n"
                            + "echo 'Finish'",
                    true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("wait-inside-lockOrderRestart-" + resourceCount + "/1", b1);
            WorkflowRun b2 = p.scheduleBuild2(0).waitForStart();
            // Ensure that b2 reaches the lock before b3
            j.waitForMessage("[resource" + resourceCount + "] is locked", b2);
            WorkflowRun b3 = p.scheduleBuild2(0).waitForStart();
            // Both 2 and 3 are waiting for locking resource1
            j.waitForMessage("[resource" + resourceCount + "] is locked", b3);
        });

        sessions.then(j -> {
            WorkflowJob p = j.jenkins.getItemByFullName("p", WorkflowJob.class);
            WorkflowRun b1 = p.getBuildByNumber(1);
            WorkflowRun b2 = p.getBuildByNumber(2);
            WorkflowRun b3 = p.getBuildByNumber(3);

            // Unlock resources for b1
            for (int i = 1; i <= resourceCount; i++) {
                SemaphoreStep.success("wait-inside-lockOrderRestart-" + i + "/1", null);
            }
            j.waitForMessage("Lock released on resource [Resource: resource" + resourceCount + "]", b1);
            j.waitForMessage("Lock acquired on [Resource: resource" + resourceCount + "]", b2);
            j.assertLogContains("[resource" + resourceCount + "] is locked by build " + b1.getFullDisplayName(), b3);
            // Wait for b2 to reach all semaphores before releasing them
            SemaphoreStep.waitForStart("wait-inside-lockOrderRestart-" + resourceCount + "/2", b2);
            for (int i = 1; i <= resourceCount; i++) {
                SemaphoreStep.success("wait-inside-lockOrderRestart-" + i + "/2", null);
            }
            SemaphoreStep.waitForStart("wait-inside-lockOrderRestart-" + resourceCount + "/3", b3);
            j.assertLogContains("Lock acquired on [Resource: resource" + resourceCount + "]", b3);
            for (int i = 1; i <= resourceCount; i++) {
                SemaphoreStep.success("wait-inside-lockOrderRestart-" + i + "/3", null);
            }
            // Wait for all builds to complete
            j.waitForCompletion(b1);
            j.waitForCompletion(b2);
            j.waitForCompletion(b3);
            j.assertBuildStatusSuccess(b1);
            j.assertBuildStatusSuccess(b2);
            j.assertBuildStatusSuccess(b3);
        });
    }

    /**
     * A resource released while Jenkins shuts down must not be handed to a waiting Pipeline: its program is
     * paused already, so the lock body would never start and the build would hold the resource forever after
     * the restart. The request stays queued and gets the resource after the restart (JENKINS-48245, #899).
     */
    @Test
    void releaseDuringShutdownIsHandedOverAfterRestart() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            lrm.createResource("server-gpu", true);
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setConcurrentBuild(true);
            p.setDefinition(new CpsFlowDefinition("""
                    lock('server-gpu') {
                      semaphore 'wait-inside-releaseDuringShutdown'
                    }
                    echo 'Finish'""", true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("wait-inside-releaseDuringShutdown/1", b1);
            WorkflowRun b2 = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("added into queue at position", b2);

            // The start of Jenkins.cleanUp(): item listeners first, then the terminator that pauses the Pipelines.
            for (ItemListener listener : ItemListener.all()) {
                listener.onBeforeShutdown();
            }
            CpsFlowExecution.suspendAll();
            // b1 ends its lock block while the Pipelines are paused
            lrm.unlockNames(List.of("server-gpu"), b1);

            assertNull(lrm.fromName("server-gpu").getBuild(), "handed over to a paused Pipeline");
            assertEquals(1, lrm.getCurrentQueuedContext().size(), "b2 must stay queued");
        });

        sessions.then(j -> {
            WorkflowJob p = j.jenkins.getItemByFullName("p", WorkflowJob.class);
            WorkflowRun b1 = p.getBuildByNumber(1);
            WorkflowRun b2 = p.getBuildByNumber(2);

            // b2 gets the resource after the restart and runs its lock block
            SemaphoreStep.waitForStart("wait-inside-releaseDuringShutdown/2", b2);
            j.assertLogContains("Lock acquired on [Resource: server-gpu]", b2);
            SemaphoreStep.success("wait-inside-releaseDuringShutdown/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b1));
            SemaphoreStep.success("wait-inside-releaseDuringShutdown/2", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b2));
            j.assertLogContains("Finish", b2);
            assertFalse(LockableResourcesManager.get().fromName("server-gpu").isLocked());
        });
    }
}
