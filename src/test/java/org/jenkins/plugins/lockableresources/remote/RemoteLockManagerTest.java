/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.jenkins.plugins.lockableresources.LockableResource;
import org.jenkins.plugins.lockableresources.LockableResourcesManager;
import org.jenkins.plugins.lockableresources.UpdateLockStep;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class RemoteLockManagerTest {

    @BeforeEach
    void setUp() {
        System.setProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE, "true");
    }

    private static RemoteLockRequest req(String resource) {
        return new RemoteLockRequest(resource, null, 0, null, false, "SEQUENTIAL", false, null, 0, 0, "MINUTES", null);
    }

    private static RemoteLockRequest reqWithVar(String resource, String variable) {
        return new RemoteLockRequest(
                resource, null, 0, variable, false, "SEQUENTIAL", false, null, 0, 0, "MINUTES", null);
    }

    private static RemoteLockRequest labelReq(String label, int quantity, boolean skipIfLocked) {
        return new RemoteLockRequest(
                null, label, quantity, null, false, "SEQUENTIAL", skipIfLocked, null, 0, 0, "MINUTES", null);
    }

    private static RemoteLockRequest labelReqWithVar(String label, int quantity, String variable) {
        return new RemoteLockRequest(
                null, label, quantity, variable, false, "SEQUENTIAL", false, null, 0, 0, "MINUTES", null);
    }

    private static RemoteLockRequest inverseReq(String resource) {
        return new RemoteLockRequest(resource, null, 0, null, true, "SEQUENTIAL", false, null, 0, 0, "MINUTES", null);
    }

    private static RemoteLockRequest reqWithTimeout(String resource, long timeout, String unit) {
        return new RemoteLockRequest(resource, null, 0, null, false, "SEQUENTIAL", false, null, 0, timeout, unit, null);
    }

    @Test
    void enqueueRejectsUnknownResourceAndCreatesNothing(JenkinsRule j) {
        // M1E: a selector this client can't lock (unknown/unexposed) is rejected up front (→ 404), and the
        // remote request must NOT create an ephemeral resource on the server (H-1 regression guard).
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);

        RemoteLockRecord record = RemoteLockManager.get().enqueue(req("missing-resource"), null);

        assertEquals(RemoteLockState.FAILED, record.getState());
        assertEquals("UNKNOWN_RESOURCE", record.getErrorCode());
        assertNull(manager.fromName("missing-resource"), "remote acquire must not create the resource");
    }

    @Test
    void enqueueAcquiresSingleFreeResource(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("res-a", "remote-ok");

        RemoteLockRecord record = RemoteLockManager.get().enqueue(req("res-a"), null);

        assertEquals(RemoteLockState.ACQUIRED, record.getState());
        assertNotNull(record.getAcquiredResourceNames());
        assertEquals(List.of("res-a"), record.getAcquiredResourceNames());
    }

    @Test
    void enqueueQueuesWhenResourceBusy(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("res-b", "remote-ok");

        RemoteLockRecord first = RemoteLockManager.get().enqueue(req("res-b"), null);
        assertEquals(RemoteLockState.ACQUIRED, first.getState());

        RemoteLockRecord second = RemoteLockManager.get().enqueue(req("res-b"), null);
        assertEquals(RemoteLockState.QUEUED, second.getState());
    }

    @Test
    void enqueueSkipsWhenBusyAndSkipIfLocked(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("res-c", "remote-ok");

        RemoteLockRecord first = RemoteLockManager.get().enqueue(req("res-c"), null);
        assertEquals(RemoteLockState.ACQUIRED, first.getState());

        RemoteLockRequest skipReq =
                new RemoteLockRequest("res-c", null, 0, null, false, "SEQUENTIAL", true, null, 0, 0, "MINUTES", null);
        RemoteLockRecord second = RemoteLockManager.get().enqueue(skipReq, null);
        assertEquals(RemoteLockState.SKIPPED, second.getState());
    }

    @Test
    void releaseFreesSingleResource(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("res-d", "remote-ok");

        RemoteLockRecord record = RemoteLockManager.get().enqueue(req("res-d"), null);
        assertEquals(RemoteLockState.ACQUIRED, record.getState());

        LockableResource resource = manager.fromName("res-d");
        assertNotNull(resource);
        assertNotNull(resource.getRemoteLockedBy());

        RemoteLockManager.get().release(record.getLockId());
        assertNull(resource.getRemoteLockedBy());
    }

    @Test
    void enqueueAcquiresByLabelWhenResourcesExposed(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("board");
        manager.createResourceWithLabel("board-1", "board");
        manager.createResourceWithLabel("board-2", "board");

        RemoteLockRecord record = RemoteLockManager.get().enqueue(labelReq("board", 1, false), null);

        assertEquals(RemoteLockState.ACQUIRED, record.getState());
        assertNotNull(record.getAcquiredResourceNames());
        assertEquals(1, record.getAcquiredResourceNames().size());
        assertTrue(record.getAcquiredResourceNames().get(0).startsWith("board-"));
    }

    @Test
    void enqueueAcquiresQuantityByLabel(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("board");
        manager.createResourceWithLabel("board-1", "board");
        manager.createResourceWithLabel("board-2", "board");

        RemoteLockRecord record = RemoteLockManager.get().enqueue(labelReq("board", 2, false), null);

        assertEquals(RemoteLockState.ACQUIRED, record.getState());
        assertNotNull(record.getAcquiredResourceNames());
        assertEquals(2, record.getAcquiredResourceNames().size());
    }

    @Test
    void enqueueQueuesWhenInsufficientFreeByLabel(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("board");
        manager.createResourceWithLabel("board-1", "board");

        // Lock the one resource
        RemoteLockRecord first = RemoteLockManager.get().enqueue(labelReq("board", 1, false), null);
        assertEquals(RemoteLockState.ACQUIRED, first.getState());

        // Try to acquire another — should queue
        RemoteLockRecord second = RemoteLockManager.get().enqueue(labelReq("board", 1, false), null);
        assertEquals(RemoteLockState.QUEUED, second.getState());
    }

    @Test
    void enqueueSkipsByLabelWhenBusyAndSkipIfLocked(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("board");
        manager.createResourceWithLabel("board-1", "board");

        RemoteLockRecord first = RemoteLockManager.get().enqueue(labelReq("board", 1, false), null);
        assertEquals(RemoteLockState.ACQUIRED, first.getState());

        RemoteLockRecord second = RemoteLockManager.get().enqueue(labelReq("board", 1, true), null);
        assertEquals(RemoteLockState.SKIPPED, second.getState());
    }

    @Test
    void enqueueRejectsUnknownLabel(JenkinsRule j) {
        // M1E: a label with no exposed candidate is rejected up front (→ 404 UNKNOWN_LABEL), not queued.
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("board");

        RemoteLockRecord record = RemoteLockManager.get().enqueue(labelReq("no-such-label", 1, false), null);
        assertEquals(RemoteLockState.FAILED, record.getState());
        assertEquals("UNKNOWN_LABEL", record.getErrorCode());
    }

    @Test
    void lockEnvVarsIsNullWhenVariableNotSet(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("board");
        manager.createResourceWithLabel("board-1", "board");

        RemoteLockRecord record = RemoteLockManager.get().enqueue(req("board-1"), null);
        assertEquals(RemoteLockState.ACQUIRED, record.getState());
        assertNull(record.getLockEnvVars());
    }

    @Test
    void lockEnvVarsContainsCorrectEntriesWhenVariableIsSet(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("board");
        manager.createResourceWithLabel("board-1", "board");

        RemoteLockRecord record = RemoteLockManager.get().enqueue(reqWithVar("board-1", "MY_RES"), null);
        assertEquals(RemoteLockState.ACQUIRED, record.getState());
        assertNotNull(record.getLockEnvVars());
        assertEquals("board-1", record.getLockEnvVars().get("MY_RES"));
        assertEquals("board-1", record.getLockEnvVars().get("MY_RES0"));
        assertEquals("board", record.getLockEnvVars().get("MY_RES_LABELS"));
        assertEquals("board", record.getLockEnvVars().get("MY_RES0_LABELS"));
        assertEquals(4, record.getLockEnvVars().size());
    }

    @Test
    void lockEnvVarsForMultiResourceLabelContainsAllEntries(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("board");
        manager.createResourceWithLabel("board-1", "board");
        manager.createResourceWithLabel("board-2", "board");

        RemoteLockRecord record = RemoteLockManager.get().enqueue(labelReqWithVar("board", 2, "BOARDS"), null);
        assertEquals(RemoteLockState.ACQUIRED, record.getState());
        assertNotNull(record.getLockEnvVars());
        // Combined value is both resources comma-separated (matching local lock() semantics)
        String combined = record.getLockEnvVars().get("BOARDS");
        assertNotNull(combined);
        assertTrue(combined.contains("board-1") || combined.contains("board-2"));
        // Individual entries present
        assertTrue(record.getLockEnvVars().containsKey("BOARDS0"));
        assertTrue(record.getLockEnvVars().containsKey("BOARDS1"));
        assertEquals("board", record.getLockEnvVars().get("BOARDS_LABELS"));
        assertEquals("board", record.getLockEnvVars().get("BOARDS0_LABELS"));
        assertEquals("board", record.getLockEnvVars().get("BOARDS1_LABELS"));
        assertEquals(6, record.getLockEnvVars().size());
    }

    @Test
    void releaseFreesAllAcquiredResourcesByLabel(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("board");
        manager.createResourceWithLabel("board-1", "board");
        manager.createResourceWithLabel("board-2", "board");

        RemoteLockRecord record = RemoteLockManager.get().enqueue(labelReq("board", 2, false), null);
        assertEquals(RemoteLockState.ACQUIRED, record.getState());

        // Both resources should be locked
        LockableResource r1 = manager.fromName("board-1");
        LockableResource r2 = manager.fromName("board-2");
        assertNotNull(r1.getRemoteLockedBy());
        assertNotNull(r2.getRemoteLockedBy());

        RemoteLockManager.get().release(record.getLockId());

        assertNull(r1.getRemoteLockedBy());
        assertNull(r2.getRemoteLockedBy());
    }

    @Test
    void extraResourcesAreLockedAtomically(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");
        manager.createResourceWithLabel("board-2", "hw");

        List<RemoteLockRequest.ExtraResource> extra = List.of(new RemoteLockRequest.ExtraResource("board-2", null, 0));
        RemoteLockRequest req = new RemoteLockRequest(
                "board-1", null, 0, "RES", false, "SEQUENTIAL", false, extra, 0, 0, "MINUTES", null);

        RemoteLockRecord record = RemoteLockManager.get().enqueue(req, null);
        assertEquals(RemoteLockState.ACQUIRED, record.getState());
        assertEquals(2, record.getAcquiredResourceNames().size());

        LockableResource r1 = manager.fromName("board-1");
        LockableResource r2 = manager.fromName("board-2");
        assertNotNull(r1.getRemoteLockedBy());
        assertNotNull(r2.getRemoteLockedBy());

        // lockEnvVars combined value uses comma separator (matching local lock() semantics)
        String combined = record.getLockEnvVars().get("RES");
        assertNotNull(combined);
        assertTrue(combined.contains(","), "Combined lockEnvVar should use comma separator");

        RemoteLockManager.get().release(record.getLockId());
        assertNull(r1.getRemoteLockedBy());
        assertNull(r2.getRemoteLockedBy());
    }

    @Test
    void extraResourceNotAcquiredWhenOneIsBusy(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");
        manager.createResourceWithLabel("board-2", "hw");

        // Pre-lock board-2
        RemoteLockRecord first = RemoteLockManager.get().enqueue(req("board-2"), null);
        assertEquals(RemoteLockState.ACQUIRED, first.getState());

        // Request board-1 + board-2 atomically — should stay QUEUED (board-2 busy)
        List<RemoteLockRequest.ExtraResource> extra = List.of(new RemoteLockRequest.ExtraResource("board-2", null, 0));
        RemoteLockRequest req = new RemoteLockRequest(
                "board-1", null, 0, null, false, "SEQUENTIAL", false, extra, 0, 0, "MINUTES", null);
        RemoteLockRecord second = RemoteLockManager.get().enqueue(req, null);
        assertEquals(RemoteLockState.QUEUED, second.getState());

        // board-1 must not have been locked
        assertNull(manager.fromName("board-1").getRemoteLockedBy());
    }

    @Test
    void queuedEntryBecomesAcquiredWhenResourceFreed(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");

        // Acquire board-1
        RemoteLockRecord first = RemoteLockManager.get().enqueue(req("board-1"), null);
        assertEquals(RemoteLockState.ACQUIRED, first.getState());

        // Second request queued
        RemoteLockRecord second = RemoteLockManager.get().enqueue(req("board-1"), null);
        assertEquals(RemoteLockState.QUEUED, second.getState());

        // Release first — second should become ACQUIRED via LRM proceedNextContext
        RemoteLockManager.get().release(first.getLockId());
        assertEquals(RemoteLockState.ACQUIRED, second.getState());
        assertNotNull(manager.fromName("board-1").getRemoteLockedBy());
    }

    @Test
    void queuedRecordExpiresViaQueueTimeout(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");

        RemoteLockRecord first = RemoteLockManager.get().enqueue(req("board-1"), null);
        assertEquals(RemoteLockState.ACQUIRED, first.getState());

        // QUEUED with a short allocate timeout. B2: expiry is owned entirely by the unified queue
        // (RemoteQueueEntry deadline = timeoutForAllocateResource), not by client polling.
        RemoteLockRecord second =
                RemoteLockManager.get().enqueue(reqWithTimeout("board-1", 200L, "MILLISECONDS"), null);
        assertEquals(RemoteLockState.QUEUED, second.getState());

        // After the deadline, a queue maintenance pass (proceedNextContext -> getNextRemoteEntry)
        // fails the entry on timeout — no polling is involved.
        Thread.sleep(400);
        manager.checkTimeouts();

        assertEquals(RemoteLockState.FAILED, second.getState());
        assertEquals("LOCK_WAIT_TIMEOUT", second.getErrorCode());

        // The timed-out entry must NOT grab the resource once it frees up.
        RemoteLockManager.get().release(first.getLockId());
        assertNull(manager.fromName("board-1").getRemoteLockedBy());
    }

    @Test
    void queuedRequestTimesOutOnItsOwnDeadlineWithoutOutsideHelp(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");

        RemoteLockRecord holder = RemoteLockManager.get().enqueue(req("board-1"), null);
        assertEquals(RemoteLockState.ACQUIRED, holder.getState());

        RemoteLockRecord waiter =
                RemoteLockManager.get().enqueue(reqWithTimeout("board-1", 500L, "MILLISECONDS"), null);
        assertEquals(RemoteLockState.QUEUED, waiter.getState());

        // Deliberately no checkTimeouts() and no release: nothing here touches the queue after the
        // request is made. The deadline has to be enforced by a wake-up the queue scheduled for
        // itself, which is the whole point - a timeout that only fires when something else happens to
        // run a maintenance pass is not an upper bound on the wait, and every other test in this file
        // hides that by calling checkTimeouts() by hand.
        long deadlineAt = System.currentTimeMillis() + 500L;
        for (int i = 0; i < 100 && waiter.getState() == RemoteLockState.QUEUED; i++) {
            Thread.sleep(100);
        }

        assertEquals(RemoteLockState.FAILED, waiter.getState(), "the queued request timed out on its own");
        assertEquals("LOCK_WAIT_TIMEOUT", waiter.getErrorCode());
        assertTrue(
                waiter.getTerminalAt() >= deadlineAt,
                "it timed out at its deadline, not before: terminalAt=" + waiter.getTerminalAt() + " deadline="
                        + deadlineAt);

        // The holder is still holding: nothing about this timeout depended on the resource freeing up.
        assertEquals(RemoteLockState.ACQUIRED, holder.getState());
        assertNotNull(manager.fromName("board-1").getRemoteLockedBy());
    }

    @Test
    void timedOutRecordRecordsTerminalTimestampAndSurvivesMaintenance(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");

        RemoteLockRecord holder = RemoteLockManager.get().enqueue(req("board-1"), null);
        assertEquals(RemoteLockState.ACQUIRED, holder.getState());

        RemoteLockRecord waiter =
                RemoteLockManager.get().enqueue(reqWithTimeout("board-1", 200L, "MILLISECONDS"), null);
        assertEquals(RemoteLockState.QUEUED, waiter.getState());
        assertEquals(0L, waiter.getTerminalAt(), "non-terminal record has no terminal timestamp");

        Thread.sleep(400);
        manager.checkTimeouts();

        assertEquals(RemoteLockState.FAILED, waiter.getState());
        assertEquals("LOCK_WAIT_TIMEOUT", waiter.getErrorCode());
        // Terminal-record TTL keys off when the record became terminal, not enqueue time. A record that
        // times out after a wait records terminalAt at the deadline (>= enqueuedAt), so a long
        // timeoutForAllocateResource cannot make the FAILED record look already-expired and be evicted
        // before a polling client can read the terminal state (regression: queued-expiry-poll-404).
        assertTrue(waiter.getTerminalAt() > 0L, "markFailed must record terminalAt");
        assertTrue(waiter.getTerminalAt() >= waiter.getEnqueuedAt(), "terminalAt is at/after enqueue");
        // A maintenance pass right after timing out must NOT evict the just-failed record.
        RemoteLockManager.get().doRun();
        assertNotNull(
                RemoteLockManager.get().find(waiter.getLockId()),
                "freshly-failed record must remain observable for the terminal TTL");
    }

    @Test
    void queuedRecordWithoutTimeoutSurvivesWithoutPolling(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");

        RemoteLockRecord first = RemoteLockManager.get().enqueue(req("board-1"), null);
        assertEquals(RemoteLockState.ACQUIRED, first.getState());

        // No allocate timeout (req() => 0 = wait forever) and the client never polls.
        RemoteLockRecord second = RemoteLockManager.get().enqueue(req("board-1"), null);
        assertEquals(RemoteLockState.QUEUED, second.getState());

        // B2: the GET poll no longer keeps the entry alive, so background scans must NOT
        // expire an un-polled QUEUED record (the old poll-keepalive GC is gone).
        for (int i = 0; i < 3; i++) {
            Thread.sleep(50);
            RemoteLockManager.get().doRun();
        }
        assertEquals(RemoteLockState.QUEUED, second.getState());

        // find() is the GET status path: a pure read that must not change state.
        assertEquals(
                RemoteLockState.QUEUED,
                RemoteLockManager.get().find(second.getLockId()).getState());

        // Promotion via the unified queue still works when the resource frees up.
        RemoteLockManager.get().release(first.getLockId());
        assertEquals(RemoteLockState.ACQUIRED, second.getState());
    }

    @Test
    void releaseSchedulesQueueMaintenanceForLocalWaiters(JenkinsRule j) {
        // Verify that release() does not throw and clears remoteLockedBy
        // (full local-waiter wake-up is tested by integration; this is a smoke check)
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");

        RemoteLockRecord record = RemoteLockManager.get().enqueue(req("board-1"), null);
        assertEquals(RemoteLockState.ACQUIRED, record.getState());
        assertNotNull(manager.fromName("board-1").getRemoteLockedBy());

        RemoteLockManager.get().release(record.getLockId());
        assertNull(manager.fromName("board-1").getRemoteLockedBy());
    }

    // -----------------------------------------------------------------------
    // M1C C-1: label-based extra entries (the M1B silent-drop regression)
    // -----------------------------------------------------------------------

    private static RemoteLockRequest reqWithExtra(
            String resource, String label, int quantity, String variable, List<RemoteLockRequest.ExtraResource> extra) {
        return new RemoteLockRequest(
                resource, label, quantity, variable, false, "SEQUENTIAL", false, extra, 0, 0, "MINUTES", null);
    }

    @Test
    void resourceWithExtraLabelEntryIsAcquiredAtomically(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("board-1", "remote-ok");
        manager.createResourceWithLabel("gpu-1", "gpu remote-ok");

        // lock(resource: 'board-1', extra: [[label: 'gpu', quantity: 1]])
        List<RemoteLockRequest.ExtraResource> extra = List.of(new RemoteLockRequest.ExtraResource(null, "gpu", 1));
        RemoteLockRecord record = RemoteLockManager.get().enqueue(reqWithExtra("board-1", null, 0, null, extra), null);

        assertEquals(RemoteLockState.ACQUIRED, record.getState());
        assertEquals(2, record.getAcquiredResourceNames().size());
        assertTrue(record.getAcquiredResourceNames().contains("board-1"));
        assertTrue(record.getAcquiredResourceNames().contains("gpu-1"));
        // The label-based extra resource MUST actually be locked (M1B dropped it silently).
        assertNotNull(manager.fromName("board-1").getRemoteLockedBy());
        assertNotNull(manager.fromName("gpu-1").getRemoteLockedBy());
    }

    @Test
    void resourceWithExtraLabelStaysQueuedWhenLabelBusy(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("board-1", "remote-ok");
        manager.createResourceWithLabel("gpu-1", "gpu remote-ok");

        // Pre-lock the only gpu resource
        RemoteLockRecord first = RemoteLockManager.get().enqueue(labelReq("gpu", 1, false), null);
        assertEquals(RemoteLockState.ACQUIRED, first.getState());

        List<RemoteLockRequest.ExtraResource> extra = List.of(new RemoteLockRequest.ExtraResource(null, "gpu", 1));
        RemoteLockRecord second = RemoteLockManager.get().enqueue(reqWithExtra("board-1", null, 0, null, extra), null);

        // Atomicity: nothing is partially locked while the extra label is unavailable
        assertEquals(RemoteLockState.QUEUED, second.getState());
        assertNull(manager.fromName("board-1").getRemoteLockedBy());
    }

    // Note: a degenerate "main label X + extra label X" (same label) request is intentionally NOT
    // pinned by a test. M1D resolves it through the SAME canonical path as local
    // lock(label:'X', extra:[[label:'X']]), whose cross-selector same-label behaviour is a known local
    // quirk (the extra's count is partly swallowed; see LockableResourcesManager getAvailableResources
    // isPreReserved FIXME). Remote now matches local exactly there — that is the point of M1D — so we do
    // not encode a remote-specific expectation for that degenerate case. The meaningful label-extra
    // coverage is resource + a DIFFERENT-label extra (resourceWithExtraLabelEntryIsAcquiredAtomically).

    @Test
    void extraLabelWithNoExposedCandidateFails(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("board-1", "remote-ok");

        List<RemoteLockRequest.ExtraResource> extra =
                List.of(new RemoteLockRequest.ExtraResource(null, "no-such-label", 1));
        RemoteLockRecord record = RemoteLockManager.get().enqueue(reqWithExtra("board-1", null, 0, null, extra), null);

        // M1E: an extra label with no exposed candidate is rejected up front (→ 404 UNKNOWN_LABEL);
        // nothing is partially locked.
        assertEquals(RemoteLockState.FAILED, record.getState());
        assertEquals("UNKNOWN_LABEL", record.getErrorCode());
        assertNull(manager.fromName("board-1").getRemoteLockedBy());
    }

    @Test
    void queuedExtraLabelIsPromotedWhenLabelFreed(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("board-1", "remote-ok");
        manager.createResourceWithLabel("gpu-1", "gpu remote-ok");

        RemoteLockRecord first = RemoteLockManager.get().enqueue(labelReq("gpu", 1, false), null);
        assertEquals(RemoteLockState.ACQUIRED, first.getState());

        List<RemoteLockRequest.ExtraResource> extra = List.of(new RemoteLockRequest.ExtraResource(null, "gpu", 1));
        RemoteLockRecord second = RemoteLockManager.get().enqueue(reqWithExtra("board-1", null, 0, null, extra), null);
        assertEquals(RemoteLockState.QUEUED, second.getState());

        // Freeing the gpu must promote the queued resource+label-extra request via the unified queue
        RemoteLockManager.get().release(first.getLockId());
        assertEquals(RemoteLockState.ACQUIRED, second.getState());
        assertNotNull(manager.fromName("board-1").getRemoteLockedBy());
        assertNotNull(manager.fromName("gpu-1").getRemoteLockedBy());
    }

    // -----------------------------------------------------------------------
    // M1C M-2: extra-only requests (local lock() permits them)
    // -----------------------------------------------------------------------

    @Test
    void extraOnlyRequestAcquiresExtraResources(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("board-1", "remote-ok");

        // lock(extra: [[resource: 'board-1']]) — no main resource/label
        List<RemoteLockRequest.ExtraResource> extra = List.of(new RemoteLockRequest.ExtraResource("board-1", null, 0));
        RemoteLockRecord record = RemoteLockManager.get().enqueue(reqWithExtra(null, null, 0, null, extra), null);

        assertEquals(RemoteLockState.ACQUIRED, record.getState());
        assertEquals(List.of("board-1"), record.getAcquiredResourceNames());
        assertNotNull(manager.fromName("board-1").getRemoteLockedBy());
    }

    // -----------------------------------------------------------------------
    // M1C C-2: releasing a QUEUED record must exclude it from later promotion
    // -----------------------------------------------------------------------

    @Test
    void releasingQueuedRecordPreventsLaterPromotion(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("board-1", "hw");

        RemoteLockRecord first = RemoteLockManager.get().enqueue(req("board-1"), null);
        assertEquals(RemoteLockState.ACQUIRED, first.getState());

        RemoteLockRecord queued = RemoteLockManager.get().enqueue(req("board-1"), null);
        assertEquals(RemoteLockState.QUEUED, queued.getState());

        // Release the QUEUED record: it must be terminal-marked so a later promotion cannot grab
        // the resource for an already-released record (the orphan-lock race, M1B 4-5 redux).
        RemoteLockManager.get().release(queued.getLockId());
        assertEquals(RemoteLockState.FAILED, queued.getState());
        assertEquals("RELEASED", queued.getErrorCode());

        // Now free board-1 — the released queue entry must NOT acquire it.
        RemoteLockManager.get().release(first.getLockId());
        assertNull(manager.fromName("board-1").getRemoteLockedBy());
    }

    // -----------------------------------------------------------------------
    // M1C follow-up: label with unspecified quantity (0) means ALL matching,
    // equivalent to local lock() ("0 means all"). Previously remote locked only 1.
    // -----------------------------------------------------------------------

    @Test
    void bareLabelLocksAllMatchingResources(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("board");
        manager.createResourceWithLabel("board-1", "board");
        manager.createResourceWithLabel("board-2", "board");
        manager.createResourceWithLabel("board-3", "board");

        // quantity 0 (unspecified) → lock ALL three, like local lock(label: 'board')
        RemoteLockRecord record = RemoteLockManager.get().enqueue(labelReq("board", 0, false), null);

        assertEquals(RemoteLockState.ACQUIRED, record.getState());
        assertEquals(3, record.getAcquiredResourceNames().size());
        assertNotNull(manager.fromName("board-1").getRemoteLockedBy());
        assertNotNull(manager.fromName("board-2").getRemoteLockedBy());
        assertNotNull(manager.fromName("board-3").getRemoteLockedBy());
    }

    @Test
    void bareLabelStaysQueuedUntilAllFreeThenLocksAll(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("board");
        manager.createResourceWithLabel("board-1", "board");
        manager.createResourceWithLabel("board-2", "board");

        // Pre-lock one of the two
        RemoteLockRecord holder = RemoteLockManager.get().enqueue(req("board-1"), null);
        assertEquals(RemoteLockState.ACQUIRED, holder.getState());

        // "all board" cannot proceed while board-1 is busy → QUEUED (no partial lock of board-2)
        RemoteLockRecord all = RemoteLockManager.get().enqueue(labelReq("board", 0, false), null);
        assertEquals(RemoteLockState.QUEUED, all.getState());
        assertNull(manager.fromName("board-2").getRemoteLockedBy());

        // Free board-1 → the "all" request now acquires BOTH
        RemoteLockManager.get().release(holder.getLockId());
        assertEquals(RemoteLockState.ACQUIRED, all.getState());
        assertEquals(2, all.getAcquiredResourceNames().size());
        assertNotNull(manager.fromName("board-1").getRemoteLockedBy());
        assertNotNull(manager.fromName("board-2").getRemoteLockedBy());
    }

    @Test
    void bareLabelExtraLocksAllMatching(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("main-1", "remote-ok");
        manager.createResourceWithLabel("gpu-1", "gpu remote-ok");
        manager.createResourceWithLabel("gpu-2", "gpu remote-ok");

        // main resource + extra [label gpu, quantity 0] → lock main + ALL gpu
        List<RemoteLockRequest.ExtraResource> extra = List.of(new RemoteLockRequest.ExtraResource(null, "gpu", 0));
        RemoteLockRecord record = RemoteLockManager.get().enqueue(reqWithExtra("main-1", null, 0, null, extra), null);

        assertEquals(RemoteLockState.ACQUIRED, record.getState());
        assertEquals(3, record.getAcquiredResourceNames().size());
        assertNotNull(manager.fromName("main-1").getRemoteLockedBy());
        assertNotNull(manager.fromName("gpu-1").getRemoteLockedBy());
        assertNotNull(manager.fromName("gpu-2").getRemoteLockedBy());
    }

    @Test
    void labelQuantityExceedingPoolStaysQueued(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("board");
        manager.createResourceWithLabel("board-1", "board");
        manager.createResourceWithLabel("board-2", "board");

        // quantity 3 with only 2 candidates → unsatisfiable, stays QUEUED (no partial lock), as local
        RemoteLockRecord record = RemoteLockManager.get().enqueue(labelReq("board", 3, false), null);
        assertEquals(RemoteLockState.QUEUED, record.getState());
        assertNull(manager.fromName("board-1").getRemoteLockedBy());
        assertNull(manager.fromName("board-2").getRemoteLockedBy());
    }

    // -----------------------------------------------------------------------
    // M1D: canonical-path delegation makes resource-property env vars and selectStrategy transparent.
    // M1E: exposure is the exposeLabel set (OR); unknown/unexposed selectors are rejected (→ 404).
    // -----------------------------------------------------------------------

    @Test
    void resourcePropertyEnvVarsArePropagated(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabelAndProperties("board-1", "hw", java.util.Map.of("IP", "10.0.0.7"));

        RemoteLockRecord record = RemoteLockManager.get().enqueue(reqWithVar("board-1", "RES"), null);

        assertEquals(RemoteLockState.ACQUIRED, record.getState());
        assertNotNull(record.getLockEnvVars());
        assertEquals("board-1", record.getLockEnvVars().get("RES"));
        assertEquals("board-1", record.getLockEnvVars().get("RES0"));
        // M1D: per-resource property env var, identical to local lock() (previously dropped by remote).
        assertEquals("10.0.0.7", record.getLockEnvVars().get("RES0_IP"));
    }

    @Test
    void propertyEnvVarsArePropagatedOnQueuePromotion(JenkinsRule j) {
        // L-3/L-5: the QUEUED→promotion path (RemoteQueueEntry.onAcquired) must build the same env vars,
        // including resource-property env vars, as the immediate-acquire path.
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabelAndProperties("board-1", "hw", java.util.Map.of("IP", "10.9.8.37"));

        RemoteLockRecord holder = RemoteLockManager.get().enqueue(req("board-1"), null);
        assertEquals(RemoteLockState.ACQUIRED, holder.getState());

        RemoteLockRecord waiter = RemoteLockManager.get().enqueue(reqWithVar("board-1", "RES"), null);
        assertEquals(RemoteLockState.QUEUED, waiter.getState());

        RemoteLockManager.get().release(holder.getLockId()); // promotes waiter via onAcquired
        assertEquals(RemoteLockState.ACQUIRED, waiter.getState());
        assertNotNull(waiter.getLockEnvVars());
        assertEquals("board-1", waiter.getLockEnvVars().get("RES0"));
        assertEquals("10.9.8.37", waiter.getLockEnvVars().get("RES0_IP"));
    }

    @Test
    void unexposedNamedResourceIsRejected(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("hw");
        manager.createResourceWithLabel("public-1", "hw"); // carries exposeLabel → exposed
        manager.createResource("internal-1"); // no exposeLabel → not exposed

        // exposed resource is acquired
        RemoteLockRecord exposed = RemoteLockManager.get().enqueue(req("public-1"), null);
        assertEquals(RemoteLockState.ACQUIRED, exposed.getState());

        // a resource that exists but is NOT exposed is rejected up front (→ 404 UNKNOWN_RESOURCE), not queued
        RemoteLockRecord hidden = RemoteLockManager.get().enqueue(req("internal-1"), null);
        assertEquals(RemoteLockState.FAILED, hidden.getState());
        assertEquals("UNKNOWN_RESOURCE", hidden.getErrorCode());
        assertNull(manager.fromName("internal-1").getRemoteLockedBy());
    }

    @Test
    void multipleExposeLabelsAreOredForExposure(JenkinsRule j) {
        // M1E: exposeLabel is a whitespace-separated set; a resource is exposed if it carries ANY of them.
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("gpu license");
        manager.createResourceWithLabel("gpu-1", "gpu");
        manager.createResourceWithLabel("lic-1", "license");
        manager.createResourceWithLabel("other-1", "other");

        // carries one of the exposeLabels → exposed and acquired
        assertEquals(
                RemoteLockState.ACQUIRED,
                RemoteLockManager.get().enqueue(req("gpu-1"), null).getState());
        assertEquals(
                RemoteLockState.ACQUIRED,
                RemoteLockManager.get().enqueue(req("lic-1"), null).getState());

        // carries none of the exposeLabels → rejected
        RemoteLockRecord other = RemoteLockManager.get().enqueue(req("other-1"), null);
        assertEquals(RemoteLockState.FAILED, other.getState());
        assertEquals("UNKNOWN_RESOURCE", other.getErrorCode());
    }

    @Test
    void inversePrecedenceTakesTheFirstPositionInTheRemoteQueue(JenkinsRule j) {
        // inversePrecedence is carried on the wire and kept on the request, but the remote queue only
        // looked at priority - so the parameter that makes a local lock() jump the queue did nothing here.
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("inv-1", "remote-ok");

        RemoteLockRecord holder = RemoteLockManager.get().enqueue(req("inv-1"), null);
        assertEquals(RemoteLockState.ACQUIRED, holder.getState());

        RemoteLockRecord first = RemoteLockManager.get().enqueue(req("inv-1"), null);
        RemoteLockRecord jumper = RemoteLockManager.get().enqueue(inverseReq("inv-1"), null);
        assertEquals(RemoteLockState.QUEUED, first.getState());
        assertEquals(RemoteLockState.QUEUED, jumper.getState());

        List<String> queued = manager.getCurrentRemoteQueueEntries().stream()
                .map(RemoteQueueEntry::getLockId)
                .collect(Collectors.toList());
        assertEquals(List.of(jumper.getLockId(), first.getLockId()), queued, "inversePrecedence goes first");

        // And the order is the one that actually gets promoted, not just the one that is displayed.
        RemoteLockManager.get().release(holder.getLockId());
        assertEquals(RemoteLockState.ACQUIRED, jumper.getState());
        assertEquals(RemoteLockState.QUEUED, first.getState());
    }

    @Test
    void pausingNewAcquiresDoesNotStopTheQueueFromDraining(JenkinsRule j) {
        // The switch gates the REST boundary only. Requests that were already accepted keep their place
        // and are still promoted, so an administrator can drain the server instead of stranding clients.
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("drain-1", "remote-ok");

        RemoteLockRecord holder = RemoteLockManager.get().enqueue(req("drain-1"), null);
        RemoteLockRecord waiter = RemoteLockManager.get().enqueue(req("drain-1"), null);
        assertEquals(RemoteLockState.ACQUIRED, holder.getState());
        assertEquals(RemoteLockState.QUEUED, waiter.getState());

        manager.setAcceptNewAcquires(false);
        RemoteLockManager.get().release(holder.getLockId());

        assertEquals(RemoteLockState.ACQUIRED, waiter.getState(), "a queued request still gets promoted");
    }

    @Test
    void releasedRecordStaysObservableUntilItsTtl(JenkinsRule j) {
        // A released record used to be dropped from the map at once, so the very next status poll got a
        // 404 - indistinguishable from "the server restarted and lost the lock".
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("rel-1", "remote-ok");

        RemoteLockRecord record = RemoteLockManager.get().enqueue(req("rel-1"), null);
        assertEquals(RemoteLockState.ACQUIRED, record.getState());

        RemoteLockManager.get().release(record.getLockId());

        RemoteLockRecord afterRelease = RemoteLockManager.get().find(record.getLockId());
        assertNotNull(afterRelease, "a released record must stay observable for the terminal TTL");
        assertEquals(RemoteLockState.FAILED, afterRelease.getState());
        assertEquals("RELEASED", afterRelease.getErrorCode());
        assertTrue(afterRelease.getTerminalAt() > 0L, "markFailed must record terminalAt");
        assertNull(manager.fromName("rel-1").getRemoteLockedBy(), "the resource is still freed");

        // A maintenance pass right after the release must not evict it either.
        RemoteLockManager.get().doRun();
        assertNotNull(RemoteLockManager.get().find(record.getLockId()));
    }

    @Test
    void releasingAQueuedRequestReportsItAsReleased(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("rel-2", "remote-ok");

        RemoteLockRecord holder = RemoteLockManager.get().enqueue(req("rel-2"), null);
        assertEquals(RemoteLockState.ACQUIRED, holder.getState());
        RemoteLockRecord waiter = RemoteLockManager.get().enqueue(req("rel-2"), null);
        assertEquals(RemoteLockState.QUEUED, waiter.getState());

        RemoteLockManager.get().release(waiter.getLockId());

        RemoteLockRecord afterRelease = RemoteLockManager.get().find(waiter.getLockId());
        assertNotNull(afterRelease, "a released queued request must stay observable, not vanish");
        assertEquals(RemoteLockState.FAILED, afterRelease.getState());
        assertEquals("RELEASED", afterRelease.getErrorCode());

        // It left the queue: freeing the resource must not hand it to the released request.
        RemoteLockManager.get().release(holder.getLockId());
        assertEquals(RemoteLockState.FAILED, afterRelease.getState());
        assertNull(manager.fromName("rel-2").getRemoteLockedBy());
    }

    @Test
    void releasingTwiceDoesNotFreeSomebodyElsesLock(JenkinsRule j) {
        // Now that the record survives the first release, a repeated (or late) release must be a no-op
        // rather than unlocking whatever holds the resource by then.
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("rel-3", "remote-ok");

        RemoteLockRecord first = RemoteLockManager.get().enqueue(req("rel-3"), null);
        assertEquals(RemoteLockState.ACQUIRED, first.getState());
        RemoteLockManager.get().release(first.getLockId());

        RemoteLockRecord second = RemoteLockManager.get().enqueue(req("rel-3"), null);
        assertEquals(RemoteLockState.ACQUIRED, second.getState());

        RemoteLockManager.get().release(first.getLockId()); // repeated release of the old lock

        assertEquals(RemoteLockState.ACQUIRED, second.getState());
        assertEquals(
                second.getLockId(),
                manager.fromName("rel-3").getRemoteLockedBy(),
                "the second holder must keep the resource");
    }

    @Test
    void lockCauseNamesTheRemoteHolder(JenkinsRule j) {
        // A remote lock has no build and no reservedTimestamp, so the generic branches used to render
        // "locked by null at <unknown>" - in the REST API and in the console of a locally waiting job.
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("cause-1", "remote-ok");

        RemoteLockRecord record = RemoteLockManager.get().enqueue(req("cause-1"), "jenkins-a");
        assertEquals(RemoteLockState.ACQUIRED, record.getState());

        LockableResource resource = manager.fromName("cause-1");
        assertNotNull(resource);

        String cause = resource.getLockCause();
        assertNotNull(cause);
        assertTrue(cause.contains("remote client jenkins-a"), cause);
        assertFalse(cause.contains("null"), cause);
        assertFalse(cause.contains("<unknown>"), cause);

        String detail = resource.getLockCauseDetail();
        assertNotNull(detail);
        assertTrue(detail.contains("remote client jenkins-a"), detail);
        assertTrue(detail.contains(record.getLockId()), detail);
        assertFalse(detail.contains("<unknown>"), detail);
    }

    @Test
    void lockCauseFallsBackToTheLockIdWhenTheRecordIsGone(JenkinsRule j) {
        // The record is transient: after a restart a still-locked resource has a lock id and nothing else.
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.createResource("orphan-1");
        LockableResource resource = manager.fromName("orphan-1");
        assertNotNull(resource);
        resource.setRemoteLockedBy("lost-lock-id");

        String cause = resource.getLockCause();
        assertNotNull(cause);
        assertTrue(cause.contains("remote lockId lost-lock-id"), cause);
        assertTrue(cause.contains("<unknown>"), cause);

        String detail = resource.getLockCauseDetail();
        assertNotNull(detail);
        assertTrue(detail.contains("remote lockId lost-lock-id"), detail);
    }

    // -----------------------------------------------------------------------
    // updateHeldResource: updateLock for a resource that a remote lock holds
    // -----------------------------------------------------------------------

    private static LockableResource exposed(String name) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel(name, "remote-ok");
        return manager.fromName(name);
    }

    /** An updateLock for {@code resource}, its options set through the step's own setters, as a pipeline does. */
    private static UpdateLockStep step(String resource, Consumer<UpdateLockStep> options) {
        UpdateLockStep step = new UpdateLockStep();
        step.setResource(resource);
        options.accept(step);
        return step;
    }

    private static RemoteLockManager.UpdateResult update(String lockId, UpdateLockStep update) {
        return RemoteLockManager.get().updateHeldResource(lockId, update);
    }

    private static RemoteLockManager.UpdateResult disable(String lockId, String resource, String cause) {
        return update(lockId, step(resource, s -> s.setDisabledCause(cause)));
    }

    @Test
    void aHolderDisablesItsResourceAndKeepsIt(JenkinsRule j) {
        LockableResource resource = exposed("res-a");
        RemoteLockRecord record = RemoteLockManager.get().enqueue(req("res-a"), "client-a");
        assertEquals(RemoteLockState.ACQUIRED, record.getState());

        assertEquals(RemoteLockManager.UpdateResult.UPDATED, disable(record.getLockId(), "res-a", "boom"));

        assertTrue(resource.isDisabled());
        assertEquals("[remote: client-a] boom", resource.getDisabledCause());
        // disabling never takes the resource away from its holder
        assertEquals(record.getLockId(), resource.getRemoteLockedBy());
        assertEquals(RemoteLockState.ACQUIRED, record.getState());

        RemoteLockManager.get().release(record.getLockId());
        assertTrue(resource.isFree());
        assertTrue(resource.isDisabled(), "released, but still disabled");
    }

    @Test
    void theOriginIsNamedEvenWithoutAClientId(JenkinsRule j) {
        LockableResource resource = exposed("res-a");
        RemoteLockRecord record = RemoteLockManager.get().enqueue(req("res-a"), null);

        disable(record.getLockId(), "res-a", "boom");

        assertEquals("[remote] boom", resource.getDisabledCause());
    }

    @Test
    void aHolderCanEnableItsResourceAgain(JenkinsRule j) {
        // the same as a local updateLock(disabledCause: null): trusted like a pipeline on this server
        LockableResource resource = exposed("res-a");
        RemoteLockRecord record = RemoteLockManager.get().enqueue(req("res-a"), "client-a");
        disable(record.getLockId(), "res-a", "boom");

        assertEquals(RemoteLockManager.UpdateResult.UPDATED, disable(record.getLockId(), "res-a", null));

        assertFalse(resource.isDisabled());
    }

    @Test
    void aWaiterQueuedBeforeTheDisableDoesNotGetTheReleasedResource(JenkinsRule j) {
        // The point of disabling from inside the lock: between "the holder says it is broken" and "the
        // holder releases it" nobody else may be handed the resource - least of all a waiter that was
        // already in the queue when the disable happened.
        LockableResource resource = exposed("res-a");
        RemoteLockRecord holder = RemoteLockManager.get().enqueue(req("res-a"), "client-a");
        RemoteLockRecord waiter = RemoteLockManager.get().enqueue(req("res-a"), "client-b");
        assertEquals(RemoteLockState.ACQUIRED, holder.getState());
        assertEquals(RemoteLockState.QUEUED, waiter.getState());

        disable(holder.getLockId(), "res-a", "boom");
        RemoteLockManager.get().release(holder.getLockId());

        assertEquals(RemoteLockState.QUEUED, waiter.getState(), "the waiter must not get a disabled resource");
        assertTrue(resource.isFree());
        assertNull(resource.getRemoteLockedBy());

        // enabling is the way back, and it lets the waiter take the resource
        LockableResourcesManager.get().setDisabledCause(resource, null);
        assertEquals(RemoteLockState.ACQUIRED, waiter.getState());
        assertEquals(waiter.getLockId(), resource.getRemoteLockedBy());
    }

    @Test
    void theOtherOptionsApplyAsForTheStep(JenkinsRule j) {
        LockableResource resource = exposed("res-a");
        resource.setLabelsFromString("remote-ok old");
        RemoteLockRecord record = RemoteLockManager.get().enqueue(req("res-a"), "client-a");

        update(record.getLockId(), step("res-a", s -> {
            s.setAddLabels("new more");
            s.setRemoveLabels("old");
            s.setSetNote("n");
        }));

        assertEquals(List.of("remote-ok", "new", "more"), resource.getLabelsAsList());
        assertEquals("n", resource.getNote());
    }

    @Test
    void createResourceChangesNothingForAResourceTheLockHolds(JenkinsRule j) {
        // locally, createResource is a no-op for a resource that exists; a held one always exists
        LockableResource resource = exposed("res-a");
        RemoteLockRecord record = RemoteLockManager.get().enqueue(req("res-a"), "client-a");

        assertEquals(RemoteLockManager.UpdateResult.UPDATED, update(record.getLockId(), step("res-a", s -> {
            s.setCreateResource(true);
            s.setSetNote("n");
        })));

        assertEquals("n", resource.getNote());
        assertFalse(resource.isEphemeral());
    }

    @Test
    void aRemoteUpdateNeverCreatesAResource(JenkinsRule j) {
        exposed("res-a");
        RemoteLockRecord record = RemoteLockManager.get().enqueue(req("res-a"), "client-a");

        assertEquals(
                RemoteLockManager.UpdateResult.NOT_HELD,
                update(record.getLockId(), step("brand-new", s -> s.setCreateResource(true))));

        assertNull(LockableResourcesManager.get().fromName("brand-new"), "a remote request must not create it");
    }

    @Test
    void deletingTheHeldResourceIsRefusedAsForTheStep(JenkinsRule j) {
        LockableResource resource = exposed("res-a");
        RemoteLockRecord record = RemoteLockManager.get().enqueue(req("res-a"), "client-a");

        IllegalStateException refused = assertThrows(
                IllegalStateException.class,
                () -> update(record.getLockId(), step("res-a", s -> s.setDeleteResource(true))));

        assertTrue(refused.getMessage().contains("currently locked or queued"), refused.getMessage());
        assertNotNull(LockableResourcesManager.get().fromName("res-a"));
        assertEquals(record.getLockId(), resource.getRemoteLockedBy());
    }

    @Test
    void onlyTheNamedResourceOfSeveralIsChanged(JenkinsRule j) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRemoteApiEnabled(true);
        manager.setExposeLabel("remote-ok");
        manager.createResourceWithLabel("res-a", "remote-ok plc");
        manager.createResourceWithLabel("res-b", "remote-ok plc");
        RemoteLockRecord record = RemoteLockManager.get().enqueue(labelReq("plc", 2, false), "client-a");
        assertEquals(RemoteLockState.ACQUIRED, record.getState());

        disable(record.getLockId(), "res-b", "boom");

        assertFalse(manager.fromName("res-a").isDisabled());
        assertTrue(manager.fromName("res-b").isDisabled());
    }

    @Test
    void aStaleLockCanStillUpdateLikeItCanRelease(JenkinsRule j) {
        // A lock whose state is unknown is still the holder's: it can say the resource is not to be handed
        // out again (release is accepted in STALE for the same reason).
        LockableResource resource = exposed("res-a");
        RemoteLockRecord record = RemoteLockManager.get().enqueue(req("res-a"), "client-a");
        record.markStale();
        assertEquals(RemoteLockState.STALE, record.getState());

        assertEquals(RemoteLockManager.UpdateResult.UPDATED, disable(record.getLockId(), "res-a", "boom"));
        assertTrue(resource.isDisabled());
    }

    @Test
    void aLockThatIsNotActiveCanNotUpdate(JenkinsRule j) {
        LockableResource resource = exposed("res-a");
        RemoteLockManager manager = RemoteLockManager.get();

        assertEquals(RemoteLockManager.UpdateResult.LOCK_NOT_ACTIVE, disable("no-such-lock", "res-a", "boom"));

        RemoteLockRecord holder = manager.enqueue(req("res-a"), "client-a");
        RemoteLockRecord waiter = manager.enqueue(req("res-a"), "client-b");
        assertEquals(RemoteLockState.QUEUED, waiter.getState());
        assertEquals(
                RemoteLockManager.UpdateResult.LOCK_NOT_ACTIVE,
                disable(waiter.getLockId(), "res-a", "boom"),
                "a queued request holds nothing");
        assertFalse(resource.isDisabled());

        manager.release(holder.getLockId());
        // the release promotes the waiter, so the resource is somebody else's now
        assertEquals(RemoteLockState.ACQUIRED, waiter.getState());
        assertEquals(
                RemoteLockManager.UpdateResult.LOCK_NOT_ACTIVE,
                disable(holder.getLockId(), "res-a", "boom"),
                "a released lock can not change a resource that has passed to another holder");
        assertFalse(resource.isDisabled());
    }

    @Test
    void aLockCanNotReachAResourceItDoesNotHold(JenkinsRule j) {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        exposed("res-a");
        lrm.createResourceWithLabel("res-other", "remote-ok");
        RemoteLockRecord record = RemoteLockManager.get().enqueue(req("res-a"), "client-a");

        assertEquals(RemoteLockManager.UpdateResult.NOT_HELD, disable(record.getLockId(), "res-other", "boom"));
        assertEquals(RemoteLockManager.UpdateResult.NOT_HELD, disable(record.getLockId(), "no-such-resource", "boom"));

        assertFalse(lrm.fromName("res-other").isDisabled(), "a lock must not reach a resource it does not hold");
        assertFalse(lrm.fromName("res-a").isDisabled());
    }
}
