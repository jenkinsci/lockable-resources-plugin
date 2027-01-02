package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Computer;
import hudson.model.Result;
import hudson.slaves.DumbSlave;
import hudson.slaves.JNLPLauncher;
import hudson.slaves.OfflineCause;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class LockNodeStepTest {

    /** Adds a node resource directly, so the test does not depend on node mirroring. */
    private static void addNodeResource(String name, String labels) {
        LockableResource r = new LockableResource(name);
        r.setLabelsFromString(labels);
        r.setNodeResource(true);
        LockableResourcesManager.get().addResource(r);
    }

    /** Starts a real agent and adds its node resource, so lockNode can see whether the node is online. */
    private static Computer agent(JenkinsRule j, String name, String labels) throws Exception {
        DumbSlave agent = j.createSlave(name, labels, null);
        j.waitOnline(agent);
        addNodeResource(name, labels);
        return agent.toComputer();
    }

    private static void markOffline(Computer c) {
        c.setTemporaryOfflineCause(new OfflineCause.UserCause(null, "maintenance"));
        assertTrue(c.isOffline());
    }

    /** Waits up to {@code seconds} until {@code resource} is locked, e.g. by the node-online hook on a timer thread. */
    private static void waitForLock(String resource, int seconds) throws InterruptedException {
        LockableResource r = LockableResourcesManager.get().fromName(resource);
        for (int i = 0; i < seconds * 10 && !r.isLocked(); i++) {
            Thread.sleep(100);
        }
        assertTrue(r.isLocked(), resource + " is locked");
    }

    /** Locks by label and runs on the locked node; the timeout ends the build if it waits for an offline node. */
    private static final String RUN_ON_LOCKED_NODE = """
            lockNode(label: 'pool', quantity: %d%s) {
              echo "picked=${env.LOCKED_NODE}"
              timeout(time: 20, unit: 'SECONDS') {
                node(env.LOCKED_NODE0) { echo "ran on ${env.NODE_NAME}" }
              }
            }
            """;

    @Test
    void setsLockedNodeVariable(JenkinsRule j) throws Exception {
        addNodeResource("agent-1", "");

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("lockNode('agent-1') { echo \"got=${env.LOCKED_NODE}\" }", true));

        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("got=agent-1", b);
    }

    @Test
    void selectsNodeByLabel(JenkinsRule j) throws Exception {
        addNodeResource("agent-1", "hw-s7");
        addNodeResource("agent-2", "other");

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(
                "lockNode(label: 'hw-s7', quantity: 1) { echo \"got=${env.LOCKED_NODE}\" }", true));

        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("got=agent-1", b);
    }

    @Test
    void failsForNonNodeResource(JenkinsRule j) throws Exception {
        // a normal resource, NOT a node resource
        LockableResourcesManager.get().addResource(new LockableResource("plain-resource"));

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("lockNode('plain-resource') { echo 'x' }", true));

        WorkflowRun b = j.buildAndAssertStatus(Result.FAILURE, p);
        j.assertLogContains("is not a mirrored node resource", b);
    }

    @Test
    void isExclusive(JenkinsRule j) throws Exception {
        addNodeResource("agent-1", "");

        WorkflowJob p1 = j.createProject(WorkflowJob.class, "p1");
        p1.setDefinition(new CpsFlowDefinition("lockNode('agent-1') { sleep 5 }", true));
        WorkflowJob p2 = j.createProject(WorkflowJob.class, "p2");
        p2.setDefinition(new CpsFlowDefinition("lockNode('agent-1') { echo 'second got it' }", true));

        WorkflowRun b1 = p1.scheduleBuild2(0).waitForStart();
        j.waitForMessage("Lock acquired", b1);

        WorkflowRun b2 = p2.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free", b2);
        // while build 1 holds the lock, build 2 must still be waiting
        assertTrue(b2.isBuilding());

        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        assertEquals(Result.SUCCESS, b2.getResult());
    }

    /** #911: with the default, an offline node is not picked while an online one is free. */
    @Test
    void labelPrefersOnlineNode(JenkinsRule j) throws Exception {
        markOffline(agent(j, "be-1", "pool"));
        agent(j, "be-2", "pool");

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(RUN_ON_LOCKED_NODE.formatted(1, ""), true));

        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("picked=be-2", b);
        j.assertLogContains("ran on be-2", b);
    }

    /** Released behaviour kept: when no online node is free, an offline one is still locked (agents on demand). */
    @Test
    void defaultStillLocksOfflineNodeWhenNoOnlineOneIsFree(JenkinsRule j) throws Exception {
        markOffline(agent(j, "be-1", "pool"));
        agent(j, "be-2", "pool");

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(
                "lockNode(label: 'pool', quantity: 2) { echo \"picked=${env.LOCKED_NODE}\" }", true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        // the online node comes first, then the offline one
        j.assertLogContains("picked=be-2,be-1", b);
        j.assertLogContains("No other free node is online, picking offline node(s): [be-1]", b);
    }

    @Test
    void skipOfflineWaitsUntilADisconnectedNodeIsBackOnline(JenkinsRule j) throws Exception {
        Computer c = agent(j, "be-1", "pool");
        c.disconnect(new OfflineCause.ByCLI("test")).get();
        assertTrue(c.isOffline());

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(RUN_ON_LOCKED_NODE.formatted(1, ", skipOffline: true"), true));
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        j.waitForMessage("Skipped free node(s) that are offline: [be-1]", b);
        j.waitForMessage("is not free, waiting for execution", b);
        assertTrue(b.isBuilding());
        assertFalse(LockableResourcesManager.get().fromName("be-1").isLocked());

        // the node comes back: the waiting build gets it without any other lock being released, and sooner
        // than the periodic queue check (every 15 seconds)
        c.connect(false).get();
        waitForLock("be-1", 3);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        j.assertLogContains("picked=be-1", b);
        j.assertLogContains("ran on be-1", b);
    }

    @Test
    void skipOfflineQuantityWaitsForEnoughOnlineNodes(JenkinsRule j) throws Exception {
        Computer c1 = agent(j, "be-1", "pool");
        markOffline(c1);
        agent(j, "be-2", "pool");

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(RUN_ON_LOCKED_NODE.formatted(2, ", skipOffline: true"), true));
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", b);
        assertTrue(b.isBuilding());
        // the online node is not held while the step waits for a second one
        assertFalse(LockableResourcesManager.get().fromName("be-2").isLocked());

        c1.setTemporaryOfflineCause(null);
        waitForLock("be-1", 3);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        j.assertLogContains("picked=be-1,be-2", b);
    }

    /** The same rules when every lock must get distinct resources. */
    @Test
    void requireDistinctResourcesPrefersOnlineNodes(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().setRequireDistinctResources(true);
        Computer c1 = agent(j, "be-1", "pool");
        markOffline(c1);
        agent(j, "be-2", "pool");

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(RUN_ON_LOCKED_NODE.formatted(1, ""), true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("picked=be-2", b);

        WorkflowJob q = j.createProject(WorkflowJob.class, "q");
        q.setDefinition(new CpsFlowDefinition(
                "lockNode(label: 'pool', quantity: 2, skipOffline: true) { echo \"picked=${env.LOCKED_NODE}\" }",
                true));
        WorkflowRun b2 = q.scheduleBuild2(0).waitForStart();
        j.waitForMessage("Skipped free node(s) that are offline: [be-1]", b2);
        j.waitForMessage("is not free, waiting for execution", b2);
        assertTrue(b2.isBuilding());
        assertFalse(LockableResourcesManager.get().fromName("be-2").isLocked());

        c1.setTemporaryOfflineCause(null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        j.assertLogContains("picked=be-1,be-2", b2);
    }

    /** Unchanged behaviour: a named node and a plain lock() on a node resource ignore the online state. */
    @Test
    void offlineNodeIsStillLockedByNameAndByPlainLock(JenkinsRule j) throws Exception {
        markOffline(agent(j, "be-1", "pool"));
        agent(j, "be-2", "pool");

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lockNode('be-1') { echo "named=${env.LOCKED_NODE}" }
                lock(label: 'pool', quantity: 1, variable: 'PLAIN') { echo "plain=${env.PLAIN}" }
                """, true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("named=be-1", b);
        j.assertLogContains("plain=be-1", b);
    }

    /** A node resource of a node without executors has no computer: its state is unknown, so it is picked. */
    @Test
    void nodeWithoutExecutorsIsNotTreatedAsOffline(JenkinsRule j) throws Exception {
        DumbSlave agent = new DumbSlave("be-0", j.createTmpDir().getPath(), new JNLPLauncher());
        agent.setNumExecutors(0);
        agent.setLabelString("pool");
        j.jenkins.addNode(agent);
        addNodeResource("be-0", "pool");
        assertNull(agent.toComputer());

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(
                "lockNode(label: 'pool', quantity: 1, skipOffline: true) { echo \"picked=${env.LOCKED_NODE}\" }",
                true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("picked=be-0", b);
    }
}
