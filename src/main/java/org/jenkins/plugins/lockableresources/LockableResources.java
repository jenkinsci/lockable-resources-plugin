/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import hudson.Plugin;
import hudson.model.Api;
import java.util.List;
import jenkins.model.Jenkins;
import org.jenkins.plugins.lockableresources.actions.LockableResourcesRootAction;
import org.kohsuke.stapler.export.Exported;
import org.kohsuke.stapler.export.ExportedBean;

@ExportedBean
public class LockableResources extends Plugin {

    /** Same resources as {@code /lockable-resources/api/json}, so it needs the same View permission. */
    public Api getApi() {
        Jenkins.get().checkPermission(LockableResourcesRootAction.VIEW);
        return new Api(this);
    }

    @Exported
    public List<LockableResource> getResources() {
        return LockableResourcesManager.get().getReadOnlyResources();
    }
}
