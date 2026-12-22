package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Result;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.jenkins.plugins.lockableresources.queue.LockableResourcesStruct;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class AbortPreviousLockTest {

    @Test
    void basicAbortAndHandoff(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResource("r");

        WorkflowJob jobA = j.createProject(WorkflowJob.class, "job-a");
        jobA.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'r', abortPrevious: true) {
                    try {
                        semaphore 'a-holding'
                        echo 'A_WAIT_FINISHED'
                    } finally {
                        echo 'CLEANUP_EXECUTED'
                    }
                }
                """, true));

        WorkflowJob jobB = j.createProject(WorkflowJob.class, "job-b");
        jobB.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'r', abortPrevious: true) {
                    echo 'B_ACQUIRED_LOCK'
                }
                """, true));

        WorkflowRun runA = jobA.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("a-holding/1", runA);

        WorkflowRun runB = jobB.scheduleBuild2(0).waitForStart();

        j.waitForCompletion(runA);
        j.waitForCompletion(runB);

        j.assertBuildStatus(Result.ABORTED, runA);
        j.assertLogContains("CLEANUP_EXECUTED", runA);
        j.assertLogNotContains("A_WAIT_FINISHED", runA);
        j.assertLogContains("abortPrevious: true", runA);

        j.assertBuildStatusSuccess(runB);
        j.assertLogContains("B_ACQUIRED_LOCK", runB);
        j.assertLogContains("Requesting abort of", runB);
    }

    @Test
    void labelBasedMatching(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("env-resource-1", "env-a");

        WorkflowJob jobA = j.createProject(WorkflowJob.class, "label-job-a");
        jobA.setDefinition(new CpsFlowDefinition("""
                lock(label: 'env-a', abortPrevious: true) {
                    try {
                        semaphore 'label-a-holding'
                        echo 'LABEL_A_WAIT_FINISHED'
                    } finally {
                        echo 'LABEL_CLEANUP_EXECUTED'
                    }
                }
                """, true));

        WorkflowJob jobB = j.createProject(WorkflowJob.class, "label-job-b");
        jobB.setDefinition(new CpsFlowDefinition("""
                lock(label: 'env-a', abortPrevious: true) {
                    echo 'LABEL_B_ACQUIRED_LOCK'
                }
                """, true));

        WorkflowRun runA = jobA.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("label-a-holding/1", runA);

        WorkflowRun runB = jobB.scheduleBuild2(0).waitForStart();

        j.waitForCompletion(runA);
        j.waitForCompletion(runB);

        j.assertBuildStatus(Result.ABORTED, runA);
        j.assertLogContains("LABEL_CLEANUP_EXECUTED", runA);
        j.assertLogNotContains("LABEL_A_WAIT_FINISHED", runA);

        j.assertBuildStatusSuccess(runB);
        j.assertLogContains("LABEL_B_ACQUIRED_LOCK", runB);
    }

    @Test
    void defaultBehaviorUnchanged(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResource("default-r");

        WorkflowJob jobA = j.createProject(WorkflowJob.class, "default-job-a");
        jobA.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'default-r') {
                    semaphore 'default-a-holding'
                    echo 'DEFAULT_A_COMPLETED'
                }
                """, true));

        WorkflowJob jobB = j.createProject(WorkflowJob.class, "default-job-b");
        jobB.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'default-r') {
                    echo 'DEFAULT_B_ACQUIRED'
                }
                """, true));

        WorkflowRun runA = jobA.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("default-a-holding/1", runA);

        WorkflowRun runB = jobB.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", runB);

        SemaphoreStep.success("default-a-holding/1", null);

        j.waitForCompletion(runA);
        j.waitForCompletion(runB);

        j.assertBuildStatusSuccess(runA);
        j.assertLogContains("DEFAULT_A_COMPLETED", runA);

        j.assertBuildStatusSuccess(runB);
        j.assertLogContains("DEFAULT_B_ACQUIRED", runB);
    }

    @Test
    void resourceIsolation(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResource("key-1");
        lrm.createResource("key-2");

        WorkflowJob jobA = j.createProject(WorkflowJob.class, "iso-job-a");
        jobA.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'key-1', abortPrevious: true) {
                    semaphore 'iso-a-holding'
                    echo 'ISO_A_COMPLETED'
                }
                """, true));

        WorkflowJob jobB = j.createProject(WorkflowJob.class, "iso-job-b");
        jobB.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'key-2', abortPrevious: true) {
                    echo 'ISO_B_ACQUIRED'
                }
                """, true));

        WorkflowRun runA = jobA.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("iso-a-holding/1", runA);

        WorkflowRun runB = jobB.scheduleBuild2(0).waitForStart();
        j.waitForCompletion(runB);

        j.assertBuildStatusSuccess(runB);
        j.assertLogContains("ISO_B_ACQUIRED", runB);
        assertTrue(runA.isBuilding(), "Build A holding key-1 should still be running");

        SemaphoreStep.success("iso-a-holding/1", null);
        j.waitForCompletion(runA);
        j.assertBuildStatusSuccess(runA);
        j.assertLogContains("ISO_A_COMPLETED", runA);
    }

    @Test
    void manualReservationSafety(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResource("reserved-r");
        LockableResource resource = lrm.fromName("reserved-r");
        assertNotNull(resource);
        lrm.reserve(Collections.singletonList(resource), "alice");
        assertTrue(resource.isReserved());

        LockableResourcesStruct req = new LockableResourcesStruct(Collections.singletonList("reserved-r"), null, 0);
        assertEquals(List.of(), lrm.collectHoldingBuilds(Collections.singletonList(req), null));

        WorkflowJob job = j.createProject(WorkflowJob.class, "reserved-job");
        job.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'reserved-r', abortPrevious: true) {
                    echo 'RESERVED_ACQUIRED'
                }
                """, true));

        WorkflowRun run = job.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", run);
        assertTrue(resource.isReserved(), "Manual reservation must not be cleared");
        assertTrue(run.isBuilding(), "Build should wait safely without failing");

        lrm.unreserve(Collections.singletonList(resource));
        j.waitForCompletion(run);

        j.assertBuildStatusSuccess(run);
        j.assertLogContains("RESERVED_ACQUIRED", run);
        // Keep test bounded in CI if something ever hangs
        assertTrue(run.getDuration() >= 0 && TimeUnit.MILLISECONDS.toMinutes(run.getDuration()) < 5);
    }
}
