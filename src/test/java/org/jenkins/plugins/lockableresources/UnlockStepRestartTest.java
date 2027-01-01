package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

/** The unlock step still finds the enclosing lock block after a restart. */
class UnlockStepRestartTest {

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @Issue("638")
    @Test
    void unlockAfterRestart() throws Throwable {
        System.clearProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE);
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            lrm.createResourceWithLabel("main-app", "unlock-test");
            lrm.createResourceWithLabel("health-check", "unlock-test");
            WorkflowJob p = j.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock(resource: 'main-app', extra: [[resource: 'health-check']]) {
                      semaphore 'before'
                      unlock 'health-check'
                      semaphore 'after'
                    }
                    """, true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("before/1", b);
        });
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            WorkflowRun b = j.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
            assertTrue(lrm.fromName("health-check").isLocked());
            SemaphoreStep.success("before/1", null);
            SemaphoreStep.waitForStart("after/1", b);
            j.assertLogContains("Lock released early at", b);
            assertFalse(lrm.fromName("health-check").isLocked());
            assertEquals(b, lrm.fromName("main-app").getBuild());
            SemaphoreStep.success("after/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b));
            assertFalse(lrm.fromName("main-app").isLocked());
        });
    }
}
