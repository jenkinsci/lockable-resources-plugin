/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.BulkChange;
import hudson.Extension;
import hudson.Util;
import hudson.console.ModelHyperlinkNote;
import hudson.init.InitMilestone;
import hudson.init.Terminator;
import hudson.model.Cause;
import hudson.model.Descriptor;
import hudson.model.Run;
import hudson.model.listeners.SaveableListener;
import hudson.util.FormValidation;
import java.io.IOException;
import java.io.PrintStream;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import jenkins.model.GlobalConfiguration;
import jenkins.model.Jenkins;
import jenkins.util.SystemProperties;
import jenkins.util.Timer;
import net.sf.json.JSONObject;
import org.jenkins.plugins.lockableresources.actions.LockedResourcesBuildAction;
import org.jenkins.plugins.lockableresources.queue.LockableResourcesStruct;
import org.jenkins.plugins.lockableresources.queue.QueuedContextStruct;
import org.jenkins.plugins.lockableresources.remote.RemoteCatalogCache;
import org.jenkins.plugins.lockableresources.remote.RemoteQueueEntry;
import org.jenkins.plugins.lockableresources.remote.RemoteResolver;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.scriptsecurity.sandbox.groovy.SecureGroovyScript;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.verb.POST;

@Extension
@Symbol("lockableResourcesManager")
public class LockableResourcesManager extends GlobalConfiguration {

    /** Object to synchronized operations over LRM */
    public static final Object syncResources = new Object();

    private List<LockableResource> resources;

    private List<ResourceGroup> resourceGroups = new ArrayList<>();

    /**
     * Remote connections are persisted as a list for GlobalConfiguration/XStream compatibility.
     */
    private List<RemoteConnection> remotes;

    private final transient Cache<Long, List<LockableResource>> cachedCandidates =
            CacheBuilder.newBuilder().expireAfterWrite(5, TimeUnit.MINUTES).build();
    /**
     * Names of the resources {@link #tryQueue} picked for each Freestyle or matrix configuration queue item
     * in its last successful round, by queue item id. The build locks exactly these when it starts (see
     * {@link #takePickedResourceNames}). Each round that gets the resources writes the entry again, so the
     * build always uses its last successful round. Entries of items that leave the queue without starting
     * expire after five minutes.
     */
    private final transient Cache<Long, List<String>> pickedForQueueItem =
            CacheBuilder.newBuilder().expireAfterWrite(5, TimeUnit.MINUTES).build();

    private static final Logger LOGGER = Logger.getLogger(LockableResourcesManager.class.getName());

    /**
     * One line per resource state change, for working out who held what and when.
     *
     * <p>Separate from {@link #LOGGER} so it can be turned on by itself: switching the main logger to
     * FINE to see holdings would bury them in unrelated debug output.
     *
     * <p>The line is written where the state actually changes, under the same lock that guards it, so
     * the order of these lines is the order the resources really changed hands. That is the whole
     * point of it: a client can only timestamp its own call to release, which returns after the server
     * has already freed the resource and possibly handed it to someone else - so two clients' logs can
     * appear to overlap on a resource that was never held twice. Reconstructing exclusion from the
     * clients therefore cannot distinguish a real double-grant from a slow round trip, and this can.
     *
     * <p>Format: {@code LRA|<epochMs>|<LOCAL|REMOTE>|<ACQUIRED|RELEASED>|<resource>|<holder>}, where
     * holder is the lock id for a remote hold and the build id for a local one.
     */
    private static final Logger AUDIT = Logger.getLogger("org.jenkins.plugins.lockableresources.audit");

    /**
     * Records a resource changing hands. Costs one level check when the logger is off, which is the
     * normal case - a load test can afford the lines, ordinary use should not pay for them.
     */
    private static void audit(String kind, String event, String resourceName, String holder) {
        if (AUDIT.isLoggable(Level.FINE)) {
            AUDIT.fine(
                    "LRA|" + System.currentTimeMillis() + "|" + kind + "|" + event + "|" + resourceName + "|" + holder);
        }
    }

    private boolean allowEmptyOrNullValues;

    private boolean requireDistinctResources;

    /**
     * When enabled, a lock step fails immediately if it requests more resources with a label than
     * exist with that label. When disabled (default), the step waits until enough resources exist.
     */
    private boolean failFastOnInsufficientResources;

    /**
     * When enabled, a lock step on a label that no resource in the selected group has yet waits until
     * such a resource is added. When disabled (default), the step fails.
     */
    private boolean waitForMissingLabels;

    /**
     * Controls whether ephemeral resources can be created automatically.
     * When enabled (default), locking a non-existent resource creates it dynamically.
     * When disabled, locking a non-existent resource will block until it is manually created.
     */
    private boolean allowEphemeralResources = true;

    /**
     * When enabled, a resource that is created on the fly because a build locks a name that does not
     * exist is created as a regular resource, so it stays after the build releases it. When disabled
     * (default), such a resource is ephemeral and is removed when no build uses it anymore.
     */
    private boolean keepEphemeralResources;

    /**
     * Only used when this lockable resource is tried to be locked by {@link LockStep}, otherwise
     * (freestyle builds) regular Jenkins queue is used.
     */
    private final List<QueuedContextStruct> queuedContexts = new ArrayList<>();

    /** In-memory lock statistics, counted since this manager was created (see {@link LockStatistics}). */
    private final transient LockStatisticsRecorder statisticsRecorder =
            new LockStatisticsRecorder(System.currentTimeMillis());

    /**
     * Remote acquire requests waiting for resources. Transient: does not survive Jenkins restart
     * (remote locks are expected to be released before restart per operator runbook).
     * All access must be under {@link #syncResources}.
     */
    private transient List<RemoteQueueEntry> remoteQueueEntries;

    // cache to enable / disable saving lockable-resources state
    private int enableSave = -1;

    /** When true the remote lock REST API (/remote/v1/*) is active on this server. */
    private boolean remoteApiEnabled = false;

    /**
     * Maintenance switch. While false the remote API keeps serving every endpoint except
     * {@code POST /acquire}, so leases already held can heartbeat and release undisturbed while no new
     * ones are handed out. Requests already queued keep their place and are still promoted.
     */
    private boolean acceptNewAcquires = true;

    /**
     * Only resources that carry this label are exposed via the remote API.
     * When empty or null, no resources are exposed (opt-in: must explicitly set a label).
     */
    private String exposeLabel = "";

    /**
     * Client identifier sent to remote servers in POST /acquire.
     * When empty the Jenkins root URL is used as a fallback.
     */
    private String clientId = "";

    /**
     * When non-empty, every {@code lock()} step on this controller is transparently delegated
     * to the remote server identified by this serverId (delegated mode).  Explicit
     * {@code serverId} in the DSL is overridden by this setting (an INFO log is emitted).
     */
    private String forcedServerId = "";

    private static final int enabledBlockedCount =
            SystemProperties.getInteger(Constants.SYSTEM_PROPERTY_PRINT_BLOCKED_RESOURCE, 2);
    private static final int enabledCausesCount =
            SystemProperties.getInteger(Constants.SYSTEM_PROPERTY_PRINT_QUEUE_INFO, 2);

    private static final boolean asyncSaveEnabled =
            SystemProperties.getBoolean(Constants.SYSTEM_PROPERTY_ASYNC_SAVE, true);
    private static final long saveCoalesceMs =
            SystemProperties.getLong(Constants.SYSTEM_PROPERTY_SAVE_COALESCE_MS, 1000L);

    private transient volatile AtomicBoolean savePending;
    private transient volatile ScheduledExecutorService saveExecutor;

    /** Single scheduled timeout task. Guarded by {@link #syncResources}. */
    private transient ScheduledFuture<?> nextTimeoutTask;

    /** Deadline (epoch ms) the current {@link #nextTimeoutTask} targets. 0 = none. */
    private transient long nextTimeoutDeadline;

    /** Single scheduled delayed-release task. Guarded by {@link #syncResources}. */
    private transient ScheduledFuture<?> nextReleaseTask;

    /** Epoch millis the {@link #nextReleaseTask} runs at, 0 when none. Guarded by {@link #syncResources}. */
    private transient long nextReleaseAt;

    /**
     * True while some resource may have a pending delayed release. Lets the periodic safety net skip
     * {@link #releaseDueResources()} without locking when no release delay is used. Set when a release
     * delay starts and after {@link #load()} finds a persisted one, recomputed by {@link
     * #releaseDueResources()}. Volatile, so {@link #load()} sets it without taking {@link #syncResources}.
     */
    private transient volatile boolean releaseDelayPending;

    @DataBoundSetter
    public void setAllowEmptyOrNullValues(boolean allowEmptyOrNullValues) {
        this.allowEmptyOrNullValues = allowEmptyOrNullValues;
    }

    public boolean isAllowEmptyOrNullValues() {
        return allowEmptyOrNullValues;
    }

    @DataBoundSetter
    public void setRequireDistinctResources(boolean requireDistinctResources) {
        this.requireDistinctResources = requireDistinctResources;
    }

    public boolean isRequireDistinctResources() {
        return requireDistinctResources;
    }

    @DataBoundSetter
    public void setFailFastOnInsufficientResources(boolean failFastOnInsufficientResources) {
        this.failFastOnInsufficientResources = failFastOnInsufficientResources;
    }

    public boolean isFailFastOnInsufficientResources() {
        return failFastOnInsufficientResources;
    }

    @DataBoundSetter
    public void setWaitForMissingLabels(boolean waitForMissingLabels) {
        this.waitForMissingLabels = waitForMissingLabels;
    }

    public boolean isWaitForMissingLabels() {
        return waitForMissingLabels;
    }

    /**
     * Sets whether ephemeral resources can be created automatically.
     *
     * @param allowEphemeralResources true to allow automatic creation of ephemeral resources
     */
    @DataBoundSetter
    public void setAllowEphemeralResources(boolean allowEphemeralResources) {
        this.allowEphemeralResources = allowEphemeralResources;
    }

    /**
     * Returns whether ephemeral resources are allowed.
     *
     * @return true if ephemeral resources can be created automatically
     */
    public boolean isAllowEphemeralResources() {
        return allowEphemeralResources;
    }

    /**
     * Sets whether resources created on the fly by a build are kept after they are released.
     *
     * @param keepEphemeralResources true to keep such resources as regular resources
     */
    @DataBoundSetter
    public void setKeepEphemeralResources(boolean keepEphemeralResources) {
        this.keepEphemeralResources = keepEphemeralResources;
    }

    /**
     * Returns whether resources created on the fly by a build are kept after they are released.
     *
     * @return true if such resources are created as regular resources and are not removed
     */
    public boolean isKeepEphemeralResources() {
        return keepEphemeralResources;
    }

    /**
     * Tells whether a resource that a build creates on the fly is kept after it is released: when the
     * lock step or the freestyle job asks for it ({@code keepResource}), or when the global
     * {@link #isKeepEphemeralResources()} option is enabled.
     *
     * @param requested true when the lock step or the job asked to keep the resource it creates
     * @return true if the resource is created as a regular resource, false if it is ephemeral
     */
    @Restricted(NoExternalUse.class)
    public boolean shouldKeep(boolean requested) {
        return requested || keepEphemeralResources;
    }

    // ---------------------------------------------------------------------------
    /** C-tor */
    @SuppressFBWarnings(
            value = "MC_OVERRIDABLE_METHOD_CALL_IN_CONSTRUCTOR",
            justification = "Common Jenkins pattern to call method that can be overridden")
    public LockableResourcesManager() {
        resources = new ArrayList<>();
        remotes = new ArrayList<>();
        load();
        resourceGroups = getResourceGroups();
    }

    /** The in-memory lock statistics of all resources. */
    @NonNull
    @Restricted(NoExternalUse.class)
    public LockStatisticsRecorder getStatisticsRecorder() {
        return statisticsRecorder;
    }

    /**
     * Loads the configuration, then keeps the periodic safety net ({@link
     * org.jenkins.plugins.lockableresources.queue.LockWaitTimeoutPeriodicWork}) active when a resource has
     * a persisted release delay, so it is released even if {@link FreeDeadJobs#resumeDelayedReleases()}
     * returned early.
     */
    @Override
    public synchronized void load() {
        super.load();
        List<LockableResource> loaded = this.resources;
        if (loaded == null) {
            return;
        }
        for (LockableResource resource : loaded) {
            if (resource.getReleaseAt() > 0) {
                releaseDelayPending = true;
                return;
            }
        }
    }

    /**
     * Called by XStream after deserialization to restore defaults for newly added fields.
     */
    private Object readResolve() {
        resourceGroups = getResourceGroups();
        if (remotes == null) {
            remotes = new ArrayList<>();
        }
        if (exposeLabel == null) {
            exposeLabel = "";
        }
        if (clientId == null) {
            clientId = "";
        }
        if (forcedServerId == null) {
            forcedServerId = "";
        }
        return this;
    }

    @DataBoundSetter
    public void setRemoteApiEnabled(boolean remoteApiEnabled) {
        this.remoteApiEnabled = remoteApiEnabled;
    }

    public boolean isRemoteApiEnabled() {
        return remoteApiEnabled;
    }

    @DataBoundSetter
    public void setAcceptNewAcquires(boolean acceptNewAcquires) {
        this.acceptNewAcquires = acceptNewAcquires;
    }

    public boolean isAcceptNewAcquires() {
        return acceptNewAcquires;
    }

    @DataBoundSetter
    public void setExposeLabel(String exposeLabel) {
        this.exposeLabel = exposeLabel != null ? exposeLabel : "";
    }

    public String getExposeLabel() {
        return exposeLabel;
    }

    /**
     * The configured {@code exposeLabel}(s) as a set. {@code exposeLabel} is a whitespace-separated list of
     * labels (same convention as {@link LockableResource#getLabelsAsList()}); a resource is exposed to remote
     * clients if it carries <em>any</em> of them (OR). An empty/blank value exposes nothing (opt-in). A single
     * label is simply a one-element set, so existing single-label configurations behave unchanged.
     */
    @NonNull
    @Restricted(NoExternalUse.class)
    public Set<String> getExposeLabels() {
        if (exposeLabel == null || exposeLabel.isBlank()) {
            return Collections.emptySet();
        }
        Set<String> labels = new HashSet<>();
        for (String l : exposeLabel.split("\\s+")) {
            if (!l.isEmpty()) {
                labels.add(l);
            }
        }
        return labels;
    }

    @DataBoundSetter
    public void setClientId(String clientId) {
        this.clientId = clientId != null ? clientId.trim() : "";
    }

    public String getClientId() {
        return clientId;
    }

    @DataBoundSetter
    public void setForcedServerId(String forcedServerId) {
        this.forcedServerId = forcedServerId != null ? forcedServerId.trim() : "";
    }

    public String getForcedServerId() {
        return forcedServerId;
    }

    /**
     * Form validation for {@code forcedServerId}: warns when the value does not match
     * any configured remote connection (delegated mode would fail at lock() time).
     */
    @POST
    public FormValidation doCheckForcedServerId(@QueryParameter String value) {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        String trimmed = Util.fixEmptyAndTrim(value);
        if (trimmed == null) {
            return FormValidation.ok();
        }
        RemoteConnection target = getRemotesAsMap().get(trimmed);
        if (target == null) {
            return FormValidation.warning(Messages.warning_forcedServerIdNotConfigured(trimmed));
        }
        if (!target.isEnabled()) {
            // Delegated mode routes every lock() here, so a disabled target fails all of them.
            return FormValidation.warning(Messages.warning_forcedServerIdDisabled(trimmed));
        }
        return FormValidation.ok();
    }

    /**
     * Returns the effective client identifier to send to remote servers.
     * Uses the configured clientId if non-empty; otherwise falls back
     * to Jenkins.getRootUrl() (which may be null if not configured).
     */
    @edu.umd.cs.findbugs.annotations.CheckForNull
    public String getEffectiveClientId() {
        if (clientId != null && !clientId.isEmpty()) {
            return clientId;
        }
        return Jenkins.get().getRootUrl();
    }

    // ---------------------------------------------------------------------------
    /** Get all resources Includes declared, ephemeral and node resources */
    public List<LockableResource> getResources() {
        return this.resources;
    }

    // ---------------------------------------------------------------------------
    /** Returns a defensive copy of configured remote connections. */
    public List<RemoteConnection> getRemotes() {
        return remotes != null ? new ArrayList<>(remotes) : new ArrayList<>();
    }

    // ---------------------------------------------------------------------------
    /**
     * Returns remote connections as a map keyed by serverId.
     *
     * <p>Duplicate serverIds are resolved as last-entry-wins to match form submission order.
     */
    public Map<String, RemoteConnection> getRemotesAsMap() {
        LinkedHashMap<String, RemoteConnection> remotesByServerId = new LinkedHashMap<>();
        for (RemoteConnection remote : getRemotes()) {
            if (remote == null) {
                continue;
            }
            String serverId = remote.getServerId();
            if (serverId == null || serverId.isEmpty()) {
                continue;
            }
            remotesByServerId.put(serverId, remote);
        }
        return Collections.unmodifiableMap(remotesByServerId);
    }

    // ---------------------------------------------------------------------------
    /** Set all remote connections. */
    @DataBoundSetter
    public void setRemotes(List<RemoteConnection> remotes) {
        ArrayList<RemoteConnection> validatedRemotes = new ArrayList<>();
        if (remotes != null) {
            HashSet<String> seenServerIds = new HashSet<>();
            for (RemoteConnection remote : remotes) {
                if (remote == null) {
                    throw new IllegalArgumentException("remote connection entry must not be null");
                }
                remote.validate();

                String serverId = remote.getServerId();
                if (!seenServerIds.add(serverId)) {
                    LOGGER.warning("Duplicate remote serverId detected: " + serverId + ". Last entry wins.");
                }
                validatedRemotes.add(remote);
            }
        }
        this.remotes = validatedRemotes;
        save();
        // The catalog snapshots belong to the previous configuration; a changed URL, credential or
        // enabled flag makes them meaningless.
        RemoteCatalogCache.get().invalidateAll();
    }

    // ---------------------------------------------------------------------------
    /**
     * Get all resources - read only The same as getResources() but unmodifiable list. The
     * getResources() is unsafe to use because of possible concurrent modification exception.
     */
    @Restricted(NoExternalUse.class)
    public List<LockableResource> getReadOnlyResources() {
        synchronized (syncResources) {
            return new ArrayList<>(Collections.unmodifiableCollection(this.resources));
        }
    }

    // ---------------------------------------------------------------------------
    /** Get declared resources, means only defined in config file (xml or JCaC yaml). */
    @Restricted(NoExternalUse.class)
    public List<LockableResource> getDeclaredResources() {
        synchronized (syncResources) {
            ArrayList<LockableResource> declaredResources = new ArrayList<>();
            for (LockableResource r : this.resources) {
                if (!r.isEphemeral() && !r.isNodeResource()) {
                    declaredResources.add(r);
                }
            }
            return declaredResources;
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * Global group metadata, including the default and groups referenced by resources.
     * Used by {@code config.jelly}.
     * @since TODO
     */
    public List<ResourceGroup> getResourceGroups() {
        synchronized (syncResources) {
            Map<String, ResourceGroup> groups = new java.util.TreeMap<>();
            if (resourceGroups != null) {
                for (ResourceGroup group : resourceGroups) {
                    groups.put(group.getName(), group);
                }
            }
            groups.putIfAbsent(ResourceGroup.DEFAULT_NAME, new ResourceGroup(ResourceGroup.DEFAULT_NAME));
            if (resources != null) {
                for (LockableResource resource : resources) {
                    groups.computeIfAbsent(resource.getGroup(), ResourceGroup::new);
                }
            }
            List<ResourceGroup> ordered = new ArrayList<>();
            ordered.add(groups.remove(ResourceGroup.DEFAULT_NAME));
            ordered.addAll(groups.values());
            return ordered;
        }
    }

    /** @since TODO */
    @DataBoundSetter
    public void setResourceGroups(List<ResourceGroup> resourceGroups) {
        Set<String> names = new HashSet<>();
        for (ResourceGroup group : resourceGroups) {
            if (!names.add(group.getName())) {
                throw new IllegalArgumentException(Messages.error_duplicateResourceGroup(group.getName()));
            }
        }
        synchronized (syncResources) {
            this.resourceGroups = new ArrayList<>(resourceGroups);
            save();
        }
    }

    /** Set all declared resources (do not include ephemeral and node resources). */
    @DataBoundSetter
    public void setDeclaredResources(List<LockableResource> declaredResources) {
        synchronized (syncResources) {
            Map<String, LockableResource> lockedResources = new HashMap<>();
            for (LockableResource r : this.resources) {
                if (!r.isLocked()) continue;
                lockedResources.put(r.getName(), r);
            }

            // Removed from configuration locks became ephemeral.
            ArrayList<LockableResource> mergedResources = new ArrayList<>();
            Set<String> addedLocks = new HashSet<>();
            for (LockableResource r : declaredResources) {
                if (!addedLocks.add(r.getName())) {
                    continue;
                }
                LockableResource locked = lockedResources.remove(r.getName());
                if (locked != null) {
                    // Merge already locked lock.
                    locked.setDescription(r.getDescription());
                    locked.setLabelsFromString(r.getLabelsAsString());
                    locked.setGroup(r.getGroup());
                    locked.setEphemeral(false);
                    locked.setExecutors(r.getExecutors());
                    locked.setNote(r.getNote());
                    if (r.isDisabledCauseConfigured()) {
                        // otherwise keep the runtime cause, see below
                        locked.setDisabledCause(r.getDisabledCause());
                    }
                    mergedResources.add(locked);
                    continue;
                }
                mergedResources.add(r);
            }

            for (LockableResource r : lockedResources.values()) {
                // Removed locks became ephemeral.
                r.setDescription("");
                r.setLabelsFromString("");
                r.setNote("");
                r.setEphemeral(true);
                // an ephemeral resource has the default of one executor, like a new one
                r.setExecutors(1);
                mergedResources.add(r);
            }

            // Copy reservations and unconfigurable properties from old instances. Clear unconfigurable
            // properties for new resources: they should be empty anyway for new resources from UI
            // configuration. For CasC configuration, we ignore those fields, so set them to empty.
            for (LockableResource newResource : mergedResources) {
                final LockableResource oldDeclaredResource = fromName(newResource.getName());
                if (oldDeclaredResource != null) {
                    newResource.copyUnconfigurableProperties(oldDeclaredResource);
                    // A resource disabled at runtime (updateLock, UI) stays disabled when the new
                    // configuration does not mention disabledCause (e.g. a CasC YAML without it).
                    // An explicit value, also an empty one (enable), wins.
                    if (newResource != oldDeclaredResource && !newResource.isDisabledCauseConfigured()) {
                        newResource.setDisabledCause(oldDeclaredResource.getDisabledCause());
                    }
                } else {
                    newResource.resetUnconfigurableProperties();
                }
            }

            Set<String> removedNames = new HashSet<>(getResourcesNames(this.resources));
            removedNames.removeAll(getResourcesNames(mergedResources));
            statisticsRecorder.forget(removedNames);
            this.resources = mergedResources;
            save();

            // A resource may have been enabled again (or got new labels), let waiting builds re-check
            cachedCandidates.invalidateAll();
            while (proceedNextContext()) {
                // process as many contexts as possible
            }
        }
        scheduleQueueMaintenance();
    }

    // ---------------------------------------------------------------------------
    /** Get all resources used by project. */
    @Restricted(NoExternalUse.class)
    public List<LockableResource> getResourcesFromProject(String fullName) {
        synchronized (syncResources) {
            List<LockableResource> matching = new ArrayList<>();
            for (LockableResource r : this.resources) {
                String rName = r.getQueueItemProject();
                if (rName != null && rName.equals(fullName)) {
                    matching.add(r);
                }
            }
            return matching;
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * Check if the label is valid. Valid in this context means, if is configured on someone resource.
     */
    @Restricted(NoExternalUse.class)
    public Boolean isValidLabel(@Nullable String label) {
        if (label == null || label.isEmpty()) {
            return false;
        }

        synchronized (syncResources) {
            for (LockableResource r : this.getResources()) {
                if (r != null && r.isValidLabel(label)) {
                    return true;
                }
            }
        }

        return false;
    }

    // ---------------------------------------------------------------------------
    /** Returns all configured labels. */
    @NonNull
    @Restricted(NoExternalUse.class)
    public Set<String> getAllLabels() {
        Set<String> labels = new HashSet<>();
        for (LockableResource r : this.getReadOnlyResources()) {
            if (r == null) {
                continue;
            }
            List<String> toAdd = r.getLabelsAsList();
            if (toAdd.isEmpty()) {
                continue;
            }
            labels.addAll(toAdd);
        }
        return labels;
    }

    // ---------------------------------------------------------------------------
    /** Get amount of free resources contained given *label*
     *   This method is deprecated (no where used) and is not tested.
     */
    @Restricted(NoExternalUse.class)
    @Deprecated
    @ExcludeFromJacocoGeneratedReport
    public int getFreeResourceAmount(String label) {
        int free = 0;
        label = Util.fixEmpty(label);

        if (label == null) {
            return free;
        }

        for (LockableResource r : this.getResourcesWithLabel(label)) {
            if (r == null) {
                continue;
            }
            if (r.isFree()) {
                free++;
            }
        }
        return free;
    }

    // ---------------------------------------------------------------------------
    /**
     * @deprecated Use getResourcesWithLabel(String label)
     * Note: The param *params* is not used (has no effect)
     */
    @Deprecated
    @Restricted(NoExternalUse.class)
    @ExcludeFromJacocoGeneratedReport
    public List<LockableResource> getResourcesWithLabel(String label, Map<String, Object> params) {
        return getResourcesWithLabel(label);
    }

    // ---------------------------------------------------------------------------
    /**
     * Returns resources matching by given *label*.
     */
    @NonNull
    @Restricted(NoExternalUse.class)
    public List<LockableResource> getResourcesWithLabel(final String label) {
        synchronized (syncResources) {
            return _getResourcesWithLabel(label, this.getResources());
        }
    }

    // ---------------------------------------------------------------------------
    @NonNull
    private static List<LockableResource> _getResourcesWithLabel(String label, final List<LockableResource> resources) {
        List<LockableResource> found = new ArrayList<>();
        label = Util.fixEmpty(label);

        if (label == null) {
            return found;
        }

        for (LockableResource r : resources) {
            if (r != null && r.isValidLabel(label)) found.add(r);
        }
        return found;
    }

    // ---------------------------------------------------------------------------
    /**
     * Returns a list of resources matching by given *script*.
     *
     * @param script Script
     * @param params Additional parameters
     * @return List of the matching resources
     * @throws ExecutionException Script execution failed for one of the resources. It is considered
     *     as a fatal failure since the requirement list may be incomplete
     * @since 2.0
     */
    @NonNull
    @Restricted(NoExternalUse.class)
    public List<LockableResource> getResourcesMatchingScript(
            @NonNull SecureGroovyScript script, @CheckForNull Map<String, Object> params) throws ExecutionException {
        List<LockableResource> found = new ArrayList<>();
        synchronized (syncResources) {
            for (LockableResource r : this.resources) {
                if (r.scriptMatches(script, params)) found.add(r);
            }
        }
        return found;
    }

    // ---------------------------------------------------------------------------
    /** Returns resource matched by name. Returns null in case, the resource does not exist. */
    @CheckForNull
    @Restricted(NoExternalUse.class)
    public LockableResource fromName(@CheckForNull String resourceName) {
        resourceName = Util.fixEmpty(resourceName);

        if (resourceName != null) {

            synchronized (syncResources) {
                for (LockableResource r : this.getResources()) {
                    if (resourceName.equals(r.getName())) return r;
                }
            }
        } else {
            LOGGER.warning("Internal failure, fromName is empty or null:" + getStack());
        }
        return null;
    }

    // ---------------------------------------------------------------------------
    @Restricted(NoExternalUse.class)
    public List<LockableResource> fromNames(@Nullable final List<String> names) {
        if (names == null) {
            return null;
        }
        return fromNames(names, false);
    }

    // ---------------------------------------------------------------------------
    @Restricted(NoExternalUse.class)
    public List<LockableResource> fromNames(final List<String> names, final boolean createResource) {
        return fromNames(names, createResource, false);
    }

    // ---------------------------------------------------------------------------
    /**
     * Like {@link #fromNames(List, boolean)}; a resource that is created is kept after it is released
     * when {@link #shouldKeep(boolean)} says so for {@code keepResource}.
     */
    @Restricted(NoExternalUse.class)
    public List<LockableResource> fromNames(
            final List<String> names, final boolean createResource, final boolean keepResource) {
        List<LockableResource> list = new ArrayList<>();
        for (String name : names) {
            // be sure it exists
            if (createResource) this.createResource(name, keepResource);
            LockableResource r = this.fromName(name);
            if (r != null) // this is probably bug, but nobody know
            list.add(r);
        }
        return list;
    }

    private List<LockableResource> fromNamesWithoutQueueProcessing(
            final List<String> names, final boolean keepResource) {
        List<String> toCreate = new ArrayList<>();
        for (String name : names) {
            if (this.fromName(name) == null) {
                String trimmed = Util.fixEmptyAndTrim(name);
                if (allowEphemeralResources && trimmed != null && !toCreate.contains(trimmed)) {
                    toCreate.add(trimmed);
                }
            }
        }
        if (!toCreate.isEmpty()) {
            createMissingResources(toCreate, keepResource);
        }
        List<LockableResource> list = new ArrayList<>();
        for (String name : names) {
            LockableResource r = this.fromName(name);
            if (r != null) {
                list.add(r);
            }
        }
        return list;
    }

    // ---------------------------------------------------------------------------
    private String getStack() {
        StringBuilder buf = new StringBuilder();
        for (StackTraceElement st : Thread.currentThread().getStackTrace()) {
            buf.append("\n").append(st);
        }
        return buf.toString();
    }

    // ---------------------------------------------------------------------------
    /** Checks if given resource exist. */
    @NonNull
    @Restricted(NoExternalUse.class)
    public Boolean resourceExist(@CheckForNull String resourceName) {
        return this.fromName(resourceName) != null;
    }

    // ---------------------------------------------------------------------------
    /** Effective groups available for resource selection. Used by resource group Jelly.
     * @since TODO
     */
    @Restricted(NoExternalUse.class)
    public Set<String> getGroups() {
        synchronized (syncResources) {
            Set<String> groups = new java.util.TreeSet<>();
            for (ResourceGroup group : getResourceGroups()) {
                groups.add(group.getName());
            }
            return groups;
        }
    }

    /** Validate a selector independently of availability.
     * @since TODO
     */
    @Restricted(NoExternalUse.class)
    public void validateGroup(String resource, String label, String group) {
        String requestedGroup = LockableResource.normalizeGroup(group);
        synchronized (syncResources) {
            validateGroupExists(requestedGroup);
            if (resource != null) {
                LockableResource named = fromName(resource);
                if (named != null && !requestedGroup.equals(named.getGroup())) {
                    throw new IllegalArgumentException(
                            Messages.error_resourceOutsideGroup(resource, named.getGroup(), requestedGroup));
                }
                if (named == null && !ResourceGroup.DEFAULT_NAME.equals(requestedGroup)) {
                    throw new IllegalArgumentException(Messages.error_resourceDoesNotExist(List.of(resource)));
                }
            }
            boolean hasCandidate = resources.stream()
                    .anyMatch(r -> requestedGroup.equals(r.getGroup()) && (label == null || r.isValidLabel(label)));
            if (!hasCandidate
                    && (label != null || resource == null || !ResourceGroup.DEFAULT_NAME.equals(requestedGroup))) {
                throw new IllegalArgumentException(Messages.error_groupHasNoResources(requestedGroup));
            }
        }
    }

    void validateGroupExists(String group) {
        String requestedGroup = LockableResource.normalizeGroup(group);
        synchronized (syncResources) {
            if (getResourceGroups().stream().noneMatch(entry -> requestedGroup.equals(entry.getName()))) {
                throw new IllegalArgumentException(Messages.error_groupDoesNotExist(requestedGroup));
            }
        }
    }

    public boolean queue(List<LockableResource> resources, long queueItemId, String queueProjectName) {
        return queue(resources, queueItemId, queueProjectName, ResourceGroup.DEFAULT_NAME);
    }

    /** @since TODO */
    @Restricted(NoExternalUse.class)
    public boolean queue(List<LockableResource> resources, long queueItemId, String queueProjectName, String group) {
        return queue(resources, queueItemId, queueProjectName, group, LockMode.WRITE);
    }

    /**
     * Queues named resources for a Freestyle build with the given {@link LockMode} access level.
     */
    @Restricted(NoExternalUse.class)
    public boolean queue(
            List<LockableResource> resources,
            long queueItemId,
            String queueProjectName,
            String group,
            @Nullable LockMode access) {
        LockMode mode = LockMode.defaultIfNull(access);
        try {
            for (LockableResource r : resources) {
                validateGroup(r.getName(), null, group);
            }
        } catch (IllegalArgumentException e) {
            synchronized (syncResources) {
                unqueueTask(resources, queueItemId);
            }
            throw e;
        }
        synchronized (syncResources) {
            for (LockableResource r : resources) {
                if (r.isReserved() || r.isQueued(queueItemId) || r.isDisabled()) {
                    return false;
                }
                if (mode == LockMode.READ) {
                    if (r.isReleaseDelayed()
                            || r.getRemoteLockedBy() != null
                            || r.isWriteLocked()
                            || isBlockedByWriteWaiter(r, null)) {
                        return false;
                    }
                } else if (r.isLocked()) {
                    return false;
                }
            }
            for (LockableResource r : resources) {
                r.setQueued(queueItemId, queueProjectName);
            }
        }
        return true;
    }

    /** Releases resource assignments belonging to a Freestyle queue item.
     * @since TODO
     */
    @Restricted(NoExternalUse.class)
    public void unqueueTask(long queueItemId) {
        synchronized (syncResources) {
            unqueueTask(resources, queueItemId);
        }
    }

    private static void unqueueTask(List<LockableResource> resources, long queueItemId) {
        for (LockableResource resource : resources) {
            if (resource.isQueuedByTask(queueItemId)) {
                resource.unqueue();
            }
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * @deprecated Use {@link
     *     #tryQueue(org.jenkins.plugins.lockableresources.queue.LockableResourcesStruct, long,
     *     java.lang.String, int, java.util.Map, java.util.logging.Logger)}
     */
    @Deprecated
    @CheckForNull
    @ExcludeFromJacocoGeneratedReport
    @Restricted(NoExternalUse.class)
    public List<LockableResource> queue(
            LockableResourcesStruct requiredResources,
            long queueItemId,
            String queueItemProject,
            int number, // 0 means all
            Map<String, Object> params,
            Logger log) {
        try {
            return tryQueue(requiredResources, queueItemId, queueItemProject, number, params, log);
        } catch (ExecutionException ex) {
            if (LOGGER.isLoggable(Level.WARNING)) {
                String itemName = queueItemProject + " (id=" + queueItemId + ")";
                LOGGER.log(
                        Level.WARNING, "Failed to queue item " + itemName, ex.getCause() != null ? ex.getCause() : ex);
            }
            return null;
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * If the lockable resource availability was evaluated before and cached to avoid frequent
     * re-evaluations under queued pressure when there are no resources to give, we should state that
     * a resource is again instantly available for re-evaluation when we know it was busy and right
     * now is being freed. Note that a resource may be (both or separately) locked by a build and/or
     * reserved by a user (or stolen from build to user) so we only un-cache it here if it becomes
     * completely available. Called as a helper from methods that unlock/unreserve/reset (or
     * indirectly - recycle) stuff.
     *
     * <p>NOTE for people using LR or LRM methods directly to add some abilities in their pipelines
     * that are not provided by plugin: the `cachedCandidates` is an LRM concept, so if you tell a
     * resource (LR instance) directly to unlock/unreserve, it has no idea to clean itself from this
     * cache, and may be considered busy in queuing for some time afterward.
     */
    public boolean uncacheIfFreeing(LockableResource candidate, boolean unlocking, boolean unreserving) {
        if (candidate == null) return false;
        if (candidate.isLocked() && !unlocking) return false;

        // "stolen" state helps track that a resource is currently not
        // reserved for the same entity as it was originally given to;
        // this flag is cleared during un-reservation.
        if ((candidate.isReserved() || candidate.isStolen()) && !unreserving) return false;

        if (cachedCandidates.size() == 0) return true;

        // Take a snapshot of keys to avoid ConcurrentModificationException.
        // Only invalidate entries that actually contain the freed resource,
        // preserving cache for other queue items (important at scale with 1000+ items).
        Set<Long> keys = new HashSet<>(cachedCandidates.asMap().keySet());
        for (Long queueItemId : keys) {
            List<LockableResource> candidates = cachedCandidates.getIfPresent(queueItemId);
            if (candidates != null && (candidates.isEmpty() || candidates.contains(candidate))) {
                cachedCandidates.invalidate(queueItemId);
            }
        }

        return true;
    }

    // ---------------------------------------------------------------------------
    /**
     * Try to acquire the resources required by the task.
     *
     * @param number Number of resources to acquire. {@code 0} means all
     * @return List of the locked resources if the task has been accepted. {@code null} if the item is
     *     still waiting for the resources
     * @throws ExecutionException Cannot queue the resource due to the execution failure. Carries info
     *     in the cause
     * @since 2.0
     */
    @CheckForNull
    @Restricted(NoExternalUse.class)
    public List<LockableResource> tryQueue(
            LockableResourcesStruct requiredResources,
            long queueItemId,
            String queueItemProject,
            int number,
            Map<String, Object> params,
            Logger log)
            throws ExecutionException {

        final SecureGroovyScript systemGroovyScript;
        try {
            systemGroovyScript = requiredResources.getResourceMatchScript();
        } catch (Descriptor.FormException x) {
            pickedForQueueItem.invalidate(queueItemId);
            throw new ExecutionException(x);
        }
        boolean candidatesByScript = (systemGroovyScript != null);

        // Resolve candidates outside syncResources when possible — label matching
        // and Groovy script evaluation are heavyweight and should not extend the
        // critical section.
        // NOTE: We store unmodifiable lists in the cache for thread-safety. Multiple
        // threads may read from the cache concurrently, so cached lists must not be
        // modified. Create a mutable copy below when modifications are needed.
        List<LockableResource> candidates = null;
        if (candidatesByScript
                || requiredResources.isGroupOnly()
                || (requiredResources.label != null && !requiredResources.label.isEmpty())) {
            candidates = cachedCandidates.getIfPresent(queueItemId);
            if (candidates == null) {
                candidates = (systemGroovyScript == null)
                        ? (requiredResources.isGroupOnly()
                                ? getReadOnlyResources()
                                : getResourcesWithLabel(requiredResources.label))
                        : getResourcesMatchingScript(systemGroovyScript, params);
                // Store as unmodifiable to prevent accidental modification of cached data
                cachedCandidates.put(queueItemId, Collections.unmodifiableList(candidates));
            }
        }

        List<LockableResource> selected = new ArrayList<>();
        synchronized (syncResources) {
            try {
                if (requiredResources.isGroupOnly()
                        || !requiredResources.label.isEmpty()
                        || !ResourceGroup.DEFAULT_NAME.equals(requiredResources.getGroup())) {
                    validateGroup(
                            null,
                            requiredResources.label.isEmpty() ? null : requiredResources.label,
                            requiredResources.getGroup());
                }
                for (LockableResource named : requiredResources.required) {
                    validateGroup(named.getName(), null, requiredResources.getGroup());
                }
            } catch (IllegalArgumentException e) {
                pickedForQueueItem.invalidate(queueItemId);
                unqueueTask(queueItemId);
                throw new ExecutionException(e);
            }
            if (!checkCurrentResourcesStatus(selected, queueItemProject, queueItemId, log)) {
                pickedForQueueItem.invalidate(queueItemId);
                // The project has another buildable item waiting -> bail out
                log.log(
                        Level.FINEST,
                        "{0} has another build waiting resources." + " Waiting for it to proceed first.",
                        new Object[] {queueItemProject});
                return null;
            }

            if (candidates != null) {
                // Mutable copy required - cached list is unmodifiable for thread-safety
                candidates = new ArrayList<>(candidates);
                candidates.retainAll(this.resources);
            } else {
                candidates = new ArrayList<>(requiredResources.required);
            }
            candidates.removeIf(r -> !requiredResources.getGroup().equals(r.getGroup()));
            List<LockableResource> eligible = candidates;
            selected.removeIf(r -> {
                if (!eligible.contains(r)) {
                    r.unqueue();
                    return true;
                }
                return false;
            });

            LockMode access = requiredResources.getAccess();
            for (LockableResource rs : candidates) {
                if (number != 0 && (selected.size() >= number)) break;
                if (isResourceAvailableForAccess(rs, access, true, null)) selected.add(rs);
            }

            // if did not get wanted amount or did not get all
            final int required_amount = getRequiredAmount(number, candidatesByScript, candidates);

            if (selected.size() != required_amount) {
                log.log(
                        Level.FINEST,
                        "{0} found {1} resource(s) to queue. Waiting for correct amount: {2}.",
                        new Object[] {queueItemProject, selected.size(), required_amount});
                pickedForQueueItem.invalidate(queueItemId);
                // just to be sure, clean up
                for (LockableResource x : this.resources) {
                    if (x.getQueueItemProject() != null
                            && x.getQueueItemProject().equals(queueItemProject)) x.unqueue();
                }
                return null;
            }

            for (LockableResource rsc : selected) {
                rsc.setQueued(queueItemId, queueItemProject);
            }
            pickedForQueueItem.put(queueItemId, getResourcesNames(selected));
        }
        return selected;
    }

    // ---------------------------------------------------------------------------
    /**
     * Returns the names of the resources {@link #tryQueue} picked for a Freestyle or matrix configuration
     * queue item when it last
     * passed the lock check, and forgets them. Returns {@code null} when nothing is recorded for the item, for
     * example when it picked named resources without a quantity, which the build takes from its job
     * configuration.
     */
    @CheckForNull
    @Restricted(NoExternalUse.class)
    public List<String> takePickedResourceNames(long queueItemId) {
        return pickedForQueueItem.asMap().remove(queueItemId);
    }

    // ---------------------------------------------------------------------------
    /**
     * Returns the amount of resources required by the task.
     * If the groovy script does not return any candidates, it means nothing is needed, even if a
     * higher amount is specified. A valid use case is a Matrix job, when not all configurations need resources.
     */
    private static int getRequiredAmount(int number, boolean candidatesByScript, List<LockableResource> candidates) {
        final int required_amount;
        if (candidatesByScript && candidates.isEmpty()) {
            required_amount = 0;
        } else {
            required_amount = number == 0 ? candidates.size() : number;
        }
        return required_amount;
    }

    // ---------------------------------------------------------------------------
    // Adds already selected (in previous queue round) resources to 'selected'
    // Return false if another item queued for this project -> bail out
    private boolean checkCurrentResourcesStatus(
            List<LockableResource> selected, String project, long taskId, Logger log) {
        for (LockableResource r : this.resources) {
            // This project might already have something in queue
            String rProject = r.getQueueItemProject();
            if (rProject != null && rProject.equals(project)) {
                if (r.isQueuedByTask(taskId)) {
                    // this item has queued the resource earlier
                    selected.add(r);
                } else {
                    // The project has another buildable item waiting -> bail out
                    log.log(
                            Level.FINEST,
                            "{0} has another build that already queued resource {1}. Continue queueing.",
                            new Object[] {project, r});
                    return false;
                }
            }
        }
        return true;
    }

    // ---------------------------------------------------------------------------
    @Deprecated
    public boolean lock(List<LockableResource> resources, Run<?, ?> build, @Nullable StepContext context) {
        return this.lock(resources, build);
    }

    // ---------------------------------------------------------------------------
    @Deprecated
    public boolean lock(
            List<LockableResource> resources,
            Run<?, ?> build,
            @Nullable StepContext context,
            @Nullable String logmessage,
            final String variable,
            boolean inversePrecedence) {
        return this.lock(resources, build);
    }

    // ---------------------------------------------------------------------------
    /** Try to lock the resource and return true if locked. */
    public boolean lock(List<LockableResource> resourcesToLock, Run<?, ?> build) {
        return lock(resourcesToLock, build, (String) null);
    }

    // ---------------------------------------------------------------------------
    /**
     * Try to lock the resource and return true if locked.
     *
     * @param resourcesToLock The resources to lock.
     * @param build The build that is locking the resources.
     * @param reason The reason why the resources are being locked (displayed in UI).
     * @return true if locked successfully.
     */
    public boolean lock(List<LockableResource> resourcesToLock, Run<?, ?> build, @Nullable String reason) {
        return lock(resourcesToLock, build, reason, null, null);
    }

    // ---------------------------------------------------------------------------
    /**
     * Try to lock the resources in the specified {@link LockMode} access level (used by Freestyle builds).
     */
    @Restricted(NoExternalUse.class)
    public boolean lock(
            List<LockableResource> resourcesToLock,
            Run<?, ?> build,
            @Nullable String reason,
            @Nullable LockMode access) {
        LockMode mode = LockMode.defaultIfNull(access);
        LinkedHashMap<LockableResource, LockMode> resourcesWithAccess = new LinkedHashMap<>();
        for (LockableResource r : resourcesToLock) {
            resourcesWithAccess.put(r, mode);
        }
        return lock(resourcesWithAccess, build, reason, null, null);
    }

    // ---------------------------------------------------------------------------
    /**
     * Try to lock the resources for one lock block and return true if locked. With a holder entry the
     * block becomes the first holder of each resource (see {@link LockableResource#startShare}), under
     * {@code shareId} or, when it is {@code null}, as a plain hold that only the same build may join.
     * Without an entry this is the plain lock used by freestyle builds.
     */
    @Restricted(NoExternalUse.class)
    public boolean lock(
            List<LockableResource> resourcesToLock,
            Run<?, ?> build,
            @Nullable String reason,
            @CheckForNull String shareId,
            @CheckForNull String shareHolderEntry) {
        LinkedHashMap<LockableResource, LockMode> resourcesWithAccess = new LinkedHashMap<>();
        for (LockableResource r : resourcesToLock) {
            resourcesWithAccess.put(r, LockMode.WRITE);
        }
        return lock(resourcesWithAccess, build, reason, shareId, shareHolderEntry);
    }

    // ---------------------------------------------------------------------------
    /**
     * Atomically acquires each resource in {@code resourcesWithAccess} in its requested
     * {@link LockMode} ({@link LockMode#WRITE} or {@link LockMode#READ}). If any resource cannot be
     * acquired in its requested access mode, no resource is modified and {@code false} is returned.
     */
    @Restricted(NoExternalUse.class)
    public boolean lock(
            @NonNull Map<LockableResource, LockMode> resourcesWithAccess,
            Run<?, ?> build,
            @Nullable String reason,
            @CheckForNull String shareId,
            @CheckForNull String shareHolderEntry) {

        List<LockableResource> resourcesToLock = new ArrayList<>(resourcesWithAccess.keySet());
        LOGGER.fine("lock it: " + resourcesToLock + " for build " + build + " with reason: " + reason);

        if (build == null) {
            LOGGER.warning("lock() will fails, because the build does not exits. " + resourcesToLock);
            return false; // not locked
        }

        // Validate all resources atomically before mutating any state.
        for (Map.Entry<LockableResource, LockMode> entry : resourcesWithAccess.entrySet()) {
            LockableResource r = entry.getKey();
            LockMode mode = LockMode.defaultIfNull(entry.getValue());
            if (r.isReserved() || r.isDisabled()) {
                LOGGER.warning("lock() for build " + build + " will fails, because " + getCauses(List.of(r)));
                return false;
            }
            if (mode == LockMode.READ) {
                if (r.isReleaseDelayed() || r.getRemoteLockedBy() != null || r.isWriteLocked()) {
                    LOGGER.warning("lock() for build " + build + " will fails, because " + getCauses(List.of(r)));
                    return false;
                }
            } else if (r.isLocked()) {
                LOGGER.warning("lock() for build " + build + " will fails, because " + getCauses(List.of(r)));
                return false;
            }
        }

        for (Map.Entry<LockableResource, LockMode> entry : resourcesWithAccess.entrySet()) {
            LockableResource r = entry.getKey();
            LockMode mode = LockMode.defaultIfNull(entry.getValue());
            r.unqueue();
            if (mode == LockMode.READ) {
                String holderEntry = shareHolderEntry != null ? shareHolderEntry : build.getExternalizableId();
                r.acquireRead(build, holderEntry);
                if (reason != null
                        && !reason.isEmpty()
                        && (r.getLockReason() == null || r.getLockReason().isEmpty())) {
                    r.setLockReason(reason);
                }
                audit("LOCAL", "ACQUIRED_READ", r.getName(), build.getExternalizableId());
            } else {
                if (shareHolderEntry != null) {
                    r.startShare(build, shareId, shareHolderEntry);
                } else {
                    r.setBuild(build);
                }
                if (reason != null && !reason.isEmpty()) {
                    r.setLockReason(reason);
                }
                audit("LOCAL", "ACQUIRED", r.getName(), build.getExternalizableId());
            }
        }

        LockedResourcesBuildAction.findAndInitAction(build).addUsedResources(getResourcesNames(resourcesToLock));

        save();

        return true;
    }

    // ---------------------------------------------------------------------------
    private void freeResources(List<LockableResource> unlockResources, Run<?, ?> build) {

        LOGGER.fine("free it: " + unlockResources);

        // make sure there is a list of resource names to unlock
        if (unlockResources == null || unlockResources.isEmpty() || build == null) {
            return;
        }

        List<LockableResource> toBeRemoved = new ArrayList<>();

        for (LockableResource resource : unlockResources) {
            // No more contexts, unlock resource

            // the resource has been currently unlocked (like by LRM page - button unlock, or by API)
            if (!build.equals(resource.getBuild())) continue;

            // the lock block is over and the resource waits for its release delay; only
            // releaseDueResources() or an explicit unlock may free it
            if (resource.isReleaseDelayed()) continue;

            if (releaseResource(resource, build.getExternalizableId())) {
                toBeRemoved.add(resource);
            }
        }

        LockedResourcesBuildAction.findAndInitAction(build).removeUsedResources(getResourcesNames(unlockResources));

        // remove all ephemeral resources
        removeResources(toBeRemoved);
    }

    // ---------------------------------------------------------------------------
    /**
     * Frees one locally locked resource. Must be called under {@link #syncResources}.
     *
     * @return true when the resource is ephemeral (and not disabled) and shall be removed by the caller.
     */
    private boolean releaseResource(LockableResource resource, String holder) {
        resource.unqueue();
        resource.setBuild(null);
        resource.setLockReason(null);
        audit("LOCAL", "RELEASED", resource.getName(), holder);
        uncacheIfFreeing(resource, true, false);

        // keep a disabled ephemeral resource, otherwise it is re-created enabled for the next build
        if (resource.isEphemeral() && !resource.isDisabled()) {
            LOGGER.fine("Remove ephemeral resource: " + resource);
            statisticsRecorder.forget(List.of(resource.getName()));
            return true;
        }
        return false;
    }

    // ---------------------------------------------------------------------------
    /**
     * Keeps the resources locked by {@code build} after the lock block is over, and releases them
     * once {@code delaySeconds} have passed (lock step onReleaseDelay / onCancelDelay). The pipeline
     * continues right away; the release time is persisted on the resource, so it survives a restart.
     *
     * @return the release time stored on the resources (epoch millis), or 0 if nothing was delayed
     */
    @Restricted(NoExternalUse.class)
    public long delayRelease(@Nullable List<String> resourceNames, @Nullable Run<?, ?> build, long delaySeconds) {
        if (resourceNames == null || resourceNames.isEmpty() || build == null) {
            return 0;
        }
        synchronized (syncResources) {
            long releaseAt = startReleaseDelay(this.fromNames(resourceNames), build, delaySeconds);
            save();
            return releaseAt;
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * Starts the release delay of the given resources, which {@code build} is the last to hold. Must
     * be called under {@link #syncResources}; the caller saves.
     *
     * @return the release time stored on the resources (epoch millis), or 0 if nothing was delayed
     */
    private long startReleaseDelay(
            @NonNull List<LockableResource> resourcesToDelay, @NonNull Run<?, ?> build, long delaySeconds) {
        final long releaseAt = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(delaySeconds);
        boolean delayed = false;
        for (LockableResource resource : resourcesToDelay) {
            // the resource has been unlocked meanwhile (UI, API) - nothing to delay
            if (!build.equals(resource.getBuild())) continue;
            resource.setReleaseAt(releaseAt);
            audit("LOCAL", "RELEASE_DELAYED", resource.getName(), build.getExternalizableId());
            delayed = true;
        }
        // the build no longer uses them, so onCompleted / onDeleted (unlockBuild) do not free them early
        LockedResourcesBuildAction.findAndInitAction(build).removeUsedResources(getResourcesNames(resourcesToDelay));
        if (delayed) {
            releaseDelayPending = true;
            scheduleReleaseAt(releaseAt);
        }
        return delayed ? releaseAt : 0;
    }

    // ---------------------------------------------------------------------------
    /**
     * When the release delay of {@code name} started by {@code build} is over (epoch millis), or 0
     * when the resource is not waiting for a release delay of that build.
     */
    @Restricted(NoExternalUse.class)
    public long getPendingReleaseAt(@NonNull String name, @Nullable Run<?, ?> build) {
        synchronized (syncResources) {
            LockableResource resource = fromName(name);
            if (resource == null || build == null || !resource.isReleaseDelayed()) {
                return 0;
            }
            return build.getExternalizableId().equals(resource.getBuildExternalizableId())
                    ? resource.getReleaseAt()
                    : 0;
        }
    }

    /**
     * Cheap, lock-free check whether {@link #releaseDueResources()} may have anything to do. May be
     * true when nothing is pending anymore (e.g. after an explicit unlock); the next {@link
     * #releaseDueResources()} call then resets it.
     */
    @Restricted(NoExternalUse.class)
    public boolean isReleaseDelayPending() {
        return releaseDelayPending;
    }

    // ---------------------------------------------------------------------------
    /**
     * Releases every resource whose release delay is over, then processes the queue, and schedules
     * the next pending delayed release. Called by the scheduled task, at startup ({@link
     * FreeDeadJobs#resumeDelayedReleases}) and by {@link org.jenkins.plugins.lockableresources.queue.LockWaitTimeoutPeriodicWork}
     * as a safety net.
     */
    @Restricted(NoExternalUse.class)
    public void releaseDueResources() {
        boolean released = false;
        synchronized (syncResources) {
            final long now = System.currentTimeMillis();
            long next = 0;
            List<LockableResource> toBeRemoved = new ArrayList<>();
            for (LockableResource resource : this.resources) {
                final long releaseAt = resource.getReleaseAt();
                if (releaseAt <= 0) continue;
                if (releaseAt > now) {
                    next = next == 0 ? releaseAt : Math.min(next, releaseAt);
                    continue;
                }
                LOGGER.fine("Release delay is over for resource: " + resource);
                if (releaseResource(resource, resource.getBuildExternalizableId())) {
                    toBeRemoved.add(resource);
                }
                released = true;
            }

            if (released) {
                this.resources.removeAll(toBeRemoved);
                while (proceedNextContext()) {
                    // process as many contexts as possible
                }
                save();
            }
            releaseDelayPending = next != 0;
            scheduleReleaseAt(next);
        }
        if (released) {
            scheduleQueueMaintenance();
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * Makes sure the single delayed-release task runs no later than {@code releaseAt}. A value
     * {@code <= 0} cancels the task. Must be called while holding {@link #syncResources}.
     */
    private void scheduleReleaseAt(long releaseAt) {
        if (releaseAt > 0 && nextReleaseTask != null && nextReleaseAt <= releaseAt) {
            // an earlier run is already planned; it reschedules itself for the later ones
            return;
        }
        if (nextReleaseTask != null) {
            nextReleaseTask.cancel(false);
            nextReleaseTask = null;
            nextReleaseAt = 0;
        }
        if (releaseAt <= 0) {
            return;
        }
        nextReleaseAt = releaseAt;
        long delayMs = Math.max(0, releaseAt - System.currentTimeMillis());
        LOGGER.fine("Scheduling delayed release in " + delayMs + "ms");
        nextReleaseTask = Timer.get()
                .schedule(
                        () -> {
                            LOGGER.fine("Scheduled delayed release fired");
                            synchronized (syncResources) {
                                nextReleaseTask = null;
                                nextReleaseAt = 0;
                            }
                            releaseDueResources();
                        },
                        delayMs,
                        TimeUnit.MILLISECONDS);
    }

    public void unlockBuild(@Nullable Run<?, ?> build) {
        if (freeResourcesOfBuild(build)) {
            scheduleQueueMaintenance();
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * Cleans up after a build that is completed or deleted: removes the queued contexts of the build
     * and then unlocks the resources the build still holds, both under one {@link #syncResources}
     * block.
     *
     * <p>The queued contexts are removed first, so the resources freed here are not handed to a
     * request of this build that is still waiting. They are removed even when the build holds no
     * resources.
     *
     * <p>The Jenkins queue is notified after the lock is released, as
     * {@link #scheduleQueueMaintenance()} asks for.
     *
     * @param build the completed or deleted build; nothing happens when it is {@code null}
     */
    public void unqueueAndUnlockBuild(@Nullable Run<?, ?> build) {
        if (build == null) {
            return;
        }
        boolean freed;
        synchronized (syncResources) {
            unqueueBuild(build);
            freed = freeResourcesOfBuild(build);
        }
        if (freed) {
            scheduleQueueMaintenance();
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * Does the work of {@link #unlockBuild(Run)}, but the caller notifies the Jenkins queue outside the lock.
     *
     * @return true when resources were freed, so the caller has to call {@link #scheduleQueueMaintenance()}
     */
    private boolean freeResourcesOfBuild(@Nullable Run<?, ?> build) {

        if (build == null) {
            return false;
        }

        LockedResourcesBuildAction action = LockedResourcesBuildAction.findAndInitAction(build);
        List<String> resourcesInUse = action.getReadOnlyResourcesInUse();

        if (resourcesInUse.isEmpty()) {
            return false;
        }
        String buildId = build.getExternalizableId();
        List<LockableResource> toFree = new ArrayList<>();
        synchronized (syncResources) {
            // The build is gone: drop all of its holder entries, and free only what nobody else holds.
            boolean changed = false;
            boolean executorsFreed = false;
            for (LockableResource r : this.fromNames(resourcesInUse)) {
                if (r.isShareHolderBuild(buildId)) {
                    r.removeShareHoldersOfBuild(buildId);
                    changed = true;
                    if (r.hasShareHolders()) {
                        LOGGER.fine("Build " + buildId + " left " + r.getName() + ", still held by "
                                + r.getShareHolderBuilds());
                        action.removeUsedResources(Collections.singletonList(r.getName()));
                        executorsFreed |= r.getExecutors() > 1;
                        continue;
                    }
                }
                // last holder, or a hold without entries (freestyle, older versions)
                toFree.add(r);
            }
            if (!toFree.isEmpty()) {
                freeAndProceed(toFree, build);
            } else if (changed) {
                if (executorsFreed) {
                    while (proceedNextContext()) {
                        // process as many contexts as possible
                    }
                }
                save();
            }
        }
        return !toFree.isEmpty();
    }

    // ---------------------------------------------------------------------------
    /** As {@link #unlockResources(List, Run)}, but the caller notifies the Jenkins queue outside the lock. */
    private void freeAndProceed(@NonNull List<LockableResource> toFree, @NonNull Run<?, ?> build) {
        synchronized (syncResources) {
            this.freeResources(toFree, build);
            while (proceedNextContext()) {
                // process as many contexts as possible
            }
            save();
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * End of one lock block: removes the block's holder entry from each resource and frees only the
     * resources that have no holder left. A resource without this entry (unlocked, reset or stolen in
     * the meantime, possibly taken by someone else since) is left alone.
     *
     * <p>With {@code delaySeconds > 0} (lock step onReleaseDelay / onCancelDelay) the resources that
     * have no holder left are not freed but stay locked until the delay is over. A block that leaves
     * while other blocks still hold the resource does not start a delay.
     *
     * @return names of the resources the block left while other holders keep them; the others were
     *     released, are waiting for their release delay, or were no longer held by the block
     */
    @NonNull
    @Restricted(NoExternalUse.class)
    public List<String> unlockShareHolder(
            @Nullable List<String> resourceNames,
            @NonNull Run<?, ?> build,
            @NonNull String shareHolderEntry,
            long delaySeconds) {
        List<String> left = new ArrayList<>();
        if (resourceNames == null || resourceNames.isEmpty()) {
            return left;
        }
        String buildId = build.getExternalizableId();
        List<LockableResource> toFree = new ArrayList<>();
        synchronized (syncResources) {
            boolean changed = false;
            boolean executorsFreed = false;
            for (LockableResource r : this.fromNames(new ArrayList<>(new LinkedHashSet<>(resourceNames)))) {
                if (!r.removeShareHolder(shareHolderEntry)) {
                    LOGGER.fine("Resource " + r.getName() + " has no holder entry " + shareHolderEntry
                            + " any more, nothing to release");
                    continue;
                }
                changed = true;
                if (!r.hasShareHolders()) {
                    toFree.add(r);
                    continue;
                }
                left.add(r.getName());
                if (r.getExecutors() > 1) {
                    executorsFreed = true;
                }
                if (!r.isShareHolderBuild(buildId)) {
                    LockedResourcesBuildAction.findAndInitAction(build)
                            .removeUsedResources(Collections.singletonList(r.getName()));
                }
            }
            if (executorsFreed) {
                // executors were given back while others keep the resource: waiting requests may take them
                while (proceedNextContext()) {
                    // process as many contexts as possible
                }
            }
            if (!toFree.isEmpty() && delaySeconds > 0) {
                // The last holder left: the resources stay locked by this build until the delay is over.
                startReleaseDelay(toFree, build, delaySeconds);
                toFree.clear();
                save();
            } else if (!toFree.isEmpty()) {
                // The primary build always holds an entry, so with none left it is this build.
                freeAndProceed(toFree, build);
            } else if (changed) {
                save();
            }
        }
        if (!toFree.isEmpty()) {
            scheduleQueueMaintenance();
        }
        return left;
    }

    // ---------------------------------------------------------------------------
    /**
     * Names of the resources that the lock block with {@code shareHolderEntry} joined, i.e. that
     * another block already held when it got them. The block was the first holder of the others.
     */
    @NonNull
    @Restricted(NoExternalUse.class)
    public List<String> getJoinedResourceNames(
            @NonNull Collection<String> resourceNames, @NonNull String shareHolderEntry) {
        List<String> joined = new ArrayList<>();
        synchronized (syncResources) {
            for (String name : resourceNames) {
                LockableResource r = fromName(name);
                if (r == null || !r.hasShareHolder(shareHolderEntry)) {
                    continue;
                }
                List<String> holders = r.getShareHolders();
                if (!holders.get(0).equals(shareHolderEntry)) {
                    joined.add(name);
                }
            }
        }
        return joined;
    }

    // ---------------------------------------------------------------------------
    /**
     * Unlocks the resources with the given names.
     *
     * @param build the build that holds the resources; only resources held by it are unlocked. When
     *     {@code null}, each resource is unlocked from the build that holds it (see {@link
     *     #unlockResources(List, Run)}).
     */
    public void unlockNames(@Nullable List<String> resourceNamesToUnLock, @Nullable Run<?, ?> build) {

        // make sure there is a list of resource names to unlock
        if (resourceNamesToUnLock == null || resourceNamesToUnLock.isEmpty()) {
            return;
        }
        synchronized (syncResources) {
            unlockResources(this.fromNames(resourceNamesToUnLock), build);
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * Explicit unlock (UI, API, steal, recycle): unlocks each resource from the build that holds it,
     * ends a pending release delay, and hands the resources to the next waiting builds. The same as
     * {@link #unlockResources(List, Run)} with a {@code null} build.
     */
    public void unlockResources(List<LockableResource> resourcesToUnLock) {
        unlockResources(resourcesToUnLock, null);
    }

    // ---------------------------------------------------------------------------
    /**
     * Unlocks the given resources and hands them to the next waiting builds.
     *
     * @param build the build that holds the resources; resources held by another build are left
     *     alone. When {@code null} (like {@code unlock(resources, null)} before version 1309), each
     *     resource is unlocked from the build that holds it, and a pending release delay ends.
     */
    public void unlockResources(List<LockableResource> resourcesToUnLock, @Nullable Run<?, ?> build) {
        if (resourcesToUnLock == null || resourcesToUnLock.isEmpty()) {
            return;
        }
        synchronized (syncResources) {
            if (build != null) {
                this.freeResources(resourcesToUnLock, build);
            } else {
                endReleaseDelays(resourcesToUnLock);
                Map<Run<?, ?>, List<LockableResource>> byHolder = new LinkedHashMap<>();
                for (LockableResource resource : resourcesToUnLock) {
                    Run<?, ?> holder = resource.getBuild();
                    if (holder != null) {
                        byHolder.computeIfAbsent(holder, k -> new ArrayList<>()).add(resource);
                    }
                }
                byHolder.forEach((holder, held) -> this.freeResources(held, holder));
            }

            while (proceedNextContext()) {
                // process as many contexts as possible
            }

            save();
        }
        scheduleQueueMaintenance();
    }

    // ---------------------------------------------------------------------------
    /** Frees the resources that wait for their release delay. Must be called under {@link #syncResources}. */
    private void endReleaseDelays(List<LockableResource> resourcesToUnLock) {
        List<LockableResource> toBeRemoved = new ArrayList<>();
        for (LockableResource resource : resourcesToUnLock) {
            if (resource.isReleaseDelayed() && releaseResource(resource, resource.getBuildExternalizableId())) {
                toBeRemoved.add(resource);
            }
        }
        this.resources.removeAll(toBeRemoved);
    }

    private boolean proceedNextContext() {
        QueuedContextStruct nextLocal = this.getNextQueuedContext();
        RemoteQueueEntry nextRemote = this.getNextRemoteEntry();

        if (nextLocal == null && nextRemote == null) {
            LOGGER.fine("No context is queued which can be started once these resources are free'd.");
            return false;
        }

        // Process the higher-priority entry first; equal priority favours local (arrived earlier)
        boolean pickRemote =
                nextRemote != null && (nextLocal == null || nextRemote.getPriority() > nextLocal.getPriority());

        if (pickRemote) {
            return proceedRemoteEntry(nextRemote);
        } else {
            return proceedLocalEntry(nextLocal);
        }
    }

    private boolean proceedLocalEntry(@NonNull QueuedContextStruct nextContext) {
        LOGGER.finest("nextContext candidates: " + nextContext.candidates);
        if (!this.queuedContexts.contains(nextContext)) {
            return false;
        }

        Run<?, ?> build = nextContext.getBuild();
        if (build == null) {
            // this shall never happen - skip context (build deleted while running?)
            LOGGER.warning("Skip this context, as the build cannot be retrieved");
            return true;
        }
        String entry;
        try {
            entry = LockStepExecution.shareHolderEntry(build, nextContext.getContext());
        } catch (IOException | InterruptedException | RuntimeException e) {
            LOGGER.log(Level.WARNING, "Cannot record the holder entry of " + nextContext, e);
            entry = null;
        }
        String shareId = nextContext.getShareId();
        if (shareId != null && entry != null) {
            // Missing resources are created by acquireSharedNow(). Creating them here with
            // createResource() would process the queue again and start this entry twice.
            List<LockableResource> acquired = acquireSharedNow(
                    nextContext.candidates,
                    build,
                    shareId,
                    entry,
                    nextContext.getReason(),
                    nextContext.getLogger(),
                    nextContext.isKeepResource());
            if (acquired == null) {
                // defensive; getNextQueuedContextEntry() just checked it
                LOGGER.warning("Can not acquire shared resources: " + nextContext.candidates);
                return false;
            }
            startQueuedContext(nextContext, acquired, entry);
            admitJoinableContexts();
            return true;
        }
        if (entry != null && isExecutorRequest(nextContext.getResources())) {
            List<LockableResource> acquired = acquireExecutorsNow(
                    nextContext.getResources(),
                    build,
                    entry,
                    nextContext.getReason(),
                    nextContext.getLogger(),
                    nextContext);
            if (acquired == null) {
                // defensive; getNextQueuedContextEntry() just checked it
                LOGGER.warning("Can not acquire executors: " + nextContext.candidates);
                return false;
            }
            startQueuedContext(nextContext, acquired, entry);
            admitJoinableContexts();
            return true;
        }
        List<LockableResource> requiredResourceForNextContext =
                this.fromNamesWithoutQueueProcessing(nextContext.candidates, nextContext.isKeepResource());
        LOGGER.finest("nextContext real candidates: " + requiredResourceForNextContext);
        LinkedHashMap<LockableResource, LockMode> requiredWithAccess = new LinkedHashMap<>();
        Map<String, LockMode> accessModes = nextContext.candidateAccess;
        for (LockableResource r : requiredResourceForNextContext) {
            LockMode mode = accessModes != null ? LockMode.defaultIfNull(accessModes.get(r.getName())) : LockMode.WRITE;
            requiredWithAccess.put(r, mode);
        }
        boolean locked = this.lock(requiredWithAccess, build, nextContext.getReason(), null, entry);
        if (!locked) {
            // defensive; shall never happen
            LOGGER.warning("Can not lock resources: " + requiredResourceForNextContext);
            return false;
        }
        startQueuedContext(nextContext, requiredResourceForNextContext, entry);
        if (entry != null) {
            admitJoinableContexts();
        }
        return true;
    }

    // ---------------------------------------------------------------------------
    private void startQueuedContext(
            @NonNull QueuedContextStruct nextContext,
            @NonNull List<LockableResource> requiredResourceForNextContext,
            @CheckForNull String entry) {

        LinkedHashMap<String, List<LockableResourceProperty>> resourcesToLock = new LinkedHashMap<>();
        for (LockableResource r : requiredResourceForNextContext) {
            resourcesToLock.put(r.getName(), r.getProperties());
        }
        Long waitingSince = statisticsRecorder.stopWaiting(nextContext.getId());
        if (waitingSince != null) {
            long waitMillis = System.currentTimeMillis() - waitingSince;
            for (LockableResource r : requiredResourceForNextContext) {
                statisticsRecorder.waited(r.getName(), waitMillis);
            }
        }
        this.unqueueContext(nextContext.getContext());
        LOGGER.fine("Continue with next context: " + nextContext);
        LockStepExecution.proceed(
                resourcesToLock,
                nextContext.getContext(),
                nextContext.getResourceDescription(),
                nextContext.getVariableName(),
                entry,
                nextContext.getShareId(),
                nextContext.getOnReleaseDelay(),
                nextContext.getOnCancelDelay(),
                nextContext.getQueuedAtMillis());
    }

    private boolean proceedRemoteEntry(@NonNull RemoteQueueEntry entry) {
        List<LockableResource> resources = entry.getResolved();
        if (resources == null || resources.isEmpty()) {
            LOGGER.warning("Remote queue entry has no resolved resources: " + entry.getLockId());
            return false;
        }
        boolean locked = lockForRemote(resources, entry.getLockId());
        if (!locked) {
            LOGGER.warning("Cannot lock remote resources: " + entry.getLockId());
            return false;
        }
        getRemoteQueueEntries().remove(entry);
        long remoteWaitMillis = System.currentTimeMillis() - entry.getRecord().getEnqueuedAt();
        for (LockableResource r : resources) {
            statisticsRecorder.waited(r.getName(), remoteWaitMillis);
        }
        // onAcquired marks the record ACQUIRED and builds lockEnvVars (incl. resource properties),
        // using the shared LockStepExecution.buildLockEnvVars - same as local lock().
        entry.onAcquired(resources);
        LOGGER.fine(
                "Remote queued->acquired: lockId=" + entry.getLockId() + " resources=" + getResourcesNames(resources));
        return true;
    }

    // ---------------------------------------------------------------------------
    /** Returns names (IDs) of given *resources*. */
    @Restricted(NoExternalUse.class)
    public static List<String> getResourcesNames(final List<LockableResource> resources) {
        List<String> resourceNames = new ArrayList<>();
        if (resources != null) {
            for (LockableResource resource : resources) {
                resourceNames.add(resource.getName());
            }
        }
        return resourceNames;
    }

    // ---------------------------------------------------------------------------
    /** Returns names (IDs) off all existing resources (inclusive ephemeral) */
    @Restricted(NoExternalUse.class)
    public List<String> getAllResourcesNames() {
        synchronized (syncResources) {
            return getResourcesNames(this.resources);
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * Returns the next queued context with all its requirements satisfied.
     *
     */
    @CheckForNull
    private QueuedContextStruct getNextQueuedContext() {

        if (!areJobsLoaded()) {
            // Configuration as Code applies at startup before jobs are loaded, so the builds of the
            // queued requests can't be resolved yet and would be removed as deleted. Keep them;
            // FreeDeadJobs processes the queue once jobs are loaded.
            LOGGER.fine("Jobs are not loaded yet, the queue is processed later");
            return null;
        }

        LOGGER.fine("current queue size: " + this.queuedContexts.size());
        LOGGER.finest("current queue: " + this.queuedContexts);
        List<QueuedContextStruct> toRemove = new ArrayList<>();
        QueuedContextStruct nextEntry = null;
        long earliestDeadline = Long.MAX_VALUE;

        // the first one added lock is the oldest one, and this wins

        for (int idx = 0; idx < this.queuedContexts.size() && nextEntry == null; idx++) {
            QueuedContextStruct entry = this.queuedContexts.get(idx);
            // check queue list first
            if (!entry.isValid()) {
                LOGGER.fine("well be removed: " + idx + " " + entry);
                toRemove.add(entry);
                continue;
            }

            // check if the entry has timed out waiting for resources
            if (entry.isTimedOut()) {
                LOGGER.info("Queue entry timed out waiting for resources: " + entry);
                toRemove.add(entry);
                PrintStream logger = entry.getLogger();
                String msg = "[" + entry.getResourceDescription()
                        + "] timed out waiting for resource allocation after "
                        + entry.getTimeoutForAllocateResource() + " "
                        + entry.getTimeoutUnit().toLowerCase(java.util.Locale.ENGLISH);
                printLogs(msg, logger, Level.WARNING);
                entry.getContext()
                        .onFailure(new org.jenkins.plugins.lockableresources.queue.LockWaitTimeoutException(msg));
                continue;
            }

            // track the earliest deadline among remaining entries for rescheduling
            long deadline = entry.getTimeoutDeadlineMillis();
            if (deadline > 0 && deadline < earliestDeadline) {
                earliestDeadline = deadline;
            }

            LOGGER.finest("oldest win - index: " + idx + " " + entry);

            nextEntry = getNextQueuedContextEntry(entry);
        }

        if (!toRemove.isEmpty()) {
            this.queuedContexts.removeAll(toRemove);
            for (QueuedContextStruct removed : toRemove) {
                statisticsRecorder.stopWaiting(removed.getId());
            }
            save();
        }

        // reschedule for the next earliest deadline, across both queues.
        //
        // There is one timeout task, and scheduleTimeoutAt() cancels whatever is pending before it
        // schedules again. Computing the deadline from the local queue alone therefore does not just
        // ignore remote entries - it cancels a wake-up a remote entry was relying on and never puts
        // it back, so remote requests only ever time out when something else happens to run a
        // maintenance pass.
        earliestDeadline = Math.min(earliestDeadline, earliestRemoteDeadline());
        scheduleTimeoutAt(earliestDeadline);

        return nextEntry;
    }

    // ---------------------------------------------------------------------------
    /**
     * Earliest allocate-timeout deadline among the queued remote requests, or {@link Long#MAX_VALUE}
     * when none of them is waiting against a deadline.
     * Must be called under {@link #syncResources}.
     */
    private long earliestRemoteDeadline() {
        long earliest = Long.MAX_VALUE;
        for (RemoteQueueEntry entry : getRemoteQueueEntries()) {
            if (!entry.isValid()) {
                continue;
            }
            long deadline = entry.getTimeoutDeadlineMillis();
            if (deadline > 0 && deadline < earliest) {
                earliest = deadline;
            }
        }
        return earliest;
    }

    // ---------------------------------------------------------------------------
    QueuedContextStruct getNextQueuedContextEntry(QueuedContextStruct entry) {
        String shareId = entry.getShareId();
        if (shareId != null) {
            // A resource held under the same share id by an ancestor (or this build) counts as available.
            Run<?, ?> build = entry.getBuild();
            List<String> names = getRequiredNames(entry.getResources());
            if (build == null || planShare(names, build, shareId) == null) {
                return null;
            }
            entry.candidates = names;
            LOGGER.fine("take this (shared): " + entry);
            return entry;
        }
        if (isExecutorRequest(entry.getResources())) {
            if (entry.getBuild() == null || planExecutors(entry.getResources(), entry.getBuild(), entry) == null) {
                return null;
            }
            entry.candidates = getRequiredNames(entry.getResources());
            LOGGER.fine("take this (executors): " + entry);
            return entry;
        }
        LinkedHashMap<LockableResource, LockMode> candidatesWithAccess =
                this.getAvailableResourcesWithAccess(entry.getResources(), null, null, r -> true, entry);
        if (candidatesWithAccess == null || candidatesWithAccess.isEmpty()) {
            return null;
        }

        List<LockableResource> candidates = new ArrayList<>(candidatesWithAccess.keySet());
        entry.candidates = getResourcesNames(candidates);
        LinkedHashMap<String, LockMode> accessMap = new LinkedHashMap<>();
        for (Map.Entry<LockableResource, LockMode> e : candidatesWithAccess.entrySet()) {
            accessMap.put(e.getKey().getName(), e.getValue());
        }
        entry.candidateAccess = accessMap;
        LOGGER.fine("take this: " + entry);
        return entry;
    }

    // ---------------------------------------------------------------------------
    // Shared holds (lock(shareId: ...))

    /** Upper bound for following nested upstream causes, on top of the limit Jenkins applies itself. */
    private static final int MAX_UPSTREAM_DEPTH = 64;

    /** What a share request needs: free resources it becomes the first holder of, and holds it joins. */
    private static final class SharePlan {
        final List<LockableResource> toStart = new ArrayList<>();
        final List<LockableResource> toJoin = new ArrayList<>();
        /** Names of missing resources to create (see {@link #createMissingResources}) when the request is granted. */
        final List<String> toCreate = new ArrayList<>();
        /** Names of all resources, in request order. */
        final List<String> names = new ArrayList<>();

        /** True when the request needs a resource nobody holds yet, i.e. it cannot be granted by joining only. */
        boolean needsNewResource() {
            return !toStart.isEmpty() || !toCreate.isEmpty();
        }
    }

    /** The build itself and its upstream builds, as externalizable ids, with why the walk may be partial. */
    private static final class Ancestry {
        final Set<String> buildIds = new HashSet<>();
        boolean hasUpstream;
        boolean truncated;
        boolean replayed;
    }

    @NonNull
    private static Ancestry ancestryOf(@NonNull Run<?, ?> build) {
        Ancestry ancestry = new Ancestry();
        ancestry.buildIds.add(build.getExternalizableId());
        collectUpstream(build.getCauses(), ancestry, 0);
        return ancestry;
    }

    private static void collectUpstream(@CheckForNull List<Cause> causes, @NonNull Ancestry ancestry, int depth) {
        if (causes == null) {
            return;
        }
        for (Cause cause : causes) {
            if (cause instanceof Cause.UpstreamCause) {
                Cause.UpstreamCause upstream = (Cause.UpstreamCause) cause;
                ancestry.hasUpstream = true;
                // same format as Run.getExternalizableId()
                ancestry.buildIds.add(upstream.getUpstreamProject() + "#" + upstream.getUpstreamBuild());
                if (depth + 1 < MAX_UPSTREAM_DEPTH) {
                    collectUpstream(upstream.getUpstreamCauses(), ancestry, depth + 1);
                } else {
                    ancestry.truncated = true;
                }
            } else if (cause instanceof Cause.UpstreamCause.DeeplyNestedUpstreamCause) {
                // Jenkins cut the chain of nested upstream causes here
                ancestry.truncated = true;
            } else {
                // ReplayCause (workflow-cps), RebuildCause (rebuild), RestartDeclarativePipelineCause, ...
                // matched by name so no dependency is needed
                String name = cause.getClass().getSimpleName();
                if (name.contains("Replay") || name.contains("Rebuild") || name.contains("Restart")) {
                    ancestry.replayed = true;
                }
            }
        }
    }

    /** Held in WRITE mode by a build, through holder entries, and not reserved, stolen or held remotely. */
    private static boolean isSharedLocalHold(@NonNull LockableResource r) {
        return r.getRemoteLockedBy() == null
                && !r.isReserved()
                && !r.isStolen()
                && !r.isReadLocked()
                && r.getBuild() != null
                && r.hasShareHolders();
    }

    /**
     * Whether a lock block of {@code build} with {@code shareId} may join the current hold of {@code r}:
     * (a) the hold has the same share id and one of its holder builds is the build or an upstream build
     * of it, or (b) the hold is a plain one (no share id) of the same build.
     */
    private static boolean isJoinable(
            @NonNull LockableResource r, @NonNull Ancestry ancestry, @NonNull String buildId, @NonNull String shareId) {
        if (!isSharedLocalHold(r)) {
            return false;
        }
        String heldShareId = r.getShareId();
        if (heldShareId == null) {
            return r.isShareHolderBuild(buildId);
        }
        if (!heldShareId.equals(shareId)) {
            return false;
        }
        return isHeldByAncestry(r, ancestry);
    }

    /** Whether one of the holder builds of {@code r} is in {@code ancestry}: the build or an upstream build of it. */
    private static boolean isHeldByAncestry(@NonNull LockableResource r, @CheckForNull Ancestry ancestry) {
        if (ancestry == null) {
            return false;
        }
        for (String holderBuild : r.getShareHolderBuilds()) {
            if (ancestry.buildIds.contains(holderBuild)) {
                return true;
            }
        }
        return false;
    }

    /** Names of the named resources of a request, without duplicates, in request order. */
    @NonNull
    private static List<String> getRequiredNames(@CheckForNull List<LockableResourcesStruct> structs) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        if (structs != null) {
            for (LockableResourcesStruct struct : structs) {
                if (struct.required != null) {
                    names.addAll(getResourcesNames(struct.required));
                }
            }
        }
        return new ArrayList<>(names);
    }

    /**
     * Works out how a share request could be granted now: every resource must be free (and enabled) or
     * joinable. Returns {@code null} when it has to wait. Read-only: a missing resource is only noted
     * in {@link SharePlan#toCreate}, and created by {@link #acquireSharedNow} once the whole request
     * can be granted. Must be called under {@link #syncResources}.
     */
    @CheckForNull
    private SharePlan planShare(@CheckForNull List<String> names, @NonNull Run<?, ?> build, @NonNull String shareId) {
        if (names == null || names.isEmpty()) {
            return null;
        }
        String buildId = build.getExternalizableId();
        Ancestry ancestry = null;
        SharePlan plan = new SharePlan();
        for (String name : new LinkedHashSet<>(names)) {
            LockableResource r = fromName(name);
            if (r == null) {
                String trimmed = Util.fixEmptyAndTrim(name);
                if (!allowEphemeralResources || trimmed == null) {
                    return null; // does not exist and cannot be created
                }
                // An ephemeral resource is removed when its last holder leaves, while others may
                // still wait for it: it is re-created when this request is granted.
                plan.toCreate.add(trimmed);
                plan.names.add(trimmed);
                continue;
            }
            if (r.isFree()) {
                if (r.isDisabled()) {
                    // no new holder for a disabled resource: wait until it is enabled, as a plain lock does
                    return null;
                }
                plan.toStart.add(r);
            } else {
                // Joining a hold is allowed even when the resource is disabled: the join is part of the
                // work that already holds it, and disabling never takes a resource from its holders.
                // Refusing it would deadlock a nested block or a downstream build the holder waits for.
                if (ancestry == null) {
                    ancestry = ancestryOf(build);
                }
                if (!isJoinable(r, ancestry, buildId, shareId)) {
                    return null;
                }
                plan.toJoin.add(r);
            }
            plan.names.add(r.getName());
        }
        return plan;
    }

    /**
     * Creates the missing resources of a share request that is being granted, as ephemeral resources
     * (as regular ones when {@link #shouldKeep(boolean)} says so for {@code keepResource}).
     * Unlike {@link #createResource} this does not process the queue, because it is called from the
     * queue scan itself. Must be called under {@link #syncResources}.
     */
    @NonNull
    private List<LockableResource> createMissingResources(@NonNull List<String> names, boolean keepResource) {
        List<LockableResource> created = new ArrayList<>();
        boolean ephemeral = !shouldKeep(keepResource);
        for (String name : names) {
            LockableResource r = new LockableResource(name);
            r.setEphemeral(ephemeral);
            this.resources.add(r);
            created.add(r);
            LOGGER.fine("Resource created for a share request: " + r);
        }
        if (!created.isEmpty()) {
            cachedCandidates.invalidateAll();
        }
        return created;
    }

    /**
     * Acquires the named resources for one {@code lock(shareId: ...)} block if it can be granted now:
     * free resources are started under the share id, held ones are joined. Returns the resources in
     * request order, or {@code null} when the block has to wait; the reason is then written to
     * {@code logger} when a resource is held under the same share id by a build that is not an
     * ancestor. Never queues.
     */
    @CheckForNull
    @Restricted(NoExternalUse.class)
    public List<LockableResource> acquireShared(
            @NonNull List<String> names,
            @NonNull Run<?, ?> build,
            @NonNull String shareId,
            @NonNull String shareHolderEntry,
            @CheckForNull String reason,
            @CheckForNull PrintStream logger) {
        return acquireShared(names, build, shareId, shareHolderEntry, reason, logger, false);
    }

    /**
     * Like {@link #acquireShared(List, Run, String, String, String, PrintStream)}; a missing resource
     * that is created is kept after it is released when {@link #shouldKeep(boolean)} says so for
     * {@code keepResource}.
     */
    @CheckForNull
    @Restricted(NoExternalUse.class)
    public List<LockableResource> acquireShared(
            @NonNull List<String> names,
            @NonNull Run<?, ?> build,
            @NonNull String shareId,
            @NonNull String shareHolderEntry,
            @CheckForNull String reason,
            @CheckForNull PrintStream logger,
            boolean keepResource) {
        synchronized (syncResources) {
            List<LockableResource> acquired =
                    acquireSharedNow(names, build, shareId, shareHolderEntry, reason, logger, keepResource);
            if (acquired == null) {
                explainShareWait(names, build, shareId, logger);
            }
            return acquired;
        }
    }

    @CheckForNull
    private List<LockableResource> acquireSharedNow(
            @CheckForNull List<String> names,
            @NonNull Run<?, ?> build,
            @NonNull String shareId,
            @NonNull String shareHolderEntry,
            @CheckForNull String reason,
            @CheckForNull PrintStream logger,
            boolean keepResource) {
        SharePlan plan = planShare(names, build, shareId);
        if (plan == null) {
            return null;
        }
        List<LockableResource> created = createMissingResources(plan.toCreate, keepResource);
        List<LockableResource> toStart = new ArrayList<>(plan.toStart);
        toStart.addAll(created);
        if (!toStart.isEmpty() && !lock(toStart, build, reason, shareId, shareHolderEntry)) {
            // not granted after all: leave no resource behind that this request created
            if (!created.isEmpty()) {
                this.resources.removeAll(created);
                cachedCandidates.invalidateAll();
            }
            return null;
        }
        if (!plan.toJoin.isEmpty()) {
            LockedResourcesBuildAction action = LockedResourcesBuildAction.findAndInitAction(build);
            List<String> inUse = action.getReadOnlyResourcesInUse();
            List<String> toAdd = new ArrayList<>();
            for (LockableResource r : plan.toJoin) {
                r.addShareHolder(shareHolderEntry);
                if (!inUse.contains(r.getName())) {
                    toAdd.add(r.getName());
                }
            }
            action.addUsedResources(toAdd);
            DateFormat format = LockableResource.createTimestampFormat();
            String timestamp = format.format(new Date());
            printLogs(
                    "Joining the hold of " + LockStepExecution.formatResourceNames(getResourcesNames(plan.toJoin))
                            + " under share id '" + shareId + "' at " + timestamp,
                    logger,
                    Level.FINE);
            save();
        }
        List<LockableResource> all = new ArrayList<>();
        for (String name : plan.names) {
            LockableResource r = fromName(name);
            if (r != null) {
                all.add(r);
            }
        }
        return all;
    }

    /**
     * Writes why a share request waits on a resource that is held under the same share id: the
     * holders are not this build nor one of its upstream builds, as far as the causes tell.
     */
    private void explainShareWait(
            @NonNull List<String> names,
            @NonNull Run<?, ?> build,
            @NonNull String shareId,
            @CheckForNull PrintStream logger) {
        Ancestry ancestry = null;
        String buildId = build.getExternalizableId();
        for (String name : new LinkedHashSet<>(names)) {
            LockableResource r = fromName(name);
            if (r == null || !isSharedLocalHold(r) || !shareId.equals(r.getShareId())) {
                continue;
            }
            if (ancestry == null) {
                ancestry = ancestryOf(build);
            }
            if (isJoinable(r, ancestry, buildId, shareId)) {
                continue;
            }
            String why;
            if (ancestry.truncated) {
                why = "the chain of upstream builds of this build is too deep to be followed to the holder";
            } else if (ancestry.replayed && !ancestry.hasUpstream) {
                why = "this build was replayed, rebuilt or restarted, which does not make it a downstream build"
                        + " of the holder";
            } else if (!ancestry.hasUpstream) {
                why = "this build has no upstream build (it was not started by the holder, e.g. with the build"
                        + " step)";
            } else {
                why = "none of the holders is this build or one of its upstream builds";
            }
            printLogs(
                    "[" + r.getName() + "] is held under share id '" + shareId + "' by " + r.getShareHolderBuilds()
                            + ", but cannot be joined: " + why + ". Waiting for it to be released.",
                    logger,
                    Level.FINE);
        }
    }

    /**
     * Starts the queued share requests that need no new resource, i.e. can join holds only, whatever
     * their position in the queue. Called after any acquire that records holder entries, since a new
     * holder can make others joinable. Must be called under {@link #syncResources}.
     */
    @Restricted(NoExternalUse.class)
    public void admitJoinableContexts() {
        synchronized (syncResources) {
            boolean admitted = true;
            while (admitted) {
                admitted = false;
                for (QueuedContextStruct entry : new ArrayList<>(this.queuedContexts)) {
                    String shareId = entry.getShareId();
                    if (shareId == null || !this.queuedContexts.contains(entry) || !entry.isValid()) {
                        continue;
                    }
                    Run<?, ?> build = entry.getBuild();
                    if (build == null) {
                        continue;
                    }
                    List<String> names = getRequiredNames(entry.getResources());
                    SharePlan plan = planShare(names, build, shareId);
                    if (plan == null || plan.needsNewResource()) {
                        continue; // needs a new resource: keeps its queue position
                    }
                    String holderEntry;
                    try {
                        holderEntry = LockStepExecution.shareHolderEntry(build, entry.getContext());
                    } catch (IOException | InterruptedException | RuntimeException e) {
                        LOGGER.log(Level.WARNING, "Cannot record the holder entry of " + entry, e);
                        continue;
                    }
                    List<LockableResource> acquired = acquireSharedNow(
                            names,
                            build,
                            shareId,
                            holderEntry,
                            entry.getReason(),
                            entry.getLogger(),
                            entry.isKeepResource());
                    if (acquired == null) {
                        continue;
                    }
                    LOGGER.fine("Queued share request joins: " + entry);
                    startQueuedContext(entry, acquired, holderEntry);
                    admitted = true;
                }
            }
        }
    }

    // ---------------------------------------------------------------------------
    // Executor requests (a named resource with more than one executor)

    /** What an executor request needs: resources it starts a hold of, and holds it joins. */
    private static final class ExecutorPlan {
        /** Resources to start a hold of, with the executors to take; 0 takes the whole resource. */
        final LinkedHashMap<LockableResource, Integer> toStart = new LinkedHashMap<>();
        /** Executor holds to join, with the executors to take. */
        final LinkedHashMap<LockableResource, Integer> toJoin = new LinkedHashMap<>();
        /** Names of missing resources to create (see {@link #createMissingResources}) when the request is granted. */
        final List<String> toCreate = new ArrayList<>();
        /** Names of all resources, in request order. */
        final List<String> names = new ArrayList<>();
    }

    /**
     * Whether a lock request takes executors: all its requirements name resources (no label,
     * candidates or group only selection) with {@link LockMode#WRITE} access, and at least one of them
     * has more than one executor. A request with any {@link LockMode#READ} requirement takes whole
     * resources, as a read lock does without executors. Must be called under {@link #syncResources}.
     */
    @Restricted(NoExternalUse.class)
    public boolean isExecutorRequest(@CheckForNull List<LockableResourcesStruct> structs) {
        if (structs == null || structs.isEmpty()) {
            return false;
        }
        boolean takesExecutors = false;
        for (LockableResourcesStruct struct : structs) {
            if (struct.getAccess() != LockMode.WRITE
                    || Util.fixEmpty(struct.label) != null
                    || struct.getCandidates() != null
                    || struct.isGroupOnly()
                    || struct.required == null
                    || struct.required.isEmpty()) {
                return false;
            }
            for (LockableResource required : struct.required) {
                LockableResource r = fromName(required.getName());
                if (r != null && r.getExecutors() > 1) {
                    takesExecutors = true;
                }
            }
        }
        return takesExecutors;
    }

    /**
     * Executors a request takes from each named resource, in request order: its quantity, or one
     * without a quantity. A resource named twice takes both counts.
     */
    @NonNull
    private static LinkedHashMap<String, Integer> requestedExecutors(@NonNull List<LockableResourcesStruct> structs) {
        LinkedHashMap<String, Integer> requested = new LinkedHashMap<>();
        for (LockableResourcesStruct struct : structs) {
            int count = Math.max(1, parseQuantity(struct));
            for (LockableResource required : struct.required) {
                requested.merge(required.getName(), count, Integer::sum);
            }
        }
        return requested;
    }

    /**
     * Works out how an executor request could be granted now. A resource with more than one executor
     * gives the requested executors when it is free, or when it is held only by executor holds and has
     * enough executors left. Any other resource must be free and is taken as a whole. Returns {@code
     * null} when the request has to wait. Read-only. Must be called under {@link #syncResources}.
     *
     * <p>A join waits while an earlier request waits for the same resource (see {@link
     * #isWantedByEarlierWaiter}), so that overlapping executor holds cannot keep a resource busy
     * forever. A join by a build that holds the resource, or by a downstream build of a holder (as far as
     * its upstream causes tell), is exempt, and may also join while the resource is disabled: the holder
     * may be waiting for it, so refusing it would deadlock a nested block or a downstream build, as for
     * share holds.
     *
     * @param build the build of the request, or {@code null} if unknown
     * @param stopBefore the queued request itself, or {@code null} for a new request
     */
    @CheckForNull
    private ExecutorPlan planExecutors(
            @NonNull List<LockableResourcesStruct> structs,
            @CheckForNull Run<?, ?> build,
            @CheckForNull QueuedContextStruct stopBefore) {
        Ancestry ancestry = null;
        ExecutorPlan plan = new ExecutorPlan();
        for (Map.Entry<String, Integer> request : requestedExecutors(structs).entrySet()) {
            String name = request.getKey();
            int count = request.getValue();
            LockableResource r = fromName(name);
            if (r == null) {
                String trimmed = Util.fixEmptyAndTrim(name);
                if (!allowEphemeralResources || trimmed == null) {
                    return null; // does not exist and cannot be created
                }
                plan.toCreate.add(trimmed);
                plan.names.add(trimmed);
                continue;
            }
            int executors = r.getExecutors();
            if (executors > 1 && count > executors) {
                return null; // more than the resource has: waits until its executor count is raised
            }
            if (r.isFree()) {
                if (r.isDisabled()) {
                    return null; // no new holder for a disabled resource
                }
                plan.toStart.put(r, executors > 1 ? count : 0);
            } else if (executors > 1
                    && isSharedLocalHold(r)
                    && r.isHeldByExecutors()
                    && !r.isReleaseDelayed()
                    && r.getExecutorsInUse() + count <= executors) {
                if (ancestry == null && build != null) {
                    ancestry = ancestryOf(build);
                }
                if (!isHeldByAncestry(r, ancestry) && (r.isDisabled() || isWantedByEarlierWaiter(r, stopBefore))) {
                    return null;
                }
                plan.toJoin.put(r, count);
            } else {
                return null;
            }
            plan.names.add(r.getName());
        }
        return plan;
    }

    /**
     * Acquires the executors of one lock block if the request can be granted now. Returns the resources
     * in request order, or {@code null} when the block has to wait; why is then written to {@code
     * logger}. Never queues.
     */
    @CheckForNull
    @Restricted(NoExternalUse.class)
    public List<LockableResource> acquireExecutors(
            @NonNull List<LockableResourcesStruct> structs,
            @NonNull Run<?, ?> build,
            @NonNull String shareHolderEntry,
            @CheckForNull String reason,
            @CheckForNull PrintStream logger) {
        synchronized (syncResources) {
            List<LockableResource> acquired =
                    acquireExecutorsNow(structs, build, shareHolderEntry, reason, logger, null);
            if (acquired == null) {
                explainExecutorWait(structs, build, logger);
            }
            return acquired;
        }
    }

    @CheckForNull
    private List<LockableResource> acquireExecutorsNow(
            @NonNull List<LockableResourcesStruct> structs,
            @NonNull Run<?, ?> build,
            @NonNull String shareHolderEntry,
            @CheckForNull String reason,
            @CheckForNull PrintStream logger,
            @CheckForNull QueuedContextStruct stopBefore) {
        ExecutorPlan plan = planExecutors(structs, build, stopBefore);
        if (plan == null) {
            return null;
        }
        boolean keepResource = structs.stream().anyMatch(LockableResourcesStruct::isKeepResource);
        for (LockableResource created : createMissingResources(plan.toCreate, keepResource)) {
            plan.toStart.put(created, 0);
        }
        String buildId = build.getExternalizableId();
        for (Map.Entry<LockableResource, Integer> start : plan.toStart.entrySet()) {
            LockableResource r = start.getKey();
            r.unqueue();
            if (start.getValue() > 0) {
                r.startExecutorHold(build, shareHolderEntry, start.getValue());
            } else {
                r.startShare(build, null, shareHolderEntry);
            }
            if (reason != null && !reason.isEmpty()) {
                r.setLockReason(reason);
            }
            audit("LOCAL", "ACQUIRED", r.getName(), buildId);
        }
        for (Map.Entry<LockableResource, Integer> join : plan.toJoin.entrySet()) {
            join.getKey().addExecutorHold(shareHolderEntry, join.getValue());
            audit("LOCAL", "ACQUIRED", join.getKey().getName(), buildId);
        }
        List<LockableResource> all = new ArrayList<>();
        for (String name : plan.names) {
            LockableResource r = fromName(name);
            if (r != null) {
                all.add(r);
            }
        }
        LockedResourcesBuildAction action = LockedResourcesBuildAction.findAndInitAction(build);
        List<String> inUse = action.getReadOnlyResourcesInUse();
        List<String> toAdd = new ArrayList<>();
        for (LockableResource r : all) {
            if (!inUse.contains(r.getName())) {
                toAdd.add(r.getName());
            }
        }
        action.addUsedResources(toAdd);
        for (Map.Entry<LockableResource, Integer> taken : plan.toJoin.entrySet()) {
            printLogs(
                    "Taking " + taken.getValue() + " of the " + taken.getKey().getExecutors() + " executors of ["
                            + taken.getKey().getName() + "], " + taken.getKey().getExecutorsInUse() + " now in use",
                    logger,
                    Level.FINE);
        }
        save();
        return all;
    }

    /** Writes which resource with executors keeps an executor request waiting, and why. */
    private void explainExecutorWait(
            @NonNull List<LockableResourcesStruct> structs,
            @NonNull Run<?, ?> build,
            @CheckForNull PrintStream logger) {
        Ancestry ancestry = ancestryOf(build);
        for (Map.Entry<String, Integer> request : requestedExecutors(structs).entrySet()) {
            LockableResource r = fromName(request.getKey());
            if (r == null || r.getExecutors() <= 1) {
                continue;
            }
            int count = request.getValue();
            String why;
            if (count > r.getExecutors()) {
                why = "it has only " + r.getExecutors() + " executors";
            } else if (r.isFree()) {
                continue;
            } else if (isSharedLocalHold(r)
                    && r.isHeldByExecutors()
                    && !r.isReleaseDelayed()
                    && r.getExecutorsInUse() + count <= r.getExecutors()
                    && !isHeldByAncestry(r, ancestry)
                    && (r.isDisabled() || isWantedByEarlierWaiter(r, null))) {
                why = r.isDisabled() ? "it is disabled" : "an earlier request is waiting for it";
            } else if (r.isHeldByExecutors() && !r.isReleaseDelayed()) {
                why = (r.getExecutors() - r.getExecutorsInUse()) + " of its " + r.getExecutors()
                        + " executors are free";
            } else {
                why = "it is held as a whole";
            }
            printLogs(
                    "[" + r.getName() + "] cannot give " + count + " executor(s) now: " + why
                            + ". Waiting for executors to be released.",
                    logger,
                    Level.FINE);
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * Scans remote queue entries, removes invalid/timed-out ones, and returns the first entry
     * (highest priority) whose resources are currently all available.
     * Must be called under {@link #syncResources}.
     */
    @CheckForNull
    private RemoteQueueEntry getNextRemoteEntry() {
        List<RemoteQueueEntry> list = getRemoteQueueEntries();
        List<RemoteQueueEntry> toRemove = new ArrayList<>();
        RemoteQueueEntry result = null;

        for (RemoteQueueEntry entry : list) {
            if (!entry.isValid()) {
                toRemove.add(entry);
                continue;
            }
            if (entry.isTimedOut()) {
                toRemove.add(entry);
                LOGGER.info("Remote queue entry timed out waiting for resources: " + entry);
                entry.onTimeout();
                continue;
            }
            if (result == null) {
                // Resolve via the canonical path (same as local), with the exposure policy as filter.
                List<LockableResource> available =
                        new RemoteResolver(this).availableForRemote(entry.getStructs(), entry.getLockRequest());
                if (available != null) {
                    entry.setResolved(available);
                    result = entry;
                }
            }
        }

        if (!toRemove.isEmpty()) {
            list.removeAll(toRemove);
        }
        return result;
    }

    // ---------------------------------------------------------------------------
    /** Returns current queue */
    @Restricted(NoExternalUse.class) // used by jelly
    public List<QueuedContextStruct> getCurrentQueuedContext() {
        synchronized (syncResources) {
            return Collections.unmodifiableList(this.queuedContexts);
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * Creates the resource if it does not exist and ephemeral resources are allowed. The resource is
     * ephemeral, or a regular one when {@link #isKeepEphemeralResources()} is set.
     *
     * @param name the resource name
     * @return true if resource was created, false if it already exists or ephemeral resources are
     *     disabled
     */
    public boolean createResource(@CheckForNull String name) {
        return createResource(name, false);
    }

    // ---------------------------------------------------------------------------
    /**
     * Creates the resource if it does not exist and ephemeral resources are allowed. The resource is
     * a regular one, kept after it is released, when {@link #shouldKeep(boolean)} says so for
     * {@code keepResource}, and ephemeral otherwise.
     *
     * @param name the resource name
     * @param keepResource true when the lock step or the job asked to keep the resource
     * @return true if resource was created, false if it already exists or ephemeral resources are
     *     disabled
     */
    @Restricted(NoExternalUse.class)
    public boolean createResource(@CheckForNull String name, boolean keepResource) {
        if (!allowEphemeralResources) {
            LOGGER.fine("Ephemeral resources are disabled, not creating resource: " + name);
            return false;
        }
        name = Util.fixEmptyAndTrim(name);
        LockableResource resource = new LockableResource(name);
        // a kept resource is a regular one and stays after it is released
        resource.setEphemeral(!shouldKeep(keepResource));

        return this.addResource(resource, /*doSave*/ true);
    }

    // ---------------------------------------------------------------------------
    public boolean createResourceWithLabel(@CheckForNull String name, @CheckForNull String label) {
        name = Util.fixEmptyAndTrim(name);
        label = Util.fixEmptyAndTrim(label);
        LockableResource resource = new LockableResource(name);
        resource.setLabelsFromString(label);

        return this.addResource(resource, /*doSave*/ true);
    }

    // ---------------------------------------------------------------------------
    public boolean createResourceWithLabelAndProperties(
            @CheckForNull String name, @CheckForNull String label, final Map<String, String> properties) {
        if (properties == null) {
            return false;
        }

        name = Util.fixEmptyAndTrim(name);
        label = Util.fixEmptyAndTrim(label);
        LockableResource resource = new LockableResource(name);
        resource.setLabelsFromString(label);
        resource.setProperties(properties.entrySet().stream()
                .map(e -> {
                    LockableResourceProperty p = new LockableResourceProperty();
                    p.setName(e.getKey());
                    p.setValue(e.getValue());
                    return p;
                })
                .collect(Collectors.toList()));

        return this.addResource(resource, /*doSave*/ true);
    }

    // ---------------------------------------------------------------------------
    /**
     * Swaps {@code resource} with its neighbour in the resource list, one position up (towards the
     * start) or down, and saves the new order. The list order is the order of the management page
     * and the preference order of the sequential selection by label.
     *
     * @return {@code false} when the resource is not in the list or is already at that edge (nothing
     *     changes then).
     */
    @Restricted(NoExternalUse.class)
    public boolean moveResource(@NonNull final LockableResource resource, final boolean up) {
        synchronized (syncResources) {
            int index = this.resources.indexOf(resource);
            if (index < 0) {
                return false;
            }
            int target = up ? index - 1 : index + 1;
            if (target < 0 || target >= this.resources.size()) {
                return false;
            }
            Collections.swap(this.resources, index, target);
            // the cached candidate lists of queued freestyle builds keep the old order
            cachedCandidates.invalidateAll();
            save();
            return true;
        }
    }

    // ---------------------------------------------------------------------------
    @Restricted(NoExternalUse.class)
    public boolean addResource(@Nullable final LockableResource resource) {
        return this.addResource(resource, /*doSave*/ false);
    }
    // ---------------------------------------------------------------------------
    @Restricted(NoExternalUse.class)
    public boolean addResource(@Nullable final LockableResource resource, final boolean doSave) {

        if (resource == null || resource.getName() == null || resource.getName().isEmpty()) {
            LOGGER.warning("Internal failure: We will add wrong resource: '" + resource + "' " + getStack());
            return false;
        }
        synchronized (syncResources) {
            if (this.resourceExist(resource.getName())) {
                LOGGER.finest("We will add existing resource: " + resource + getStack());
                return false;
            }
            this.resources.add(resource);
            LOGGER.fine("Resource added : " + resource);

            // Invalidate cache and process waiting pipeline jobs while still holding the lock
            cachedCandidates.invalidateAll();
            while (proceedNextContext()) {
                // process as many contexts as possible
            }

            if (doSave) {
                this.save();
            }
        }
        // Notify Jenkins queue for freestyle jobs (must be outside synchronized block)
        scheduleQueueMaintenance();
        return true;
    }

    // ---------------------------------------------------------------------------
    /**
     * Reserves an available resource for the userName indefinitely (until that person, or some
     * explicit scripted action, decides to release the resource).
     */
    public boolean reserve(List<LockableResource> resources, String userName) {
        return reserve(resources, userName, null);
    }

    // ---------------------------------------------------------------------------
    /**
     * Reserves an available resource for the userName indefinitely (until that person, or some
     * explicit scripted action, decides to release the resource).
     *
     * @param resources list of resources to reserve
     * @param userName the user reserving the resources
     * @param reason the reason for reserving (optional)
     * @return true if all resources were successfully reserved, false if any was not free or is
     *     disabled
     */
    public boolean reserve(List<LockableResource> resources, String userName, String reason) {
        LOGGER.info("reserve() called user='" + userName + "' resources=" + getResourcesNames(resources) + " reason='"
                + reason + "'");
        synchronized (syncResources) {
            for (LockableResource r : resources) {
                if (!r.isFree()) {
                    LOGGER.fine("reserve() failed because resource not free: " + r.getName());
                    return false;
                }
                if (r.isDisabled()) {
                    LOGGER.fine("reserve() failed because resource is disabled: " + r.getName());
                    return false;
                }
            }
            for (LockableResource r : resources) {
                r.reserve(userName, reason);
            }
            save();
        }
        LOGGER.info("reserve() succeeded user='" + userName + "' resources=" + getResourcesNames(resources));
        return true;
    }

    // ---------------------------------------------------------------------------
    /**
     * Reserves a resource that may be or not be locked by some job (or reserved by some user)
     * already, giving it away to the userName indefinitely (until that person, or some explicit
     * scripted action, later decides to release the resource).
     */
    public boolean steal(List<LockableResource> resources, String userName) {
        return steal(resources, userName, null);
    }

    // ---------------------------------------------------------------------------
    /**
     * Reserves a resource that may be or not be locked by some job (or reserved by some user)
     * already, giving it away to the userName indefinitely (until that person, or some explicit
     * scripted action, later decides to release the resource).
     *
     * @param resources list of resources to steal
     * @param userName the user stealing the resources
     * @param reason the reason for stealing (optional)
     * @return true if stolen successfully, false if any resource is disabled (nothing is changed then)
     */
    public boolean steal(List<LockableResource> resources, String userName, String reason) {
        synchronized (syncResources) {
            for (LockableResource r : resources) {
                if (r.isDisabled()) {
                    LOGGER.fine("steal() failed because resource is disabled: " + r.getName());
                    return false;
                }
            }
            for (LockableResource r : resources) {
                r.setReservedBy(userName);
                r.setStolen();
            }
            unlockResources(resources);
            Date date = new Date();
            for (LockableResource r : resources) {
                r.setReservedTimestamp(date);
                r.setLockReason(reason);
            }
            save();
        }
        return true;
    }

    // ---------------------------------------------------------------------------
    /**
     * Reserves a resource that may be or not be reserved by some person already, giving it away to
     * the userName indefinitely (until that person, or some explicit scripted action, decides to
     * release the resource). Nothing is changed when any of the resources is disabled.
     */
    public void reassign(List<LockableResource> resources, String userName) {
        synchronized (syncResources) {
            for (LockableResource r : resources) {
                if (r.isDisabled()) {
                    LOGGER.fine("reassign() skipped because resource is disabled: " + r.getName());
                    return;
                }
            }
            Date date = new Date();
            for (LockableResource r : resources) {
                if (!r.isFree()) {
                    r.unReserve();
                }
                r.setReservedBy(userName);
                r.setReservedTimestamp(date);
            }
            save();
        }
    }

    // ---------------------------------------------------------------------------
    private void unreserveResources(@NonNull List<LockableResource> resources) {
        for (LockableResource l : resources) {
            uncacheIfFreeing(l, false, true);
            l.unReserve();
        }
        save();
    }

    // ---------------------------------------------------------------------------
    public void unreserve(List<LockableResource> resources) {
        // make sure there is a list of resources to unreserve
        if (resources == null || resources.isEmpty()) {
            return;
        }

        synchronized (syncResources) {
            LOGGER.fine("unreserve " + resources);
            unreserveResources(resources);

            while (proceedNextContext()) {
                // process as many contexts as possible (e.g. multiple waiting READ locks)
            }

            save();
        }
        scheduleQueueMaintenance();
    }

    // ---------------------------------------------------------------------------
    @NonNull
    @Override
    public String getDisplayName() {
        return Messages.LockableResourcesManager_displayName();
    }

    // ---------------------------------------------------------------------------
    public void reset(List<LockableResource> resources) {
        synchronized (syncResources) {
            for (LockableResource r : resources) {
                uncacheIfFreeing(r, true, true);
                r.reset();
            }

            while (proceedNextContext()) {
                // process as many contexts as possible
            }

            save();
        }
        scheduleQueueMaintenance();
    }

    // ---------------------------------------------------------------------------
    /**
     * Disables or enables a resource and saves the change. When a disabled resource is enabled again,
     * the queue is re-checked so waiting builds can take it.
     *
     * <p>A build that already holds the resource keeps it when the resource is disabled.
     *
     * @param resource the resource to change
     * @param disabledCause why the resource is disabled, or {@code null} (or blank) to enable it
     * @return {@code true} if a disabled resource has been enabled
     */
    public boolean setDisabledCause(@NonNull LockableResource resource, @CheckForNull String disabledCause) {
        boolean enabled;
        synchronized (syncResources) {
            boolean wasDisabled = resource.isDisabled();
            resource.setDisabledCause(disabledCause);
            enabled = wasDisabled && !resource.isDisabled();
            save();
        }
        if (enabled) {
            // let builds waiting for this resource take it now
            refreshQueue();
        }
        return enabled;
    }

    // ---------------------------------------------------------------------------
    /**
     * Make the lockable resource reusable and notify the queue(s), if any WARNING: Do not use this
     * from inside the lock step closure which originally locked this resource, to avoid nasty
     * surprises! Namely, this *might* let a second consumer use the resource quickly, but when the
     * original closure ends and unlocks again that resource, a third consumer might then effectively
     * hijack it from the second one.
     */
    public void recycle(List<LockableResource> resources) {
        synchronized (syncResources) {
            // Not calling reset() because that also un-queues the resource
            // and we want to proclaim it is usable (if anyone is waiting)
            this.unlockResources(resources);
            this.unreserve(resources);
        }
    }

    // ---------------------------------------------------------------------------
    /** Change the order (position) of the given item in the queue*/
    @Restricted(NoExternalUse.class) // used by jelly
    public void changeQueueOrder(final String queueId, final int newPosition) throws IOException {
        synchronized (syncResources) {
            if (newPosition < 0 || newPosition >= this.queuedContexts.size()) {
                throw new IOException(
                        Messages.error_queuePositionOutOfRange(newPosition + 1, this.queuedContexts.size()));
            }

            int oldIndex = indexOfQueuedContext(queueId);
            if (oldIndex < 0) {
                // no more exists !?
                throw new IOException(Messages.error_queueDoesNotExist(queueId));
            }

            Collections.swap(this.queuedContexts, oldIndex, newPosition);
            save();
        }
    }

    /**
     * Swap the given queued request with another queued request. The Queue tab numbers its rows, and a request
     * for several resources takes several rows, so it resolves the typed position to the request on that row.
     */
    @Restricted(NoExternalUse.class) // used by the Queue tab
    public void changeQueueOrder(final String queueId, final String targetQueueId) throws IOException {
        synchronized (syncResources) {
            int oldIndex = indexOfQueuedContext(queueId);
            if (oldIndex < 0) {
                throw new IOException(Messages.error_queueDoesNotExist(queueId));
            }
            int newIndex = indexOfQueuedContext(targetQueueId);
            if (newIndex < 0) {
                throw new IOException(Messages.error_queueDoesNotExist(targetQueueId));
            }

            Collections.swap(this.queuedContexts, oldIndex, newIndex);
            save();
        }
    }

    private int indexOfQueuedContext(final String queueId) {
        for (int i = 0; i < this.queuedContexts.size(); i++) {
            if (this.queuedContexts.get(i).getId().equals(queueId)) {
                return i;
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------------------
    @Override
    public boolean configure(StaplerRequest2 req, JSONObject json) {
        synchronized (syncResources) {
            try (BulkChange bc = new BulkChange(this)) {
                req.bindJSON(this, json);
                bc.commit();
            } catch (IOException exception) {
                LOGGER.log(Level.WARNING, "Exception occurred while committing bulkchange operation.", exception);
                return false;
            }
        }
        // Consistency check after binding completes (form field order makes a
        // setter-time check unreliable: forcedServerId binds before remotes).
        if (!forcedServerId.isEmpty() && !getRemotesAsMap().containsKey(forcedServerId)) {
            LOGGER.warning(Messages.warning_forcedServerIdNotConfigured(forcedServerId));
        }
        return true;
    }

    // ---------------------------------------------------------------------------
    public List<LockableResource> getAvailableResources(final List<LockableResourcesStruct> requiredResourcesList) {
        return this.getAvailableResources(requiredResourcesList, null, null);
    }

    // ---------------------------------------------------------------------------
    /** Function removes all given resources */
    public void removeResources(List<LockableResource> toBeRemoved) {
        synchronized (syncResources) {
            this.resources.removeAll(toBeRemoved);
            statisticsRecorder.forget(getResourcesNames(toBeRemoved));
        }
        scheduleQueueMaintenance();
    }

    // ---------------------------------------------------------------------------
    /**
     * Checks if there are enough resources available to satisfy the requirements specified within
     * requiredResources and returns the necessary available resources. If not enough resources are
     * available, returns null.
     */
    public List<LockableResource> getAvailableResources(
            final List<LockableResourcesStruct> requiredResourcesList,
            final @Nullable PrintStream logger,
            final @Nullable ResourceSelectStrategy selectStrategy) {
        return getAvailableResources(requiredResourcesList, logger, selectStrategy, r -> true);
    }

    /**
     * As {@link #getAvailableResources(List, PrintStream, ResourceSelectStrategy)} but restricts the
     * candidate pool to resources accepted by {@code candidateFilter}. This is the seam the remote bridge
     * uses to apply its {@code exposeLabel} visibility filter; local callers pass "accept all". The filter is
     * a plain predicate (it knows nothing about exposeLabel), so the canonical resolver stays generic. It is
     * applied to the candidate pool <em>before</em> count-based selection, so a label request with
     * {@code amount<=0} ("all") means "all <em>visible</em> matching".
     */
    public List<LockableResource> getAvailableResources(
            final List<LockableResourcesStruct> requiredResourcesList,
            final @Nullable PrintStream logger,
            final @Nullable ResourceSelectStrategy selectStrategy,
            @NonNull final Predicate<LockableResource> candidateFilter) {
        LinkedHashMap<LockableResource, LockMode> result =
                getAvailableResourcesWithAccess(requiredResourcesList, logger, selectStrategy, candidateFilter, null);
        return result == null ? null : new ArrayList<>(result.keySet());
    }

    /**
     * Resolves available resources along with the {@link LockMode} access level each resource
     * should be acquired in. Returns {@code null} if not all requirements can be satisfied.
     */
    @CheckForNull
    @Restricted(NoExternalUse.class)
    public LinkedHashMap<LockableResource, LockMode> getAvailableResourcesWithAccess(
            final List<LockableResourcesStruct> requiredResourcesList,
            final @Nullable PrintStream logger,
            final @Nullable ResourceSelectStrategy selectStrategy) {
        return getAvailableResourcesWithAccess(requiredResourcesList, logger, selectStrategy, r -> true, null);
    }

    @CheckForNull
    private LinkedHashMap<LockableResource, LockMode> getAvailableResourcesWithAccess(
            final List<LockableResourcesStruct> requiredResourcesList,
            final @Nullable PrintStream logger,
            final @Nullable ResourceSelectStrategy selectStrategy,
            @NonNull final Predicate<LockableResource> candidateFilter,
            @CheckForNull final QueuedContextStruct stopBefore) {

        LOGGER.finest("getAvailableResources, " + requiredResourcesList);
        synchronized (syncResources) {
            if (requireDistinctResources) {
                return getDistinctAvailableResources(
                        requiredResourcesList, logger, selectStrategy, candidateFilter, stopBefore);
            }
            return getAvailableResourcesLocked(
                    requiredResourcesList, logger, selectStrategy, candidateFilter, stopBefore);
        }
    }

    /** Callers must hold {@code syncResources}, because the selection reads the live resource list. */
    @CheckForNull
    private LinkedHashMap<LockableResource, LockMode> getAvailableResourcesLocked(
            final List<LockableResourcesStruct> requiredResourcesList,
            final @Nullable PrintStream logger,
            final @Nullable ResourceSelectStrategy selectStrategy,
            @NonNull final Predicate<LockableResource> candidateFilter,
            @CheckForNull final QueuedContextStruct stopBefore) {
        List<LockableResource> candidates = new ArrayList<>();
        LinkedHashMap<LockableResource, LockMode> selectedWithAccess = new LinkedHashMap<>();
        for (LockableResourcesStruct requiredResources : requiredResourcesList) {
            LockMode mode = requiredResources.getAccess();
            Predicate<LockableResource> groupFilter =
                    candidateFilter.and(r -> requiredResources.getGroup().equals(r.getGroup()));
            List<LockableResource> available = new ArrayList<>();
            final List<String> candidateNames = requiredResources.getCandidates();
            if (candidateNames != null) {
                available = getFreeCandidates(
                        candidateNames,
                        parseQuantity(requiredResources),
                        selectStrategy,
                        logger,
                        candidates,
                        groupFilter,
                        mode,
                        stopBefore);
            } else if (requiredResources.isGroupOnly()
                    || (requiredResources.label != null && !requiredResources.label.isBlank())) {
                // get required amount first
                int requiredAmount = 0;
                if (requiredResources.requiredNumber != null) {
                    try {
                        requiredAmount = Integer.parseInt(requiredResources.requiredNumber);
                    } catch (NumberFormatException ignored) {
                    }
                }

                available = this.getFreeResourcesWithLabel(
                        requiredResources.isGroupOnly() ? null : requiredResources.label,
                        requiredResources.getGroup(),
                        requiredAmount,
                        selectStrategy,
                        logger,
                        candidates,
                        groupFilter,
                        mode,
                        stopBefore);
            } else if (requiredResources.required != null) {
                // resource by name requested

                // this is a little hack. The 'requiredResources.required' is a copy, and we need to find
                // all of them in LRM
                // Re-create missing ephemeral resources without re-entering proceedNextContext()
                available = fromNamesWithoutQueueProcessing(
                        getResourcesNames(requiredResources.required), requiredResources.isKeepResource());

                if (available.stream().anyMatch(r -> !groupFilter.test(r))
                        || !this.areAllAvailable(available, mode, stopBefore)) {
                    // not all available, or a requested resource is not visible to this caller
                    available = null;
                }
            } else {
                LOGGER.warning("getAvailableResources, Not implemented: " + requiredResources);
            }

            if (available == null || available.isEmpty()) {
                LOGGER.finest("No available resources found " + requiredResourcesList);
                return null;
            }

            final boolean isPreReserved = !Collections.disjoint(candidates, available);
            if (isPreReserved) {
                // FIXME I think this is failure
                // You use filter label1 and it lock resource1 and then in extra you will lock resource1
                // But when I allow this line, many tests will fails, and I am pretty sure it will throws
                // exceptions on end-user pipelines
                // So when we want to fix, it it might be braking-change
                // Therefore keep it here as warning for now
                printLogs("Extra filter tries to allocate pre-reserved resources.", logger, Level.WARNING);
                for (LockableResource r : available) {
                    if (mode == LockMode.WRITE && selectedWithAccess.get(r) == LockMode.READ) {
                        if (!isResourceAvailableForAccess(r, LockMode.WRITE, false, stopBefore)) {
                            return null;
                        }
                        selectedWithAccess.put(r, LockMode.WRITE);
                    }
                }
                available.removeAll(candidates);
            }

            candidates.addAll(available);
            for (LockableResource r : available) {
                selectedWithAccess.put(r, mode);
            }
        }

        return selectedWithAccess;
    }

    @CheckForNull
    private LinkedHashMap<LockableResource, LockMode> getDistinctAvailableResources(
            List<LockableResourcesStruct> requirements,
            @Nullable PrintStream logger,
            @Nullable ResourceSelectStrategy selectStrategy,
            Predicate<LockableResource> candidateFilter,
            @CheckForNull final QueuedContextStruct stopBefore) {
        List<List<LockableResource>> candidatesPerSlot = new ArrayList<>();
        List<LockMode> accessPerSlot = new ArrayList<>();
        for (LockableResourcesStruct requirement : requirements) {
            LockMode mode = requirement.getAccess();
            // Same group scoping as the non-distinct path: a requirement only ever sees its own group.
            Predicate<LockableResource> groupFilter =
                    candidateFilter.and(r -> requirement.getGroup().equals(r.getGroup()));
            final List<String> candidateNames = requirement.getCandidates();
            if (candidateNames != null) {
                List<LockableResource> available =
                        existingCandidates(candidateNames, groupFilter, Collections.emptyList());
                int amount = parseQuantity(requirement);
                if (amount <= 0 || available.size() < amount) {
                    printLogs(
                            "Found " + available.size() + " existing candidate(s). Waiting for correct amount: "
                                    + amount + ".",
                            logger,
                            Level.FINE);
                    return null;
                }
                available.removeIf(r -> !isResourceAvailableForAccess(r, mode, false, stopBefore));
                if (available.size() < amount) {
                    printLogs(
                            "Found " + available.size() + " free candidate(s). Waiting for correct amount: " + amount
                                    + ".",
                            logger,
                            Level.FINE);
                    return null;
                }
                if (selectStrategy == ResourceSelectStrategy.RANDOM) {
                    Collections.shuffle(available);
                }
                // ResourceMatcher tries candidates in list order, so the list order is the preference
                for (int i = 0; i < amount; i++) {
                    candidatesPerSlot.add(available);
                    accessPerSlot.add(mode);
                }
            } else if (requirement.isGroupOnly() || (requirement.label != null && !requirement.label.isBlank())) {
                List<LockableResource> possible = requirement.isGroupOnly()
                        ? new ArrayList<>(getResources())
                        : getResourcesWithLabel(requirement.label);
                possible.removeIf(r -> !groupFilter.test(r));
                int amount = 0;
                if (requirement.requiredNumber != null) {
                    try {
                        amount = Integer.parseInt(requirement.requiredNumber);
                    } catch (NumberFormatException e) {
                        printLogs("Invalid resource quantity: " + requirement.requiredNumber, logger, Level.WARNING);
                        return null;
                    }
                }
                if (amount <= 0 && possible.isEmpty() && !requirement.isGroupOnly()) {
                    printLogs(noResourceWithLabelYet(requirement.label, requirement.getGroup()), logger, Level.FINE);
                    return null;
                }
                if (amount <= 0) {
                    amount = possible.size();
                }
                // Preserve label eligibility, including the existing treatment of freestyle queue markers.
                List<LockableResource> available = new ArrayList<>(possible);
                available.removeIf(r -> !isResourceAvailableForAccess(r, mode, false, stopBefore));
                if (amount == 0 || available.size() < amount) {
                    printLogs(
                            "Found " + available.size() + " available resource(s)"
                                    + withLabel(requirement.isGroupOnly() ? null : requirement.label)
                                    + ". Waiting for correct amount: " + amount + ".",
                            logger,
                            Level.FINE);
                    return null;
                }
                if (selectStrategy == ResourceSelectStrategy.RANDOM) {
                    Collections.shuffle(available);
                }
                for (int i = 0; i < amount; i++) {
                    candidatesPerSlot.add(available);
                    accessPerSlot.add(mode);
                }
            } else if (requirement.required != null && !requirement.required.isEmpty()) {
                List<String> names = getResourcesNames(requirement.required);
                List<LockableResource> available = fromNamesWithoutQueueProcessing(names, requirement.isKeepResource());
                if (available.size() != names.size()
                        || available.stream().anyMatch(r -> !groupFilter.test(r))
                        || !areAllAvailable(available, mode, stopBefore)) {
                    printLogs("Named resources are not available: " + names, logger, Level.FINE);
                    return null;
                }
                for (LockableResource resource : available) {
                    candidatesPerSlot.add(Collections.singletonList(resource));
                    accessPerSlot.add(mode);
                }
            } else {
                printLogs("No resource selector in requirement: " + requirement, logger, Level.WARNING);
                return null;
            }
        }
        List<LockableResource> assignment = ResourceMatcher.match(candidatesPerSlot);
        if (assignment == null) {
            printLogs(
                    "Cannot satisfy all resource requirements with distinct resources. Waiting for a complete matching.",
                    logger,
                    Level.FINE);
            return null;
        }
        LinkedHashMap<LockableResource, LockMode> result = new LinkedHashMap<>();
        for (int i = 0; i < assignment.size(); i++) {
            result.put(assignment.get(i), accessPerSlot.get(i));
        }
        return result;
    }

    // ---------------------------------------------------------------------------
    private boolean areAllAvailable(
            List<LockableResource> resources, @NonNull LockMode mode, @CheckForNull QueuedContextStruct stopBefore) {
        for (LockableResource resource : resources) {
            if (!isResourceAvailableForAccess(resource, mode, true, stopBefore)) {
                return false;
            }
        }
        return true;
    }

    // ---------------------------------------------------------------------------
    /**
     * Checks whether {@code resource} can be acquired in {@code access} mode.
     *
     * <p>For {@link LockMode#WRITE}: requires no reservation, not disabled, not locked (neither
     * write nor read), and (when {@code checkQueued} is true) not queued.
     *
     * <p>For {@link LockMode#READ}: requires no reservation, not disabled, no pending release
     * delay, no remote lock, no write lock, (when {@code checkQueued} is true) not queued, and no
     * {@link LockMode#WRITE} waiter ahead in the queue matching this resource (writer starvation
     * prevention). Must be called under {@link #syncResources}.
     */
    private boolean isResourceAvailableForAccess(
            @NonNull LockableResource resource,
            @NonNull LockMode access,
            boolean checkQueued,
            @CheckForNull QueuedContextStruct stopBefore) {
        if (resource.isReserved() || resource.isDisabled()) {
            return false;
        }
        if (checkQueued && resource.isQueued()) {
            return false;
        }
        if (access == LockMode.READ) {
            if (resource.isReleaseDelayed() || resource.getRemoteLockedBy() != null || resource.isWriteLocked()) {
                return false;
            }
            return !isBlockedByWriteWaiter(resource, stopBefore);
        }
        return !resource.isLocked();
    }

    /**
     * Returns {@code true} if a request ahead of {@code stopBefore} (or anywhere in the queue when
     * {@code stopBefore} is {@code null}), or any remote request, waits for a resource set that
     * matches {@code resource}. Stops new executor joins from keeping a resource with executors busy
     * forever while a request that needs it as a whole, or more of its executors, waits. A queued
     * executor request that asks for more executors than the resource has is skipped, because it waits
     * for a configuration change and not for the holders. Must be called under {@link #syncResources}.
     */
    private boolean isWantedByEarlierWaiter(
            @NonNull LockableResource resource, @CheckForNull QueuedContextStruct stopBefore) {
        for (QueuedContextStruct queued : this.queuedContexts) {
            if (queued == stopBefore) {
                break;
            }
            if (!queued.isValid() || queued.isTimedOut()) {
                continue;
            }
            List<LockableResourcesStruct> structs = queued.getResources();
            if (structs == null) {
                continue;
            }
            if (isExecutorRequest(structs)) {
                Integer wanted = requestedExecutors(structs).get(resource.getName());
                if (wanted != null && wanted > resource.getExecutors()) {
                    continue;
                }
            }
            for (LockableResourcesStruct struct : structs) {
                if (struct != null && structMatchesResource(struct, resource)) {
                    return true;
                }
            }
        }
        for (RemoteQueueEntry remote : getRemoteQueueEntries()) {
            if (!remote.isValid() || remote.isTimedOut()) {
                continue;
            }
            for (LockableResourcesStruct struct : remote.getStructs()) {
                if (struct != null && structMatchesResource(struct, resource)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns {@code true} if a {@link LockMode#WRITE} request ahead of {@code stopBefore} (or
     * anywhere in the queue when {@code stopBefore} is {@code null}) is waiting for a resource set
     * that matches {@code resource}. Prevents continuous incoming {@link LockMode#READ} requests
     * from starving waiting writers. Must be called under {@link #syncResources}.
     */
    private boolean isBlockedByWriteWaiter(
            @NonNull LockableResource resource, @CheckForNull QueuedContextStruct stopBefore) {
        for (QueuedContextStruct queued : this.queuedContexts) {
            if (queued == stopBefore) {
                break;
            }
            if (!queued.isValid() || queued.isTimedOut()) {
                continue;
            }
            List<LockableResourcesStruct> structs = queued.getResources();
            if (structs == null) {
                continue;
            }
            for (LockableResourcesStruct struct : structs) {
                if (struct != null && struct.getAccess() == LockMode.WRITE && structMatchesResource(struct, resource)) {
                    return true;
                }
            }
        }
        for (RemoteQueueEntry remote : getRemoteQueueEntries()) {
            if (!remote.isValid() || remote.isTimedOut()) {
                continue;
            }
            for (LockableResourcesStruct struct : remote.getStructs()) {
                if (struct != null && structMatchesResource(struct, resource)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Returns {@code true} if {@code resource} is a potential match for {@code struct}. */
    private static boolean structMatchesResource(
            @NonNull LockableResourcesStruct struct, @NonNull LockableResource resource) {
        if (!struct.getGroup().equals(resource.getGroup())) {
            return false;
        }
        List<String> candidateNames = struct.getCandidates();
        if (candidateNames != null) {
            return candidateNames.contains(resource.getName());
        }
        if (struct.isGroupOnly()) {
            return true;
        }
        if (struct.label != null && !struct.label.isBlank()) {
            return resource.isValidLabel(struct.label);
        }
        if (struct.required != null) {
            for (LockableResource req : struct.required) {
                if (req != null && resource.getName().equals(req.getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    // ---------------------------------------------------------------------------
    public static void printLogs(final String msg, final Level level, Logger L, final @Nullable PrintStream logger) {
        L.log(level, msg);

        if (logger != null) {
            if (level == Level.WARNING || level == Level.SEVERE) logger.println(level.getLocalizedName() + ": " + msg);
            else logger.println(msg);
        }
    }

    // ---------------------------------------------------------------------------
    private static void printLogs(final String msg, final @Nullable PrintStream logger, final Level level) {
        printLogs(msg, level, LOGGER, logger);
    }

    // ---------------------------------------------------------------------------
    /**
     * Names the label in a waiting message, so that a lock with several requirements shows which one blocks.
     * Empty when there is no label, for example when only a group is requested.
     */
    private static String withLabel(@Nullable String label) {
        return label == null || label.isBlank() ? "" : " with label [" + label + "]";
    }

    // ---------------------------------------------------------------------------
    /** Log message for a label that no resource in the group has yet. The next log line says whether the step waits. */
    private static String noResourceWithLabelYet(@NonNull String label, @NonNull String group) {
        return "No resource" + withLabel(label) + " in group [" + group + "] exists yet.";
    }

    // ---------------------------------------------------------------------------
    @CheckForNull
    @Restricted(NoExternalUse.class)
    private List<LockableResource> getFreeResourcesWithLabel(
            @Nullable String label,
            @NonNull String group,
            long amount,
            final @Nullable ResourceSelectStrategy selectStrategy,
            final @Nullable PrintStream logger,
            final List<LockableResource> alreadySelected,
            @NonNull final Predicate<LockableResource> candidateFilter,
            @NonNull final LockMode mode,
            @CheckForNull final QueuedContextStruct stopBefore) {
        List<LockableResource> found = new ArrayList<>();

        List<LockableResource> candidates =
                label == null ? new ArrayList<>(alreadySelected) : _getResourcesWithLabel(label, alreadySelected);
        candidates.addAll(label == null ? this.getResources() : this.getResourcesWithLabel(label));
        // Restrict to the visible candidate group before count-based selection (e.g. remote exposure policy).
        // Applied here so amount<=0 ("all") resolves to "all visible matching".
        candidates.removeIf(r -> !candidateFilter.test(r));

        if (amount <= 0 && candidates.isEmpty() && label != null) {
            printLogs(noResourceWithLabelYet(label, group), logger, Level.FINE);
            return null;
        }
        if (amount <= 0) {
            amount = candidates.size();
        }

        if (candidates.size() < amount) {
            printLogs(
                    "Found "
                            + candidates.size()
                            + " possible resource(s)"
                            + withLabel(label)
                            + ". Waiting for correct amount: "
                            + amount
                            + ". This may remain stuck, until you create enough resources",
                    logger,
                    Level.WARNING);
            return null; // there are not enough resources
        }

        if (selectStrategy != null && selectStrategy.equals(ResourceSelectStrategy.RANDOM)) {
            Collections.shuffle(candidates);
        }

        for (LockableResource r : candidates) {
            // TODO: it shall be used isFree() here, but in that case we need to change the
            // logic in parametrized builds and that is much more effort as I want to spend here now
            if (isResourceAvailableForAccess(r, mode, false, stopBefore)) {
                found.add(r);
            }

            if (amount > 0 && found.size() >= amount) {
                return found;
            }
        }

        if (logger != null || LOGGER.isLoggable(Level.FINE)) {
            String msg = "Found " + found.size() + " available resource(s)" + withLabel(label)
                    + ". Waiting for correct amount: " + amount + ".";
            if (enabledBlockedCount != 0) {
                msg += "\nBlocking causes: " + getCauses(candidates);
            }
            printLogs(msg, logger, Level.FINE);
        }

        return null;
    }

    // ---------------------------------------------------------------------------
    /** The requested quantity of a requirement, 0 when none (or an unparsable one) is set. */
    private static int parseQuantity(LockableResourcesStruct requirement) {
        if (requirement.requiredNumber != null) {
            try {
                return Integer.parseInt(requirement.requiredNumber);
            } catch (NumberFormatException ignored) {
                // same as a missing quantity
            }
        }
        return 0;
    }

    // ---------------------------------------------------------------------------
    /**
     * The resources named in {@code names} that exist now and pass {@code filter}, in list order, without
     * duplicates and without the resources in {@code exclude}. Names of resources that do not exist (or no
     * longer exist) are skipped.
     */
    private List<LockableResource> existingCandidates(
            List<String> names, Predicate<LockableResource> filter, List<LockableResource> exclude) {
        List<LockableResource> found = new ArrayList<>();
        for (String name : names) {
            LockableResource r = fromName(name);
            if (r != null && filter.test(r) && !exclude.contains(r) && !found.contains(r)) {
                found.add(r);
            }
        }
        return found;
    }

    // ---------------------------------------------------------------------------
    /**
     * Picks the first {@code amount} free resources from {@code names}, in list order (shuffled first for the
     * {@code random} strategy). Only resources that exist and pass {@code candidateFilter} count. Returns
     * {@code null} when fewer than {@code amount} of them are free.
     */
    @CheckForNull
    private List<LockableResource> getFreeCandidates(
            List<String> names,
            int amount,
            final @Nullable ResourceSelectStrategy selectStrategy,
            final @Nullable PrintStream logger,
            final List<LockableResource> alreadySelected,
            @NonNull final Predicate<LockableResource> candidateFilter,
            @NonNull final LockMode mode,
            @CheckForNull final QueuedContextStruct stopBefore) {
        List<LockableResource> candidates = existingCandidates(names, candidateFilter, alreadySelected);
        if (amount <= 0 || candidates.size() < amount) {
            printLogs(
                    "Found " + candidates.size() + " existing candidate(s). Waiting for correct amount: " + amount
                            + ".",
                    logger,
                    Level.FINE);
            return null;
        }
        if (selectStrategy == ResourceSelectStrategy.RANDOM) {
            Collections.shuffle(candidates);
        }
        List<LockableResource> found = new ArrayList<>();
        for (LockableResource r : candidates) {
            // same eligibility as label candidates
            if (isResourceAvailableForAccess(r, mode, false, stopBefore)) {
                found.add(r);
                if (found.size() >= amount) {
                    return found;
                }
            }
        }
        printLogs(
                "Found " + found.size() + " free candidate(s). Waiting for correct amount: " + amount + ".",
                logger,
                Level.FINE);
        return null;
    }

    // ---------------------------------------------------------------------------
    // for debug purpose
    private String getCauses(List<LockableResource> resources) {
        StringBuilder buf = new StringBuilder();
        int currentSize = 0;
        for (LockableResource resource : resources) {
            String cause = resource.getLockCauseDetail();
            if (cause == null) continue; // means it is free, not blocked

            // print up to enabledBlockedCount causes, and "..." only when another blocked resource is left out
            if (enabledBlockedCount > 0 && currentSize >= enabledBlockedCount) {
                buf.append("\n  ...");
                break;
            }
            currentSize++;
            buf.append("\n  ").append(cause);

            final String queueCause = getQueueCause(resource);
            if (!queueCause.isEmpty()) {
                buf.append(queueCause);
            }
        }
        return buf.toString();
    }

    // ---------------------------------------------------------------------------
    // for debug purpose
    private String getQueueCause(final LockableResource resource) {
        if (enabledCausesCount == 0) {
            return "";
        }

        Map<Run<?, ?>, Integer> usage = new HashMap<>();

        for (QueuedContextStruct entry : this.queuedContexts) {
            boolean matched = false;
            for (LockableResourcesStruct _struct : entry.getResources()) {
                if (_struct.isResourceRequired(resource)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                continue;
            }

            Run<?, ?> build = entry.getBuild();
            if (build == null) {
                LOGGER.warning("Why we don`t have the build? " + entry);
                continue;
            }

            int count = usage.getOrDefault(build, 0) + 1;
            LOGGER.fine("found " + resource + " " + count);
            usage.put(build, count);
        }

        StringBuilder buf = new StringBuilder();
        int currentSize = 0;
        for (Map.Entry<Run<?, ?>, Integer> entry : usage.entrySet()) {
            Run<?, ?> build = entry.getKey();
            int count = entry.getValue();

            if (build != null && count > 0) {
                currentSize++;
                buf.append("\n    Queued ")
                        .append(count)
                        .append(" time(s) by build ")
                        .append(build.getFullDisplayName())
                        .append(" ")
                        .append(ModelHyperlinkNote.encodeTo(build));

                if (enabledCausesCount > 0 && currentSize >= enabledCausesCount) {
                    buf.append("\n    ...");
                    break;
                }
            }
        }
        return buf.toString();
    }

    /*
     * Adds the given context and the required resources to the queue if
     * this context is not yet queued.
     */
    @Restricted(NoExternalUse.class)
    public void queueContext(
            StepContext context,
            List<LockableResourcesStruct> requiredResources,
            String resourceDescription,
            String variableName,
            boolean inversePrecedence,
            int priority) {
        queueContext(
                context,
                requiredResources,
                resourceDescription,
                variableName,
                inversePrecedence,
                priority,
                null,
                0,
                "MINUTES");
    }

    // ---------------------------------------------------------------------------
    /*
     * Adds the given context and the required resources to the queue if
     * this context is not yet queued, with reason and timeout for resource allocation.
     */
    @Restricted(NoExternalUse.class)
    public void queueContext(
            StepContext context,
            List<LockableResourcesStruct> requiredResources,
            String resourceDescription,
            String variableName,
            boolean inversePrecedence,
            int priority,
            String reason,
            long timeoutForAllocateResource,
            String timeoutUnit) {
        queueContext(
                context,
                requiredResources,
                resourceDescription,
                variableName,
                inversePrecedence,
                priority,
                reason,
                timeoutForAllocateResource,
                timeoutUnit,
                null);
    }

    // ---------------------------------------------------------------------------
    /*
     * Adds the given context and the required resources to the queue if
     * this context is not yet queued, with reason, timeout and the share id of the lock block.
     */
    @Restricted(NoExternalUse.class)
    public void queueContext(
            StepContext context,
            List<LockableResourcesStruct> requiredResources,
            String resourceDescription,
            String variableName,
            boolean inversePrecedence,
            int priority,
            String reason,
            long timeoutForAllocateResource,
            String timeoutUnit,
            @CheckForNull String shareId) {
        queueContext(
                context,
                requiredResources,
                resourceDescription,
                variableName,
                inversePrecedence,
                priority,
                reason,
                timeoutForAllocateResource,
                timeoutUnit,
                shareId,
                0,
                0);
    }

    // ---------------------------------------------------------------------------
    /*
     * Adds the given context and the required resources to the queue if
     * this context is not yet queued, with reason, timeout, the share id of the lock block
     * and the release delays (in seconds) applied once the resources are freed.
     */
    @Restricted(NoExternalUse.class)
    public void queueContext(
            StepContext context,
            List<LockableResourcesStruct> requiredResources,
            String resourceDescription,
            String variableName,
            boolean inversePrecedence,
            int priority,
            String reason,
            long timeoutForAllocateResource,
            String timeoutUnit,
            @CheckForNull String shareId,
            long onReleaseDelay,
            long onCancelDelay) {
        synchronized (syncResources) {
            for (QueuedContextStruct entry : this.queuedContexts) {
                if (entry.getContext() == context) {
                    LOGGER.warning("queueContext, duplicated, " + requiredResources);
                    return;
                }
            }

            int queueIndex = 0;
            QueuedContextStruct newQueueItem = new QueuedContextStruct(
                    context,
                    requiredResources,
                    resourceDescription,
                    variableName,
                    priority,
                    reason,
                    timeoutForAllocateResource,
                    timeoutUnit,
                    shareId,
                    onReleaseDelay,
                    onCancelDelay);

            if (!inversePrecedence || priority != 0) {
                queueIndex = this.queuedContexts.size() - 1;
                for (; queueIndex >= 0; queueIndex--) {
                    QueuedContextStruct entry = this.queuedContexts.get(queueIndex);
                    final int rc = entry.compare(newQueueItem);
                    if (rc > 0) {
                        continue;
                    }
                    break;
                }
                queueIndex++;
            }

            this.queuedContexts.add(queueIndex, newQueueItem);
            statisticsRecorder.startWaiting(newQueueItem.getId(), System.currentTimeMillis());
            DateFormat format = LockableResource.createTimestampFormat();
            String timestamp = format.format(new Date());
            printLogs(
                    requiredResources + " added into queue at position " + queueIndex + " since " + timestamp,
                    newQueueItem.getLogger(),
                    Level.FINE);

            save();

            // If this entry has a timeout and its deadline is earlier than the
            // currently scheduled one, (re)schedule so it fires on time.
            long deadline = newQueueItem.getTimeoutDeadlineMillis();
            if (deadline > 0 && (nextTimeoutDeadline == 0 || deadline < nextTimeoutDeadline)) {
                scheduleTimeoutAt(deadline);
            }
        }
    }

    // ---------------------------------------------------------------------------
    public boolean unqueueContext(StepContext context) {
        synchronized (syncResources) {
            for (Iterator<QueuedContextStruct> iter = this.queuedContexts.listIterator(); iter.hasNext(); ) {
                QueuedContextStruct entry = iter.next();
                // not ==, after a restart the queue and the step execution hold different instances
                if (context.equals(entry.getContext())) {
                    iter.remove();
                    statisticsRecorder.stopWaiting(entry.getId());
                    save();
                    return true;
                }
            }
        }
        return false;
    }

    // ---------------------------------------------------------------------------
    /**
     * Tells whether the given step context waits in the lock queue. Contexts are compared with {@code equals}, because
     * after a restart the queue and the step execution are loaded separately and hold different instances.
     */
    @Restricted(NoExternalUse.class)
    public boolean isQueuedContext(@NonNull StepContext context) {
        synchronized (syncResources) {
            for (QueuedContextStruct entry : this.queuedContexts) {
                if (context.equals(entry.getContext())) {
                    return true;
                }
            }
        }
        return false;
    }

    // ---------------------------------------------------------------------------
    /**
     * Removes all queued contexts of a finished build. After a hard kill the step context can no
     * longer resolve its build, so dead (invalid) entries are removed as well.
     */
    public void unqueueBuild(@Nullable Run<?, ?> build) {
        if (build == null) {
            return;
        }
        synchronized (syncResources) {
            if (this.queuedContexts.removeIf(entry -> entry.getBuild() == build || !entry.isValid())) {
                save();
            }
        }
    }

    // ---------------------------------------------------------------------------
    // Remote queue support
    // ---------------------------------------------------------------------------

    /** Lazy init accessor - always call under {@link #syncResources}. */
    private List<RemoteQueueEntry> getRemoteQueueEntries() {
        if (remoteQueueEntries == null) {
            remoteQueueEntries = new ArrayList<>();
        }
        return remoteQueueEntries;
    }

    /**
     * Returns a read-only snapshot of current remote queue entries.
     * Used by the management UI to show remote API waiters alongside local queue entries.
     */
    @Restricted(NoExternalUse.class)
    public List<RemoteQueueEntry> getCurrentRemoteQueueEntries() {
        synchronized (syncResources) {
            return Collections.unmodifiableList(new ArrayList<>(getRemoteQueueEntries()));
        }
    }

    /**
     * Adds a remote queue entry in priority-descending order (highest priority at front,
     * matching local pipeline queue ordering). Must be called under {@link #syncResources}.
     */
    @Restricted(NoExternalUse.class)
    public void queueRemote(@NonNull RemoteQueueEntry entry) {
        synchronized (syncResources) {
            List<RemoteQueueEntry> list = getRemoteQueueEntries();
            int insertAt;
            if (entry.getLockRequest().isInversePrecedence() && entry.getPriority() == 0) {
                // Same rule as queueContext(): with the default priority, inversePrecedence means "take the
                // first position". The flag travels on the wire and is kept on the request, but this queue
                // used to ignore it, so the very parameter that makes a local lock() jump the queue did
                // nothing once the request arrived over the bridge.
                insertAt = 0;
            } else {
                insertAt = list.size();
                for (int i = list.size() - 1; i >= 0; i--) {
                    if (list.get(i).getPriority() < entry.getPriority()) {
                        insertAt = i;
                    } else {
                        break;
                    }
                }
            }
            list.add(insertAt, entry);
            LOGGER.fine("Remote acquire queued: lockId=" + entry.getLockId() + " priority=" + entry.getPriority()
                    + " position=" + insertAt);

            // Same as queueContext(): if this entry has a timeout and its deadline is earlier than the
            // currently scheduled one, (re)schedule so it fires on time. Without this a remote request
            // computes a deadline that nothing ever wakes up to enforce, so timeoutForAllocateResource
            // stops being an upper bound on the wait - it only takes effect when a maintenance pass
            // happens to run for some other reason, such as the holder releasing.
            long deadline = entry.getTimeoutDeadlineMillis();
            if (deadline > 0 && (nextTimeoutDeadline == 0 || deadline < nextTimeoutDeadline)) {
                scheduleTimeoutAt(deadline);
            }
        }
    }

    /**
     * Removes a remote queue entry by lockId (called when the client cancels a QUEUED request
     * or when a release is received for a QUEUED record). Idempotent.
     * Must be called under {@link #syncResources}.
     */
    @Restricted(NoExternalUse.class)
    public void unqueueRemote(@NonNull String lockId) {
        synchronized (syncResources) {
            List<RemoteQueueEntry> list = getRemoteQueueEntries();
            list.removeIf(e -> lockId.equals(e.getLockId()));
        }
    }

    /**
     * Marks {@code resources} as remotely locked by {@code lockId}.
     * Equivalent to {@link #lock(List, Run, String)} but uses {@code setRemoteLockedBy()} instead
     * of {@code setBuild()} so that resources do not require an active Jenkins build.
     *
     * @return false if any resource is not free (defensive; caller should have pre-checked)
     */
    @Restricted(NoExternalUse.class)
    public boolean lockForRemote(@NonNull List<LockableResource> resources, @NonNull String lockId) {
        for (LockableResource r : resources) {
            if (!r.isFree()) {
                LOGGER.warning("lockForRemote: resource " + r.getName() + " is not free, lockId=" + lockId);
                return false;
            }
        }
        for (LockableResource r : resources) {
            r.unqueue();
            r.setRemoteLockedBy(lockId);
            audit("REMOTE", "ACQUIRED", r.getName(), lockId);
        }
        save();
        return true;
    }

    /**
     * Frees remotely locked resources and wakes any waiters (local or remote).
     * Equivalent to {@link #unlockResources(List, Run)} but for remote locks.
     */
    @Restricted(NoExternalUse.class)
    public void unlockRemoteResources(@NonNull List<String> resourceNames, @NonNull String lockId) {
        synchronized (syncResources) {
            for (String name : resourceNames) {
                LockableResource r = fromName(name);
                if (r != null && lockId.equals(r.getRemoteLockedBy())) {
                    r.setRemoteLockedBy(null);
                    audit("REMOTE", "RELEASED", name, lockId);
                }
            }
            while (proceedNextContext()) {
                // drain all newly satisfiable waiters
            }
            save();
        }
        scheduleQueueMaintenance();
    }

    // ---------------------------------------------------------------------------
    public static LockableResourcesManager get() {
        LockableResourcesManager mgr = GlobalConfiguration.all().get(LockableResourcesManager.class);
        if (mgr == null) {
            mgr = Jenkins.get().getDescriptorByType(LockableResourcesManager.class);
        }
        if (mgr == null) {
            throw new IllegalStateException("LockableResourcesManager is not registered");
        }
        return mgr;
    }

    // ---------------------------------------------------------------------------
    /**
     * Whether Jenkins has loaded the jobs, so the builds of queued requests can be resolved. Before
     * that, a build that can't be found is not loaded yet, not deleted.
     */
    private static boolean areJobsLoaded() {
        Jenkins j = Jenkins.getInstanceOrNull();
        return j == null || j.getInitLevel().compareTo(InitMilestone.JOB_LOADED) >= 0;
    }

    // ---------------------------------------------------------------------------
    /**
     * Trigger an immediate Queue re-evaluation so items waiting for lockable
     * resources are dispatched as soon as resources become available, instead of
     * waiting for the next 5-second timer tick.
     * <p>
     * Must be called <b>outside</b> {@code synchronized(syncResources)} to avoid
     * holding the plugin lock while Jenkins acquires the Queue lock.
     */
    public static void scheduleQueueMaintenance() {
        Jenkins j = Jenkins.getInstanceOrNull();
        if (j != null) {
            j.getQueue().scheduleMaintenance();
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * Refresh the queue to allow waiting jobs to re-evaluate available resources.
     * <p>
     * This method should be called after modifying labels or group membership on existing resources,
     * as these changes do not automatically trigger queue re-evaluation.
     * Call outside {@code synchronized(syncResources)}.
     * <p>
     * It performs the following actions:
     * <ol>
     *   <li>Invalidates the cached resource candidates</li>
     *   <li>Processes waiting pipeline job contexts</li>
     *   <li>Triggers Jenkins queue maintenance for freestyle jobs</li>
     * </ol>
     */
    public void refreshQueue() {
        // Invalidate cached candidates so waiting jobs re-evaluate with current labels
        cachedCandidates.invalidateAll();

        // Process waiting pipeline jobs (also handles timeouts)
        synchronized (syncResources) {
            while (proceedNextContext()) {
                // process as many contexts as possible
            }
        }

        // Notify Jenkins queue for freestyle jobs
        scheduleQueueMaintenance();
    }

    // ---------------------------------------------------------------------------
    /**
     * Checks for timed-out entries in the pipeline lock queue and fails them.
     * Called by {@link org.jenkins.plugins.lockableresources.queue.LockWaitTimeoutPeriodicWork}
     * as a safety net.
     */
    @Restricted(NoExternalUse.class)
    public void checkTimeouts() {
        synchronized (syncResources) {
            // proceedNextContext → getNextQueuedContext handles timeouts + rescheduling
            while (proceedNextContext()) {
                // process as many contexts as possible
            }
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * Schedules (or reschedules) the single timeout task to fire at the given
     * deadline. If {@code deadline} is {@link Long#MAX_VALUE} the current task
     * is cancelled and nothing new is scheduled.
     * Must be called while holding {@link #syncResources}.
     */
    private void scheduleTimeoutAt(long deadline) {
        // Cancel the current task — we will either replace it or clear it
        if (nextTimeoutTask != null) {
            nextTimeoutTask.cancel(false);
            nextTimeoutTask = null;
            nextTimeoutDeadline = 0;
        }

        if (deadline == Long.MAX_VALUE || deadline <= 0) {
            return;
        }

        nextTimeoutDeadline = deadline;
        // Small buffer so the deadline has definitely passed when we check
        long delayMs = Math.max(0, deadline - System.currentTimeMillis()) + 500L;
        LOGGER.fine("Scheduling timeout check in " + delayMs + "ms");
        nextTimeoutTask = Timer.get()
                .schedule(
                        () -> {
                            LOGGER.fine("Scheduled timeout check fired");
                            synchronized (syncResources) {
                                nextTimeoutDeadline = 0;
                                nextTimeoutTask = null;
                                while (proceedNextContext()) {
                                    // process as many contexts as possible
                                }
                            }
                        },
                        delayMs,
                        TimeUnit.MILLISECONDS);
    }

    // ---------------------------------------------------------------------------
    private AtomicBoolean getSavePending() {
        AtomicBoolean sp = savePending;
        if (sp == null) {
            synchronized (this) {
                sp = savePending;
                if (sp == null) {
                    savePending = sp = new AtomicBoolean(false);
                }
            }
        }
        return sp;
    }

    private ScheduledExecutorService getSaveExecutor() {
        ScheduledExecutorService se = saveExecutor;
        if (se == null) {
            synchronized (this) {
                se = saveExecutor;
                if (se == null) {
                    ScheduledThreadPoolExecutor stpe = new ScheduledThreadPoolExecutor(1, r -> {
                        Thread t = new Thread(r, "lockable-resources-async-save");
                        t.setDaemon(true);
                        return t;
                    });
                    // on shutdown() drop delayed saves that have not started yet; flushPendingSave()
                    // performs them synchronously instead.
                    stpe.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
                    saveExecutor = se = stpe;
                }
            }
        }
        return se;
    }

    @Override
    public void save() {
        if (enableSave == -1) {
            // read system property and cache it.
            enableSave = SystemProperties.getBoolean(Constants.SYSTEM_PROPERTY_DISABLE_SAVE) ? 0 : 1;
        }

        if (enableSave == 0) return; // saving is disabled

        if (BulkChange.contains(this)) return;

        if (asyncSaveEnabled && saveCoalesceMs > 0) {
            if (getSavePending().compareAndSet(false, true)) {
                try {
                    getSaveExecutor().schedule(this::doSave, saveCoalesceMs, TimeUnit.MILLISECONDS);
                } catch (RejectedExecutionException e) {
                    // executor already shut down (Jenkins is terminating): save synchronously
                    doSave();
                }
            }
        } else {
            doSave();
        }
    }

    private void doSave() {
        getSavePending().set(false);
        synchronized (syncResources) {
            resourceGroups = getResourceGroups();
            try {
                getConfigFile().write(this);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, "Failed to save " + getConfigFile(), e);
            }
        }
        SaveableListener.fireOnChange(this, getConfigFile());
    }

    // ---------------------------------------------------------------------------
    /**
     * Flush any pending async save during Jenkins shutdown so that lock state
     * is never lost on an orderly restart.
     */
    @Terminator
    public static void flushPendingSave() {
        LockableResourcesManager lrm = GlobalConfiguration.all().get(LockableResourcesManager.class);
        if (lrm == null) {
            return;
        }
        ScheduledExecutorService se = lrm.saveExecutor;
        if (se != null) {
            // Do not interrupt a save that is already running: an interrupt closes the file
            // channel and the write fails (ClosedChannelException), losing the state. shutdown()
            // only drops delayed saves that have not started yet (see getSaveExecutor()); those
            // are performed below because savePending is still true for them.
            se.shutdown();
            try {
                if (!se.awaitTermination(10, TimeUnit.SECONDS)) {
                    LOGGER.warning("Timed out waiting for the async save to finish during shutdown");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (lrm.savePending != null && lrm.savePending.compareAndSet(true, false)) {
            lrm.doSave();
            LOGGER.fine("Flushed pending async save during shutdown");
        }
    }

    // ---------------------------------------------------------------------------
    /** For testing purpose. */
    @Restricted(NoExternalUse.class)
    public LockableResource getFirst() {
        return this.getResources().get(0);
    }
}
