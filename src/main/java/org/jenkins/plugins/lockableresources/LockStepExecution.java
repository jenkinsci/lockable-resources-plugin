package org.jenkins.plugins.lockableresources;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.AbortException;
import hudson.EnvVars;
import hudson.Util;
import hudson.model.Run;
import hudson.model.TaskListener;
import java.io.IOException;
import java.io.PrintStream;
import java.text.DateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.jenkins.plugins.lockableresources.actions.LockedResourcesBuildAction;
import org.jenkins.plugins.lockableresources.queue.LockableResourcesStruct;
import org.jenkins.plugins.lockableresources.remote.RemoteLockRouting;
import org.jenkins.plugins.lockableresources.remote.RemoteLockSession;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.steps.AbstractStepExecutionImpl;
import org.jenkinsci.plugins.workflow.steps.BodyExecutionCallback;
import org.jenkinsci.plugins.workflow.steps.BodyInvoker;
import org.jenkinsci.plugins.workflow.steps.EnvironmentExpander;
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.support.actions.PauseAction;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

public class LockStepExecution extends AbstractStepExecutionImpl implements RemoteLockSession.Host {

    private static final long serialVersionUID = 1391734561272059623L;

    private static final Logger LOGGER = Logger.getLogger(LockStepExecution.class.getName());

    private final LockStep step;

    /** Non-null once a remote {@code lock()} flow has started; owns the acquire/poll/heartbeat/release machine. */
    private RemoteLockSession remoteSession;

    public LockStepExecution(LockStep step, StepContext context) {
        super(context);
        this.step = step;
    }

    @Override
    public boolean start() throws Exception {
        // normally it might raise an exception, but we check it in the function .validate()
        // therefore we can skip the try-catch here.
        ResourceSelectStrategy resourceSelectStrategy =
                ResourceSelectStrategy.valueOf(step.resourceSelectStrategy.toUpperCase(Locale.ENGLISH));

        PrintStream logger = getContext().get(TaskListener.class).getLogger();

        Run<?, ?> run = getContext().get(Run.class);

        List<LockableResourcesStruct> resourceHolderList = new ArrayList<>();

        List<LockableResource> available;
        LinkedHashMap<String, List<LockableResourceProperty>> lockedResources = new LinkedHashMap<>();
        LockableResourcesManager lrm = LockableResourcesManager.get();

        if (step.shareId != null && RemoteLockRouting.isRemoteRequest(step, lrm)) {
            // Also covers forcedServerId (delegated mode), which validate() cannot see.
            throw new IllegalArgumentException(Messages.error_shareIdWithRemoteLock());
        }
        if (RemoteLockRouting.isRemoteRequest(step, lrm)) {
            if (step.getResources().stream().anyMatch(r -> r.candidates != null)) {
                throw new AbortException(Messages.error_candidatesNotSupportedForRemoteLocks());
            }
            if (step.getResources().stream().anyMatch(r -> r.getVariable() != null)) {
                throw new AbortException(Messages.error_extraVariableNotSupportedForRemoteLocks());
            }
            if (step.onReleaseDelay > 0 || step.onCancelDelay > 0) {
                // fail before anything is sent to the remote server; also covers forcedServerId
                throw new AbortException(Messages.error_releaseDelayNotSupportedForRemoteLocks());
            }
            remoteSession = new RemoteLockSession();
            return remoteSession.start(this);
        }
        step.validate(lrm.isAllowEmptyOrNullValues());

        synchronized (LockableResourcesManager.syncResources) {
            LockableResourcesManager.printLogs("Trying to acquire lock on [" + step + "]", Level.FINE, LOGGER, logger);

            getContext().get(FlowNode.class).addAction(new PauseAction("Lock"));

            if (!lrm.isAllowEmptyOrNullValues() || acquireLock()) {
                List<String> resourceNames = new ArrayList<>();
                for (LockStepResource resource : step.getResources()) {
                    List<String> resources = new ArrayList<>();
                    LockableResourcesStruct requirement;
                    if (resource.candidates != null && resource.quantity > 0) {
                        // pick from the candidates that exist; the names are checked again while queued
                        List<String> missing = new ArrayList<>();
                        for (String name : resource.candidates) {
                            if (lrm.fromName(name) == null) {
                                missing.add(name);
                            }
                        }
                        if (!missing.isEmpty()) {
                            LockableResourcesManager.printLogs(
                                    "Candidates that do not exist are skipped: " + missing, Level.INFO, LOGGER, logger);
                        }
                        resourceNames.addAll(resource.candidates);
                        requirement = LockableResourcesStruct.forCandidates(resource.candidates, resource.quantity);
                    } else {
                        if (resource.candidates != null) {
                            // without a quantity, candidates are locked like named resources
                            for (String name : resource.candidates) {
                                addNamedResource(name, resources, lrm, step.keepResource, logger);
                                if (lrm.fromName(name) == null) {
                                    LockableResourcesManager.printLogs(
                                            "Candidate [" + name + "] does not exist and ephemeral resources are"
                                                    + " disabled. Skipped.",
                                            Level.INFO,
                                            LOGGER,
                                            logger);
                                }
                            }
                            if (resource.candidates.stream().noneMatch(name -> lrm.fromName(name) != null)) {
                                // nothing to lock: fail now, a request without resources would wait forever
                                PauseAction.endCurrentPause(getContext().get(FlowNode.class));
                                throw new AbortException(Messages.error_noCandidateExists(resource.candidates));
                            }
                            resourceNames.addAll(resources);
                        } else if (resource.resource != null) {
                            addNamedResource(resource.resource, resources, lrm, step.keepResource, logger);
                            resourceNames.addAll(resources);
                        } else {
                            resourceNames.add("N/A");
                        }
                        requirement = new LockableResourcesStruct(resources, resource.label, resource.quantity);
                    }
                    requirement.setGroup(resource.getGroup());
                    // carried into the queue, so a resource created while this step waits follows the same rule
                    requirement.setKeepResource(step.keepResource);
                    requirement.setGroupOnly(
                            resource.resource == null && resource.label == null && resource.candidates == null);
                    requirement.setAccess(LockMode.parse(resource.getAccess()));
                    // the extra entry's own variable, set to the resources picked for this entry only
                    requirement.requiredVar = resource.getVariable();
                    resourceHolderList.add(requirement);
                }
                LockedResourcesBuildAction.addLog(run, resourceNames, "try", step.toString(), step.shareId);
                String entry = shareHolderEntry(run, getContext());
                if (step.shareId != null) {
                    // validate() allows only named resources with a share id
                    available = lrm.acquireShared(
                            resourceNames, run, step.shareId, entry, step.reason, logger, step.keepResource);
                    if (available == null) {
                        return onLockFailed(logger, resourceHolderList);
                    }
                    for (LockableResource resource : available) {
                        lockedResources.put(resource.getName(), resource.getProperties());
                    }
                    LockStepExecution.proceed(
                            lockedResources,
                            getContext(),
                            step.toString(),
                            step.variable,
                            entry,
                            step.shareId,
                            step.onReleaseDelay,
                            step.onCancelDelay,
                            NOT_QUEUED,
                            resourceHolderList,
                            null);
                    lrm.admitJoinableContexts();
                    return false;
                }
                // determine if there are enough resources available to proceed
                List<List<String>> picksPerRequirement = new ArrayList<>();
                LinkedHashMap<LockableResource, LockMode> availableWithAccess = lrm.getAvailableResourcesWithAccess(
                        resourceHolderList, logger, resourceSelectStrategy, picksPerRequirement);
                if (availableWithAccess == null || availableWithAccess.isEmpty()) {
                    LOGGER.fine("No available resources: " + availableWithAccess);
                    return onLockFailed(logger, resourceHolderList);
                }

                // The plain hold records its block too, so a nested lock(shareId: ...) of this build can join it.
                if (!lrm.lock(availableWithAccess, run, step.reason, null, entry)) {
                    // this here is very defensive code, and you will probably never hit it. (hopefully)
                    LOGGER.warning("Internal program error: Can not lock resources: " + availableWithAccess.keySet());
                    return onLockFailed(logger, resourceHolderList);
                }

                // since LockableResource contains transient variables, they cannot be correctly serialized
                // hence we use their unique resource names and properties
                for (LockableResource resource : availableWithAccess.keySet()) {
                    lockedResources.put(resource.getName(), resource.getProperties());
                }
                LockStepExecution.proceed(
                        lockedResources,
                        getContext(),
                        step.toString(),
                        step.variable,
                        entry,
                        step.shareId,
                        step.onReleaseDelay,
                        step.onCancelDelay,
                        NOT_QUEUED,
                        resourceHolderList,
                        picksPerRequirement);
                lrm.admitJoinableContexts();
                return false;
            }

            LockStepExecution.proceed(
                    lockedResources,
                    getContext(),
                    step.toString(),
                    step.variable,
                    null,
                    null,
                    step.onReleaseDelay,
                    step.onCancelDelay);
        }

        return false;
    }

    // ---------------------------------------------------------------------------
    /**
     * Adds a resource requested by name, creating it first when it does not exist and ephemeral resources are
     * allowed. Used for {@code resource}, {@code extra} resources and {@code candidates} without a quantity.
     * The created resource is kept after it is released when {@code keepResource} is set, see
     * {@link LockableResourcesManager#shouldKeep(boolean)}.
     */
    private static void addNamedResource(
            String name,
            List<String> resources,
            LockableResourcesManager lrm,
            boolean keepResource,
            PrintStream logger) {
        if (lrm.createResource(name, keepResource)) {
            LockableResourcesManager.printLogs(
                    "Resource [" + name + "] did not exist. Created.", Level.FINE, LOGGER, logger);
        }
        resources.add(name);
    }

    // ---------------------------------------------------------------------------
    // RemoteLockSession.Host - the remote acquire/poll/heartbeat/release machine lives in RemoteLockSession;
    // these are the thin step-side hooks it calls back into (expose the step context, run the lock body).

    @Override
    public StepContext context() {
        return getContext();
    }

    @Override
    public LockStep step() {
        return step;
    }

    @Override
    @SuppressFBWarnings(
            value = "REC_CATCH_EXCEPTION",
            justification = "Fail-closed: any failure while starting the body must fail the session.")
    public void runBody(
            String displayTarget,
            @edu.umd.cs.findbugs.annotations.CheckForNull Map<String, String> lockEnvVars,
            String lockId) {
        try {
            Run<?, ?> build = getContext().get(Run.class);
            FlowNode node = getContext().get(FlowNode.class);
            PrintStream logger = getContext().get(TaskListener.class).getLogger();
            LockableResourcesManager.printLogs(
                    "Remote lock acquired on ["
                            + step
                            + "] (serverId="
                            + remoteSession.getServerId()
                            + ", lockId="
                            + lockId
                            + ")",
                    Level.FINE,
                    LOGGER,
                    logger);
            LockedResourcesBuildAction.addLog(
                    build, Collections.singletonList(displayTarget), "acquired", step.toString());
            PauseAction.endCurrentPause(node);

            BodyInvoker bodyInvoker = getContext().newBodyInvoker().withCallback(new RemoteCallback(displayTarget));
            // The bridge metadata (X_SERVER_ID / X_LOCK_ID) does not depend on what the server returned:
            // gating it on a non-empty lockEnvVars dropped it whenever the response carried none.
            Map<String, String> envWithRemoteMetadata = withRemoteMetadata(
                    lockEnvVars == null ? Collections.emptyMap() : lockEnvVars, step.variable, remoteSession, lockId);
            if (!envWithRemoteMetadata.isEmpty()) {
                bodyInvoker.withContext(EnvironmentExpander.merge(
                        getContext().get(EnvironmentExpander.class), new EnvVarsExpander(envWithRemoteMetadata)));
            }
            bodyInvoker.start();
        } catch (Exception ex) {
            remoteSession.fail(this, ex);
        }
    }

    // ---------------------------------------------------------------------------
    /**
     * Checks if a lock can be acquired based on the step's properties: label, resource, and extra.
     * To acquire a lock, at least one of these properties must be non-null and non-empty.
     */
    private boolean acquireLock() {
        if (requestsResources()) {
            return true;
        }
        LOGGER.warning("No lock will be acquired. Either the label, resource or extra is null or empty.");
        LOGGER.warning("Step: " + step);
        LOGGER.warning("Label: " + step.label);
        LOGGER.warning("Resource: " + step.resource);
        LOGGER.warning("Extra: " + step.extra);
        return false;
    }

    /** Whether the step asks for anything to lock. Without it, the body runs without a lock. */
    private boolean requestsResources() {
        return step.isGroupOnly()
                || step.label != null
                || step.resource != null
                || step.candidates != null
                || (step.extra != null && !step.extra.isEmpty());
    }

    // ---------------------------------------------------------------------------
    /**
     * Executed when the lock() function fails. No available resources, or we failed to lock available
     * resources if the resource is known, we could output the active/blocking job/build
     *
     * @return the value {@link #start()} should return: {@code true} when {@code skipIfLocked} already completed
     *     the step, so Pipeline closes the block right away, and {@code false} when the request was queued
     */
    private boolean onLockFailed(PrintStream logger, List<LockableResourcesStruct> resourceHolderList) {

        if (step.skipIfLocked) {
            this.printBlockCause(logger, resourceHolderList);
            LockableResourcesManager.printLogs(
                    "[" + step + "] is not free, skipping execution ...", Level.FINE, LOGGER, logger);
            getContext().onSuccess(null);
            return true;
        } else {
            this.printBlockCause(logger, resourceHolderList);
            String waitMsg = "[" + step + "] is not free, waiting for execution ...";
            if (step.timeoutForAllocateResource > 0) {
                waitMsg += " (timeout: " + step.timeoutForAllocateResource + " "
                        + step.timeoutUnit.toLowerCase(java.util.Locale.ENGLISH) + ")";
            }
            LockableResourcesManager.printLogs(waitMsg, Level.FINE, LOGGER, logger);
            LockableResourcesManager lrm = LockableResourcesManager.get();
            lrm.queueContext(
                    getContext(),
                    resourceHolderList,
                    step.toString(),
                    step.variable,
                    step.inversePrecedence,
                    step.priority,
                    step.reason,
                    step.timeoutForAllocateResource,
                    step.timeoutUnit,
                    step.shareId,
                    step.onReleaseDelay,
                    step.onCancelDelay);
            return false;
        }
    }

    private void printBlockCause(PrintStream logger, List<LockableResourcesStruct> resourceHolderList) {
        // Label and candidate requirements were already explained while the resources were selected.
        // Explain every named resource that is not free, the ones in `extra` too, so it is clear which one blocks.
        LockableResourcesManager lrm = LockableResourcesManager.get();
        Set<String> explained = new HashSet<>();
        for (LockableResourcesStruct requirement : resourceHolderList) {
            if (requirement.required == null) {
                continue;
            }
            for (LockableResource required : requirement.required) {
                LockableResource resource = lrm.fromName(required.getName());
                if (resource == null || !explained.add(resource.getName())) {
                    continue;
                }
                final String logMessage = resource.getLockCauseDetail();
                if (logMessage != null && !logMessage.isEmpty()) {
                    LockableResourcesManager.printLogs(logMessage, Level.FINE, LOGGER, logger);
                }
            }
        }
    }

    // ---------------------------------------------------------------------------

    /**
     * Holder entry of the lock block running in {@code context}: the build plus the id of the block's
     * start node, which is unique per lock block within a build.
     */
    @NonNull
    static String shareHolderEntry(@NonNull Run<?, ?> build, @NonNull StepContext context)
            throws IOException, InterruptedException {
        FlowNode node = context.get(FlowNode.class);
        if (node == null) {
            throw new IOException("No flow node for the lock step of " + build.getExternalizableId());
        }
        return LockableResource.shareHolderEntry(build.getExternalizableId(), node.getId());
    }

    private static final int MAX_LOGGED_RESOURCE_NAMES = 5;

    static String formatResourceNames(Collection<String> names) {
        List<String> shown = new ArrayList<>();
        for (String name : names) {
            if (shown.size() == MAX_LOGGED_RESOURCE_NAMES) {
                break;
            }
            shown.add(name);
        }
        int hidden = names.size() - shown.size();
        if (hidden > 0) {
            shown.add("+" + hidden + " more");
        }
        return shown.toString();
    }

    /**
     * Value of {@code queuedAtMillis} for a lock that got its resources without waiting in the queue.
     */
    @Restricted(NoExternalUse.class)
    public static final long NOT_QUEUED = -1;

    /**
     * Describes how long a lock request waited, as {@code after H:MM:SS}. {@code queuedAtMillis} is
     * {@link #NOT_QUEUED} for a lock that did not wait ({@code after 0:00:00}), and {@code 0} when the
     * queue time is unknown, as for queue entries saved by plugin versions that did not record it.
     */
    static String formatWaitTime(long queuedAtMillis, long nowMillis) {
        if (queuedAtMillis == NOT_QUEUED) {
            return "after " + formatDuration(0);
        }
        if (queuedAtMillis <= 0) {
            return "after an unknown wait time";
        }
        return "after " + formatDuration(nowMillis - queuedAtMillis);
    }

    /** Formats a duration as {@code H:MM:SS}; negative durations count as 0. */
    static String formatDuration(long millis) {
        long seconds = Math.max(0, millis) / 1000;
        return String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, (seconds / 60) % 60, seconds % 60);
    }

    public static void proceed(
            final LinkedHashMap<String, List<LockableResourceProperty>> lockedResources,
            StepContext context,
            String resourceDescription,
            final String variable) {
        proceed(lockedResources, context, resourceDescription, variable, null, null);
    }

    @Restricted(NoExternalUse.class)
    public static void proceed(
            final LinkedHashMap<String, List<LockableResourceProperty>> lockedResources,
            StepContext context,
            String resourceDescription,
            final String variable,
            @edu.umd.cs.findbugs.annotations.CheckForNull final String shareHolderEntry,
            @edu.umd.cs.findbugs.annotations.CheckForNull final String shareId) {
        proceed(lockedResources, context, resourceDescription, variable, shareHolderEntry, shareId, 0, 0);
    }

    @Restricted(NoExternalUse.class)
    public static void proceed(
            final LinkedHashMap<String, List<LockableResourceProperty>> lockedResources,
            StepContext context,
            String resourceDescription,
            final String variable,
            @edu.umd.cs.findbugs.annotations.CheckForNull final String shareHolderEntry,
            @edu.umd.cs.findbugs.annotations.CheckForNull final String shareId,
            long onReleaseDelay,
            long onCancelDelay) {
        proceed(
                lockedResources,
                context,
                resourceDescription,
                variable,
                shareHolderEntry,
                shareId,
                onReleaseDelay,
                onCancelDelay,
                NOT_QUEUED);
    }

    /**
     * Starts the lock body. {@code shareHolderEntry} is the holder entry the block was recorded under
     * (see {@link #shareHolderEntry}); the block end then removes only that entry. When {@code null}
     * the block end frees the resources of the build as before. {@code shareId} is the share id of the
     * block, recorded in the build's lock log. Once the resources are freed, that is when the last
     * holder block has left, they stay locked for {@code onReleaseDelay} more seconds, or for
     * {@code onCancelDelay} seconds when the build was aborted. {@code queuedAtMillis} is the time the
     * lock request was queued, {@link #NOT_QUEUED} when the resources were acquired without waiting in
     * the queue, or {@code 0} when it is unknown. The "Lock acquired" log line reports the wait time
     * computed from it (see {@link #formatWaitTime}). When the body cannot be started once the build is
     * known, the resources of the block are freed and the step fails. The failure is not rethrown,
     * because this may run inside the unlock of another build.
     */
    @Restricted(NoExternalUse.class)
    public static void proceed(
            final LinkedHashMap<String, List<LockableResourceProperty>> lockedResources,
            StepContext context,
            String resourceDescription,
            final String variable,
            @edu.umd.cs.findbugs.annotations.CheckForNull final String shareHolderEntry,
            @edu.umd.cs.findbugs.annotations.CheckForNull final String shareId,
            long onReleaseDelay,
            long onCancelDelay,
            long queuedAtMillis) {
        proceed(
                lockedResources,
                context,
                resourceDescription,
                variable,
                shareHolderEntry,
                shareId,
                onReleaseDelay,
                onCancelDelay,
                queuedAtMillis,
                null,
                null);
    }

    /**
     * Same as {@link #proceed(LinkedHashMap, StepContext, String, String, String, String, long, long, long)}, and
     * also sets the variable of each requirement in {@code requirements} that has one (an {@code extra} entry's
     * {@code variable}) to the resources picked for that requirement. {@code picksPerRequirement} holds those names
     * in the order of {@code requirements}; when it is {@code null} each requirement's named resources are used,
     * which is right for a share request, as it has named resources only.
     */
    @SuppressFBWarnings(value = "REC_CATCH_EXCEPTION", justification = "not sure which exceptions might be catch.")
    @Restricted(NoExternalUse.class)
    public static void proceed(
            final LinkedHashMap<String, List<LockableResourceProperty>> lockedResources,
            StepContext context,
            String resourceDescription,
            final String variable,
            @edu.umd.cs.findbugs.annotations.CheckForNull final String shareHolderEntry,
            @edu.umd.cs.findbugs.annotations.CheckForNull final String shareId,
            long onReleaseDelay,
            long onCancelDelay,
            long queuedAtMillis,
            @edu.umd.cs.findbugs.annotations.CheckForNull final List<LockableResourcesStruct> requirements,
            @edu.umd.cs.findbugs.annotations.CheckForNull final List<List<String>> picksPerRequirement) {
        Run<?, ?> build;
        FlowNode node;
        try {
            build = context.get(Run.class);
            node = context.get(FlowNode.class);
        } catch (Exception e) {
            // without the build the resources cannot be freed here; they are freed when the build ends
            context.onFailure(e);
            return;
        }

        List<String> resourceNames = new ArrayList<>(lockedResources.keySet());
        try {
            PrintStream logger = context.get(TaskListener.class).getLogger();
            DateFormat format = LockableResource.createTimestampFormat();
            String timestamp = format.format(new Date());
            String message = "Lock acquired on [" + resourceDescription + "] at " + timestamp + " "
                    + formatWaitTime(queuedAtMillis, System.currentTimeMillis());
            if (!lockedResources.isEmpty()) {
                message += ", resources: " + formatResourceNames(lockedResources.keySet());
            }
            LockableResourcesManager.printLogs(message, Level.FINE, LOGGER, logger);
            logAcquired(build, resourceNames, resourceDescription, shareHolderEntry, shareId);
            try {
                PauseAction.endCurrentPause(node);
            } catch (IOException e) {
                // only records when the wait ended; the lock is already taken, so start the body anyway
                LOGGER.log(Level.WARNING, "Could not record the end of the wait for " + resourceDescription, e);
            }
            BodyInvoker bodyInvoker = context.newBodyInvoker()
                    .withCallback(new Callback(
                            resourceNames,
                            resourceDescription,
                            shareHolderEntry,
                            shareId,
                            onReleaseDelay,
                            onCancelDelay));
            final LinkedHashMap<String, LinkedHashMap<String, List<LockableResourceProperty>>> entryResources =
                    resourcesPerVariable(requirements, picksPerRequirement, lockedResources);
            if ((variable != null && !variable.isEmpty()) || !entryResources.isEmpty()) {
                Map<String, String> resourceLabels = new LinkedHashMap<>();
                for (String resourceName : resourceNames) {
                    LockableResource resource = LockableResourcesManager.get().fromName(resourceName);
                    resourceLabels.put(resourceName, resource == null ? "" : resource.getLabelsAsString());
                }
                // set the variable for the duration of the block
                bodyInvoker.withContext(EnvironmentExpander.merge(
                        context.get(EnvironmentExpander.class), new EnvironmentExpander() {
                            private static final long serialVersionUID = -3431466225193397896L;

                            @Override
                            public void expand(@NonNull EnvVars env) {
                                Map<String, String> variables = new LinkedHashMap<>();
                                // null when the block was started by an older plugin version before a restart
                                if (entryResources != null) {
                                    for (Map.Entry<String, LinkedHashMap<String, List<LockableResourceProperty>>>
                                            entry : entryResources.entrySet()) {
                                        if (entry.getKey().equalsIgnoreCase(variable)) {
                                            // the lock step's own variable wins, with all its indexed variables
                                            // (environment variable names ignore case)
                                            continue;
                                        }
                                        Map<String, String> entryVariables =
                                                buildLockEnvVars(entry.getKey(), entry.getValue(), resourceLabels);
                                        if (entryVariables != null) {
                                            variables.putAll(entryVariables);
                                        }
                                    }
                                }
                                Map<String, String> stepVariables =
                                        buildLockEnvVars(variable, lockedResources, resourceLabels);
                                if (stepVariables != null) {
                                    variables.putAll(stepVariables);
                                }
                                if (variables.isEmpty()) {
                                    return;
                                }
                                LOGGER.finest("Setting "
                                        + variables.entrySet().stream()
                                                .map(e -> e.getKey() + "=" + e.getValue())
                                                .collect(Collectors.joining(", "))
                                        + " for the duration of the block");
                                env.overrideAll(variables);
                            }
                        }));
            }
            bodyInvoker.start();
        } catch (Exception e) {
            // The resources are locked for this build already. Free them and fail the step instead of
            // throwing: this may run inside the unlock of another build, which must not fail because of it.
            LOGGER.log(Level.WARNING, "Could not start the lock body for " + resourceDescription, e);
            new Callback(resourceNames, resourceDescription, shareHolderEntry, shareId, 0, 0).onFailure(context, e);
        }
    }

    /**
     * Writes the lock log entries of a block start: "acquired" for the resources the block is the
     * first holder of, "joined" for the holds of other blocks it joined.
     */
    private static void logAcquired(
            Run<?, ?> build,
            List<String> resourceNames,
            String resourceDescription,
            @edu.umd.cs.findbugs.annotations.CheckForNull String shareHolderEntry,
            @edu.umd.cs.findbugs.annotations.CheckForNull String shareId) {
        List<String> joined = shareHolderEntry == null
                ? Collections.emptyList()
                : LockableResourcesManager.get().getJoinedResourceNames(resourceNames, shareHolderEntry);
        for (String name : resourceNames) {
            LockedResourcesBuildAction.addLog(
                    build,
                    Collections.singletonList(name),
                    joined.contains(name) ? "joined" : "acquired",
                    resourceDescription,
                    shareId);
        }
    }

    /**
     * Builds the {@code lockEnvVars} map injected for the duration of a {@code lock()} block, following
     * local semantics exactly: {@code variable="X"} with locked resources {@code r1, r2} yields
     * {@code X="r1,r2"}, {@code X0="r1"}, {@code X0_<prop>=<value>}, {@code X1="r2"}, ... Property env vars
     * are included. The first (index {@code 0}) resource's properties are additionally exposed without the
     * numeric index ({@code X_<prop>=<value>}) for the common single-resource lock (JENKINS-75943).
     * Returns {@code null} when {@code variable} is null/empty.
     *
     * <p>Shared by the local flow ({@link #proceed}) and the remote bridge so the two never drift. All
     * inputs (resource names and property name/value strings) are serializable, so the remote server can
     * generate the same map and bridge it to the client.
     */
    @edu.umd.cs.findbugs.annotations.CheckForNull
    public static Map<String, String> buildLockEnvVars(
            @edu.umd.cs.findbugs.annotations.CheckForNull String variable,
            @NonNull LinkedHashMap<String, List<LockableResourceProperty>> lockedResources) {
        return buildLockEnvVars(variable, lockedResources, Collections.emptyMap());
    }

    /**
     * Returns the locked resources of each requirement that has a variable ({@link
     * LockableResourcesStruct#requiredVar}), keyed by that variable, in the order the resources were picked. {@code
     * picksPerRequirement} holds the names picked for each requirement, in the order of {@code requirements}; when
     * it is {@code null} or too short, a requirement's named resources are used. Two requirements with the same
     * variable, ignoring case, share it. Returns an empty map when no requirement has a variable.
     */
    @Restricted(NoExternalUse.class)
    static LinkedHashMap<String, LinkedHashMap<String, List<LockableResourceProperty>>> resourcesPerVariable(
            @edu.umd.cs.findbugs.annotations.CheckForNull List<LockableResourcesStruct> requirements,
            @edu.umd.cs.findbugs.annotations.CheckForNull List<List<String>> picksPerRequirement,
            LinkedHashMap<String, List<LockableResourceProperty>> lockedResources) {
        LinkedHashMap<String, LinkedHashMap<String, List<LockableResourceProperty>>> result = new LinkedHashMap<>();
        if (requirements == null) {
            return result;
        }
        for (int i = 0; i < requirements.size(); i++) {
            LockableResourcesStruct requirement = requirements.get(i);
            String requirementVariable = Util.fixEmpty(requirement.requiredVar);
            if (requirementVariable == null) {
                continue;
            }
            List<String> picked = new ArrayList<>();
            if (picksPerRequirement != null && i < picksPerRequirement.size()) {
                picked.addAll(picksPerRequirement.get(i));
            } else if (requirement.required != null) {
                for (LockableResource r : requirement.required) {
                    picked.add(r.getName());
                }
            }
            // environment variable names ignore case, so 'x' and 'X' are one variable
            String key = result.keySet().stream()
                    .filter(requirementVariable::equalsIgnoreCase)
                    .findFirst()
                    .orElse(requirementVariable);
            LinkedHashMap<String, List<LockableResourceProperty>> resources =
                    result.computeIfAbsent(key, k -> new LinkedHashMap<>());
            for (String name : picked) {
                if (lockedResources.containsKey(name)) {
                    resources.put(name, lockedResources.get(name));
                }
            }
        }
        return result;
    }

    /** Builds lock environment variables with indexed labels and a first-resource label alias. */
    @Restricted(NoExternalUse.class)
    @edu.umd.cs.findbugs.annotations.CheckForNull
    public static Map<String, String> buildLockEnvVars(
            @edu.umd.cs.findbugs.annotations.CheckForNull String variable,
            @NonNull LinkedHashMap<String, List<LockableResourceProperty>> lockedResources,
            @NonNull Map<String, String> resourceLabels) {
        if (variable == null || variable.isEmpty()) {
            return null;
        }
        LinkedHashMap<String, String> variables = new LinkedHashMap<>();
        variables.put(variable, String.join(",", lockedResources.keySet()));
        int index = 0;
        for (Entry<String, List<LockableResourceProperty>> lockResourceEntry : lockedResources.entrySet()) {
            String lockEnvName = variable + index;
            variables.put(lockEnvName, lockResourceEntry.getKey());
            for (LockableResourceProperty lockProperty : lockResourceEntry.getValue()) {
                variables.put(lockEnvName + "_" + lockProperty.getName(), lockProperty.getValue());
                if (index == 0) {
                    // JENKINS-75943: also expose the first resource's properties without the numeric
                    // index, so ${variable}_<prop> resolves for the common single-resource lock.
                    variables.put(variable + "_" + lockProperty.getName(), lockProperty.getValue());
                }
            }
            String labels = resourceLabels.getOrDefault(lockResourceEntry.getKey(), "");
            variables.put(lockEnvName + "_LABELS", labels);
            if (index == 0) {
                variables.put(variable + "_LABELS", labels);
            }
            ++index;
        }
        return variables;
    }

    /**
     * Adds remote metadata env vars for remote lock blocks while preserving local env semantics.
     * For variable "X" this appends: X_SERVER_ID and X_LOCK_ID.
     */
    @NonNull
    private static Map<String, String> withRemoteMetadata(
            @NonNull Map<String, String> lockEnvVars,
            @edu.umd.cs.findbugs.annotations.CheckForNull String variable,
            @edu.umd.cs.findbugs.annotations.CheckForNull RemoteLockSession remoteSession,
            @NonNull String lockId) {
        LinkedHashMap<String, String> merged = new LinkedHashMap<>(lockEnvVars);
        if (variable == null || variable.isEmpty() || remoteSession == null) {
            return merged;
        }

        String serverId = remoteSession.getServerId();
        if (serverId != null && !serverId.isEmpty()) {
            merged.put(variable + "_SERVER_ID", serverId);
        }
        merged.put(variable + "_LOCK_ID", lockId);
        return merged;
    }

    /** Serializable {@link EnvironmentExpander} that injects a precomputed env-var map (named/static to avoid capturing the step). */
    private static final class EnvVarsExpander extends EnvironmentExpander {

        private static final long serialVersionUID = -6921365277116143418L;
        private final Map<String, String> envVars;

        EnvVarsExpander(Map<String, String> envVars) {
            this.envVars = envVars;
        }

        @Override
        public void expand(@NonNull EnvVars env) {
            env.overrideAll(envVars);
        }
    }

    private static final class Callback extends BodyExecutionCallback.TailCall {

        private static final long serialVersionUID = -2024890670461847666L;
        private final List<String> resourceNames;
        private final String resourceDescription;
        // new fields default to 0 (release right away) for callbacks serialized by older plugin versions
        private final long onReleaseDelay;
        private final long onCancelDelay;

        /** Holder entry of this block; {@code null} for blocks started by older versions. */
        @edu.umd.cs.findbugs.annotations.CheckForNull
        private final String shareHolderEntry;

        /** Share id of this block; {@code null} when it has none or was started by older versions. */
        @edu.umd.cs.findbugs.annotations.CheckForNull
        private final String shareId;

        Callback(
                List<String> resourceNames,
                String resourceDescription,
                @edu.umd.cs.findbugs.annotations.CheckForNull String shareHolderEntry,
                @edu.umd.cs.findbugs.annotations.CheckForNull String shareId,
                long onReleaseDelay,
                long onCancelDelay) {
            this.resourceNames = resourceNames;
            this.resourceDescription = resourceDescription;
            this.shareHolderEntry = shareHolderEntry;
            this.shareId = shareId;
            this.onReleaseDelay = onReleaseDelay;
            this.onCancelDelay = onCancelDelay;
        }

        /** Same as {@link BodyExecutionCallback.TailCall#onFailure}, but knows whether the build was aborted. */
        @Override
        public void onFailure(StepContext context, Throwable t) {
            try {
                release(context, isCancellation(t));
            } catch (Exception x) {
                t.addSuppressed(x);
            }
            context.onFailure(t);
        }

        /**
         * Abort and timeout end the body with a {@link FlowInterruptedException}. A failFast {@code parallel} ends it
         * with the failing branch's own exception and attaches the {@link FlowInterruptedException} that stopped the
         * other branches as a suppressed exception, so look at those and at the causes too.
         */
        private static boolean isCancellation(Throwable t) {
            Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            Deque<Throwable> todo = new ArrayDeque<>();
            todo.add(t);
            while (!todo.isEmpty()) {
                Throwable current = todo.poll();
                if (!seen.add(current)) {
                    continue;
                }
                if (current instanceof FlowInterruptedException) {
                    return true;
                }
                if (current.getCause() != null) {
                    todo.add(current.getCause());
                }
                Collections.addAll(todo, current.getSuppressed());
            }
            return false;
        }

        @Override
        protected void finished(StepContext context) throws Exception {
            release(context, false);
        }

        private void release(StepContext context, boolean cancelled) throws Exception {
            Run<?, ?> build = context.get(Run.class);
            long delay = cancelled ? this.onCancelDelay : this.onReleaseDelay;
            LockableResourcesManager lrm = LockableResourcesManager.get();
            List<String> names = this.resourceNames != null ? this.resourceNames : Collections.emptyList();
            long releaseAt = 0;
            if (this.shareHolderEntry != null) {
                // "left" while other blocks still hold the resource, "released" (or "release delayed") by
                // the last holder: the release delay only starts once the last holder block has left
                List<String> left = lrm.unlockShareHolder(this.resourceNames, build, this.shareHolderEntry, delay);
                for (String name : names) {
                    String action = "released";
                    if (left.contains(name)) {
                        action = "left";
                    } else if (delay > 0) {
                        long at = lrm.getPendingReleaseAt(name, build);
                        if (at > 0) {
                            releaseAt = at;
                            action = "release delayed";
                        }
                    }
                    LockedResourcesBuildAction.addLog(
                            build, Collections.singletonList(name), action, this.resourceDescription, this.shareId);
                }
            } else if (delay > 0) {
                // blocks started by older versions have no holder entry; 0 when unlocked meanwhile
                releaseAt = lrm.delayRelease(this.resourceNames, build, delay);
                LockedResourcesBuildAction.addLog(
                        build,
                        this.resourceNames,
                        releaseAt > 0 ? "release delayed" : "released",
                        this.resourceDescription);
            } else {
                LockedResourcesBuildAction.addLog(build, this.resourceNames, "released", this.resourceDescription);
                // a null build would unlock the resources from whatever build holds them
                if (build != null) {
                    lrm.unlockNames(this.resourceNames, build);
                }
            }
            DateFormat format = LockableResource.createTimestampFormat();
            String message;
            if (releaseAt > 0) {
                message = "Lock on resource [" + this.resourceDescription + "] will be released in " + delay
                        + " seconds, at " + format.format(new Date(releaseAt));
            } else {
                message =
                        "Lock released on resource [" + this.resourceDescription + "] at " + format.format(new Date());
            }
            if (this.resourceNames != null && !this.resourceNames.isEmpty()) {
                message += ", resources: " + formatResourceNames(this.resourceNames);
            }
            LockableResourcesManager.printLogs(
                    message, Level.FINE, LOGGER, context.get(TaskListener.class).getLogger());
        }
    }

    @SuppressFBWarnings(
            value = {"REC_CATCH_EXCEPTION", "SE_INNER_CLASS"},
            justification = "Best-effort release logging; the callback is serialized as part of the step execution.")
    private final class RemoteCallback extends BodyExecutionCallback.TailCall {

        private static final long serialVersionUID = -6771337682719425678L;

        private final String remoteResource;

        private RemoteCallback(String remoteResource) {
            this.remoteResource = remoteResource;
        }

        @Override
        protected void finished(StepContext context) {
            remoteSession.onBodyFinished(LockStepExecution.this);

            Run<?, ?> build;
            try {
                build = context.get(Run.class);
                LockedResourcesBuildAction.addLog(
                        build, Collections.singletonList(remoteResource), "released", step.toString());
                LockableResourcesManager.printLogs(
                        "Remote lock released on ["
                                + step
                                + "] (serverId="
                                + remoteSession.getServerId()
                                + ", lockId="
                                + remoteSession.getLockId()
                                + ")",
                        Level.FINE,
                        LOGGER,
                        context.get(TaskListener.class).getLogger());
            } catch (Exception ex) {
                LOGGER.log(Level.WARNING, "Failed to write remote release log", ex);
            }
        }
    }

    /**
     * Shown in the Pipeline thread dump, so that it is clear whether this step waits for its resources or holds them.
     * A remote lock keeps the default status, because its queue lives on the remote controller, and so does a lock
     * without any resource, because its body runs without a lock.
     */
    @Override
    public String getStatus() {
        if (remoteSession != null || !requestsResources()) {
            return super.getStatus();
        }
        if (LockableResourcesManager.get().isQueuedContext(getContext())) {
            return Messages.LockStepExecution_status_waiting(step);
        }
        return Messages.LockStepExecution_status_holding(step);
    }

    @Override
    public void stop(@NonNull Throwable cause) {
        if (remoteSession != null) {
            remoteSession.stop(this, cause);
            return;
        }

        boolean cleaned = LockableResourcesManager.get().unqueueContext(getContext());
        if (!cleaned) {
            LOGGER.log(
                    Level.WARNING,
                    "Cannot remove context from lockable resource waiting list. The context is not in the waiting list.");
        }
        getContext().onFailure(cause);
    }

    @Override
    public void onResume() {
        if (remoteSession != null) {
            remoteSession.onResume(this);
        }
    }
}
