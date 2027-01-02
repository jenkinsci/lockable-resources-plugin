package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/** Executor holds and requests waiting for executors survive a Jenkins restart. */
class LockStepExecutorsRestartTest extends LockStepTestBase {

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    private static WorkflowRun start(JenkinsRule j, String name, String script) throws Exception {
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, name);
        p.setDefinition(new CpsFlowDefinition(script, true));
        return p.scheduleBuild2(0).waitForStart();
    }

    private static WorkflowRun build(JenkinsRule j, String name) {
        return j.jenkins.getItemByFullName(name, WorkflowJob.class).getBuildByNumber(1);
    }

    @Test
    void holdsAndWaitingRequestsSurviveARestart() throws Throwable {
        sessions.then(j -> {
            LockableResource server = new LockableResource("server");
            server.setExecutors(8);
            LockableResourcesManager.get().setDeclaredResources(List.of(server));

            WorkflowRun a = start(j, "a", "lock(resource: 'server', quantity: 3) { semaphore 'a' }");
            SemaphoreStep.waitForStart("a/1", a);
            WorkflowRun b = start(j, "b", "lock(resource: 'server', quantity: 3) { semaphore 'b' }");
            SemaphoreStep.waitForStart("b/1", b);
            WorkflowRun c = start(
                    j, "c", "lock(resource: 'server', quantity: 4, variable: 'L') { echo \"got ${env.L_EXECUTORS}\" }");
            j.waitForMessage("is not free, waiting for execution", c);
            assertEquals(6, LockableResourcesManager.get().fromName("server").getExecutorsInUse());
        });
        sessions.then(j -> {
            LockableResource server = LockableResourcesManager.get().fromName("server");
            assertEquals(8, server.getExecutors());
            assertEquals(6, server.getExecutorsInUse());
            assertTrue(server.isHeldByExecutors());

            WorkflowRun a = build(j, "a");
            WorkflowRun b = build(j, "b");
            WorkflowRun c = build(j, "c");
            SemaphoreStep.success("a/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(a));
            j.assertBuildStatusSuccess(j.waitForCompletion(c));
            j.assertLogContains("got 4", c);
            assertEquals(3, server.getExecutorsInUse());

            SemaphoreStep.success("b/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b));
            assertTrue(server.isFree());
        });
    }
}
