package org.jenkins.plugins.lockableresources.nodes;

import hudson.Extension;
import hudson.Util;
import hudson.init.InitMilestone;
import hudson.init.Initializer;
import hudson.model.Computer;
import hudson.model.Node;
import hudson.model.TaskListener;
import hudson.slaves.ComputerListener;
import java.util.Iterator;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import jenkins.util.SystemProperties;
import jenkins.util.Timer;
import org.jenkins.plugins.lockableresources.LockableResource;
import org.jenkins.plugins.lockableresources.LockableResourcesManager;
import org.jenkins.plugins.lockableresources.util.Constants;

// -----------------------------------------------------------------------------
/** Mirror Jenkins nodes to lockable-resources */
@Extension
public class NodesMirror extends ComputerListener {

    private static final Logger LOGGER = Logger.getLogger(NodesMirror.class.getName());
    private static LockableResourcesManager lrm;

    // ---------------------------------------------------------------------------
    private static boolean isNodeMirrorEnabled() {
        return SystemProperties.getBoolean(Constants.SYSTEM_PROPERTY_ENABLE_NODE_MIRROR);
    }

    // ---------------------------------------------------------------------------
    @Initializer(after = InitMilestone.JOB_LOADED)
    public static void createNodeResources() {
        LOGGER.info("lockable-resources-plugin: configure node resources");
        mirrorNodes();
    }

    // ---------------------------------------------------------------------------
    @Override
    public final void onConfigurationChange() {
        mirrorNodes();
    }

    // ---------------------------------------------------------------------------
    @Override
    public void onOnline(Computer c, TaskListener listener) {
        nodeIsBackOnline(c);
    }

    // ---------------------------------------------------------------------------
    @Override
    public void onTemporarilyOnline(Computer c) {
        nodeIsBackOnline(c);
    }

    // ---------------------------------------------------------------------------
    /**
     * A lockNode(label: ...) request may wait for this node to be online. Process the lock queue now instead of at
     * the next periodic check (up to 15 seconds later). Runs on a timer thread, so the agent launch is not held up.
     * This does not depend on node mirroring, because node resources can also be added by other means.
     */
    private static void nodeIsBackOnline(Computer c) {
        String name = Util.fixEmpty(c.getName());
        if (name == null) {
            // the built-in node has no node resource
            return;
        }
        Timer.get().submit(() -> {
            LockableResourcesManager manager = LockableResourcesManager.get();
            if (manager.getCurrentQueuedContext().isEmpty()) {
                return;
            }
            LockableResource resource = manager.fromName(name);
            if (resource != null && resource.isNodeResource()) {
                // the same pass as the periodic check
                manager.checkTimeouts();
            }
        });
    }

    // ---------------------------------------------------------------------------
    private static void mirrorNodes() {
        if (!isNodeMirrorEnabled()) {
            return;
        }

        LOGGER.info("lockable-resources-plugin: start nodes mirroring");
        lrm = LockableResourcesManager.get();
        synchronized (LockableResourcesManager.syncResources) {
            for (Node n : Jenkins.get().getNodes()) {
                mirrorNode(n);
            }
            // please do not remove it, From time to time is necessary for developer debugs
            // thx
            // lrm.printResources();
            deleteNotExistingNodes();
            // lrm.printResources();
        }
        LOGGER.info("lockable-resources-plugin: nodes mirroring finished");
    }

    // ---------------------------------------------------------------------------
    private static void deleteNotExistingNodes() {
        Iterator<LockableResource> resourceIterator = lrm.getResources().iterator();
        while (resourceIterator.hasNext()) {
            LockableResource resource = resourceIterator.next();
            if (!resource.isNodeResource() || (Jenkins.get().getNode(resource.getName()) != null)) {
                continue;
            }
            if (resource.isFree()) {
                // we can remove this resource. Is newer used currently
                LOGGER.config("lockable-resources-plugin: remove node resource '" + resource.getName() + "'.");
                resourceIterator.remove();
            } else {
                LOGGER.warning("lockable-resources-plugin: can not remove node-resource '"
                        + resource.getName()
                        + "'. The resource is currently used (not free).");
            }
        }
    }

    // ---------------------------------------------------------------------------
    private static void mirrorNode(Node node) {
        if (node == null) {
            return;
        }

        LockableResource nodeResource = lrm.fromName(node.getNodeName());
        boolean exist = nodeResource != null;
        if (!exist) {
            nodeResource = new LockableResource(node.getNodeName());
            LOGGER.config("lockable-resources-plugin: Node-resource '" + nodeResource.getName() + "' will be added.");
        } else {
            LOGGER.fine("lockable-resources-plugin: Node-resource '" + nodeResource.getName() + "' will be updated.");
        }
        nodeResource.setLabelsFromString(
                node.getAssignedLabels().stream().map(Object::toString).collect(Collectors.joining(" ")));
        nodeResource.setNodeResource(true);
        nodeResource.setEphemeral(false);
        nodeResource.setDescription(node.getNodeDescription());

        if (!exist) {
            lrm.addResource(nodeResource);
        }
    }
}
