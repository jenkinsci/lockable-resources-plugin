package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Item;
import hudson.model.Result;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.security.AccessDeniedException3;
import hudson.util.FormValidation;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Tests for the waitForMissingLabels configuration option. */
@WithJenkins
class WaitForMissingLabelsTest extends LockStepTestBase {

    private static WorkflowRun start(JenkinsRule j, String script) throws Exception {
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(script, true));
        return p.scheduleBuild2(0).waitForStart();
    }

    @Test
    @Issue("950")
    void lockWaitsUntilAResourceWithTheLabelIsAdded(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setWaitForMissingLabels(true);
        WorkflowRun b1 = start(j, """
            lock(label: 'label1', extra: [[label: 'label2']]) {
                semaphore 'wait-inside'
            }
            echo 'Finish'
            """);
        j.waitForMessage("No resource with label [label1] in group [common] exists yet.", b1);
        isPaused(b1, 1, 1);

        // the resources are created later, e.g. by another job; both labels are needed
        lrm.createResourceWithLabel("resource1", "label1");
        isPaused(b1, 1, 1);
        lrm.createResourceWithLabel("resource2", "label2");
        SemaphoreStep.waitForStart("wait-inside/1", b1);
        SemaphoreStep.success("wait-inside/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        j.assertLogContains("Finish", b1);
    }

    @Test
    @Issue("950")
    void lockWaitsWithDistinctResources(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setWaitForMissingLabels(true);
        lrm.setRequireDistinctResources(true);
        WorkflowRun b1 = start(j, "lock(label: 'label1') { echo 'Inside' }");
        j.waitForMessage("No resource with label [label1] in group [common] exists yet.", b1);
        isPaused(b1, 1, 1);

        lrm.createResourceWithLabel("resource1", "label1");
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        j.assertLogContains("Inside", b1);
    }

    @Test
    @Issue("950")
    void lockWaitsForAPositiveQuantity(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setWaitForMissingLabels(true);
        WorkflowRun b1 = start(j, "lock(label: 'label1', quantity: 1) { echo 'Inside' }");
        j.waitForMessage("Waiting for correct amount: 1", b1);
        isPaused(b1, 1, 1);

        lrm.createResourceWithLabel("resource1", "label1");
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        j.assertLogContains("Inside", b1);
    }

    @Test
    @Issue("950")
    void skipIfLockedSkipsInsteadOfWaiting(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setWaitForMissingLabels(true);
        WorkflowRun b1 = start(j, """
            lock(label: 'label1', skipIfLocked: true) {
                echo 'Inside'
            }
            echo 'After'
            """);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        j.assertLogContains("After", b1);
        j.assertLogNotContains("Inside", b1);
        assertTrue(lrm.getCurrentQueuedContext().isEmpty(), "queued: " + lrm.getCurrentQueuedContext());
    }

    @Test
    @Issue("950")
    void waitingMessageNamesTheGroup(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setWaitForMissingLabels(true);
        // label1 exists, but only in the default group
        lrm.createResourceWithLabel("resource1", "label1");
        lrm.createResourceWithLabel("resource2", "label2");
        lrm.fromName("resource2").setGroup("plc");
        WorkflowRun b1 = start(j, "lock(label: 'label1', group: 'plc') {}");
        j.waitForMessage("No resource with label [label1] in group [plc] exists yet.", b1);
        isPaused(b1, 1, 1);
        b1.doStop();
        j.assertBuildStatus(Result.ABORTED, j.waitForCompletion(b1));
    }

    @Test
    @Issue("950")
    void malformedLabelStillFails(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setWaitForMissingLabels(true);
        // with no resources at all, only parsing the expression finds the mistake
        WorkflowRun b1 = start(j, "lock(label: 'label1 &&') {}");
        j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(b1));
        j.assertLogNotContains("exists yet", b1);
        assertTrue(lrm.getCurrentQueuedContext().isEmpty(), "queued: " + lrm.getCurrentQueuedContext());
    }

    @Test
    @Issue("950")
    void failFastStillFailsForAPositiveQuantity(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setWaitForMissingLabels(true);
        lrm.setFailFastOnInsufficientResources(true);
        WorkflowRun b1 = start(j, "lock(label: 'label1', quantity: 1) {}");
        j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(b1));
        j.assertLogContains("Requested 1 resource(s) with label label1, but only 0 exist.", b1);
    }

    @Test
    @Issue("950")
    void groupMustStillExist(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().setWaitForMissingLabels(true);
        WorkflowRun b1 = start(j, "lock(label: 'label1', group: 'missing-group') {}");
        j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(b1));
        j.assertLogContains("The resource group does not exist: missing-group.", b1);
    }

    @Test
    @Issue("950")
    void formChecksWarnInsteadOfError(JenkinsRule j) {
        LockStep.DescriptorImpl d = j.jenkins.getDescriptorByType(LockStep.DescriptorImpl.class);
        LockStepResource.DescriptorImpl rd = j.jenkins.getDescriptorByType(LockStepResource.DescriptorImpl.class);
        assertEquals(FormValidation.Kind.ERROR, d.doCheckLabel("label1", null, null).kind);
        assertEquals(FormValidation.Kind.ERROR, d.doCheckGroup("", null, "label1", null).kind);

        LockableResourcesManager.get().setWaitForMissingLabels(true);
        assertEquals(FormValidation.Kind.WARNING, d.doCheckLabel("label1", null, null).kind);
        assertEquals(FormValidation.Kind.WARNING, rd.doCheckLabel("label1", null, null).kind);
        assertEquals(FormValidation.Kind.ERROR, d.doCheckLabel("label1 &&", null, null).kind);
        assertEquals(FormValidation.Kind.OK, d.doCheckGroup("", null, "label1", null).kind);
        assertEquals(FormValidation.Kind.OK, rd.doCheckGroup("common", null, "label1", null).kind);
        assertEquals(FormValidation.Kind.ERROR, d.doCheckGroup("missing-group", null, "label1", null).kind);
        assertEquals(FormValidation.Kind.ERROR, d.doCheckGroup("missing-group", null, "${LABEL}", null).kind);
    }

    @Test
    @Issue("950")
    void groupFormCheckNeedsConfigurePermission(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().setWaitForMissingLabels(true);
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ, Item.READ)
                .everywhere()
                .to("reader")
                .grant(Jenkins.READ, Item.CONFIGURE)
                .everywhere()
                .to("configurer"));
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        LockStep.DescriptorImpl d = j.jenkins.getDescriptorByType(LockStep.DescriptorImpl.class);

        try (ACLContext ignored = ACL.as2(User.getById("reader", true).impersonate2())) {
            assertThrows(AccessDeniedException3.class, () -> d.doCheckGroup("common", null, "label1", p));
        }
        try (ACLContext ignored = ACL.as2(User.getById("configurer", true).impersonate2())) {
            assertEquals(FormValidation.Kind.OK, d.doCheckGroup("common", null, "label1", p).kind);
        }
    }

    @Test
    @Issue("950")
    void configurationRoundTripPersistsOption(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        assertFalse(lrm.isWaitForMissingLabels());

        lrm.setWaitForMissingLabels(true);
        j.configRoundtrip();
        assertTrue(lrm.isWaitForMissingLabels());

        lrm.setWaitForMissingLabels(false);
        j.configRoundtrip();
        assertFalse(lrm.isWaitForMissingLabels());
    }
}
