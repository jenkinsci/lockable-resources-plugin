package org.jenkins.plugins.lockableresources;

import java.util.ArrayList;
import java.util.List;

/** Helper: turns a lockNode() request into a normal lock() request over node resources only. */
final class LockNodeStepExecution {

    private LockNodeStepExecution() {}

    static LockStep toLockStep(LockNodeStep step) {
        String node = step.getNode();
        String label = step.getLabel();

        if (node == null && label == null) {
            throw new IllegalArgumentException("lockNode: specify a node name or a label.");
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
