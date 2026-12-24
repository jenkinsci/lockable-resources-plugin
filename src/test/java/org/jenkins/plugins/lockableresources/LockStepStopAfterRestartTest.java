package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.List;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class LockStepStopAfterRestartTest {

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    /**
     * A lock step that waits since before a restart is stopped, but its build goes on. The step must leave the queue,
     * otherwise it gets the resource later and nobody releases it until the build ends.
     */
    @Test
    void stoppedLockStepLeavesTheQueueAfterRestart() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            lrm.createResource("resource1");
            lrm.reserve(List.of(lrm.fromName("resource1")), "user");

            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    try {
                      parallel(
                        waiter: { lock('resource1') { echo 'inside lock' } },
                        failing: { semaphore 'failing' },
                        failFast: true)
                    } catch (e) {
                      echo 'gave up'
                    }
                    semaphore 'after'
                    """, true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("failing/1", b);
            j.waitForMessage("is not free, waiting for execution ...", b);
            assertEquals(1, lrm.getCurrentQueuedContext().size());
        });

        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            WorkflowRun b = j.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
            assertEquals(1, lrm.getCurrentQueuedContext().size());

            // failFast stops the waiting lock step
            SemaphoreStep.failure("failing/1", new Exception("failing"));
            SemaphoreStep.waitForStart("after/1", b);
            assertEquals(0, lrm.getCurrentQueuedContext().size(), "the stopped step must leave the queue");

            lrm.unreserve(List.of(lrm.fromName("resource1")));
            assertFalse(lrm.fromName("resource1").isLocked(), "the stopped step must not get the resource");

            SemaphoreStep.success("after/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b));
            j.assertLogContains("gave up", b);
            j.assertLogNotContains("inside lock", b);
        });
    }
}
