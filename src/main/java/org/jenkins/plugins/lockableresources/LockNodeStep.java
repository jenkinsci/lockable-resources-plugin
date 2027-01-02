package org.jenkins.plugins.lockableresources;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import hudson.Extension;
import hudson.Util;
import hudson.model.Node;
import hudson.model.TaskListener;
import java.io.Serializable;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/**
 * lockNode('agent-1') { ... } or lockNode(label: 'hw-s7', quantity: 1) { ... }
 *
 * <p>Inside a node block, lockNode() with no name and no label locks the current node.
 */
public class LockNodeStep extends Step implements Serializable {

    private static final long serialVersionUID = 1L;

    @CheckForNull
    private final String node;

    @CheckForNull
    private String label;

    private int quantity = 1;

    private String variable = "LOCKED_NODE";

    @CheckForNull
    private String reason;

    @DataBoundConstructor
    public LockNodeStep(@Nullable String node) {
        this.node = Util.fixEmptyAndTrim(node);
    }

    @CheckForNull
    public String getNode() {
        return node;
    }

    @CheckForNull
    public String getLabel() {
        return label;
    }

    @DataBoundSetter
    public void setLabel(@Nullable String label) {
        this.label = Util.fixEmptyAndTrim(label);
    }

    public int getQuantity() {
        return quantity;
    }

    @DataBoundSetter
    public void setQuantity(int quantity) {
        this.quantity = quantity;
    }

    public String getVariable() {
        return variable;
    }

    @DataBoundSetter
    public void setVariable(@Nullable String variable) {
        String v = Util.fixEmptyAndTrim(variable);
        this.variable = v == null ? "LOCKED_NODE" : v;
    }

    @CheckForNull
    public String getReason() {
        return reason;
    }

    @DataBoundSetter
    public void setReason(@Nullable String reason) {
        this.reason = Util.fixEmptyAndTrim(reason);
    }

    @Override
    public StepExecution start(StepContext context) throws Exception {
        // With no node name and no label, default to the node of the enclosing node block (null outside of it).
        Node currentNode = node == null && label == null ? context.get(Node.class) : null;
        // Build a normal lock() step that only contains node resources, then run it.
        LockStep lock = LockNodeStepExecution.toLockStep(this, currentNode);
        return new LockStepExecution(lock, context);
    }

    @Extension
    public static final class DescriptorImpl extends StepDescriptor {

        @Override
        public String getFunctionName() {
            return "lockNode";
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return "Lock a node";
        }

        @Override
        public boolean takesImplicitBlockArgument() {
            return true;
        }

        @Override
        public Set<Class<?>> getRequiredContext() {
            return Collections.singleton(TaskListener.class);
        }

        /**
         * A node name or label that is passed but empty, for example lockNode('') or lockNode(env.UNSET_VARIABLE),
         * fails here when no other selector is given. Without this check it would look like a missing argument and
         * lock the current node. An empty value next to a real one, for example lockNode(node: '', label: 'hw'),
         * still works as before.
         */
        @Override
        public Step newInstance(Map<String, Object> arguments) throws Exception {
            boolean nodeGiven = arguments.containsKey("node");
            boolean labelGiven = arguments.containsKey("label");
            if ((nodeGiven || labelGiven) && isBlank(arguments.get("node")) && isBlank(arguments.get("label"))) {
                throw new IllegalArgumentException(
                        nodeGiven
                                ? "lockNode: the node name is empty. Pass a node name, or call lockNode() with no"
                                        + " argument inside a node block to lock the current node."
                                : "lockNode: the label is empty.");
            }
            return super.newInstance(arguments);
        }

        private static boolean isBlank(Object value) {
            return Util.fixEmptyAndTrim(Objects.toString(value, null)) == null;
        }
    }
}
