package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class KeepEphemeralResourcesRestartTest {

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @Test
    @Issue("381")
    void keptResourceSurvivesRestart() throws Throwable {
        // other test classes in the same JVM turn saving off
        System.clearProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE);
        sessions.then(j -> {
            LockableResourcesManager.get().setKeepEphemeralResources(true);
            LockableResourcesManager.get().save();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("lock('kept') { echo 'inside' }", true));
            j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            assertNotNull(LockableResourcesManager.get().fromName("kept"));
        });

        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            assertTrue(lrm.isKeepEphemeralResources());
            LockableResource kept = lrm.fromName("kept");
            assertNotNull(kept);
            assertFalse(kept.isEphemeral());
            assertTrue(kept.isFree());
        });
    }

    @Test
    @Issue("381")
    void resourceKeptByTheLockStepSurvivesRestart() throws Throwable {
        System.clearProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE);
        sessions.then(j -> {
            assertFalse(LockableResourcesManager.get().isKeepEphemeralResources());
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(
                    new CpsFlowDefinition("lock(resource: 'kept-step', keepResource: true) { echo 'inside' }", true));
            j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            assertNotNull(LockableResourcesManager.get().fromName("kept-step"));
        });

        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            assertFalse(lrm.isKeepEphemeralResources());
            LockableResource kept = lrm.fromName("kept-step");
            assertNotNull(kept);
            assertFalse(kept.isEphemeral());
            assertTrue(kept.isFree());
        });
    }

    @Test
    @Issue("381")
    void queuedLockStepKeepsItsOptionAcrossRestart() throws Throwable {
        System.clearProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE);
        sessions.then(j -> {
            WorkflowJob holder = j.jenkins.createProject(WorkflowJob.class, "holder");
            holder.setDefinition(new CpsFlowDefinition("lock('kept-queued') { semaphore 'holder' }", true));
            WorkflowJob waiter = j.jenkins.createProject(WorkflowJob.class, "waiter");
            waiter.setDefinition(new CpsFlowDefinition(
                    "lock(resource: 'kept-queued', keepResource: true) { echo 'waiter inside' }", true));

            WorkflowRun h = holder.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("holder/1", h);
            assertTrue(LockableResourcesManager.get().fromName("kept-queued").isEphemeral());
            WorkflowRun w = waiter.scheduleBuild2(0).waitForStart();
            j.waitForMessage("is not free, waiting for execution", w);
        });

        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            assertFalse(lrm.isKeepEphemeralResources());
            WorkflowRun h =
                    j.jenkins.getItemByFullName("holder", WorkflowJob.class).getBuildByNumber(1);
            WorkflowRun w =
                    j.jenkins.getItemByFullName("waiter", WorkflowJob.class).getBuildByNumber(1);

            // the waiting request still asks to keep the resource after the restart
            SemaphoreStep.success("holder/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(h));
            j.assertBuildStatusSuccess(j.waitForCompletion(w));
            j.assertLogContains("waiter inside", w);
            LockableResource kept = lrm.fromName("kept-queued");
            assertNotNull(kept);
            assertFalse(kept.isEphemeral());
            assertTrue(kept.isFree());
        });
    }
}
