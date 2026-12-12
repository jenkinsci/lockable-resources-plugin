/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import org.kohsuke.stapler.export.Exported;
import org.kohsuke.stapler.export.ExportedBean;

/**
 * Who holds a locked resource: a build of this controller, or a client of the remote lock API.
 *
 * @see LockableResource#getLockedBy()
 */
@ExportedBean(defaultVisibility = 999)
public final class LockHolder {

    private final boolean remote;
    private final String build;
    private final String url;
    private final String clientId;
    private final Long since;

    LockHolder(
            boolean remote,
            @CheckForNull String build,
            @CheckForNull String url,
            @CheckForNull String clientId,
            @CheckForNull Long since) {
        this.remote = remote;
        this.build = build;
        this.url = url;
        this.clientId = clientId;
        this.since = since;
    }

    /** True when a client of the remote lock API holds the resource, false for a build. */
    @Exported
    public boolean isRemote() {
        return remote;
    }

    /**
     * Full display name of the holding build, or its id when the build no longer exists. Null for a
     * remote holder.
     */
    @CheckForNull
    @Exported
    public String getBuild() {
        return build;
    }

    /** URL of the holding build relative to the Jenkins root URL, or null when there is no such build. */
    @CheckForNull
    @Exported
    public String getUrl() {
        return url;
    }

    /** Client id given by the remote holder, or null for a build or when the remote client gave none. */
    @CheckForNull
    @Exported
    public String getClientId() {
        return clientId;
    }

    /** Epoch milliseconds when the holder got the resource, or null when that is not known. */
    @CheckForNull
    @Exported
    public Long getSince() {
        return since;
    }
}
