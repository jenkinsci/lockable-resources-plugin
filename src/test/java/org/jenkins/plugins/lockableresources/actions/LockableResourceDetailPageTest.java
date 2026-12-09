package org.jenkins.plugins.lockableresources.actions;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

import hudson.model.Result;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.htmlunit.HttpMethod;
import org.htmlunit.Page;
import org.htmlunit.WebRequest;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.HtmlAnchor;
import org.htmlunit.html.HtmlElement;
import org.htmlunit.html.HtmlPage;
import org.htmlunit.html.HtmlTextInput;
import org.jenkins.plugins.lockableresources.LockableResource;
import org.jenkins.plugins.lockableresources.LockableResourcesManager;
import org.jenkins.plugins.lockableresources.queue.QueuedContextStruct;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** The resource detail page at {@code /lockable-resources/resource/NAME/}. */
@WithJenkins
@Issue("1042")
class LockableResourceDetailPageTest {

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule j) {
        this.j = j;
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ)
                .everywhere()
                .to("reader")
                .grant(Jenkins.READ, LockableResourcesRootAction.RESERVE)
                .everywhere()
                .to("reserver")
                .grant(Jenkins.READ, LockableResourcesRootAction.UNLOCK, LockableResourcesRootAction.STEAL)
                .everywhere()
                .to("unlocker")
                .grant(Jenkins.READ, LockableResourcesRootAction.CONFIGURE)
                .everywhere()
                .to("configurer")
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin"));
    }

    private JenkinsRule.WebClient as(String user) throws Exception {
        return j.createWebClient().login(user);
    }

    private static List<String> actions(HtmlPage page) {
        return page.querySelectorAll(".lr-resource-detail [data-action]").stream()
                .map(n -> ((DomElement) n).getAttribute("data-action"))
                .toList();
    }

    // ---------------------------------------------------------------------------
    @Test
    void rendersFreeResource() throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("printer-1", "printer floor2");
        LockableResource r = lrm.fromName("printer-1");
        r.setDescription("Laser printer");
        r.setNote("Toner replaced");

        HtmlPage page = as("reader").goTo("lockable-resources/resource/printer-1/");
        String text = page.asNormalizedText();

        assertThat(page.getTitleText(), containsString("printer-1"));
        assertThat(page.querySelector(".lr-resource-detail__status").getTextContent(), is("Free"));
        assertThat(text, containsString("Laser printer"));
        assertThat(text, containsString("floor2"));
        assertThat(text, containsString("Toner replaced"));
        // the queue is filled in by the shared queue table, see queuePage()
        assertThat(
                ((DomElement) page.querySelector("#lockable-resources-queue")).getAttribute("data-resource"),
                is("printer-1"));
        assertThat(queuePage("reader", "printer-1").getInt("total"), is(0));
    }

    @Test
    void rendersReservedResourceWithHolderAndReason() throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResource("printer-1");
        lrm.reserve(List.of(lrm.fromName("printer-1")), "reserver", "maintenance");

        HtmlPage page = as("reader").goTo("lockable-resources/resource/printer-1/");
        String text = page.asNormalizedText();

        assertThat(page.querySelector(".lr-resource-detail__status").getTextContent(), is("Reserved"));
        assertThat(page.getAnchorByText("reserver").getHrefAttribute(), endsWith("/user/reserver"));
        assertThat(text, containsString("maintenance"));
        assertThat(text, containsString(" ago)"));
    }

    @Test
    void rendersLockingBuildAndQueue() throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("printer-1", "printer");
        LockableResourcesManager.get().createResourceWithLabel("scanner-1", "scanner");

        WorkflowJob holder = j.createProject(WorkflowJob.class, "holder");
        holder.setDefinition(new CpsFlowDefinition("lock('printer-1') { semaphore 'hold' }", true));
        WorkflowRun held = holder.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("hold/1", held);

        WorkflowJob byName = j.createProject(WorkflowJob.class, "by-name");
        byName.setDefinition(new CpsFlowDefinition("lock('printer-1') { echo 'got it' }", true));
        WorkflowRun nameWaiter = byName.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", nameWaiter);

        WorkflowJob byLabel = j.createProject(WorkflowJob.class, "by-label");
        byLabel.setDefinition(new CpsFlowDefinition("lock(label: 'printer') { echo 'got it' }", true));
        WorkflowRun labelWaiter = byLabel.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", labelWaiter);

        HtmlPage page = as("reader").goTo("lockable-resources/resource/printer-1/");
        assertThat(page.querySelector(".lr-resource-detail__status").getTextContent(), is("Locked"));
        assertThat(page.getAnchorByText(held.getFullDisplayName()), notNullValue());
        JSONObject queue = queuePage("reader", "printer-1");
        assertThat(queue.getInt("total"), is(2));
        assertThat(
                queuedBy(queue), containsInAnyOrder(nameWaiter.getFullDisplayName(), labelWaiter.getFullDisplayName()));

        // neither waiter can use the scanner
        assertThat(queuePage("reader", "scanner-1").getInt("total"), is(0));

        // the resource is routable now, but the build behind it still checks its own permissions:
        // "reader" has Lockable Resources/View but no Item/Read on the job
        JenkinsRule.WebClient reader = as("reader");
        reader.setThrowExceptionOnFailingStatusCode(false);
        int status = reader.goTo("lockable-resources/resource/printer-1/build/", null)
                .getWebResponse()
                .getStatusCode();
        assertThat(status == 403 || status == 404, is(true));
        assertThat(
                as("admin").goTo("lockable-resources/resource/printer-1/build/").getTitleText(), containsString("#1"));

        SemaphoreStep.success("hold/1", null);
        j.assertBuildStatus(Result.SUCCESS, j.waitForCompletion(held));
        j.assertBuildStatus(Result.SUCCESS, j.waitForCompletion(nameWaiter));
        j.assertBuildStatus(Result.SUCCESS, j.waitForCompletion(labelWaiter));
    }

    @Test
    @Issue("1107")
    void queueListsCandidateRequests() throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        // declared, not ephemeral: an ephemeral resource is deleted on release and the waiter would never proceed
        lrm.createResourceWithLabel("cand-1", "card");
        lrm.createResourceWithLabel("cand-2", "card");
        lrm.createResourceWithLabel("other-1", "card");

        WorkflowJob holder = j.createProject(WorkflowJob.class, "holder");
        holder.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'cand-1') {
                  lock(resource: 'cand-2') { semaphore 'hold' }
                }
                """, true));
        WorkflowRun held = holder.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("hold/1", held);

        WorkflowJob byCandidates = j.createProject(WorkflowJob.class, "by-candidates");
        byCandidates.setDefinition(
                new CpsFlowDefinition("lock(candidates: ['cand-1', 'cand-2'], quantity: 1) { echo 'got it' }", true));
        WorkflowRun waiter = byCandidates.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", waiter);

        JSONObject queue = queuePage("reader", "cand-2");
        assertThat(queue.getInt("total"), is(1));
        JSONObject item = queue.getJSONArray("items").getJSONObject(0);
        assertThat(item.getString("type"), is("candidates"));
        assertThat(item.getString("request"), is("cand-1, cand-2"));
        assertThat(queuedBy(queue), contains(waiter.getFullDisplayName()));
        assertThat(queuePage("reader", "other-1").getInt("total"), is(0));
        // the main queue shows the same entry
        assertThat(queuePage("reader", null).getInt("total"), is(1));

        SemaphoreStep.success("hold/1", null);
        j.assertBuildStatus(Result.SUCCESS, j.waitForCompletion(held));
        j.assertBuildStatus(Result.SUCCESS, j.waitForCompletion(waiter));
    }

    @Test
    void queuePageOfUnknownResourceIsNotFound() throws Exception {
        JenkinsRule.WebClient wc = as("reader");
        wc.setThrowExceptionOnFailingStatusCode(false);
        WebRequest post = new WebRequest(
                new URL(j.getURL(), "lockable-resources/getQueuePage?resource=no-such-resource"), HttpMethod.POST);
        wc.addCrumb(post);
        assertThat(wc.getPage(post).getWebResponse().getStatusCode(), is(404));
    }

    @Test
    void staleQueueWarningCoversOnlyTheEntriesOfTheResource() throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResource("printer-1");
        lrm.createResource("scanner-1");

        WorkflowJob holder = j.createProject(WorkflowJob.class, "holder");
        holder.setDefinition(new CpsFlowDefinition("""
                lock('printer-1') {
                  lock('scanner-1') { semaphore 'hold' }
                }
                """, true));
        WorkflowRun held = holder.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("hold/1", held);

        WorkflowJob forPrinter = j.createProject(WorkflowJob.class, "for-printer");
        forPrinter.setDefinition(new CpsFlowDefinition("lock('printer-1') { echo 'got it' }", true));
        WorkflowRun staleWaiter = forPrinter.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", staleWaiter);

        WorkflowJob forScanner = j.createProject(WorkflowJob.class, "for-scanner");
        forScanner.setDefinition(new CpsFlowDefinition("lock('scanner-1') { echo 'got it' }", true));
        WorkflowRun freshWaiter = forScanner.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", freshWaiter);

        // the printer waiter has been queued for two hours, the warning starts after one
        for (QueuedContextStruct context : lrm.getCurrentQueuedContext()) {
            if (staleWaiter.equals(context.getBuild())) {
                context.getResources().forEach(struct -> struct.queuedAt -= 2 * 60 * 60 * 1000L);
            }
        }

        JSONObject printer = queuePage("reader", "printer-1");
        assertThat(printer.getInt("total"), is(1));
        assertThat(printer.getInt("warningCount"), is(1));
        assertThat(printer.getString("warningAge"), startsWith("2 hr"));

        // the scanner's only waiter is fresh: the stale printer waiter must not raise a warning here
        JSONObject scanner = queuePage("reader", "scanner-1");
        assertThat(scanner.getInt("total"), is(1));
        assertThat(scanner.has("warningCount"), is(false));
        assertThat(scanner.has("warningAge"), is(false));

        // the whole queue still warns about its oldest entry
        JSONObject all = queuePage("reader", null);
        assertThat(all.getInt("warningCount"), is(2));
        assertThat(all.getString("warningAge"), startsWith("2 hr"));

        SemaphoreStep.success("hold/1", null);
        j.assertBuildStatus(Result.SUCCESS, j.waitForCompletion(held));
        j.assertBuildStatus(Result.SUCCESS, j.waitForCompletion(staleWaiter));
        j.assertBuildStatus(Result.SUCCESS, j.waitForCompletion(freshWaiter));
    }

    @Test
    void resetFiltersReloadsTheQueueRows() throws Exception {
        LockableResourcesManager.get().createResource("printer-1");

        WorkflowJob holder = j.createProject(WorkflowJob.class, "holder");
        holder.setDefinition(new CpsFlowDefinition("lock('printer-1') { semaphore 'hold' }", true));
        WorkflowRun held = holder.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("hold/1", held);

        WorkflowJob byName = j.createProject(WorkflowJob.class, "by-name");
        byName.setDefinition(new CpsFlowDefinition("lock('printer-1') { echo 'got it' }", true));
        WorkflowRun waiter = byName.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", waiter);

        JenkinsRule.WebClient wc = as("reader");
        // the queue table loads its rows with fetch()
        wc.getOptions().setFetchPolyfillEnabled(true);
        HtmlPage page = wc.goTo("lockable-resources/resource/printer-1/");
        wc.waitForBackgroundJavaScript(10_000);
        assertThat(page.querySelectorAll("#lr-queue-tbody tr").size(), is(1));

        // the filter is applied on the server, so the row is gone from the table
        HtmlTextInput filter = page.getHtmlElementById("lr-queue-filter-request");
        filter.type("no-such-request");
        wc.waitForBackgroundJavaScript(10_000);
        assertThat(page.querySelectorAll("#lr-queue-tbody tr").size(), is(0));

        // reset has to fetch the rows again, clearing the inputs is not enough
        ((HtmlElement) page.querySelector(".lr-resource-detail .lr-reset-filters-btn")).click();
        wc.waitForBackgroundJavaScript(10_000);
        assertThat(filter.getValue(), is(""));
        assertThat(page.querySelectorAll("#lr-queue-tbody tr").size(), is(1));

        SemaphoreStep.success("hold/1", null);
        j.assertBuildStatus(Result.SUCCESS, j.waitForCompletion(held));
        j.assertBuildStatus(Result.SUCCESS, j.waitForCompletion(waiter));
    }

    /** What the queue table on the page loads: the entries waiting for {@code resource}, or all if it is null. */
    private JSONObject queuePage(String user, String resource) throws Exception {
        JenkinsRule.WebClient wc = as(user);
        String query = resource == null ? "" : "?resource=" + resource;
        WebRequest post =
                new WebRequest(new URL(j.getURL(), "lockable-resources/getQueuePage" + query), HttpMethod.POST);
        wc.addCrumb(post);
        return JSONObject.fromObject(wc.getPage(post).getWebResponse().getContentAsString());
    }

    private static List<String> queuedBy(JSONObject queue) {
        List<String> names = new ArrayList<>();
        queue.getJSONArray("items").forEach(i -> names.add(((JSONObject) i).getString("requestedBy")));
        return names;
    }

    @Test
    void worksUnderManageJenkins() throws Exception {
        LockableResourcesManager.get().createResource("printer-1");

        HtmlPage page = as("admin").goTo("manage/lockable-resources/resource/printer-1/");

        assertThat(page.querySelector(".lr-resource-detail__status").getTextContent(), is("Free"));
        // actions and the back link stay inside Manage Jenkins
        DomElement detail = page.querySelector(".lr-resource-detail");
        assertThat(detail.getAttribute("data-lr-base-url"), endsWith("/manage/lockable-resources/"));
        assertThat(
                page.getAnchorByText("Back to Lockable Resources").getHrefAttribute(),
                endsWith("/manage/lockable-resources/"));
    }

    @Test
    void backLinkPointsToMainPage() throws Exception {
        LockableResourcesManager.get().createResource("printer-1");

        HtmlPage page = as("reader").goTo("lockable-resources/resource/printer-1/");
        HtmlPage main = page.getAnchorByText("Back to Lockable Resources").click();

        assertThat(main.getUrl().getPath(), endsWith("/lockable-resources/"));
        assertThat(main.getElementById("lockable-resources"), notNullValue());
    }

    // ---------------------------------------------------------------------------
    @Test
    void unknownResourceIsNotFound() throws Exception {
        JenkinsRule.WebClient wc = as("reader");
        wc.setThrowExceptionOnFailingStatusCode(false);

        for (String url : new String[] {
            "lockable-resources/resource/no-such-resource/", "manage/lockable-resources/resource/no-such-resource/"
        }) {
            assertThat(url, wc.goTo(url, null).getWebResponse().getStatusCode(), is(404));
        }
    }

    @Test
    void userWithoutViewPermissionCannotSeeIt() throws Exception {
        LockableResourcesManager.get().createResource("printer-1");

        JenkinsRule.WebClient nobody = j.createWebClient().withBasicCredentials("nobody");
        nobody.setThrowExceptionOnFailingStatusCode(false);
        Page denied = nobody.goTo("lockable-resources/resource/printer-1/", null);
        assertThat(denied.getWebResponse().getStatusCode(), is(403));
        assertThat(denied.getWebResponse().getContentAsString(), not(containsString("lr-resource-detail")));

        JenkinsRule.WebClient anonymous = j.createWebClient();
        anonymous.setThrowExceptionOnFailingStatusCode(false);
        Page login = anonymous.goTo("lockable-resources/resource/printer-1/", null);
        assertThat(login.getUrl().getPath(), endsWith("/login"));
    }

    // ---------------------------------------------------------------------------
    @Test
    void actionButtonsFollowPermissions() throws Exception {
        LockableResourcesManager.get().createResource("printer-1");
        String url = "lockable-resources/resource/printer-1/";

        HtmlPage reader = as("reader").goTo(url);
        assertThat(actions(reader), is(List.of()));
        assertThat(reader.querySelector(".lockable-resources-edit-button"), nullValue());
        assertThat(reader.getElementById("lr-add-resource-template"), nullValue());

        assertThat(actions(as("reserver").goTo(url)), is(List.of("reserve")));

        HtmlPage configurer = as("configurer").goTo(url);
        // no delete on the detail page: there would be nothing left to show
        assertThat(actions(configurer), is(List.of("disable")));
        assertThat(configurer.querySelector(".lockable-resources-edit-button"), notNullValue());
        assertThat(configurer.getElementById("lr-add-resource-template"), notNullValue());
    }

    @Test
    void actionButtonsFollowState() throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResource("printer-1");
        lrm.reserve(List.of(lrm.fromName("printer-1")), "someone-else", null);
        String url = "lockable-resources/resource/printer-1/";

        // reserved by somebody else: only an admin may unreserve, STEAL may reassign
        assertThat(actions(as("reserver").goTo(url)), is(List.of()));
        assertThat(actions(as("unlocker").goTo(url)), is(List.of("reassign")));
        assertThat(actions(as("admin").goTo(url)), is(List.of("unreserve", "reassign", "disable")));
    }

    @Test
    void actionPostsToRootActionAndReturnsToDetailPage() throws Exception {
        LockableResourcesManager.get().createResource("printer-1");
        JenkinsRule.WebClient wc = as("admin");
        HtmlPage page = wc.goTo("lockable-resources/resource/printer-1/");
        String base = ((DomElement) page.querySelector(".lr-resource-detail")).getAttribute("data-lr-base-url");

        // what the shared JS does for "unlock"/"reserve": POST to the root action's do* endpoint
        WebRequest post = new WebRequest(new URL(j.getURL(), base + "reserve?resource=printer-1"), HttpMethod.POST);
        post.setAdditionalHeader("Referer", page.getUrl().toString());
        wc.addCrumb(post);
        Page after = wc.getPage(post);

        assertThat(after.getWebResponse().getStatusCode(), is(200));
        assertThat(after.getUrl().getPath(), endsWith("/lockable-resources/resource/printer-1/"));
        assertThat(LockableResourcesManager.get().fromName("printer-1").getReservedBy(), is("admin"));
    }

    // ---------------------------------------------------------------------------
    /**
     * Follows a link the way a browser resolves it. HtmlUnit does not click links inside the table, which sits in
     * a tab that page JS reveals; navigating to the resolved href checks the same thing: the link leads to the page.
     */
    private static HtmlPage follow(JenkinsRule.WebClient wc, HtmlAnchor link) throws Exception {
        HtmlPage page = (HtmlPage) link.getPage();
        return wc.getPage(page.getFullyQualifiedUrl(link.getHrefAttribute()));
    }

    @Test
    void mainTableLinksToDetailPage() throws Exception {
        LockableResourcesManager.get().createResource("printer-1");

        for (String main : new String[] {"lockable-resources/", "manage/lockable-resources/"}) {
            JenkinsRule.WebClient wc = as("admin");
            HtmlAnchor link = wc.goTo(main).getAnchorByHref("resource/printer-1/");
            HtmlPage detail = follow(wc, link);

            assertThat(detail.getUrl().getPath(), endsWith("/" + main + "resource/printer-1/"));
            assertThat(detail.querySelector(".lr-resource-detail"), notNullValue());
        }
    }

    @Test
    @Issue("1115")
    void holderLineShowsSharedHold() throws Exception {
        // declared, not ephemeral: still there to check after the release
        LockableResourcesManager.get().createResourceWithLabel("printer-1", "printer");
        WorkflowJob child = j.createProject(WorkflowJob.class, "child");
        child.setDefinition(
                new CpsFlowDefinition("lock(resource: 'printer-1', shareId: 'nightly') { semaphore 'child' }", true));
        WorkflowJob parent = j.createProject(WorkflowJob.class, "parent");
        parent.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'printer-1', shareId: 'nightly') {
                  build job: 'child', wait: true
                }
                """, true));
        WorkflowRun p = parent.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("child/1", null);
        WorkflowRun c = child.getBuildByNumber(1);
        j.waitForMessage("Joining the hold of [printer-1] under share id 'nightly'", c);

        // same share info on the detail page's holder line and in the main table
        for (String url : new String[] {"lockable-resources/resource/printer-1/", "lockable-resources/"}) {
            HtmlPage page = as("admin").goTo(url);
            DomElement share = page.querySelector(".lr-share");
            assertThat(url, share, notNullValue());
            assertThat(url, share.querySelector(".lr-share__id").getTextContent(), is("nightly"));
            // textContent: the table cell is not "displayed" for HtmlUnit, so asNormalizedText() is empty there
            assertThat(
                    url,
                    share.getTextContent().replaceAll("\\s+", " "),
                    containsString("shared as nightly with 1 more"));
            assertThat(
                    url,
                    page.getAnchors().stream()
                            .anyMatch(a -> a.getHrefAttribute().endsWith("/" + p.getUrl())),
                    is(true));
            assertThat(url, share.querySelector(".lr-share__holders a").getTextContent(), is(c.getFullDisplayName()));
        }

        // a user who cannot read the jobs only sees how many other holders there are
        HtmlPage detail = as("reader").goTo("lockable-resources/resource/printer-1/");
        String share = ((DomElement) detail.querySelector(".lr-resource-detail .lr-share")).getTextContent();
        assertThat(share, containsString("1 build(s) you cannot see"));
        assertThat(share, not(containsString(c.getFullDisplayName())));

        SemaphoreStep.success("child/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(c));
        j.assertBuildStatusSuccess(j.waitForCompletion(p));
        assertThat(as("admin").goTo("lockable-resources/resource/printer-1/").querySelector(".lr-share"), nullValue());
    }

    @Test
    void statusLineShowsReleaseDelay() throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        // declared, not ephemeral: still there to check after the release
        lrm.createResourceWithLabel("printer-1", "printer");
        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(
                new CpsFlowDefinition("lock(resource: 'printer-1', onReleaseDelay: 600) { echo 'inside' }", true));
        WorkflowRun b = j.buildAndAssertSuccess(p);
        LockableResource resource = lrm.fromName("printer-1");
        assertThat(resource.isReleaseDelayed(), is(true));

        // same release delay info on the detail page's status line and in the main table
        for (String url : new String[] {"lockable-resources/resource/printer-1/", "lockable-resources/"}) {
            HtmlPage page = as("reader").goTo(url);
            DomElement delay = page.querySelector(".lr-release-delay");
            assertThat(url, delay, notNullValue());
            // textContent: the table cell is not "displayed" for HtmlUnit, so asNormalizedText() is empty there
            String text = delay.getTextContent().replaceAll("\\s+", " ").trim();
            assertThat(url, text, startsWith("release delay until "));
            assertThat(url, text.length() > "release delay until ".length(), is(true));
        }
        HtmlPage detail = as("admin").goTo("lockable-resources/resource/printer-1/");
        assertThat(detail.querySelector(".lr-resource-detail__status").getTextContent(), is("Locked"));
        // the build that ended keeps holding the resource during the delay
        assertThat(detail.getAnchorByText(b.getFullDisplayName()), notNullValue());

        lrm.unlockResources(List.of(resource));
        detail = as("reader").goTo("lockable-resources/resource/printer-1/");
        assertThat(detail.querySelector(".lr-release-delay"), nullValue());
        assertThat(detail.querySelector(".lr-resource-detail__status").getTextContent(), is("Free"));
    }

    @Test
    void nameIsUrlEncodedAndUserInputEscaped() throws Exception {
        String name = "lab printer #2 & co";
        LockableResourcesManager.get().createResource(name);
        LockableResource r = LockableResourcesManager.get().fromName(name);
        r.setDescription("<img src=x onerror=alert(1)>");
        r.setLabels("<b>bold</b>");

        JenkinsRule.WebClient wc = as("reader");
        HtmlPage main = wc.goTo("lockable-resources/");
        HtmlPage detail = follow(wc, main.getAnchorByHref("resource/lab%20printer%20%232%20&%20co/"));

        assertThat(
                ((DomElement) detail.querySelector(".lr-resource-detail")).getAttribute("data-resource-name"),
                is(name));
        String html = detail.getWebResponse().getContentAsString();
        assertThat(html, not(containsString("<img src=x")));
        assertThat(html, not(containsString("<b>bold</b>")));
        assertThat(detail.asNormalizedText(), containsString("<img src=x onerror=alert(1)>"));
    }
}
