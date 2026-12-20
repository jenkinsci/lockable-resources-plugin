/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import groovy.lang.Binding;
import hudson.Extension;
import hudson.Util;
import hudson.console.ModelHyperlinkNote;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.model.Label;
import hudson.model.Queue;
import hudson.model.Queue.Item;
import hudson.model.Queue.Task;
import hudson.model.Run;
import hudson.model.User;
import hudson.model.labels.LabelAtom;
import hudson.tasks.Mailer.UserProperty;
import hudson.util.FormValidation;
import java.io.Serializable;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.security.stapler.StaplerAccessibleType;
import jenkins.util.SystemProperties;
import org.jenkins.plugins.lockableresources.remote.RemoteLockManager;
import org.jenkins.plugins.lockableresources.remote.RemoteLockRecord;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.scriptsecurity.sandbox.groovy.SecureGroovyScript;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.export.Exported;
import org.kohsuke.stapler.export.ExportedBean;
import org.kohsuke.stapler.interceptor.RequirePOST;

@ExportedBean(defaultVisibility = 999)
// Lets Stapler route /lockable-resources/resource/NAME/ (LockableResourcesRootAction.getResource) to the detail
// page; without it Jenkins' TypedFilter rejects the type, as it has no web methods of its own.
@StaplerAccessibleType
public class LockableResource extends AbstractDescribableImpl<LockableResource> implements Serializable {

    private static final Logger LOGGER = Logger.getLogger(LockableResource.class.getName());
    public static final int NOT_QUEUED = 0;
    private static final int QUEUE_TIMEOUT = 60;
    public static final String GROOVY_LABEL_MARKER = "groovy:";

    private final String name;
    private String description = "";
    /**
     * @deprecated use labelsAsList instead due performance.
     */
    @Deprecated
    private transient String labels = null;

    private List<String> labelsAsList = new ArrayList<>();

    private String group;

    /** @since TODO */
    @Exported
    public String getGroup() {
        return normalizeGroup(group);
    }

    /** @since TODO */
    @DataBoundSetter
    public void setGroup(@Nullable String group) {
        this.group = normalizeGroup(group);
    }

    /** @since TODO */
    public static String normalizeGroup(@Nullable String group) {
        String value = Util.fixEmptyAndTrim(group);
        return value == null ? ResourceGroup.DEFAULT_NAME : value;
    }

    private String reservedBy = null;
    private Date reservedTimestamp = null;
    private String note = "";

    /**
     * The reason why this resource is currently locked. Set via the lock() step's reason parameter.
     * Cleared when the resource is unlocked.
     */
    private String lockReason = "";

    /**
     * Why this resource is disabled, or {@code null} when it is enabled. A disabled resource is not
     * given to new lock requests (they wait as if it were busy), but a build that already holds it
     * keeps it. Similar to the offline cause of a Jenkins node.
     */
    @CheckForNull
    private String disabledCause = null;

    /**
     * {@code true} once {@link #setDisabledCause(String)} has been called on this object. Configuration
     * as Code only calls the setter when the YAML contains {@code disabledCause}, so a declared resource
     * without it keeps the runtime cause (see {@link LockableResourcesManager#setDeclaredResources}).
     * Not persisted.
     */
    private transient boolean disabledCauseConfigured = false;

    /**
     * Track that a currently reserved resource was originally reserved for someone else, or locked
     * for some other job, and explicitly taken away - e.g. for SUT post-mortem while a test job runs.
     * Currently this does not track "who" it was taken from nor intend to give it back - just for
     * bookkeeping and UI button naming. Cleared when the resource is unReserve'd.
     */
    private boolean stolen = false;

    /**
     * lockId of the remote holder that has acquired this resource via the remote API,
     * or {@code null} if no remote lock is held. Transient: not persisted, lost on restart.
     */
    private transient volatile String remoteLockedBy;

    /**
     * We can use arbitrary identifier in a temporary lock (e.g. a commit hash of built/tested
     * sources), and not overwhelm Jenkins with lots of "garbage" locks. Such locks will be
     * automatically removed when freed, if they were not explicitly declared in the Jenkins Configure
     * System page. If an originally ephemeral lock is later defined in configuration, it becomes a
     * usual persistent lock. If a "usual" lock definition is deleted while it is being held, it
     * becomes ephemeral and will disappear when freed.
     */
    private boolean ephemeral;

    /**
     * How many lock requests may hold this resource at the same time, like the executors of a node.
     * {@code null} stands for the default of one, so the configuration of a resource that keeps the
     * default stays as it was before this field existed.
     *
     * <p>For now the count is informational: lock allocation does not use it yet, and a lock still
     * takes the whole resource.
     */
    private Integer executors;

    private List<LockableResourceProperty> properties = new ArrayList<>();

    private long queueItemId = NOT_QUEUED;
    private String queueItemProject = null;
    private transient Run<?, ?> build = null;
    // Needed to make the state non-transient
    private String buildExternalizableId = null;
    private long queuingStarted = 0;

    /**
     * Share id of the current local hold, or {@code null} when the hold is not shared. Set by the
     * first holder of a {@code lock(shareId: ...)} block. Not configurable: no setter is exposed to
     * the configuration form, JCasC or {@code @DataBoundSetter}.
     */
    private String shareId = null;

    /**
     * One entry per active lock block holding this resource, in acquisition order, formatted as
     * {@code <buildExternalizableId>@<blockStartNodeId>} (see {@link #shareHolderEntry}). A plain
     * {@code lock()} block of a pipeline records its entry too (with no {@link #shareId}), so that a
     * nested {@code lock(shareId: ...)} of the same build can join it and the resource is freed only
     * when the last block ends. Empty when the resource is free or held without a lock block
     * (freestyle builds, reservations, holds of older versions). The build of the first entry is the
     * primary holder ({@link #buildExternalizableId}). Not configurable.
     *
     * <p>Guarded by {@link LockableResourcesManager#syncResources}: mutators are called under it, and
     * readers that iterate take it themselves.
     */
    private LinkedHashSet<String> shareHolders = new LinkedHashSet<>();

    /**
     * Access mode of the current hold ({@link LockMode#WRITE} or {@link LockMode#READ}), or
     * {@code null} when unlocked (or deserialized from an older version, which defaults to
     * {@link LockMode#WRITE} while locked). Not configurable.
     */
    @CheckForNull
    private LockMode access = null;

    /**
     * Executors held by each lock block of {@link #shareHolders}, for a resource with more than one
     * executor: holder entry to number of executors. A holder entry without a count holds the whole
     * resource. {@code null} when no block holds executors, so the configuration of other resources
     * stays as it was. Not configurable.
     *
     * <p>Guarded by {@link LockableResourcesManager#syncResources}, like {@link #shareHolders}.
     */
    private LinkedHashMap<String, Integer> executorHolds = null;

    /**
     * Epoch millis when a delayed release (lock step onReleaseDelay / onCancelDelay) frees this
     * resource, or 0 when no delayed release is pending. While set, the resource stays locked by the
     * build that held it, even when that build has finished. Persisted, so the delay survives a restart.
     */
    private long releaseAt = 0;

    private static final long serialVersionUID = 1L;

    private static final long SCRIPT_CACHE_TTL_MS =
            SystemProperties.getLong(Constants.SYSTEM_PROPERTY_SCRIPT_CACHE_TTL_MS, 30_000L);
    private static final long LABEL_CACHE_TTL_MS =
            SystemProperties.getLong(Constants.SYSTEM_PROPERTY_LABEL_CACHE_TTL_MS, 30_000L);

    /** Per-resource cache: Groovy script text -> (result, timestamp). */
    private transient volatile ConcurrentHashMap<String, CachedResult> scriptCache;
    /** Per-resource cache: label expression -> (result, timestamp). */
    private transient volatile ConcurrentHashMap<String, CachedResult> labelCache;

    private static final class CachedResult {
        final boolean value;
        final long timestamp;

        CachedResult(boolean value) {
            this.value = value;
            this.timestamp = System.currentTimeMillis();
        }

        boolean isExpired(long ttlMs) {
            return (System.currentTimeMillis() - timestamp) > ttlMs;
        }
    }

    private ConcurrentHashMap<String, CachedResult> getScriptCache() {
        ConcurrentHashMap<String, CachedResult> c = scriptCache;
        if (c == null) {
            synchronized (this) {
                c = scriptCache;
                if (c == null) {
                    scriptCache = c = new ConcurrentHashMap<>();
                }
            }
        }
        return c;
    }

    private ConcurrentHashMap<String, CachedResult> getLabelCache() {
        ConcurrentHashMap<String, CachedResult> c = labelCache;
        if (c == null) {
            synchronized (this) {
                c = labelCache;
                if (c == null) {
                    labelCache = c = new ConcurrentHashMap<>();
                }
            }
        }
        return c;
    }

    void invalidateCaches() {
        ConcurrentHashMap<String, CachedResult> sc = scriptCache;
        if (sc != null) sc.clear();
        ConcurrentHashMap<String, CachedResult> lc = labelCache;
        if (lc != null) lc.clear();
    }

    private transient boolean isNode = false;

    /**
     * Was used within the initial implementation of Pipeline functionality using {@link LockStep},
     * but became deprecated once several resources could be locked at once. See queuedContexts in
     * {@link LockableResourcesManager}.
     *
     * @deprecated Replaced with LockableResourcesManager.queuedContexts (since 1.11)
     */
    @Deprecated
    private List<StepContext> queuedContexts = new ArrayList<>();

    /**
     * @deprecated Use single-argument constructor instead (since 1.8)
     */
    @Deprecated
    @ExcludeFromJacocoGeneratedReport
    public LockableResource(String name, String description, String labels, String reservedBy, String note) {
        // todo throw exception, when the name is empty
        // todo check if the name contains only valid characters (no spaces, new lines ...)
        this.name = name;
        this.setDescription(description);
        this.setLabelsFromString(labels);
        this.setReservedBy(reservedBy);
        this.setNote(note);
    }

    @DataBoundConstructor
    public LockableResource(@CheckForNull String name) {
        this.name = Util.fixNull(name);
        // todo throw exception, when the name is empty
        // todo check if the name contains only valid characters (no spaces, new lines ...)
    }

    protected Object readResolve() {
        group = normalizeGroup(group);
        if (queuedContexts == null) { // this field was added after the initial version if this class
            queuedContexts = new ArrayList<>();
        }
        if (properties == null) {
            properties = new ArrayList<>();
        }
        if (shareHolders == null) { // added with shareId; absent in older XML
            shareHolders = new LinkedHashSet<>();
        }
        if (executors != null && executors <= 1) { // hand edited XML: one executor is the default
            executors = null;
        }
        this.repairLabels();
        return this;
    }

    private void repairLabels() {
        if (this.labels == null) {
            return;
        }

        LOGGER.fine("Repair labels for resource " + this);
        this.setLabelsFromString(this.labels);
        this.labels = null;
    }

    /**
     * @deprecated Replaced with LockableResourcesManager.queuedContexts (since 1.11)
     */
    @Deprecated
    @ExcludeFromJacocoGeneratedReport
    public List<StepContext> getQueuedContexts() {
        return this.queuedContexts;
    }

    public boolean isNodeResource() {
        return isNode;
    }

    public void setNodeResource(boolean b) {
        isNode = b;
    }

    @Exported
    public String getName() {
        return name;
    }

    @Exported
    public String getDescription() {
        return description;
    }

    @DataBoundSetter
    public void setDescription(@Nullable String description) {
        this.description = Util.fixNull(description);
    }

    @Exported
    public String getNote() {
        return this.note;
    }

    @DataBoundSetter
    public void setNote(@Nullable String note) {
        this.note = Util.fixNull(note);
    }

    /**
     * Returns the reason why this resource is currently locked.
     *
     * @return The lock reason, or empty string if not set.
     */
    @Exported
    public String getLockReason() {
        return this.lockReason;
    }

    /**
     * Sets the reason why this resource is being locked. This is typically set via the lock() step's
     * reason parameter and cleared when the resource is unlocked.
     *
     * @param lockReason The reason for locking, or null to clear.
     */
    public void setLockReason(@Nullable String lockReason) {
        this.lockReason = Util.fixNull(lockReason);
    }

    /**
     * Returns why this resource is disabled.
     *
     * @return The disabled cause, or {@code null} when the resource is enabled.
     */
    @Exported
    @CheckForNull
    public String getDisabledCause() {
        return this.disabledCause;
    }

    /**
     * Disables or enables this resource. This only changes the field. Use {@link
     * LockableResourcesManager#setDisabledCause(LockableResource, String)} to also let waiting
     * builds take the resource once it is enabled again.
     *
     * @param disabledCause Why the resource is disabled, or {@code null} (or blank) to enable it.
     */
    @DataBoundSetter
    public void setDisabledCause(@CheckForNull String disabledCause) {
        this.disabledCause = Util.fixEmptyAndTrim(disabledCause);
        this.disabledCauseConfigured = true;
    }

    /**
     * Returns {@code true} when {@link #setDisabledCause(String)} has been called on this object, even
     * with an empty value. Used to tell an omitted {@code disabledCause} in a declared resource from an
     * explicit empty one.
     */
    boolean isDisabledCauseConfigured() {
        return this.disabledCauseConfigured;
    }

    /** Return true when the resource is disabled and must not be given to new lock requests. */
    @Exported
    public boolean isDisabled() {
        return this.disabledCause != null;
    }

    @DataBoundSetter
    public void setEphemeral(boolean ephemeral) {
        this.ephemeral = ephemeral;
    }

    @Exported
    public boolean isEphemeral() {
        return ephemeral;
    }

    /**
     * Number of executors of this resource: how many lock requests may hold it at the same time. A
     * resource has one executor unless configured otherwise.
     *
     * <p>For now the count is informational: lock allocation does not use it yet, and a lock still
     * takes the whole resource.
     *
     * @since TODO
     */
    @Exported
    public int getExecutors() {
        return executors == null ? 1 : executors;
    }

    /**
     * Sets the number of executors of this resource.
     *
     * <p>For now the count is informational: lock allocation does not use it yet, and a lock still
     * takes the whole resource.
     *
     * @param executors at least one
     * @throws IllegalArgumentException when {@code executors} is less than one
     * @since TODO
     */
    @DataBoundSetter
    public void setExecutors(int executors) {
        if (executors < 1) {
            throw new IllegalArgumentException(Messages.error_invalidExecutors(name, executors));
        }
        this.executors = executors == 1 ? null : executors;
    }

    /**
     * Use getLabelsAsList instead todo This function is marked as deprecated but it is still used in
     * tests and jelly (config) files.
     */
    @Deprecated
    @Exported
    public String getLabels() {
        return getLabelsAsString();
    }

    /**
     * Returns the labels as a single space-separated string.
     *
     * <p>This is the non-deprecated replacement for {@link #getLabels()}.
     */
    @Restricted(NoExternalUse.class)
    public String getLabelsAsString() {
        if (this.labelsAsList == null) {
            return "";
        }
        return String.join(" ", this.labelsAsList);
    }

    /**
     * @deprecated no equivalent at the time. todo It shall be created new one function
     *     selLabelsAsList() and use that one. But it must be checked and changed all config.jelly
     *     files and this might takes more time as expected. That the reason why a deprecated
     *     function/property is still data-bound-setter
     */
    // @Deprecated can not be used, because of JCaC
    @DataBoundSetter
    public void setLabels(@Nullable String labels) {
        setLabelsFromString(labels);
    }

    /**
     * Sets labels from a space-separated string.
     *
     * <p>This is the non-deprecated replacement for {@link #setLabels(String)}.
     */
    @Restricted(NoExternalUse.class)
    public void setLabelsFromString(@Nullable String labels) {
        labels = Util.fixNull(labels);
        // todo use label parser from Jenkins.Label to allow the same syntax
        this.labelsAsList = new ArrayList<>();
        for (String label : labels.split("\\s+")) {
            if (label == null || label.isEmpty()) {
                continue;
            }
            this.labelsAsList.add(label);
        }
        invalidateCaches();
    }

    /**
     * Get labels of this resource
     *
     * @return List of assigned labels.
     */
    @Exported
    public List<String> getLabelsAsList() {
        return this.labelsAsList;
    }

    /**
     * Checks if the resource has label *labelToFind*
     *
     * @param labelToFind Label to find.
     * @return {@code true} if this resource contains the label.
     */
    @Restricted(NoExternalUse.class)
    public boolean hasLabel(@CheckForNull String labelToFind) {
        return this.labelsContain(labelToFind);
    }

    // ----------------------------------------------------------------------------
    /**
     * @deprecated Use isValidLabel(String candidate)
     */
    @Deprecated
    @ExcludeFromJacocoGeneratedReport
    public boolean isValidLabel(String candidate, Map<String, Object> params) {
        return isValidLabel(candidate);
    }

    // ----------------------------------------------------------------------------
    /** Check if the given *candidate* label is valid or not.
     * candidate may be one label or Label expression (see also
     * https://www.jenkins.io/doc/pipeline/steps/workflow-durable-task-step/#node-allocate-node).
     * Valid means that the resource contains the label or the Label-expression matched.
     */
    public boolean isValidLabel(@Nullable String candidate) {
        candidate = Util.fixEmptyAndTrim(Util.fixNull(candidate));
        if (candidate == null) {
            return false;
        }

        if (labelsContain(candidate)) {
            return true;
        }

        if (LABEL_CACHE_TTL_MS > 0) {
            ConcurrentHashMap<String, CachedResult> cache = getLabelCache();
            CachedResult cached = cache.get(candidate);
            if (cached != null && !cached.isExpired(LABEL_CACHE_TTL_MS)) {
                return cached.value;
            }
            boolean result = evaluateLabelExpression(candidate);
            cache.put(candidate, new CachedResult(result));
            return result;
        }
        return evaluateLabelExpression(candidate);
    }

    private boolean evaluateLabelExpression(@NonNull String candidate) {
        final Label labelExpression = Label.parseExpression(candidate);
        Set<LabelAtom> atomLabels = new HashSet<>();
        for (String label : this.getLabelsAsList()) {
            atomLabels.add(new LabelAtom(label));
        }
        return labelExpression.matches(atomLabels);
    }

    // ----------------------------------------------------------------------------
    /**
     * Checks if the resource contain label *candidate*.
     *
     * @param candidate Labels to find.
     * @return {@code true} if resource contains label *candidate*
     */
    private boolean labelsContain(String candidate) {
        return this.getLabelsAsList().contains(candidate);
    }

    @Exported
    public List<LockableResourceProperty> getProperties() {
        return properties;
    }

    @DataBoundSetter
    public void setProperties(@Nullable List<LockableResourceProperty> properties) {
        this.properties = (properties == null ? new ArrayList<>() : properties);
    }

    /**
     * Checks if the script matches the requirement.
     *
     * @param script Script to be executed
     * @param params Extra script parameters
     * @return {@code true} if the script returns true (resource matches).
     * @throws ExecutionException Script execution failed (e.g. due to the missing permissions).
     *     Carries info in the cause
     */
    @Restricted(NoExternalUse.class)
    public boolean scriptMatches(@NonNull SecureGroovyScript script, @CheckForNull Map<String, Object> params)
            throws ExecutionException {
        if (SCRIPT_CACHE_TTL_MS > 0) {
            String cacheKey = buildScriptCacheKey(script.getScript(), params);
            ConcurrentHashMap<String, CachedResult> cache = getScriptCache();
            CachedResult cached = cache.get(cacheKey);
            if (cached != null && !cached.isExpired(SCRIPT_CACHE_TTL_MS)) {
                return cached.value;
            }
            boolean result = evaluateScript(script, params);
            cache.put(cacheKey, new CachedResult(result));
            return result;
        }
        return evaluateScript(script, params);
    }

    /**
     * Builds the per-resource script-cache key.
     *
     * <p>The cached match result depends not only on the script text but also on the build
     * parameters bound into the script's execution (for example a {@code TARGET_ENVIRONMENT}
     * parameter referenced by the script). Different jobs commonly share an identical match script
     * and differ only by their parameters, so the parameters must form part of the key. Keying on
     * the script text alone causes the first build's result to be reused for every other build,
     * making them all resolve to the same resource and serialise behind it.
     *
     * @param scriptText the Groovy match script text
     * @param params the parameter bindings supplied to the script (may be {@code null})
     * <p>Each part is written with its length in front, so a parameter value that contains the
     * separator text (for example {@code "b c=d"}) cannot produce the same key as other bindings.
     *
     * @return a key combining the script text with a deterministic encoding of the parameters
     */
    static String buildScriptCacheKey(String scriptText, @CheckForNull Map<String, Object> params) {
        StringBuilder sb = new StringBuilder();
        appendKeyPart(sb, scriptText);
        if (params != null) {
            // Sort by key for a deterministic, order-independent encoding.
            for (Map.Entry<String, Object> entry : new TreeMap<>(params).entrySet()) {
                appendKeyPart(sb, entry.getKey());
                Object value = entry.getValue();
                appendKeyPart(sb, value == null ? null : value.toString());
            }
        }
        return sb.toString();
    }

    private static void appendKeyPart(StringBuilder sb, @CheckForNull String part) {
        if (part == null) {
            // A null value must not match the text "null".
            sb.append("-1:");
        } else {
            sb.append(part.length()).append(':').append(part);
        }
    }

    private boolean evaluateScript(@NonNull SecureGroovyScript script, @CheckForNull Map<String, Object> params)
            throws ExecutionException {
        Binding binding = new Binding(params);
        binding.setVariable("resourceName", name);
        binding.setVariable("resourceDescription", description);
        binding.setVariable("resourceLabels", this.getLabelsAsList());
        binding.setVariable("resourceNote", note);
        binding.setVariable("resourceLockReason", lockReason);
        try {
            Object result = script.evaluate(Jenkins.get().getPluginManager().uberClassLoader, binding, null);
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.fine("Checked resource "
                        + name
                        + " for "
                        + script.getScript()
                        + " with "
                        + binding
                        + " -> "
                        + result);
            }
            return (Boolean) result;
        } catch (Exception e) {
            throw new ExecutionException(
                    "Cannot get boolean result out of groovy expression. See system log for more info", e);
        }
    }

    @Exported
    public Date getReservedTimestamp() {
        return reservedTimestamp == null ? null : new Date(reservedTimestamp.getTime());
    }

    @DataBoundSetter
    public void setReservedTimestamp(@Nullable final Date reservedTimestamp) {
        this.reservedTimestamp = reservedTimestamp == null ? null : new Date(reservedTimestamp.getTime());
    }

    @Exported
    public String getReservedBy() {
        return reservedBy;
    }

    /** Return true when resource is free. False otherwise */
    @Exported
    public boolean isFree() {
        return (!this.isLocked() && !this.isReserved() && !this.isQueued());
    }

    @Exported
    public boolean isReserved() {
        return reservedBy != null;
    }

    @Restricted(NoExternalUse.class)
    @CheckForNull
    public static String getUserName() {
        User current = User.current();
        if (current != null) {
            return current.getFullName();
        } else {
            return null;
        }
    }

    /**
     * Function check if the resources is reserved by currently logged user
     *
     * @return true when reserved by current user, false otherwise.
     */
    @Restricted(NoExternalUse.class) // called by jelly
    public boolean isReservedByCurrentUser() {
        return (this.reservedBy != null && Objects.equals(getUserName(), this.reservedBy));
    }

    @Exported
    public String getReservedByEmail() {
        if (isReserved()) {
            try {
                UserProperty email = null;
                User user = Jenkins.get().getUser(reservedBy);
                if (user != null) email = user.getProperty(UserProperty.class);
                if (email != null) return email.getAddress();
            } catch (Exception e) {
                LOGGER.fine(() -> "Failed to look up email for reservedBy='" + reservedBy + "': " + e.getMessage());
                LOGGER.log(
                        Level.FINEST,
                        "Full stack trace for email lookup failure for reservedBy='" + reservedBy + "'",
                        e);
            }
        }
        return null;
    }

    public boolean isQueued() {
        this.validateQueuingTimeout();
        return queueItemId != NOT_QUEUED;
    }

    // returns True if queued by any other task than the given one
    public boolean isQueued(long taskId) {
        this.validateQueuingTimeout();
        return queueItemId != NOT_QUEUED && queueItemId != taskId;
    }

    public boolean isQueuedByTask(long taskId) {
        this.validateQueuingTimeout();
        return queueItemId == taskId;
    }

    public void unqueue() {
        queueItemId = NOT_QUEUED;
        queueItemProject = null;
        queuingStarted = 0;
    }

    @Exported
    public boolean isLocked() {
        // a pending delayed release keeps the resource locked even when its build has been deleted
        return getBuild() != null || remoteLockedBy != null || isReleaseDelayed();
    }

    /**
     * Returns the current {@link LockMode} access level if this resource is locked, or {@code null}
     * when unlocked. Legacy holds without an explicit mode default to {@link LockMode#WRITE}.
     */
    @CheckForNull
    @Exported
    public LockMode getAccess() {
        if (!isLocked()) {
            return null;
        }
        if (remoteLockedBy != null) {
            return LockMode.WRITE;
        }
        return LockMode.defaultIfNull(access);
    }

    /** Returns {@code true} when this resource is currently held in {@link LockMode#WRITE} mode. */
    @Exported
    public boolean isWriteLocked() {
        return isLocked() && getAccess() == LockMode.WRITE;
    }

    /** Returns {@code true} when this resource is currently held in {@link LockMode#READ} mode. */
    @Exported
    public boolean isReadLocked() {
        return isLocked() && getAccess() == LockMode.READ;
    }

    /**
     * Returns the number of distinct builds currently holding a {@link LockMode#READ} lock on this
     * resource, or {@code 0} when not read-locked.
     */
    @Exported
    public int getReadHolderCount() {
        if (!isReadLocked()) {
            return 0;
        }
        int count = getShareHolderBuilds().size();
        return count > 0 ? count : 1;
    }

    /** Return true when the lock is held only until its release delay is over. */
    @Exported
    public boolean isReleaseDelayed() {
        return releaseAt > 0;
    }

    /**
     * Returns when the pending delayed release frees this resource.
     *
     * @return the release time, or null when no delayed release is pending.
     */
    @CheckForNull
    @Exported
    public Date getReleaseDelayedUntil() {
        return releaseAt > 0 ? new Date(releaseAt) : null;
    }

    /** Id of the build holding the lock, also when that build no longer exists. */
    @CheckForNull
    @Restricted(NoExternalUse.class)
    public String getBuildExternalizableId() {
        return buildExternalizableId;
    }

    @Restricted(NoExternalUse.class)
    public long getReleaseAt() {
        return releaseAt;
    }

    @Restricted(NoExternalUse.class)
    public void setReleaseAt(long releaseAt) {
        this.releaseAt = Math.max(0, releaseAt);
    }

    public String getRemoteLockedBy() {
        return remoteLockedBy;
    }

    /**
     * Returns the clientId of the remote holder, or {@code null} if the record is
     * not found (e.g. after a Jenkins restart) or the caller did not provide one.
     */
    @CheckForNull
    public String getRemoteLockClientId() {
        RemoteLockRecord record = getRemoteLockRecord();
        return record != null ? record.getClientId() : null;
    }

    /**
     * Returns the full {@link RemoteLockRecord} for the active remote lock, or {@code null}
     * if the resource is not remotely locked or the record is no longer available.
     * Used by the Jelly table to display lock details in the heldBy column.
     */
    @CheckForNull
    public RemoteLockRecord getRemoteLockRecord() {
        // The lock cause is also rendered outside a running Jenkins (plain unit tests, deserialized
        // resources), so resolve the manager defensively rather than through Jenkins.get().
        if (remoteLockedBy == null || Jenkins.getInstanceOrNull() == null) {
            return null;
        }
        return RemoteLockManager.get().find(remoteLockedBy);
    }

    public void setRemoteLockedBy(String lockId) {
        String previous = this.remoteLockedBy;
        this.remoteLockedBy = lockId;
        holderChanged(previous, lockId);
    }

    /**
     * State of the resource, in the order the resources page uses: reserved, locked, queued, disabled,
     * otherwise free.
     */
    @NonNull
    @Exported
    public State getState() {
        if (isReserved()) {
            return State.RESERVED;
        }
        if (isLocked()) {
            return State.LOCKED;
        }
        if (isQueued()) {
            return State.QUEUED;
        }
        if (isDisabled()) {
            return State.DISABLED;
        }
        return State.FREE;
    }

    /**
     * Who holds the lock on this resource: a build or a remote client.
     *
     * @return the holder, or null when the resource is not locked
     */
    @CheckForNull
    @Exported
    public LockHolder getLockedBy() {
        if (remoteLockedBy != null) {
            RemoteLockRecord record = getRemoteLockRecord();
            String clientId = record == null ? null : record.getClientId();
            long acquiredAt = record == null ? 0L : record.getAcquiredAt();
            return new LockHolder(true, null, null, clientId, acquiredAt > 0 ? acquiredAt : null);
        }
        if (!isLocked()) {
            return null;
        }
        Run<?, ?> lockBuild = getBuild();
        Date since = getReservedTimestamp();
        return new LockHolder(
                false,
                lockBuild != null ? lockBuild.getFullDisplayName() : buildExternalizableId,
                lockBuild != null ? lockBuild.getUrl() : null,
                null,
                since != null ? since.getTime() : null);
    }

    /** Lock statistics of this resource since the plugin started. */
    @NonNull
    @Exported
    public LockStatistics getStats() {
        LockStatisticsRecorder recorder = LockStatisticsRecorder.current();
        return recorder != null ? recorder.get(name) : new LockStatistics(0, 0, 0, 0, 0, 0);
    }

    /** Records the start and end of holds for {@link #getStats()}. */
    private void holderChanged(@CheckForNull String previousHolder, @CheckForNull String newHolder) {
        if (Objects.equals(previousHolder, newHolder)) {
            return;
        }
        LockStatisticsRecorder recorder = LockStatisticsRecorder.current();
        if (recorder == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (previousHolder != null) {
            recorder.released(name, now);
        }
        if (newHolder != null) {
            recorder.acquired(name, now);
        }
    }

    /**
     * Resolve the lock cause for this resource. It can be reserved or locked.
     * The timestamp uses a fixed ISO-like pattern (yyyy-MM-dd'T'HH:mm:ssZ) with the JVM default time zone
     * and {@code en_US} locale, so the output is stable across locales and comparable across controllers.
     *
     * @return the lock cause or null if not locked
     */
    @CheckForNull
    @Exported
    public String getLockCause() {
        final DateFormat format = createTimestampFormat();
        final String timestamp = (reservedTimestamp == null ? "<unknown>" : format.format(reservedTimestamp));
        if (isReserved()) {
            return String.format("[%s] is reserved by %s at %s", name, reservedBy, timestamp);
        }
        if (remoteLockedBy != null) {
            // A remote lock has no build and no reservedTimestamp; both live on the remote lock record.
            RemoteLockRecord record = getRemoteLockRecord();
            return String.format("[%s] is locked by %s at %s", name, remoteHolder(record), remoteSince(record, format));
        }
        if (isLocked()) {
            if (isReadLocked()) {
                int count = getReadHolderCount();
                if (count > 1) {
                    return String.format(
                            "[%s] is read-locked by %d builds (including %s) at %s",
                            name, count, buildExternalizableId, timestamp);
                }
                return String.format("[%s] is read-locked by %s at %s", name, buildExternalizableId, timestamp);
            }
            return String.format("[%s] is locked by %s at %s", name, buildExternalizableId, timestamp);
        }
        return null;
    }

    /** Holder of the current remote lock: the client id when known, otherwise the lock id. */
    @NonNull
    private String remoteHolder(@CheckForNull RemoteLockRecord record) {
        String clientId = record == null ? null : record.getClientId();
        return clientId != null ? "remote client " + clientId : "remote lockId " + remoteLockedBy;
    }

    /** When the current remote lock was acquired, or {@code <unknown>} if the record is gone. */
    @NonNull
    private static String remoteSince(@CheckForNull RemoteLockRecord record, @NonNull DateFormat format) {
        long acquiredAt = record == null ? 0L : record.getAcquiredAt();
        return acquiredAt <= 0 ? "<unknown>" : format.format(new Date(acquiredAt));
    }

    /**
     * Create a new {@link SimpleDateFormat} instance for timestamp formatting.
     * {@link SimpleDateFormat} is not thread-safe, so each caller must create its own instance.
     * The format uses an ISO-like pattern with time zone and a fixed {@code en_US} locale
     * so that log lines from different controllers or agents are comparable.
     */
    @NonNull
    public static DateFormat createTimestampFormat() {
        return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US);
    }

    /**
     * Resolve the lock detailed cause for this resource.
     * Note: this function is used in lock() step and not in the UI. Therefore
     *       moving text into localization files does not make really sense.
     *
     * @return the lock cause or null if not locked
     */
    @CheckForNull
    @Restricted(NoExternalUse.class)
    public String getLockCauseDetail() {
        final DateFormat format = createTimestampFormat();
        Date since = this.getReservedTimestamp();
        final String timestamp = (since == null ? "<unknown>" : format.format(since));

        if (this.isReserved()) {
            try {
                User user = Jenkins.get().getUser(reservedBy);
                String userText = user == null ? reservedBy : ModelHyperlinkNote.encodeTo(user);
                return String.format("The resource [%s] is reserved by %s since %s.", name, userText, timestamp);
            } catch (Exception e) {
                LOGGER.fine(() -> "Failed to look up user for reservedBy='" + reservedBy + "': " + e.getMessage());
                LOGGER.log(
                        Level.FINEST,
                        "Full stack trace for user lookup failure for reservedBy='" + reservedBy + "'",
                        e);
                return String.format(
                        "The resource [%s] is reserved by %s (user lookup failed) since %s.",
                        name, reservedBy, timestamp);
            }
        }
        if (this.isLocked()) {
            Run<?, ?> lockBuild = getBuild();
            if (isReleaseDelayed()) {
                String holder = lockBuild != null
                        ? lockBuild.getFullDisplayName() + " " + ModelHyperlinkNote.encodeTo(lockBuild)
                        : buildExternalizableId;
                return String.format(
                        "The resource [%s] is locked by build %s until its release delay is over at %s.",
                        name, holder, format.format(new Date(releaseAt)));
            }
            if (isHeldByExecutors()) {
                return String.format(
                        "The resource [%s] has %d of its %d executors in use by %s.",
                        name, getExecutorsInUse(), getExecutors(), String.join(", ", getShareHolderBuilds()));
            }
            if (lockBuild != null) {
                if (isReadLocked()) {
                    int count = getReadHolderCount();
                    String holderText = lockBuild.getFullDisplayName() + " " + ModelHyperlinkNote.encodeTo(lockBuild);
                    if (count > 1) {
                        return String.format(
                                "The resource [%s] is read-locked by %d builds (including %s) since %s.",
                                name, count, holderText, timestamp);
                    }
                    return String.format(
                            "The resource [%s] is read-locked by build %s since %s.", name, holderText, timestamp);
                }
                return String.format(
                        "The resource [%s] is locked by build %s since %s.",
                        name, lockBuild.getFullDisplayName() + " " + ModelHyperlinkNote.encodeTo(lockBuild), timestamp);
            }
            if (remoteLockedBy != null) {
                // Shown to a locally waiting job, so name the holder rather than the opaque lock id.
                // The lock id is kept as well: it is what correlates this wait with the remote server's logs.
                RemoteLockRecord record = getRemoteLockRecord();
                return String.format(
                        "The resource [%s] is locked by %s (lockId %s) since %s.",
                        name, remoteHolder(record), remoteLockedBy, remoteSince(record, format));
            }
        }
        if (this.isDisabled()) {
            return String.format("The resource [%s] is disabled: %s", name, disabledCause);
        }
        return null;
    }

    public Run<?, ?> getBuild() {
        if (build == null && buildExternalizableId != null) {
            build = Run.fromExternalizableId(buildExternalizableId);
        }
        return build;
    }

    // ---------------------------------------------------------------------------
    @Exported
    public String getBuildName() {
        if (getBuild() != null) return getBuild().getFullDisplayName();
        else return null;
    }

    // ---------------------------------------------------------------------------
    public void setBuild(@Nullable Run<?, ?> lockedBy) {

        String previousHolder = this.buildExternalizableId;
        this.build = lockedBy;
        // a new lock, or any unlock (release, reset, UI), ends a pending delayed release
        this.releaseAt = 0;

        if (lockedBy != null) {
            this.buildExternalizableId = lockedBy.getExternalizableId();
            setReservedTimestamp(new Date());
        } else {
            this.buildExternalizableId = null;
            setReservedTimestamp(null);
        }
        // A new (or no) holder replaces any share of the previous hold.
        clearShare();
        if (lockedBy != null) {
            this.access = LockMode.WRITE;
        }
        holderChanged(previousHolder, this.buildExternalizableId);
    }

    // ---------------------------------------------------------------------------
    // Shared holds (lock(shareId: ...)). All mutators are expected to be called while holding
    // LockableResourcesManager.syncResources.

    /** Builds a holder entry for one lock block: {@code <buildExternalizableId>@<blockStartNodeId>}. */
    @NonNull
    @Restricted(NoExternalUse.class)
    public static String shareHolderEntry(@NonNull String buildExternalizableId, @NonNull String blockStartNodeId) {
        return buildExternalizableId + "@" + blockStartNodeId;
    }

    /** Extracts the build externalizable id from a holder entry. */
    @NonNull
    @Restricted(NoExternalUse.class)
    public static String buildIdOfShareHolderEntry(@NonNull String entry) {
        // Job names cannot contain '@', so the last '@' separates the node id.
        int at = entry.lastIndexOf('@');
        return at < 0 ? entry : entry.substring(0, at);
    }

    /** Share id of the current hold, or {@code null} when it is not shared. */
    @Exported
    @CheckForNull
    public String getShareId() {
        synchronized (LockableResourcesManager.syncResources) {
            return shareId;
        }
    }

    /** Distinct externalizable ids of the builds holding this resource, primary holder first. */
    @Exported
    @NonNull
    public List<String> getShareHolderBuilds() {
        List<String> builds = new ArrayList<>();
        // also called without the lock (REST export, UI), while a release may change the set
        synchronized (LockableResourcesManager.syncResources) {
            for (String entry : shareHolders) {
                String id = buildIdOfShareHolderEntry(entry);
                if (!builds.contains(id)) {
                    builds.add(id);
                }
            }
        }
        return builds;
    }

    /**
     * Builds holding this resource besides the primary holder, as externalizable ids, in acquisition
     * order. Empty when the hold is not shared with another build.
     */
    @NonNull
    @Restricted(NoExternalUse.class)
    public List<String> getOtherShareHolderBuilds() {
        synchronized (LockableResourcesManager.syncResources) {
            List<String> others = getShareHolderBuilds();
            others.remove(buildExternalizableId);
            return others;
        }
    }

    /**
     * The builds of {@link #getOtherShareHolderBuilds()} that still exist and that the current user may
     * see, for the resources page.
     */
    @NonNull
    @Restricted(NoExternalUse.class)
    public List<Run<?, ?>> getVisibleOtherShareHolderRuns() {
        List<Run<?, ?>> runs = new ArrayList<>();
        for (String id : getOtherShareHolderBuilds()) {
            // resolved with the current user's permissions: null when deleted or not readable
            Run<?, ?> run;
            try {
                run = Run.fromExternalizableId(id);
            } catch (IllegalArgumentException | org.springframework.security.access.AccessDeniedException e) {
                run = null; // malformed id, or the job is discoverable but not readable
            }
            if (run != null) {
                runs.add(run);
            }
        }
        return runs;
    }

    /** Snapshot of the holder entries, in acquisition order. */
    @NonNull
    @Restricted(NoExternalUse.class)
    public List<String> getShareHolders() {
        synchronized (LockableResourcesManager.syncResources) {
            return Collections.unmodifiableList(new ArrayList<>(shareHolders));
        }
    }

    @Restricted(NoExternalUse.class)
    public boolean hasShareHolders() {
        synchronized (LockableResourcesManager.syncResources) {
            return !shareHolders.isEmpty();
        }
    }

    @Restricted(NoExternalUse.class)
    public boolean hasShareHolder(@NonNull String entry) {
        synchronized (LockableResourcesManager.syncResources) {
            return shareHolders.contains(entry);
        }
    }

    /** True when at least one entry of the given build holds this resource. */
    @Restricted(NoExternalUse.class)
    public boolean isShareHolderBuild(@NonNull String buildExternalizableId) {
        synchronized (LockableResourcesManager.syncResources) {
            for (String entry : shareHolders) {
                if (buildIdOfShareHolderEntry(entry).equals(buildExternalizableId)) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Starts a hold by its first lock block: sets the primary build, the share id (may be {@code
     * null} for a plain hold that the same build may re-enter) and the first holder entry.
     */
    @Restricted(NoExternalUse.class)
    public void startShare(@NonNull Run<?, ?> build, @CheckForNull String shareId, @NonNull String entry) {
        setBuild(build);
        this.shareId = Util.fixEmptyAndTrim(shareId);
        this.shareHolders.add(entry);
    }

    /**
     * Acquires this resource in {@link LockMode#READ} mode for {@code build} under {@code entry}.
     * If the resource is not yet locked, this build becomes the primary holder with
     * {@link LockMode#READ}. If the resource is already read-locked, {@code entry} is added to the
     * active holder set without disturbing the existing primary holder. Must be called under
     * {@link LockableResourcesManager#syncResources}.
     */
    @Restricted(NoExternalUse.class)
    public void acquireRead(@NonNull Run<?, ?> build, @NonNull String entry) {
        if (!isLocked()) {
            setBuild(build);
            this.access = LockMode.READ;
            this.shareHolders.add(entry);
        } else {
            this.access = LockMode.READ;
            this.shareHolders.add(entry);
        }
    }

    /**
     * Adds the entry of a lock block joining the current hold.
     *
     * @return {@code false} if the entry was already present
     */
    @Restricted(NoExternalUse.class)
    public boolean addShareHolder(@NonNull String entry) {
        return shareHolders.add(entry);
    }

    /**
     * Removes the entry of one lock block. If the primary build no longer holds any entry, the build
     * of the oldest remaining entry becomes primary.
     *
     * @return {@code true} if the entry was present
     */
    @Restricted(NoExternalUse.class)
    public boolean removeShareHolder(@NonNull String entry) {
        boolean removed = shareHolders.remove(entry);
        removeExecutorHold(entry);
        if (removed) {
            promotePrimaryHolder();
        }
        return removed;
    }

    /**
     * Removes all entries of a build (hard kill, deletion).
     *
     * @return {@code true} if at least one entry was removed
     */
    @Restricted(NoExternalUse.class)
    public boolean removeShareHoldersOfBuild(@NonNull String buildExternalizableId) {
        boolean removed = false;
        for (Iterator<String> it = shareHolders.iterator(); it.hasNext(); ) {
            String entry = it.next();
            if (buildIdOfShareHolderEntry(entry).equals(buildExternalizableId)) {
                it.remove();
                removeExecutorHold(entry);
                removed = true;
            }
        }
        if (removed) {
            promotePrimaryHolder();
        }
        return removed;
    }

    /**
     * Keeps the primary build in line with the holder entries: when the primary build has no entry
     * left and others remain, the build of the oldest remaining entry becomes primary. Does nothing
     * when the set is empty; freeing the resource is the caller's job.
     */
    private void promotePrimaryHolder() {
        if (shareHolders.isEmpty() || (buildExternalizableId != null && isShareHolderBuild(buildExternalizableId))) {
            return;
        }
        String newPrimary = buildIdOfShareHolderEntry(shareHolders.iterator().next());
        LOGGER.fine("Resource " + name + ": primary holder " + buildExternalizableId + " left, " + newPrimary
                + " becomes primary");
        this.buildExternalizableId = newPrimary;
        this.build = null; // resolved lazily by getBuild()
        invalidateCaches();
    }

    /** Clears the share id, access mode, and all holder entries. */
    @Restricted(NoExternalUse.class)
    public void clearShare() {
        this.shareId = null;
        this.access = null;
        this.shareHolders.clear();
        this.executorHolds = null;
    }

    // ---------------------------------------------------------------------------
    // Executor holds (a resource with more than one executor). All mutators are expected to be called
    // while holding LockableResourcesManager.syncResources.

    /**
     * Starts a hold of {@code count} executors by the first lock block. Like {@link #startShare} for a
     * plain hold, and records the executor count of the block.
     */
    @Restricted(NoExternalUse.class)
    public void startExecutorHold(@NonNull Run<?, ?> build, @NonNull String entry, int count) {
        startShare(build, null, entry);
        putExecutorHold(entry, count);
    }

    /**
     * Adds a lock block that holds {@code count} executors of the current hold.
     *
     * @return {@code false} if the entry was already present
     */
    @Restricted(NoExternalUse.class)
    public boolean addExecutorHold(@NonNull String entry, int count) {
        if (!addShareHolder(entry)) {
            return false;
        }
        putExecutorHold(entry, count);
        return true;
    }

    private void putExecutorHold(@NonNull String entry, int count) {
        if (executorHolds == null) {
            executorHolds = new LinkedHashMap<>();
        }
        executorHolds.put(entry, Math.max(1, count));
    }

    private void removeExecutorHold(@NonNull String entry) {
        if (executorHolds != null) {
            executorHolds.remove(entry);
            if (executorHolds.isEmpty()) {
                executorHolds = null;
            }
        }
    }

    /**
     * Number of executors the lock block with {@code entry} holds, or 0 when it holds none of them
     * separately (no hold, or a hold of the whole resource).
     */
    @Restricted(NoExternalUse.class)
    public int getExecutorHold(@NonNull String entry) {
        synchronized (LockableResourcesManager.syncResources) {
            Integer count = executorHolds == null ? null : executorHolds.get(entry);
            return count == null ? 0 : count;
        }
    }

    /**
     * True when the resource is held only by lock blocks that each hold some of its executors, so
     * another block may take the executors that are left.
     */
    @Restricted(NoExternalUse.class)
    public boolean isHeldByExecutors() {
        synchronized (LockableResourcesManager.syncResources) {
            if (executorHolds == null || shareHolders.isEmpty() || shareId != null) {
                return false;
            }
            return executorHolds.keySet().containsAll(shareHolders);
        }
    }

    /**
     * Number of executors in use. A resource held as a whole (a resource with one executor, a
     * freestyle build, a remote client, a release delay, a share, a read lock) uses all of them.
     */
    @Exported
    public int getExecutorsInUse() {
        synchronized (LockableResourcesManager.syncResources) {
            if (!isLocked()) {
                return 0;
            }
            if (!isHeldByExecutors() || isReleaseDelayed() || remoteLockedBy != null) {
                return getExecutors();
            }
            int used = 0;
            for (String entry : shareHolders) {
                used += executorHolds.get(entry);
            }
            return used;
        }
    }

    public Task getTask() {
        Item item = Queue.getInstance().getItem(queueItemId);
        if (item != null) {
            return item.task;
        } else {
            return null;
        }
    }

    public long getQueueItemId() {
        this.validateQueuingTimeout();
        return queueItemId;
    }

    public String getQueueItemProject() {
        this.validateQueuingTimeout();
        return this.queueItemProject;
    }

    public void setQueued(long queueItemId) {
        this.queueItemId = queueItemId;
        this.queuingStarted = System.currentTimeMillis() / 1000;
    }

    public void setQueued(long queueItemId, String queueProjectName) {
        this.setQueued(queueItemId);
        this.queueItemProject = queueProjectName;
    }

    private void validateQueuingTimeout() {
        if (queuingStarted > 0) {
            long now = System.currentTimeMillis() / 1000;
            if (now - queuingStarted > QUEUE_TIMEOUT) unqueue();
        }
    }

    @DataBoundSetter
    public void setReservedBy(String userName) {
        this.reservedBy = Util.fixEmptyAndTrim(userName);
    }

    public void setStolen() {
        this.stolen = true;
    }

    @Exported
    public boolean isStolen() {
        return this.stolen;
    }

    public void reserve(String userName) {
        reserve(userName, null);
    }

    public void reserve(String userName, String reason) {
        setReservedBy(userName);
        setReservedTimestamp(new Date());
        setLockReason(reason);
    }

    public void unReserve() {
        this.setReservedBy(null);
        this.setReservedTimestamp(null);
        this.setLockReason(null);
        this.stolen = false;
    }

    public void reset() {
        this.unReserve();
        this.unqueue();
        this.setBuild(null);
        this.setLockReason(null);
        invalidateCaches();
    }

    /**
     * Copy unconfigurable properties from another instance. Normally, called after "lockable
     * resource" configuration change.
     *
     * @param sourceResource resource with properties to copy from
     */
    public void copyUnconfigurableProperties(final LockableResource sourceResource) {
        if (sourceResource != null) {
            setReservedTimestamp(sourceResource.getReservedTimestamp());
            setNote(sourceResource.getNote());
            setReservedBy(sourceResource.getReservedBy());
            setLockReason(sourceResource.getLockReason());
        }
    }

    /**
     * Reset unconfigurable properties. Normally, called after "lockable resource" configuration
     * change, to make sure that these fields are ignored if defined in CasC configuration file.
     */
    public void resetUnconfigurableProperties() {
        setReservedBy(null);
        setReservedTimestamp(null);
        setNote("");
        setLockReason("");
        // Share state is never configurable: drop anything a configuration source may carry.
        clearShare();
    }

    /**
     * Tell LRM to recycle this resource, including notifications for whoever may be waiting in the
     * queue so they can proceed immediately. WARNING: Do not use this from inside the lock step
     * closure which originally locked this resource, to avoid nasty surprises! Just stick with
     * unReserve() and close the closure, if needed.
     */
    public void recycle() {
        try {
            List<LockableResource> resources = new ArrayList<>();
            resources.add(this);
            org.jenkins.plugins.lockableresources.LockableResourcesManager.get().recycle(resources);
        } catch (Exception e) {
            this.reset();
        }
    }

    @Override
    public String toString() {
        return name;
    }

    @Override
    public int hashCode() {
        final int prime = 31;
        int result = 1;
        result = prime * result + ((name == null) ? 0 : name.hashCode());
        return result;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (obj == null) return false;
        if (getClass() != obj.getClass()) return false;
        LockableResource other = (LockableResource) obj;
        if (name == null) {
            if (other.name != null) return false;
        } else if (!name.equals(other.name)) return false;
        return true;
    }

    /** State of a resource as reported by {@link #getState()}. */
    public enum State {
        FREE,
        RESERVED,
        LOCKED,
        QUEUED,
        DISABLED
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<LockableResource> {

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.LockableResource_displayName();
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doCheckExecutors(@QueryParameter String value) {
            return FormValidation.validatePositiveInteger(value);
        }
    }
}
