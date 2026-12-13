package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import hudson.ExtensionList;
import hudson.XmlFile;
import hudson.model.Result;
import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import jenkins.model.Jenkins;
import org.jenkins.plugins.lockableresources.queue.LockWaitTimeoutPeriodicWork;
import org.jenkins.plugins.lockableresources.remote.RemoteServerFixture;
import org.jenkinsci.plugins.structs.describable.DescribableModel;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/** Tests for the lock step options onReleaseDelay / onCancelDelay (issue #622). */
class LockStepReleaseDelayTest extends LockStepTestBase {

    /** Upper bound for waiting on a release; far above the delays used here. */
    private static final long WAIT_TIMEOUT_MS = 60_000L;

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @Test
    void releaseDelayKeepsResourceLockedThenFreesIt() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            createDeclaredResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock(resource: 'resource1', onReleaseDelay: 5) {
                      echo 'inside lock'
                    }
                    echo 'after lock'
                    semaphore 'after-lock'
                    """, true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();

            // the pipeline continues right away, while the resource is still locked
            SemaphoreStep.waitForStart("after-lock/1", b1);
            j.assertLogContains("after lock", b1);
            j.assertLogContains("Lock on resource [Resource: resource1] will be released in 5 seconds", b1);
            LockableResource resource = lrm.fromName("resource1");
            assertTrue(resource.isLocked());
            assertTrue(resource.isReleaseDelayed());
            assertNotNull(resource.getReleaseDelayedUntil());
            assertEquals(b1, resource.getBuild());
            final long releaseAt = resource.getReleaseAt();

            // the build ends; onCompleted must not release the resource early
            SemaphoreStep.success("after-lock/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b1));
            if (System.currentTimeMillis() < releaseAt) {
                assertTrue(resource.isLocked(), "still in release delay after the build ended");
                assertTrue(resource.isReleaseDelayed());
            }

            waitUntilFree("resource1");
            assertTrue(System.currentTimeMillis() >= releaseAt, "released before the delay was over");
            assertFalse(resource.isReleaseDelayed());
            assertNull(resource.getBuild());
        });
    }

    @Test
    void waitingBuildGetsResourceOnlyAfterDelay() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            createDeclaredResource("resource1");
            WorkflowJob p1 = j.jenkins.createProject(WorkflowJob.class, "p1");
            p1.setDefinition(new CpsFlowDefinition("""
                    lock(resource: 'resource1', onReleaseDelay: 5) {
                      semaphore 'inside-lock'
                    }
                    """, true));
            WorkflowJob p2 = j.jenkins.createProject(WorkflowJob.class, "p2");
            p2.setDefinition(new CpsFlowDefinition("""
                    lock('resource1') {
                      echo 'p2 got the lock'
                    }
                    """, true));

            WorkflowRun b1 = p1.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("inside-lock/1", b1);
            WorkflowRun b2 = p2.scheduleBuild2(0).waitForStart();
            j.waitForMessage("[Resource: resource1] is not free, waiting for execution ...", b2);

            SemaphoreStep.success("inside-lock/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b1));
            LockableResource resource = lrm.fromName("resource1");
            final long releaseAt = resource.getReleaseAt();
            assertTrue(releaseAt > 0, "b1 keeps the resource for its release delay");
            if (System.currentTimeMillis() < releaseAt) {
                j.assertLogNotContains("p2 got the lock", b2);
                isPaused(b2, 1, 1);
            }

            j.assertBuildStatusSuccess(j.waitForCompletion(b2));
            j.assertLogContains("p2 got the lock", b2);
            assertTrue(System.currentTimeMillis() >= releaseAt, "b2 got the lock before the delay was over");
            waitUntilFree("resource1");
        });
    }

    @Test
    void disabledDuringDelayIsGivenToWaitingBuildOnlyOnceEnabled() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            createDeclaredResource("resource1");
            WorkflowJob p1 = j.jenkins.createProject(WorkflowJob.class, "p1");
            p1.setDefinition(new CpsFlowDefinition("""
                    lock(resource: 'resource1', onReleaseDelay: 5) {
                      semaphore 'inside-lock'
                    }
                    """, true));
            WorkflowJob p2 = j.jenkins.createProject(WorkflowJob.class, "p2");
            p2.setDefinition(new CpsFlowDefinition("""
                    lock('resource1') {
                      echo 'p2 got the lock'
                    }
                    """, true));

            WorkflowRun b1 = p1.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("inside-lock/1", b1);
            WorkflowRun b2 = p2.scheduleBuild2(0).waitForStart();
            j.waitForMessage("[Resource: resource1] is not free, waiting for execution ...", b2);

            SemaphoreStep.success("inside-lock/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b1));
            LockableResource resource = lrm.fromName("resource1");
            final long releaseAt = resource.getReleaseAt();
            assertTrue(releaseAt > 0, "b1 keeps the resource for its release delay");

            // disable the resource while b1 is still in its release delay
            lrm.setDisabledCause(resource, "maintenance");
            assertTrue(resource.isDisabled());
            if (System.currentTimeMillis() < releaseAt) {
                // disabling does not end the delay: b1 keeps the resource and b2 keeps waiting
                assertTrue(resource.isLocked());
                assertTrue(resource.isReleaseDelayed());
                assertEquals(b1, resource.getBuild());
                j.assertLogNotContains("p2 got the lock", b2);
                isPaused(b2, 1, 1);
            }

            // the delay ends: the resource is freed, but it is disabled, so b2 must not get it
            waitUntilFree("resource1");
            assertTrue(System.currentTimeMillis() >= releaseAt, "released before the delay was over");
            assertFalse(resource.isReleaseDelayed());
            assertNull(resource.getBuild());
            assertTrue(resource.isDisabled());
            Thread.sleep(500); // let the queue processing after the release settle
            j.assertLogNotContains("p2 got the lock", b2);
            isPaused(b2, 1, 1);

            // enabling the resource again lets the waiting build take it
            assertTrue(lrm.setDisabledCause(resource, null), "resource has been enabled");
            j.assertBuildStatusSuccess(j.waitForCompletion(b2));
            j.assertLogContains("p2 got the lock", b2);
            waitUntilFree("resource1");
        });
    }

    @Test
    void abortUsesOnCancelDelay() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            createDeclaredResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock(resource: 'resource1', onReleaseDelay: 300, onCancelDelay: 3) {
                      semaphore 'inside-lock'
                    }
                    """, true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("inside-lock/1", b1);

            final long beforeAbort = System.currentTimeMillis();
            b1.getExecutor().interrupt();
            j.assertBuildStatus(Result.ABORTED, j.waitForCompletion(b1));
            j.assertLogContains("Lock on resource [Resource: resource1] will be released in 3 seconds", b1);

            LockableResource resource = lrm.fromName("resource1");
            final long releaseAt = resource.getReleaseAt();
            if (releaseAt > 0) {
                // the 3 seconds onCancelDelay is used, not the 300 seconds onReleaseDelay
                assertTrue(releaseAt <= System.currentTimeMillis() + 3_000L, "uses onCancelDelay");
                assertTrue(releaseAt >= beforeAbort + 3_000L, "starts the delay when the body ends");
            }
            waitUntilFree("resource1");
        });
    }

    @Test
    void abortWithoutCancelDelayReleasesImmediately() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            createDeclaredResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock(resource: 'resource1', onReleaseDelay: 300) {
                      semaphore 'inside-lock'
                    }
                    """, true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("inside-lock/1", b1);

            b1.getExecutor().interrupt();
            j.assertBuildStatus(Result.ABORTED, j.waitForCompletion(b1));
            j.assertLogContains("Lock released on resource [Resource: resource1]", b1);

            LockableResource resource = lrm.fromName("resource1");
            assertFalse(resource.isReleaseDelayed());
            assertFalse(resource.isLocked());
        });
    }

    @Test
    void failureUsesOnReleaseDelayAndManualUnlockEndsIt() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            createDeclaredResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock(resource: 'resource1', onReleaseDelay: 300, onCancelDelay: 1) {
                      error 'boom'
                    }
                    """, true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(b1));
            j.assertLogContains("Lock on resource [Resource: resource1] will be released in 300 seconds", b1);

            LockableResource resource = lrm.fromName("resource1");
            assertTrue(resource.isLocked());
            assertTrue(resource.isReleaseDelayed());

            // the unlock button on the resources page ends the delay right away
            lrm.unlockResources(Collections.singletonList(resource));
            assertFalse(resource.isReleaseDelayed());
            assertFalse(resource.isLocked());
        });
    }

    @Test
    void zeroDelayBehavesLikeToday() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            createDeclaredResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock(resource: 'resource1', onReleaseDelay: 0, onCancelDelay: 0) {
                      echo 'inside lock'
                    }
                    semaphore 'after-lock'
                    """, true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("after-lock/1", b1);
            j.assertLogContains("Lock released on resource [Resource: resource1]", b1);

            LockableResource resource = lrm.fromName("resource1");
            assertFalse(resource.isReleaseDelayed());
            assertFalse(resource.isLocked());

            SemaphoreStep.success("after-lock/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        });
    }

    @Test
    void snippetOmitsDefaultDelays() throws Throwable {
        sessions.then(j -> {
            LockStep step = new LockStep("resource1");
            step.setOnReleaseDelay(5);
            Map<String, ?> args = DescribableModel.uninstantiate2_(step).getArguments();
            assertEquals(5L, ((Number) args.get("onReleaseDelay")).longValue());
            assertFalse(args.containsKey("onCancelDelay"), "default 0 is not written");

            step.setOnCancelDelay(-3);
            assertEquals(0, step.onCancelDelay, "negative delays are treated as 0");
        });
    }

    @Test
    void failFastBranchFailureUsesOnCancelDelayAcrossRestart() throws Throwable {
        // shared between the two sessions; they run in the same JVM
        final AtomicLong releaseAt = new AtomicLong();
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            createDeclaredResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock(resource: 'resource1', onReleaseDelay: 30, onCancelDelay: 300) {
                      parallel failFast: true,
                        long_test: { semaphore 'long-test' },
                        failing_test: { semaphore 'failing-test'; error 'simulated test failure' }
                    }
                    """, true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("long-test/1", b1);
            SemaphoreStep.waitForStart("failing-test/1", b1);

            final long beforeFailure = System.currentTimeMillis();
            SemaphoreStep.success("failing-test/1", null);
            j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(b1));
            j.assertLogContains("Lock on resource [Resource: resource1] will be released in 300 seconds", b1);

            LockableResource resource = lrm.fromName("resource1");
            assertTrue(resource.isReleaseDelayed());
            assertTrue(resource.getReleaseAt() >= beforeFailure + 300_000L, "uses onCancelDelay");
            releaseAt.set(resource.getReleaseAt());
        });

        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            LockableResource resource = lrm.fromName("resource1");
            assertNotNull(resource);
            // the onCancelDelay deadline is the one that was saved
            assertTrue(resource.isReleaseDelayed());
            assertEquals(releaseAt.get(), resource.getReleaseAt());

            lrm.unlockResources(Collections.singletonList(resource));
            assertFalse(resource.isLocked());
        });
    }

    @Test
    void parallelFailureWithoutFailFastUsesOnReleaseDelay() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            createDeclaredResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock(resource: 'resource1', onReleaseDelay: 300, onCancelDelay: 30) {
                      parallel passing_test: { semaphore 'passing-test' },
                        failing_test: { error 'simulated test failure' }
                    }
                    """, true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("passing-test/1", b1);
            SemaphoreStep.success("passing-test/1", null);
            j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(b1));
            j.assertLogContains("Lock on resource [Resource: resource1] will be released in 300 seconds", b1);

            LockableResource resource = lrm.fromName("resource1");
            assertTrue(resource.isReleaseDelayed());
            lrm.unlockResources(Collections.singletonList(resource));
            assertFalse(resource.isLocked());
        });
    }

    @Test
    void restartDuringDelayStillReleases() throws Throwable {
        // shared between the two sessions; they run in the same JVM
        final AtomicLong releaseAt = new AtomicLong();
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            createDeclaredResource("resource1");
            WorkflowJob p1 = j.jenkins.createProject(WorkflowJob.class, "p1");
            p1.setDefinition(new CpsFlowDefinition("""
                    lock(resource: 'resource1', onReleaseDelay: 15) {
                      echo 'inside lock'
                    }
                    """, true));
            WorkflowJob p2 = j.jenkins.createProject(WorkflowJob.class, "p2");
            p2.setDefinition(new CpsFlowDefinition("""
                    lock('resource1') {
                      echo 'p2 got the lock'
                    }
                    """, true));

            WorkflowRun b1 = p1.scheduleBuild2(0).waitForStart();
            j.assertBuildStatusSuccess(j.waitForCompletion(b1));
            LockableResource resource = lrm.fromName("resource1");
            assertTrue(resource.isReleaseDelayed());
            releaseAt.set(resource.getReleaseAt());

            WorkflowRun b2 = p2.scheduleBuild2(0).waitForStart();
            j.waitForMessage("[Resource: resource1] is not free, waiting for execution ...", b2);
        });

        sessions.then(j -> {
            WorkflowJob p2 = j.jenkins.getItemByFullName("p2", WorkflowJob.class);
            WorkflowRun b2 = p2.getBuildByNumber(1);
            LockableResource resource = LockableResourcesManager.get().fromName("resource1");
            assertNotNull(resource);
            if (System.currentTimeMillis() < releaseAt.get()) {
                // the pending release was persisted and FreeDeadJobs did not free it as a dead build
                assertTrue(resource.isReleaseDelayed());
                assertEquals(releaseAt.get(), resource.getReleaseAt());
                j.assertLogNotContains("p2 got the lock", b2);
            }

            j.assertBuildStatusSuccess(j.waitForCompletion(b2));
            j.assertLogContains("p2 got the lock", b2);
            assertTrue(System.currentTimeMillis() >= releaseAt.get(), "released before the delay was over");
            waitUntilFree("resource1");
        });
    }

    @Test
    void sharedHoldStartsDelayOnlyWhenLastHolderLeaves() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            createDeclaredResource("resource1");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    parallel(
                      a: { lock(resource: 'resource1', shareId: 'suite', onReleaseDelay: 300) { semaphore 'a' } },
                      b: { lock(resource: 'resource1', shareId: 'suite', onReleaseDelay: 5) { semaphore 'b' } }
                    )
                    semaphore 'after'
                    """, true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("a/1", b1);
            SemaphoreStep.waitForStart("b/1", b1);
            LockableResource resource = lrm.fromName("resource1");
            assertEquals(2, resource.getShareHolders().size(), "both branches hold the resource");

            // branch a leaves while branch b still holds the resource: no delay starts
            SemaphoreStep.success("a/1", null);
            j.waitForMessage("Lock released on resource [Resource: resource1, Share id: suite]", b1);
            assertTrue(resource.isLocked());
            assertFalse(resource.isReleaseDelayed(), "a holder left while another remains");
            assertEquals(0, resource.getReleaseAt());
            assertEquals(1, resource.getShareHolders().size());
            j.assertLogNotContains("will be released in", b1);

            // branch b is the last holder: its own delay starts now
            SemaphoreStep.success("b/1", null);
            SemaphoreStep.waitForStart("after/1", b1);
            j.assertLogContains(
                    "Lock on resource [Resource: resource1, Share id: suite] will be released in 5 seconds", b1);
            j.assertLogNotContains("will be released in 300 seconds", b1);
            assertTrue(resource.isLocked());
            assertTrue(resource.isReleaseDelayed());
            assertFalse(resource.hasShareHolders());
            assertEquals(b1, resource.getBuild());
            final long releaseAt = resource.getReleaseAt();

            SemaphoreStep.success("after/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b1));
            waitUntilFree("resource1");
            assertTrue(System.currentTimeMillis() >= releaseAt, "released before the delay was over");
            assertFalse(resource.isReleaseDelayed());
        });
    }

    @Test
    void loadedConfigWithPersistedDelayKeepsSafetyNetActive() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            createDeclaredResource("resource1");
            createDeclaredResource("resource2");
            // a delay that ended while Jenkins was down, persisted on the resource; nothing in this
            // instance started it, as if resumeDelayedReleases() had returned early
            synchronized (LockableResourcesManager.syncResources) {
                lrm.fromName("resource1").setReleaseAt(System.currentTimeMillis() - 1_000L);
            }
            writeConfigNow(lrm);
            assertFalse(lrm.isReleaseDelayPending(), "nothing has set the flag yet");

            lrm.load();
            assertTrue(lrm.isReleaseDelayPending(), "load() sees the persisted release delay");
            LockableResource resource = lrm.fromName("resource1");
            assertTrue(resource.isReleaseDelayed());
            assertTrue(resource.isLocked());

            // the periodic safety net now releases it
            ExtensionList.lookupSingleton(LockWaitTimeoutPeriodicWork.class).run();
            assertFalse(resource.isReleaseDelayed());
            assertFalse(resource.isLocked());
            assertFalse(lrm.isReleaseDelayPending(), "recomputed once nothing is pending");

            // without any persisted delay, load() leaves the flag off
            writeConfigNow(lrm);
            lrm.load();
            assertFalse(lrm.isReleaseDelayPending());
        });
    }

    @Test
    void remoteLockWithDelayFailsBeforeContactingTheServer() throws Throwable {
        sessions.then(j -> {
            RemoteServerFixture remote = new RemoteServerFixture();
            remote.start();
            try {
                LockableResourcesManager lrm = LockableResourcesManager.get();
                lrm.setRemotes(List.of(new RemoteConnection("server-a", remote.baseUrl(), "")));
                lrm.setClientId("client-jenkins-a");
                WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
                for (String delay : List.of("onReleaseDelay: 5", "onCancelDelay: 5")) {
                    p.setDefinition(new CpsFlowDefinition("""
                            lock(resource: 'remote-resource', serverId: 'server-a', %s) {
                              echo 'inside lock'
                            }
                            """.formatted(delay), true));
                    WorkflowRun b = j.assertBuildStatus(Result.FAILURE, p.scheduleBuild2(0));
                    j.assertLogContains("onReleaseDelay and onCancelDelay are not supported for remote locks", b);
                    j.assertLogNotContains("inside lock", b);
                }
                assertEquals(0, remote.acquireRequests.get(), "nothing was sent to the remote server");
                assertEquals(0, remote.statusRequests.get());
                assertEquals(0, remote.releaseRequests.get());
            } finally {
                remote.stop();
            }
        });
    }

    /** Writes the manager config right away; {@code save()} may only schedule an asynchronous write. */
    private static void writeConfigNow(LockableResourcesManager lrm) throws IOException {
        new XmlFile(new File(Jenkins.get().getRootDir(), lrm.getId() + ".xml")).write(lrm);
    }

    /** A configured (not ephemeral) resource, so it still exists after it is released. */
    private static void createDeclaredResource(String resourceName) {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResource(resourceName);
        lrm.fromName(resourceName).setEphemeral(false);
    }

    private static void waitUntilFree(String resourceName) throws InterruptedException {
        final long deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS;
        LockableResource resource = LockableResourcesManager.get().fromName(resourceName);
        assertNotNull(resource);
        while (resource.isLocked()) {
            if (System.currentTimeMillis() > deadline) {
                fail("resource " + resourceName + " is still locked after " + WAIT_TIMEOUT_MS + "ms");
            }
            Thread.sleep(100);
        }
    }
}
