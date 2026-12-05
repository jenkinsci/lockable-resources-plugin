package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** The "Blocking causes" list follows PRINT_BLOCKED_RESOURCE, which is 2 by default. */
@WithJenkins
class BlockingCausesTest {

    @Test
    void printsTwoBlockedResourcesAndMarksTheRest(JenkinsRule j) throws Exception {
        List<String> causes = blockingCausesWhenLabelIsHeld(j, 3);

        assertEquals(2, countStartingWith(causes, "  The resource ["), String.join("\n", causes));
        assertTrue(causes.contains("  ..."), String.join("\n", causes));
    }

    @Test
    void printsAllBlockedResourcesWithinTheLimit(JenkinsRule j) throws Exception {
        List<String> causes = blockingCausesWhenLabelIsHeld(j, 2);

        assertEquals(2, countStartingWith(causes, "  The resource ["), String.join("\n", causes));
        assertFalse(causes.contains("  ..."), String.join("\n", causes));
    }

    /**
     * Locks every resource with label1, then starts a build that waits for one of them and returns the lines of the
     * first "Blocking causes" list in its log.
     */
    private static List<String> blockingCausesWhenLabelIsHeld(JenkinsRule j, int resources) throws Exception {
        for (int i = 1; i <= resources; i++) {
            LockableResourcesManager.get().createResourceWithLabel("resource" + i, "label1");
        }
        WorkflowJob holder = j.jenkins.createProject(WorkflowJob.class, "holder");
        holder.setDefinition(
                new CpsFlowDefinition("lock(label: 'label1', quantity: " + resources + ") { semaphore 'hold' }", true));
        WorkflowRun h = holder.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("hold/1", h);

        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("lock(label: 'label1', quantity: 1) { echo 'Inside' }", true));
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution ...", b);
        List<String> causes = firstBlockingCauses(JenkinsRule.getLog(b));

        SemaphoreStep.success("hold/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(h));
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        return causes;
    }

    private static List<String> firstBlockingCauses(String log) {
        List<String> causes = new ArrayList<>();
        boolean inList = false;
        for (String line : log.split("\\R")) {
            if (!inList) {
                inList = line.startsWith("Blocking causes:");
            } else if (line.startsWith("  ")) {
                causes.add(line);
            } else {
                break;
            }
        }
        return causes;
    }

    private static long countStartingWith(List<String> lines, String prefix) {
        return lines.stream().filter(line -> line.startsWith(prefix)).count();
    }
}
