package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/** The "Lock acquired" log line reports how long the lock step waited for its resources. */
class LockStepWaitTimeTest {

    private static final Pattern ACQUIRED = Pattern.compile(
            "Lock acquired on \\[Resource: resource1\\] at .+ after (\\d+):(\\d\\d):(\\d\\d), resources: \\[resource1\\]");

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @BeforeEach
    void enableSave() {
        // other tests in the same JVM may disable saving; the restart test needs the saved queue
        System.clearProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE);
    }

    @Test
    @Issue("178")
    void immediateAcquisitionLogsZeroWaitTime() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager.get().createResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock('resource1') {
                      echo 'inside'
                    }""", true));
            WorkflowRun b1 = j.buildAndAssertSuccess(p);

            assertEquals(0, waitedSeconds(b1));
        });
    }

    @Test
    @Issue("178")
    void queuedAcquisitionLogsWaitTime() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager.get().createResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock('resource1') {
                      semaphore 'wait-inside'
                    }""", true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("wait-inside/1", b1);

            long start = System.currentTimeMillis();
            WorkflowRun b2 = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b2);
            Thread.sleep(2500);
            SemaphoreStep.success("wait-inside/1", null);
            j.waitForMessage("Lock acquired on [Resource: resource1]", b2);
            long elapsedSeconds = (System.currentTimeMillis() - start + 999) / 1000;
            SemaphoreStep.success("wait-inside/2", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b1));
            j.assertBuildStatusSuccess(j.waitForCompletion(b2));

            long waited = waitedSeconds(b2);
            assertTrue(
                    waited >= 2 && waited <= elapsedSeconds,
                    "expected a wait time between 2 and " + elapsedSeconds + " seconds, got " + waited);
            assertEquals(0, waitedSeconds(b1));
        });
    }

    @Test
    @Issue("178")
    void queueEntryWithoutQueueTimeLogsUnknownWaitTime() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager.get().createResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock('resource1') {
                      semaphore 'wait-inside'
                    }""", true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("wait-inside/1", b1);
            WorkflowRun b2 = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b2);
        });

        // Remove the queue time from the saved queue entry, as saved by plugin versions that did not record it.
        Path xml = sessions.getHome().toPath().resolve(LockableResourcesManager.class.getName() + ".xml");
        String saved = Files.readString(xml, StandardCharsets.UTF_8);
        assertTrue(saved.contains("<queuedAtMillis>"), "the queue entry is saved with its queue time:\n" + saved);
        Files.writeString(
                xml, saved.replaceAll("\\s*<queuedAtMillis>\\d+</queuedAtMillis>", ""), StandardCharsets.UTF_8);

        sessions.then(j -> {
            WorkflowJob p = j.jenkins.getItemByFullName("p", WorkflowJob.class);
            WorkflowRun b1 = p.getBuildByNumber(1);
            WorkflowRun b2 = p.getBuildByNumber(2);
            SemaphoreStep.success("wait-inside/1", null);
            j.waitForMessage("Lock acquired on [Resource: resource1]", b2);
            SemaphoreStep.success("wait-inside/2", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b1));
            j.assertBuildStatusSuccess(j.waitForCompletion(b2));

            j.assertLogContains("Lock acquired on [Resource: resource1] at ", b2);
            j.assertLogContains(" after an unknown wait time, resources: [resource1]", b2);
            assertFalse(ACQUIRED.matcher(JenkinsRule.getLog(b2)).find(), "no duration is logged for b2");
        });
    }

    private static long waitedSeconds(WorkflowRun run) throws Exception {
        Matcher m = ACQUIRED.matcher(JenkinsRule.getLog(run));
        assertTrue(m.find(), "no 'Lock acquired ... after H:MM:SS' line in the log:\n" + JenkinsRule.getLog(run));
        return Long.parseLong(m.group(1)) * 3600 + Long.parseLong(m.group(2)) * 60 + Long.parseLong(m.group(3));
    }
}
