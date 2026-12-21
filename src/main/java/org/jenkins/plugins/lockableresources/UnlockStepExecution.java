/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import hudson.AbortException;
import hudson.model.Run;
import hudson.model.TaskListener;
import java.io.IOException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jenkins.plugins.lockableresources.LockableResourcesManager.EarlyUnlockResult;
import org.jenkins.plugins.lockableresources.actions.LockedResourcesBuildAction;
import org.jenkinsci.plugins.workflow.actions.ArgumentsAction;
import org.jenkinsci.plugins.workflow.graph.BlockStartNode;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.steps.AbstractStepExecutionImpl;
import org.jenkinsci.plugins.workflow.steps.StepContext;

/**
 * Execution of the {@link UnlockStep}: releases the named resources that the lock blocks enclosing the
 * step hold, and completes right away. Resources held by any other lock block, of this build or of
 * another one, are left alone. The lock block that took a released resource does not release it again
 * when it ends, because the block no longer holds it.
 */
public class UnlockStepExecution extends AbstractStepExecutionImpl {

    private static final long serialVersionUID = 1L;
    private static final Logger LOGGER = Logger.getLogger(UnlockStepExecution.class.getName());

    private final UnlockStep step;

    public UnlockStepExecution(UnlockStep step, StepContext context) {
        super(context);
        this.step = step;
    }

    @Override
    public boolean start() throws Exception {
        step.validate();
        PrintStream logger = getContext().get(TaskListener.class).getLogger();
        Run<?, ?> run = getContext().get(Run.class);
        FlowNode node = getContext().get(FlowNode.class);
        if (node == null) {
            throw new IOException("No flow node for the unlock step of " + run.getExternalizableId());
        }
        LockableResourcesManager lrm = LockableResourcesManager.get();

        String forced = lrm.getForcedServerId();
        if (forced != null && !forced.trim().isEmpty()) {
            // in delegated mode every lock goes to the remote server, so this build holds no local resources
            throw new AbortException(Messages.UnlockStep_error_notSupportedForRemoteLocks());
        }

        Set<String> enclosingEntries = new LinkedHashSet<>();
        for (BlockStartNode block : node.iterateEnclosingBlocks()) {
            if (isRemoteLockBlock(block)) {
                throw new AbortException(Messages.UnlockStep_error_notSupportedForRemoteLocks());
            }
            enclosingEntries.add(LockableResource.shareHolderEntry(run.getExternalizableId(), block.getId()));
        }

        List<String> names = step.getResourceNames();
        Map<String, EarlyUnlockResult> results = lrm.unlockEnclosingHolds(names, run, enclosingEntries);
        List<String> released = new ArrayList<>();
        for (Map.Entry<String, EarlyUnlockResult> result : results.entrySet()) {
            String name = result.getKey();
            String reason = switch (result.getValue()) {
                case RELEASED -> null;
                case NOT_HELD -> "is not locked by a lock block around this step";
                case SHARED_WITH_ANOTHER_BUILD -> "is shared with another build";
                case HELD_BY_ANOTHER_BLOCK -> "is also held by another lock block of this build";
            };
            if (reason == null) {
                released.add(name);
            } else {
                LockableResourcesManager.printLogs(
                        "Resource [" + name + "] " + reason + ", nothing to unlock", Level.INFO, LOGGER, logger);
            }
        }
        if (!released.isEmpty()) {
            LockedResourcesBuildAction.addLog(run, released, "unlocked", step.toString());
            LockableResourcesManager.printLogs(
                    "Lock released early at "
                            + LockableResource.createTimestampFormat().format(new Date())
                            + ", resources: " + LockStepExecution.formatResourceNames(released),
                    Level.INFO,
                    LOGGER,
                    logger);
        }
        getContext().onSuccess(null);
        return true;
    }

    /** True for a {@code lock(serverId: ...)} block: its resources are held on another controller. */
    private static boolean isRemoteLockBlock(BlockStartNode block) {
        if (!"lock".equals(block.getDisplayFunctionName())) {
            return false;
        }
        Object serverId = ArgumentsAction.getArguments(block).get("serverId");
        return serverId != null && !serverId.toString().trim().isEmpty();
    }
}
