package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;

class LockStepExecutionWaitTimeFormatTest {

    @Test
    @Issue("178")
    void formatDuration() {
        assertEquals("0:00:00", LockStepExecution.formatDuration(0));
        assertEquals("0:00:00", LockStepExecution.formatDuration(999));
        assertEquals("0:00:59", LockStepExecution.formatDuration(59_999));
        assertEquals("0:01:00", LockStepExecution.formatDuration(60_000));
        assertEquals("1:01:01", LockStepExecution.formatDuration(3_661_000));
        assertEquals("100:00:05", LockStepExecution.formatDuration(360_005_000L));
        assertEquals("0:00:00", LockStepExecution.formatDuration(-5_000));
    }

    @Test
    @Issue("178")
    void formatWaitTime() {
        long now = 1_700_000_000_000L;
        assertEquals("after 0:00:00", LockStepExecution.formatWaitTime(LockStepExecution.NOT_QUEUED, now));
        assertEquals("after 0:02:05", LockStepExecution.formatWaitTime(now - 125_000, now));
        // the clock moved back while the request was queued
        assertEquals("after 0:00:00", LockStepExecution.formatWaitTime(now + 5_000, now));
        // queue entry saved without a queue time
        assertEquals("after an unknown wait time", LockStepExecution.formatWaitTime(0, now));
    }
}
