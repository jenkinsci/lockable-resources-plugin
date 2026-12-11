package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Result;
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
}
