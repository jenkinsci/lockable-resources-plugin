package org.jenkins.plugins.lockableresources;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import hudson.Extension;
import hudson.Util;
import hudson.model.TaskListener;
import java.io.Serializable;
import java.util.Collections;
import java.util.Set;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/**
 * lockNode('agent-1') { ... } or lockNode(label: 'hw-s7', quantity: 1) { ... }. With a label, online nodes are picked
 * first; {@code skipOffline: true} never picks an offline node.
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

    private boolean skipOffline;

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

    /**
     * With a label, whether nodes that are offline are never picked. The step then waits until enough matching nodes
     * are online and free. When false (default), online nodes are picked first and an offline node only when no
     * online one is free. Not used when a node is named.
     *
     * @since TODO
     */
    public boolean isSkipOffline() {
        return skipOffline;
    }

    /** @since TODO */
    @DataBoundSetter
    public void setSkipOffline(boolean skipOffline) {
        this.skipOffline = skipOffline;
    }

    @Override
    public StepExecution start(StepContext context) {
        // Build a normal lock() step that only contains node resources, then run it.
        LockStep lock = LockNodeStepExecution.toLockStep(this);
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
    }
}
