package org.jenkins.plugins.lockableresources;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/** The lock statistics of a resource are kept across a Jenkins restart. */
class LockStatisticsRestartTest {

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @BeforeEach
    void enableSave() {
        // other test classes in the same JVM turn saving off
        System.clearProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE);
    }

    private static LockStatistics stats(String resourceName) {
        LockableResource resource = LockableResourcesManager.get().fromName(resourceName);
        assertNotNull(resource, resourceName);
        return resource.getStats();
    }

    private static void lockOnce(JenkinsRule j, String jobName, String resourceName) throws Exception {
        WorkflowJob p = j.createProject(WorkflowJob.class, jobName);
        p.setDefinition(
                new CpsFlowDefinition("lock('" + resourceName + "') { sleep(time: 100, unit: 'MILLISECONDS') }", true));
        j.buildAndAssertSuccess(p);
    }

    private static String savedXml(JenkinsRule j) throws Exception {
        return Files.readString(
                j.jenkins.getRootDir().toPath().resolve(LockableResourcesManager.class.getName() + ".xml"));
    }

    @Test
    @Issue("141")
    void statisticsSurviveRestart() throws Throwable {
        long[] before = new long[2];
        sessions.then(j -> {
            LockableResourcesManager.get().createResourceWithLabel("board-1", "board");
            LockableResourcesManager.get().createResourceWithLabel("board-2", "board");
            lockOnce(j, "flash-a", "board-1");
            lockOnce(j, "flash-b", "board-1");

            LockStatistics s = stats("board-1");
            assertEquals(2, s.getLockCount());
            assertEquals(2, s.getUnlockCount());
            assertThat(s.getTotalLockMillis(), greaterThanOrEqualTo(200L));
            before[0] = s.getTotalLockMillis();
            before[1] = s.getCountingSince();
        });

        sessions.then(j -> {
            String xml = savedXml(j);
            // released versions have a transient statisticsRecorder field that XStream would still fill
            assertThat(xml, not(containsString("statisticsRecorder")));
            assertThat(xml, containsString("<lockStatistics since=\"" + before[1] + "\">"));
            assertThat(xml, containsString("<r n=\"board-1\">2,2," + before[0] + ",0,0</r>"));
            assertThat("resources that were never locked are left out", xml, not(containsString("n=\"board-2\"")));

            LockStatistics s = stats("board-1");
            assertEquals(2, s.getLockCount(), "lock count after restart");
            assertEquals(2, s.getUnlockCount(), "unlock count after restart");
            assertEquals(before[0], s.getTotalLockMillis(), "total hold time after restart");
            assertEquals(before[1], s.getCountingSince(), "counting start after restart");
            assertEquals(0, stats("board-2").getLockCount());
            assertEquals(before[1], stats("board-2").getCountingSince());

            lockOnce(j, "flash-c", "board-1");
            assertEquals(3, stats("board-1").getLockCount());
            assertEquals(3, stats("board-1").getUnlockCount());
        });
    }

    @Test
    @Issue("141")
    void buildHoldAcrossRestartDoesNotCountTheDowntime() throws Throwable {
        long[] acquiredAt = new long[1];
        sessions.then(j -> {
            LockableResourcesManager.get().createResourceWithLabel("board-1", "board");
            WorkflowJob p = j.createProject(WorkflowJob.class, "flash");
            p.setDefinition(new CpsFlowDefinition("lock('board-1') { semaphore 'hold' }", true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("hold/1", b);
            acquiredAt[0] = System.currentTimeMillis();
            assertEquals(1, stats("board-1").getLockCount());
            assertEquals(0, stats("board-1").getUnlockCount());
            // time held before the restart, which is not counted
            Thread.sleep(1500);
        });

        sessions.then(j -> {
            WorkflowRun b =
                    j.jenkins.getItemByFullName("flash", WorkflowJob.class).getBuildByNumber(1);
            assertEquals(1, stats("board-1").getLockCount(), "hold started before the restart");
            assertEquals(0, stats("board-1").getUnlockCount(), "the build still holds the resource");
            SemaphoreStep.success("hold/1", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(b));
            long heldInTotal = System.currentTimeMillis() - acquiredAt[0];

            LockStatistics s = stats("board-1");
            assertEquals(1, s.getLockCount());
            assertEquals(1, s.getUnlockCount(), "the hold ended after the restart");
            assertThat(
                    "counted from the restart on: " + s.getTotalLockMillis() + " of " + heldInTotal,
                    s.getTotalLockMillis(),
                    lessThanOrEqualTo(heldInTotal - 1500));
        });
    }

    @Test
    @Issue("141")
    void remoteHoldAcrossRestartCountsAsEnded() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            lrm.createResourceWithLabel("board-1", "board");
            assertTrue(lrm.lockForRemote(List.of(lrm.fromName("board-1")), "remote-lock-1"));
            assertEquals(1, stats("board-1").getLockCount());
            assertEquals(0, stats("board-1").getUnlockCount());
        });

        sessions.then(j -> {
            // a remote lock does not survive a restart, so its hold has ended
            assertTrue(LockableResourcesManager.get().fromName("board-1").isFree());
            LockStatistics s = stats("board-1");
            assertEquals(1, s.getLockCount());
            assertEquals(1, s.getUnlockCount(), "no hold is open, so none may be counted as open");
            assertEquals(0, s.getTotalLockMillis(), "the end of the hold is not known");

            lockOnce(j, "flash", "board-1");
            s = stats("board-1");
            assertEquals(2, s.getLockCount());
            assertEquals(s.getLockCount(), s.getUnlockCount(), "lockCount - unlockCount = current holds (0)");
        });
    }

    @Test
    @Issue("141")
    void waitThatSpansRestartIsCounted() throws Throwable {
        sessions.then(j -> {
            LockableResourcesManager.get().createResourceWithLabel("board-1", "board");
            WorkflowJob holder = j.createProject(WorkflowJob.class, "holder");
            holder.setDefinition(new CpsFlowDefinition("lock('board-1') { semaphore 'hold' }", true));
            WorkflowJob waiter = j.createProject(WorkflowJob.class, "waiter");
            waiter.setDefinition(new CpsFlowDefinition("lock('board-1') { echo 'waiter inside' }", true));
            WorkflowRun h = holder.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("hold/1", h);
            WorkflowRun w = waiter.scheduleBuild2(0).waitForStart();
            j.waitForMessage("[board-1] is locked by build " + h.getFullDisplayName(), w);
        });

        sessions.then(j -> {
            SemaphoreStep.success("hold/1", null);
            WorkflowRun w =
                    j.jenkins.getItemByFullName("waiter", WorkflowJob.class).getBuildByNumber(1);
            j.assertBuildStatusSuccess(j.waitForCompletion(w));
            LockStatistics s = stats("board-1");
            assertEquals(1, s.getQueuedLockCount(), "the wait started before the restart");
            assertThat(s.getTotalQueueWaitMillis(), greaterThan(0L));
        });
    }

    @Test
    @Issue("141")
    void statisticsAreNotSavedWhenTurnedOff() throws Throwable {
        System.setProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE_STATISTICS, "true");
        try {
            sessions.then(j -> {
                LockableResourcesManager.get().createResourceWithLabel("board-1", "board");
                lockOnce(j, "flash", "board-1");
                assertEquals(1, stats("board-1").getLockCount(), "still counted in memory");
            });

            sessions.then(j -> {
                assertThat(savedXml(j), not(containsString("lockStatistics")));
                assertNotNull(LockableResourcesManager.get().fromName("board-1"));
                assertEquals(0, stats("board-1").getLockCount());
            });
        } finally {
            System.clearProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE_STATISTICS);
        }
    }

    @Test
    @Issue("141")
    void xmlWithoutStatisticsStillLoads() throws Throwable {
        sessions.then(j -> {
            try (var xml = getClass().getResourceAsStream("legacy-resources.xml")) {
                assertNotNull(xml);
                Files.copy(
                        xml,
                        j.jenkins.getRootDir().toPath().resolve(LockableResourcesManager.class.getName() + ".xml"),
                        StandardCopyOption.REPLACE_EXISTING);
            }
        });

        long[] countingSince = new long[1];
        sessions.then(j -> {
            LockStatistics s = stats("legacy-device");
            assertEquals(0, s.getLockCount());
            assertThat(s.getCountingSince(), greaterThan(0L));
            countingSince[0] = s.getCountingSince();
            lockOnce(j, "flash", "legacy-device");
            assertEquals(1, stats("legacy-device").getLockCount());
        });

        sessions.then(j -> {
            assertEquals(1, stats("legacy-device").getLockCount());
            assertEquals(1, stats("legacy-device").getUnlockCount());
            assertEquals(countingSince[0], stats("legacy-device").getCountingSince());
            assertEquals(
                    "operator",
                    LockableResourcesManager.get().fromName("legacy-printer").getReservedBy());
        });
    }
}
