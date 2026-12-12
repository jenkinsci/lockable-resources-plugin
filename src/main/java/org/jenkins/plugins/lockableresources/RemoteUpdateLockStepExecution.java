/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import hudson.AbortException;
import hudson.model.Run;
import hudson.model.TaskListener;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;
import org.jenkins.plugins.lockableresources.remote.RemoteApiClient;
import org.jenkins.plugins.lockableresources.remote.RemoteApiException;
import org.jenkins.plugins.lockableresources.remote.RemoteClientRegistry;
import org.jenkins.plugins.lockableresources.remote.RemoteCredentials;
import org.jenkins.plugins.lockableresources.remote.RemoteLockRouting;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.SynchronousNonBlockingStepExecution;

/**
 * {@link UpdateLockStep} for a resource that lives on a remote server: the build sends the update to the server,
 * for a resource that its enclosing remote {@code lock()} holds.
 *
 * <p>The step is routed the way {@code lock()} is (a {@code serverId}, or a Forced server ID in delegated mode),
 * and the server carries the options out with the same code as a local {@code updateLock}, so they mean the same
 * there. What a remote update can not do is reach a resource the build does not hold on that server, which also
 * keeps the rule that a remote request never creates a resource. Failures fail the step, as for the remote
 * {@code lock()}: a change that was not made never looks as if it was.
 *
 * <p>It runs on a pool thread because it is an HTTP call.
 */
public class RemoteUpdateLockStepExecution extends SynchronousNonBlockingStepExecution<Void> {

    private static final long serialVersionUID = 4208115526371204869L;
    private static final Logger LOGGER = Logger.getLogger(RemoteUpdateLockStepExecution.class.getName());

    /** The error code the server answers with, as a 404, when the lock does not hold the resource. */
    private static final String RESOURCE_NOT_HELD = "RESOURCE_NOT_HELD";

    private final UpdateLockStep step;

    public RemoteUpdateLockStepExecution(UpdateLockStep step, StepContext context) {
        super(context);
        this.step = step;
    }

    @Override
    protected Void run() throws Exception {
        // the same rules as locally, checked before anything is sent; the server checks them again
        step.validate();

        PrintStream logger = getContext().get(TaskListener.class).getLogger();
        Run<?, ?> run = getContext().get(Run.class);
        LockableResourcesManager lrm = LockableResourcesManager.get();
        String serverId = RemoteLockRouting.effectiveServerId(step.getServerId(), lrm, logger);
        String resource = step.getResource();

        RemoteConnection remote = RemoteLockRouting.findConnection(lrm, serverId);
        List<RemoteClientRegistry.Entry> holders = holders(run, serverId, resource);
        if (holders.isEmpty()) {
            throw notHeld(step, serverId);
        }

        String authorizationHeader = RemoteCredentials.basicAuthHeader(remote, run);
        JSONObject fields = toJson(step);
        RemoteApiClient client = new RemoteApiClient();
        for (RemoteClientRegistry.Entry holder : holders) {
            try {
                client.updateLease(remote, authorizationHeader, holder.getLockId(), fields);
            } catch (RemoteApiException e) {
                if (e.getHttpStatus() == 404 && RESOURCE_NOT_HELD.equals(e.getRemoteCode())) {
                    // not this lock: when the names are not known (a resumed build, an older server), the
                    // server is the one that says which of the build's locks holds the resource
                    continue;
                }
                throw failure(serverId, e);
            }
            if (step.isDisabledCauseSet()) {
                LockableResourcesManager.printLogs(
                        step.getDisabledCause() == null
                                ? "Resource [" + resource + "] enabled on server [" + serverId + "]."
                                : "Resource [" + resource + "] disabled on server [" + serverId + "]: "
                                        + step.getDisabledCause(),
                        Level.FINE,
                        LOGGER,
                        logger);
            }
            LockableResourcesManager.printLogs(
                    "Resource [" + resource + "] updated on server [" + serverId + "].", Level.FINE, LOGGER, logger);
            return null;
        }
        throw notHeld(step, serverId);
    }

    /**
     * The options in the server's field names, which are the step's. Only what was given is sent, so that
     * "not given" stays different from "given and empty" where the step makes that difference: an explicit
     * {@code disabledCause: null} goes as JSON {@code null}, which enables the resource.
     */
    static JSONObject toJson(UpdateLockStep update) {
        JSONObject fields = new JSONObject();
        fields.put("resource", update.getResource());
        if (update.isCreateResource()) {
            fields.put("createResource", true);
        }
        if (update.isDeleteResource()) {
            fields.put("deleteResource", true);
        }
        putIfGiven(fields, "setLabels", update.getSetLabels());
        putIfGiven(fields, "addLabels", update.getAddLabels());
        putIfGiven(fields, "removeLabels", update.getRemoveLabels());
        putIfGiven(fields, "setNote", update.getSetNote());
        if (update.isDisabledCauseSet()) {
            fields.put(
                    "disabledCause",
                    update.getDisabledCause() == null ? JSONNull.getInstance() : update.getDisabledCause());
        }
        return fields;
    }

    private static void putIfGiven(JSONObject fields, String key, String value) {
        if (value != null) {
            fields.put(key, value);
        }
    }

    /**
     * The remote locks this build holds on the server that can hold the resource: the ones that name it
     * come first, then the ones whose names are not known.
     */
    private static List<RemoteClientRegistry.Entry> holders(Run<?, ?> run, String serverId, String resource) {
        String buildId = run.getExternalizableId();
        List<RemoteClientRegistry.Entry> named = new ArrayList<>();
        List<RemoteClientRegistry.Entry> unnamed = new ArrayList<>();
        for (RemoteClientRegistry.Entry entry : RemoteClientRegistry.get().forServer(serverId)) {
            Run<?, ?> holder = entry.getBuild();
            if (!entry.isAcquired() || holder == null || !buildId.equals(holder.getExternalizableId())) {
                continue;
            }
            if (entry.getResourceNames().contains(resource)) {
                named.add(entry);
            } else if (entry.getResourceNames().isEmpty()) {
                unnamed.add(entry);
            }
        }
        named.addAll(unnamed);
        return named;
    }

    private static AbortException notHeld(UpdateLockStep update, String serverId) {
        String message = Messages.UpdateLockStep_error_remoteNotHeld(update.getResource(), serverId);
        if (update.isCreateResource()) {
            message += " " + Messages.UpdateLockStep_error_remoteNeverCreates();
        }
        return new AbortException(message);
    }

    private static AbortException failure(String serverId, RemoteApiException e) {
        if (e.getHttpStatus() == 404 && e.getRemoteCode() == null) {
            // a 404 without an error code is the server not knowing the route at all, as an older plugin
            // does not: the server's own 404s carry a code
            return new AbortException(Messages.UpdateLockStep_error_remoteUnsupportedByServer(serverId));
        }
        if (e.getHttpStatus() == 410) {
            return new AbortException(Messages.UpdateLockStep_error_remoteLockNotActive(serverId));
        }
        return new AbortException(e.getMessage());
    }
}
