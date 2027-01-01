/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import org.kohsuke.stapler.export.Exported;
import org.kohsuke.stapler.export.ExportedBean;

/**
 * Lock statistics of one resource, counted since {@link #getCountingSince()} (the first start of the
 * plugin with these statistics). They are saved with the resources, so they survive a restart, unless
 * the {@code org.jenkins.plugins.lockableresources.DISABLE_SAVE_STATISTICS} system property is true.
 * They are dropped when the resource is deleted.
 *
 * <p>Across a restart: a hold of a build that still holds the resource after the restart goes on, and
 * its time is counted from the restart, so the time Jenkins was down is not counted. Any other hold
 * that was open (a remote lock, which does not survive a restart) is counted as ended, and its time is
 * not added. A queue wait that spans a restart is counted from when the lock step was queued.
 *
 * <p>A hold is counted when it starts ({@link #getLockCount()}) and when it ends ({@link
 * #getUnlockCount()}, {@link #getTotalLockMillis()}). Holds that started before the counting began
 * are not counted at all. A hold lasts from the moment a build or a remote client gets the resource
 * until the resource is freed, so it includes a release delay and all blocks of a shared hold.
 *
 * <p>Queue wait is counted only for acquisitions that had to wait in the lockable resources queue:
 * a {@code lock} step or a remote lock request that found the resource busy. Acquisitions that got
 * the resource right away, and freestyle builds (which wait in the Jenkins build queue), are not
 * part of {@link #getQueuedLockCount()}.
 */
@ExportedBean(defaultVisibility = 999)
public final class LockStatistics {

    private final long lockCount;
    private final long unlockCount;
    private final long totalLockMillis;
    private final long queuedLockCount;
    private final long totalQueueWaitMillis;
    private final long countingSince;

    public LockStatistics(
            long lockCount,
            long unlockCount,
            long totalLockMillis,
            long queuedLockCount,
            long totalQueueWaitMillis,
            long countingSince) {
        this.lockCount = lockCount;
        this.unlockCount = unlockCount;
        this.totalLockMillis = totalLockMillis;
        this.queuedLockCount = queuedLockCount;
        this.totalQueueWaitMillis = totalQueueWaitMillis;
        this.countingSince = countingSince;
    }

    /** Number of holds that started since {@link #getCountingSince()}. */
    @Exported
    public long getLockCount() {
        return lockCount;
    }

    /** Number of counted holds that have ended. */
    @Exported
    public long getUnlockCount() {
        return unlockCount;
    }

    /** Sum of the durations of the ended holds, in milliseconds. */
    @Exported
    public long getTotalLockMillis() {
        return totalLockMillis;
    }

    /** {@link #getTotalLockMillis()} divided by {@link #getUnlockCount()}, or 0 when no hold has ended. */
    @Exported
    public long getAverageLockMillis() {
        return unlockCount == 0 ? 0 : totalLockMillis / unlockCount;
    }

    /** Number of acquisitions that had to wait in the lockable resources queue first. */
    @Exported
    public long getQueuedLockCount() {
        return queuedLockCount;
    }

    /** Sum of the queue waits of those acquisitions, in milliseconds. */
    @Exported
    public long getTotalQueueWaitMillis() {
        return totalQueueWaitMillis;
    }

    /** {@link #getTotalQueueWaitMillis()} divided by {@link #getQueuedLockCount()}, or 0 when nothing waited. */
    @Exported
    public long getAverageQueueWaitMillis() {
        return queuedLockCount == 0 ? 0 : totalQueueWaitMillis / queuedLockCount;
    }

    /** Epoch milliseconds when the counting started. */
    @Exported
    public long getCountingSince() {
        return countingSince;
    }
}
