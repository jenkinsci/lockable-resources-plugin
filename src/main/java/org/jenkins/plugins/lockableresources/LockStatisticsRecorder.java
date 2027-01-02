/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import com.thoughtworks.xstream.converters.Converter;
import com.thoughtworks.xstream.converters.MarshallingContext;
import com.thoughtworks.xstream.converters.UnmarshallingContext;
import com.thoughtworks.xstream.io.HierarchicalStreamReader;
import com.thoughtworks.xstream.io.HierarchicalStreamWriter;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Counts lock and unlock events per resource name, for {@link LockStatistics}. One instance lives in
 * {@link LockableResourcesManager}. The manager writes the counters to its XML file as a {@link Saved}
 * snapshot when it saves anyway, and reads them back in {@link #restore}. The start of the current hold
 * and the queue wait starts are not saved.
 */
@Restricted(NoExternalUse.class)
public final class LockStatisticsRecorder {

    private static final Logger LOGGER = Logger.getLogger(LockStatisticsRecorder.class.getName());

    private volatile long countingSince;
    private final Map<String, Counters> counters = new ConcurrentHashMap<>();
    /**
     * When each queued lock step started to wait, by queue entry id, removed when it gets its resources or
     * leaves the queue. Keyed by id and not by step context: a context read back from disk at startup has
     * no execution yet, and hashing it throws.
     */
    private final Map<String, Long> waitingSince = new ConcurrentHashMap<>();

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

    /** A lock step entered the queue, as the queue entry with this id. */
    void startWaiting(@NonNull String queueId, long now) {
        waitingSince.putIfAbsent(queueId, now);
    }

    /**
     * The queue entry with this id left the queue, with or without its resources.
     *
     * @return when it started to wait, or null when that is not known (e.g. it was queued before a restart)
     */
    @CheckForNull
    Long stopWaiting(@NonNull String queueId) {
        return waitingSince.remove(queueId);
    }

    /** Drops the counters of resources that no longer exist. */
    void forget(@NonNull Collection<String> resourceNames) {
        for (String name : resourceNames) {
            counters.remove(name);
        }
    }

    /** The counters to write to the XML file. Resources whose counts are all zero are left out. */
    @NonNull
    Saved save() {
        Map<String, long[]> values = new LinkedHashMap<>();
        for (Map.Entry<String, Counters> e : counters.entrySet()) {
            Counters c = e.getValue();
            synchronized (c) {
                if (c.lockCount != 0 || c.unlockCount != 0 || c.queuedLockCount != 0) {
                    values.put(e.getKey(), new long[] {
                        c.lockCount, c.unlockCount, c.totalLockMillis, c.queuedLockCount, c.totalQueueWaitMillis
                    });
                }
            }
        }
        return new Saved(countingSince, values);
    }

    /**
     * Replaces the counters with the ones read from the XML file, keeping only the resources that
     * exist. A hold that was open when the file was saved goes on only when its resource is still held
     * by a build; it then counts from {@code now}, so the time Jenkins was down is not counted. Any
     * other open hold (a remote lock, which does not survive a restart) is counted as ended, with no
     * time added.
     *
     * @param saved what was read from the XML file
     * @param heldByBuild name of every resource that exists, mapped to true when a build holds it
     * @param now the load time
     */
    void restore(@NonNull Saved saved, @NonNull Map<String, Boolean> heldByBuild, long now) {
        countingSince = saved.countingSince > 0 ? saved.countingSince : now;
        counters.clear();
        for (Map.Entry<String, long[]> e : saved.values.entrySet()) {
            Boolean held = heldByBuild.get(e.getKey());
            if (held == null) {
                continue; // the resource no longer exists
            }
            long[] v = e.getValue();
            Counters c = new Counters();
            c.lockCount = v[0];
            c.unlockCount = v[1];
            c.totalLockMillis = v[2];
            c.queuedLockCount = v[3];
            c.totalQueueWaitMillis = v[4];
            if (c.lockCount > c.unlockCount) {
                if (held) {
                    c.heldSince = now;
                } else {
                    c.unlockCount = c.lockCount;
                }
            }
            counters.put(e.getKey(), c);
        }
    }

    /** Drops the counters of every resource whose name is not in {@code resourceNames}. */
    void retainOnly(@NonNull Set<String> resourceNames) {
        counters.keySet().retainAll(resourceNames);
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

    /**
     * The counters as they are written to the XML file. {@link ConverterImpl} writes one short element
     * per resource, {@code <r n="name">lockCount,unlockCount,totalLockMillis,queuedLockCount,totalQueueWaitMillis</r>},
     * to keep the file small: it is rewritten on every save.
     */
    @Restricted(NoExternalUse.class)
    public static final class Saved {
        private final long countingSince;
        private final Map<String, long[]> values;

        Saved(long countingSince, @NonNull Map<String, long[]> values) {
            this.countingSince = countingSince;
            this.values = values;
        }

        /** Found by XStream through its name. */
        @Restricted(NoExternalUse.class)
        public static final class ConverterImpl implements Converter {

            private static final int FIELDS = 5;

            @Override
            public boolean canConvert(Class type) {
                return type == Saved.class;
            }

            @Override
            public void marshal(Object source, HierarchicalStreamWriter writer, MarshallingContext context) {
                Saved saved = (Saved) source;
                writer.addAttribute("since", Long.toString(saved.countingSince));
                for (Map.Entry<String, long[]> e : saved.values.entrySet()) {
                    StringBuilder b = new StringBuilder();
                    for (long v : e.getValue()) {
                        if (b.length() > 0) {
                            b.append(',');
                        }
                        b.append(v);
                    }
                    writer.startNode("r");
                    writer.addAttribute("n", e.getKey());
                    writer.setValue(b.toString());
                    writer.endNode();
                }
            }

            @Override
            public Object unmarshal(HierarchicalStreamReader reader, UnmarshallingContext context) {
                long since = parse(reader.getAttribute("since"));
                Map<String, long[]> values = new LinkedHashMap<>();
                while (reader.hasMoreChildren()) {
                    reader.moveDown();
                    String name = reader.getAttribute("n");
                    long[] v = parseValues(reader.getValue());
                    if (name != null && v.length == FIELDS) {
                        values.put(name, v);
                    } else {
                        LOGGER.warning("Skipping unreadable lock statistics entry for resource " + name);
                    }
                    reader.moveUp();
                }
                return new Saved(since, values);
            }

            private static long parse(@CheckForNull String value) {
                try {
                    return value == null ? 0 : Long.parseLong(value.trim());
                } catch (NumberFormatException e) {
                    return 0;
                }
            }

            /** The five values, or an empty array when the text is not five numbers of zero or more. */
            @NonNull
            private static long[] parseValues(@CheckForNull String value) {
                if (value == null) {
                    return new long[0];
                }
                String[] parts = value.split(",", -1);
                if (parts.length != FIELDS) {
                    return new long[0];
                }
                long[] v = new long[FIELDS];
                try {
                    for (int i = 0; i < FIELDS; i++) {
                        v[i] = Long.parseLong(parts[i].trim());
                        if (v[i] < 0) {
                            return new long[0];
                        }
                    }
                } catch (NumberFormatException e) {
                    return new long[0];
                }
                return v;
            }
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
