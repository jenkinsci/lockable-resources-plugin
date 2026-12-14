package org.jenkins.plugins.lockableresources.actions;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.Util;
import hudson.model.Api;
import hudson.model.Descriptor;
import hudson.model.RootAction;
import hudson.model.Run;
import hudson.security.AccessDeniedException3;
import hudson.security.Permission;
import hudson.security.PermissionGroup;
import hudson.security.PermissionScope;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import org.jenkins.plugins.lockableresources.FreeDeadJobs;
import org.jenkins.plugins.lockableresources.LockHolder;
import org.jenkins.plugins.lockableresources.LockableResource;
import org.jenkins.plugins.lockableresources.LockableResourceProperty;
import org.jenkins.plugins.lockableresources.LockableResourcesManager;
import org.jenkins.plugins.lockableresources.Messages;
import org.jenkins.plugins.lockableresources.RemoteConnection;
import org.jenkins.plugins.lockableresources.ResourceGroup;
import org.jenkins.plugins.lockableresources.queue.LockableResourcesStruct;
import org.jenkins.plugins.lockableresources.queue.QueuedContextStruct;
import org.jenkins.plugins.lockableresources.remote.RemoteCatalog;
import org.jenkins.plugins.lockableresources.remote.RemoteCatalogCache;
import org.jenkins.plugins.lockableresources.remote.RemoteClientRegistry;
import org.jenkins.plugins.lockableresources.remote.RemoteLockManager;
import org.jenkins.plugins.lockableresources.remote.RemoteLockRecord;
import org.jenkins.plugins.lockableresources.remote.RemoteLockRequest;
import org.jenkins.plugins.lockableresources.remote.RemoteQueueEntry;
import org.jenkinsci.plugins.scriptsecurity.sandbox.groovy.SecureGroovyScript;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.StaplerResponse2;
import org.kohsuke.stapler.export.Exported;
import org.kohsuke.stapler.export.ExportedBean;
import org.kohsuke.stapler.interceptor.RequirePOST;
import org.kohsuke.stapler.verb.GET;

@Extension
@ExportedBean
public class LockableResourcesRootAction implements RootAction {

    private static final Logger LOGGER = Logger.getLogger(LockableResourcesRootAction.class.getName());

    public static final PermissionGroup PERMISSIONS_GROUP = new PermissionGroup(
            LockableResourcesManager.class, Messages._LockableResourcesRootAction_PermissionGroup());
    public static final Permission UNLOCK = new Permission(
            PERMISSIONS_GROUP,
            "Unlock",
            Messages._LockableResourcesRootAction_UnlockPermission_Description(),
            Jenkins.ADMINISTER,
            PermissionScope.JENKINS);
    public static final Permission RESERVE = new Permission(
            PERMISSIONS_GROUP,
            "Reserve",
            Messages._LockableResourcesRootAction_ReservePermission_Description(),
            Jenkins.ADMINISTER,
            PermissionScope.JENKINS);
    public static final Permission STEAL = new Permission(
            PERMISSIONS_GROUP,
            "Steal",
            Messages._LockableResourcesRootAction_StealPermission_Description(),
            Jenkins.ADMINISTER,
            PermissionScope.JENKINS);
    public static final Permission VIEW = new Permission(
            PERMISSIONS_GROUP,
            "View",
            Messages._LockableResourcesRootAction_ViewPermission_Description(),
            Jenkins.READ,
            PermissionScope.JENKINS);
    public static final Permission QUEUE = new Permission(
            PERMISSIONS_GROUP,
            "Queue",
            Messages._LockableResourcesRootAction_QueueChangeOrderPermission_Description(),
            Jenkins.ADMINISTER,
            PermissionScope.JENKINS);
    public static final Permission CONFIGURE = new Permission(
            PERMISSIONS_GROUP,
            "Configure",
            Messages._LockableResourcesRootAction_ConfigurePermission_Description(),
            Jenkins.ADMINISTER,
            PermissionScope.JENKINS);
    /**
     * Disables and enables a resource: takes it out of service and puts it back, which is closer to reserving or
     * stealing one than to configuring it. Implied by {@link #CONFIGURE}, which it took before this permission
     * existed, so nobody loses it. A remote client needs it too, to change the disabled state of a resource its
     * lock holds.
     */
    public static final Permission DISABLE = new Permission(
            PERMISSIONS_GROUP,
            "Disable",
            Messages._LockableResourcesRootAction_DisablePermission_Description(),
            CONFIGURE,
            PermissionScope.JENKINS);
    /**
     * Gates the remote lock REST API ({@code /lockable-resources/remote/v1/}).
     * Grant this to the machine users whose API tokens remote client controllers
     * use as {@code credentialsId}; this makes remote clients auditable in the
     * authorization matrix instead of being implied by plain READ.
     */
    public static final Permission REMOTE = new Permission(
            PERMISSIONS_GROUP,
            "RemoteUse",
            Messages._LockableResourcesRootAction_RemoteUsePermission_Description(),
            Jenkins.ADMINISTER,
            PermissionScope.JENKINS);

    public static final String ICON = "symbol-lock-closed";

    @CheckForNull
    @Override
    public String getIconFileName() {
        return Jenkins.get().hasPermission(VIEW) ? ICON : null;
    }

    /**
     * Returns the ManagementLink instance for use by the Jelly view when rendering
     * within the Manage Jenkins layout.
     * Used by {@code index.jelly}.
     */
    @Restricted(NoExternalUse.class)
    public LockableResourcesManagementLink getManagementLink() {
        return ExtensionList.lookupSingleton(LockableResourcesManagementLink.class);
    }

    /** Read-only JSON/XML API ({@code /lockable-resources/api/json}), needs the View permission. */
    public Api getApi() {
        Jenkins.get().checkPermission(VIEW);
        return new Api(this);
    }

    @CheckForNull
    public String getUserName() {
        return LockableResource.getUserName();
    }

    @CheckForNull
    @Override
    public String getDisplayName() {
        return Jenkins.get().hasPermission(VIEW) ? Messages.LockableResourcesRootAction_PermissionGroup() : null;
    }

    @Override
    public String getUrlName() {
        return "lockable-resources";
    }

    // ---------------------------------------------------------------------------
    private static String formatDuration(long millis) {
        long seconds = millis / 1000;
        if (seconds < 60) return seconds + "s";
        long minutes = seconds / 60;
        if (minutes < 60) return minutes + "m";
        long hours = minutes / 60;
        long remainingMin = minutes % 60;
        if (hours < 24) return hours + "h " + remainingMin + "m";
        long days = hours / 24;
        long remainingHours = hours % 24;
        return days + "d " + remainingHours + "h";
    }

    // ---------------------------------------------------------------------------
    /** Returns a summary of resource states for the overview tab. */
    @Restricted(NoExternalUse.class) // used by jelly
    public Summary getSummary() {
        Jenkins.get().checkPermission(VIEW);

        int locked = 0;
        int reserved = 0;
        int queued = 0;
        int free = 0;
        int disabled = 0;
        int total = 0;

        for (LockableResource r : LockableResourcesManager.get().getReadOnlyResources()) {
            total++;
            if (r.getReservedBy() != null) {
                reserved++;
            } else if (r.isLocked()) {
                locked++;
            } else if (r.isDisabled()) {
                // not free: new lock requests and manual reservations can not take it
                disabled++;
            } else {
                // Queued resources are counted as free since the queued state
                // is transient and nearly invisible in practice.
                free++;
            }
        }

        int queueItems = 0;
        int distinctBuildsWaiting = 0;
        String oldestBuildName = null;
        String oldestBuildUrl = null;
        long oldestQueuedAt = Long.MAX_VALUE;
        Map<String, Integer> resourceDemand = new HashMap<>();
        for (QueuedContextStruct context : LockableResourcesManager.get().getCurrentQueuedContext()) {
            queueItems += context.getResources().size();
            distinctBuildsWaiting++;
            Run<?, ?> run = context.getBuild();
            for (LockableResourcesStruct rs : context.getResources()) {
                if (rs.queuedAt > 0 && rs.queuedAt < oldestQueuedAt) {
                    oldestQueuedAt = rs.queuedAt;
                    oldestBuildName = (run != null) ? run.getFullDisplayName() : null;
                    oldestBuildUrl = (run != null) ? run.getUrl() : null;
                }
                for (LockableResource r : rs.required) {
                    resourceDemand.merge(r.getName(), 1, (a, b) -> a + b);
                }
            }
        }
        // The Queue tab shows one row per remote request too (see getQueue()), so count those rows here as well.
        queueItems +=
                LockableResourcesManager.get().getCurrentRemoteQueueEntries().size();
        String oldestWaitTime = null;
        if (oldestBuildName != null && oldestQueuedAt < Long.MAX_VALUE) {
            long elapsed = System.currentTimeMillis() - oldestQueuedAt;
            oldestWaitTime = formatDuration(elapsed);
        }
        String mostContendedResource = null;
        int mostContendedCount = 0;
        for (Map.Entry<String, Integer> entry : resourceDemand.entrySet()) {
            if (entry.getValue() > mostContendedCount) {
                mostContendedCount = entry.getValue();
                mostContendedResource = entry.getKey();
            }
        }

        int labelsCount = getLabelsList().size();

        List<LockableResourcesLabel> topLabels = getLabelsList().values().stream()
                .sorted((a, b) -> Integer.compare(b.getAssigned(), a.getAssigned()))
                .limit(3)
                .collect(Collectors.toList());

        return new Summary(
                total,
                locked,
                reserved,
                queued,
                free,
                disabled,
                queueItems,
                distinctBuildsWaiting,
                labelsCount,
                topLabels,
                oldestBuildName,
                oldestBuildUrl,
                oldestWaitTime,
                mostContendedResource,
                mostContendedCount);
    }

    // ---------------------------------------------------------------------------
    @Restricted(NoExternalUse.class)
    public static final class Summary {
        private final int total;
        private final int locked;
        private final int reserved;
        private final int queued;
        private final int free;
        private final int disabled;
        private final int queueItems;
        private final int distinctBuildsWaiting;
        private final int labelsCount;
        private final List<LockableResourcesLabel> topLabels;
        private final String oldestBuildName;
        private final String oldestBuildUrl;
        private final String oldestWaitTime;
        private final String mostContendedResource;
        private final int mostContendedCount;

        Summary(
                int total,
                int locked,
                int reserved,
                int queued,
                int free,
                int disabled,
                int queueItems,
                int distinctBuildsWaiting,
                int labelsCount,
                List<LockableResourcesLabel> topLabels,
                String oldestBuildName,
                String oldestBuildUrl,
                String oldestWaitTime,
                String mostContendedResource,
                int mostContendedCount) {
            this.total = total;
            this.locked = locked;
            this.reserved = reserved;
            this.queued = queued;
            this.free = free;
            this.disabled = disabled;
            this.queueItems = queueItems;
            this.distinctBuildsWaiting = distinctBuildsWaiting;
            this.labelsCount = labelsCount;
            this.topLabels = topLabels;
            this.oldestBuildName = oldestBuildName;
            this.oldestBuildUrl = oldestBuildUrl;
            this.oldestWaitTime = oldestWaitTime;
            this.mostContendedResource = mostContendedResource;
            this.mostContendedCount = mostContendedCount;
        }

        public int getTotal() {
            return total;
        }

        public int getLocked() {
            return locked;
        }

        public int getReserved() {
            return reserved;
        }

        public int getQueued() {
            return queued;
        }

        public int getFree() {
            return free;
        }

        /** Disabled resources that are not locked or reserved (they are not counted as free). */
        public int getDisabled() {
            return disabled;
        }

        public int getQueueItems() {
            return queueItems;
        }

        public int getDistinctBuildsWaiting() {
            return distinctBuildsWaiting;
        }

        public int getLabelsCount() {
            return labelsCount;
        }

        public List<LockableResourcesLabel> getTopLabels() {
            return topLabels;
        }

        public int getLockedPct() {
            return total > 0 ? (locked * 100) / total : 0;
        }

        public int getReservedPct() {
            return total > 0 ? (reserved * 100) / total : 0;
        }

        public int getFreePct() {
            return total > 0 ? (free * 100) / total : 0;
        }

        public int getDisabledPct() {
            return total > 0 ? (disabled * 100) / total : 0;
        }

        public String getOldestBuildName() {
            return oldestBuildName;
        }

        public String getOldestBuildUrl() {
            return oldestBuildUrl;
        }

        public String getOldestWaitTime() {
            return oldestWaitTime;
        }

        public String getMostContendedResource() {
            return mostContendedResource;
        }

        public int getMostContendedCount() {
            return mostContendedCount;
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * Get a list of resources
     *
     * @return All resources.
     */
    @Exported
    @Restricted(NoExternalUse.class) // used by jelly
    public List<LockableResource> getResources() {
        return LockableResourcesManager.get().getReadOnlyResources();
    }

    /** Group names and resource counts. Used by {@code _content.jelly}. */
    @Restricted(NoExternalUse.class)
    public Map<String, Integer> getGroups() {
        Jenkins.get().checkPermission(VIEW);
        Map<String, Integer> groups = new LinkedHashMap<>();
        for (ResourceGroup group : LockableResourcesManager.get().getResourceGroups()) {
            groups.put(group.getName(), 0);
        }
        for (LockableResource resource : getResources()) {
            groups.merge(resource.getGroup(), 1, Integer::sum);
        }
        return groups;
    }

    // ---------------------------------------------------------------------------
    /**
     * Get a list of all labels
     *
     * @return All possible labels.
     */
    @Restricted(NoExternalUse.class) // used by jelly
    public LinkedHashMap<String, LockableResourcesLabel> getLabelsList() {
        return getLabelsList(null);
    }

    /** Label counts for All and each resource group. Used by {@code tableLabels/table.jelly}. */
    @Restricted(NoExternalUse.class)
    public Map<String, LinkedHashMap<String, LockableResourcesLabel>> getLabelsByGroup() {
        Map<String, LinkedHashMap<String, LockableResourcesLabel>> groups = new LinkedHashMap<>();
        groups.put("", getLabelsList());
        for (String group : getGroups().keySet()) {
            groups.put(group, getLabelsList(group));
        }
        return groups;
    }

    private LinkedHashMap<String, LockableResourcesLabel> getLabelsList(String group) {
        LinkedHashMap<String, LockableResourcesLabel> map = new LinkedHashMap<>();

        for (LockableResource r : LockableResourcesManager.get().getReadOnlyResources()) {
            if (r == null || r.getName().isEmpty()) {
                continue; // defensive, shall never happens, but ...
            }
            if (group != null && !group.equals(r.getGroup())) {
                continue;
            }
            List<String> assignedLabels = r.getLabelsAsList();
            if (assignedLabels.isEmpty()) {
                continue;
            }

            for (String labelString : assignedLabels) {
                if (labelString == null || labelString.isEmpty()) {
                    continue; // defensive, shall never happens, but ...
                }
                LockableResourcesLabel label = map.get(labelString);
                if (label == null) {
                    label = new LockableResourcesLabel(labelString);
                }

                label.update(r);

                map.put(labelString, label);
            }
        }

        return map;
    }

    // ---------------------------------------------------------------------------
    public static class LockableResourcesLabel {
        String name;
        int free;
        int available;
        int assigned;

        // -------------------------------------------------------------------------
        public LockableResourcesLabel(String _name) {
            this.name = _name;
            this.free = 0;
            this.available = 0;
            this.assigned = 0;
        }

        // -------------------------------------------------------------------------
        public void update(LockableResource resource) {
            this.assigned++;
            if (resource.isFree()) {
                free++;
                if (!resource.isDisabled()) available++;
            }
        }

        // -------------------------------------------------------------------------
        public String getName() {
            return this.name;
        }

        // -------------------------------------------------------------------------
        public int getFree() {
            return this.free;
        }

        // -------------------------------------------------------------------------
        public int getAssigned() {
            return this.assigned;
        }

        // -------------------------------------------------------------------------
        public int getPercentage() {
            if (this.assigned == 0) {
                return this.assigned;
            }
            return (int) ((double) this.free / (double) this.assigned * 100);
        }

        // -------------------------------------------------------------------------
        /** Like {@link #getFree()}, but a disabled resource is not counted. Used by the labels table. */
        @Restricted(NoExternalUse.class) // used by jelly
        public int getAvailable() {
            return this.available;
        }

        // -------------------------------------------------------------------------
        /** Like {@link #getPercentage()}, but a disabled resource is not counted as free. */
        @Restricted(NoExternalUse.class) // used by jelly
        public int getAvailablePercentage() {
            if (this.assigned == 0) {
                return this.assigned;
            }
            return (int) ((double) this.available / (double) this.assigned * 100);
        }
    }

    // ---------------------------------------------------------------------------
    // used by by
    // src\main\resources\org\jenkins\plugins\lockableresources\actions\LockableResourcesRootAction\tableResources\table.jelly
    @Restricted(NoExternalUse.class)
    public LockableResource getResource(final String resourceName) {
        return LockableResourcesManager.get().fromName(resourceName);
    }

    // ---------------------------------------------------------------------------
    /**
     * Encodes {@code value} as one URL path segment, e.g. a resource name in {@code resource/NAME/}.
     * Jelly has no such helper ({@code h.urlEncode} is for query strings and turns spaces into '+').
     */
    @Restricted(NoExternalUse.class) // used by jelly
    public String encodePathSegment(@NonNull final String value) {
        return Util.rawEncode(value);
    }

    // ---------------------------------------------------------------------------
    /** Since when {@code resource} is reserved or locked, locally or remotely; {@code null} if unknown or free. */
    @CheckForNull
    @Restricted(NoExternalUse.class) // used by LockableResource/index.jelly
    public Date getHeldSince(@NonNull final LockableResource resource) {
        Date since = resource.getReservedTimestamp();
        if (since != null) {
            return since;
        }
        RemoteLockRecord record = resource.getRemoteLockedBy() == null ? null : resource.getRemoteLockRecord();
        return record == null || record.getAcquiredAt() <= 0 ? null : new Date(record.getAcquiredAt());
    }

    // ---------------------------------------------------------------------------
    /**
     * Get amount of free resources assigned to given *labelString*
     *
     * @param labelString Label to search.
     * @return Amount of free labels.
     */
    @Restricted(NoExternalUse.class) // used by jelly
    @Deprecated // slow down plugin execution due concurrent modification checks
    public int getFreeResourceAmount(final String labelString) {
        this.informPerformanceIssue();
        LockableResourcesLabel label = this.getLabelsList().get(labelString);
        return (label == null) ? 0 : label.getFree();
    }

    // ---------------------------------------------------------------------------
    /**
     * Get percentage (0-100) usage of resources assigned to given *labelString*
     *
     * <p>Used by {@code actions/LockableResourcesRootAction/index.jelly}
     *
     * @since 2.19
     * @param labelString Label to search.
     * @return Percentage usages of *labelString* around all resources
     */
    @Restricted(NoExternalUse.class) // used by jelly
    @Deprecated // slow down plugin execution due concurrent modification checks
    public int getFreeResourcePercentage(final String labelString) {
        this.informPerformanceIssue();
        LockableResourcesLabel label = this.getLabelsList().get(labelString);
        return (label == null) ? 0 : label.getPercentage();
    }

    // ---------------------------------------------------------------------------
    /**
     * Get all existing labels as list.
     *
     * @return All possible labels.
     */
    @Restricted(NoExternalUse.class) // used by jelly
    @Deprecated // slow down plugin execution due concurrent modification checks
    public Set<String> getAllLabels() {
        this.informPerformanceIssue();
        return LockableResourcesManager.get().getAllLabels();
    }

    // ---------------------------------------------------------------------------
    /**
     * Get amount of all labels.
     *
     * @return Amount of all labels.
     */
    @Restricted(NoExternalUse.class) // used by jelly
    @Deprecated // slow down plugin execution due concurrent modification checks
    public int getNumberOfAllLabels() {
        this.informPerformanceIssue();
        return this.getLabelsList().size();
    }

    // ---------------------------------------------------------------------------
    /**
     * Get amount of resources assigned to given *labelString*
     *
     * <p>Used by {@code actions/LockableResourcesRootAction/index.jelly}
     *
     * @param labelString Label to search.
     * @return Amount of assigned resources.
     */
    @Restricted(NoExternalUse.class) // used by jelly
    @Deprecated // slow down plugin execution due concurrent modification checks
    public int getAssignedResourceAmount(String labelString) {
        this.informPerformanceIssue();
        return LockableResourcesManager.get().getResourcesWithLabel(labelString).size();
    }

    // ---------------------------------------------------------------------------
    private void informPerformanceIssue() {
        String method = Thread.currentThread().getStackTrace()[2].getMethodName();
        StringBuilder buf = new StringBuilder();
        for (StackTraceElement st : Thread.currentThread().getStackTrace()) {
            buf.append("\n").append(st);
        }
        LOGGER.warning("lockable-resources-plugin: The method "
                + method
                + " has been deprecated due performance issues. When you see this message, please inform plugin developers:"
                + buf);
    }

    // ---------------------------------------------------------------------------
    /**
     * Remote locks this controller currently holds or waits for on other controllers.
     *
     * <p>This is the client side of the picture: the resources listed elsewhere on this page belong to
     * this controller, while these belong to someone else. The state shown here is what this controller
     * last observed, not the remote's own record - the view says so.
     */
    @Restricted(NoExternalUse.class) // used by jelly
    public List<RemoteClientRegistry.Entry> getRemoteLocks() {
        Jenkins.get().checkPermission(VIEW);
        return RemoteClientRegistry.get().getAll();
    }

    /**
     * True when this controller serves resources remotely but has stopped handing out new locks.
     *
     * <p>Only interesting while the remote API is on: with it off, nothing is being served either way,
     * and a banner about paused acquires would be noise.
     */
    @Restricted(NoExternalUse.class) // used by jelly
    public boolean isRemoteAcquiresPaused() {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        return lrm.isRemoteApiEnabled() && !lrm.isAcceptNewAcquires();
    }

    /** True when this controller delegates every lock() to one remote server. */
    @Restricted(NoExternalUse.class) // used by jelly
    public boolean isDelegatedMode() {
        String forced = getForcedServerId();
        return forced != null && !forced.isEmpty();
    }

    /**
     * What the delegated target publishes, as last observed, or {@code null} when nothing has been
     * fetched yet. Never blocks: a stale snapshot is refreshed in the background.
     */
    @CheckForNull
    @Restricted(NoExternalUse.class) // used by jelly
    public RemoteCatalog getDelegatedCatalog() {
        Jenkins.get().checkPermission(VIEW);
        String forced = getForcedServerId();
        if (forced == null || forced.isEmpty()) {
            return null;
        }
        return RemoteCatalogCache.get().get(forced);
    }

    /** True when a connection exists for this serverId but has been switched off. */
    @Restricted(NoExternalUse.class) // used by jelly
    public boolean isServerDisabled(String serverId) {
        RemoteConnection remote =
                LockableResourcesManager.get().getRemotesAsMap().get(serverId);
        return remote != null && !remote.isEnabled();
    }

    /** Human-readable age of a timestamp, for the remote view. */
    @Restricted(NoExternalUse.class) // used by jelly
    public String getElapsedSince(long timestampMillis) {
        if (timestampMillis <= 0) {
            return "";
        }
        return formatDuration(System.currentTimeMillis() - timestampMillis);
    }

    /** True when this controller has any remote relation at all - server side or client side. */
    @Restricted(NoExternalUse.class) // used by jelly
    public boolean isRemoteConfigured() {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        return lrm.isRemoteApiEnabled() || !lrm.getRemotes().isEmpty();
    }

    /** The serverId every lock() on this controller is routed to, or empty when not delegating. */
    @Restricted(NoExternalUse.class) // used by jelly
    public String getForcedServerId() {
        return LockableResourcesManager.get().getForcedServerId();
    }

    /** Base URL of the delegated target, for the badge; empty when not delegating or unknown. */
    @Restricted(NoExternalUse.class) // used by jelly
    public String getForcedServerUrl() {
        String forced = getForcedServerId();
        if (forced == null || forced.isEmpty()) {
            return "";
        }
        RemoteConnection remote =
                LockableResourcesManager.get().getRemotesAsMap().get(forced);
        return remote != null ? remote.getUrl() : "";
    }

    // ---------------------------------------------------------------------------
    @Restricted(NoExternalUse.class) // used by jelly
    public Queue getQueue() throws Descriptor.FormException {
        List<QueuedContextStruct> currentQueueContext =
                List.copyOf(LockableResourcesManager.get().getCurrentQueuedContext());
        Queue queue = new Queue();

        for (QueuedContextStruct context : currentQueueContext) {
            for (LockableResourcesStruct resourceStruct : context.getResources()) {
                queue.add(resourceStruct, context);
            }
        }

        for (RemoteQueueEntry remoteEntry : LockableResourcesManager.get().getCurrentRemoteQueueEntries()) {
            queue.add(remoteEntry);
        }

        queue.sortByPromotionOrder();
        return queue;
    }

    // ---------------------------------------------------------------------------
    public static class Queue {

        List<QueueStruct> queue;
        QueueStruct oldest;

        // -------------------------------------------------------------------------
        @Restricted(NoExternalUse.class) // used by jelly
        public Queue() {
            this.queue = new ArrayList<>();
        }

        // -------------------------------------------------------------------------
        @Restricted(NoExternalUse.class) // used by jelly
        public void add(final LockableResourcesStruct resourceStruct, final QueuedContextStruct context)
                throws Descriptor.FormException {
            QueueStruct queueStruct = new QueueStruct(resourceStruct, context);
            queue.add(queueStruct);
            if (resourceStruct.queuedAt == 0) {
                // Older versions of this plugin might miss this information.
                // Therefore skip it here.
                return;
            }
            if (oldest == null || oldest.getQueuedAt() > queueStruct.getQueuedAt()) {
                oldest = queueStruct;
            }
        }

        @Restricted(NoExternalUse.class) // used by jelly
        public void add(final RemoteQueueEntry remoteEntry) {
            QueueStruct queueStruct = new QueueStruct(remoteEntry);
            queue.add(queueStruct);
            if (queueStruct.getQueuedAt() == 0) {
                return;
            }
            if (oldest == null || oldest.getQueuedAt() > queueStruct.getQueuedAt()) {
                oldest = queueStruct;
            }
        }

        // -------------------------------------------------------------------------
        /**
         * Orders the merged local and remote entries the way they will actually be promoted.
         *
         * <p>Local and remote entries arrive as two separately ordered lists, so simply concatenating
         * them showed every remote entry behind every local one no matter its priority. Promotion
         * ({@code LockableResourcesManager#proceedNextContext}) compares the heads of both queues and
         * takes the higher priority, favouring local on a tie - which is exactly a stable sort by
         * descending priority over "locals first, then remotes".
         */
        @Restricted(NoExternalUse.class)
        public void sortByPromotionOrder() {
            this.queue.sort(Comparator.comparingInt(QueueStruct::getPriority).reversed());
        }

        // -------------------------------------------------------------------------
        @Restricted(NoExternalUse.class) // used by jelly
        public List<QueueStruct> getAll() {
            return Collections.unmodifiableList(this.queue);
        }

        // -------------------------------------------------------------------------
        @Restricted(NoExternalUse.class) // used by jelly
        public QueueStruct getOldest() {
            return this.oldest;
        }

        // -------------------------------------------------------------------------
        @Restricted(NoExternalUse.class) // used by jelly
        public static class QueueStruct {
            List<LockableResource> requiredResources;
            String requiredLabel;
            String groovyScript;
            String requiredNumber;
            long queuedAt = 0;
            int priority = 0;
            String id = null;
            Run<?, ?> build;
            boolean remote = false;
            String requestedBy;
            String requestedByUrl;
            String remoteReason;
            String remoteRequest;
            /** The request(s) this entry was built from, used to tell which resources it waits for. */
            List<LockableResourcesStruct> sources = List.of();

            public QueueStruct(final LockableResourcesStruct resourceStruct, final QueuedContextStruct context)
                    throws Descriptor.FormException {
                this.sources = List.of(resourceStruct);
                this.requiredResources = resourceStruct.required;
                this.requiredLabel = resourceStruct.label;
                this.requiredNumber = resourceStruct.requiredNumber;
                this.queuedAt = resourceStruct.queuedAt;
                this.build = context.getBuild();
                this.priority = context.getPriority();
                this.id = context.getId();
                this.requestedBy = build != null ? build.getFullDisplayName() : "";
                this.requestedByUrl = build != null ? build.getUrl() : "";

                final SecureGroovyScript systemGroovyScript = resourceStruct.getResourceMatchScript();
                if (systemGroovyScript != null) {
                    this.groovyScript = systemGroovyScript.getScript();
                }
            }

            public QueueStruct(@NonNull final RemoteQueueEntry remoteEntry) {
                this.sources = List.copyOf(remoteEntry.getStructs());
                this.queuedAt = remoteEntry.getRecord().getEnqueuedAt();
                this.priority = remoteEntry.getPriority();
                this.id = remoteEntry.getLockId();
                this.remote = true;

                RemoteLockRequest lr = remoteEntry.getLockRequest();
                this.remoteReason = Util.fixEmptyAndTrim(lr.getReason());
                this.remoteRequest = buildRemoteRequestText(lr);

                String cid = Util.fixEmptyAndTrim(remoteEntry.getRecord().getClientId());
                this.requestedBy = cid != null ? cid : "Remote API";
                this.requestedByUrl = "";
            }

            // -----------------------------------------------------------------------
            /** */
            @Restricted(NoExternalUse.class) // used by jelly
            public List<LockableResource> getRequiredResources() {
                return this.requiredResources;
            }

            // -----------------------------------------------------------------------
            /** */
            @NonNull
            @Restricted(NoExternalUse.class) // used by jelly
            public String getRequiredLabel() {
                return this.requiredLabel == null ? "N/A" : this.requiredLabel;
            }

            // -----------------------------------------------------------------------
            /** */
            @NonNull
            @Restricted(NoExternalUse.class) // used by jelly
            public String getRequiredNumber() {
                return this.requiredNumber == null ? "0" : this.requiredNumber;
            }

            // -----------------------------------------------------------------------
            /** */
            @NonNull
            @Restricted(NoExternalUse.class) // used by jelly
            public String getGroovyScript() {
                return this.groovyScript == null ? "N/A" : this.groovyScript;
            }

            // -----------------------------------------------------------------------
            /** */
            @Restricted(NoExternalUse.class) // used by jelly
            public Run<?, ?> getBuild() {
                return this.build;
            }

            // -----------------------------------------------------------------------
            /** */
            @Restricted(NoExternalUse.class) // used by jelly
            public long getQueuedAt() {
                return this.queuedAt;
            }

            // -----------------------------------------------------------------------
            /** Check if the queue takes too long. At the moment "too long" means over 1 hour. */
            @Restricted(NoExternalUse.class) // used by jelly
            public boolean takeTooLong() {
                return (new Date().getTime() - this.queuedAt) > 3600000L;
            }

            // -----------------------------------------------------------------------
            /** Returns timestamp when the resource has been added into queue. */
            @Restricted(NoExternalUse.class) // used by jelly
            public Date getQueuedTimestamp() {
                return new Date(this.queuedAt);
            }

            // -----------------------------------------------------------------------
            /** Returns queue priority. */
            @Restricted(NoExternalUse.class) // used by jelly
            public int getPriority() {
                if (this.id == null) {
                    // defensive
                    // in case of jenkins update from older version and you have some queue
                    // might happens, that there are no priority set
                    return 0;
                }
                return this.priority;
            }

            // -----------------------------------------------------------------------
            /** Returns queue ID. */
            @Restricted(NoExternalUse.class)
            public String getId() {
                if (this.id == null) {
                    // defensive
                    // in case of jenkins update from older version and you have some queue
                    // might happens, that there are no priority set
                    return "NN";
                }
                return this.id;
            }

            @Restricted(NoExternalUse.class)
            public boolean isRemote() {
                return this.remote;
            }

            @Restricted(NoExternalUse.class)
            public String getRequestedBy() {
                return this.requestedBy == null ? "" : this.requestedBy;
            }

            @Restricted(NoExternalUse.class)
            public String getRequestedByUrl() {
                return this.requestedByUrl == null ? "" : this.requestedByUrl;
            }

            @Restricted(NoExternalUse.class)
            public String getRemoteReason() {
                return this.remoteReason == null ? "" : this.remoteReason;
            }

            @Restricted(NoExternalUse.class)
            public String getRemoteRequest() {
                return this.remoteRequest == null ? "" : this.remoteRequest;
            }

            @Restricted(NoExternalUse.class) // used by jelly
            public boolean resourcesMatch() {
                return (requiredResources != null && requiredResources.size() > 0);
            }

            // -----------------------------------------------------------------------
            @Restricted(NoExternalUse.class) // used by jelly
            public boolean labelsMatch() {
                return (requiredLabel != null && !requiredLabel.isEmpty());
            }

            // -----------------------------------------------------------------------
            /** Names this entry picks from ({@code lock(candidates: ...)}), empty if it has none. */
            @NonNull
            @Restricted(NoExternalUse.class)
            public List<String> getCandidateNames() {
                return this.sources.stream()
                        .map(LockableResourcesStruct::getCandidates)
                        .filter(Objects::nonNull)
                        .flatMap(List::stream)
                        .distinct()
                        .collect(Collectors.toList());
            }

            // -----------------------------------------------------------------------
            @Restricted(NoExternalUse.class) // used by jelly
            public boolean scriptMatch() {
                return (groovyScript != null && !groovyScript.isEmpty());
            }

            // -----------------------------------------------------------------------
            /**
             * Whether this entry can be satisfied by {@code resource}: it names the resource, or asks for
             * its group, a label it carries or lists it as a candidate. Uses the same group rule as the
             * allocator. Entries selecting resources by Groovy script are not evaluated here, as that would run
             * the script on page render.
             */
            @Restricted(NoExternalUse.class)
            public boolean isWaitingFor(@NonNull final LockableResource resource) {
                for (LockableResourcesStruct struct : this.sources) {
                    if (!struct.getGroup().equals(resource.getGroup())) {
                        continue;
                    }
                    if (struct.isResourceRequired(resource) || struct.isGroupOnly()) {
                        return true;
                    }
                    List<String> candidates = struct.getCandidates();
                    if (candidates != null && candidates.contains(resource.getName())) {
                        return true;
                    }
                    if (struct.label != null && !struct.label.isBlank() && resource.isValidLabel(struct.label)) {
                        return true;
                    }
                }
                return false;
            }

            private static String buildRemoteRequestText(@NonNull RemoteLockRequest lr) {
                List<String> parts = new ArrayList<>();
                if (Util.fixEmptyAndTrim(lr.getResource()) != null) {
                    parts.add("resource=" + lr.getResource());
                }
                if (Util.fixEmptyAndTrim(lr.getLabel()) != null) {
                    parts.add("label=" + lr.getLabel());
                    if (lr.getQuantity() > 0) {
                        parts.add("quantity=" + lr.getQuantity());
                    }
                }
                List<RemoteLockRequest.ExtraResource> extra = lr.getExtra();
                if (extra != null && !extra.isEmpty()) {
                    parts.add("extra=" + extra.size());
                }
                if (parts.isEmpty()) {
                    return "remote request";
                }
                return String.join(", ", parts);
            }
        }
    }

    // ---------------------------------------------------------------------------
    /** Returns current queue */
    @Restricted(NoExternalUse.class) // used by jelly
    @Deprecated // slow down plugin execution due concurrent modification checks
    public List<QueuedContextStruct> getCurrentQueuedContext() {
        return LockableResourcesManager.get().getCurrentQueuedContext();
    }

    // ---------------------------------------------------------------------------
    /** Returns current queue */
    @Restricted(NoExternalUse.class) // used by jelly
    @CheckForNull
    @Deprecated // slow down plugin execution due concurrent modification checks
    public LockableResourcesStruct getOldestQueue() {
        LockableResourcesStruct oldest = null;
        for (QueuedContextStruct context : this.getCurrentQueuedContext()) {
            for (LockableResourcesStruct resourceStruct : context.getResources()) {
                if (resourceStruct.queuedAt == 0) {
                    // Older versions of this plugin might miss this information.
                    // Therefore skip it here.
                    continue;
                }
                if (oldest == null || oldest.queuedAt > resourceStruct.queuedAt) {
                    oldest = resourceStruct;
                }
            }
        }
        return oldest;
    }

    // ---------------------------------------------------------------------------
    @RequirePOST
    public void doUnlock(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException, ServletException {
        Jenkins.get().checkPermission(UNLOCK);

        List<LockableResource> resources = this.getResourcesFromRequest(req, rsp);
        if (resources == null) {
            return;
        }

        LockableResourcesManager.get().unlockResources(resources);

        rsp.forwardToPreviousPage(req);
    }

    // ---------------------------------------------------------------------------
    /**
     * Force-releases a resource that is held by a remote lock (e.g. STALE lock with no active client).
     * Called by the "Force Release Remote Lock" button in the resource table.
     */
    @RequirePOST
    public void doReleaseRemoteLock(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException, ServletException {
        Jenkins.get().checkPermission(UNLOCK);

        List<LockableResource> resources = this.getResourcesFromRequest(req, rsp);
        if (resources == null) {
            return;
        }

        for (LockableResource resource : resources) {
            String lockId = resource.getRemoteLockedBy();
            if (lockId != null) {
                LOGGER.info("doReleaseRemoteLock: force-releasing remote lock lockId=" + lockId + " resource="
                        + resource.getName());
                RemoteLockManager.get().release(lockId);
            }
        }

        rsp.forwardToPreviousPage(req);
    }

    // ---------------------------------------------------------------------------
    @RequirePOST
    public void doReserve(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException, ServletException {
        Jenkins.get().checkPermission(RESERVE);

        List<LockableResource> resources = this.getResourcesFromRequest(req, rsp);
        if (resources == null || sendErrorIfDisabled(resources, rsp)) {
            return;
        }

        String reason = Util.fixEmptyAndTrim(req.getParameter("reason"));

        LOGGER.info("doReserve called for resources=" + LockableResourcesManager.getResourcesNames(resources)
                + " reason='" + reason + "' fromIP=" + req.getRemoteAddr());

        String userName = getUserName();
        if (userName == null) {
            LOGGER.warning("doReserve: userName is null (unauthenticated?) for resources="
                    + LockableResourcesManager.getResourcesNames(resources));
            rsp.sendError(401, Messages.error_notAuthenticated());
            return;
        }

        boolean ok = LockableResourcesManager.get().reserve(resources, userName, reason);
        if (!ok) {
            LOGGER.info("doReserve failed - resource already locked: "
                    + LockableResourcesManager.getResourcesNames(resources));
            rsp.sendError(
                    423, Messages.error_resourceAlreadyLocked(LockableResourcesManager.getResourcesNames(resources)));
            return;
        }
        LOGGER.info("doReserve succeeded for user='" + userName + "' resources="
                + LockableResourcesManager.getResourcesNames(resources));
        rsp.forwardToPreviousPage(req);
    }

    // ---------------------------------------------------------------------------
    @RequirePOST
    public void doSteal(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException, ServletException {
        Jenkins.get().checkPermission(STEAL);

        List<LockableResource> resources = this.getResourcesFromRequest(req, rsp);
        if (resources == null || sendErrorIfDisabled(resources, rsp)) {
            return;
        }

        String reason = Util.fixEmptyAndTrim(req.getParameter("reason"));

        String userName = getUserName();
        if (userName == null) {
            rsp.sendError(401, Messages.error_notAuthenticated());
            return;
        }

        if (!LockableResourcesManager.get().steal(resources, userName, reason)) {
            // disabled in the meantime
            sendErrorIfDisabled(resources, rsp);
            return;
        }
        rsp.forwardToPreviousPage(req);
    }

    // ---------------------------------------------------------------------------
    @RequirePOST
    public void doReassign(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException, ServletException {
        Jenkins.get().checkPermission(STEAL);

        String userName = getUserName();
        if (userName == null) {
            // defensive: this can not happens because we check you permissions few lines before
            // therefore you must be logged in
            throw new AccessDeniedException3(Jenkins.getAuthentication2(), STEAL);
        }

        List<LockableResource> resources = this.getResourcesFromRequest(req, rsp);
        if (resources == null || sendErrorIfDisabled(resources, rsp)) {
            return;
        }

        for (LockableResource resource : resources) {
            if (userName.equals(resource.getReservedBy())) {
                // Can not achieve much by re-assigning the
                // resource I already hold to myself again,
                // that would just burn the compute resources.
                // ...unless something catches the event? (TODO?)
                return;
            }
        }

        LockableResourcesManager.get().reassign(resources, userName);

        rsp.forwardToPreviousPage(req);
    }

    // ---------------------------------------------------------------------------
    @RequirePOST
    public void doUnreserve(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException, ServletException {
        Jenkins.get().checkPermission(RESERVE);

        List<LockableResource> resources = this.getResourcesFromRequest(req, rsp);
        if (resources == null) {
            return;
        }

        String userName = getUserName();
        for (LockableResource resource : resources) {
            if ((userName == null || !userName.equals(resource.getReservedBy()))
                    && !Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                throw new AccessDeniedException3(Jenkins.getAuthentication2(), RESERVE);
            }
        }

        LockableResourcesManager.get().unreserve(resources);

        rsp.forwardToPreviousPage(req);
    }

    // ---------------------------------------------------------------------------
    @RequirePOST
    public void doReset(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException, ServletException {
        Jenkins.get().checkPermission(UNLOCK);
        // Should this also be permitted by "STEAL"?..

        List<LockableResource> resources = this.getResourcesFromRequest(req, rsp);
        if (resources == null) {
            return;
        }

        LockableResourcesManager.get().reset(resources);

        rsp.forwardToPreviousPage(req);
    }

    // ---------------------------------------------------------------------------
    @RequirePOST
    public void doRecycleDeadLocks(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException, ServletException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        FreeDeadJobs.freePostMortemResources();
        rsp.forwardToPreviousPage(req);
    }

    // ---------------------------------------------------------------------------
    @RequirePOST
    public void doSaveNote(final StaplerRequest2 req, final StaplerResponse2 rsp) throws IOException, ServletException {
        Jenkins.get().checkPermission(RESERVE);

        String resourceName = req.getParameter("resource");
        if (resourceName == null) {
            resourceName = req.getParameter("resourceName");
        }

        final LockableResource resource = getResource(resourceName);
        if (resource == null) {
            rsp.sendError(404, Messages.error_resourceDoesNotExist(resourceName));
        } else {
            String resourceNote = req.getParameter("note");
            if (resourceNote == null) {
                resourceNote = req.getParameter("resourceNote");
            }
            resource.setNote(resourceNote);
            LockableResourcesManager.get().save();

            rsp.forwardToPreviousPage(req);
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * Disables a resource with the given {@code cause}. A disabled resource is not given to new lock
     * requests and can not be reserved or stolen; a build that already holds it keeps it.
     */
    @RequirePOST
    public void doDisable(final StaplerRequest2 req, final StaplerResponse2 rsp) throws IOException, ServletException {
        Jenkins.get().checkPermission(DISABLE);

        List<LockableResource> resources = this.getResourcesFromRequest(req, rsp);
        if (resources == null) {
            return;
        }

        String cause = Util.fixEmptyAndTrim(req.getParameter("cause"));
        if (cause == null) {
            // an empty cause means enabled, so it can not be used to disable
            rsp.sendError(400, Messages.error_disabledCauseRequired());
            return;
        }

        LockableResourcesManager lrm = LockableResourcesManager.get();
        for (LockableResource resource : resources) {
            LOGGER.info("doDisable: user='" + getUserName() + "' resource=" + resource.getName() + " cause='" + cause
                    + "'");
            lrm.setDisabledCause(resource, cause);
        }

        rsp.forwardToPreviousPage(req);
    }

    // ---------------------------------------------------------------------------
    /** Enables a disabled resource again and lets waiting builds take it. */
    @RequirePOST
    public void doEnable(final StaplerRequest2 req, final StaplerResponse2 rsp) throws IOException, ServletException {
        Jenkins.get().checkPermission(DISABLE);

        List<LockableResource> resources = this.getResourcesFromRequest(req, rsp);
        if (resources == null) {
            return;
        }

        LockableResourcesManager lrm = LockableResourcesManager.get();
        for (LockableResource resource : resources) {
            if (resource.isDisabled()) {
                LOGGER.info("doEnable: user='" + getUserName() + "' resource=" + resource.getName());
                lrm.setDisabledCause(resource, null);
            }
        }

        rsp.forwardToPreviousPage(req);
    }

    // ---------------------------------------------------------------------------
    /** Returns resource names matching a Jenkins label expression as JSON. */
    @Restricted(NoExternalUse.class)
    @GET
    public void doGetResourcesByLabelExpression(final StaplerRequest2 req, final StaplerResponse2 rsp)
            throws IOException {
        Jenkins.get().checkPermission(VIEW);

        String expr = Util.fixEmptyAndTrim(req.getParameter("expr"));

        final List<LockableResource> resources;
        try {
            resources = (expr == null)
                    ? LockableResourcesManager.get().getReadOnlyResources()
                    : LockableResourcesManager.get().getResourcesWithLabel(expr);
        } catch (IllegalArgumentException e) {
            rsp.sendError(400, "Invalid label expression: " + e.getMessage());
            return;
        }

        net.sf.json.JSONArray items = new net.sf.json.JSONArray();
        for (LockableResource r : resources) {
            if (r == null || r.getName().isEmpty()) {
                continue;
            }
            net.sf.json.JSONObject obj = new net.sf.json.JSONObject();
            obj.put("name", r.getName());
            items.add(obj);
        }

        net.sf.json.JSONObject result = new net.sf.json.JSONObject();
        result.put("expr", expr == null ? "" : expr);
        result.put("total", items.size());
        result.put("items", items);

        rsp.setContentType("application/json;charset=UTF-8");
        rsp.getWriter().write(result.toString());
    }

    // ---------------------------------------------------------------------------
    /** Change queue order (item position) */
    @Restricted(NoExternalUse.class) // used by jelly
    @RequirePOST
    public void doChangeQueueOrder(final StaplerRequest2 req, final StaplerResponse2 rsp)
            throws IOException, ServletException {
        Jenkins.get().checkPermission(QUEUE);

        final String queueId = req.getParameter("id");
        final String newIndexStr = req.getParameter("index");

        LOGGER.fine("doChangeQueueOrder, id: " + queueId + " newIndexStr: " + newIndexStr);

        final int newIndex;
        try {
            newIndex = Integer.parseInt(newIndexStr);
        } catch (NumberFormatException e) {
            rsp.sendError(423, Messages.error_isNotANumber(newIndexStr));
            return;
        }

        // The typed position is a row number of the Queue tab, which lists one row per requested resource
        // (in promotion order) and also shows remote requests. Move to the request shown on that row.
        final List<Queue.QueueStruct> rows;
        try {
            rows = getQueue().getAll();
        } catch (Descriptor.FormException e) {
            rsp.sendError(500, e.getMessage());
            return;
        }
        if (newIndex < 1 || newIndex > rows.size()) {
            rsp.sendError(423, Messages.error_queuePositionOutOfRange(newIndex, rows.size()));
            return;
        }
        Queue.QueueStruct target = rows.get(newIndex - 1);
        if (target.isRemote()) {
            rsp.sendError(423, Messages.error_queuePositionIsRemote(newIndex));
            return;
        }

        try {
            LockableResourcesManager.get().changeQueueOrder(queueId, target.getId());
        } catch (IOException e) {
            rsp.sendError(423, e.toString().replace("java.io.IOException: ", ""));
            return;
        }

        rsp.forwardToPreviousPage(req);
    }

    // ---------------------------------------------------------------------------
    /** Returns a page of queue items as JSON for server-side pagination. */
    @Restricted(NoExternalUse.class)
    @RequirePOST
    public void doGetQueuePage(final StaplerRequest2 req, final StaplerResponse2 rsp)
            throws IOException, ServletException {
        Jenkins.get().checkPermission(VIEW);

        int page = 1;
        int size = 25;
        String filter = Util.fixEmptyAndTrim(req.getParameter("filter"));
        String typeFilter = Util.fixEmptyAndTrim(req.getParameter("type"));
        String requestFilter = Util.fixEmptyAndTrim(req.getParameter("request"));
        String requestedByFilter = Util.fixEmptyAndTrim(req.getParameter("requestedBy"));
        // the resource detail page lists only the entries that wait for its resource
        String resourceName = Util.fixEmptyAndTrim(req.getParameter("resource"));
        final LockableResource resourceFilter = resourceName == null ? null : getResource(resourceName);
        if (resourceName != null && resourceFilter == null) {
            rsp.sendError(404);
            return;
        }

        try {
            String pageParam = req.getParameter("page");
            if (pageParam != null) page = Math.max(1, Integer.parseInt(pageParam));
        } catch (NumberFormatException ignored) {
        }
        try {
            String sizeParam = req.getParameter("size");
            if (sizeParam != null) size = Math.max(1, Math.min(200, Integer.parseInt(sizeParam)));
        } catch (NumberFormatException ignored) {
        }

        Queue queue;
        try {
            queue = getQueue();
        } catch (Descriptor.FormException e) {
            rsp.sendError(500, e.getMessage());
            return;
        }

        List<Queue.QueueStruct> allItems = queue.getAll();
        // Rows keep their position in the whole queue, so the number shown next to a filtered row is
        // the same number Change Position expects.
        final Map<Queue.QueueStruct, Integer> queuePositions = new IdentityHashMap<>();
        for (int i = 0; i < allItems.size(); i++) {
            queuePositions.put(allItems.get(i), i + 1);
        }
        // Grouped over the whole queue, so a filtered or paged row still tells how many rows its request has.
        final List<RequestGroup> groupList =
                groupRequests(allItems.stream().map(Queue.QueueStruct::getId).collect(Collectors.toList()));
        final Map<Queue.QueueStruct, RequestGroup> requestGroups = new IdentityHashMap<>();
        for (int i = 0; i < allItems.size(); i++) {
            requestGroups.put(allItems.get(i), groupList.get(i));
        }

        if (resourceFilter != null) {
            allItems = allItems.stream()
                    .filter(item -> item.isWaitingFor(resourceFilter))
                    .collect(Collectors.toList());
        }
        // Apply filter if provided
        if (filter != null || typeFilter != null || requestFilter != null || requestedByFilter != null) {
            final String lowerFilter = filter != null ? filter.toLowerCase(Locale.ENGLISH) : null;
            final String lowerTypeFilter = typeFilter != null ? typeFilter.toLowerCase(Locale.ENGLISH) : null;
            final String lowerRequestFilter = requestFilter != null ? requestFilter.toLowerCase(Locale.ENGLISH) : null;
            final String lowerRequestedByFilter =
                    requestedByFilter != null ? requestedByFilter.toLowerCase(Locale.ENGLISH) : null;
            allItems = allItems.stream()
                    .filter(item -> {
                        if (lowerTypeFilter != null
                                && !getQueueItemType(item)
                                        .toLowerCase(Locale.ENGLISH)
                                        .contains(lowerTypeFilter)) {
                            return false;
                        }
                        if (lowerRequestFilter != null
                                && !getQueueItemRequestText(item)
                                        .toLowerCase(Locale.ENGLISH)
                                        .contains(lowerRequestFilter)) {
                            return false;
                        }
                        if (lowerRequestedByFilter != null) {
                            String requestedByText = item.getRequestedBy();
                            if (!requestedByText.toLowerCase(Locale.ENGLISH).contains(lowerRequestedByFilter)) {
                                return false;
                            }
                        }

                        if (lowerFilter == null) {
                            return true;
                        }

                        if (item.resourcesMatch()) {
                            for (LockableResource r : item.getRequiredResources()) {
                                if (r.getName().toLowerCase(Locale.ENGLISH).contains(lowerFilter)) return true;
                            }
                        }
                        if (item.labelsMatch()
                                && item.getRequiredLabel()
                                        .toLowerCase(Locale.ENGLISH)
                                        .contains(lowerFilter)) {
                            return true;
                        }
                        Run<?, ?> b = item.getBuild();
                        if (b != null
                                && b.getFullDisplayName()
                                        .toLowerCase(Locale.ENGLISH)
                                        .contains(lowerFilter)) {
                            return true;
                        }
                        // Remote rows have no resource list, no label and no build, so without these two
                        // the free-text filter could only ever match their lock id.
                        if (getQueueItemRequestText(item)
                                .toLowerCase(Locale.ENGLISH)
                                .contains(lowerFilter)) {
                            return true;
                        }
                        if (item.getRequestedBy().toLowerCase(Locale.ENGLISH).contains(lowerFilter)) {
                            return true;
                        }
                        return item.getId().toLowerCase(Locale.ENGLISH).contains(lowerFilter);
                    })
                    .collect(Collectors.toList());
        }

        int total = allItems.size();
        int pages = (int) Math.ceil((double) total / size);
        int fromIndex = Math.min((page - 1) * size, total);
        int toIndex = Math.min(fromIndex + size, total);
        List<Queue.QueueStruct> pageItems = allItems.subList(fromIndex, toIndex);

        // Build JSON response
        net.sf.json.JSONObject result = new net.sf.json.JSONObject();
        result.put("page", page);
        result.put("size", size);
        result.put("total", total);
        result.put("pages", pages);

        net.sf.json.JSONArray items = new net.sf.json.JSONArray();
        for (Queue.QueueStruct item : pageItems) {
            net.sf.json.JSONObject obj = new net.sf.json.JSONObject();
            obj.put("index", queuePositions.get(item));
            obj.put("id", item.getId());
            RequestGroup group = requestGroups.get(item);
            obj.put("requestRows", group.rows);
            obj.put("requestRow", group.row);
            // The resource page lists only the rows for its own resource, so the other rows of a request are
            // never next to it there. It keeps the row count but gets no color.
            if (group.rows > 1 && resourceFilter == null) {
                obj.put("requestColor", group.color);
            }
            obj.put("priority", item.getPriority());
            obj.put("queuedAt", item.getQueuedAt());
            obj.put("requestText", getQueueItemRequestText(item));
            obj.put(
                    "queuedAtHuman",
                    item.getQueuedAt() > 0
                            ? Util.getTimeSpanString(System.currentTimeMillis() - item.getQueuedAt())
                            : "");

            obj.put("requestedBy", item.getRequestedBy());
            obj.put("requestedByUrl", item.getRequestedByUrl());

            if (item.isRemote()) {
                obj.put("type", "remote");
                obj.put("request", item.getRemoteRequest());
                obj.put("reason", item.getRemoteReason());
            } else if (!item.getCandidateNames().isEmpty()) {
                obj.put("type", "candidates");
                obj.put("request", String.join(", ", item.getCandidateNames()));
                obj.put("reason", item.getRequiredNumber() + " required");
            } else if (item.resourcesMatch()) {
                obj.put("type", "resources");
                net.sf.json.JSONArray resources = new net.sf.json.JSONArray();
                for (LockableResource r : item.getRequiredResources()) {
                    net.sf.json.JSONObject ro = new net.sf.json.JSONObject();
                    ro.put("name", r.getName());
                    ro.put("ephemeral", r.isEphemeral());
                    ro.put("description", r.getDescription() != null ? r.getDescription() : "");
                    resources.add(ro);
                }
                obj.put("request", resources);
                obj.put("reason", getQueueItemResourcesReason(item));
            } else if (item.labelsMatch()) {
                obj.put("type", "label");
                obj.put("request", item.getRequiredLabel());
                String requiredNum = item.getRequiredNumber();
                obj.put("reason", "0".equals(requiredNum) ? "all" : requiredNum + " required");
            } else {
                obj.put("type", "groovy");
                obj.put("request", "Groovy expression");
                obj.put("reason", "");
            }

            items.add(obj);
        }
        result.put("items", items);

        // Warning info: count and age both describe the listed entries, so the oldest one is looked up in
        // the filtered list. Entries without a queue time (queued by an older plugin version) are skipped,
        // as in Queue#getOldest().
        Queue.QueueStruct oldest = allItems.stream()
                .filter(item -> item.getQueuedAt() > 0)
                .min(Comparator.comparingLong(Queue.QueueStruct::getQueuedAt))
                .orElse(null);
        if (oldest != null && oldest.takeTooLong()) {
            result.put("warningCount", allItems.size());
            result.put("warningAge", Util.getTimeSpanString(System.currentTimeMillis() - oldest.getQueuedAt()));
        }

        rsp.setContentType("application/json;charset=UTF-8");
        rsp.getWriter().write(result.toString());
    }

    /** Number of marker colors the Queue tab uses for lock requests that span several rows. */
    static final int REQUEST_COLORS = 8;

    /** Where a Queue tab row sits in its lock request. */
    @Restricted(NoExternalUse.class)
    static final class RequestGroup {
        /** Rows the request has in the whole queue. */
        final int rows;
        /** 1 based number of this row within its request. */
        final int row;
        /** Marker color, below {@code REQUEST_COLORS}. Only meaningful when the request has more than one row. */
        final int color;

        RequestGroup(int rows, int row, int color) {
            this.rows = rows;
            this.row = row;
            this.color = color;
        }
    }

    /**
     * Groups the Queue tab rows by lock request, given the request id of each row in queue order. A request that
     * waits for several resources shows one row per resource, and all of them carry the request's id. Every row
     * has an id: local entries get one when they are first read, and remote entries use their lock id.
     *
     * <p>The color is based on the request id. When the split request just before it in the queue has the same
     * color, the next color is used instead, so two split requests are never next to each other in the same color
     * in queue order. Because of that step a request can change color when a request ahead of it leaves the queue,
     * and filters or a sorted column can still put two requests of the same color next to each other.
     */
    @Restricted(NoExternalUse.class)
    static List<RequestGroup> groupRequests(final List<String> ids) {
        final Map<String, Integer> rowsPerRequest = new HashMap<>();
        for (String id : ids) {
            rowsPerRequest.merge(id, 1, Integer::sum);
        }
        final List<RequestGroup> groups = new ArrayList<>(ids.size());
        final Map<String, Integer> seenRows = new HashMap<>();
        final Map<String, Integer> colors = new HashMap<>();
        int previousColor = -1;
        for (String id : ids) {
            final int total = rowsPerRequest.get(id);
            if (total < 2) {
                groups.add(new RequestGroup(1, 1, 0));
                continue;
            }
            final int row = seenRows.merge(id, 1, Integer::sum);
            Integer color = colors.get(id);
            if (color == null) {
                color = Math.floorMod(id.hashCode(), REQUEST_COLORS);
                if (color == previousColor) {
                    color = (color + 1) % REQUEST_COLORS;
                }
                colors.put(id, color);
                previousColor = color;
            }
            groups.add(new RequestGroup(total, row, color));
        }
        return groups;
    }

    private String getQueueItemType(final Queue.QueueStruct item) {
        if (item.isRemote()) {
            return "remote";
        }
        if (!item.getCandidateNames().isEmpty()) {
            return "candidates";
        }
        if (item.resourcesMatch()) {
            return "resources";
        }
        if (item.labelsMatch()) {
            return "label";
        }
        return "groovy";
    }

    private String getQueueItemRequestText(final Queue.QueueStruct item) {
        if (item.isRemote()) {
            return item.getRemoteRequest();
        }
        if (!item.getCandidateNames().isEmpty()) {
            return String.join(", ", item.getCandidateNames());
        }
        if (item.resourcesMatch()) {
            return item.getRequiredResources().stream()
                    .map(LockableResource::getName)
                    .collect(Collectors.joining(", "));
        }
        if (item.labelsMatch()) {
            return item.getRequiredLabel();
        }
        return "Groovy expression";
    }

    /**
     * Why a request for named resources is still waiting: who reserved, locked, queued or disabled each busy
     * resource.
     * When several resources are requested, each reason names its resource.
     */
    private static String getQueueItemResourcesReason(final Queue.QueueStruct item) {
        List<LockableResource> required = item.getRequiredResources();
        List<String> reasons = new ArrayList<>();
        for (LockableResource resource : required) {
            String reason = getResourceBusyReason(resource);
            if (reason != null) {
                reasons.add(
                        required.size() > 1
                                ? Messages.LockableResourcesRootAction_queueReason_resource(resource.getName(), reason)
                                : reason);
            }
        }
        return String.join("; ", reasons);
    }

    private static String getResourceBusyReason(final LockableResource resource) {
        if (resource.isReserved()) {
            return Messages.LockableResourcesRootAction_queueReason_reserved(resource.getReservedBy());
        }
        LockHolder holder = resource.getLockedBy();
        if (holder != null) {
            if (holder.isRemote()) {
                String clientId = Util.fixEmptyAndTrim(holder.getClientId());
                return clientId != null
                        ? Messages.LockableResourcesRootAction_queueReason_lockedByRemoteClient(clientId)
                        : Messages.LockableResourcesRootAction_queueReason_lockedRemotely();
            }
            return holder.getBuild() != null
                    ? Messages.LockableResourcesRootAction_queueReason_lockedBy(holder.getBuild())
                    : Messages.LockableResourcesRootAction_queueReason_locked();
        }
        if (resource.isQueued()) {
            // a Freestyle build took the resource and still waits for an executor
            String project = Util.fixEmptyAndTrim(resource.getQueueItemProject());
            return project != null
                    ? Messages.LockableResourcesRootAction_queueReason_queuedBy(project)
                    : Messages.LockableResourcesRootAction_queueReason_queued();
        }
        if (resource.isDisabled()) {
            String cause = Util.fixEmptyAndTrim(resource.getDisabledCause());
            return cause != null
                    ? Messages.LockableResourcesRootAction_queueReason_disabledBecause(cause)
                    : Messages.LockableResourcesRootAction_queueReason_disabled();
        }
        return null;
    }

    // ---------------------------------------------------------------------------
    /** Parse properties from a JSON array. */
    private List<LockableResourceProperty> parsePropertiesFromJson(net.sf.json.JSONObject json) {
        List<LockableResourceProperty> properties = new ArrayList<>();
        net.sf.json.JSONArray propsArr = json.optJSONArray("properties");
        if (propsArr != null) {
            for (int i = 0; i < propsArr.size(); i++) {
                net.sf.json.JSONObject p = propsArr.getJSONObject(i);
                String pName = Util.fixEmptyAndTrim(p.optString("name", null));
                String pValue = p.optString("value", "");
                if (pName != null) {
                    LockableResourceProperty prop = new LockableResourceProperty();
                    prop.setName(pName);
                    prop.setValue(pValue);
                    properties.add(prop);
                }
            }
        }
        return properties;
    }

    // ---------------------------------------------------------------------------
    /** Create a new lockable resource from the management page. */
    @Restricted(NoExternalUse.class)
    @RequirePOST
    public void doCreateResource(final StaplerRequest2 req, final StaplerResponse2 rsp)
            throws IOException, ServletException {
        Jenkins.get().checkPermission(CONFIGURE);

        String name;
        String description;
        String labels;
        String group;
        String executors;
        List<LockableResourceProperty> properties = new ArrayList<>();

        String contentType = req.getContentType();
        if (contentType != null && contentType.contains("application/json")) {
            // JSON body from the inline dialog
            net.sf.json.JSONObject json = net.sf.json.JSONObject.fromObject(
                    new String(req.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            name = Util.fixEmptyAndTrim(json.optString("name", null));
            description = Util.fixEmptyAndTrim(json.optString("description", null));
            labels = Util.fixEmptyAndTrim(json.optString("labels", null));
            group = Util.fixEmptyAndTrim(json.optString("group", null));
            executors = Util.fixEmptyAndTrim(json.optString("executors", null));
            properties = parsePropertiesFromJson(json);
        } else {
            // Form-encoded (e.g. from tests)
            name = Util.fixEmptyAndTrim(req.getParameter("name"));
            description = Util.fixEmptyAndTrim(req.getParameter("description"));
            labels = Util.fixEmptyAndTrim(req.getParameter("labels"));
            group = Util.fixEmptyAndTrim(req.getParameter("group"));
            executors = Util.fixEmptyAndTrim(req.getParameter("executors"));
        }

        if (name == null) {
            rsp.sendError(400, "Resource name is required.");
            return;
        }
        int executorCount = parseExecutors(name, executors);
        if (executorCount < 1) {
            rsp.sendError(400, Messages.error_invalidExecutors(name, executors));
            return;
        }

        LockableResourcesManager manager = LockableResourcesManager.get();
        if (manager.fromName(name) != null) {
            rsp.sendError(409, Messages.error_resourceAlreadyExists(name));
            return;
        }

        LockableResource resource = new LockableResource(name);
        resource.setGroup(group);
        resource.setExecutors(executorCount);

        if (description != null) {
            resource.setDescription(description);
        }
        if (labels != null) {
            resource.setLabelsFromString(labels);
        }
        if (!properties.isEmpty()) {
            resource.setProperties(properties);
        }

        boolean added = manager.addResource(resource, /*doSave*/ true);
        if (!added) {
            rsp.sendError(409, Messages.error_resourceAlreadyExists(name));
            return;
        }

        rsp.forwardToPreviousPage(req);
    }

    // ---------------------------------------------------------------------------
    /**
     * Parses the executor count sent by the resource editor.
     *
     * @return the count, 1 when none was sent, or 0 when the value is not a positive number
     */
    private static int parseExecutors(String name, @CheckForNull String executors) {
        if (executors == null) {
            return 1;
        }
        try {
            return Math.max(0, Integer.parseInt(executors));
        } catch (NumberFormatException e) {
            LOGGER.fine(() -> "Invalid executor count '" + executors + "' for resource " + name);
            return 0;
        }
    }

    // ---------------------------------------------------------------------------
    /** Edit an existing lockable resource from the management page. */
    @Restricted(NoExternalUse.class)
    @RequirePOST
    public void doEditResource(final StaplerRequest2 req, final StaplerResponse2 rsp)
            throws IOException, ServletException {
        Jenkins.get().checkPermission(CONFIGURE);

        String contentType = req.getContentType();
        if (contentType == null || !contentType.contains("application/json")) {
            rsp.sendError(400, "JSON body required.");
            return;
        }

        net.sf.json.JSONObject json = net.sf.json.JSONObject.fromObject(
                new String(req.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));

        String name = Util.fixEmptyAndTrim(json.optString("name", null));
        if (name == null) {
            rsp.sendError(400, "Resource name is required.");
            return;
        }

        LockableResourcesManager manager = LockableResourcesManager.get();
        synchronized (LockableResourcesManager.syncResources) {
            LockableResource resource = manager.fromName(name);
            if (resource == null) {
                rsp.sendError(404, Messages.error_resourceDoesNotExist(name));
                return;
            }

            if (resource.isEphemeral()
                    && json.has("group")
                    && !ResourceGroup.DEFAULT_NAME.equals(
                            LockableResource.normalizeGroup(json.optString("group", null)))) {
                rsp.sendError(400, Messages.error_ephemeralResourceGroup(name));
                return;
            }

            int executorCount = resource.getExecutors();
            if (json.has("executors")) {
                // optional, so that an editor which does not know the field keeps the current count;
                // a field that is sent must hold a count, an empty one must not reset it to the default
                String executors = Util.fixEmptyAndTrim(json.optString("executors", null));
                if (executors == null) {
                    rsp.sendError(400, Messages.error_missingExecutors(name));
                    return;
                }
                executorCount = parseExecutors(name, executors);
                if (executorCount < 1) {
                    rsp.sendError(400, Messages.error_invalidExecutors(name, executors));
                    return;
                }
                if (resource.isEphemeral() && executorCount > 1) {
                    rsp.sendError(400, Messages.error_ephemeralResourceExecutors(name));
                    return;
                }
            }

            resource.setDescription(Util.fixEmptyAndTrim(json.optString("description", null)));
            resource.setExecutors(executorCount);
            resource.setLabelsFromString(Util.fixEmptyAndTrim(json.optString("labels", null)));
            if (json.has("group")) {
                resource.setGroup(Util.fixEmptyAndTrim(json.optString("group", null)));
            }
            resource.setProperties(parsePropertiesFromJson(json));

            manager.save();
        }
        manager.refreshQueue();
        rsp.forwardToPreviousPage(req);
    }

    // ---------------------------------------------------------------------------
    /** Delete a lockable resource from the management page. */
    @Restricted(NoExternalUse.class)
    @RequirePOST
    public void doDeleteResource(final StaplerRequest2 req, final StaplerResponse2 rsp)
            throws IOException, ServletException {
        Jenkins.get().checkPermission(CONFIGURE);

        String name = req.getParameter("resource");
        LockableResourcesManager manager = LockableResourcesManager.get();
        synchronized (LockableResourcesManager.syncResources) {
            LockableResource resource = manager.fromName(name);
            if (resource == null) {
                rsp.sendError(404, Messages.error_resourceDoesNotExist(name));
                return;
            }

            if (!resource.isFree()) {
                String cause = resource.isLocked() ? "locked" : resource.isReserved() ? "reserved" : "queued";
                rsp.sendError(423, Messages.error_resourceAlreadyLocked(name) + " (" + cause + ")");
                return;
            }

            List<LockableResource> toRemove = new ArrayList<>();
            toRemove.add(resource);
            manager.removeResources(toRemove);
            manager.save();
        }
        rsp.forwardToPreviousPage(req);
    }

    // ---------------------------------------------------------------------------
    /**
     * Moves a resource one position up or down in the resource list from the management page.
     * Parameters: {@code resource} (the name) and {@code direction} ({@code up} or {@code down}).
     * Moving the first resource up or the last one down changes nothing.
     */
    @Restricted(NoExternalUse.class)
    @RequirePOST
    public void doMoveResource(final StaplerRequest2 req, final StaplerResponse2 rsp)
            throws IOException, ServletException {
        Jenkins.get().checkPermission(CONFIGURE);

        String name = req.getParameter("resource");
        String direction = req.getParameter("direction");
        final boolean up;
        if ("up".equals(direction)) {
            up = true;
        } else if ("down".equals(direction)) {
            up = false;
        } else {
            rsp.sendError(400, Messages.error_invalidMoveDirection(direction));
            return;
        }

        LockableResourcesManager manager = LockableResourcesManager.get();
        synchronized (LockableResourcesManager.syncResources) {
            LockableResource resource = manager.fromName(name);
            if (resource == null) {
                rsp.sendError(404, Messages.error_resourceDoesNotExist(name));
                return;
            }
            if (manager.moveResource(resource, up)) {
                LOGGER.info(
                        "doMoveResource: user='" + getUserName() + "' resource=" + name + " direction=" + direction);
            }
        }
        rsp.forwardToPreviousPage(req);
    }

    // ---------------------------------------------------------------------------
    private List<LockableResource> getResourcesFromRequest(final StaplerRequest2 req, final StaplerResponse2 rsp)
            throws IOException, ServletException {
        // todo, when you try to improve the API to use multiple resources (a list instead of single
        // one)
        // this will be the best place to change it. Probably it will be enough to add a code piece here
        // like req.getParameter("resources"); And split the content by some delimiter like ' ' (space)
        String name = req.getParameter("resource");
        LockableResource r = LockableResourcesManager.get().fromName(name);
        if (r == null) {
            rsp.sendError(404, Messages.error_resourceDoesNotExist(name));
            return null;
        }

        List<LockableResource> resources = new ArrayList<>();
        resources.add(r);
        return resources;
    }

    // ---------------------------------------------------------------------------
    /**
     * Sends 423 with the disabled cause when one of the resources is disabled.
     *
     * @return {@code true} if an error has been sent.
     */
    private static boolean sendErrorIfDisabled(final List<LockableResource> resources, final StaplerResponse2 rsp)
            throws IOException {
        for (LockableResource resource : resources) {
            String cause = resource.getDisabledCause();
            if (cause != null) {
                rsp.sendError(423, Messages.error_resourceDisabled(resource.getName(), cause));
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------------------
    /**
     * Routes {@code /lockable-resources/remote/*} to the remote lock API.
     */
    public Object getDynamic(String token) {
        if ("remote".equals(token)) {
            return new RemoteRouterAction();
        }
        return null;
    }

    /** Routes {@code /lockable-resources/remote/v1/*} to {@link RemoteApiV1Action}. */
    @Restricted(NoExternalUse.class)
    public static final class RemoteRouterAction {
        public Object getDynamic(String token) {
            if ("v1".equals(token)) {
                return new RemoteApiV1Action();
            }
            return null;
        }
    }
}
