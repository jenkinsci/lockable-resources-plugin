package org.jenkins.plugins.lockableresources;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.CpsFlowExecution;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class LockStepStatusTest {

    private static final String WAITING = "Waiting for lock on [Resource: resource1]";
    private static final String HOLDING = "Holding lock on [Resource: resource1]";

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @Test
    @Issue("https://github.com/jenkinsci/lockable-resources-plugin/issues/847")
    void statusSaysWhetherTheLockIsWaitingOrHeld() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager.get().createResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("lock('resource1') { semaphore 'inside' }", true));

            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("inside/1", b1);
            assertThat(threadDump(b1), containsString(HOLDING));

            WorkflowRun b2 = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("is not free, waiting for execution ...", b2);
            String waiting = threadDump(b2);
            assertThat(waiting, containsString(WAITING));
            assertThat(waiting, not(containsString(HOLDING)));

            SemaphoreStep.success("inside/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b1));
            SemaphoreStep.waitForStart("inside/2", b2);
            assertThat(threadDump(b2), containsString(HOLDING));

            SemaphoreStep.success("inside/2", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        });
    }

    @Test
    @Issue("https://github.com/jenkinsci/lockable-resources-plugin/issues/847")
    void statusStillSaysWaitingAfterRestart() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager.get().createResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("lock('resource1') { semaphore 'inside' }", true));

            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("inside/1", b1);
            WorkflowRun b2 = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("is not free, waiting for execution ...", b2);
        });

        sessions.then(j -> {
            WorkflowJob p = j.jenkins.getItemByFullName("p", WorkflowJob.class);
            WorkflowRun b1 = p.getBuildByNumber(1);
            WorkflowRun b2 = p.getBuildByNumber(2);
            assertThat(threadDump(b1), containsString(HOLDING));
            assertThat(threadDump(b2), containsString(WAITING));

            SemaphoreStep.success("inside/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b1));
            SemaphoreStep.waitForStart("inside/2", b2);
            assertThat(threadDump(b2), containsString(HOLDING));

            SemaphoreStep.success("inside/2", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        });
    }

    @Test
    @Issue("https://github.com/jenkinsci/lockable-resources-plugin/issues/847")
    void statusDoesNotClaimALockWhenNothingIsLocked() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager.get().setAllowEmptyOrNullValues(true);
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            // the label is empty once trimmed, so the body runs without a lock
            p.setDefinition(new CpsFlowDefinition("lock(label: '   ') { semaphore 'inside' }", true));

            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("inside/1", b);
            String dump = threadDump(b);
            assertThat(dump, not(containsString("Holding lock")));
            assertThat(dump, not(containsString("Waiting for lock")));

            SemaphoreStep.success("inside/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b));
        });
    }

    private static String threadDump(WorkflowRun build) {
        return ((CpsFlowExecution) build.getExecution()).getThreadDump().toString();
    }
}
