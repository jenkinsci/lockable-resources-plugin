package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Result;
import java.util.List;
import java.util.Map;
import org.jenkins.plugins.lockableresources.actions.LockedResourcesBuildAction;
import org.jenkins.plugins.lockableresources.remote.RemoteServerFixture;
import org.jenkinsci.plugins.structs.describable.DescribableModel;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** unlock(resource: ...) releases a resource before the lock block that took it ends. */
@WithJenkins
class UnlockStepTest extends LockStepTestBase {

    private static void declare(String... names) {
        for (String name : names) {
            LockableResourcesManager.get().createResourceWithLabel(name, "unlock-test");
        }
    }

    private static LockableResource res(String name) {
        return LockableResourcesManager.get().fromName(name);
    }

    /** Waits until build #1 of {@code p} has started. */
    private static WorkflowRun firstBuild(WorkflowJob p) throws Exception {
        long deadline = System.currentTimeMillis() + 60_000;
        WorkflowRun b;
        while ((b = p.getBuildByNumber(1)) == null) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("no build of " + p.getFullName() + " was started");
            }
            Thread.sleep(100);
        }
        return b;
    }

    private static WorkflowJob job(JenkinsRule j, String name, String script) throws Exception {
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, name);
        p.setDefinition(new CpsFlowDefinition(script, true));
        return p;
    }

    @Issue("638")
    @Test
    void unlockReleasesOneResourceWhileTheOtherStaysLocked(JenkinsRule j) throws Exception {
        declare("main-app", "health-check");
        WorkflowJob main = job(j, "main", """
                lock(resource: 'main-app', extra: [[resource: 'health-check']]) {
                  semaphore 'before-unlock'
                  unlock(resource: 'health-check')
                  semaphore 'after-unlock'
                }
                """);
        WorkflowJob check = job(j, "check", """
                lock('health-check') {
                  echo 'health check got the lock'
                }
                """);

        WorkflowRun b1 = main.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("before-unlock/1", b1);
        WorkflowRun b2 = check.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[Resource: health-check] is not free, waiting for execution ...", b2);

        // the queued build gets the resource as soon as the unlock step runs
        SemaphoreStep.success("before-unlock/1", null);
        SemaphoreStep.waitForStart("after-unlock/1", b1);
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        j.assertLogContains("health check got the lock", b2);
        j.assertLogContains("Lock released early at", b1);
        assertEquals(b1, res("main-app").getBuild(), "main-app stays locked by the first build");
        assertTrue(res("main-app").isLocked());
        assertFalse(res("health-check").isLocked());
        assertTrue(
                LockedResourcesBuildAction.findAndInitAction(b1)
                        .getReadOnlyResourcesInUse()
                        .contains("main-app"),
                "main-app is still in use by the first build");

        SemaphoreStep.success("after-unlock/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        assertFalse(res("main-app").isLocked());
        assertFalse(res("health-check").isLocked());
    }

    @Issue("638")
    @Test
    void positionalFormAndExtraEntries(JenkinsRule j) throws Exception {
        declare("r1", "r2", "r3");
        WorkflowJob p = job(j, "p", """
                lock(resource: 'r1', extra: [[resource: 'r2'], [resource: 'r3']]) {
                  unlock 'r1'
                  unlock(resource: 'r2', extra: [[resource: 'r3']])
                  semaphore 'inside'
                }
                """);
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("inside/1", b);
        assertFalse(res("r1").isLocked());
        assertFalse(res("r2").isLocked());
        assertFalse(res("r3").isLocked());
        SemaphoreStep.success("inside/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
    }

    @Issue("638")
    @Test
    void blockEndDoesNotReleaseAResourceAnotherBuildTookMeanwhile(JenkinsRule j) throws Exception {
        declare("r1");
        WorkflowJob first = job(j, "first", """
                lock('r1') {
                  unlock(resource: 'r1')
                  semaphore 'first-inside'
                }
                """);
        WorkflowJob second = job(j, "second", """
                lock('r1') {
                  semaphore 'second-inside'
                }
                """);

        WorkflowRun b1 = first.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("first-inside/1", b1);
        WorkflowRun b2 = second.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("second-inside/1", b2);
        assertEquals(b2, res("r1").getBuild());

        // the first block ends while the second build holds r1
        SemaphoreStep.success("first-inside/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        assertEquals(b2, res("r1").getBuild(), "the end of the first block must not free r1");
        assertTrue(res("r1").isLocked());

        SemaphoreStep.success("second-inside/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        assertFalse(res("r1").isLocked());
    }

    @Issue("638")
    @Test
    void unlockInCatchOfParallelBranch(JenkinsRule j) throws Exception {
        declare("r1", "r2");
        WorkflowJob p = job(j, "p", """
                lock(resource: 'r1', extra: [[resource: 'r2']], variable: 'LOCKED') {
                  parallel(
                    foo: {
                      semaphore 'foo'
                    },
                    bar: {
                      try {
                        error 'bar failed'
                      } catch (err) {
                        for (name in env.LOCKED.split(',')) {
                          unlock(resource: name.trim())
                        }
                        echo 'all unlocked'
                      }
                    },
                    failFast: false
                  )
                }
                """);
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("foo/1", b);
        j.waitForMessage("all unlocked", b);
        assertFalse(res("r1").isLocked());
        assertFalse(res("r2").isLocked());

        SemaphoreStep.success("foo/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
    }

    @Issue("638")
    @Test
    void unlockOfResourceNotHeldOnlyLogs(JenkinsRule j) throws Exception {
        declare("mine", "other");
        WorkflowJob holder = job(j, "holder", """
                lock('other') {
                  semaphore 'holder'
                }
                """);
        WorkflowRun b1 = holder.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("holder/1", b1);

        WorkflowJob p = job(j, "p", """
                lock('mine') {
                  unlock(resource: 'other')
                  unlock(resource: 'missing')
                  echo 'still running'
                }
                """);
        WorkflowRun b2 = j.buildAndAssertSuccess(p);
        j.assertLogContains("Resource [other] is not locked by a lock block around this step, nothing to unlock", b2);
        j.assertLogContains("Resource [missing] is not locked by a lock block around this step, nothing to unlock", b2);
        j.assertLogContains("still running", b2);
        assertEquals(b1, res("other").getBuild(), "another build's lock is left alone");
        assertNull(res("missing"), "unlock does not create resources");

        SemaphoreStep.success("holder/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
    }

    @Issue("638")
    @Test
    void unlockAfterTheBlockLeavesAReleaseDelayAlone(JenkinsRule j) throws Exception {
        declare("r1");
        WorkflowJob p = job(j, "p", """
                lock(resource: 'r1', onReleaseDelay: 300) {
                  echo 'inside'
                }
                semaphore 'before'
                unlock(resource: 'r1')
                semaphore 'after'
                """);
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("before/1", b);
        assertTrue(res("r1").isReleaseDelayed(), "the block end started the release delay");
        long releaseAt = LockableResourcesManager.get().getPendingReleaseAt("r1", b);
        assertTrue(releaseAt > 0);

        SemaphoreStep.success("before/1", null);
        SemaphoreStep.waitForStart("after/1", b);
        j.assertLogContains("Resource [r1] is not locked by a lock block around this step, nothing to unlock", b);
        assertEquals(b, res("r1").getBuild(), "the release delay keeps r1 locked by the build");
        assertTrue(res("r1").isReleaseDelayed(), "unlock after the block does not end the release delay");
        assertEquals(releaseAt, LockableResourcesManager.get().getPendingReleaseAt("r1", b));
        SemaphoreStep.success("after/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
    }

    @Issue("638")
    @Test
    void unlockInAnotherParallelBranchLeavesTheLockAlone(JenkinsRule j) throws Exception {
        declare("x");
        WorkflowJob p = job(j, "p", """
                parallel(
                  a: { lock('x') { semaphore 'a' } },
                  b: { semaphore 'b0'; unlock 'x'; echo 'b done' }
                )
                """);
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("a/1", b);
        SemaphoreStep.success("b0/1", null);
        j.waitForMessage("b done", b);
        j.assertLogContains("Resource [x] is not locked by a lock block around this step, nothing to unlock", b);
        assertEquals(b, res("x").getBuild(), "branch a still holds x");
        assertEquals(1, res("x").getShareHolders().size());
        SemaphoreStep.success("a/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        assertFalse(res("x").isLocked());
    }

    @Issue("638")
    @Test
    void unlockLeavesAResourceANestedBlockInAnotherBranchAlsoHolds(JenkinsRule j) throws Exception {
        declare("x");
        WorkflowJob p = job(j, "p", """
                lock('x') {
                  parallel(
                    a: { lock(resource: 'x', shareId: 's') { semaphore 'a' } },
                    b: { semaphore 'b0'; unlock 'x'; echo 'b done' }
                  )
                }
                """);
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("a/1", b);
        assertEquals(2, res("x").getShareHolders().size());
        SemaphoreStep.success("b0/1", null);
        j.waitForMessage("b done", b);
        j.assertLogContains("Resource [x] is also held by another lock block of this build, nothing to unlock", b);
        assertEquals(2, res("x").getShareHolders().size(), "both blocks still hold x");
        assertTrue(res("x").isLocked());
        SemaphoreStep.success("a/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        assertFalse(res("x").isLocked());
    }

    @Issue("638")
    @Test
    void branchEndDoesNotReleaseWhatAnotherBranchTookAfterTheUnlock(JenkinsRule j) throws Exception {
        declare("x");
        WorkflowJob p = job(j, "p", """
                parallel(
                  a: { lock('x') { unlock 'x'; semaphore 'a' } },
                  b: { semaphore 'b0'; lock('x') { semaphore 'b' } }
                )
                """);
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("a/1", b);
        assertFalse(res("x").isLocked());
        SemaphoreStep.success("b0/1", null);
        SemaphoreStep.waitForStart("b/1", b);
        List<String> holdersOfB = res("x").getShareHolders();
        assertEquals(1, holdersOfB.size());

        SemaphoreStep.success("a/1", null);
        j.waitForMessage("Lock released on resource", b);
        assertTrue(res("x").isLocked(), "the end of branch a must not free the lock of branch b");
        assertEquals(holdersOfB, res("x").getShareHolders());

        SemaphoreStep.success("b/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        assertFalse(res("x").isLocked());
    }

    @Issue("638")
    @Test
    void unlockLeavesAHoldSharedWithAnotherBuildAlone(JenkinsRule j) throws Exception {
        declare("x");
        WorkflowJob child = job(j, "child", """
                lock(resource: 'x', shareId: 's') {
                  unlock 'x'
                  semaphore 'child'
                }
                """);
        WorkflowJob parent = job(j, "parent", """
                lock(resource: 'x', shareId: 's') {
                  build job: 'child', wait: false
                  semaphore 'parent'
                  unlock 'x'
                  echo 'parent unlocked'
                  semaphore 'parent-end'
                }
                """);
        WorkflowRun p = parent.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("parent/1", p);
        WorkflowRun c = firstBuild(child);
        SemaphoreStep.waitForStart("child/1", c);
        j.assertLogContains("Resource [x] is shared with another build, nothing to unlock", c);
        SemaphoreStep.success("parent/1", null);
        j.waitForMessage("parent unlocked", p);
        j.assertLogContains("Resource [x] is shared with another build, nothing to unlock", p);
        assertEquals(2, res("x").getShareHolders().size());
        assertTrue(res("x").isLocked());

        SemaphoreStep.success("child/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(c));
        SemaphoreStep.success("parent-end/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(p));
        assertFalse(res("x").isLocked());
    }

    @Issue("638")
    @Test
    void unlockLeavesAReadHoldSharedWithAnotherBuildAlone(JenkinsRule j) throws Exception {
        declare("x");
        WorkflowJob other = job(j, "other", """
                lock(resource: 'x', access: 'READ') {
                  semaphore 'other'
                }
                """);
        WorkflowJob p = job(j, "p", """
                lock(resource: 'x', access: 'READ') {
                  unlock 'x'
                  semaphore 'p'
                }
                """);
        WorkflowRun o = other.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("other/1", o);
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("p/1", b);
        j.assertLogContains("Resource [x] is shared with another build, nothing to unlock", b);
        assertTrue(res("x").isReadLocked());
        assertEquals(2, res("x").getReadHolderCount());

        SemaphoreStep.success("p/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        assertTrue(res("x").isReadLocked(), "the other reader still holds x");
        SemaphoreStep.success("other/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(o));
        assertFalse(res("x").isLocked());
    }

    @Issue("638")
    @Test
    void unlockReleasesAReadHoldOfThisBuildToAWaitingWriter(JenkinsRule j) throws Exception {
        declare("x");
        WorkflowJob reader = job(j, "reader", """
                lock(resource: 'x', access: 'READ') {
                  semaphore 'before-unlock'
                  unlock 'x'
                  semaphore 'after-unlock'
                }
                """);
        WorkflowJob writer = job(j, "writer", """
                lock('x') {
                  echo 'writer got the lock'
                }
                """);
        WorkflowRun r = reader.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("before-unlock/1", r);
        assertTrue(res("x").isReadLocked());
        WorkflowRun w = writer.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[Resource: x] is not free, waiting for execution ...", w);

        SemaphoreStep.success("before-unlock/1", null);
        SemaphoreStep.waitForStart("after-unlock/1", r);
        j.assertBuildStatusSuccess(j.waitForCompletion(w));
        j.assertLogContains("writer got the lock", w);
        j.assertLogContains("Lock released early at", r);
        assertFalse(res("x").isLocked());

        SemaphoreStep.success("after-unlock/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(r));
        assertFalse(res("x").isLocked());
    }

    @Issue("638")
    @Test
    void declarativeOptionsLock(JenkinsRule j) throws Exception {
        declare("main-app", "health-check");
        WorkflowJob p = job(j, "p", """
                pipeline {
                  agent none
                  options {
                    lock(resource: 'main-app', extra: [[resource: 'health-check']])
                  }
                  stages {
                    stage('deploy') {
                      steps {
                        unlock(resource: 'health-check')
                        semaphore 'deploy'
                      }
                    }
                  }
                }
                """);
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("deploy/1", b);
        j.assertLogContains("Lock released early at", b);
        assertFalse(res("health-check").isLocked());
        assertEquals(b, res("main-app").getBuild());
        SemaphoreStep.success("deploy/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        assertFalse(res("main-app").isLocked());
    }

    @Issue("638")
    @Test
    void blockEndLogsNoSecondReleaseForAnUnlockedResource(JenkinsRule j) throws Exception {
        declare("r1", "r2");
        WorkflowJob p = job(j, "p", """
                lock(resource: 'r1', extra: [[resource: 'r2']]) {
                  unlock 'r2'
                }
                """);
        WorkflowRun b = j.buildAndAssertSuccess(p);
        List<String> r2Steps = LockedResourcesBuildAction.findAndInitAction(b).getReadOnlyLogs().stream()
                .filter(l -> "r2".equals(l.getName()))
                .map(l -> l.getStep())
                .toList();
        assertEquals(List.of("try", "acquired", "unlocked"), r2Steps);
    }

    @Issue("638")
    @Test
    void unlockInsideARemoteLockFails(JenkinsRule j) throws Exception {
        RemoteServerFixture remote = new RemoteServerFixture();
        remote.start();
        try {
            LockableResourcesManager manager = LockableResourcesManager.get();
            manager.setRemotes(List.of(new RemoteConnection("server-a", remote.baseUrl(), "")));
            manager.setClientId("client-jenkins-a");
            WorkflowJob p = job(j, "p", """
                    lock(resource: 'remote-resource', serverId: 'server-a') {
                      unlock 'remote-resource'
                    }
                    """);
            WorkflowRun b = j.buildAndAssertStatus(Result.FAILURE, p);
            j.assertLogContains("The unlock step is not supported for remote locks", b);
        } finally {
            remote.stop();
        }
    }

    @Issue("638")
    @Test
    void unlockRemovesEphemeralResource(JenkinsRule j) throws Exception {
        WorkflowJob p = job(j, "p", """
                lock('ephemeral1') {
                  unlock(resource: 'ephemeral1')
                  semaphore 'inside'
                }
                """);
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("inside/1", b);
        assertNull(res("ephemeral1"), "an ephemeral resource is removed when it is unlocked");
        SemaphoreStep.success("inside/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
    }

    @Issue("638")
    @Test
    void unlockWithBodyFails(JenkinsRule j) throws Exception {
        declare("r1");
        WorkflowJob p = job(j, "p", """
                unlock(resource: 'r1') {
                  echo 'should not run'
                }
                """);
        WorkflowRun b = j.buildAndAssertStatus(Result.FAILURE, p);
        j.assertLogNotContains("should not run", b);
    }

    @Issue("638")
    @Test
    void unlockWithLabelInExtraFails(JenkinsRule j) throws Exception {
        declare("r1");
        WorkflowJob p = job(j, "p", """
                lock('r1') {
                  unlock(resource: 'r1', extra: [[label: 'unlock-test']])
                }
                """);
        WorkflowRun b = j.buildAndAssertStatus(Result.FAILURE, p);
        j.assertLogContains("The unlock step needs resource names", b);
    }

    @Issue("638")
    @Test
    void unlockIsRejectedInDelegatedRemoteMode(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().setForcedServerId("central");
        WorkflowJob p = job(j, "p", """
                unlock(resource: 'r1')
                """);
        WorkflowRun b = j.buildAndAssertStatus(Result.FAILURE, p);
        j.assertLogContains("The unlock step is not supported for remote locks", b);
    }

    @Issue("638")
    @Test
    void stepNamesAndModelRoundTrip(JenkinsRule j) throws Exception {
        UnlockStep step = new UnlockStep(" r1 ");
        step.setExtra(List.of(new LockStepResource("r2"), new LockStepResource("r1")));
        assertEquals(List.of("r1", "r2"), step.getResourceNames());
        assertEquals("Unlock: r1, r2", step.toString());
        assertThrows(IllegalArgumentException.class, () -> new UnlockStep(null).validate());

        DescribableModel<UnlockStep> model = DescribableModel.of(UnlockStep.class);
        UnlockStep fromModel = model.instantiate(Map.of("resource", "r1"));
        assertEquals("r1", fromModel.getResource());
        assertEquals(Map.of("resource", "r1"), model.uninstantiate2(fromModel).toMap());
    }

    @Issue("638")
    @Test
    void nestedEnclosingBlocksAndAnotherBuildTakesIt(JenkinsRule j) throws Exception {
        declare("x");
        WorkflowJob first = job(j, "first", """
                lock('x') {
                  lock(resource: 'x', shareId: 's') {
                    unlock 'x'
                    semaphore 'inner'
                  }
                  semaphore 'outer'
                }
                """);
        WorkflowJob second = job(j, "second", """
                lock('x') {
                  semaphore 'second'
                }
                """);
        WorkflowRun b1 = first.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("inner/1", b1);
        j.assertLogContains("Lock released early at", b1);
        assertFalse(res("x").isLocked(), "both enclosing blocks held x, so it is released");

        WorkflowRun b2 = second.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("second/1", b2);
        assertEquals(b2, res("x").getBuild());

        SemaphoreStep.success("inner/1", null);
        SemaphoreStep.waitForStart("outer/1", b1);
        assertEquals(b2, res("x").getBuild(), "the end of the inner block does not free x");
        SemaphoreStep.success("outer/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        assertEquals(b2, res("x").getBuild(), "the end of the outer block does not free x");

        SemaphoreStep.success("second/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        assertFalse(res("x").isLocked());
    }

    @Issue("638")
    @Test
    void labelAndQuantityReleasesExactlyTheNamedOne(JenkinsRule j) throws Exception {
        declare("r1", "r2");
        WorkflowJob p = job(j, "p", """
                lock(label: 'unlock-test', quantity: 2, variable: 'L') {
                  unlock(resource: env.L0)
                  echo "released ${env.L0}"
                  semaphore 'inside'
                }
                """);
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("inside/1", b);
        int locked = (res("r1").isLocked() ? 1 : 0) + (res("r2").isLocked() ? 1 : 0);
        assertEquals(1, locked, "exactly one of the two resources is released");
        String released = res("r1").isLocked() ? "r2" : "r1";
        j.assertLogContains("released " + released, b);
        SemaphoreStep.success("inside/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        assertFalse(res("r1").isLocked());
        assertFalse(res("r2").isLocked());
    }

    @Issue("638")
    @Test
    void inversePrecedenceNewestWaiterGetsIt(JenkinsRule j) throws Exception {
        declare("x");
        WorkflowJob holder = job(j, "holder", """
                lock('x') {
                  semaphore 'holder'
                  unlock 'x'
                  semaphore 'holder-end'
                }
                """);
        WorkflowJob waiter = job(j, "waiter", """
                lock(resource: 'x', inversePrecedence: true) {
                  semaphore 'waiter'
                }
                """);
        WorkflowRun h = holder.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("holder/1", h);
        WorkflowRun w1 = waiter.scheduleBuild2(0).waitForStart();
        // the build log line is written after the waiter joined the queue
        j.waitForMessage("added into queue at position 0", w1);
        WorkflowRun w2 = waiter.scheduleBuild2(0).waitForStart();
        j.waitForMessage("added into queue at position 0", w2);
        assertEquals(2, LockableResourcesManager.get().getCurrentQueuedContext().size());

        SemaphoreStep.success("holder/1", null);
        SemaphoreStep.waitForStart("holder-end/1", h);
        // semaphore ids count calls, so the first waiter to get x blocks on waiter/1
        SemaphoreStep.waitForStart("waiter/1", w2);
        assertEquals(w2, res("x").getBuild(), "the newest waiter gets x");
        assertTrue(w1.isBuilding());

        SemaphoreStep.success("waiter/1", null);
        SemaphoreStep.waitForStart("waiter/2", w1);
        SemaphoreStep.success("waiter/2", null);
        SemaphoreStep.success("holder-end/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(w2));
        j.assertBuildStatusSuccess(j.waitForCompletion(w1));
        j.assertBuildStatusSuccess(j.waitForCompletion(h));
    }

    @Issue("638")
    @Test
    void anUnlockFromTheUiMidBlockStillLogsTheRelease(JenkinsRule j) throws Exception {
        declare("r1");
        WorkflowJob p = job(j, "p", """
                lock('r1') {
                  semaphore 'inside'
                }
                """);
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("inside/1", b);
        LockableResourcesManager.get().unlockResources(List.of(res("r1")));
        assertFalse(res("r1").isLocked());
        SemaphoreStep.success("inside/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
        List<String> steps = LockedResourcesBuildAction.findAndInitAction(b).getReadOnlyLogs().stream()
                .filter(l -> "r1".equals(l.getName()))
                .map(l -> l.getStep())
                .toList();
        assertEquals(List.of("try", "acquired", "released"), steps, "as on master");
    }

    @Issue("638")
    @Test
    void blockEndLineLeavesOutResourcesTheUnlockStepReleased(JenkinsRule j) throws Exception {
        declare("r1", "r2");
        WorkflowJob p = job(j, "p", """
                lock(resource: 'r1', extra: [[resource: 'r2']]) {
                  unlock 'r2'
                }
                """);
        WorkflowRun b = j.buildAndAssertSuccess(p);
        j.assertLogContains("Lock released early at", b);
        assertTrue(
                JenkinsRule.getLog(b)
                        .lines()
                        .anyMatch(l -> l.startsWith("Lock released on resource [") && l.endsWith(", resources: [r1]")),
                "the block end line lists only r1");
    }
}
