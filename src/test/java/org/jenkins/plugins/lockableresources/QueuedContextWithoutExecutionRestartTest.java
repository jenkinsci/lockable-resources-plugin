package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/**
 * A queued lock step whose step context comes back from disk without its execution must not stop
 * Jenkins from starting.
 */
class QueuedContextWithoutExecutionRestartTest {

    private static final Pattern EXECUTION_REF = Pattern.compile("<executionRef\\b.*?</executionRef>", Pattern.DOTALL);

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @BeforeEach
    void enableSave() {
        // other tests in the same JVM may disable saving; this test needs the saved queue
        System.clearProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE);
    }

    @Test
    @Issue("1187")
    void jenkinsStartsWhenAQueuedContextHasNoExecution() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager.get().createResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock('resource1') {
                      semaphore 'inside'
                    }""", true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("inside/1", b1);
            WorkflowRun b2 = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b2);
            assertEquals(
                    1, LockableResourcesManager.get().getCurrentQueuedContext().size());
        });

        // Drop the execution of the queued step context from the saved queue, as when it cannot be read back.
        Path xml = new File(sessions.getHome(), LockableResourcesManager.class.getName() + ".xml").toPath();
        String saved = Files.readString(xml, StandardCharsets.UTF_8);
        String withoutExecution = EXECUTION_REF.matcher(saved).replaceAll("");
        assertNotEquals(saved, withoutExecution, "the saved queue should hold the step context's execution");
        Files.writeString(xml, withoutExecution, StandardCharsets.UTF_8);

        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            // the context cannot lead to its build, so it is dropped from the queue
            assertTrue(lrm.getCurrentQueuedContext().isEmpty());
            // and the lock queue keeps working afterwards
            WorkflowJob p = j.jenkins.getItemByFullName("p", WorkflowJob.class);
            SemaphoreStep.success("inside/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(p.getBuildByNumber(1)));
            WorkflowJob q = j.jenkins.createProject(WorkflowJob.class, "q");
            q.setDefinition(new CpsFlowDefinition("lock('resource1') { echo 'after restart' }", true));
            j.assertLogContains("after restart", j.buildAndAssertSuccess(q));
            // the second build lost its place in the queue, so stop it
            WorkflowRun b2 = p.getBuildByNumber(2);
            b2.doKill();
            j.waitForCompletion(b2);
        });
    }
}
