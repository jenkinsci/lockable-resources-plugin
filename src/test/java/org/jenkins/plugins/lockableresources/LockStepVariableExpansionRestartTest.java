package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertNull;

import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/** A matrix cell that waits for an expanded resource name keeps that name across a restart. */
class LockStepVariableExpansionRestartTest {

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @Test
    @Issue("930")
    void matrixCellWaitsForTheExpandedResourceAcrossRestart() throws Throwable {
        // other test classes in the same JVM turn saving off
        System.clearProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE);
        sessions.then(j -> {
            LockableResourcesManager.get().createResource("printer-Linux");
            WorkflowJob holder = j.jenkins.createProject(WorkflowJob.class, "holder");
            holder.setDefinition(new CpsFlowDefinition("lock('printer-Linux') { semaphore 'hold-printer' }", true));
            WorkflowRun h = holder.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("hold-printer/1", h);

            WorkflowJob cell = j.jenkins.createProject(WorkflowJob.class, "cell");
            cell.setDefinition(new CpsFlowDefinition(
                    LockStepVariableExpansionTest.matrix(
                            "", "options { lock(resource: 'printer-${PLATFORM}', expandVariables: true) }", "'Linux'"),
                    true));
            WorkflowRun c = cell.scheduleBuild2(0).waitForStart();
            j.waitForMessage("Expanded [printer-${PLATFORM}] to [printer-Linux]", c);
            j.waitForMessage("[printer-Linux] is locked by build " + h.getFullDisplayName(), c);
        });

        sessions.then(j -> {
            WorkflowRun h =
                    j.jenkins.getItemByFullName("holder", WorkflowJob.class).getBuildByNumber(1);
            WorkflowRun c =
                    j.jenkins.getItemByFullName("cell", WorkflowJob.class).getBuildByNumber(1);

            SemaphoreStep.success("hold-printer/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(h));
            j.assertBuildStatusSuccess(j.waitForCompletion(c));
            j.assertLogContains("Lock acquired on [Resource: printer-Linux]", c);
            j.assertLogContains("platform=Linux", c);
            assertNull(LockableResourcesManager.get().fromName("printer-${PLATFORM}"));
        });
    }
}
