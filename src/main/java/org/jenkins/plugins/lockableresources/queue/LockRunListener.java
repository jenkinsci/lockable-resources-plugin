/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources.queue;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.EnvVars;
import hudson.Extension;
import hudson.Launcher;
import hudson.model.AbstractBuild;
import hudson.model.BuildListener;
import hudson.model.Environment;
import hudson.model.Job;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.StringParameterValue;
import hudson.model.TaskListener;
import hudson.model.listeners.RunListener;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.jenkins.plugins.lockableresources.LockableResource;
import org.jenkins.plugins.lockableresources.LockableResourceProperty;
import org.jenkins.plugins.lockableresources.LockableResourcesManager;
import org.jenkins.plugins.lockableresources.Messages;
import org.jenkins.plugins.lockableresources.actions.GroupLockFailureAction;
import org.jenkins.plugins.lockableresources.actions.LockFailureAction;
import org.jenkins.plugins.lockableresources.actions.ResourceVariableNameAction;

@Extension
public class LockRunListener extends RunListener<Run<?, ?>> {

    static final String LOG_PREFIX = "[lockable-resources]";
    static final Logger LOGGER = Logger.getLogger(LockRunListener.class.getName());

    @Override
    public void onStarted(Run<?, ?> build, TaskListener listener) {
        // Skip locking for multiple configuration projects,
        // only the child jobs will actually lock resources.
        if (build.getClass().getName().equals("hudson.matrix.MatrixBuild")) {
            return;
        }

        if (build instanceof AbstractBuild) {
            AbstractBuild<?, ?> abstractBuild = (AbstractBuild<?, ?>) build;
            LockableResourcesManager lrm = LockableResourcesManager.get();
            synchronized (LockableResourcesManager.syncResources) {
                Job<?, ?> proj = Utils.getProject(build);
                List<LockableResource> required = new ArrayList<>();

                // Resolve build parameters so that ${PARAM} references in
                // resource names, labels, and numbers are expanded.
                EnvVars buildEnv;
                try {
                    buildEnv = abstractBuild.getEnvironment(listener);
                } catch (IOException | InterruptedException e) {
                    buildEnv = new EnvVars();
                }

                LockableResourcesStruct resources;
                try {
                    resources = Utils.requiredResources(proj, buildEnv);
                } catch (IllegalArgumentException e) {
                    // Named selectors may have changed groups since queue admission.
                    failGroupLock(lrm, proj, lrm.getResourcesFromProject(proj.getFullName()), build, listener);
                    return;
                }

                if (resources != null) {
                    // same choice as LockableResourcesQueueTaskDispatcher.canRun: tryQueue picked the resources
                    // for these, queue() took the named ones for the others
                    int resourceNumber;
                    try {
                        resourceNumber = Integer.parseInt(resources.requiredNumber);
                    } catch (NumberFormatException e) {
                        resourceNumber = 0;
                    }
                    if (resourceNumber > 0
                            || !resources.label.isEmpty()
                            || resources.isGroupOnly()
                            || resources.getResourceMatchScriptText() != null) {
                        // Lock what the queue picked for this item. Another lock may have taken it since, so
                        // look it up by name and let lock() refuse it rather than lock whatever is left.
                        List<String> picked = lrm.takePickedResourceNames(build.getQueueId());
                        if (picked == null) {
                            required.addAll(lrm.getResourcesFromProject(proj.getFullName()));
                        } else {
                            for (String name : picked) {
                                LockableResource r = lrm.fromName(name);
                                if (r == null) {
                                    failLock(lrm, proj, picked, build, listener);
                                    return;
                                }
                                required.add(r);
                            }
                        }
                    } else {
                        required.addAll(resources.required);
                    }

                    boolean groupMatches =
                            required.stream().allMatch(r -> resources.getGroup().equals(r.getGroup()));
                    if (!groupMatches) {
                        failGroupLock(lrm, proj, required, build, listener);
                        return;
                    }
                    if (lrm.lock(required, build, null, resources.getAccess())) {
                        // build.addAction(LockedResourcesBuildAction.fromResources(required));
                        listener.getLogger().printf("%s acquired lock on %s%n", LOG_PREFIX, required);
                        LOGGER.info(build.getFullDisplayName() + " acquired lock on " + required);
                        if (resources.requiredVar != null) {
                            List<StringParameterValue> envsToSet = new ArrayList<>();

                            // add the comma separated list of names acquired
                            envsToSet.add(new StringParameterValue(
                                    resources.requiredVar,
                                    required.stream()
                                            .map(LockableResource::getName)
                                            .collect(Collectors.joining(","))));

                            // also add a numbered variable for each acquired lock along with properties of the lock
                            int index = 0;
                            for (LockableResource lr : required) {
                                String lockEnvName = resources.requiredVar + index;
                                envsToSet.add(new StringParameterValue(lockEnvName, lr.getName()));
                                for (LockableResourceProperty lockProperty : lr.getProperties()) {
                                    String propEnvName = lockEnvName + "_" + lockProperty.getName();
                                    envsToSet.add(new StringParameterValue(propEnvName, lockProperty.getValue()));
                                    if (index == 0) {
                                        // JENKINS-75943: also expose the first resource's properties without
                                        // the numeric index for the common single-resource lock.
                                        envsToSet.add(new StringParameterValue(
                                                resources.requiredVar + "_" + lockProperty.getName(),
                                                lockProperty.getValue()));
                                    }
                                }
                                ++index;
                            }

                            build.addAction(new ResourceVariableNameAction(envsToSet));
                        }
                    } else {
                        failLock(lrm, proj, required, build, listener);
                    }
                }
            }
        }
    }

    private static void failGroupLock(
            LockableResourcesManager lrm,
            Job<?, ?> project,
            List<LockableResource> required,
            Run<?, ?> build,
            TaskListener listener) {
        reportLockFailure(lrm, project, required, build, listener);
        build.addAction(new GroupLockFailureAction());
        build.setResult(Result.FAILURE);
    }

    private static void failLock(
            LockableResourcesManager lrm, Job<?, ?> project, List<?> required, Run<?, ?> build, TaskListener listener) {
        reportLockFailure(lrm, project, required, build, listener);
        build.addAction(new LockFailureAction());
        build.setResult(Result.FAILURE);
    }

    private static void reportLockFailure(
            LockableResourcesManager lrm, Job<?, ?> project, List<?> required, Run<?, ?> build, TaskListener listener) {
        for (LockableResource resource : lrm.getResourcesFromProject(project.getFullName())) {
            resource.unqueue();
        }
        listener.getLogger().printf("%s failed to lock %s%n", LOG_PREFIX, required);
        LOGGER.warning(build.getFullDisplayName() + " failed to lock " + required);
    }

    @Override
    public Environment setUpEnvironment(AbstractBuild build, Launcher launcher, BuildListener listener)
            throws IOException, InterruptedException, Run.RunnerAbortedException {
        // Runs before checkout and build steps, for matrix configurations too.
        if (build.getAction(LockFailureAction.class) != null) {
            listener.error(Messages.error_lockFailedBeforeBuild());
            throw new Run.RunnerAbortedException();
        }
        return super.setUpEnvironment(build, launcher, listener);
    }

    @Override
    public void onCompleted(Run<?, ?> build, @NonNull TaskListener listener) {
        // Skip unlocking for multiple configuration projects,
        // only the child jobs will actually unlock resources.
        if (build.getClass().getName().equals("hudson.matrix.MatrixBuild")) {
            return;
        }
        LOGGER.info(build.getFullDisplayName());
        LockableResourcesManager.get().unlockBuild(build);
        LockableResourcesManager.get().unqueueBuild(build);
    }

    @Override
    public void onDeleted(Run<?, ?> build) {
        // Skip unlocking for multiple configuration projects,
        // only the child jobs will actually unlock resources.
        if (build.getClass().getName().equals("hudson.matrix.MatrixBuild")) {
            return;
        }
        LOGGER.info(build.getFullDisplayName());
        LockableResourcesManager.get().unlockBuild(build);
        LockableResourcesManager.get().unqueueBuild(build);
    }
}
