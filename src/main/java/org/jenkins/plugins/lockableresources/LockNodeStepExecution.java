package org.jenkins.plugins.lockableresources;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.model.Node;
import java.util.ArrayList;
import java.util.List;
import jenkins.model.Jenkins;

/** Helper: turns a lockNode() request into a normal lock() request over node resources only. */
final class LockNodeStepExecution {

    private LockNodeStepExecution() {}

    /**
     * @param currentNode the node of the enclosing node block, or null outside of it. Only used when the step has
     *     neither a node name nor a label.
     */
    static LockStep toLockStep(LockNodeStep step, @CheckForNull Node currentNode) {
        String node = step.getNode();
        String label = step.getLabel();

        if (node == null && label == null) {
            if (currentNode == null) {
                throw new IllegalArgumentException("lockNode: specify a node name or a label,"
                        + " or call lockNode() inside a node block to lock the current node.");
            }
            if (currentNode instanceof Jenkins) {
                throw new IllegalArgumentException("lockNode: the built-in node is not a mirrored node resource."
                        + " Specify a node name or a label, or call lockNode() inside a node block on an agent.");
            }
            // node resources are mirrored under the node name, see NodesMirror
            node = currentNode.getNodeName();
        }
        if (node != null && label != null) {
            throw new IllegalArgumentException("lockNode: node name and label are mutually exclusive.");
        }

        LockableResourcesManager lrm = LockableResourcesManager.get();
        List<String> candidates = new ArrayList<>();

        synchronized (LockableResourcesManager.syncResources) {
            if (node != null) {
                LockableResource r = lrm.fromName(node);
                if (r == null || !r.isNodeResource()) {
                    throw new IllegalArgumentException("lockNode: '" + node
                            + "' is not a mirrored node resource. Enable node mirroring and check the node name.");
                }
                candidates.add(r.getName());
            } else {
                for (LockableResource r : lrm.getReadOnlyResources()) {
                    if (r.isNodeResource() && r.isValidLabel(label)) {
                        candidates.add(r.getName());
                    }
                }
                if (candidates.isEmpty()) {
                    throw new IllegalArgumentException("lockNode: no node resource has label '" + label + "'.");
                }
            }
        }

        LockStep lock = new LockStep(null);
        lock.setCandidates(candidates);
        // by name: lock that one node; by label: lock 'quantity' of the matching nodes
        lock.setQuantity(node != null ? 0 : Math.max(1, step.getQuantity()));
        lock.setVariable(step.getVariable());
        lock.setReason(step.getReason());
        return lock;
    }
}
