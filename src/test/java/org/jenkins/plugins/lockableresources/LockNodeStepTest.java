package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Result;
import hudson.slaves.DumbSlave;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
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

    @Test
    void withoutNameOrLabelLocksCurrentNode(JenkinsRule j) throws Exception {
        DumbSlave agent = j.createSlave("agent-1", null, null);
        j.waitOnline(agent);
        addNodeResource("agent-1", "");

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                node('agent-1') {
                  lockNode() {
                    echo "got=${env.LOCKED_NODE}"
                    semaphore 'held'
                  }
                }
                """, true));

        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("held/1", b);
        LockableResource r = LockableResourcesManager.get().fromName("agent-1");
        assertTrue(r.isLocked());
        assertEquals(b, r.getBuild());

        SemaphoreStep.success("held/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        j.assertLogContains("got=agent-1", b);
    }

    @Test
    void withoutNameOrLabelLocksMirroredResourceOfCurrentNode(JenkinsRule j) throws Exception {
        System.setProperty(Constants.SYSTEM_PROPERTY_ENABLE_NODE_MIRROR, "true");
        try {
            DumbSlave agent = j.createSlave("mirrored-agent", "hw-s7", null);
            // adding the node fires the configuration change that mirrors it
            LockableResource r = LockableResourcesManager.get().fromName("mirrored-agent");
            assertNotNull(r);
            assertTrue(r.isNodeResource());
            j.waitOnline(agent);

            WorkflowJob p = j.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    node('hw-s7') {
                      lockNode() { echo "got=${env.LOCKED_NODE} node=${env.NODE_NAME}" }
                    }
                    """, true));

            WorkflowRun b = j.buildAndAssertSuccess(p);
            j.assertLogContains("got=mirrored-agent node=mirrored-agent", b);
        } finally {
            System.clearProperty(Constants.SYSTEM_PROPERTY_ENABLE_NODE_MIRROR);
        }
    }

    @Test
    void withoutNameOrLabelFailsOutsideNodeBlock(JenkinsRule j) throws Exception {
        addNodeResource("agent-1", "");

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("lockNode() { echo 'should not run' }", true));

        WorkflowRun b = j.buildAndAssertStatus(Result.FAILURE, p);
        j.assertLogContains(
                "lockNode: specify a node name or a label, or call lockNode() inside a node block to lock the current node.",
                b);
        j.assertLogNotContains("should not run", b);
    }

    @Test
    void withoutNameOrLabelFailsOnBuiltInNode(JenkinsRule j) throws Exception {
        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("node('built-in') { lockNode() { echo 'should not run' } }", true));

        WorkflowRun b = j.buildAndAssertStatus(Result.FAILURE, p);
        j.assertLogContains("lockNode: the built-in node is not a mirrored node resource.", b);
        j.assertLogNotContains("should not run", b);
    }

    @Test
    void emptyNodeNameOrLabelFailsInsideNodeBlock(JenkinsRule j) throws Exception {
        DumbSlave agent = j.createSlave("agent-1", null, null);
        j.waitOnline(agent);
        addNodeResource("agent-1", "");

        String[][] cases = {
            {"lockNode('')", "lockNode: the node name is empty."},
            {"lockNode('  ')", "lockNode: the node name is empty."},
            {"lockNode(env.UNSET_VARIABLE)", "lockNode: the node name is empty."},
            {"lockNode(label: '')", "lockNode: the label is empty."},
        };
        for (int i = 0; i < cases.length; i++) {
            WorkflowJob p = j.createProject(WorkflowJob.class, "p" + i);
            p.setDefinition(
                    new CpsFlowDefinition("node('agent-1') { " + cases[i][0] + " { echo 'should not run' } }", true));

            WorkflowRun b = j.buildAndAssertStatus(Result.FAILURE, p);
            j.assertLogContains(cases[i][1], b);
            j.assertLogNotContains("should not run", b);
            assertFalse(LockableResourcesManager.get().fromName("agent-1").isLocked(), cases[i][0]);
        }
    }

    @Test
    void emptyNodeNameWithLabelLocksByLabel(JenkinsRule j) throws Exception {
        addNodeResource("agent-1", "hw");

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(
                new CpsFlowDefinition("lockNode(node: '', label: 'hw') { echo \"got=${env.LOCKED_NODE}\" }", true));

        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("got=agent-1", b);
    }

    @Test
    void nodeNameWithEmptyLabelLocksByName(JenkinsRule j) throws Exception {
        addNodeResource("agent-1", "");

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(
                "lockNode(node: 'agent-1', label: '') { echo \"got=${env.LOCKED_NODE}\" }", true));

        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("got=agent-1", b);
    }

    @Test
    void withoutNameOrLabelWorksInDeclarativeScriptBlock(JenkinsRule j) throws Exception {
        DumbSlave agent = j.createSlave("agent-1", null, null);
        j.waitOnline(agent);
        addNodeResource("agent-1", "");

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                pipeline {
                  agent { label 'agent-1' }
                  stages {
                    stage('test') {
                      steps {
                        script {
                          lockNode() { echo "got=${env.LOCKED_NODE}" }
                        }
                      }
                    }
                  }
                }
                """, true));

        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("got=agent-1", b);
    }
}
