package org.jenkins.plugins.lockableresources.actions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class QueueRequestGroupTest {

    // "Aa", "BB" and "C#" have the same String hash code, so they start from the same color.
    private static final int SHARED = Math.floorMod("Aa".hashCode(), LockableResourcesRootAction.REQUEST_COLORS);

    @Test
    void rowsOfOneRequestShareCountsAndColor() {
        List<LockableResourcesRootAction.RequestGroup> groups =
                LockableResourcesRootAction.groupRequests(List.of("Aa", "Aa", "single", "Aa"));

        assertEquals(3, groups.get(0).rows);
        assertEquals(1, groups.get(0).row);
        assertEquals(2, groups.get(1).row);
        assertEquals(3, groups.get(3).row, "a row counts its place in the request, not in the queue");
        assertEquals(SHARED, groups.get(0).color);
        assertEquals(SHARED, groups.get(3).color);
        assertEquals(1, groups.get(2).rows, "a one row request is not grouped");
        assertEquals(1, groups.get(2).row);
    }

    @Test
    void aSplitRequestWithTheColorOfThePreviousOneTakesTheNextColor() {
        assertEquals("Aa".hashCode(), "BB".hashCode());
        assertEquals("Aa".hashCode(), "C#".hashCode());

        List<LockableResourcesRootAction.RequestGroup> groups =
                LockableResourcesRootAction.groupRequests(List.of("Aa", "Aa", "single", "BB", "BB", "C#", "C#"));

        assertEquals(SHARED, groups.get(0).color);
        int next = (SHARED + 1) % LockableResourcesRootAction.REQUEST_COLORS;
        assertEquals(next, groups.get(3).color, "a one row request in between does not stop the step");
        assertEquals(next, groups.get(4).color);
        assertEquals(SHARED, groups.get(5).color, "only the split request just before counts");
        assertNotEquals(groups.get(3).color, groups.get(5).color);
    }

    @Test
    void theColorMovesWhenTheRequestAheadLeaves() {
        List<LockableResourcesRootAction.RequestGroup> before =
                LockableResourcesRootAction.groupRequests(List.of("Aa", "Aa", "BB", "BB"));
        List<LockableResourcesRootAction.RequestGroup> after =
                LockableResourcesRootAction.groupRequests(List.of("BB", "BB"));

        assertEquals((SHARED + 1) % LockableResourcesRootAction.REQUEST_COLORS, before.get(2).color);
        assertEquals(SHARED, after.get(0).color);
    }
}
