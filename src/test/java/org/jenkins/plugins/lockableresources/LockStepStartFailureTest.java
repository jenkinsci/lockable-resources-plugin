package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.util.StreamTaskListener;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.jenkins.plugins.lockableresources.queue.LockableResourcesStruct;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.nodes.StepStartNode;
import org.jenkinsci.plugins.workflow.flow.FlowDurabilityHint;
import org.jenkinsci.plugins.workflow.flow.StepListener;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.graphanalysis.DepthFirstScanner;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.job.properties.DurabilityHintJobProperty;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * The lock step must not fail, or leave a resource locked with no body running, when it cannot start
 * its body after the resources were locked (#909). On Windows the flow node write that records the end
 * of the wait can fail when another process holds the file.
 *
 * <p>The tests make that write fail the same way: with maximum survivability every node save writes
 * {@code workflow/<id>.xml} through a temporary file and a move, and a directory in place of that file
 * makes the move fail with an {@link IOException}.
 */
@WithJenkins
class LockStepStartFailureTest {

    private static WorkflowJob job(JenkinsRule j, String name, String script) throws Exception {
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, name);
        p.addProperty(new DurabilityHintJobProperty(FlowDurabilityHint.MAX_SURVIVABILITY));
        p.setDefinition(new CpsFlowDefinition(script, true));
        return p;
    }

    /** Puts a directory where the node file of the build is, so the next write of that node fails. */
    private static void breakNodeFile(Run<?, ?> build, String nodeId) throws IOException {
        Path file = build.getRootDir().toPath().resolve("workflow").resolve(nodeId + ".xml");
        Files.deleteIfExists(file);
        Files.createDirectories(file);
        Files.writeString(file.resolve("blocker"), "x", StandardCharsets.UTF_8);
    }

    private static StepStartNode lockNode(WorkflowRun build) {
        for (FlowNode n : new DepthFirstScanner().allNodes(build.getExecution())) {
            if (n instanceof StepStartNode s
                    && !s.isBody()
                    && s.getDescriptor() != null
                    && "lock".equals(s.getDescriptor().getFunctionName())) {
                return s;
            }
        }
        return null;
    }

    private static void waitUntilDone(WorkflowRun build) throws InterruptedException {
        long end = System.currentTimeMillis() + 60_000;
        while (build.isBuilding() && System.currentTimeMillis() < end) {
            Thread.sleep(100);
        }
        assertFalse(build.isBuilding(), build + " still runs");
    }

    /** Breaks the node file of the lock step of the job named {@link #job} right before the step starts. */
    @TestExtension("bodyRunsWhenTheWaitEndCannotBeSaved")
    public static class BreakLockNodeOnStart implements StepListener {
        static volatile String job;

        @Override
        public void notifyOfNewStep(Step step, StepContext context) {
            if (!(step instanceof LockStep)) {
                return;
            }
            try {
                Run<?, ?> run = context.get(Run.class);
                if (run != null && run.getParent().getFullName().equals(job)) {
                    breakNodeFile(run, context.get(FlowNode.class).getId());
                }
            } catch (IOException | InterruptedException e) {
                throw new AssertionError(e);
            }
        }
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    void bodyRunsWhenTheWaitEndCannotBeSaved(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("r", "label");
        WorkflowJob p = job(j, "p", "lock('r') { echo 'body ran' }\necho 'after lock'");
        BreakLockNodeOnStart.job = "p";
        WorkflowRun b;
        try {
            b = p.scheduleBuild2(0).waitForStart();
            waitUntilDone(b);
        } finally {
            BreakLockNodeOnStart.job = null;
        }

        j.assertBuildStatusSuccess(b);
        j.assertLogContains("body ran", b);
        j.assertLogContains("after lock", b);
        assertFalse(LockableResourcesManager.get().fromName("r").isLocked());
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    void waitingBuildStartsWhenItsWaitEndCannotBeSaved(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("r", "label");
        LockableResourcesManager.get().createResourceWithLabel("s", "label");
        waitingBuildStarts(j);
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    void waitingBuildStartsWhenItsWaitEndCannotBeSavedWithEphemeralResources(JenkinsRule j) throws Exception {
        waitingBuildStarts(j);
    }

    /**
     * Build a holds r and s, b waits for r and d waits for s. When a leaves its lock block, b starts
     * inside a's unlock, and the write that records the end of b's wait fails.
     */
    private static void waitingBuildStarts(JenkinsRule j) throws Exception {
        WorkflowJob pa = job(j, "a", "lock(resource: 'r', extra: [[resource: 's']]) { semaphore 'a' }\necho 'a done'");
        WorkflowJob pb = job(j, "b", "lock('r') { echo 'b body ran' }");
        WorkflowJob pd = job(j, "d", "lock('s') { echo 'd body ran' }");
        WorkflowJob pc = job(j, "c", "lock('r') { echo 'c body ran' }");

        WorkflowRun a = pa.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("a/1", a);
        WorkflowRun b = pb.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", b);
        WorkflowRun d = pd.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", d);
        StepStartNode node = lockNode(b);
        assertNotNull(node);
        breakNodeFile(b, node.getId());

        SemaphoreStep.success("a/1", null);
        waitUntilDone(a);
        waitUntilDone(b);
        waitUntilDone(d);

        // the build that freed r is not affected by the failure in b
        j.assertBuildStatusSuccess(a);
        j.assertLogContains("a done", a);
        j.assertBuildStatusSuccess(b);
        j.assertLogContains("b body ran", b);
        j.assertBuildStatusSuccess(d);

        WorkflowRun c = pc.scheduleBuild2(0).waitForStart();
        waitUntilDone(c);
        j.assertBuildStatusSuccess(c);
        j.assertLogContains("c body ran", c);
        LockableResource r = LockableResourcesManager.get().fromName("r");
        assertTrue(r == null || !r.isLocked());
    }

    /**
     * A waiting request whose body cannot start, here a mocked step context, gets the resource inside
     * the unlock of another build. It frees the resource again and fails, and neither the build that
     * freed the resource nor the next waiting build is affected.
     */
    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    void waitingRequestThatCannotStartDoesNotBlockOthers(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("r", "label");
        WorkflowJob pa = job(j, "a", "lock('r') { semaphore 'a' }\necho 'a done'");
        WorkflowJob pm = job(j, "m", "semaphore 'm'");
        WorkflowJob pc = job(j, "c", "lock('r') { echo 'c body ran' }");

        WorkflowRun a = pa.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("a/1", a);
        WorkflowRun m = pm.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("m/1", m);

        IllegalStateException failure = new IllegalStateException("cannot start the body");
        FlowNode node = mock(FlowNode.class);
        when(node.getId()).thenReturn("99");
        StepContext context = mock(StepContext.class);
        when(context.get(Run.class)).thenReturn(m);
        when(context.get(FlowNode.class)).thenReturn(node);
        when(context.get(TaskListener.class)).thenReturn(StreamTaskListener.fromStdout());
        when(context.newBodyInvoker()).thenThrow(failure);

        WorkflowRun c = pc.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", c);

        // a higher priority puts it before c; a coalesced save may try to write the mock, which only logs
        lrm.queueContext(
                context,
                Collections.singletonList(new LockableResourcesStruct(Collections.singletonList("r"))),
                "r",
                null,
                false,
                1);
        SemaphoreStep.success("a/1", null);
        waitUntilDone(a);
        j.assertBuildStatusSuccess(a);
        j.assertLogContains("a done", a);
        verify(context, timeout(10_000)).onFailure(same(failure));

        waitUntilDone(c);
        j.assertBuildStatusSuccess(c);
        j.assertLogContains("c body ran", c);
        assertFalse(lrm.fromName("r").isLocked());

        SemaphoreStep.success("m/1", null);
        waitUntilDone(m);
    }

    /** Any other failure to start the body frees the resources and fails the step instead of throwing. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void failureToStartTheBodyFreesTheResources(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("r", "label");
        WorkflowJob p = job(j, "p", "echo 'done'");
        WorkflowRun build = j.buildAndAssertSuccess(p);
        LockableResource r = lrm.fromName("r");
        assertTrue(lrm.lock(Collections.singletonList(r), build));

        IllegalStateException failure = new IllegalStateException("cannot start the body");
        StepContext context = mock(StepContext.class);
        when(context.get(Run.class)).thenReturn(build);
        when(context.get(FlowNode.class)).thenReturn(mock(FlowNode.class));
        when(context.get(TaskListener.class)).thenReturn(StreamTaskListener.fromStdout());
        when(context.newBodyInvoker()).thenThrow(failure);

        LinkedHashMap<String, List<LockableResourceProperty>> locked = new LinkedHashMap<>();
        locked.put("r", Collections.emptyList());
        assertDoesNotThrow(() -> LockStepExecution.proceed(locked, context, "r", null));

        verify(context).onFailure(same(failure));
        assertFalse(r.isLocked());
        assertNull(r.getBuild());
    }
}
