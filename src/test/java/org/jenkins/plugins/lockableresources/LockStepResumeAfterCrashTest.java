package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Result;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/**
 * The resources are saved with a short delay, while a build is saved as soon as its lock body starts. When
 * Jenkins stops without a clean shutdown in that window, the saved resources do not know the hold of the lock
 * block, or even an ephemeral resource created by the lock. The resumed build must get its hold back, so that
 * no other build takes the resource while the resumed build is still inside its lock block.
 */
class LockStepResumeAfterCrashTest {

    private static final String RESTORED = "did not list this lock block after the restart";

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @BeforeEach
    void enableSave() {
        // other tests in the same JVM may disable saving; these tests need the saved resources
        System.clearProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE);
    }

    private Path managerXml() {
        return new File(sessions.getHome(), LockableResourcesManager.class.getName() + ".xml").toPath();
    }

    private static void waitUntil(Callable<Boolean> condition, String message) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        while (!condition.call()) {
            assertTrue(System.currentTimeMillis() < deadline, message);
            Thread.sleep(100);
        }
    }

    /** Waits until the saved resources contain all {@code markers}, and returns the saved file. */
    private String savedWith(String... markers) throws Exception {
        LockableResourcesManager.get().save();
        Path xml = managerXml();
        waitUntil(
                () -> {
                    if (!Files.exists(xml)) {
                        return false;
                    }
                    String saved = Files.readString(xml, StandardCharsets.UTF_8);
                    for (String marker : markers) {
                        if (!saved.contains(marker)) {
                            return false;
                        }
                    }
                    return true;
                },
                "the resources were not saved");
        return Files.readString(xml, StandardCharsets.UTF_8);
    }

    /** Saves a declared resource and returns the saved file, as it is before any lock is taken. */
    private String savedBeforeLock() throws Exception {
        LockableResourcesManager.get().createResource("unrelated");
        return savedWith("unrelated");
    }

    /** Returns the saved resources without the resource {@code name}. */
    private static String withoutResource(String saved, String name) {
        String end = "</org.jenkins.plugins.lockableresources.LockableResource>";
        int at = saved.indexOf("<name>" + name + "</name>");
        assertTrue(at > 0, "resource " + name + " is not saved");
        int from = saved.lastIndexOf("<org.jenkins.plugins.lockableresources.LockableResource", at);
        int to = saved.indexOf(end, at) + end.length();
        return saved.substring(0, from) + saved.substring(to);
    }

    private static LockableResource waitForResource(String name) throws Exception {
        waitUntil(
                () -> LockableResourcesManager.get().fromName(name) != null,
                "the resource of the resumed lock block is missing: " + name);
        return LockableResourcesManager.get().fromName(name);
    }

    @Test
    @Issue("588")
    void ephemeralResourceIsRecreatedForTheResumedLockBlock() throws Throwable {
        AtomicReference<String> beforeLock = new AtomicReference<>();
        sessions.then(j -> {
            beforeLock.set(savedBeforeLock());
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock('gitcache-shared') {
                      semaphore 'inside'
                    }
                    echo 'Finish'""", true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("inside/1", b1);
            assertTrue(
                    LockableResourcesManager.get().fromName("gitcache-shared").isEphemeral());
        });

        // Jenkins stopped before the resources were saved again: the file still has the state from before the lock.
        Files.writeString(managerXml(), beforeLock.get(), StandardCharsets.UTF_8);

        sessions.then(j -> {
            WorkflowJob p = j.jenkins.getItemByFullName("p", WorkflowJob.class);
            WorkflowRun b1 = p.getBuildByNumber(1);
            LockableResource resource = waitForResource("gitcache-shared");
            assertTrue(resource.isEphemeral());
            assertEquals(b1, resource.getBuild());
            j.waitForMessage("Resources [gitcache-shared] " + RESTORED, b1);

            // another build must wait for the resumed build
            WorkflowJob q = j.jenkins.createProject(WorkflowJob.class, "q");
            q.setDefinition(new CpsFlowDefinition("lock('gitcache-shared') { echo 'q inside' }", true));
            WorkflowRun b2 = q.scheduleBuild2(0).waitForStart();
            j.waitForMessage("[gitcache-shared] is locked by build " + b1.getFullDisplayName(), b2);
            assertFalse(b2.getLog().contains("q inside"));

            SemaphoreStep.success("inside/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b1));
            j.assertBuildStatusSuccess(j.waitForCompletion(b2));
            j.assertLogContains("q inside", b2);
            // still ephemeral: removed once nobody uses it
            assertNull(LockableResourcesManager.get().fromName("gitcache-shared"));
        });
    }

    @Test
    @Issue("588")
    void queuedRequestDoesNotTakeTheRecreatedResource() throws Throwable {
        AtomicReference<String> saved = new AtomicReference<>();
        sessions.then(j -> {
            LockableResourcesManager.get().createResource("held");
            LockableResourcesManager.get().fromName("held").setEphemeral(false);
            WorkflowJob h = j.jenkins.createProject(WorkflowJob.class, "h");
            h.setDefinition(new CpsFlowDefinition("lock('held') { semaphore 'h' }", true));
            WorkflowRun hb = h.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("h/1", hb);
            WorkflowJob a = j.jenkins.createProject(WorkflowJob.class, "a");
            a.setDefinition(new CpsFlowDefinition("lock('x') { semaphore 'a' }", true));
            WorkflowRun ab = a.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("a/1", ab);
            // q waits, and it would take x as soon as x is free
            WorkflowJob q = j.jenkins.createProject(WorkflowJob.class, "q");
            q.setDefinition(
                    new CpsFlowDefinition("lock(candidates: ['x', 'held'], quantity: 1) { echo 'q inside' }", true));
            WorkflowRun qb = q.scheduleBuild2(0).waitForStart();
            waitUntil(
                    () -> LockableResourcesManager.get().getCurrentQueuedContext().stream()
                            .anyMatch(c -> qb.equals(c.getBuild())),
                    "q is not queued");
            saved.set(savedWith("<name>x</name>", "<queuedContexts>", "<job>q</job>"));
        });

        // Jenkins stopped after q was queued, but before the saved resources knew x.
        Files.writeString(managerXml(), withoutResource(saved.get(), "x"), StandardCharsets.UTF_8);

        sessions.then(j -> {
            WorkflowRun hb = j.jenkins.getItemByFullName("h", WorkflowJob.class).getBuildByNumber(1);
            WorkflowRun ab = j.jenkins.getItemByFullName("a", WorkflowJob.class).getBuildByNumber(1);
            WorkflowRun qb = j.jenkins.getItemByFullName("q", WorkflowJob.class).getBuildByNumber(1);
            LockableResource x = waitForResource("x");
            waitUntil(x::isLocked, "x is not locked");
            assertEquals(ab, x.getBuild(), "the resumed block of a must hold x");
            j.waitForMessage("Resources [x] " + RESTORED, ab);
            assertFalse(qb.getLog().contains("q inside"));

            SemaphoreStep.success("a/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(ab));
            // x is ephemeral and gone now, and candidates with a quantity pick existing resources only
            assertNull(LockableResourcesManager.get().fromName("x"));
            SemaphoreStep.success("h/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(hb));
            j.assertBuildStatusSuccess(j.waitForCompletion(qb));
            j.assertLogContains("q inside", qb);
        });
    }

    @Test
    @Issue("588")
    void allResumedReadBlocksHoldTheResource() throws Throwable {
        AtomicReference<String> beforeLock = new AtomicReference<>();
        sessions.then(j -> {
            beforeLock.set(savedBeforeLock());
            for (String job : new String[] {"r1", "r2"}) {
                WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, job);
                p.setDefinition(
                        new CpsFlowDefinition("lock(resource: 'x', access: 'READ') { semaphore '" + job + "' }", true));
                WorkflowRun b = p.scheduleBuild2(0).waitForStart();
                SemaphoreStep.waitForStart(job + "/1", b);
            }
            assertEquals(2, LockableResourcesManager.get().fromName("x").getReadHolderCount());
        });

        Files.writeString(managerXml(), beforeLock.get(), StandardCharsets.UTF_8);

        sessions.then(j -> {
            WorkflowRun r1 =
                    j.jenkins.getItemByFullName("r1", WorkflowJob.class).getBuildByNumber(1);
            WorkflowRun r2 =
                    j.jenkins.getItemByFullName("r2", WorkflowJob.class).getBuildByNumber(1);
            LockableResource x = waitForResource("x");
            waitUntil(() -> x.getReadHolderCount() == 2, "both resumed READ blocks must hold x");
            assertTrue(x.isReadLocked());

            // a writer waits until the last reader has left
            WorkflowJob w = j.jenkins.createProject(WorkflowJob.class, "w");
            w.setDefinition(new CpsFlowDefinition("lock('x') { echo 'w inside' }", true));
            WorkflowRun wb = w.scheduleBuild2(0).waitForStart();
            j.waitForMessage("[x] is read-locked", wb);
            SemaphoreStep.success("r1/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(r1));
            assertEquals(1, LockableResourcesManager.get().fromName("x").getReadHolderCount());
            assertFalse(wb.getLog().contains("w inside"));
            SemaphoreStep.success("r2/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(r2));
            j.assertBuildStatusSuccess(j.waitForCompletion(wb));
            j.assertLogContains("w inside", wb);
        });
    }

    @Test
    @Issue("588")
    void nestedShareBlocksOfOneBuildKeepTheHold() throws Throwable {
        AtomicReference<String> beforeLock = new AtomicReference<>();
        sessions.then(j -> {
            beforeLock.set(savedBeforeLock());
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock('x') {
                      lock(resource: 'x', shareId: 's') { semaphore 'inner' }
                      semaphore 'outer'
                    }""", true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("inner/1", b);
            assertEquals(
                    2,
                    LockableResourcesManager.get()
                            .fromName("x")
                            .getShareHolders()
                            .size());
        });

        Files.writeString(managerXml(), beforeLock.get(), StandardCharsets.UTF_8);

        sessions.then(j -> {
            WorkflowRun b = j.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
            LockableResource x = waitForResource("x");
            waitUntil(() -> x.getShareHolders().size() == 2, "both resumed blocks must hold x");
            // the outer block is a plain one, whichever block resumed first
            assertNull(x.getShareId());

            SemaphoreStep.success("inner/1", null);
            SemaphoreStep.waitForStart("outer/1", b);
            LockableResource afterInner = LockableResourcesManager.get().fromName("x");
            assertNotNull(afterInner, "the outer block is still inside lock('x')");
            assertEquals(b, afterInner.getBuild());
            SemaphoreStep.success("outer/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b));
            assertNull(LockableResourcesManager.get().fromName("x"));
        });
    }

    @Test
    @Issue("588")
    void outerPlainBlockJoinsTheHoldOfItsInnerShareBlock() throws Throwable {
        AtomicReference<String> saved = new AtomicReference<>();
        sessions.then(j -> {
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock('x') {
                      lock(resource: 'x', shareId: 's') { semaphore 'inner' }
                      semaphore 'outer'
                    }""", true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("inner/1", b);
            saved.set(savedWith("<shareHolders>", "@5</string>"));
        });

        // As if the inner share block had taken x first: only its holder entry is saved, under its share id.
        String s = saved.get();
        int holders = s.indexOf("<shareHolders>");
        int from = s.indexOf("<string>", holders);
        int to = s.indexOf("</string>", from) + "</string>".length();
        String innerOnly = s.substring(0, from) + s.substring(to);
        innerOnly = innerOnly.replaceFirst("<shareHolders>", "<shareId>s</shareId><shareHolders>");
        Files.writeString(managerXml(), innerOnly, StandardCharsets.UTF_8);

        sessions.then(j -> {
            WorkflowRun b = j.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
            LockableResource x = waitForResource("x");
            waitUntil(() -> x.getShareHolders().size() == 2, "the outer block must hold x again");
            // the outer block is a plain one, so the hold is a plain one again
            assertNull(x.getShareId());
            assertEquals(b, x.getBuild());

            SemaphoreStep.success("inner/1", null);
            SemaphoreStep.waitForStart("outer/1", b);
            LockableResource afterInner = LockableResourcesManager.get().fromName("x");
            assertNotNull(afterInner, "the outer block is still inside lock('x')");
            assertEquals(b, afterInner.getBuild());
            SemaphoreStep.success("outer/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b));
            assertNull(LockableResourcesManager.get().fromName("x"));
        });
    }

    @Test
    @Issue("588")
    void holdWithoutHolderEntriesIsKeptWithoutWarning() throws Throwable {
        AtomicReference<String> saved = new AtomicReference<>();
        sessions.then(j -> {
            LockableResourcesManager.get().createResource("y");
            LockableResourcesManager.get().fromName("y").setEphemeral(false);
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock('y') {
                      lock('z') { semaphore 'inside' }
                    }""", true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("inside/1", b);
            saved.set(savedWith("<name>y</name>", "<name>z</name>", "<shareHolders>"));
        });

        // Holds recorded by versions before 1609 have no holder entries. z is missing, so the resumed build
        // writes a line for it, which shows that its lock blocks have resumed.
        String legacy = saved.get().replaceAll("(?s)<shareHolders>.*?</shareHolders>", "<shareHolders/>");
        Files.writeString(managerXml(), withoutResource(legacy, "z"), StandardCharsets.UTF_8);

        sessions.then(j -> {
            WorkflowRun b = j.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
            LockableResource y = LockableResourcesManager.get().fromName("y");
            assertEquals(b, y.getBuild());
            assertFalse(y.hasShareHolders());
            j.waitForMessage("Resources [z] " + RESTORED, b);

            WorkflowJob q = j.jenkins.createProject(WorkflowJob.class, "q");
            q.setDefinition(new CpsFlowDefinition("lock('y') { echo 'q inside' }", true));
            WorkflowRun qb = q.scheduleBuild2(0).waitForStart();
            j.waitForMessage("[y] is locked by build " + b.getFullDisplayName(), qb);

            SemaphoreStep.success("inside/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b));
            j.assertLogNotContains("although this lock block already held it", b);
            j.assertBuildStatusSuccess(j.waitForCompletion(qb));
            j.assertLogContains("q inside", qb);
        });
    }

    @Test
    @Issue("588")
    void waitingLockBlockDoesNotCreateResourcesOnResume() throws Throwable {
        AtomicReference<String> beforeLock = new AtomicReference<>();
        sessions.then(j -> {
            beforeLock.set(savedBeforeLock());
            WorkflowJob holder = j.jenkins.createProject(WorkflowJob.class, "holder");
            holder.setDefinition(new CpsFlowDefinition("lock('held') { semaphore 'holder' }", true));
            WorkflowJob waiter = j.jenkins.createProject(WorkflowJob.class, "waiter");
            waiter.setDefinition(new CpsFlowDefinition(
                    "lock(resource: 'fresh', extra: [[resource: 'held']]) { echo 'waiter inside' }", true));
            WorkflowRun h = holder.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("holder/1", h);
            WorkflowRun w = waiter.scheduleBuild2(0).waitForStart();
            j.waitForMessage("[held] is locked by build " + h.getFullDisplayName(), w);
        });

        // Jenkins stopped before the resources and the queue were saved again.
        Files.writeString(managerXml(), beforeLock.get(), StandardCharsets.UTF_8);

        sessions.then(j -> {
            WorkflowRun h =
                    j.jenkins.getItemByFullName("holder", WorkflowJob.class).getBuildByNumber(1);
            WorkflowRun w =
                    j.jenkins.getItemByFullName("waiter", WorkflowJob.class).getBuildByNumber(1);
            LockableResource held = waitForResource("held");
            assertEquals(h, held.getBuild());
            j.waitForMessage("Resuming build", w);
            // A waiting block writes nothing when it resumes, so there is no event to wait for. The steps of the
            // waiting build resume right after its program is loaded; 3 seconds leave ample time for that. Without
            // the check for a running body, this assertion fails (the waiting build creates 'fresh').
            Thread.sleep(3000);
            assertNull(LockableResourcesManager.get().fromName("fresh"));
            assertFalse(w.getLog().contains(RESTORED));

            SemaphoreStep.success("holder/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(h));
            // the waiting build lost its place in the queue with the unsaved state, so stop it
            w.doKill();
            j.assertBuildStatus(Result.ABORTED, j.waitForCompletion(w));
            assertFalse(w.getLog().contains("waiter inside"));
        });
    }
}
