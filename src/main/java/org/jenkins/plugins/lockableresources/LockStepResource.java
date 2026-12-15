package org.jenkins.plugins.lockableresources;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.AutoCompletionCandidates;
import hudson.model.Descriptor;
import hudson.model.Item;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;

public class LockStepResource extends AbstractDescribableImpl<LockStepResource> implements Serializable {

    private String group;

    /** Null inherits the main lock step's group.
     * @since TODO
     */
    @CheckForNull
    public String getGroup() {
        return group;
    }

    /** @since TODO */
    @DataBoundSetter
    public void setGroup(@Nullable String group) {
        this.group = Util.fixEmptyAndTrim(group);
    }

    @CheckForNull
    public String resource = null;

    @CheckForNull
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public String label = null;

    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public int quantity = 0;

    /**
     * Resource names to pick from, in list order. Mutually exclusive with {@link #resource} and {@link #label}.
     *
     * @see LockStep#candidates
     */
    @CheckForNull
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public List<String> candidates = null;

    /** The reason why this resource is being locked, displayed in the UI while locked. */
    @CheckForNull
    @SuppressFBWarnings(value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE", justification = "Preserve API compatibility.")
    public String reason = null;

    /** Optional per-resource lock mode ({@code EXCLUSIVE} or {@code SHARED}). Null inherits the main lock step's mode. */
    @CheckForNull
    private String lockMode = null;

    /** Null inherits the main lock step's lock mode. */
    @CheckForNull
    public String getLockMode() {
        return lockMode;
    }

    @DataBoundSetter
    public void setLockMode(@Nullable String lockMode) {
        if (lockMode == null || lockMode.trim().isEmpty()) {
            this.lockMode = null;
        } else {
            this.lockMode = LockMode.parse(lockMode).name();
        }
    }

    LockStepResource(@Nullable String resource, @Nullable String label, int quantity) {
        this(resource, label, quantity, null);
    }

    LockStepResource(@Nullable String resource, @Nullable String label, int quantity, @Nullable String reason) {
        this.resource = Util.fixEmptyAndTrim(resource);
        this.label = Util.fixEmptyAndTrim(label);
        this.quantity = quantity;
        this.reason = Util.fixEmptyAndTrim(reason);
    }

    @DataBoundConstructor
    public LockStepResource(@Nullable String resource) {
        this.resource = Util.fixEmptyAndTrim(resource);
    }

    @DataBoundSetter
    public void setLabel(String label) {
        this.label = Util.fixEmptyAndTrim(label);
    }

    @DataBoundSetter
    public void setQuantity(int quantity) {
        this.quantity = quantity;
    }

    @DataBoundSetter
    public void setReason(String reason) {
        this.reason = Util.fixEmptyAndTrim(reason);
    }

    @DataBoundSetter
    public void setCandidates(@CheckForNull List<String> candidates) {
        this.candidates = cleanCandidates(candidates);
    }

    /** Trims the names and drops blank ones. Returns {@code null} when no name is left. */
    @CheckForNull
    static List<String> cleanCandidates(@CheckForNull List<String> candidates) {
        if (candidates == null) {
            return null;
        }
        List<String> names = new ArrayList<>();
        for (String name : candidates) {
            String trimmed = Util.fixEmptyAndTrim(name);
            if (trimmed != null) {
                names.add(trimmed);
            }
        }
        return names.isEmpty() ? null : names;
    }

    @Override
    public String toString() {
        if (resource == null && label == null && candidates == null && group != null) {
            return "Group: " + group + (quantity > 0 ? ", Quantity: " + quantity : "");
        }
        String description = toString(resource, label, candidates, quantity, reason);
        if (group != null && !ResourceGroup.DEFAULT_NAME.equals(group)) {
            description += ", Group: " + group;
        }
        if (lockMode != null && LockMode.parse(lockMode) == LockMode.SHARED) {
            description += ", Mode: SHARED";
        }
        return description;
    }

    public static String toString(String resource, String label, int quantity) {
        return toString(resource, label, quantity, null);
    }

    public static String toString(String resource, String label, int quantity, String reason) {
        return toString(resource, label, null, quantity, reason);
    }

    static String toString(String resource, String label, List<String> candidates, int quantity, String reason) {
        // a label takes always priority
        StringBuilder sb = new StringBuilder();
        if (candidates != null && label == null && resource == null) {
            sb.append("Candidates: ").append(candidates);
            if (quantity > 0) {
                sb.append(", Quantity: ").append(quantity);
            }
        } else if (label != null) {
            sb.append("Label: ").append(label);
            if (quantity > 0) {
                sb.append(", Quantity: ").append(quantity);
            }
        } else if (resource != null) {
            sb.append("Resource: ").append(resource);
        } else {
            return "[no resource/label specified - probably a bug]";
        }
        if (reason != null && !reason.isEmpty()) {
            sb.append(", Reason: ").append(reason);
        }
        return sb.toString();
    }

    // -------------------------------------------------------------------------
    /** Label and resource are mutual exclusive. */
    public void validate(boolean allowEmptyOrNullValues) {
        validate(allowEmptyOrNullValues, null);
    }

    void validate(boolean allowEmptyOrNullValues, @Nullable String inheritedGroup) {
        if (lockMode != null) {
            LockMode.parse(lockMode);
        }
        LockableResourcesManager.get().validateGroupExists(group == null ? inheritedGroup : group);
        validate(resource, label, candidates, null, group != null, 0, false, allowEmptyOrNullValues);
        if (resource == null && LockableResourcesManager.get().isFailFastOnInsufficientResources()) {
            if (candidates != null) {
                validateCandidatesQuantity(candidates, quantity, group == null ? inheritedGroup : group);
            } else {
                validateQuantity(label, quantity, group == null ? inheritedGroup : group);
            }
        }
    }

    // -------------------------------------------------------------------------
    /**
     * With a quantity, only candidates that exist in the selected group can be locked. Fail when fewer of them
     * exist than requested, counting resources currently in use. Without a quantity all candidates are locked
     * like named resources, so there is nothing to count.
     */
    private static void validateCandidatesQuantity(
            @NonNull List<String> candidates, int quantity, @Nullable String group) {
        if (quantity <= 0) {
            return;
        }
        String requestedGroup = LockableResource.normalizeGroup(group);
        LockableResourcesManager manager = LockableResourcesManager.get();
        int available;
        synchronized (LockableResourcesManager.syncResources) {
            available = (int) candidates.stream()
                    .distinct()
                    .map(manager::fromName)
                    .filter(resource -> resource != null && requestedGroup.equals(resource.getGroup()))
                    .count();
        }
        if (quantity > available) {
            if (!ResourceGroup.DEFAULT_NAME.equals(requestedGroup)) {
                throw new IllegalArgumentException(
                        Messages.error_notEnoughCandidatesInGroup(candidates, requestedGroup, quantity, available));
            }
            throw new IllegalArgumentException(Messages.error_notEnoughCandidates(candidates, quantity, available));
        }
    }

    // -------------------------------------------------------------------------
    /** Validate input parameters*/
    public static void validate(
            String resource,
            String label,
            String resourceSelectStrategy,
            List<LockStepResource> extra,
            int priority,
            boolean inversePrecedence,
            boolean allowEmptyOrNullValues) {
        validate(
                resource,
                label,
                resourceSelectStrategy,
                extra != null && !extra.isEmpty(),
                priority,
                inversePrecedence,
                allowEmptyOrNullValues);
        if (extra != null) {
            for (LockStepResource e : extra) {
                e.validate(allowEmptyOrNullValues);
            }
        }
    }

    // -------------------------------------------------------------------------
    /**
     * Validate input parameters. If {@link LockableResourcesManager#isFailFastOnInsufficientResources()}
     * is enabled, also check that no label request (main or extra) asks for more resources than exist
     * with that label in the selected group. The main selector defaults to common.
     * Otherwise such a request waits until enough resources exist.
     */
    public static void validate(
            String resource,
            String label,
            int quantity,
            String resourceSelectStrategy,
            List<LockStepResource> extra,
            int priority,
            boolean inversePrecedence,
            boolean allowEmptyOrNullValues) {
        validate(resource, label, resourceSelectStrategy, extra, priority, inversePrecedence, allowEmptyOrNullValues);
        if (!LockableResourcesManager.get().isFailFastOnInsufficientResources()) {
            return;
        }
        validateQuantity(label, quantity, null);
    }

    // -------------------------------------------------------------------------
    /** Count group members matching the selector, including resources currently in use. */
    private static void validateQuantity(@Nullable String label, int quantity, @Nullable String group) {
        if ((label == null && group == null) || quantity <= 0) {
            return;
        }
        String requestedGroup = LockableResource.normalizeGroup(group);
        LockableResourcesManager manager = LockableResourcesManager.get();
        int available;
        synchronized (LockableResourcesManager.syncResources) {
            available = (int) manager.getResources().stream()
                    .filter(resource -> requestedGroup.equals(resource.getGroup()))
                    .filter(resource -> label == null || resource.isValidLabel(label))
                    .count();
        }
        if (quantity > available) {
            /** Group only **/
            if (label == null) {
                throw new IllegalArgumentException(
                        Messages.error_notEnoughResourcesInGroup(requestedGroup, quantity, available));
            }
            /** Custom group **/
            if (!ResourceGroup.DEFAULT_NAME.equals(requestedGroup)) {
                throw new IllegalArgumentException(
                        Messages.error_notEnoughResourcesWithLabelInGroup(label, requestedGroup, quantity, available));
            }
            /** Default group (common) **/
            throw new IllegalArgumentException(Messages.error_notEnoughResourcesWithLabel(label, quantity, available));
        }
    }

    // -------------------------------------------------------------------------
    /**
     * Label and resource are mutual exclusive. The label, if provided, must be configured (at least
     * one resource must have this label).
     */
    public static void validate(
            String resource,
            String label,
            String resourceSelectStrategy,
            boolean hasExtra,
            int priority,
            boolean inversePrecedence,
            boolean allowEmptyOrNullValues) {
        validate(
                resource,
                label,
                null,
                resourceSelectStrategy,
                hasExtra,
                priority,
                inversePrecedence,
                allowEmptyOrNullValues);
    }

    // -------------------------------------------------------------------------
    /** As above, and also checks that {@code candidates} is not combined with a resource name or a label. */
    static void validate(
            String resource,
            String label,
            @CheckForNull List<String> candidates,
            String resourceSelectStrategy,
            boolean hasExtra,
            int priority,
            boolean inversePrecedence,
            boolean allowEmptyOrNullValues) {

        if (!allowEmptyOrNullValues && !hasExtra && label == null && resource == null && candidates == null) {
            throw new IllegalArgumentException(Messages.error_labelOrNameMustBeSpecified());
        }

        if (candidates != null && (label != null || resource != null)) {
            throw new IllegalArgumentException(Messages.error_candidatesAndNameOrLabelSpecified());
        }

        if (priority != 0 && inversePrecedence) {
            throw new IllegalArgumentException(Messages.error_inversePrecedenceAndPriorityAreSet());
        }

        if (label != null && resource != null) {
            throw new IllegalArgumentException(Messages.error_labelAndNameSpecified());
        }
        if (label != null && !LockableResourcesManager.get().isValidLabel(label)) {
            throw new IllegalArgumentException(Messages.error_labelDoesNotExist(label));
        }
        if (resourceSelectStrategy != null) {
            try {
                ResourceSelectStrategy.valueOf(resourceSelectStrategy.toUpperCase(Locale.ENGLISH));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(Messages.error_invalidResourceSelectionStrategy(
                        resourceSelectStrategy,
                        Arrays.stream(ResourceSelectStrategy.values())
                                .map(Enum::toString)
                                .map(strategy -> strategy.toLowerCase(Locale.ENGLISH))
                                .collect(Collectors.joining(", "))));
            }
        }
    }

    private static final long serialVersionUID = 1L;

    @Extension
    public static class DescriptorImpl extends Descriptor<LockStepResource> {

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.LockStepResource_displayName();
        }

        /** @since TODO */
        @RequirePOST
        public FormValidation doCheckGroup(
                @QueryParameter String value,
                @QueryParameter String resource,
                @QueryParameter String label,
                @AncestorInPath Item item) {
            if (item != null) {
                item.checkPermission(Item.CONFIGURE);
            } else {
                Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            }
            if (Util.fixEmptyAndTrim(value) == null) {
                return FormValidation.ok();
            }
            return Jenkins.get()
                    .getDescriptorByType(RequiredResourcesProperty.DescriptorImpl.class)
                    .doCheckGroup(value, resource, label, item);
        }

        @RequirePOST
        public AutoCompletionCandidates doAutoCompleteResource(
                @QueryParameter String value, @AncestorInPath Item item) {
            if (!hasConfigurePermission(item)) {
                return new AutoCompletionCandidates();
            }
            return RequiredResourcesProperty.DescriptorImpl.doAutoCompleteResourceNames(value, item);
        }

        @RequirePOST
        public AutoCompletionCandidates doAutoCompleteLabel(@QueryParameter String value, @AncestorInPath Item item) {
            if (!hasConfigurePermission(item)) {
                return new AutoCompletionCandidates();
            }
            return ExtensionList.lookupSingleton(RequiredResourcesProperty.DescriptorImpl.class)
                    .doAutoCompleteLabelName(value, item);
        }

        /**
         * Form methods must not throw permission errors into the form (e.g. Pipeline Syntax snippet
         * generator), so callers check this and return an empty / OK result instead.
         */
        static boolean hasConfigurePermission(Item item) {
            if (item != null) {
                return item.hasPermission(Item.CONFIGURE);
            }
            return Jenkins.get().hasPermission(Jenkins.ADMINISTER);
        }

        @RequirePOST
        public static FormValidation doCheckLabel(
                @QueryParameter String value, @QueryParameter String resource, @AncestorInPath Item item) {
            // check permission, security first; do not reveal label existence without permission
            if (!hasConfigurePermission(item)) {
                return FormValidation.ok();
            }

            String resourceLabel = Util.fixEmpty(value);
            String resourceName = Util.fixEmpty(resource);
            if (resourceLabel != null && resourceName != null) {
                return FormValidation.error(Messages.error_labelAndNameSpecified());
            }
            if ((resourceLabel == null) && (resourceName == null)) {
                return FormValidation.error(Messages.error_labelOrNameMustBeSpecified());
            }
            if (resourceLabel != null && !LockableResourcesManager.get().isValidLabel(resourceLabel)) {
                return FormValidation.error(Messages.error_labelDoesNotExist(resourceLabel));
            }
            return FormValidation.ok();
        }

        @RequirePOST
        public ListBoxModel doFillLockModeItems(@AncestorInPath Item item) {
            ListBoxModel items = new ListBoxModel();
            if (!hasConfigurePermission(item)) {
                return items;
            }
            items.add("Default (inherit)", "");
            for (LockMode mode : LockMode.values()) {
                items.add(mode.name());
            }
            return items;
        }

        @RequirePOST
        public static FormValidation doCheckLockMode(@QueryParameter String value, @AncestorInPath Item item) {
            if (!hasConfigurePermission(item)) {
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
        public static FormValidation doCheckResource(
                @QueryParameter String value, @QueryParameter String label, @AncestorInPath Item item) {
            return doCheckLabel(label, value, item);
        }
    }
}
