package org.jenkins.plugins.lockableresources;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

import hudson.util.XStream2;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;

/** How {@link LockStatisticsRecorder} writes its counters to XML and reads them back. */
class LockStatisticsRecorderTest {

    private static final XStream2 XSTREAM = new XStream2();

    private static LockStatisticsRecorder roundTrip(LockStatisticsRecorder recorder, Map<String, Boolean> heldByBuild) {
        String xml = XSTREAM.toXML(recorder.save());
        LockStatisticsRecorder.Saved read = (LockStatisticsRecorder.Saved) XSTREAM.fromXML(xml);
        LockStatisticsRecorder restored = new LockStatisticsRecorder(1L);
        restored.restore(read, heldByBuild, 5000L);
        return restored;
    }

    @Test
    @Issue("141")
    void writesOneShortElementPerLockedResource() {
        LockStatisticsRecorder recorder = new LockStatisticsRecorder(1000L);
        recorder.acquired("board-1", 100L);
        recorder.released("board-1", 300L);
        recorder.waited("board-1", 40L);
        recorder.acquired("board-2", 100L);
        recorder.released("board-2", 100L);
        recorder.acquired("a<b&\"c", 100L);

        String xml = XSTREAM.toXML(recorder.save());

        assertThat(xml, containsString("since=\"1000\""));
        assertThat(xml, containsString("<r n=\"board-1\">1,1,200,1,40</r>"));
        assertThat(xml, containsString("<r n=\"board-2\">1,1,0,0,0</r>"));
        assertThat(xml, containsString("<r n=\"a&lt;b&amp;&quot;c\">1,0,0,0,0</r>"));
        assertThat("the start of a hold is not saved", xml, not(containsString("100</r>")));
    }

    @Test
    @Issue("141")
    void resourcesWithNoCountsAreLeftOut() {
        LockStatisticsRecorder recorder = new LockStatisticsRecorder(1000L);
        recorder.released("never-held", 100L);
        recorder.startWaiting("queue-1", 100L);

        String xml = XSTREAM.toXML(recorder.save());

        assertThat(xml, not(containsString("<r ")));
        assertThat(xml, not(containsString("queue-1")));
    }

    @Test
    @Issue("141")
    void restoreKeepsExistingResourcesOnlyAndClosesHoldsThatDidNotSurvive() {
        LockStatisticsRecorder recorder = new LockStatisticsRecorder(1000L);
        recorder.acquired("build-held", 100L);
        recorder.acquired("remote-held", 100L);
        recorder.acquired("deleted", 100L);
        recorder.released("deleted", 200L);

        Map<String, Boolean> heldByBuild = new LinkedHashMap<>();
        heldByBuild.put("build-held", true);
        heldByBuild.put("remote-held", false);
        LockStatisticsRecorder restored = roundTrip(recorder, heldByBuild);

        assertEquals(1000L, restored.get("build-held").getCountingSince());
        assertEquals(0, restored.get("deleted").getLockCount(), "a resource that no longer exists is dropped");

        LockStatistics remote = restored.get("remote-held");
        assertEquals(1, remote.getLockCount());
        assertEquals(1, remote.getUnlockCount(), "a hold that did not survive the restart has ended");
        assertEquals(0, remote.getTotalLockMillis());

        LockStatistics build = restored.get("build-held");
        assertEquals(1, build.getLockCount());
        assertEquals(0, build.getUnlockCount(), "the build still holds the resource");
        restored.released("build-held", 5300L);
        assertEquals(1, restored.get("build-held").getUnlockCount());
        assertEquals(300L, restored.get("build-held").getTotalLockMillis(), "counted from the load time");
    }

    @Test
    @Issue("141")
    void unreadableEntriesAreSkipped() {
        String xml = "<org.jenkins.plugins.lockableresources.LockStatisticsRecorder_-Saved since=\"-5\">"
                + "<r n=\"good\">3,3,30,1,10</r>"
                + "<r>1,1,1,1,1</r>"
                + "<r n=\"short\">1,1</r>"
                + "<r n=\"text\">a,b,c,d,e</r>"
                + "<r n=\"negative\">1,1,-1,0,0</r>"
                + "</org.jenkins.plugins.lockableresources.LockStatisticsRecorder_-Saved>";
        LockStatisticsRecorder.Saved read = (LockStatisticsRecorder.Saved) XSTREAM.fromXML(xml);
        LockStatisticsRecorder restored = new LockStatisticsRecorder(1L);
        Map<String, Boolean> heldByBuild = new LinkedHashMap<>();
        for (String name : Set.of("good", "short", "text", "negative")) {
            heldByBuild.put(name, false);
        }
        restored.restore(read, heldByBuild, 5000L);

        assertEquals(3, restored.get("good").getLockCount());
        assertEquals(30, restored.get("good").getTotalLockMillis());
        assertEquals(10, restored.get("good").getTotalQueueWaitMillis());
        assertEquals(0, restored.get("short").getLockCount());
        assertEquals(0, restored.get("text").getLockCount());
        assertEquals(0, restored.get("negative").getLockCount());
        assertEquals(5000L, restored.get("good").getCountingSince(), "an invalid start becomes the load time");
    }

    @Test
    @Issue("141")
    void retainOnlyDropsCountersOfMissingResources() {
        LockStatisticsRecorder recorder = new LockStatisticsRecorder(1000L);
        recorder.acquired("kept", 100L);
        recorder.acquired("gone", 100L);

        recorder.retainOnly(Set.of("kept"));

        assertEquals(1, recorder.get("kept").getLockCount());
        assertEquals(0, recorder.get("gone").getLockCount());
    }
}
