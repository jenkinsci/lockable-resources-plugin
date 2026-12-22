package org.jenkins.plugins.lockableresources;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.util.NameValuePair;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/** The executor count of a resource: default, persistence, REST API and the resource editor. */
class ResourceExecutorsTest {

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    private static LockableResource declare(String name, int executors) {
        LockableResource resource = new LockableResource(name);
        if (executors != 1) {
            resource.setExecutors(executors);
        }
        return resource;
    }

    private static String savedConfig(JenkinsRule j) throws Exception {
        LockableResourcesManager.flushPendingSave();
        Path file = j.jenkins.getRootDir().toPath().resolve(LockableResourcesManager.class.getName() + ".xml");
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    private static JenkinsRule.WebClient admin(JenkinsRule j) throws Exception {
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new FullControlOnceLoggedInAuthorizationStrategy());
        j.jenkins.setCrumbIssuer(null);
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.login("admin");
        return wc;
    }

    private static WebRequest json(JenkinsRule j, String path, String body) throws Exception {
        WebRequest req = new WebRequest(new URL(j.getURL(), path), HttpMethod.POST);
        req.setAdditionalHeader("Content-Type", "application/json");
        req.setRequestBody(body);
        return req;
    }

    @Test
    void defaultIsOneAndOnlyOtherCountsAreSavedAndKeptAcrossRestart() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            lrm.setDeclaredResources(List.of(declare("plain", 1), declare("server", 4)));
            assertEquals(1, lrm.fromName("plain").getExecutors());
            assertEquals(4, lrm.fromName("server").getExecutors());

            String xml = savedConfig(j);
            assertThat(xml, containsString("<executors>4</executors>"));
            // a resource with the default writes the same XML as before executors existed
            String plain = xml.substring(xml.indexOf("<name>plain</name>"), xml.indexOf("<name>server</name>"));
            assertThat(plain, not(containsString("executors")));
        });
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            assertEquals(1, lrm.fromName("plain").getExecutors());
            assertEquals(4, lrm.fromName("server").getExecutors());
        });
    }

    @Test
    void handEditedCountBelowTwoLoadsAsTheDefault() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager.get().setDeclaredResources(List.of(declare("server", 4)));
            String xml = savedConfig(j);
            Files.writeString(
                    j.jenkins.getRootDir().toPath().resolve(LockableResourcesManager.class.getName() + ".xml"),
                    xml.replace("<executors>4</executors>", "<executors>0</executors>"),
                    StandardCharsets.UTF_8);
        });
        sessions.then(j -> assertEquals(
                1, LockableResourcesManager.get().fromName("server").getExecutors()));
    }

    @Test
    void reconfiguringALockedResourceKeepsTheLockAndTakesTheNewCount() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            lrm.setDeclaredResources(List.of(declare("server", 1)));
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("lock('server') { semaphore 'wait' }", true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("wait/1", b);
            assertTrue(lrm.fromName("server").isLocked());

            lrm.setDeclaredResources(List.of(declare("server", 3)));
            LockableResource server = lrm.fromName("server");
            assertEquals(3, server.getExecutors());
            assertTrue(server.isLocked());
            assertEquals(b, server.getBuild());

            SemaphoreStep.success("wait/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b));
        });
    }

    @Test
    void restApiReportsTheCount() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager.get().setDeclaredResources(List.of(declare("plain", 1), declare("server", 4)));
            JSONObject api = j.getJSON("lockable-resources/api/json?tree=resources[name,executors]")
                    .getJSONObject();
            JSONArray resources = api.getJSONArray("resources");
            assertEquals("plain", resources.getJSONObject(0).getString("name"));
            assertEquals(1, resources.getJSONObject(0).getInt("executors"));
            assertEquals("server", resources.getJSONObject(1).getString("name"));
            assertEquals(4, resources.getJSONObject(1).getInt("executors"));
        });
    }

    @Test
    void resourceEditorCreatesAndEditsTheCount() throws Throwable {
        sessions.then(j -> {
            JenkinsRule.WebClient wc = admin(j);
            LockableResourcesManager lrm = LockableResourcesManager.get();

            wc.getPage(json(j, "lockable-resources/createResource", "{\"name\":\"server\",\"executors\":\"6\"}"));
            assertEquals(6, lrm.fromName("server").getExecutors());

            // form encoded, without a count: the default
            WebRequest form = new WebRequest(new URL(j.getURL(), "lockable-resources/createResource"), HttpMethod.POST);
            List<NameValuePair> params = new ArrayList<>();
            params.add(new NameValuePair("name", "plain"));
            form.setRequestParameters(params);
            wc.getPage(form);
            assertEquals(1, lrm.fromName("plain").getExecutors());

            wc.getPage(json(j, "lockable-resources/editResource", "{\"name\":\"server\",\"executors\":\"2\"}"));
            assertEquals(2, lrm.fromName("server").getExecutors());

            // an editor that does not send the field keeps the count
            wc.getPage(json(j, "lockable-resources/editResource", "{\"name\":\"server\",\"description\":\"d\"}"));
            assertEquals(2, lrm.fromName("server").getExecutors());
            assertEquals("d", lrm.fromName("server").getDescription());
        });
    }

    @Test
    void resourceEditorRejectsAnInvalidCount() throws Throwable {
        sessions.then(j -> {
            JenkinsRule.WebClient wc = admin(j);
            wc.getOptions().setThrowExceptionOnFailingStatusCode(false);
            LockableResourcesManager lrm = LockableResourcesManager.get();

            assertEquals(
                    400,
                    wc.getPage(json(j, "lockable-resources/createResource", "{\"name\":\"bad\",\"executors\":\"0\"}"))
                            .getWebResponse()
                            .getStatusCode());
            assertEquals(null, lrm.fromName("bad"));

            lrm.setDeclaredResources(Collections.singletonList(declare("server", 3)));
            assertEquals(
                    400,
                    wc.getPage(json(
                                    j,
                                    "lockable-resources/editResource",
                                    "{\"name\":\"server\",\"executors\":\"many\",\"description\":\"changed\"}"))
                            .getWebResponse()
                            .getStatusCode());
            LockableResource server = lrm.fromName("server");
            assertNotNull(server);
            assertEquals(3, server.getExecutors());
            // nothing of a rejected edit is applied
            assertThat(server.getDescription(), is(""));

            // an empty count, as a dialog sends for a field it could not read, does not reset the count to 1
            for (String empty : List.of("\"\"", "\"  \"", "null")) {
                assertEquals(
                        400,
                        wc.getPage(json(
                                        j,
                                        "lockable-resources/editResource",
                                        "{\"name\":\"server\",\"executors\":" + empty + "}"))
                                .getWebResponse()
                                .getStatusCode(),
                        empty);
                assertEquals(3, server.getExecutors(), empty);
            }
            for (String invalid : List.of("-1", "2.5")) {
                assertEquals(
                        400,
                        wc.getPage(json(
                                        j,
                                        "lockable-resources/editResource",
                                        "{\"name\":\"server\",\"executors\":\"" + invalid + "\"}"))
                                .getWebResponse()
                                .getStatusCode(),
                        invalid);
                assertEquals(3, server.getExecutors(), invalid);
            }
        });
    }

    @Test
    void anEphemeralResourceKeepsOneExecutor() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            lrm.setDeclaredResources(List.of(declare("server", 4)));
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("lock('server') { semaphore 'wait' }", true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("wait/1", b);

            // removed from the configuration while locked: it becomes ephemeral with the default count
            lrm.setDeclaredResources(Collections.emptyList());
            LockableResource server = lrm.fromName("server");
            assertTrue(server.isEphemeral());
            assertEquals(1, server.getExecutors());

            JenkinsRule.WebClient wc = admin(j);
            wc.getOptions().setThrowExceptionOnFailingStatusCode(false);
            assertEquals(
                    400,
                    wc.getPage(json(j, "lockable-resources/editResource", "{\"name\":\"server\",\"executors\":\"2\"}"))
                            .getWebResponse()
                            .getStatusCode());
            assertEquals(1, server.getExecutors());
            // keeping one executor is fine
            assertEquals(
                    200,
                    wc.getPage(json(
                                    j,
                                    "lockable-resources/editResource",
                                    "{\"name\":\"server\",\"executors\":\"1\",\"description\":\"d\"}"))
                            .getWebResponse()
                            .getStatusCode());
            assertEquals("d", server.getDescription());

            SemaphoreStep.success("wait/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b));
        });
    }

    @Test
    void resourcesTableAndResourcePageCarryTheCount() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager.get().setDeclaredResources(List.of(declare("plain", 1), declare("server", 8)));
            JenkinsRule.WebClient wc = j.createWebClient();
            wc.getOptions().setJavaScriptEnabled(false);

            // the editor reads the count back from these attributes; a missing one would reset it to 1 on save
            org.htmlunit.html.HtmlPage table = wc.goTo("lockable-resources/");
            assertEquals("8", dataExecutors(table, "server"));
            assertEquals("1", dataExecutors(table, "plain"));
            assertThat(table.getWebResponse().getContentAsString(), containsString("8 executors"));

            org.htmlunit.html.HtmlPage page = wc.goTo("lockable-resources/resource/server/");
            assertEquals("8", dataExecutors(page, "server"));
            assertEquals("8", detailValue(page, "Executors"));
            assertEquals("1", detailValue(wc.goTo("lockable-resources/resource/plain/"), "Executors"));
        });
    }

    /** The data-resource-executors attribute of the element that holds the resource's data. */
    private static String dataExecutors(org.htmlunit.html.HtmlPage page, String name) {
        List<org.htmlunit.html.DomElement> holders =
                page.getByXPath("//*[@data-resource-name='" + name + "' and @data-resource-executors]");
        assertEquals(1, holders.size(), "elements holding " + name);
        return holders.get(0).getAttribute("data-resource-executors");
    }

    /** The text of the dd that follows the dt with the given title on the resource page. */
    private static String detailValue(org.htmlunit.html.HtmlPage page, String title) {
        List<org.htmlunit.html.DomElement> values =
                page.getByXPath("//dt[normalize-space()='" + title + "']/following-sibling::dd[1]");
        assertEquals(1, values.size(), "dd after " + title);
        return values.get(0).getTextContent().trim();
    }

    @Test
    void savingTheGlobalConfigurationKeepsTheCount() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            lrm.setDeclaredResources(List.of(declare("plain", 1), declare("server", 5)));
            j.configRoundtrip();
            assertEquals(1, lrm.fromName("plain").getExecutors());
            assertEquals(5, lrm.fromName("server").getExecutors());
        });
    }

    @Test
    void formValidationAcceptsOnlyPositiveCounts() throws Throwable {
        sessions.then(j -> {
            LockableResource.DescriptorImpl d = j.jenkins.getDescriptorByType(LockableResource.DescriptorImpl.class);
            assertEquals(hudson.util.FormValidation.Kind.OK, d.doCheckExecutors("3").kind);
            assertEquals(hudson.util.FormValidation.Kind.ERROR, d.doCheckExecutors("0").kind);
            assertEquals(hudson.util.FormValidation.Kind.ERROR, d.doCheckExecutors("x").kind);

            // like the other checks of the plugin, the check only answers POST requests
            JenkinsRule.WebClient wc = j.createWebClient();
            wc.getOptions().setThrowExceptionOnFailingStatusCode(false);
            String url = "descriptorByName/" + LockableResource.class.getName() + "/checkExecutors?value=0";
            assertEquals(405, wc.goTo(url, null).getWebResponse().getStatusCode());
            WebRequest post = new WebRequest(new URL(j.getURL(), url), HttpMethod.POST);
            wc.addCrumb(post);
            assertThat(wc.getPage(post).getWebResponse().getContentAsString(), containsString("error"));
        });
    }
}
