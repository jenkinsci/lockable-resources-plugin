/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AutoCompletionCandidates;
import hudson.model.Item;
import hudson.model.Run;
import hudson.model.TaskListener;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;

/**
 * Pipeline step that releases resources the current build holds, before the {@code lock} block that took
 * them ends. The other resources of that block stay locked.
 *
 * <pre>
 * lock(resource: 'main-app', extra: [[resource: 'health-check']]) {
 *   unlock(resource: 'health-check')
 *   build job: 'health-check'
 * }
 * </pre>
 *
 * <p>It takes the same {@code resource} and {@code extra} arguments as {@code lock}, but only resource
 * names.
 *
 * @since TODO
 */
public class UnlockStep extends Step implements Serializable {

    private static final long serialVersionUID = 1L;

    @CheckForNull
    private String resource;

    @CheckForNull
    private List<LockStepResource> extra;

    @DataBoundConstructor
    public UnlockStep(@CheckForNull String resource) {
        this.resource = Util.fixEmptyAndTrim(resource);
    }

    @CheckForNull
    public String getResource() {
        return resource;
    }

    @CheckForNull
    public List<LockStepResource> getExtra() {
        return extra;
    }

    @DataBoundSetter
    public void setExtra(@CheckForNull List<LockStepResource> extra) {
        this.extra = extra == null || extra.isEmpty() ? null : new ArrayList<>(extra);
    }

    /** Names of the resources to release, from {@code resource} and the {@code extra} entries. */
    @NonNull
    public List<String> getResourceNames() {
        List<String> names = new ArrayList<>();
        if (resource != null) {
            names.add(resource);
        }
        if (extra != null) {
            for (LockStepResource e : extra) {
                String name = Util.fixEmptyAndTrim(e.resource);
                if (name != null && !names.contains(name)) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    /**
     * The step only releases named resources. An {@code extra} entry with a label, candidates or a
     * quantity, or a step without any name, is rejected.
     *
     * @throws IllegalArgumentException if the step is not valid
     */
    public void validate() {
        boolean invalidExtra = false;
        if (extra != null) {
            for (LockStepResource e : extra) {
                if (Util.fixEmptyAndTrim(e.resource) == null
                        || e.label != null
                        || e.candidates != null
                        || e.quantity != 0) {
                    invalidExtra = true;
                }
            }
        }
        if (invalidExtra || getResourceNames().isEmpty()) {
            throw new IllegalArgumentException(Messages.UnlockStep_error_resourceNamesRequired());
        }
    }

    @Override
    public StepExecution start(StepContext context) {
        return new UnlockStepExecution(this, context);
    }

    @Override
    public String toString() {
        return "Unlock: " + String.join(", ", getResourceNames());
    }

    @Extension
    public static final class DescriptorImpl extends StepDescriptor {

        @Override
        public String getFunctionName() {
            return "unlock";
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.UnlockStep_displayName();
        }

        @Override
        public boolean takesImplicitBlockArgument() {
            return false;
        }

        @Override
        public Set<Class<?>> getRequiredContext() {
            return Set.of(TaskListener.class, Run.class);
        }

        @RequirePOST
        public AutoCompletionCandidates doAutoCompleteResource(
                @QueryParameter String value, @AncestorInPath Item item) {
            // same guard as the lock step: no permission errors in the form, and no resource names
            if (!LockStepResource.DescriptorImpl.hasConfigurePermission(item)) {
                return new AutoCompletionCandidates();
            }
            return RequiredResourcesProperty.DescriptorImpl.doAutoCompleteResourceNames(value, item);
        }
    }
}
