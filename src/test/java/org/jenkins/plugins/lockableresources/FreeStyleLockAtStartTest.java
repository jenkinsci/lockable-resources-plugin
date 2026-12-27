package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

import hudson.ExtensionList;
import hudson.Launcher;
import hudson.matrix.AxisList;
import hudson.matrix.MatrixBuild;
import hudson.matrix.MatrixProject;
import hudson.matrix.MatrixRun;
import hudson.matrix.TextAxis;
import hudson.model.AbstractBuild;
import hudson.model.BuildListener;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.model.listeners.RunListener;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestBuilder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * A Freestyle or matrix build gets its resources picked while it is in the queue and locks them only
 * when it starts. These tests take the picked resource in between and check that the build steps do
 * not run without it.
 */
@WithJenkins
class FreeStyleLockAtStartTest {

    /** Holder of the resource seen by each build while its steps run, by build display name. */
    private static final Map<String, String> HOLDER_SEEN = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        System.setProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE, "true");
        HOLDER_SEEN.clear();
    }

    @Test
    @Issue("116")
    void freestyleBuildDoesNotRunWhenAPipelineTakesItsResourceAsItStarts(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("r1", "x");
        WorkflowJob pipeline = lockingPipeline(j);
        AtomicReference<String> hook = beforeLockAtStart(FreeStyleBuild.class, run -> startAndHold(pipeline));

        FreeStyleProject freestyle = j.createFreeStyleProject("freestyle");
        freestyle.addProperty(new RequiredResourcesProperty(null, "RES", null, "x", null));
        freestyle.getBuildersList().add(new RecordHolder("r1"));
        FreeStyleBuild build = j.assertBuildStatus(Result.FAILURE, freestyle.scheduleBuild2(0));
        assertEquals("ran", hook.get(), "the hook ran before the plugin locked");

        assertSame(pipeline.getLastBuild(), lrm.fromName("r1").getBuild(), "the pipeline holds r1");
        assertFalse(HOLDER_SEEN.containsKey(build.getFullDisplayName()), "build steps ran: " + HOLDER_SEEN);
        j.assertLogContains("failed to lock [r1]", build);
        j.assertLogContains(Messages.error_lockFailedBeforeBuild(), build);

        releaseAndCheckNextBuild(j, pipeline, freestyle);
    }

    @Test
    @Issue("116")
    void matrixConfigurationDoesNotRunWhenAPipelineTakesItsResourceAsItStarts(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("r1", "x");
        WorkflowJob pipeline = lockingPipeline(j);
        AtomicReference<String> hook = beforeLockAtStart(MatrixRun.class, run -> startAndHold(pipeline));

        MatrixProject matrix = j.jenkins.createProject(MatrixProject.class, "matrix");
        matrix.setAxes(new AxisList(new TextAxis("EDITION", "a")));
        matrix.addProperty(new RequiredResourcesProperty(null, "RES", null, "x", null));
        matrix.getBuildersList().add(new RecordHolder("r1"));
        MatrixBuild build = j.assertBuildStatus(Result.FAILURE, matrix.scheduleBuild2(0));
        MatrixRun run = build.getExactRuns().get(0);
        assertEquals("ran", hook.get(), "the hook ran before the plugin locked");

        assertSame(pipeline.getLastBuild(), lrm.fromName("r1").getBuild(), "the pipeline holds r1");
        assertFalse(HOLDER_SEEN.containsKey(run.getFullDisplayName()), "build steps ran: " + HOLDER_SEEN);
        j.assertLogContains("failed to lock [r1]", run);
        j.assertLogContains(Messages.error_lockFailedBeforeBuild(), run);

        SemaphoreStep.success("hold/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(pipeline.getLastBuild()));
    }

    @Test
    @Issue("116")
    void freestyleBuildDoesNotRunWhenItsNamedResourceIsReservedAsItStarts(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResource("r1");
        AtomicReference<String> hook = beforeLockAtStart(
                FreeStyleBuild.class, run -> lrm.fromName("r1").setReservedBy("someone"));

        FreeStyleProject freestyle = j.createFreeStyleProject("freestyle");
        freestyle.addProperty(new RequiredResourcesProperty("r1", "RES", null, null, null));
        freestyle.getBuildersList().add(new RecordHolder("r1"));
        FreeStyleBuild build = j.assertBuildStatus(Result.FAILURE, freestyle.scheduleBuild2(0));
        assertEquals("ran", hook.get(), "the hook ran before the plugin locked");

        assertFalse(HOLDER_SEEN.containsKey(build.getFullDisplayName()), "build steps ran: " + HOLDER_SEEN);
        j.assertLogContains(Messages.error_lockFailedBeforeBuild(), build);
    }

    @Test
    @Issue("116")
    void freestyleBuildLocksTheResourcePickedInTheQueue(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("r1", "x");
        lrm.createResourceWithLabel("r2", "x");
        // The queue marker of r1 is gone by the time the build starts, as after it expired. The build
        // must still lock r1, which the queue picked for it, and not whatever is marked for the job.
        AtomicReference<String> hook = beforeLockAtStart(
                FreeStyleBuild.class, run -> lrm.fromName("r1").unqueue());

        FreeStyleProject freestyle = j.createFreeStyleProject("freestyle");
        freestyle.addProperty(new RequiredResourcesProperty(null, "RES", "1", "x", null));
        freestyle.getBuildersList().add(new RecordHolder("r1"));
        FreeStyleBuild build = j.buildAndAssertSuccess(freestyle);
        assertEquals("ran", hook.get(), "the hook ran before the plugin locked");

        assertEquals(build.getFullDisplayName(), HOLDER_SEEN.get(build.getFullDisplayName()));
        j.assertLogContains("acquired lock on [r1]", build);
        assertFalse(lrm.fromName("r1").isLocked(), "r1 is released after the build");
    }

    // ---------------------------------------------------------------------------

    private static WorkflowJob lockingPipeline(JenkinsRule j) throws Exception {
        WorkflowJob pipeline = j.createProject(WorkflowJob.class, "pipeline");
        pipeline.setDefinition(new CpsFlowDefinition("lock(label: 'x') { semaphore 'hold' }", true));
        return pipeline;
    }

    /** Starts the pipeline and waits until it holds the label inside its lock block. */
    private static void startAndHold(WorkflowJob pipeline) {
        try {
            WorkflowRun run = pipeline.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("hold/1", run);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /** Releases the pipeline and checks that the next build gets r1 and runs. */
    private static void releaseAndCheckNextBuild(JenkinsRule j, WorkflowJob pipeline, FreeStyleProject freestyle)
            throws Exception {
        SemaphoreStep.success("hold/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(pipeline.getLastBuild()));
        FreeStyleBuild next = j.buildAndAssertSuccess(freestyle);
        assertEquals(next.getFullDisplayName(), HOLDER_SEEN.get(next.getFullDisplayName()));
    }

    /**
     * Runs {@code action} once, when a build of {@code type} starts and before the plugin locks its
     * resources, which is the moment between leaving the queue and locking. Listeners with the same
     * ordinal run in class name order, so this one runs before {@code queue.LockRunListener}. Jenkins only
     * logs exceptions thrown by listeners, so the returned value says what happened: {@code "ran"}, or
     * why the action did not run. Each test asserts it.
     */
    private static <R extends Run<?, ?>> AtomicReference<String> beforeLockAtStart(Class<R> type, Consumer<R> action) {
        AtomicReference<String> outcome = new AtomicReference<>("did not run");
        AtomicBoolean done = new AtomicBoolean();
        ExtensionList.lookup(RunListener.class).add(new RunListener<Run<?, ?>>() {
            @Override
            public void onStarted(Run<?, ?> run, TaskListener listener) {
                if (type.isInstance(run) && done.compareAndSet(false, true)) {
                    LockableResource r1 = LockableResourcesManager.get().fromName("r1");
                    if (r1 == null || r1.getBuild() == run) {
                        outcome.set("the plugin locked before the hook ran");
                        return;
                    }
                    action.accept(type.cast(run));
                    outcome.set("ran");
                }
            }
        });
        return outcome;
    }

    /** Records which build holds the resource while this build's steps run. */
    private static final class RecordHolder extends TestBuilder {
        private final String resourceName;

        RecordHolder(String resourceName) {
            this.resourceName = resourceName;
        }

        @Override
        public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener) {
            LockableResource r = LockableResourcesManager.get().fromName(resourceName);
            String holder =
                    r == null || r.getBuild() == null ? "nobody" : r.getBuild().getFullDisplayName();
            HOLDER_SEEN.put(build.getFullDisplayName(), holder);
            return true;
        }
    }
}
