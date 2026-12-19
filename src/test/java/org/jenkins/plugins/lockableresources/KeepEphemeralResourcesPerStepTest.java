package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.Items;
import hudson.model.Queue;
import hudson.model.queue.QueueTaskFuture;
import hudson.util.FormValidation;
import java.lang.reflect.Method;
import java.net.URL;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.html.HtmlInput;
import org.htmlunit.html.HtmlPage;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.structs.describable.DescribableModel;
import org.jenkinsci.plugins.structs.describable.UninstantiatedDescribable;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.Snippetizer;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Tests for the keepResource option of the lock step and of freestyle jobs. */
@WithJenkins
class KeepEphemeralResourcesPerStepTest {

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

    // -------------------------------------------------------------------------
    // lock step

    @Test
    @Issue("381")
    void lockStepKeepsCreatedResourceWhenAsked(JenkinsRule j) throws Exception {
        assertFalse(LockableResourcesManager.get().isKeepEphemeralResources());

        WorkflowRun b = run(j, "lock(resource: 'kept', keepResource: true) { echo 'inside' }");
        j.assertLogContains("Resource [kept] did not exist. Created.", b);
        assertKept("kept");
    }

    @Test
    @Issue("381")
    void lockStepRemovesCreatedResourceWhenNotAsked(JenkinsRule j) throws Exception {
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(
                new CpsFlowDefinition("lock(resource: 'not-kept', keepResource: false) { semaphore 'wait' }", true));
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait/1", b);
        assertTrue(LockableResourcesManager.get().fromName("not-kept").isEphemeral());

        SemaphoreStep.success("wait/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        assertNull(LockableResourcesManager.get().fromName("not-kept"));
    }

    @Test
    @Issue("381")
    void lockStepKeepsOnlyWhatThisStepCreates(JenkinsRule j) throws Exception {
        run(j, "lock(resource: 'kept-a', keepResource: true) { echo 'a' }\n" + "lock('ephemeral-b') { echo 'b' }");
        assertKept("kept-a");
        assertNull(LockableResourcesManager.get().fromName("ephemeral-b"));
    }

    @Test
    @Issue("381")
    void globalOptionStillKeepsResourcesOfStepsThatDoNotAsk(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().setKeepEphemeralResources(true);

        run(j, "lock(resource: 'kept-global', keepResource: false) { echo 'inside' }");
        assertKept("kept-global");
    }

    @Test
    @Issue("381")
    void lockStepKeepsExtraResourcesAndCandidates(JenkinsRule j) throws Exception {
        run(
                j,
                "lock(resource: 'kept-main', extra: [[resource: 'kept-extra']], keepResource: true) { echo 'x' }\n"
                        + "lock(candidates: ['kept-c1', 'kept-c2'], keepResource: true) { echo 'y' }");
        assertKept("kept-main");
        assertKept("kept-extra");
        assertKept("kept-c1");
        assertKept("kept-c2");
    }

    @Test
    @Issue("381")
    void lockStepWithShareIdKeepsCreatedResource(JenkinsRule j) throws Exception {
        run(j, "lock(resource: 'kept-share', shareId: 'x', keepResource: true) { echo 'inside' }");
        assertKept("kept-share");
    }

    @Test
    @Issue("381")
    void queuedShareRequestKeepsResourceItCreatesWhenAsked(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        // the holder creates an ephemeral resource; the share request waits for it
        WorkflowJob holder = j.jenkins.createProject(WorkflowJob.class, "holder");
        holder.setDefinition(new CpsFlowDefinition("lock('kept-shared') { semaphore 'holder' }", true));
        WorkflowJob waiter = j.jenkins.createProject(WorkflowJob.class, "waiter");
        waiter.setDefinition(new CpsFlowDefinition(
                "lock(resource: 'kept-shared', shareId: 'x', keepResource: true) { echo 'waiter inside' }", true));

        WorkflowRun h = holder.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("holder/1", h);
        assertTrue(lrm.fromName("kept-shared").isEphemeral());
        WorkflowRun w = waiter.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", w);

        // the ephemeral resource is removed on release, and the share request creates it again
        SemaphoreStep.success("holder/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(h));
        j.assertBuildStatusSuccess(j.waitForCompletion(w));
        j.assertLogContains("waiter inside", w);
        assertKept("kept-shared");
    }

    @Test
    @Issue("381")
    void queuedLockRequestKeepsResourceItCreatesWhenAsked(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        WorkflowJob holder = j.jenkins.createProject(WorkflowJob.class, "holder");
        holder.setDefinition(new CpsFlowDefinition("lock('kept-queued') { semaphore 'holder' }", true));
        WorkflowJob waiter = j.jenkins.createProject(WorkflowJob.class, "waiter");
        waiter.setDefinition(new CpsFlowDefinition(
                "lock(resource: 'kept-queued', keepResource: true) { echo 'waiter inside' }", true));

        WorkflowRun h = holder.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("holder/1", h);
        assertTrue(lrm.fromName("kept-queued").isEphemeral());
        WorkflowRun w = waiter.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", w);

        SemaphoreStep.success("holder/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(h));
        j.assertBuildStatusSuccess(j.waitForCompletion(w));
        j.assertLogContains("waiter inside", w);
        assertKept("kept-queued");
    }

    @Test
    @Issue("381")
    void lockStepRoundTrip(JenkinsRule j) throws Exception {
        DescribableModel<LockStep> model = DescribableModel.of(LockStep.class);
        LockStep step = model.instantiate(Map.of("resource", "r1", "keepResource", true));
        assertTrue(step.isKeepResource());

        UninstantiatedDescribable ud = model.uninstantiate2(step);
        assertEquals(Boolean.TRUE, ud.getArguments().get("keepResource"));
        LockStep copy = ud.instantiate(LockStep.class);
        assertTrue(copy.isKeepResource());
        assertEquals(ud.getArguments(), model.uninstantiate2(copy).getArguments());

        String snippet = Snippetizer.object2Groovy(step);
        assertTrue(snippet.contains("keepResource: true"), snippet);
        assertEquals("Resource: r1, Keep resource: true", step.toString());

        // the default is not written
        LockStep plain = model.instantiate(Map.of("resource", "r1"));
        assertFalse(plain.isKeepResource());
        assertFalse(model.uninstantiate2(plain).getArguments().containsKey("keepResource"));
        assertFalse(Snippetizer.object2Groovy(plain).contains("keepResource"));
        assertEquals("Resource: r1", plain.toString());
    }

    // -------------------------------------------------------------------------
    // freestyle

    private static FreeStyleProject freestyle(JenkinsRule j, String resourceName, boolean keepResource)
            throws Exception {
        FreeStyleProject f = j.createFreeStyleProject();
        RequiredResourcesProperty property = new RequiredResourcesProperty(resourceName, null, null, null, null);
        property.setKeepResource(keepResource);
        f.addProperty(property);
        return f;
    }

    @Test
    @Issue("381")
    void freestyleJobKeepsCreatedResourceWhenAsked(JenkinsRule j) throws Exception {
        FreeStyleBuild b = j.buildAndAssertSuccess(freestyle(j, "kept-freestyle", true));
        j.assertLogContains("acquired lock on [kept-freestyle]", b);
        assertKept("kept-freestyle");
    }

    @Test
    @Issue("381")
    void freestyleJobRemovesCreatedResourceWhenNotAsked(JenkinsRule j) throws Exception {
        FreeStyleBuild b = j.buildAndAssertSuccess(freestyle(j, "ephemeral-freestyle", false));
        j.assertLogContains("acquired lock on [ephemeral-freestyle]", b);
        assertNull(LockableResourcesManager.get().fromName("ephemeral-freestyle"));
    }

    @Test
    @Issue("381")
    void queuedFreestyleJobKeepsResourceItCreatesWhenAsked(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        WorkflowJob holder = j.jenkins.createProject(WorkflowJob.class, "holder");
        holder.setDefinition(new CpsFlowDefinition("lock('kept-queued-freestyle') { semaphore 'holder' }", true));
        WorkflowRun h = holder.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("holder/1", h);
        assertTrue(lrm.fromName("kept-queued-freestyle").isEphemeral());

        // the freestyle build waits in the queue while the holder has the ephemeral resource
        FreeStyleProject f = freestyle(j, "kept-queued-freestyle", true);
        QueueTaskFuture<FreeStyleBuild> future = f.scheduleBuild2(0);
        TestHelpers.waitForQueue(j.jenkins, f, Queue.BlockedItem.class);
        assertTrue(j.jenkins.getQueue().getItem(f) instanceof Queue.BlockedItem);

        SemaphoreStep.success("holder/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(h));
        FreeStyleBuild b = j.assertBuildStatusSuccess(future);
        j.assertLogContains("acquired lock on [kept-queued-freestyle]", b);
        assertKept("kept-queued-freestyle");
    }

    @Test
    @Issue("381")
    void freestyleConfigRoundTrip(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("existing", null);
        FreeStyleProject f = freestyle(j, "existing", true);
        f = j.configRoundtrip(f);
        RequiredResourcesProperty property = f.getProperty(RequiredResourcesProperty.class);
        assertNotNull(property);
        assertTrue(property.isKeepResource());

        property.setKeepResource(false);
        f = j.configRoundtrip(f);
        assertFalse(f.getProperty(RequiredResourcesProperty.class).isKeepResource());
    }

    @Test
    @Issue("381")
    void freestyleOptionIsSavedWithTheJob(JenkinsRule j) throws Exception {
        FreeStyleProject f = freestyle(j, "saved", true);
        String xml = Items.XSTREAM2.toXML(f.getProperty(RequiredResourcesProperty.class));
        assertTrue(xml.contains("<keepResource>true</keepResource>"), xml);
        RequiredResourcesProperty loaded = (RequiredResourcesProperty) Items.XSTREAM2.fromXML(xml);
        assertTrue(loaded.isKeepResource());

        // a job saved before the option existed reads as false
        loaded = (RequiredResourcesProperty)
                Items.XSTREAM2.fromXML(xml.replace("<keepResource>true</keepResource>", ""));
        assertFalse(loaded.isKeepResource());
    }

    @Test
    @Issue("381")
    void freestyleFormWarningFollowsTheJobOption(JenkinsRule j) {
        RequiredResourcesProperty.DescriptorImpl d = new RequiredResourcesProperty.DescriptorImpl();

        FormValidation result = d.checkResourceNames("missing", null, false, false, null);
        assertEquals(FormValidation.Kind.WARNING, result.kind);
        assertEquals(Messages.warning_resourceWillBeCreated(List.of("missing")), result.getMessage());

        result = d.checkResourceNames("missing", null, false, true, null);
        assertEquals(FormValidation.Kind.WARNING, result.kind);
        assertEquals(Messages.warning_resourceWillBeCreatedAndKept(List.of("missing")), result.getMessage());
    }

    @Test
    @Issue("381")
    void freestyleFormSendsTheJobOptionToTheResourceCheck(JenkinsRule j) throws Exception {
        // one check method, with the signature that older releases had
        List<Method> checks = Arrays.stream(RequiredResourcesProperty.DescriptorImpl.class.getMethods())
                .filter(m -> m.getName().equals("doCheckResourceNames"))
                .toList();
        assertEquals(1, checks.size());
        assertArrayEquals(
                new Class<?>[] {String.class, String.class, boolean.class, Item.class},
                checks.get(0).getParameterTypes());

        FreeStyleProject f = freestyle(j, "missing", false);
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.getOptions().setJavaScriptEnabled(false);
        HtmlPage page = wc.getPage(f, "configure");
        HtmlInput input = page.getElementByName("_.resourceNames");
        String checkUrl = input.getAttribute("checkUrl");
        assertTrue(checkUrl.endsWith("/checkResourceNames"), checkUrl);
        assertEquals("labelName script keepResource", input.getAttribute("checkDependsOn"));

        // the check reads the checkbox from the request
        String path = f.getUrl() + "descriptorByName/" + RequiredResourcesProperty.class.getName()
                + "/checkResourceNames?value=missing";
        String created = Messages.warning_resourceWillBeCreated(List.of("missing"));
        String kept = Messages.warning_resourceWillBeCreatedAndKept(List.of("missing"));
        String response = check(j, wc, path);
        assertTrue(response.contains(created) && !response.contains(kept), response);
        response = check(j, wc, path + "&keepResource=false");
        assertTrue(response.contains(created) && !response.contains(kept), response);
        response = check(j, wc, path + "&keepResource=true");
        assertTrue(response.contains(kept) && !response.contains(created), response);
    }

    private static String check(JenkinsRule j, JenkinsRule.WebClient wc, String path) throws Exception {
        WebRequest request = new WebRequest(new URL(j.getURL(), path), HttpMethod.POST);
        wc.addCrumb(request);
        return wc.getPage(request).getWebResponse().getContentAsString();
    }
}
