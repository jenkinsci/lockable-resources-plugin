package org.jenkins.plugins.lockableresources.actions;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.model.Action;
import hudson.model.Api;
import hudson.model.Run;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import net.jcip.annotations.GuardedBy;
import org.jenkins.plugins.lockableresources.Messages;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.export.Exported;
import org.kohsuke.stapler.export.ExportedBean;

// -----------------------------------------------------------------------------
/** BuildAction for lockable resources.
 * Shows usage of resources in the build page.
 * url: jobUrl/buildNr/locked-resources/
 * Remote API: jobUrl/buildNr/locked-resources/api/json
 */
@ExportedBean
@Restricted(NoExternalUse.class)
public class LockedResourcesBuildAction implements Action {

    @GuardedBy("logs")
    private List<LogEntry> logs;

    @GuardedBy("resourcesInUse")
    private List<String> resourcesInUse;

    /**
     * Resources recorded by plugin versions up to 1301, read from old {@code build.xml} files.
     * Never filled for new builds; copied on save so the old data is kept.
     */
    @CheckForNull
    private List<ResourcePOJO> lockedResources;

    /**
     * Resources that the {@code unlock} step released before their lock block ended, one entry per lock
     * block and resource ({@code <holder entry>|<resource name>}). The block end takes its entries out, so
     * it does not log a second release for them. {@code null} in builds saved by older versions.
     */
    @GuardedBy("this")
    private List<String> releasedEarly;

    public LockedResourcesBuildAction() {
        this.logs = new ArrayList<>();
        this.resourcesInUse = new ArrayList<>();
    }

    // -------------------------------------------------------------------------
    @Override
    public String getIconFileName() {
        return LockableResourcesRootAction.ICON;
    }

    // -------------------------------------------------------------------------
    @Override
    public String getDisplayName() {
        return Messages.LockedResourcesBuildAction_displayName();
    }

    // -------------------------------------------------------------------------
    @Override
    public String getUrlName() {
        return "locked-resources";
    }

    /**
     * Exposes this page through the Jenkins remote API.
     * Present only on builds that locked a resource; other builds have no such action.
     */
    public Api getApi() {
        return new Api(this);
    }

    public List<String> getCurrentUsedResourceNames() {
        synchronized (this) {
            if (resourcesInUse == null) {
                resourcesInUse = new ArrayList<>();
            }
            return resourcesInUse;
        }
    }

    public void addUsedResources(List<String> resourceNames) {
        ensureListsInitialized();
        synchronized (this.resourcesInUse) {
            resourcesInUse.addAll(resourceNames);
        }
    }

    public void removeUsedResources(List<String> resourceNames) {
        ensureListsInitialized();
        synchronized (this.resourcesInUse) {
            resourcesInUse.removeAll(resourceNames);
        }
    }

    public static LockedResourcesBuildAction findAndInitAction(final Run<?, ?> build) {
        if (build == null) {
            return null;
        }
        LockedResourcesBuildAction action;
        final Object lock = build.getId();
        // It is very difficult to guarantee correct operation when synchronizing on a parameter.
        // There is no control over the identity, visibility, or lifecycle of that object.
        synchronized (lock) {
            List<LockedResourcesBuildAction> actions = build.getActions(LockedResourcesBuildAction.class);

            if (actions.isEmpty()) {
                action = new LockedResourcesBuildAction();
                build.addAction(action);
            } else {
                action = actions.get(0);
            }
        }
        return action;
    }

    public static void addLog(
            final Run<?, ?> build, final List<String> resourceNames, final String step, final String action) {

        for (String resourceName : resourceNames) addLog(build, resourceName, step, action);
    }

    /**
     * As {@link #addLog(Run, List, String, String)}, recording the share id of the lock block.
     *
     * @param shareId share id of the lock block, or {@code null} when the block has none
     */
    @Restricted(NoExternalUse.class)
    public static void addLog(
            final Run<?, ?> build,
            final List<String> resourceNames,
            final String step,
            final String action,
            @CheckForNull final String shareId) {

        LockedResourcesBuildAction buildAction = findAndInitAction(build);
        for (String resourceName : resourceNames) {
            buildAction.addLog(resourceName, step, action, shareId);
        }
    }

    public static void addLog(
            final Run<?, ?> build, final String resourceName, final String step, final String action) {

        LockedResourcesBuildAction buildAction = findAndInitAction(build);

        buildAction.addLog(resourceName, step, action);
    }

    public void addLog(final String resourceName, final String step, final String action) {
        addLog(resourceName, step, action, null);
    }

    @Restricted(NoExternalUse.class)
    public void addLog(
            final String resourceName, final String step, final String action, @CheckForNull final String shareId) {
        ensureListsInitialized();
        synchronized (this.logs) {
            this.logs.add(new LogEntry(step, action, resourceName, shareId));
        }
    }

    @Exported(name = "logs")
    @Restricted(NoExternalUse.class)
    public List<LogEntry> getReadOnlyLogs() {
        ensureListsInitialized();
        synchronized (this.logs) {
            return new ArrayList<>(Collections.unmodifiableCollection(this.logs));
        }
    }

    /**
     * Resources recorded by plugin versions up to 1301. Empty for builds run with newer versions.
     */
    @Restricted(NoExternalUse.class)
    public List<ResourcePOJO> getLegacyResources() {
        List<ResourcePOJO> legacy = lockedResources;
        return legacy == null ? Collections.emptyList() : Collections.unmodifiableList(legacy);
    }

    @Exported(name = "resourcesInUse")
    @Restricted(NoExternalUse.class)
    public List<String> getReadOnlyResourcesInUse() {
        ensureListsInitialized();
        synchronized (this.resourcesInUse) {
            return new ArrayList<>(Collections.unmodifiableCollection(this.resourcesInUse));
        }
    }

    /** Copy constructor, primarily for {@link #writeReplace} */
    private LockedResourcesBuildAction(LockedResourcesBuildAction other) {
        this();
        if (other == null) {
            return;
        }

        // Defensive for old/corrupted deserialized state where fields may be null.
        synchronized (other) {
            if (other.logs != null) {
                synchronized (other.logs) {
                    this.logs.addAll(other.logs);
                }
            }
            if (other.resourcesInUse != null) {
                synchronized (other.resourcesInUse) {
                    this.resourcesInUse.addAll(other.resourcesInUse);
                }
            }
            if (other.lockedResources != null && !other.lockedResources.isEmpty()) {
                this.lockedResources = new ArrayList<>(other.lockedResources);
            }
            if (other.releasedEarly != null && !other.releasedEarly.isEmpty()) {
                this.releasedEarly = new ArrayList<>(other.releasedEarly);
            }
        }
    }

    /** Records that the {@code unlock} step released {@code resourceName} of the lock block {@code holderEntry}. */
    @Restricted(NoExternalUse.class)
    public synchronized void markReleasedEarly(final String holderEntry, final String resourceName) {
        if (releasedEarly == null) {
            releasedEarly = new ArrayList<>();
        }
        String key = holderEntry + "|" + resourceName;
        if (!releasedEarly.contains(key)) {
            releasedEarly.add(key);
        }
    }

    /**
     * Takes out the mark of {@link #markReleasedEarly}.
     *
     * @return {@code true} when the {@code unlock} step released the resource of this lock block
     */
    @Restricted(NoExternalUse.class)
    public synchronized boolean takeReleasedEarly(final String holderEntry, final String resourceName) {
        return releasedEarly != null && releasedEarly.remove(holderEntry + "|" + resourceName);
    }

    private synchronized void ensureListsInitialized() {
        if (logs == null) {
            logs = new ArrayList<>();
        }
        if (resourcesInUse == null) {
            resourcesInUse = new ArrayList<>();
        }
    }
    /**
     * Ensure iteration during XStream marshalling is also synchronized,
     * otherwise we tend to get {@link java.util.ConcurrentModificationException}.<br/>
     *
     * The recommended approach is to copy-on-write the properties so a
     * snapshot can always be scraped consistently. But this can be costly
     * at run-time, so we use the next-best option: produce a consistent
     * replica of the current object for actual saving only on demand.<br/>
     *
     * This method is found by XStream via reflection.<br/>
     */
    protected synchronized Object writeReplace() {
        return new LockedResourcesBuildAction(this);
    }

    // Visibility 2 keeps name, step, action, and timeStamp in the default
    // /locked-resources/api/json response. Visibility 1 is pruned one level down.
    @ExportedBean(defaultVisibility = 2)
    public static class LogEntry {

        private final String step;
        private final String action;
        private final String resourceName;
        private final long timeStamp;

        /**
         * Share id of the lock block ({@code lock(shareId: ...)}); {@code null} when the block has
         * none and for entries written by older versions.
         */
        @CheckForNull
        private final String shareId;

        @Restricted(NoExternalUse.class)
        public LogEntry(final String step, final String action, final String resourceName) {
            this(step, action, resourceName, null);
        }

        @Restricted(NoExternalUse.class)
        public LogEntry(
                final String step, final String action, final String resourceName, @CheckForNull final String shareId) {
            this.step = step;
            this.action = action;
            this.resourceName = resourceName;
            this.shareId = shareId;
            this.timeStamp = new Date().getTime();
        }

        // ---------------------------------------------------------------------
        @Exported
        @Restricted(NoExternalUse.class)
        public String getName() {
            return this.resourceName;
        }

        // ---------------------------------------------------------------------
        @Exported
        @Restricted(NoExternalUse.class)
        public String getStep() {
            return this.step;
        }

        // ---------------------------------------------------------------------
        @Exported
        @Restricted(NoExternalUse.class)
        public String getAction() {
            return this.action;
        }

        // ---------------------------------------------------------------------
        @Exported
        @Restricted(NoExternalUse.class)
        @CheckForNull
        public String getShareId() {
            return this.shareId;
        }

        // ---------------------------------------------------------------------
        @Exported
        @Restricted(NoExternalUse.class)
        public Date getTimeStamp() {
            return new Date(this.timeStamp);
        }
    }

    /** A resource as recorded by plugin versions up to 1301. */
    @Restricted(NoExternalUse.class)
    public static class ResourcePOJO {

        private String name;
        private String description;
        private int count;

        public ResourcePOJO(String name, String description, int count) {
            this.name = name;
            this.description = description;
            this.count = count;
        }

        public String getName() {
            return name;
        }

        public String getDescription() {
            return description;
        }

        /** How many times the build locked the resource. */
        public int getCounter() {
            return count;
        }

        /** Versions before 1212 did not record the count; each such entry was one lock. */
        protected Object readResolve() {
            if (count <= 0) {
                count = 1;
            }
            return this;
        }
    }
}
