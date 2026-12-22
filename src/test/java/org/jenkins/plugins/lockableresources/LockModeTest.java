/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import java.util.Collections;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class LockModeTest extends LockStepTestBase {

    @Test
    void concurrentSharedLocksOnNamedResourceAndEnvVariable(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("res1", "lbl");

        WorkflowJob p1 = j.jenkins.createProject(WorkflowJob.class, "reader1");
        p1.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res1', access: 'READ', variable: 'LOCKED_RES') {
                  echo "reader1 got ${env.LOCKED_RES}"
                  semaphore 'shared-named-1'
                }
                echo 'reader1 done'""", true));

        WorkflowJob p2 = j.jenkins.createProject(WorkflowJob.class, "reader2");
        p2.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res1', access: 'read', variable: 'LOCKED_RES') {
                  echo "reader2 got ${env.LOCKED_RES}"
                  semaphore 'shared-named-2'
                }
                echo 'reader2 done'""", true));

        WorkflowRun b1 = p1.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("shared-named-1/1", b1);

        WorkflowRun b2 = p2.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("shared-named-2/1", b2);

        // Both readers hold the resource concurrently without blocking each other
        LockableResource res = lrm.fromName("res1");
        assertNotNull(res);
        assertTrue(res.isLocked());
        assertTrue(res.isReadLocked());
        assertFalse(res.isWriteLocked());
        assertEquals(LockMode.READ, res.getAccess());
        assertEquals(2, res.getReadHolderCount());
        assertEquals(2, res.getShareHolderBuilds().size());

        // Check UI table and detail page display READ lock status and holder count
        JenkinsRule.WebClient wc = j.createWebClient();
        HtmlPage page = wc.goTo("lockable-resources");
        String tableXml = page.asXml();
        assertTrue(tableXml.contains("LOCKED (READ: 2)"), "Expected READ status in UI table HTML");
        HtmlPage detailPage = wc.goTo("lockable-resources/resource/res1/");
        String detailText = detailPage.asNormalizedText();
        assertTrue(detailText.contains("Locked (Read: 2)"), "Expected READ status on detail page, got: " + detailText);

        // Release primary holder first; second holder keeps the lock
        SemaphoreStep.success("shared-named-1/1", null);
        j.waitForCompletion(b1);
        j.assertBuildStatusSuccess(b1);
        j.assertLogContains("reader1 got res1", b1);

        assertTrue(res.isLocked());
        assertTrue(res.isReadLocked());
        assertEquals(1, res.getReadHolderCount());
        assertEquals(b2, res.getBuild());

        // Release second holder; resource becomes free
        SemaphoreStep.success("shared-named-2/1", null);
        j.waitForCompletion(b2);
        j.assertBuildStatusSuccess(b2);
        j.assertLogContains("reader2 got res1", b2);

        assertFalse(res.isLocked());
        assertFalse(res.isReadLocked());
        assertFalse(res.isWriteLocked());
        assertNull(res.getAccess());
        assertEquals(0, res.getReadHolderCount());
    }

    @Test
    void concurrentSharedLocksByLabelWithQuantity(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("db1", "db");
        lrm.createResourceWithLabel("db2", "db");

        WorkflowJob p1 = j.jenkins.createProject(WorkflowJob.class, "labelReader1");
        p1.setDefinition(new CpsFlowDefinition("""
                lock(label: 'db', quantity: 2, access: 'READ', variable: 'DBS') {
                  echo "r1=${env.DBS}"
                  semaphore 'shared-label-1'
                }""", true));

        WorkflowJob p2 = j.jenkins.createProject(WorkflowJob.class, "labelReader2");
        p2.setDefinition(new CpsFlowDefinition("""
                lock(label: 'db', quantity: 2, access: 'READ', variable: 'DBS') {
                  echo "r2=${env.DBS}"
                  semaphore 'shared-label-2'
                }""", true));

        WorkflowRun b1 = p1.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("shared-label-1/1", b1);

        WorkflowRun b2 = p2.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("shared-label-2/1", b2);

        assertEquals(2, lrm.fromName("db1").getReadHolderCount());
        assertEquals(2, lrm.fromName("db2").getReadHolderCount());

        SemaphoreStep.success("shared-label-1/1", null);
        SemaphoreStep.success("shared-label-2/1", null);
        j.waitForCompletion(b1);
        j.waitForCompletion(b2);
        j.assertBuildStatusSuccess(b1);
        j.assertBuildStatusSuccess(b2);
        j.assertLogContains("r1=db1,db2", b1);
        j.assertLogContains("r2=db1,db2", b2);
        assertTrue(lrm.fromName("db1").isFree());
        assertTrue(lrm.fromName("db2").isFree());
    }

    @Test
    void exclusiveBlocksWhileSharedActiveAndAcquiresAfterAllSharedRelease(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResource("res-ex-after-sh");

        WorkflowJob reader1 = j.jenkins.createProject(WorkflowJob.class, "r1");
        reader1.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-ex-after-sh', access: 'READ') {
                  semaphore 'ex-after-sh-r1'
                }""", true));

        WorkflowJob reader2 = j.jenkins.createProject(WorkflowJob.class, "r2");
        reader2.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-ex-after-sh', access: 'READ') {
                  semaphore 'ex-after-sh-r2'
                }""", true));

        WorkflowJob writer = j.jenkins.createProject(WorkflowJob.class, "w1");
        writer.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-ex-after-sh', access: 'WRITE') {
                  echo 'writer acquired'
                  semaphore 'ex-after-sh-w1'
                }""", true));

        WorkflowRun rb1 = reader1.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("ex-after-sh-r1/1", rb1);

        WorkflowRun rb2 = reader2.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("ex-after-sh-r2/1", rb2);

        WorkflowRun wb1 = writer.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", wb1);
        isPaused(wb1, 1, 1);

        // Release first reader: writer must STILL wait because reader2 holds the shared lock
        SemaphoreStep.success("ex-after-sh-r1/1", null);
        j.waitForCompletion(rb1);
        j.assertBuildStatusSuccess(rb1);
        isPaused(wb1, 1, 1);
        assertTrue(lrm.fromName("res-ex-after-sh").isReadLocked());

        // Release second reader: writer must acquire immediately
        SemaphoreStep.success("ex-after-sh-r2/1", null);
        j.waitForCompletion(rb2);
        j.assertBuildStatusSuccess(rb2);

        SemaphoreStep.waitForStart("ex-after-sh-w1/1", wb1);
        LockableResource res = lrm.fromName("res-ex-after-sh");
        assertTrue(res.isWriteLocked());
        assertFalse(res.isReadLocked());
        assertEquals(LockMode.WRITE, res.getAccess());

        SemaphoreStep.success("ex-after-sh-w1/1", null);
        j.waitForCompletion(wb1);
        j.assertBuildStatusSuccess(wb1);
        j.assertLogContains("writer acquired", wb1);
    }

    @Test
    void sharedBlocksWhileExclusiveActiveAndAllQueuedSharedAcquireTogether(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResource("res-sh-after-ex");

        WorkflowJob writer = j.jenkins.createProject(WorkflowJob.class, "writer");
        writer.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-sh-after-ex') {
                  semaphore 'sh-after-ex-w'
                }""", true));

        WorkflowJob reader1 = j.jenkins.createProject(WorkflowJob.class, "reader1");
        reader1.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-sh-after-ex', access: 'READ') {
                  semaphore 'sh-after-ex-r1'
                }""", true));

        WorkflowJob reader2 = j.jenkins.createProject(WorkflowJob.class, "reader2");
        reader2.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-sh-after-ex', access: 'READ') {
                  semaphore 'sh-after-ex-r2'
                }""", true));

        WorkflowRun wb = writer.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("sh-after-ex-w/1", wb);

        WorkflowRun rb1 = reader1.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", rb1);
        isPaused(rb1, 1, 1);

        WorkflowRun rb2 = reader2.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", rb2);
        isPaused(rb2, 1, 1);

        // Release exclusive holder -> BOTH queued shared readers acquire together
        SemaphoreStep.success("sh-after-ex-w/1", null);
        j.waitForCompletion(wb);
        j.assertBuildStatusSuccess(wb);

        SemaphoreStep.waitForStart("sh-after-ex-r1/1", rb1);
        SemaphoreStep.waitForStart("sh-after-ex-r2/1", rb2);

        LockableResource res = lrm.fromName("res-sh-after-ex");
        assertTrue(res.isReadLocked());
        assertEquals(2, res.getReadHolderCount());

        SemaphoreStep.success("sh-after-ex-r1/1", null);
        SemaphoreStep.success("sh-after-ex-r2/1", null);
        j.waitForCompletion(rb1);
        j.waitForCompletion(rb2);
        j.assertBuildStatusSuccess(rb1);
        j.assertBuildStatusSuccess(rb2);
    }

    @Test
    void writerStarvationPreventionNamedResource(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResource("res-fair");

        WorkflowJob reader1 = j.jenkins.createProject(WorkflowJob.class, "fair-r1");
        reader1.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-fair', access: 'READ') {
                  semaphore 'fair-r1'
                }""", true));

        WorkflowJob writer = j.jenkins.createProject(WorkflowJob.class, "fair-w");
        writer.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-fair', access: 'WRITE') {
                  semaphore 'fair-w'
                }""", true));

        WorkflowJob reader2 = j.jenkins.createProject(WorkflowJob.class, "fair-r2");
        reader2.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-fair', access: 'READ') {
                  semaphore 'fair-r2'
                }""", true));

        // 1. Reader 1 acquires READ
        WorkflowRun rb1 = reader1.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("fair-r1/1", rb1);

        // 2. Writer queues for WRITE
        WorkflowRun wb = writer.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", wb);
        isPaused(wb, 1, 1);

        // 3. Reader 2 requests READ -> MUST NOT cut ahead of waiting writer
        WorkflowRun rb2 = reader2.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", rb2);
        isPaused(rb2, 1, 1);
        assertEquals(1, lrm.fromName("res-fair").getReadHolderCount());

        // 4. Reader 1 finishes -> Writer MUST acquire before Reader 2
        SemaphoreStep.success("fair-r1/1", null);
        j.waitForCompletion(rb1);
        j.assertBuildStatusSuccess(rb1);

        SemaphoreStep.waitForStart("fair-w/1", wb);
        isPaused(rb2, 1, 1);
        assertTrue(lrm.fromName("res-fair").isWriteLocked());

        // 5. Writer finishes -> Reader 2 now acquires READ
        SemaphoreStep.success("fair-w/1", null);
        j.waitForCompletion(wb);
        j.assertBuildStatusSuccess(wb);

        SemaphoreStep.waitForStart("fair-r2/1", rb2);
        assertTrue(lrm.fromName("res-fair").isReadLocked());

        SemaphoreStep.success("fair-r2/1", null);
        j.waitForCompletion(rb2);
        j.assertBuildStatusSuccess(rb2);
    }

    @Test
    void writerStarvationPreventionLabelPool(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("pool-1", "pool");

        WorkflowJob reader1 = j.jenkins.createProject(WorkflowJob.class, "pool-r1");
        reader1.setDefinition(new CpsFlowDefinition("""
                lock(label: 'pool', quantity: 1, access: 'READ') {
                  semaphore 'pool-r1'
                }""", true));

        WorkflowJob writer = j.jenkins.createProject(WorkflowJob.class, "pool-w");
        writer.setDefinition(new CpsFlowDefinition("""
                lock(label: 'pool', quantity: 1, access: 'WRITE') {
                  semaphore 'pool-w'
                }""", true));

        WorkflowJob reader2 = j.jenkins.createProject(WorkflowJob.class, "pool-r2");
        reader2.setDefinition(new CpsFlowDefinition("""
                lock(label: 'pool', quantity: 1, access: 'READ') {
                  semaphore 'pool-r2'
                }""", true));

        WorkflowRun rb1 = reader1.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("pool-r1/1", rb1);

        WorkflowRun wb = writer.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", wb);

        WorkflowRun rb2 = reader2.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", rb2);
        isPaused(rb2, 1, 1);

        SemaphoreStep.success("pool-r1/1", null);
        j.waitForCompletion(rb1);

        SemaphoreStep.waitForStart("pool-w/1", wb);
        isPaused(rb2, 1, 1);

        SemaphoreStep.success("pool-w/1", null);
        j.waitForCompletion(wb);

        SemaphoreStep.waitForStart("pool-r2/1", rb2);
        SemaphoreStep.success("pool-r2/1", null);
        j.waitForCompletion(rb2);
        j.assertBuildStatusSuccess(rb2);
    }

    @Test
    void skipIfLockedBehaviorWithSharedAndExclusive(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResource("res-skip");

        WorkflowJob holder = j.jenkins.createProject(WorkflowJob.class, "skip-holder");
        holder.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-skip', access: 'READ') {
                  semaphore 'skip-holder'
                }""", true));

        WorkflowJob sharedSkip = j.jenkins.createProject(WorkflowJob.class, "skip-shared");
        sharedSkip.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-skip', access: 'READ', skipIfLocked: true) {
                  echo 'READ_ENTERED'
                }""", true));

        WorkflowJob exclusiveSkip = j.jenkins.createProject(WorkflowJob.class, "skip-exclusive");
        exclusiveSkip.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-skip', access: 'WRITE', skipIfLocked: true) {
                  echo 'WRITE_ENTERED'
                }""", true));

        // 1. Holder acquires READ
        WorkflowRun hb = holder.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("skip-holder/1", hb);

        // 2. READ with skipIfLocked: true MUST NOT skip when shared-locked and no exclusive waiter
        WorkflowRun sb1 = j.buildAndAssertSuccess(sharedSkip);
        j.assertLogContains("READ_ENTERED", sb1);

        // 3. WRITE with skipIfLocked: true MUST skip when shared-locked
        WorkflowRun eb1 = j.buildAndAssertSuccess(exclusiveSkip);
        j.assertLogNotContains("WRITE_ENTERED", eb1);
        j.assertLogContains("skipping execution", eb1);

        // 4. Queue an WRITE waiter; now READ with skipIfLocked: true MUST skip (starvation prevention)
        WorkflowJob queuedWriter = j.jenkins.createProject(WorkflowJob.class, "skip-queued-writer");
        queuedWriter.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-skip', access: 'WRITE') {
                  semaphore 'skip-queued-writer'
                }""", true));
        WorkflowRun qwb = queuedWriter.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", qwb);

        WorkflowRun sb2 = j.buildAndAssertSuccess(sharedSkip);
        j.assertLogNotContains("READ_ENTERED", sb2);
        j.assertLogContains("skipping execution", sb2);

        // 5. Release holder -> queuedWriter holds WRITE -> READ skipIfLocked skips
        SemaphoreStep.success("skip-holder/1", null);
        j.waitForCompletion(hb);
        SemaphoreStep.waitForStart("skip-queued-writer/1", qwb);

        WorkflowRun sb3 = j.buildAndAssertSuccess(sharedSkip);
        j.assertLogNotContains("READ_ENTERED", sb3);
        j.assertLogContains("skipping execution", sb3);

        SemaphoreStep.success("skip-queued-writer/1", null);
        j.waitForCompletion(qwb);
        j.assertBuildStatusSuccess(qwb);
    }

    @Test
    void ephemeralResourceDeletedOnlyWhenLastSharedHolderReleases(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        assertNull(lrm.fromName("ephemeral-shared"));

        WorkflowJob p1 = j.jenkins.createProject(WorkflowJob.class, "eph1");
        p1.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'ephemeral-shared', access: 'READ') {
                  semaphore 'eph-1'
                }""", true));

        WorkflowJob p2 = j.jenkins.createProject(WorkflowJob.class, "eph2");
        p2.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'ephemeral-shared', access: 'READ') {
                  semaphore 'eph-2'
                }""", true));

        WorkflowRun b1 = p1.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("eph-1/1", b1);

        LockableResource res = lrm.fromName("ephemeral-shared");
        assertNotNull(res);
        assertTrue(res.isEphemeral());
        assertTrue(res.isReadLocked());

        WorkflowRun b2 = p2.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("eph-2/1", b2);
        assertEquals(2, res.getReadHolderCount());

        // First holder finishes: ephemeral resource MUST still exist and remain locked by b2
        SemaphoreStep.success("eph-1/1", null);
        j.waitForCompletion(b1);
        j.assertBuildStatusSuccess(b1);

        LockableResource stillThere = lrm.fromName("ephemeral-shared");
        assertNotNull(stillThere, "Ephemeral resource must not be deleted while another shared holder remains");
        assertTrue(stillThere.isReadLocked());
        assertEquals(1, stillThere.getReadHolderCount());

        // Final holder finishes: ephemeral resource MUST now be deleted
        SemaphoreStep.success("eph-2/1", null);
        j.waitForCompletion(b2);
        j.assertBuildStatusSuccess(b2);

        assertNull(
                lrm.fromName("ephemeral-shared"), "Ephemeral resource must be deleted once final shared holder exits");
    }

    @Test
    void manualReserveUnreserveResetAndStealWithSharedLocks(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResource("res-manual");
        LockableResource res = lrm.fromName("res-manual");
        assertNotNull(res);

        // 1. Reserved resource blocks READ locks; unreserve wakes all queued READ locks
        assertTrue(lrm.reserve(Collections.singletonList(res), "admin"));

        WorkflowJob r1 = j.jenkins.createProject(WorkflowJob.class, "man-r1");
        r1.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-manual', access: 'READ') {
                  semaphore 'man-r1'
                }""", true));

        WorkflowJob r2 = j.jenkins.createProject(WorkflowJob.class, "man-r2");
        r2.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-manual', access: 'READ') {
                  semaphore 'man-r2'
                }""", true));

        WorkflowRun b1 = r1.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is reserved by admin", b1);
        WorkflowRun b2 = r2.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is reserved by admin", b2);

        // Unreserve wakes BOTH shared readers
        lrm.unreserve(Collections.singletonList(res));
        SemaphoreStep.waitForStart("man-r1/1", b1);
        SemaphoreStep.waitForStart("man-r2/1", b2);
        assertEquals(2, res.getReadHolderCount());

        // 2. Queue an WRITE waiter, then reset() clears all shared holders and wakes the writer
        WorkflowJob writer = j.jenkins.createProject(WorkflowJob.class, "man-w");
        writer.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-manual', access: 'WRITE') {
                  semaphore 'man-w'
                }""", true));
        WorkflowRun wb = writer.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", wb);

        lrm.reset(Collections.singletonList(res));
        SemaphoreStep.waitForStart("man-w/1", wb);
        assertTrue(res.isWriteLocked());

        // 3. Steal clears active lock and reserves for admin
        assertTrue(lrm.steal(Collections.singletonList(res), "admin"));
        assertTrue(res.isReserved());
        assertFalse(res.isLocked());
        assertNull(res.getAccess());

        // Cleanup
        SemaphoreStep.success("man-r1/1", null);
        SemaphoreStep.success("man-r2/1", null);
        SemaphoreStep.success("man-w/1", null);
        j.waitForCompletion(b1);
        j.waitForCompletion(b2);
        j.waitForCompletion(wb);
    }

    @Test
    void mixedExtraLockModesAndValidation(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResource("r-shared");
        lrm.createResource("r-excl");

        // Invalid access rejected
        LockStep invalid = new LockStep("r-shared");
        assertThrows(IllegalArgumentException.class, () -> invalid.setAccess("BOGUS"));

        WorkflowJob p1 = j.jenkins.createProject(WorkflowJob.class, "mixed1");
        p1.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'r-shared', access: 'READ', extra: [[resource: 'r-excl', access: 'WRITE']]) {
                  semaphore 'mixed-1'
                }""", true));

        WorkflowJob p2 = j.jenkins.createProject(WorkflowJob.class, "mixed2");
        p2.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'r-shared', access: 'READ') {
                  echo 'shared-ok'
                }""", true));

        WorkflowRun b1 = p1.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("mixed-1/1", b1);

        assertTrue(lrm.fromName("r-shared").isReadLocked());
        assertTrue(lrm.fromName("r-excl").isWriteLocked());

        // Another job can acquire r-shared in READ mode while p1 holds r-shared READ and r-excl WRITE
        WorkflowRun b2 = j.buildAndAssertSuccess(p2);
        j.assertLogContains("shared-ok", b2);

        SemaphoreStep.success("mixed-1/1", null);
        j.waitForCompletion(b1);
        j.assertBuildStatusSuccess(b1);
    }

    @Test
    void freestyleSharedLockRunsConcurrentlyWithPipelineSharedLock(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResource("fs-shared");

        WorkflowJob pipe = j.jenkins.createProject(WorkflowJob.class, "pipe-reader");
        pipe.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'fs-shared', access: 'READ') {
                  semaphore 'fs-pipe-reader'
                }""", true));

        WorkflowRun pb = pipe.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("fs-pipe-reader/1", pb);

        FreeStyleProject fs = j.createFreeStyleProject("fs-reader");
        RequiredResourcesProperty prop = new RequiredResourcesProperty("fs-shared", "FS_RES", null, null, null);
        prop.setAccess("READ");
        fs.addProperty(prop);

        // Freestyle job with READ mode must run immediately while pipeline holds READ lock
        FreeStyleBuild fb = j.buildAndAssertSuccess(fs);
        j.assertLogContains("acquired lock on [fs-shared]", fb);

        // Pipeline still holds its READ lock after Freestyle completes
        LockableResource res = lrm.fromName("fs-shared");
        assertTrue(res.isReadLocked());
        assertEquals(1, res.getReadHolderCount());

        SemaphoreStep.success("fs-pipe-reader/1", null);
        j.waitForCompletion(pb);
        j.assertBuildStatusSuccess(pb);
        assertTrue(res.isFree());
    }

    @Test
    void sharedHoldersBlockExclusiveUntilAllRelease(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("res-shared-blocks-ex", "lbl");
        LockableResource res = lrm.fromName("res-shared-blocks-ex");
        assertNotNull(res);

        WorkflowJob jobA = j.jenkins.createProject(WorkflowJob.class, "shared-a");
        jobA.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-shared-blocks-ex', access: 'READ') {
                  semaphore 'shared-blocks-ex-a'
                }""", true));

        WorkflowJob jobB = j.jenkins.createProject(WorkflowJob.class, "shared-b");
        jobB.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-shared-blocks-ex', access: 'READ') {
                  semaphore 'shared-blocks-ex-b'
                }""", true));

        WorkflowJob jobC = j.jenkins.createProject(WorkflowJob.class, "exclusive-c");
        jobC.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-shared-blocks-ex', access: 'WRITE') {
                  echo 'exclusive-c acquired'
                  semaphore 'shared-blocks-ex-c'
                }""", true));

        WorkflowRun runA = jobA.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("shared-blocks-ex-a/1", runA);

        WorkflowRun runB = jobB.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("shared-blocks-ex-b/1", runB);

        assertTrue(res.isReadLocked());
        assertEquals(2, res.getReadHolderCount());

        WorkflowRun runC = jobC.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", runC);
        isPaused(runC, 1, 1);
        assertEquals(1, lrm.getCurrentQueuedContext().size());

        // Release A only: C must remain queued because B still holds a READ lock
        SemaphoreStep.success("shared-blocks-ex-a/1", null);
        j.waitForCompletion(runA);
        j.assertBuildStatusSuccess(runA);

        assertTrue(res.isReadLocked());
        assertEquals(1, res.getReadHolderCount());
        isPaused(runC, 1, 1);

        // Release B: C must now acquire WRITE and complete
        SemaphoreStep.success("shared-blocks-ex-b/1", null);
        j.waitForCompletion(runB);
        j.assertBuildStatusSuccess(runB);

        SemaphoreStep.waitForStart("shared-blocks-ex-c/1", runC);
        assertTrue(res.isWriteLocked());
        assertEquals(LockMode.WRITE, res.getAccess());

        SemaphoreStep.success("shared-blocks-ex-c/1", null);
        j.waitForCompletion(runC);
        j.assertBuildStatusSuccess(runC);
        j.assertLogContains("exclusive-c acquired", runC);
        assertTrue(res.isFree());
    }

    @Test
    void priorityOrdersExclusiveAndSharedWaiters(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("res-priority", "lbl");
        LockableResource res = lrm.fromName("res-priority");
        assertNotNull(res);

        WorkflowJob jobA = j.jenkins.createProject(WorkflowJob.class, "prio-a");
        jobA.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-priority', access: 'WRITE') {
                  semaphore 'prio-a'
                }""", true));

        WorkflowJob jobB = j.jenkins.createProject(WorkflowJob.class, "prio-b-shared");
        jobB.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-priority', access: 'READ', priority: 1) {
                  echo 'prio-b acquired'
                  semaphore 'prio-b'
                }""", true));

        WorkflowJob jobC = j.jenkins.createProject(WorkflowJob.class, "prio-c-exclusive");
        jobC.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-priority', access: 'WRITE', priority: 100) {
                  echo 'prio-c acquired'
                  semaphore 'prio-c'
                }""", true));

        // 1. Hold resource exclusively with Job A
        WorkflowRun runA = jobA.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("prio-a/1", runA);
        assertTrue(res.isWriteLocked());

        // 2. Queue Job B (READ, priority 1) and Job C (WRITE, priority 100)
        WorkflowRun runB = jobB.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", runB);
        isPaused(runB, 1, 1);

        WorkflowRun runC = jobC.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", runC);
        isPaused(runC, 1, 1);

        assertEquals(2, lrm.getCurrentQueuedContext().size());
        assertEquals(100, lrm.getCurrentQueuedContext().get(0).getPriority());
        assertEquals(1, lrm.getCurrentQueuedContext().get(1).getPriority());

        // 3. Release A -> C (priority 100) acquires before B (priority 1)
        SemaphoreStep.success("prio-a/1", null);
        j.waitForCompletion(runA);
        j.assertBuildStatusSuccess(runA);

        SemaphoreStep.waitForStart("prio-c/1", runC);
        assertTrue(res.isWriteLocked());
        isPaused(runB, 1, 1);

        // 4. Release C -> B acquires READ and completes
        SemaphoreStep.success("prio-c/1", null);
        j.waitForCompletion(runC);
        j.assertBuildStatusSuccess(runC);
        j.assertLogContains("prio-c acquired", runC);

        SemaphoreStep.waitForStart("prio-b/1", runB);
        assertTrue(res.isReadLocked());

        SemaphoreStep.success("prio-b/1", null);
        j.waitForCompletion(runB);
        j.assertBuildStatusSuccess(runB);
        j.assertLogContains("prio-b acquired", runB);
        assertTrue(res.isFree());
    }

    @Test
    void manualReservationBlocksBothSharedAndExclusive(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("res-manual-reserve", "lbl");
        LockableResource res = lrm.fromName("res-manual-reserve");
        assertNotNull(res);

        assertTrue(lrm.reserve(Collections.singletonList(res), "admin"));
        assertTrue(res.isReserved());

        WorkflowJob jobA = j.jenkins.createProject(WorkflowJob.class, "reserve-a-shared");
        jobA.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-manual-reserve', access: 'READ') {
                  echo 'reserve-a acquired'
                  semaphore 'reserve-a'
                }""", true));

        WorkflowJob jobB = j.jenkins.createProject(WorkflowJob.class, "reserve-b-exclusive");
        jobB.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'res-manual-reserve', access: 'WRITE') {
                  echo 'reserve-b acquired'
                  semaphore 'reserve-b'
                }""", true));

        WorkflowRun runA = jobA.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is reserved by admin", runA);
        isPaused(runA, 1, 1);

        WorkflowRun runB = jobB.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is reserved by admin", runB);
        isPaused(runB, 1, 1);

        // Neither job entered its lock block while reserved
        assertFalse(res.isLocked());
        assertEquals(2, lrm.getCurrentQueuedContext().size());

        // Unreserve -> queued jobs acquire and complete cleanly
        lrm.unreserve(Collections.singletonList(res));

        SemaphoreStep.waitForStart("reserve-a/1", runA);
        assertTrue(res.isReadLocked());
        isPaused(runB, 1, 1);

        SemaphoreStep.success("reserve-a/1", null);
        j.waitForCompletion(runA);
        j.assertBuildStatusSuccess(runA);
        j.assertLogContains("reserve-a acquired", runA);

        SemaphoreStep.waitForStart("reserve-b/1", runB);
        assertTrue(res.isWriteLocked());

        SemaphoreStep.success("reserve-b/1", null);
        j.waitForCompletion(runB);
        j.assertBuildStatusSuccess(runB);
        j.assertLogContains("reserve-b acquired", runB);
        assertTrue(res.isFree());
    }
}
