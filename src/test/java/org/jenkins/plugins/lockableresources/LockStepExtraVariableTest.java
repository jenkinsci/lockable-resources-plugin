package org.jenkins.plugins.lockableresources;

import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class LockStepExtraVariableTest {

    @Test
    @Issue("209")
    void extraEntrySetsItsOwnVariable(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("instance1", "test-instance");
        lrm.createResourceWithLabel("dongle1", "remote-dongle");
        lrm.createResourceWithLabel("local1", "local-dongle");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(extra: [
                        [label: 'test-instance', variable: 'TEST_INSTANCE', quantity: 1, resource: null],
                        [label: 'remote-dongle', variable: 'HOSTNAME', quantity: 1, resource: null],
                        [label: 'local-dongle', variable: 'LOCALNAME', quantity: 1, resource: null]
                    ],
                    variable: 'LOCKED_RESOURCES') {
                  echo "TEST_INSTANCE=${env.TEST_INSTANCE}"
                  echo "HOSTNAME=${env.HOSTNAME}"
                  echo "LOCALNAME=${env.LOCALNAME}"
                  echo "ALL=${env.LOCKED_RESOURCES.split(',').sort()}"
                  echo "LABELS=${env.HOSTNAME0_LABELS}"
                }
                echo "AFTER=${env.HOSTNAME}"
                """, true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("TEST_INSTANCE=instance1", b);
        j.assertLogContains("HOSTNAME=dongle1", b);
        j.assertLogContains("LOCALNAME=local1", b);
        j.assertLogContains("ALL=[dongle1, instance1, local1]", b);
        j.assertLogContains("LABELS=remote-dongle", b);
        j.assertLogContains("AFTER=null", b);
    }

    @Test
    void entriesWithSharedLabelsGetTheResourceTheyLocked(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        // both resources carry 'device', only one carries 'special'
        lrm.createResourceWithLabel("plain1", "device");
        lrm.createResourceWithLabel("special1", "device special");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(extra: [
                        [label: 'device', quantity: 1, variable: 'DEVICE'],
                        [label: 'special', quantity: 1, variable: 'SPECIAL']
                    ]) {
                  echo "DEVICE=${env.DEVICE} SPECIAL=${env.SPECIAL}"
                }
                """, true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("DEVICE=plain1 SPECIAL=special1", b);
    }

    @Test
    void entryReusingAnEarlierPickNamesThatResource(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("plain1", "device");
        lrm.createResourceWithLabel("special1", "device special");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        // 'device' picks special1 again, which 'special' already picked, so only special1 is locked. This pins
        // the current selection (see the pre-reserved FIXME in LockableResourcesManager).
        p.setDefinition(new CpsFlowDefinition("""
                lock(variable: 'ALL', extra: [
                        [label: 'special', quantity: 1, variable: 'SPECIAL'],
                        [label: 'device', quantity: 1, variable: 'DEVICE']
                    ]) {
                  echo "SPECIAL=${env.SPECIAL} DEVICE=${env.DEVICE} ALL=${env.ALL}"
                }
                """, true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("SPECIAL=special1 DEVICE=special1 ALL=special1", b);
    }

    @Test
    void distinctResourcesGiveEachEntryItsOwnResource(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setRequireDistinctResources(true);
        lrm.createResourceWithLabel("plain1", "device");
        lrm.createResourceWithLabel("special1", "device special");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(extra: [
                        [label: 'device', quantity: 1, variable: 'DEVICE'],
                        [label: 'special', quantity: 1, variable: 'SPECIAL']
                    ]) {
                  echo "DEVICE=${env.DEVICE} SPECIAL=${env.SPECIAL}"
                }
                """, true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("DEVICE=plain1 SPECIAL=special1", b);
    }

    @Test
    void labelEntryNamesThePreReservedResourceNotALaterOne(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("r1", "b x");
        lrm.createResourceWithLabel("r2", "b");
        lrm.createResource("r3");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'r1', extra: [
                        [label: 'b', quantity: 1, variable: 'B'],
                        [resource: 'r3', variable: 'C']
                    ]) {
                  echo "B=${env.B} C=${env.C}"
                }
                """, true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        // the label entry gets r1 again, which the main entry picked first
        j.assertLogContains("B=r1 C=r3", b);
    }

    @Test
    void labelEntryWithDistinctResourcesNamesItsOwnResource(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setRequireDistinctResources(true);
        lrm.createResourceWithLabel("r1", "b x");
        lrm.createResourceWithLabel("r2", "b");
        lrm.createResource("r3");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'r1', extra: [
                        [label: 'b', quantity: 1, variable: 'B'],
                        [resource: 'r3', variable: 'C']
                    ]) {
                  echo "B=${env.B} C=${env.C}"
                }
                """, true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("B=r2 C=r3", b);
    }

    @Test
    void groupOnlyEntry(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        LockableResource plc = new LockableResource("plc1");
        plc.setGroup("production");
        lrm.addResource(plc);
        lrm.createResourceWithLabel("server1", "server");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(label: 'server', quantity: 1, extra: [[group: 'production', variable: 'PLC']]) {
                  echo "PLC=${env.PLC}"
                }
                """, true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("PLC=plc1", b);
    }

    @Test
    void queuedRequestWithDistinctResourcesSetsTheEntryVariables(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setRequireDistinctResources(true);
        lrm.createResourceWithLabel("plain1", "device");
        lrm.createResourceWithLabel("special1", "device special");
        WorkflowJob holder = j.jenkins.createProject(WorkflowJob.class, "holder");
        holder.setDefinition(new CpsFlowDefinition("lock('plain1') { semaphore 'hold' }", true));
        WorkflowRun h = holder.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("hold/1", h);

        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(extra: [
                        [label: 'device', quantity: 1, variable: 'DEVICE'],
                        [label: 'special', quantity: 1, variable: 'SPECIAL']
                    ]) {
                  echo "DEVICE=${env.DEVICE} SPECIAL=${env.SPECIAL}"
                }
                """, true));
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", b);

        SemaphoreStep.success("hold/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(h));
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        j.assertLogContains("DEVICE=plain1 SPECIAL=special1", b);
    }

    @Test
    void namedCandidatesAndQuantityEntries(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("server1", "server");
        lrm.createResourceWithLabel("client1", "client");
        lrm.createResourceWithLabel("client2", "client");
        lrm.createResource("cand1");
        lrm.createResource("cand2");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'server1', variable: 'ALL', extra: [
                        [label: 'client', quantity: 2, variable: 'CLIENTS'],
                        [candidates: ['cand1', 'cand2'], quantity: 1, variable: 'CAND'],
                        [resource: 'named1', variable: 'NAMED']
                    ]) {
                  echo "CLIENTS=${env.CLIENTS.split(',').sort()}"
                  echo "CAND=${env.CAND}"
                  echo "NAMED=${env.NAMED}"
                  echo "ALL=${env.ALL.split(',').sort()}"
                }
                """, true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("CLIENTS=[client1, client2]", b);
        j.assertLogContains("CAND=cand1", b);
        // an ephemeral resource created by the lock
        j.assertLogContains("NAMED=named1", b);
        j.assertLogContains("ALL=[cand1, client1, client2, named1, server1]", b);
    }

    @Test
    void stepVariableWinsOverAnEntryWithTheSameName(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("a1", "a");
        lrm.createResourceWithLabel("b1", "b");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(label: 'a', quantity: 1, variable: 'V', extra: [[label: 'b', quantity: 1, variable: 'V']]) {
                  echo "V=${env.V.split(',').sort()}"
                }
                """, true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("V=[a1, b1]", b);
    }

    @Test
    void stepVariableReplacesAllIndexedVariablesOfAnEntryWithTheSameName(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("a1", "a");
        lrm.createResourceWithLabel("b1", "b");
        LockableResourceProperty property = new LockableResourceProperty();
        property.setName("P");
        property.setValue("from-b1");
        lrm.fromName("b1").setProperties(java.util.List.of(property));
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(label: 'a', quantity: 1, variable: 'V', extra: [[label: 'b', quantity: 1, variable: 'V']]) {
                  echo "V0=${env.V0} V0_P=${env.V0_P} V_P=${env.V_P} V1_P=${env.V1_P}"
                }
                """, true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        // the step's variable lists a1 first, which has no property P
        j.assertLogContains("V0=a1 V0_P=null V_P=null V1_P=from-b1", b);
    }

    @Test
    void stepVariableWinsOverAnEntryNamedInOtherCase(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("a1", "a");
        lrm.createResourceWithLabel("b1", "b");
        LockableResourceProperty property = new LockableResourceProperty();
        property.setName("P");
        property.setValue("from-b1");
        lrm.fromName("b1").setProperties(java.util.List.of(property));
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(label: 'a', quantity: 1, variable: 'V', extra: [[label: 'b', quantity: 1, variable: 'v']]) {
                  echo "V0=${env.V0} V_P=${env.V_P}"
                }
                """, true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("V0=a1 V_P=null", b);
    }

    @Test
    void readGroupOnlyAndAllWithLabelEntries(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("shared1", "shared");
        lrm.createResourceWithLabel("pool1", "pool");
        lrm.createResourceWithLabel("pool2", "pool");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(extra: [
                        [label: 'shared', quantity: 1, access: 'READ', variable: 'READER'],
                        [label: 'pool', variable: 'POOL']
                    ]) {
                  echo "READER=${env.READER} POOL=${env.POOL.split(',').sort()}"
                }
                """, true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("READER=shared1 POOL=[pool1, pool2]", b);
    }

    @Test
    void queuedRequestSetsTheEntryVariables(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("server1", "server");
        lrm.createResourceWithLabel("client1", "client");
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

        SemaphoreStep.success("hold/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(h));
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        j.assertLogContains("SERVER=server1 CLIENT=client1", b);
    }

    @Test
    void shareIdWithNamedEntrySetsItsVariable(JenkinsRule j) throws Exception {
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'r1', shareId: 's', extra: [[resource: 'r2', variable: 'SECOND']]) {
                  echo "SECOND=${env.SECOND}"
                }
                """, true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("SECOND=r2", b);
    }
}
