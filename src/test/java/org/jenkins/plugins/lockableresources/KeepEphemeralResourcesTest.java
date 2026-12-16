package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.util.FormValidation;
import java.util.Collections;
import java.util.List;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Tests for the keepEphemeralResources configuration option. */
@WithJenkins
class KeepEphemeralResourcesTest {

    @BeforeEach
    void setUp() {
        // to speed up the test
        System.setProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE, "true");
    }

    private static WorkflowRun run(JenkinsRule j, String script) throws Exception {
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(script, true));
        return j.assertBuildStatusSuccess(p.scheduleBuild2(0));
    }

    private static void assertKept(String name) {
        LockableResource resource = LockableResourcesManager.get().fromName(name);
        assertNotNull(resource, "resource " + name + " should be kept");
        assertFalse(resource.isEphemeral());
        assertTrue(resource.isFree());
        assertTrue(LockableResourcesManager.get().getDeclaredResources().contains(resource));
    }

    @Test
    @Issue("381")
    void disabledByDefault(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        assertFalse(lrm.isKeepEphemeralResources());

        run(j, "lock('not-kept') { echo 'inside' }");
        assertNull(lrm.fromName("not-kept"));
    }

    @Test
    @Issue("381")
    void configurationRoundTripPersistsOption(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setKeepEphemeralResources(true);
        j.configRoundtrip();
        assertTrue(lrm.isKeepEphemeralResources());

        lrm.setKeepEphemeralResources(false);
        j.configRoundtrip();
        assertFalse(lrm.isKeepEphemeralResources());
    }

    @Test
    @Issue("381")
    void lockStepKeepsCreatedResource(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().setKeepEphemeralResources(true);

        WorkflowRun b = run(j, "lock('kept') { echo 'inside' }");
        j.assertLogContains("Resource [kept] did not exist. Created.", b);
        assertKept("kept");
    }

    @Test
    @Issue("381")
    void queuedShareRequestKeepsResourceItCreates(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        // the holder creates an ephemeral resource; the share request waits for it
        WorkflowJob holder = j.jenkins.createProject(WorkflowJob.class, "holder");
        holder.setDefinition(new CpsFlowDefinition("lock('kept-shared') { semaphore 'holder' }", true));
        WorkflowJob waiter = j.jenkins.createProject(WorkflowJob.class, "waiter");
        waiter.setDefinition(
                new CpsFlowDefinition("lock(resource: 'kept-shared', shareId: 'x') { echo 'waiter inside' }", true));

        WorkflowRun h = holder.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("holder/1", h);
        assertTrue(lrm.fromName("kept-shared").isEphemeral());
        WorkflowRun w = waiter.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", w);

        // the ephemeral resource is removed on release, and the share request creates it again
        lrm.setKeepEphemeralResources(true);
        SemaphoreStep.success("holder/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(h));
        j.assertBuildStatusSuccess(j.waitForCompletion(w));
        j.assertLogContains("waiter inside", w);
        assertKept("kept-shared");
    }

    @Test
    @Issue("381")
    void freestyleFormWarningSaysTheResourceIsKept(JenkinsRule j) {
        RequiredResourcesProperty.DescriptorImpl d = new RequiredResourcesProperty.DescriptorImpl();
        LockableResourcesManager lrm = LockableResourcesManager.get();

        FormValidation result = d.doCheckResourceNames("missing", null, false, false, null);
        assertEquals(FormValidation.Kind.WARNING, result.kind);
        assertEquals(Messages.warning_resourceWillBeCreated(List.of("missing")), result.getMessage());

        lrm.setKeepEphemeralResources(true);
        result = d.doCheckResourceNames("missing", null, false, false, null);
        assertEquals(FormValidation.Kind.WARNING, result.kind);
        assertEquals(Messages.warning_resourceWillBeCreatedAndKept(List.of("missing")), result.getMessage());
    }

    @Test
    @Issue("381")
    void freestyleBuildKeepsCreatedResource(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().setKeepEphemeralResources(true);

        FreeStyleProject f = j.createFreeStyleProject("f");
        f.addProperty(new RequiredResourcesProperty("kept-freestyle", null, null, null, null));
        FreeStyleBuild b = j.buildAndAssertSuccess(f);
        j.assertLogContains("acquired lock on [kept-freestyle]", b);
        assertKept("kept-freestyle");
    }

    @Test
    @Issue("381")
    void resourceRemovedFromConfigurationWhileLockedIsStillRemoved(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setKeepEphemeralResources(true);

        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("lock('removed') { semaphore 'wait' }", true));
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait/1", b);
        assertFalse(lrm.fromName("removed").isEphemeral());

        // the administrator removes the resource from the configuration while it is locked
        lrm.setDeclaredResources(Collections.emptyList());
        assertTrue(lrm.fromName("removed").isEphemeral());

        SemaphoreStep.success("wait/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        assertNull(lrm.fromName("removed"));
    }

    @Test
    @Issue("381")
    void nothingCreatedWhenEphemeralResourcesAreNotAllowed(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setKeepEphemeralResources(true);
        lrm.setAllowEphemeralResources(false);

        assertFalse(lrm.createResource("not-created"));
        assertNull(lrm.fromName("not-created"));
    }
}
