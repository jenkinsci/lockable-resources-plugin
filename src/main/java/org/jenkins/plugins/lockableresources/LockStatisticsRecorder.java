/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Counts lock and unlock events per resource name in memory, for {@link LockStatistics}. One instance
 * lives in {@link LockableResourcesManager}; nothing here is persisted.
 */
@Restricted(NoExternalUse.class)
public final class LockStatisticsRecorder {

    private final long countingSince;
    private final Map<String, Counters> counters = new ConcurrentHashMap<>();
    /** When each queued lock step started to wait, removed when it gets its resources or leaves the queue. */
    private final Map<StepContext, Long> waitingSince = new ConcurrentHashMap<>();

    LockStatisticsRecorder(long countingSince) {
        this.countingSince = countingSince;
    }

    /** The recorder of the running Jenkins, or null outside of a running Jenkins (plain unit tests). */
    @CheckForNull
    static LockStatisticsRecorder current() {
        if (Jenkins.getInstanceOrNull() == null) {
            return null;
        }
        return LockableResourcesManager.get().getStatisticsRecorder();
    }

    /** A build or a remote client got the resource. */
    void acquired(@NonNull String resourceName, long now) {
        Counters c = counters.computeIfAbsent(resourceName, k -> new Counters());
        synchronized (c) {
            c.lockCount++;
            c.heldSince = now;
        }
    }

    /** The resource was freed. A hold that started before the counting began is ignored. */
    void released(@NonNull String resourceName, long now) {
        Counters c = counters.get(resourceName);
        if (c == null) {
            return;
        }
        synchronized (c) {
            if (c.heldSince > 0) {
                c.unlockCount++;
                c.totalLockMillis += Math.max(0, now - c.heldSince);
                c.heldSince = 0;
            }
        }
    }

    /** An acquisition of the resource waited {@code waitMillis} in the lockable resources queue. */
    void waited(@NonNull String resourceName, long waitMillis) {
        Counters c = counters.computeIfAbsent(resourceName, k -> new Counters());
        synchronized (c) {
            c.queuedLockCount++;
            c.totalQueueWaitMillis += Math.max(0, waitMillis);
        }
    }

    /** A lock step entered the queue. */
    void startWaiting(@NonNull StepContext context, long now) {
        waitingSince.putIfAbsent(context, now);
    }

    /**
     * A lock step left the queue, with or without its resources.
     *
     * @return when it started to wait, or null when that is not known (e.g. it was queued before a restart)
     */
    @CheckForNull
    Long stopWaiting(@NonNull StepContext context) {
        return waitingSince.remove(context);
    }

    /** Drops the counters of resources that no longer exist. */
    void forget(@NonNull Collection<String> resourceNames) {
        for (String name : resourceNames) {
            counters.remove(name);
        }
    }

    @NonNull
    LockStatistics get(@NonNull String resourceName) {
        Counters c = counters.get(resourceName);
        if (c == null) {
            return new LockStatistics(0, 0, 0, 0, 0, countingSince);
        }
        synchronized (c) {
            return new LockStatistics(
                    c.lockCount,
                    c.unlockCount,
                    c.totalLockMillis,
                    c.queuedLockCount,
                    c.totalQueueWaitMillis,
                    countingSince);
        }
    }

    private static final class Counters {
        long lockCount;
        long unlockCount;
        long totalLockMillis;
        long queuedLockCount;
        long totalQueueWaitMillis;
        /** Start of the current hold, or 0 when the resource is free or its hold started before counting. */
        long heldSince;
    }
}
