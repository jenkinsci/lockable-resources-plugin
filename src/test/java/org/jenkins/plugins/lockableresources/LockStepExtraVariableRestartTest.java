package org.jenkins.plugins.lockableresources;

import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class LockStepExtraVariableRestartTest {

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @Test
    void waitingRequestKeepsTheEntryVariablesAcrossRestart() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            lrm.createResourceWithLabel("server1", "server");
            lrm.createResourceWithLabel("client1", "client");
            lrm.save();
            WorkflowJob holder = j.jenkins.createProject(WorkflowJob.class, "holder");
            holder.setDefinition(new CpsFlowDefinition("lock('client1') { semaphore 'hold' }", true));
            WorkflowRun h = holder.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("hold/1", h);

            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock(extra: [
                            [label: 'server', quantity: 1, variable: 'SERVER'],
                            [label: 'client', quantity: 1, variable: 'CLIENT']
                        ]) {
                      echo "SERVER=${env.SERVER} CLIENT=${env.CLIENT}"
                    }
                    """, true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("is not free, waiting for execution", b);
        });
        sessions.then(j -> {
            WorkflowRun h =
                    j.jenkins.getItemByFullName("holder", WorkflowJob.class).getBuildByNumber(1);
            WorkflowRun b = j.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
            SemaphoreStep.success("hold/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(h));
            j.assertBuildStatusSuccess(j.waitForCompletion(b));
            j.assertLogContains("SERVER=server1 CLIENT=client1", b);
        });
    }

    @Test
    void entryVariablesSurviveARestartInsideTheBlock() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            lrm.createResourceWithLabel("server1", "server");
            lrm.createResourceWithLabel("client1", "client");
            lrm.save();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock(extra: [
                            [label: 'server', quantity: 1, variable: 'SERVER'],
                            [label: 'client', quantity: 1, variable: 'CLIENT']
                        ]) {
                      semaphore 'inside'
                      echo "SERVER=${env.SERVER} CLIENT=${env.CLIENT}"
                    }
                    """, true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("inside/1", b);
        });
        sessions.then(j -> {
            WorkflowRun b = j.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
            SemaphoreStep.success("inside/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b));
            j.assertLogContains("SERVER=server1 CLIENT=client1", b);
        });
    }
}
