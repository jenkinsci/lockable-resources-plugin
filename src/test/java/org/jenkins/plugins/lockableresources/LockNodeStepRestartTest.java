package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Computer;
import hudson.slaves.DumbSlave;
import hudson.slaves.JNLPLauncher;
import hudson.slaves.OfflineCause;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class LockNodeStepRestartTest {

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @AfterEach
    void tearDown() {
        System.clearProperty(Constants.SYSTEM_PROPERTY_ENABLE_NODE_MIRROR);
    }

    private static void waitForNodeResource(String name) throws InterruptedException {
        for (int i = 0; i < 100 && LockableResourcesManager.get().fromName(name) == null; i++) {
            Thread.sleep(100);
        }
        assertNotNull(LockableResourcesManager.get().fromName(name), name + " is mirrored");
    }

    /** A lockNode(skipOffline: true) request that waits across a restart still never picks an offline node. */
    @Test
    void waitingRequestSkipsOfflineNodeAfterRestart() throws Throwable {
        // other test classes in the same JVM turn saving off
        System.clearProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE);
        System.setProperty(Constants.SYSTEM_PROPERTY_ENABLE_NODE_MIRROR, "true");
        sessions.then(j -> {
            // be-1 is an inbound agent that never connects, so it stays offline after the restart too
            DumbSlave inbound = new DumbSlave("be-1", j.createTmpDir().getPath(), new JNLPLauncher());
            inbound.setLabelString("pool");
            j.jenkins.addNode(inbound);
            DumbSlave agent = j.createSlave("be-2", "pool", null);
            j.waitOnline(agent);
            waitForNodeResource("be-1");
            waitForNodeResource("be-2");
            Computer c2 = agent.toComputer();
            c2.setTemporaryOfflineCause(new OfflineCause.UserCause(null, "maintenance"));

            WorkflowJob p = j.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lockNode(label: 'pool', quantity: 1, skipOffline: true) {
                      echo "picked=${env.LOCKED_NODE}"
                      node(env.LOCKED_NODE) { echo "ran on ${env.NODE_NAME}" }
                    }
                    """, true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("Skipped free node(s) that are offline: [be-1, be-2]", b);
            j.waitForMessage("is not free, waiting for execution", b);
            assertFalse(LockableResourcesManager.get().fromName("be-1").isLocked());
        });

        sessions.then(j -> {
            WorkflowJob p = j.jenkins.getItemByFullName("p", WorkflowJob.class);
            WorkflowRun b = p.getBuildByNumber(1);
            assertTrue(b.isBuilding());
            assertTrue(j.jenkins.getComputer("be-1").isOffline());
            // the node may keep its offline mark over the restart; bring it back either way
            Computer c2 = j.jenkins.getComputer("be-2");
            c2.setTemporaryOfflineCause(null);
            j.waitOnline((DumbSlave) j.jenkins.getNode("be-2"));

            j.assertBuildStatusSuccess(j.waitForCompletion(b));
            j.assertLogContains("picked=be-2", b);
            j.assertLogContains("ran on be-2", b);
            assertFalse(JenkinsRule.getLog(b).contains("picked=be-1"));
        });
    }
}
