/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.model.TaskListener;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.jenkinsci.plugins.workflow.steps.AbstractStepExecutionImpl;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Execution logic for the {@link UpdateLockStep}.
 */
public class UpdateLockStepExecution extends AbstractStepExecutionImpl {

    private static final long serialVersionUID = 1583205294263267002L;
    private static final Logger LOGGER = Logger.getLogger(UpdateLockStepExecution.class.getName());

    private final UpdateLockStep step;

    public UpdateLockStepExecution(UpdateLockStep step, StepContext context) {
        super(context);
        this.step = step;
    }

    @Override
    public boolean start() throws Exception {
        step.validate();

        PrintStream logger = getContext().get(TaskListener.class).getLogger();
        LockableResourcesManager lrm = LockableResourcesManager.get();

        synchronized (LockableResourcesManager.syncResources) {
            apply(step, lrm, logger);
        }

        getContext().onSuccess(null);
        return true;
    }

    /**
     * Applies {@code step} to its resource. Must be called under {@link LockableResourcesManager#syncResources}.
     *
     * <p>{@link #start()} uses it for a pipeline here, and the remote API for a resource that a remote client
     * holds on this server, so an option does the same and is refused for the same reasons either way. The update
     * methods use the step and nothing of the pipeline context, so an execution without a context is enough to
     * run them: on the server there is no pipeline, only a request.
     *
     * @param logger where to report what was done, or {@code null} for nowhere
     * @throws IllegalStateException when the update can not be applied (the resource does not exist, or it is in
     *     use and is to be deleted)
     */
    @Restricted(NoExternalUse.class)
    public static void apply(UpdateLockStep step, LockableResourcesManager lrm, @CheckForNull PrintStream logger) {
        UpdateLockStepExecution execution = new UpdateLockStepExecution(step, null);
        if (step.isDeleteResource()) {
            execution.handleDeleteResource(lrm, logger);
        } else {
            execution.handleUpdateResource(lrm, logger);
        }
    }

    /**
     * Handles the deletion of a resource.
     */
    private void handleDeleteResource(LockableResourcesManager lrm, PrintStream logger) {
        String resourceName = step.getResource();
        LockableResource resource = lrm.fromName(resourceName);

        if (resource == null) {
            LockableResourcesManager.printLogs(
                    "Resource [" + resourceName + "] does not exist, nothing to delete.",
                    Level.WARNING,
                    LOGGER,
                    logger);
            return;
        }

        if (resource.isLocked() || resource.isQueued()) {
            LockableResourcesManager.printLogs(
                    "Resource [" + resourceName + "] is currently locked or queued, cannot delete.",
                    Level.WARNING,
                    LOGGER,
                    logger);
            throw new IllegalStateException(Messages.UpdateLockStep_error_resourceInUse(resourceName));
        }

        if (resource.isReserved()) {
            LockableResourcesManager.printLogs(
                    "Resource [" + resourceName + "] is currently reserved, cannot delete.",
                    Level.WARNING,
                    LOGGER,
                    logger);
            throw new IllegalStateException(Messages.UpdateLockStep_error_resourceReserved(resourceName));
        }

        lrm.removeResources(Collections.singletonList(resource));
        lrm.save();

        LockableResourcesManager.printLogs("Resource [" + resourceName + "] deleted.", Level.FINE, LOGGER, logger);
    }

    /**
     * Handles updating an existing resource or creating a new one.
     */
    private void handleUpdateResource(LockableResourcesManager lrm, PrintStream logger) {
        String resourceName = step.getResource();
        LockableResource resource = lrm.fromName(resourceName);

        // Create resource if it doesn't exist and createResource is true
        if (resource == null) {
            if (step.isCreateResource()) {
                lrm.createResource(resourceName);
                resource = lrm.fromName(resourceName);
                if (resource != null) {
                    // Make it persistent (not ephemeral) since it was explicitly created
                    resource.setEphemeral(false);
                    LockableResourcesManager.printLogs(
                            "Resource [" + resourceName + "] created.", Level.FINE, LOGGER, logger);
                }
            } else {
                LockableResourcesManager.printLogs(
                        "Resource [" + resourceName + "] does not exist. Use createResource: true to create it.",
                        Level.WARNING,
                        LOGGER,
                        logger);
                throw new IllegalStateException(Messages.UpdateLockStep_error_resourceNotFound(resourceName));
            }
        }

        if (resource == null) {
            throw new IllegalStateException(Messages.UpdateLockStep_error_resourceNotFound(resourceName));
        }

        // Handle labels
        updateLabels(resource, logger);

        // Handle note
        if (step.getSetNote() != null) {
            resource.setNote(step.getSetNote());
            LockableResourcesManager.printLogs(
                    "Resource [" + resourceName + "] note updated.", Level.FINE, LOGGER, logger);
        }

        // Handle disabled state. Enabling a resource also lets waiting builds take it.
        if (step.isDisabledCauseSet()) {
            lrm.setDisabledCause(resource, step.getDisabledCause());
            if (resource.isDisabled()) {
                LockableResourcesManager.printLogs(
                        "Resource [" + resourceName + "] disabled: " + resource.getDisabledCause(),
                        Level.FINE,
                        LOGGER,
                        logger);
            } else {
                LockableResourcesManager.printLogs(
                        "Resource [" + resourceName + "] enabled.", Level.FINE, LOGGER, logger);
            }
        }

        lrm.save();
        LockableResourcesManager.printLogs("Resource [" + resourceName + "] updated.", Level.FINE, LOGGER, logger);
    }

    /**
     * Updates labels on the resource based on step configuration.
     */
    private void updateLabels(LockableResource resource, PrintStream logger) {
        String resourceName = resource.getName();

        if (step.getSetLabels() != null) {
            // setLabels replaces all existing labels
            List<String> newLabels = parseLabels(step.getSetLabels());
            resource.setLabelsFromString(String.join(" ", newLabels));
            LockableResourcesManager.printLogs(
                    "Resource [" + resourceName + "] labels set to: " + newLabels, Level.FINE, LOGGER, logger);
        } else if (step.getAddLabels() != null || step.getRemoveLabels() != null) {
            // addLabels/removeLabels modify existing labels
            List<String> currentLabels = new ArrayList<>(resource.getLabelsAsList());

            if (step.getAddLabels() != null) {
                List<String> labelsToAdd = parseLabels(step.getAddLabels());
                for (String label : labelsToAdd) {
                    if (!currentLabels.contains(label)) {
                        currentLabels.add(label);
                    }
                }
                LockableResourcesManager.printLogs(
                        "Resource [" + resourceName + "] added labels: " + labelsToAdd, Level.FINE, LOGGER, logger);
            }

            if (step.getRemoveLabels() != null) {
                List<String> labelsToRemove = parseLabels(step.getRemoveLabels());
                currentLabels.removeAll(labelsToRemove);
                LockableResourcesManager.printLogs(
                        "Resource [" + resourceName + "] removed labels: " + labelsToRemove,
                        Level.FINE,
                        LOGGER,
                        logger);
            }

            resource.setLabelsFromString(currentLabels.stream().collect(Collectors.joining(" ")));
        }
    }

    /**
     * Parses a whitespace-separated label string into a list of labels.
     */
    private List<String> parseLabels(String labels) {
        if (labels == null || labels.trim().isEmpty()) {
            return new ArrayList<>();
        }
        return Arrays.stream(labels.trim().split("\\s+"))
                .filter(l -> !l.isEmpty())
                .collect(Collectors.toList());
    }
}
