/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class LockModeRestartTest extends LockStepTestBase {

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @Test
    void sharedLocksSurviveControllerRestartAndReleaseProperly() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            lrm.createResourceWithLabel("restart-shared", "restart-lbl");

            WorkflowJob r1 = j.jenkins.createProject(WorkflowJob.class, "r1");
            r1.setDefinition(new CpsFlowDefinition("""
                    lock(resource: 'restart-shared', lockMode: 'SHARED') {
                      semaphore 'restart-sh-1'
                    }
                    echo 'r1 done'""", true));

            WorkflowJob r2 = j.jenkins.createProject(WorkflowJob.class, "r2");
            r2.setDefinition(new CpsFlowDefinition("""
                    lock(resource: 'restart-shared', lockMode: 'SHARED') {
                      semaphore 'restart-sh-2'
                    }
                    echo 'r2 done'""", true));

            WorkflowJob w1 = j.jenkins.createProject(WorkflowJob.class, "w1");
            w1.setDefinition(new CpsFlowDefinition("""
                    lock(resource: 'restart-shared', lockMode: 'EXCLUSIVE') {
                      echo 'w1 acquired'
                      semaphore 'restart-ex-1'
                    }
                    echo 'w1 done'""", true));

            WorkflowRun b1 = r1.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("restart-sh-1/1", b1);

            WorkflowRun b2 = r2.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("restart-sh-2/1", b2);

            WorkflowRun wb = w1.scheduleBuild2(0).waitForStart();
            j.waitForMessage("is not free, waiting for execution", wb);
            isPaused(wb, 1, 1);

            LockableResource res = lrm.fromName("restart-shared");
            assertNotNull(res);
            assertTrue(res.isSharedLocked());
            assertEquals(2, res.getSharedHolderCount());
        });

        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            LockableResource res = lrm.fromName("restart-shared");
            assertNotNull(res);
            assertTrue(res.isLocked());
            assertTrue(res.isSharedLocked());
            assertFalse(res.isExclusiveLocked());
            assertEquals(LockMode.SHARED, res.getLockMode());
            assertEquals(2, res.getSharedHolderCount());

            WorkflowJob r1 = j.jenkins.getItemByFullName("r1", WorkflowJob.class);
            WorkflowJob r2 = j.jenkins.getItemByFullName("r2", WorkflowJob.class);
            WorkflowJob w1 = j.jenkins.getItemByFullName("w1", WorkflowJob.class);
            WorkflowRun b1 = r1.getBuildByNumber(1);
            WorkflowRun b2 = r2.getBuildByNumber(1);
            WorkflowRun wb = w1.getBuildByNumber(1);

            // Release first shared holder -> resource stays SHARED-locked by b2, w1 still waits
            SemaphoreStep.success("restart-sh-1/1", null);
            j.waitForMessage("r1 done", b1);
            j.waitForCompletion(b1);
            j.assertBuildStatusSuccess(b1);

            assertTrue(res.isSharedLocked());
            assertEquals(1, res.getSharedHolderCount());
            isPaused(wb, 1, 1);

            // Release second shared holder -> w1 acquires EXCLUSIVE immediately
            SemaphoreStep.success("restart-sh-2/1", null);
            j.waitForMessage("r2 done", b2);
            j.waitForCompletion(b2);
            j.assertBuildStatusSuccess(b2);

            SemaphoreStep.waitForStart("restart-ex-1/1", wb);
            LockableResource afterEx = lrm.fromName("restart-shared");
            assertNotNull(afterEx);
            assertTrue(afterEx.isExclusiveLocked());
            assertEquals(LockMode.EXCLUSIVE, afterEx.getLockMode());

            SemaphoreStep.success("restart-ex-1/1", null);
            j.waitForMessage("w1 done", wb);
            j.waitForCompletion(wb);
            j.assertBuildStatusSuccess(wb);
            assertTrue(afterEx.isFree());
        });
    }
}
