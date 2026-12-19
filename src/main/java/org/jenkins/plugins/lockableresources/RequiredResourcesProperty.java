/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import static org.jenkins.plugins.lockableresources.queue.Utils.containsVariable;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractBuild;
import hudson.model.AbstractProject;
import hudson.model.AutoCompletionCandidates;
import hudson.model.BuildListener;
import hudson.model.Descriptor;
import hudson.model.Item;
import hudson.model.Job;
import hudson.model.JobProperty;
import hudson.model.JobPropertyDescriptor;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.util.ArrayList;
import java.util.List;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.jenkins.plugins.lockableresources.actions.GroupLockFailureAction;
import org.jenkinsci.plugins.scriptsecurity.sandbox.groovy.SecureGroovyScript;
import org.jenkinsci.plugins.scriptsecurity.scripts.ApprovalContext;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.Stapler;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.interceptor.RequirePOST;

public class RequiredResourcesProperty extends JobProperty<Job<?, ?>> {

    @Override
    public boolean prebuild(AbstractBuild<?, ?> build, BuildListener listener) {
        if (build.getAction(GroupLockFailureAction.class) != null) {
            listener.error(Messages.error_groupChangedBeforeBuild());
            return false;
        }
        return super.prebuild(build, listener);
    }

    private final String resourceNames;
    private String group;

    /** @since TODO */
    public String getGroup() {
        return LockableResource.normalizeGroup(group);
    }

    /** @since TODO */
    @DataBoundSetter
    public void setGroup(String group) {
        this.group = Util.fixEmptyAndTrim(group);
    }

    /** @since TODO */
    public boolean isGroupOnly() {
        return group != null && resourceNames == null && labelName == null && resourceMatchScript == null;
    }

    private final String resourceNamesVar;
    private final String resourceNumber;
    private final String labelName;
    private final @CheckForNull SecureGroovyScript resourceMatchScript;

    /**
     * Timeout for waiting to acquire the resource, in the specified {@link #lockTimeoutUnit}.
     * 0 means no timeout (wait indefinitely).
     */
    private long lockTimeout = 0;

    /**
     * Time unit for {@link #lockTimeout}. Defaults to MINUTES.
     */
    private String lockTimeoutUnit = "MINUTES";

    /**
     * Access mode in which the resource(s) are locked: {@code WRITE} (default, exclusive) or
     * {@code READ} (shared).
     */
    private String access = LockMode.WRITE.name();

    /**
     * When true, a resource that the build creates because the job asks for a name that does not exist is a
     * regular resource and stays after the build releases it. When false (default) it is ephemeral, unless the
     * global {@link LockableResourcesManager#isKeepEphemeralResources()} option is enabled.
     */
    private boolean keepResource;

    @DataBoundConstructor
    public RequiredResourcesProperty(
            String resourceNames,
            String resourceNamesVar,
            String resourceNumber,
            String labelName,
            @CheckForNull SecureGroovyScript resourceMatchScript)
            throws Descriptor.FormException {
        super();

        if (resourceNames == null || resourceNames.trim().isEmpty()) {
            this.resourceNames = null;
        } else {
            this.resourceNames = resourceNames.trim();
        }
        if (resourceNamesVar == null || resourceNamesVar.trim().isEmpty()) {
            this.resourceNamesVar = null;
        } else {
            this.resourceNamesVar = resourceNamesVar.trim();
        }
        if (resourceNumber == null || resourceNumber.trim().isEmpty()) {
            this.resourceNumber = null;
        } else {
            this.resourceNumber = resourceNumber.trim();
        }
        String labelNamePreparation = (labelName == null || labelName.trim().isEmpty()) ? null : labelName.trim();
        if (resourceMatchScript != null) {
            this.resourceMatchScript = resourceMatchScript.configuringWithKeyItem();
            this.labelName = labelNamePreparation;
        } else if (labelName != null && labelName.startsWith(LockableResource.GROOVY_LABEL_MARKER)) {
            this.resourceMatchScript = new SecureGroovyScript(
                            labelName.substring(LockableResource.GROOVY_LABEL_MARKER.length()), false, null)
                    .configuring(ApprovalContext.create());
            this.labelName = null;
        } else {
            this.resourceMatchScript = null;
            this.labelName = labelNamePreparation;
        }
    }

    /**
     * @deprecated groovy script was added (since 2.0)
     */
    @Deprecated
    @ExcludeFromJacocoGeneratedReport
    public RequiredResourcesProperty(
            String resourceNames, String resourceNamesVar, String resourceNumber, String labelName)
            throws Descriptor.FormException {
        this(resourceNames, resourceNamesVar, resourceNumber, labelName, null);
    }

    private Object readResolve() throws Descriptor.FormException {
        // SECURITY-368 migration logic
        if (resourceMatchScript == null
                && labelName != null
                && labelName.startsWith(LockableResource.GROOVY_LABEL_MARKER)) {
            RequiredResourcesProperty migrated = new RequiredResourcesProperty(
                    resourceNames,
                    resourceNamesVar,
                    resourceNumber,
                    null,
                    new SecureGroovyScript(
                                    labelName.substring(LockableResource.GROOVY_LABEL_MARKER.length()), false, null)
                            .configuring(ApprovalContext.create()));
            migrated.setGroup(group);
            migrated.setAccess(access);
            return migrated;
        }

        return this;
    }

    public String[] getResources() {
        String names = Util.fixEmptyAndTrim(resourceNames);
        if (names != null) return names.split("\\s+");
        else return new String[0];
    }

    public String getResourceNames() {
        return resourceNames;
    }

    public String getResourceNamesVar() {
        return resourceNamesVar;
    }

    public String getResourceNumber() {
        return resourceNumber;
    }

    public String getLabelName() {
        return labelName;
    }

    /**
     * Gets a system Groovy script to be executed in order to determine if the {@link
     * LockableResource} matches the condition.
     *
     * @return System Groovy Script if defined
     * @since 2.0
     * @see
     *     LockableResource#scriptMatches(org.jenkinsci.plugins.scriptsecurity.sandbox.groovy.SecureGroovyScript,
     *     java.util.Map)
     */
    @CheckForNull
    public SecureGroovyScript getResourceMatchScript() {
        return resourceMatchScript;
    }

    public long getLockTimeout() {
        return lockTimeout;
    }

    @DataBoundSetter
    public void setLockTimeout(long lockTimeout) {
        this.lockTimeout = lockTimeout;
    }

    public String getLockTimeoutUnit() {
        return lockTimeoutUnit;
    }

    @DataBoundSetter
    public void setLockTimeoutUnit(String lockTimeoutUnit) {
        this.lockTimeoutUnit = lockTimeoutUnit;
    }

    public String getAccess() {
        return LockMode.parse(access).name();
    }

    @DataBoundSetter
    public void setAccess(String access) {
        this.access = LockMode.parse(access).name();
    }

    /** @since TODO */
    public boolean isKeepResource() {
        return keepResource;
    }

    /** @since TODO */
    @DataBoundSetter
    public void setKeepResource(boolean keepResource) {
        this.keepResource = keepResource;
    }

    @Extension
    public static class DescriptorImpl extends JobPropertyDescriptor {

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.RequiredResourcesProperty_displayName();
        }

        /** @since TODO */
        @RequirePOST
        public FormValidation doCheckGroup(
                @QueryParameter String value,
                @QueryParameter String resourceNames,
                @QueryParameter String labelName,
                @AncestorInPath Item item) {
            checkPermission(item);
            if (containsVariable(value) || containsVariable(resourceNames) || containsVariable(labelName)) {
                return FormValidation.ok();
            }
            try {
                String names = Util.fixEmptyAndTrim(resourceNames);
                if (names != null) {
                    for (String name : names.split("\\s+")) {
                        LockableResourcesManager.get().validateGroup(name, null, value);
                    }
                } else {
                    LockableResourcesManager.get().validateGroup(null, Util.fixEmptyAndTrim(labelName), value);
                }
                return FormValidation.ok();
            } catch (IllegalArgumentException e) {
                return FormValidation.error(e.getMessage());
            }
        }

        @Override
        @SuppressWarnings("rawtypes")
        public boolean isApplicable(Class<? extends Job> jobType) {
            return AbstractProject.class.isAssignableFrom(jobType);
        }

        @Override
        public RequiredResourcesProperty newInstance(StaplerRequest2 req, JSONObject formData) throws FormException {
            if (formData.containsKey("required-lockable-resources")) {
                return (RequiredResourcesProperty)
                        super.newInstance(req, formData.getJSONObject("required-lockable-resources"));
            }
            return null;
        }

        /**
         * Validates the resource names of the job form.
         *
         * <p>This method keeps its original signature, so callers compiled against older releases still
         * link, and it stays the only {@code doCheckResourceNames} method, so Stapler and the form find one
         * check method. The form also sends the state of the <em>keepResource</em> checkbox, through the
         * {@code checkDependsOn} attribute in {@code config.jelly}, and it is read from the request here.
         */
        @RequirePOST
        public FormValidation doCheckResourceNames(
                @QueryParameter String value,
                @QueryParameter String labelName,
                @QueryParameter boolean script,
                @AncestorInPath Item item) {
            StaplerRequest2 req = Stapler.getCurrentRequest2();
            boolean keepResource = req != null && Boolean.parseBoolean(req.getParameter("keepResource"));
            return checkResourceNames(value, labelName, script, keepResource, item);
        }

        /**
         * Does the work of {@link #doCheckResourceNames(String, String, boolean, Item)}.
         *
         * @param keepResource true when the job asks to keep the resources that its builds create
         */
        FormValidation checkResourceNames(
                String value, String labelName, boolean script, boolean keepResource, Item item) {
            // check permission, security first
            checkPermission(item);

            String labelVal = Util.fixEmptyAndTrim(labelName);
            String names = Util.fixEmptyAndTrim(value);

            if (names == null) {
                return FormValidation.ok();
            } else if (labelVal != null || script) {
                return FormValidation.error(Messages.error_labelAndNameOrGroovySpecified());
            } else {
                List<String> wrongNames = new ArrayList<>();
                for (String name : names.split("\\s+")) {
                    // Skip validation for names containing build-parameter references
                    if (containsVariable(name)) {
                        continue;
                    }
                    boolean found = LockableResourcesManager.get().resourceExist(name);
                    if (!found) wrongNames.add(name);
                }
                if (wrongNames.isEmpty()) {
                    if (containsVariable(names)) {
                        return FormValidation.warning(Messages.warning_resourceNameContainsVariable());
                    }
                    return FormValidation.ok();
                } else if (LockableResourcesManager.get().isAllowEphemeralResources()) {
                    // the build creates missing resources as ephemeral ones, like the lock step does
                    if (LockableResourcesManager.get().shouldKeep(keepResource)) {
                        return FormValidation.warning(Messages.warning_resourceWillBeCreatedAndKept(wrongNames));
                    }
                    return FormValidation.warning(Messages.warning_resourceWillBeCreated(wrongNames));
                } else {
                    return FormValidation.error(Messages.error_resourceDoesNotExist(wrongNames));
                }
            }
        }

        @RequirePOST
        public FormValidation doCheckLabelName(
                @QueryParameter String value,
                @QueryParameter String resourceNames,
                @QueryParameter boolean script,
                @AncestorInPath Item item) {
            // check permission, security first
            checkPermission(item);

            String label = Util.fixEmptyAndTrim(value);
            String names = Util.fixEmptyAndTrim(resourceNames);

            if (label == null) {
                return FormValidation.ok();
            } else if (names != null || script) {
                return FormValidation.error(Messages.error_labelAndNameOrGroovySpecified());
            } else {
                // Skip label validation when it contains build-parameter references
                if (containsVariable(label)) {
                    return FormValidation.warning(Messages.warning_labelContainsVariable());
                }
                if (LockableResourcesManager.get().isValidLabel(label)) {
                    return FormValidation.ok();
                } else {
                    return FormValidation.error(Messages.error_labelDoesNotExist(label));
                }
            }
        }

        @RequirePOST
        public FormValidation doCheckResourceNumber(
                @QueryParameter String value,
                @QueryParameter String resourceNames,
                @QueryParameter String labelName,
                @QueryParameter String resourceMatchScript,
                @AncestorInPath Item item) {
            // check permission, security first
            checkPermission(item);

            String number = Util.fixEmptyAndTrim(value);
            String names = Util.fixEmptyAndTrim(resourceNames);
            String label = Util.fixEmptyAndTrim(labelName);
            String script = Util.fixEmptyAndTrim(resourceMatchScript);

            if (number == null || number.isEmpty() || number.trim().equals("0")) {
                return FormValidation.ok();
            }

            // Skip numeric validation when number contains build-parameter references
            if (containsVariable(number)) {
                return FormValidation.warning(Messages.warning_resourceNumberContainsVariable());
            }

            int numAsInt;
            try {
                numAsInt = Integer.parseInt(number);
            } catch (NumberFormatException e) {
                return FormValidation.error(Messages.error_couldNotParseToint());
            }
            int numResources = 0;
            if (names != null) {
                numResources = names.split("\\s+").length;
            } else if (label != null || script != null) {
                numResources = Integer.MAX_VALUE;
            }

            if (numResources < numAsInt) {
                return FormValidation.error(String.format(
                        Messages.error_givenAmountIsGreaterThatResourcesAmount(), numAsInt, numResources));
            }
            return FormValidation.ok();
        }

        @RequirePOST
        public AutoCompletionCandidates doAutoCompleteLabelName(
                @QueryParameter String value, @AncestorInPath Item item) {
            // check permission, security first
            checkPermission(item);

            AutoCompletionCandidates c = new AutoCompletionCandidates();

            value = Util.fixEmptyAndTrim(value);

            if (value == null) {
                return c;
            }
            for (String l : LockableResourcesManager.get().getAllLabels()) {
                if (l.startsWith(value)) {
                    c.add(l);
                }
            }

            return c;
        }

        @RequirePOST
        public static AutoCompletionCandidates doAutoCompleteResourceNames(
                @QueryParameter String value, @AncestorInPath Item item) {
            // check permission, security first
            checkPermission(item);

            AutoCompletionCandidates c = new AutoCompletionCandidates();

            value = Util.fixEmptyAndTrim(value);

            if (value == null) {
                return c;
            }
            List<String> allNames = LockableResourcesManager.get().getAllResourcesNames();
            for (String name : allNames) {
                if (name.startsWith(value)) {
                    c.add(name);
                }
            }

            return c;
        }

        private static void checkPermission(Item item) {
            if (item != null) {
                item.checkPermission(Item.CONFIGURE);
            } else {
                Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            }
        }

        @RequirePOST
        public ListBoxModel doFillLockTimeoutUnitItems(@AncestorInPath Item item) {
            checkPermission(item);
            ListBoxModel items = new ListBoxModel();
            items.add("Seconds", "SECONDS");
            items.add("Minutes", "MINUTES");
            items.add("Hours", "HOURS");
            return items;
        }

        @RequirePOST
        public ListBoxModel doFillAccessItems(@AncestorInPath Item item) {
            checkPermission(item);
            ListBoxModel items = new ListBoxModel();
            for (LockMode mode : LockMode.values()) {
                items.add(mode.getDisplayName(), mode.name());
            }
            return items;
        }

        @RequirePOST
        public FormValidation doCheckAccess(@QueryParameter String value, @AncestorInPath Item item) {
            checkPermission(item);
            if (value != null && !value.trim().isEmpty()) {
                try {
                    LockMode.parse(value);
                } catch (IllegalArgumentException e) {
                    return FormValidation.error(e.getMessage());
                }
            }
            return FormValidation.ok();
        }
    }
}
