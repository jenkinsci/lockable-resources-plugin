package org.jenkins.plugins.lockableresources;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.EnvVars;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.model.AutoCompletionCandidates;
import hudson.model.Item;
import hudson.model.TaskListener;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.io.PrintStream;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;

public class LockStep extends Step implements Serializable {
    private static final Logger LOG = Logger.getLogger(LockStep.class.getName());

    private static final long serialVersionUID = -953609907239674360L;

    /** A {@code ${NAME}} or {@code ${env.NAME}} reference, see {@link #expandVariables}. */
    private static final Pattern VARIABLE_REFERENCE = Pattern.compile("\\$\\{(?:env\\.)?([A-Za-z_][A-Za-z0-9_]*)}");

    /** Characters that would change a label expression if a variable value brought them in. */
    private static final Pattern LABEL_OPERATOR = Pattern.compile("[\\s&|!()<>\"']");

    private String group;

    /** @since TODO */
    public String getGroup() {
        return LockableResource.normalizeGroup(group);
    }

    /** @since TODO */
    @DataBoundSetter
    public void setGroup(@Nullable String group) {
        this.group = hudson.Util.fixEmptyAndTrim(group);
    }

    /** @since TODO */
    public boolean isGroupOnly() {
        return group != null
                && resource == null
                && label == null
                && candidates == null
                && (extra == null || extra.isEmpty());
    }

    @CheckForNull
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public String resource = null;

    @CheckForNull
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public String label = null;

    /** The reason why this resource is being locked, displayed in the UI while locked. */
    @CheckForNull
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public String reason = null;

    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public int quantity = 0;

    /** name of environment variable to store locked resources in */
    @CheckForNull
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public String variable = null;

    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public boolean inversePrecedence = false;

    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public String resourceSelectStrategy = ResourceSelectStrategy.SEQUENTIAL.name();

    /**
     * Access mode in which the resource(s) are locked: {@code WRITE} (default, exclusive) or
     * {@code READ} (shared).
     */
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public String access = LockMode.WRITE.name();

    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public boolean skipIfLocked = false;

    @CheckForNull
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public String serverId = null;

    @CheckForNull
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public List<LockStepResource> extra = null;

    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public int priority = 0;

    /**
     * Timeout in the specified {@link #timeoutUnit} for waiting to acquire the resource.
     * 0 means no timeout (wait indefinitely). When the timeout expires, the step fails
     * with an exception instead of waiting forever.
     */
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public long timeoutForAllocateResource = 0;

    /**
     * Time unit for {@link #timeoutForAllocateResource}. Defaults to MINUTES.
     */
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public String timeoutUnit = "MINUTES";

    /**
     * Share id of this lock block. A block with a share id joins a hold of the same resources taken
     * under the same share id by this build or one of its upstream builds, instead of waiting for it.
     * Only named resources can be shared.
     */
    @CheckForNull
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Same style as the other fields.")
    public String shareId = null;

    /**
     * Optional list of resource names to pick from, in list order. Without a quantity all listed resources are
     * locked, like named resources; with a quantity the first free ones that exist are locked. Mutually exclusive
     * with {@link #resource} and {@link #label}. Not supported for remote locks.
     */
    @CheckForNull
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public List<String> candidates = null;

    /**
     * Seconds the resources stay locked after the lock block ends normally or fails, e.g. for a
     * license cooldown. The pipeline continues right away. 0 (default) releases them immediately.
     */
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public long onReleaseDelay = 0;

    /**
     * Seconds the resources stay locked after the build is aborted inside the lock block.
     * 0 (default) releases them immediately.
     */
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public long onCancelDelay = 0;

    /**
     * When true, a resource that this step creates because it locks a name that does not exist is a
     * regular resource and stays after the block releases it. When false (default) it is ephemeral, unless
     * the global {@link LockableResourcesManager#isKeepEphemeralResources()} option is enabled.
     */
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Same style as the other fields.")
    public boolean keepResource = false;

    /**
     * When true, {@code ${NAME}} and {@code ${env.NAME}} in the resource names, labels and candidates of this
     * step, {@link #extra} included, are replaced with the value of the environment variable NAME when the step
     * starts. False (default) keeps them as written.
     */
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Same style as the other fields.")
    public boolean expandVariables = false;

    // it should be LockStep() - without params. But keeping this for backward compatibility
    // so `lock('resource1')` still works and `lock(label: 'label1', quantity: 3)` works too (resource
    // is not required)
    @DataBoundConstructor
    public LockStep(@Nullable String resource) {
        if (resource != null && !resource.trim().isEmpty()) {
            if (!resource.equals(resource.trim())) {
                LOG.warning("The provided 'resource' should not start or end with spaces.");
            }
            this.resource = resource.trim();
        }
    }

    @DataBoundSetter
    public void setInversePrecedence(boolean inversePrecedence) {
        this.inversePrecedence = inversePrecedence;
    }

    @DataBoundSetter
    public void setResourceSelectStrategy(String resourceSelectStrategy) {
        if (resourceSelectStrategy != null && !resourceSelectStrategy.isEmpty()) {
            // Validate the strategy is valid
            try {
                ResourceSelectStrategy.valueOf(resourceSelectStrategy.toUpperCase(Locale.ENGLISH));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(Messages.error_invalidResourceSelectionStrategy(
                        resourceSelectStrategy,
                        Arrays.stream(ResourceSelectStrategy.values())
                                .map(Enum::toString)
                                .map(s -> s.toLowerCase(Locale.ENGLISH))
                                .collect(Collectors.joining(", "))));
            }
            this.resourceSelectStrategy = resourceSelectStrategy;
        }
    }

    public String getAccess() {
        return LockMode.parse(access).name();
    }

    @DataBoundSetter
    public void setAccess(@Nullable String access) {
        this.access = LockMode.parse(access).name();
    }

    @DataBoundSetter
    public void setSkipIfLocked(boolean skipIfLocked) {
        this.skipIfLocked = skipIfLocked;
    }

    @DataBoundSetter
    public void setServerId(String serverId) {
        if (serverId != null && !serverId.trim().isEmpty()) {
            if (!serverId.equals(serverId.trim())) {
                LOG.warning("The provided 'serverId' should not start or end with spaces.");
            }
            this.serverId = serverId.trim();
        }
    }

    @DataBoundSetter
    public void setLabel(String label) {
        if (label != null && !label.trim().isEmpty()) {
            if (!label.equals(label.trim())) {
                LOG.warning("The provided 'label' should not start or end with spaces.");
            }
            this.label = label.trim();
        }
    }

    @DataBoundSetter
    public void setReason(String reason) {
        if (reason != null && !reason.trim().isEmpty()) {
            this.reason = reason.trim();
        }
    }

    @DataBoundSetter
    public void setVariable(String variable) {
        if (variable != null && !variable.trim().isEmpty()) {
            if (!variable.equals(variable.trim())) {
                LOG.warning("The provided 'variable' should not start or end with spaces.");
            }
            this.variable = variable.trim();
        }
    }

    @DataBoundSetter
    public void setQuantity(int quantity) {
        this.quantity = quantity;
    }

    @DataBoundSetter
    public void setPriority(int priority) {
        this.priority = priority;
    }

    @DataBoundSetter
    public void setExtra(@CheckForNull List<LockStepResource> extra) {
        this.extra = extra;
    }

    @DataBoundSetter
    public void setTimeoutForAllocateResource(long timeoutForAllocateResource) {
        this.timeoutForAllocateResource = Math.max(0, timeoutForAllocateResource);
    }

    @DataBoundSetter
    public void setTimeoutUnit(String timeoutUnit) {
        if (timeoutUnit != null && !timeoutUnit.trim().isEmpty()) {
            // Validate it is a valid TimeUnit name
            try {
                java.util.concurrent.TimeUnit.valueOf(timeoutUnit.toUpperCase(Locale.ENGLISH));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Invalid timeoutUnit: " + timeoutUnit);
            }
            this.timeoutUnit = timeoutUnit.toUpperCase(Locale.ENGLISH);
        }
    }

    @DataBoundSetter
    public void setShareId(String shareId) {
        if (shareId != null && !shareId.trim().isEmpty()) {
            if (!shareId.equals(shareId.trim())) {
                LOG.warning("The provided 'shareId' should not start or end with spaces.");
            }
            this.shareId = shareId.trim();
        }
    }

    @DataBoundSetter
    public void setCandidates(@CheckForNull List<String> candidates) {
        this.candidates = LockStepResource.cleanCandidates(candidates);
    }

    @DataBoundSetter
    public void setOnReleaseDelay(long onReleaseDelay) {
        this.onReleaseDelay = Math.max(0, onReleaseDelay);
    }

    @DataBoundSetter
    public void setOnCancelDelay(long onCancelDelay) {
        this.onCancelDelay = Math.max(0, onCancelDelay);
    }

    public boolean isKeepResource() {
        return keepResource;
    }

    @DataBoundSetter
    public void setKeepResource(boolean keepResource) {
        this.keepResource = keepResource;
    }

    public boolean isExpandVariables() {
        return expandVariables;
    }

    @DataBoundSetter
    public void setExpandVariables(boolean expandVariables) {
        this.expandVariables = expandVariables;
    }

    @Extension
    public static final class DescriptorImpl extends StepDescriptor {

        @Override
        public String getFunctionName() {
            return "lock";
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.LockStep_displayName();
        }

        /** @since TODO */
        @RequirePOST
        public FormValidation doCheckGroup(
                @QueryParameter String value,
                @QueryParameter String resource,
                @QueryParameter String label,
                @AncestorInPath Item item) {
            return LockStepResource.DescriptorImpl.checkGroup(value, resource, label, item);
        }

        @Override
        public boolean takesImplicitBlockArgument() {
            return true;
        }

        @RequirePOST
        public AutoCompletionCandidates doAutoCompleteResource(
                @QueryParameter String value, @AncestorInPath Item item) {
            if (!LockStepResource.DescriptorImpl.hasConfigurePermission(item)) {
                return new AutoCompletionCandidates();
            }
            return RequiredResourcesProperty.DescriptorImpl.doAutoCompleteResourceNames(value, item);
        }

        @RequirePOST
        public AutoCompletionCandidates doAutoCompleteLabel(@QueryParameter String value, @AncestorInPath Item item) {
            return ExtensionList.lookupSingleton(LockStepResource.DescriptorImpl.class)
                    .doAutoCompleteLabel(value, item);
        }

        @RequirePOST
        public ListBoxModel doFillResourceSelectStrategyItems(@AncestorInPath Item item) {
            ListBoxModel items = new ListBoxModel();
            if (!LockStepResource.DescriptorImpl.hasConfigurePermission(item)) {
                return items;
            }
            for (ResourceSelectStrategy resSelStrategy : ResourceSelectStrategy.values()) {
                items.add(resSelStrategy.name());
            }
            return items;
        }

        @RequirePOST
        public ListBoxModel doFillAccessItems(@AncestorInPath Item item) {
            ListBoxModel items = new ListBoxModel();
            if (!LockStepResource.DescriptorImpl.hasConfigurePermission(item)) {
                return items;
            }
            for (LockMode mode : LockMode.values()) {
                items.add(mode.getDisplayName(), mode.name());
            }
            return items;
        }

        @RequirePOST
        public static FormValidation doCheckAccess(@QueryParameter String value, @AncestorInPath Item item) {
            if (!LockStepResource.DescriptorImpl.hasConfigurePermission(item)) {
                return FormValidation.ok();
            }
            if (value != null && !value.trim().isEmpty()) {
                try {
                    LockMode.parse(value);
                } catch (IllegalArgumentException e) {
                    return FormValidation.error(e.getMessage());
                }
            }
            return FormValidation.ok();
        }

        @RequirePOST
        public static FormValidation doCheckLabel(
                @QueryParameter String value, @QueryParameter String resource, @AncestorInPath Item item) {
            return LockStepResource.DescriptorImpl.doCheckLabel(value, resource, item);
        }

        @RequirePOST
        public static FormValidation doCheckResource(
                @QueryParameter String value, @QueryParameter String label, @AncestorInPath Item item) {
            return LockStepResource.DescriptorImpl.doCheckLabel(label, value, item);
        }

        @RequirePOST
        public static FormValidation doCheckResourceSelectStrategy(
                @QueryParameter String resourceSelectStrategy, @AncestorInPath Item item) {
            if (!LockStepResource.DescriptorImpl.hasConfigurePermission(item)) {
                return FormValidation.ok();
            }
            if (resourceSelectStrategy != null && !resourceSelectStrategy.isEmpty()) {
                try {
                    ResourceSelectStrategy.valueOf(resourceSelectStrategy.toUpperCase(Locale.ENGLISH));
                } catch (IllegalArgumentException e) {
                    return FormValidation.error(Messages.error_invalidResourceSelectionStrategy(
                            resourceSelectStrategy,
                            Arrays.stream(ResourceSelectStrategy.values())
                                    .map(Enum::toString)
                                    .map(strategy -> strategy.toLowerCase(Locale.ENGLISH))
                                    .collect(Collectors.joining(", "))));
                }
            }
            return FormValidation.ok();
        }

        @RequirePOST
        public ListBoxModel doFillTimeoutUnitItems(@AncestorInPath Item item) {
            ListBoxModel items = new ListBoxModel();
            if (!LockStepResource.DescriptorImpl.hasConfigurePermission(item)) {
                return items;
            }
            items.add("Seconds", "SECONDS");
            items.add("Minutes", "MINUTES");
            items.add("Hours", "HOURS");
            return items;
        }

        @Override
        public Set<Class<?>> getRequiredContext() {
            return Collections.singleton(TaskListener.class);
        }
    }

    @Override
    public String toString() {
        if (extra != null && !extra.isEmpty()) {
            return getResources().stream()
                    .map(res -> "{" + res.toString() + "}")
                    .collect(Collectors.joining(","));
        } else if (isGroupOnly()) {
            return "Group: " + getGroup() + (quantity > 0 ? ", Quantity: " + quantity : "");
        } else if (resource != null || label != null || candidates != null) {
            String ret = LockStepResource.toString(resource, label, candidates, quantity, reason);
            if (!ResourceGroup.DEFAULT_NAME.equals(getGroup())) {
                ret += ", Group: " + getGroup();
            }
            if (this.priority != 0) {
                ret += ", Priority: " + this.priority;
            }
            if (this.shareId != null) {
                ret += ", Share id: " + this.shareId;
            }
            if (LockMode.parse(this.access) == LockMode.READ) {
                ret += ", Access: READ";
            }
            if (this.keepResource) {
                ret += ", Keep resource: true";
            }
            return ret;
        } else {
            return "nothing";
        }
    }

    // -------------------------------------------------------------------------
    /** Label and resource are mutual exclusive. */
    public void validate(boolean allowEmptyOrNullValues) {
        // Validate access first in case it was assigned directly on the public field.
        LockMode.parse(access);
        // First, so that a wrong combination is reported as such and not as e.g. a missing label.
        validateShareId();
        LockStepResource.validate(
                resource,
                label,
                candidates,
                resourceSelectStrategy,
                isGroupOnly() || (extra != null && !extra.isEmpty()),
                priority,
                inversePrecedence,
                allowEmptyOrNullValues);
        if (extra != null) {
            for (LockStepResource selector : extra) {
                selector.validate(allowEmptyOrNullValues || group != null, getGroup());
            }
        }
        LockableResourcesManager lrm = LockableResourcesManager.get();
        for (LockStepResource selector : getResources()) {
            selector.validate(allowEmptyOrNullValues);
            if (selector.candidates == null) {
                // with the wait option a resource with this label may still be added; the group is checked above
                if (selector.label == null || !lrm.isWaitForMissingLabels()) {
                    lrm.validateGroup(selector.resource, selector.label, selector.getGroup());
                }
            } else if (selector.quantity <= 0) {
                // without a quantity, candidates are locked like named resources
                for (String name : selector.candidates) {
                    lrm.validateGroup(name, null, selector.getGroup());
                }
            } else {
                // with a quantity, candidates outside the group are skipped when resources are picked
                lrm.validateGroupExists(selector.getGroup());
            }
        }
    }

    /**
     * A share id is only allowed on named, local resources: the shared hold is matched resource by
     * resource, so a label, candidates, a quantity or a remote server cannot be combined with it.
     */
    void validateShareId() {
        if (shareId == null) {
            return;
        }
        if (label != null) {
            throw new IllegalArgumentException(Messages.error_shareIdWithLabel());
        }
        if (candidates != null) {
            throw new IllegalArgumentException(Messages.error_shareIdWithCandidates());
        }
        if (quantity != 0) {
            throw new IllegalArgumentException(Messages.error_shareIdWithQuantity());
        }
        if (serverId != null) {
            throw new IllegalArgumentException(Messages.error_shareIdWithServerId());
        }
        if (isGroupOnly()) {
            throw new IllegalArgumentException(Messages.error_shareIdWithGroupOnly());
        }
        if (LockMode.parse(access) == LockMode.READ) {
            throw new IllegalArgumentException(Messages.error_shareIdWithReadAccess());
        }
        if (extra != null) {
            for (LockStepResource e : extra) {
                if (e.getAccess() != null && LockMode.parse(e.getAccess()) == LockMode.READ) {
                    throw new IllegalArgumentException(Messages.error_shareIdWithReadAccess());
                }
                if (e.candidates != null) {
                    throw new IllegalArgumentException(Messages.error_shareIdWithCandidates());
                }
                if (e.resource == null && e.label == null && (e.getGroup() != null || group != null)) {
                    throw new IllegalArgumentException(Messages.error_shareIdWithGroupOnly());
                }
                if (e.label != null || e.quantity != 0) {
                    throw new IllegalArgumentException(Messages.error_shareIdWithExtraLabelOrQuantity());
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    /**
     * Replaces {@code ${NAME}} and {@code ${env.NAME}} in the resource names, labels and candidates of this
     * step, {@link #extra} included, with the value of the environment variable NAME. Does nothing unless
     * {@link #expandVariables} is set.
     *
     * <p>Declarative evaluates a double-quoted {@code options} argument when the pipeline model is built,
     * before the axis variables of a {@code matrix} cell are set. A single-quoted {@code 'LOCK_${PLATFORM}'}
     * reaches this step unchanged and is expanded here, when the axis variables are set.
     *
     * <p>A reference to a variable that is not set stays as it is. A value used in a label must not contain
     * whitespace or label operators, so that it cannot change the label expression. Expanded resource names and
     * candidates are trimmed like the setters do.
     *
     * @throws IllegalArgumentException when a value cannot be used in a label, a name contains a line break, or
     *     a name or label expands to an empty text
     */
    void expandVariables(@CheckForNull EnvVars env, @CheckForNull PrintStream logger) {
        if (!expandVariables || env == null) {
            return;
        }
        resource = expand(resource, false, env, logger);
        label = expand(label, true, env, logger);
        candidates = LockStepResource.cleanCandidates(expandAll(candidates, env, logger));
        if (extra != null) {
            for (LockStepResource selector : extra) {
                selector.resource = expand(selector.resource, false, env, logger);
                selector.label = expand(selector.label, true, env, logger);
                selector.candidates = LockStepResource.cleanCandidates(expandAll(selector.candidates, env, logger));
            }
        }
    }

    @CheckForNull
    private static List<String> expandAll(
            @CheckForNull List<String> names, @NonNull EnvVars env, @CheckForNull PrintStream logger) {
        if (names == null) {
            return null;
        }
        List<String> expanded = new ArrayList<>();
        for (String name : names) {
            expanded.add(expand(name, false, env, logger));
        }
        return expanded;
    }

    @CheckForNull
    private static String expand(
            @CheckForNull String value, boolean isLabel, @NonNull EnvVars env, @CheckForNull PrintStream logger) {
        if (value == null || !value.contains("${")) {
            return value;
        }
        Matcher matcher = VARIABLE_REFERENCE.matcher(value);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            String replacement = env.get(name);
            if (replacement == null) {
                replacement = matcher.group();
            } else if (isLabel && (LABEL_OPERATOR.matcher(replacement).find() || replacement.endsWith("-"))) {
                // a trailing '-' could form the '->' operator with the text after the reference
                throw new IllegalArgumentException(Messages.error_variableValueNotAllowedInLabel(name, replacement));
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        String expanded = sb.toString();
        if (expanded.equals(value)) {
            return value;
        }
        if (!isLabel) {
            // a name is normalised like the setters do it
            if (expanded.indexOf('\n') >= 0 || expanded.indexOf('\r') >= 0) {
                throw new IllegalArgumentException(Messages.error_variableExpandsToLineBreak(value));
            }
            expanded = expanded.trim();
        }
        if (expanded.trim().isEmpty()) {
            throw new IllegalArgumentException(Messages.error_variableExpandsToEmptyValue(value));
        }
        LockableResourcesManager.printLogs("Expanded [" + value + "] to [" + expanded + "]", Level.FINE, LOG, logger);
        return expanded;
    }

    // -------------------------------------------------------------------------
    public List<LockStepResource> getResources() {
        List<LockStepResource> resources = new ArrayList<>();
        if (resource != null || label != null || candidates != null || isGroupOnly()) {
            LockStepResource main = new LockStepResource(resource, label, quantity, reason);
            main.candidates = candidates;
            main.setGroup(getGroup());
            main.setAccess(getAccess());
            resources.add(main);
        }

        if (extra != null) {
            for (LockStepResource selector : extra) {
                LockStepResource resolved =
                        new LockStepResource(selector.resource, selector.label, selector.quantity, selector.reason);
                resolved.candidates = selector.candidates;
                resolved.setGroup(selector.getGroup() == null ? getGroup() : selector.getGroup());
                resolved.setAccess(selector.getAccess() == null ? getAccess() : selector.getAccess());
                resources.add(resolved);
            }
        }
        return resources;
    }

    @Override
    public StepExecution start(StepContext context) {
        return new LockStepExecution(this, context);
    }
}
