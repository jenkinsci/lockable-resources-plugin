package org.jenkins.plugins.lockableresources;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** lock(resource: ..., quantity: n) on a resource with more than one executor takes executors. */
@WithJenkins
class LockStepExecutorsTest extends LockStepTestBase {

    private static LockableResource declare(String name, int executors, String labels) {
        LockableResource resource = new LockableResource(name);
        resource.setExecutors(executors);
        resource.setLabels(labels);
        return resource;
    }

    private static void declare(LockableResource... resources) {
        LockableResourcesManager.get().setDeclaredResources(List.of(resources));
    }

    private static LockableResource res(String name) {
        return LockableResourcesManager.get().fromName(name);
    }

    private static WorkflowRun start(JenkinsRule j, String name, String script) throws Exception {
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, name);
        p.setDefinition(new CpsFlowDefinition(script, true));
        return p.scheduleBuild2(0).waitForStart();
    }

    @Test
    void blocksShareTheExecutorsAndAWaitingBlockGetsThemBack(JenkinsRule j) throws Exception {
        declare(declare("server", 8, ""));

        WorkflowRun a = start(j, "a", "lock(resource: 'server', quantity: 3) { semaphore 'a' }");
        SemaphoreStep.waitForStart("a/1", a);
        WorkflowRun b = start(j, "b", "lock(resource: 'server', quantity: 5) { semaphore 'b' }");
        SemaphoreStep.waitForStart("b/1", b);
        LockableResource server = res("server");
        assertEquals(8, server.getExecutorsInUse());
        assertTrue(server.isLocked());
        j.assertLogContains("Taking 5 of the 8 executors of [server], 8 now in use", b);

        // no executor left: waits, and says why
        WorkflowRun c = start(j, "c", "lock('server') { semaphore 'c' }");
        j.waitForMessage("[server] cannot give 1 executor(s) now: 0 of its 8 executors are free", c);
        j.waitForMessage("is not free, waiting for execution", c);

        SemaphoreStep.success("a/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(a));
        SemaphoreStep.waitForStart("c/1", c);
        assertEquals(6, server.getExecutorsInUse());

        SemaphoreStep.success("b/1", null);
        SemaphoreStep.success("c/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        j.assertBuildStatusSuccess(j.waitForCompletion(c));
        assertFalse(server.isLocked());
        assertEquals(0, server.getExecutorsInUse());
        assertTrue(server.isFree());
    }

    @Test
    void withoutQuantityOneExecutorIsTaken(JenkinsRule j) throws Exception {
        declare(declare("server", 2, ""));

        WorkflowRun a = start(j, "a", "lock('server') { semaphore 'a' }");
        SemaphoreStep.waitForStart("a/1", a);
        WorkflowRun b = start(j, "b", "lock('server') { semaphore 'b' }");
        SemaphoreStep.waitForStart("b/1", b);
        assertEquals(2, res("server").getExecutorsInUse());
        WorkflowRun c = start(j, "c", "lock('server') { semaphore 'c' }");
        j.waitForMessage("is not free, waiting for execution", c);

        SemaphoreStep.success("b/1", null);
        SemaphoreStep.waitForStart("c/1", c);
        SemaphoreStep.success("a/1", null);
        SemaphoreStep.success("c/1", null);
        for (WorkflowRun run : List.of(a, b, c)) {
            j.assertBuildStatusSuccess(j.waitForCompletion(run));
        }
        assertTrue(res("server").isFree());
    }

    @Test
    void aResourceWithOneExecutorIsLockedAsBefore(JenkinsRule j) throws Exception {
        declare(declare("plain", 1, ""));

        WorkflowRun a = start(j, "a", "lock(resource: 'plain', quantity: 3) { semaphore 'a' }");
        SemaphoreStep.waitForStart("a/1", a);
        LockableResource plain = res("plain");
        assertTrue(plain.isLocked());
        assertEquals(1, plain.getExecutorsInUse());
        assertEquals(0, plain.getExecutorHold(plain.getShareHolders().get(0)));
        j.assertLogNotContains("executors of", a);

        WorkflowRun b = start(j, "b", "lock('plain') { semaphore 'b' }");
        j.waitForMessage("[plain] is locked by build a #1", b);
        SemaphoreStep.success("a/1", null);
        SemaphoreStep.waitForStart("b/1", b);
        SemaphoreStep.success("b/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(a));
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
    }

    @Test
    void moreThanTheResourceHasWaitsUntilTheCountIsRaised(JenkinsRule j) throws Exception {
        declare(declare("server", 2, ""));

        WorkflowRun a = start(j, "a", "lock(resource: 'server', quantity: 3) { semaphore 'a' }");
        j.waitForMessage("[server] cannot give 3 executor(s) now: it has only 2 executors", a);
        j.waitForMessage("is not free, waiting for execution", a);

        declare(declare("server", 3, ""));
        SemaphoreStep.waitForStart("a/1", a);
        assertEquals(3, res("server").getExecutorsInUse());
        SemaphoreStep.success("a/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(a));
    }

    @Test
    void variableTellsHowManyExecutorsTheBlockHolds(JenkinsRule j) throws Exception {
        declare(declare("server", 8, ""), declare("plain", 1, ""));

        WorkflowRun a = j.buildAndAssertSuccess(createJob(j, "a", """
                lock(resource: 'server', quantity: 3, variable: 'LOCKED', extra: [[resource: 'plain']]) {
                  echo "first ${env.LOCKED_EXECUTORS} server ${env.LOCKED0_EXECUTORS} plain ${env.LOCKED1_EXECUTORS}"
                }
                """));
        // the resource with one executor is held as a whole and gets no executor count
        j.assertLogContains("first 3 server 3 plain null", a);
        assertTrue(res("server").isFree());
        assertTrue(res("plain").isFree());
    }

    @Test
    void aWholeHoldAndExecutorHoldsWaitForEachOther(JenkinsRule j) throws Exception {
        declare(declare("server", 4, "servers"));

        // a label request takes the whole resource
        WorkflowRun whole = start(j, "whole", "lock(label: 'servers', quantity: 1) { semaphore 'whole' }");
        SemaphoreStep.waitForStart("whole/1", whole);
        assertEquals(4, res("server").getExecutorsInUse());
        WorkflowRun a = start(j, "a", "lock('server') { semaphore 'a' }");
        j.waitForMessage("[server] cannot give 1 executor(s) now: it is held as a whole", a);

        SemaphoreStep.success("whole/1", null);
        SemaphoreStep.waitForStart("a/1", a);
        assertEquals(1, res("server").getExecutorsInUse());

        // and the other way round: one executor in use keeps a label request waiting
        WorkflowRun again = start(j, "again", "lock(label: 'servers', quantity: 1) { semaphore 'again' }");
        j.waitForMessage("is not free, waiting for execution", again);
        SemaphoreStep.success("a/1", null);
        SemaphoreStep.waitForStart("again/1", again);
        SemaphoreStep.success("again/1", null);
        for (WorkflowRun run : List.of(whole, a, again)) {
            j.assertBuildStatusSuccess(j.waitForCompletion(run));
        }
    }

    @Test
    void readLocksTakeTheWholeResourceAndKeepExecutorRequestsWaiting(JenkinsRule j) throws Exception {
        declare(declare("server", 4, ""));

        // read locks share the whole resource, as they do on a resource with one executor
        WorkflowRun r1 = start(j, "r1", "lock(resource: 'server', access: 'READ') { semaphore 'r1' }");
        SemaphoreStep.waitForStart("r1/1", r1);
        WorkflowRun r2 = start(j, "r2", "lock(resource: 'server', access: 'READ') { semaphore 'r2' }");
        SemaphoreStep.waitForStart("r2/1", r2);
        LockableResource server = res("server");
        assertTrue(server.isReadLocked());
        assertEquals(2, server.getReadHolderCount());
        assertEquals(4, server.getExecutorsInUse());
        assertEquals(0, server.getExecutorHold(server.getShareHolders().get(0)));

        WorkflowRun a = start(j, "a", "lock('server') { semaphore 'a' }");
        j.waitForMessage("[server] cannot give 1 executor(s) now: it is held as a whole", a);

        // one reader leaving is not enough
        SemaphoreStep.success("r1/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(r1));
        assertTrue(server.isReadLocked());
        assertFalse(a.getLog().contains("[Pipeline] semaphore"));

        SemaphoreStep.success("r2/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(r2));
        SemaphoreStep.waitForStart("a/1", a);
        assertTrue(server.isWriteLocked());
        assertEquals(1, server.getExecutorsInUse());
        SemaphoreStep.success("a/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(a));
        assertTrue(server.isFree());
    }

    @Test
    void aReadLockWaitsUntilNoExecutorIsInUse(JenkinsRule j) throws Exception {
        declare(declare("server", 4, ""));

        WorkflowRun a = start(j, "a", "lock('server') { semaphore 'a' }");
        SemaphoreStep.waitForStart("a/1", a);
        WorkflowRun b = start(j, "b", "lock(resource: 'server', quantity: 2) { semaphore 'b' }");
        SemaphoreStep.waitForStart("b/1", b);
        assertEquals(3, res("server").getExecutorsInUse());

        WorkflowRun reader = start(j, "reader", "lock(resource: 'server', access: 'READ') { semaphore 'reader' }");
        j.waitForMessage("is not free, waiting for execution", reader);

        SemaphoreStep.success("a/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(a));
        assertFalse(res("server").isReadLocked());
        assertEquals(2, res("server").getExecutorsInUse());

        SemaphoreStep.success("b/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        SemaphoreStep.waitForStart("reader/1", reader);
        assertTrue(res("server").isReadLocked());
        assertEquals(4, res("server").getExecutorsInUse());
        SemaphoreStep.success("reader/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(reader));
        assertTrue(res("server").isFree());
    }

    @Test
    void aReservedResourceGivesNoExecutors(JenkinsRule j) throws Exception {
        declare(declare("server", 4, ""));
        LockableResourcesManager.get().reserve(List.of(res("server")), "admin");

        WorkflowRun a = start(j, "a", "lock('server') { semaphore 'a' }");
        j.waitForMessage("is not free, waiting for execution", a);
        LockableResourcesManager.get().unreserve(List.of(res("server")));
        SemaphoreStep.waitForStart("a/1", a);
        SemaphoreStep.success("a/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(a));
    }

    @Test
    void aReleaseDelayKeepsTheWholeResourceUntilItIsOver(JenkinsRule j) throws Exception {
        declare(declare("server", 4, ""));

        WorkflowRun a = j.buildAndAssertSuccess(
                createJob(j, "a", "lock(resource: 'server', quantity: 2, onReleaseDelay: 3600) { echo 'used' }"));
        LockableResource server = res("server");
        assertTrue(server.isReleaseDelayed());
        assertEquals(4, server.getExecutorsInUse());

        WorkflowRun b = start(j, "b", "lock('server') { semaphore 'b' }");
        j.waitForMessage("[server] cannot give 1 executor(s) now: it is held as a whole", b);
        LockableResourcesManager.get().unlockResources(List.of(server));
        SemaphoreStep.waitForStart("b/1", b);
        SemaphoreStep.success("b/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        j.assertBuildStatusSuccess(a);
    }

    @Test
    void abortedBlockGivesItsExecutorsBack(JenkinsRule j) throws Exception {
        declare(declare("server", 2, ""));

        WorkflowRun a = start(j, "a", "lock('server') { semaphore 'a' }");
        SemaphoreStep.waitForStart("a/1", a);
        WorkflowRun b = start(j, "b", "lock('server') { semaphore 'b' }");
        SemaphoreStep.waitForStart("b/1", b);
        WorkflowRun c = start(j, "c", "lock('server') { semaphore 'c' }");
        j.waitForMessage("is not free, waiting for execution", c);

        a.doStop();
        j.waitForCompletion(a);
        SemaphoreStep.waitForStart("c/1", c);
        assertEquals(2, res("server").getExecutorsInUse());
        SemaphoreStep.success("b/1", null);
        SemaphoreStep.success("c/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        j.assertBuildStatusSuccess(j.waitForCompletion(c));
        assertTrue(res("server").isFree());
    }

    @Test
    void manualUnlockFreesAllExecutors(JenkinsRule j) throws Exception {
        declare(declare("server", 3, ""));

        WorkflowRun a = start(j, "a", "lock('server') { semaphore 'a' }");
        SemaphoreStep.waitForStart("a/1", a);
        WorkflowRun b = start(j, "b", "lock(resource: 'server', quantity: 2) { semaphore 'b' }");
        SemaphoreStep.waitForStart("b/1", b);
        LockableResource server = res("server");
        assertEquals(3, server.getExecutorsInUse());

        LockableResourcesManager.get().unlockResources(List.of(server));
        assertFalse(server.isLocked());
        assertEquals(0, server.getExecutorsInUse());
        assertFalse(server.isHeldByExecutors());

        // the blocks end later without taking anything from a new holder
        WorkflowRun c = start(j, "c", "lock(resource: 'server', quantity: 3) { semaphore 'c' }");
        SemaphoreStep.waitForStart("c/1", c);
        SemaphoreStep.success("a/1", null);
        SemaphoreStep.success("b/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(a));
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        assertEquals(3, server.getExecutorsInUse());
        SemaphoreStep.success("c/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(c));
        assertTrue(server.isFree());
    }

    @Test
    void resourcesPageAndApiShowTheExecutorsInUse(JenkinsRule j) throws Exception {
        declare(declare("server", 8, ""));
        WorkflowRun a = start(j, "a", "lock(resource: 'server', quantity: 3) { semaphore 'a' }");
        SemaphoreStep.waitForStart("a/1", a);

        JenkinsRule.WebClient wc = j.createWebClient();
        wc.getOptions().setJavaScriptEnabled(false);
        assertThat(wc.goTo("lockable-resources/").getWebResponse().getContentAsString(), containsString("3 / 8 used"));
        assertThat(
                wc.goTo("lockable-resources/resource/server/").getWebResponse().getContentAsString(),
                containsString("3 / 8 used"));
        assertEquals(
                3,
                j.getJSON("lockable-resources/api/json?tree=resources[name,executorsInUse]")
                        .getJSONObject()
                        .getJSONArray("resources")
                        .getJSONObject(0)
                        .getInt("executorsInUse"));

        SemaphoreStep.success("a/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(a));
    }

    private static WorkflowJob createJob(JenkinsRule j, String name, String script) throws Exception {
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, name);
        p.setDefinition(new CpsFlowDefinition(script, true));
        return p;
    }
}
