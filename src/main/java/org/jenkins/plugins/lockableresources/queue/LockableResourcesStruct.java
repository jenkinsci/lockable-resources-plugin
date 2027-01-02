/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources.queue;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.EnvVars;
import hudson.model.Descriptor;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import org.jenkins.plugins.lockableresources.LockMode;
import org.jenkins.plugins.lockableresources.LockableResource;
import org.jenkins.plugins.lockableresources.LockableResourcesManager;
import org.jenkins.plugins.lockableresources.RequiredResourcesProperty;
import org.jenkins.plugins.lockableresources.ResourceGroup;
import org.jenkins.plugins.lockableresources.util.SerializableSecureGroovyScript;
import org.jenkinsci.plugins.scriptsecurity.sandbox.groovy.SecureGroovyScript;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

public class LockableResourcesStruct implements Serializable {

    // Note to developers: if the set of selection criteria variables evolves,
    // do not forget to update LockableResourcesQueueTaskDispatcher.java with
    // class BecauseResourcesLocked method getShortDescription() for user info.
    public List<LockableResource> required;
    public String label;
    private String group;
    private boolean groupOnly;
    private LockMode access;

    /** Returns the access mode for this requirement, defaulting to {@link LockMode#WRITE}. */
    @NonNull
    public LockMode getAccess() {
        return LockMode.defaultIfNull(access);
    }

    /** Sets the access mode for this requirement. */
    public void setAccess(@Nullable LockMode access) {
        this.access = LockMode.defaultIfNull(access);
    }

    /** @since TODO */
    @Restricted(NoExternalUse.class)
    public boolean isGroupOnly() {
        return groupOnly;
    }

    /** @since TODO */
    @Restricted(NoExternalUse.class)
    public void setGroupOnly(boolean groupOnly) {
        this.groupOnly = groupOnly;
    }

    /** @since TODO */
    public String getGroup() {
        return LockableResource.normalizeGroup(group);
    }

    /** @since TODO */
    public void setGroup(String group) {
        this.group = LockableResource.normalizeGroup(group);
    }

    /**
     * Whether a missing resource that this request creates is kept after it is released, see
     * {@link LockableResourcesManager#shouldKeep(boolean)}.
     */
    private boolean keepResource;

    @Restricted(NoExternalUse.class)
    public boolean isKeepResource() {
        return keepResource;
    }

    @Restricted(NoExternalUse.class)
    public void setKeepResource(boolean keepResource) {
        this.keepResource = keepResource;
    }

    /** How {@code lockNode(label: ...)} treats candidates whose node is offline. */
    @Restricted(NoExternalUse.class)
    public enum OfflineNodes {
        /** Free online nodes are picked first; a free offline node is picked only when no online one is left. */
        PREFER_ONLINE,
        /** A free offline node is never picked; the request waits until enough nodes are online. */
        SKIP
    }

    /**
     * How candidates that are node resources of an offline node are picked, checked each time the queue is
     * processed. {@code null} (plain {@code lock}, and requests saved by older versions) ignores the node state.
     */
    @CheckForNull
    private OfflineNodes offlineNodes;

    @CheckForNull
    @Restricted(NoExternalUse.class)
    public OfflineNodes getOfflineNodes() {
        return offlineNodes;
    }

    @Restricted(NoExternalUse.class)
    public void setOfflineNodes(@CheckForNull OfflineNodes offlineNodes) {
        this.offlineNodes = offlineNodes;
    }

    public String requiredVar;
    public String requiredNumber;
    public long queuedAt = 0;

    @CheckForNull
    private final SerializableSecureGroovyScript serializableResourceMatchScript;

    @SuppressFBWarnings("SE_TRANSIENT_FIELD_NOT_RESTORED")
    @CheckForNull
    private transient SecureGroovyScript resourceMatchScript;

    /** Resource names to pick {@link #requiredNumber} resources from, see {@link #getCandidates()}. */
    @CheckForNull
    private ArrayList<String> candidates;

    private static final long serialVersionUID = 1L;

    public LockableResourcesStruct(RequiredResourcesProperty property, EnvVars env) {
        queuedAt = new Date().getTime();
        required = new ArrayList<>();

        List<String> names = new ArrayList<>();
        for (String name : property.getResources()) {
            String resourceName = env.expand(name);
            if (resourceName == null) {
                continue;
            }
            names.add(resourceName);
        }

        LockableResourcesManager lrm = LockableResourcesManager.get();
        group = LockableResource.normalizeGroup(env.expand(property.getGroup()));
        groupOnly = property.isGroupOnly();
        for (String name : names) {
            lrm.validateGroup(name, null, group);
        }
        keepResource = property.isKeepResource();
        this.required = lrm.fromNames(names, /*create un-existent resources */ true, keepResource);

        label = env.expand(property.getLabelName());
        if (label == null) label = "";

        resourceMatchScript = property.getResourceMatchScript();
        serializableResourceMatchScript = new SerializableSecureGroovyScript(resourceMatchScript);

        requiredVar = property.getResourceNamesVar();

        requiredNumber = env.expand(property.getResourceNumber());
        if (requiredNumber != null && requiredNumber.equals("0")) requiredNumber = null;

        access = LockMode.parse(property.getAccess());
    }

    /**
     * Light-weight constructor for declaring a resource only.
     *
     * @param resources Resources to be required
     */
    public LockableResourcesStruct(@Nullable List<String> resources) {
        this(resources, null, 0);
    }

    public LockableResourcesStruct(
            @Nullable List<String> resources, @Nullable String label, int quantity, String variable) {
        this(resources, label, quantity);
        requiredVar = variable;
    }

    /**
     * Creates a request for {@code quantity} resources picked from {@code candidates}, in list order. The names are
     * stored, not the resources, so the list is checked again each time the queue is processed.
     *
     * @param candidates Resource names to pick from.
     * @param quantity Number of resources to lock, greater than 0.
     */
    @Restricted(NoExternalUse.class)
    public static LockableResourcesStruct forCandidates(List<String> candidates, int quantity) {
        LockableResourcesStruct struct = new LockableResourcesStruct(null, null, quantity);
        struct.candidates = new ArrayList<>(candidates);
        return struct;
    }

    public LockableResourcesStruct(@Nullable List<String> resources, @Nullable String label, int quantity) {
        queuedAt = new Date().getTime();
        required = new ArrayList<>();
        if (resources != null) {
            /// FIXME do we shall check here if resources.size() >= quantity
            for (String resource : resources) {
                LockableResource r = LockableResourcesManager.get().fromName(resource);
                if (r != null) {
                    this.required.add(r);
                }
            }
        }

        this.label = label;
        if (this.label == null) {
            this.label = "";
        }

        this.requiredNumber = null;
        if (quantity > 0) {
            this.requiredNumber = String.valueOf(quantity);
        }

        // We do not support
        this.serializableResourceMatchScript = null;
        this.resourceMatchScript = null;
    }

    /**
     * Gets a system Groovy script to be executed in order to determine if the {@link
     * LockableResource} matches the condition.
     *
     * @return System Groovy Script if defined
     * @see
     *     LockableResource#scriptMatches(org.jenkinsci.plugins.scriptsecurity.sandbox.groovy.SecureGroovyScript,
     *     java.util.Map)
     * @since 2.1
     */
    @CheckForNull
    public SecureGroovyScript getResourceMatchScript() throws Descriptor.FormException {
        if (resourceMatchScript == null && serializableResourceMatchScript != null) {
            // this is probably high defensive code, because
            resourceMatchScript = serializableResourceMatchScript.rehydrate();
        }
        return resourceMatchScript;
    }

    @CheckForNull
    public String getResourceMatchScriptText() {
        return serializableResourceMatchScript != null ? serializableResourceMatchScript.getScript() : null;
    }

    /**
     * Gets the resource names to pick from.
     *
     * @return the candidate names in list order, or {@code null} if this request does not use candidates
     */
    @CheckForNull
    @Restricted(NoExternalUse.class)
    public List<String> getCandidates() {
        return candidates != null ? Collections.unmodifiableList(candidates) : null;
    }

    @Override
    public String toString() {
        String str = "";
        if (this.required != null && !this.required.isEmpty()) {
            str += "Required resources: " + this.required;
        }
        if (this.label != null && !this.label.isEmpty()) {
            str += "Required label: " + this.label;
        }
        if (this.resourceMatchScript != null) {
            str += "Required label script: " + this.resourceMatchScript.getScript();
        }
        if (this.candidates != null) {
            str += (str.isEmpty() ? "" : ", ") + "Required candidates: " + this.candidates;
        }
        if (this.requiredVar != null) {
            str += ", Variable name: " + this.requiredVar;
        }
        if (this.requiredNumber != null) {
            str += ", Number of resources: " + this.requiredNumber;
        }
        if (!ResourceGroup.DEFAULT_NAME.equals(getGroup())) {
            str += ", Group: " + getGroup();
        }
        if (getAccess() == LockMode.READ) {
            str += ", Access: READ";
        }
        return str;
    }

    /** Check if the *resource* is required by this struct / queue */
    @Restricted(NoExternalUse.class)
    public boolean isResourceRequired(final LockableResource resource) {
        if (resource == null) {
            return false;
        }
        return LockableResourcesManager.getResourcesNames(this.required).contains(resource.getName());
    }
}
