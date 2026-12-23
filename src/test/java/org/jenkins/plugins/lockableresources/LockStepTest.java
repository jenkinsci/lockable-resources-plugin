package org.jenkins.plugins.lockableresources;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasEntry;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.google.common.collect.ImmutableMap;
import hudson.model.Result;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CyclicBarrier;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import net.sf.json.JSONObject;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.flow.FlowExecution;
import org.jenkinsci.plugins.workflow.graph.BlockStartNode;
import org.jenkinsci.plugins.workflow.graph.FlowGraphWalker;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.graph.StepNode;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.jvnet.hudson.test.recipes.WithPlugin;

@WithJenkins
class LockStepTest extends LockStepTestBase {

    private static final Logger LOGGER = Logger.getLogger(LockStepTest.class.getName());

    @Test
    void autoCreateResource(JenkinsRule j) throws Exception {
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock('resource1') {
                    echo 'Resource locked'
                }
                echo 'Finish'""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        j.assertLogContains("Resource [resource1] did not exist. Created.", b1);

        assertNull(LockableResourcesManager.get().fromName("resource1"));
    }

    // Regression coverage for:
    // https://github.com/jenkinsci/lockable-resources-plugin/issues/677
    @Test
    @Issue("https://github.com/jenkinsci/lockable-resources-plugin/issues/677")
    void testIssue677ResourceLifecycle(JenkinsRule j) throws Exception {

        LockableResourcesManager manager = LockableResourcesManager.get();

        // P1 locks R1, R2 and R3.
        WorkflowJob p1 = j.jenkins.createProject(WorkflowJob.class, "issue677-p1");
        p1.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'R1', extra: [[resource: 'R2'], [resource: 'R3']]) {
                    semaphore 'hold-p1'
                }
                """, true));

        WorkflowRun b1 = p1.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("hold-p1/1", b1);
        assertSame(b1, manager.fromName("R1").getBuild());
        assertSame(b1, manager.fromName("R2").getBuild());
        assertSame(b1, manager.fromName("R3").getBuild());

        // P2 requests R2 and R3, so it must wait for P1.
        WorkflowJob p2 = j.jenkins.createProject(WorkflowJob.class, "issue677-p2");
        p2.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'R2', extra: [[resource: 'R3']]) {
                    semaphore 'hold-p2'
                }
                """, true));

        WorkflowRun b2 = p2.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", b2);

        // Release P1. P2 should now acquire R2 and R3.
        SemaphoreStep.success("hold-p1/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        SemaphoreStep.waitForStart("hold-p2/1", b2);

        // R1 is removed, while P2 holds R2 and R3.
        assertNull(manager.fromName("R1"));
        assertNotNull(manager.fromName("R2"));
        assertNotNull(manager.fromName("R3"));
        assertSame(b2, manager.fromName("R2").getBuild());
        assertSame(b2, manager.fromName("R3").getBuild());

        // P3 requests all three resources while P2 is active.
        WorkflowJob p3 = j.jenkins.createProject(WorkflowJob.class, "issue677-p3");
        p3.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'R1', extra: [[resource: 'R2'], [resource: 'R3']]) {
                    echo 'P3 acquired all resources'
                    semaphore 'hold-p3'
                }
                """, true));

        WorkflowRun b3 = p3.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", b3);

        // P3's request recreates temporary resource R1.
        assertNotNull(manager.fromName("R1"));
        assertNull(manager.fromName("R1").getBuild());
        assertSame(b2, manager.fromName("R2").getBuild());
        assertSame(b2, manager.fromName("R3").getBuild());

        // Release P2 and verify P3 can finish.
        SemaphoreStep.success("hold-p2/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        SemaphoreStep.waitForStart("hold-p3/1", b3);
        assertSame(b3, manager.fromName("R1").getBuild());
        assertSame(b3, manager.fromName("R2").getBuild());
        assertSame(b3, manager.fromName("R3").getBuild());
        SemaphoreStep.success("hold-p3/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b3));
        j.assertLogContains("P3 acquired all resources", b3);

        // Check that no null entries remain in the resource list.
        for (LockableResource resource : manager.getReadOnlyResources()) {
            assertNotNull(resource, "Issue #677: null resource found");
        }

        // All three temporary resources should be cleaned up.
        assertNull(manager.fromName("R1"));
        assertNull(manager.fromName("R2"));
        assertNull(manager.fromName("R3"));
    }

    // Regression coverage for:
    // https://github.com/jenkinsci/lockable-resources-plugin/issues/260
    @Test
    @Issue("260")
    void extraGetsEphemeralResourcesReleasedOneByOne(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();

        // job-1 and job-2 each create and lock one ephemeral resource.
        WorkflowJob job1 = j.jenkins.createProject(WorkflowJob.class, "job-1");
        job1.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource-1') {
                    semaphore 'job-1'
                }
                """, true));
        WorkflowJob job2 = j.jenkins.createProject(WorkflowJob.class, "job-2");
        job2.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource-2') {
                    semaphore 'job-2'
                }
                """, true));
        WorkflowRun b1 = job1.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("job-1/1", b1);
        WorkflowRun b2 = job2.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("job-2/1", b2);

        // job-all waits for both resources.
        WorkflowJob jobAll = j.jenkins.createProject(WorkflowJob.class, "job-all");
        jobAll.setDefinition(new CpsFlowDefinition("""
                lock(extra: [[resource: 'resource-1'], [resource: 'resource-2']]) {
                    semaphore 'job-all'
                }
                """, true));
        WorkflowRun bAll = jobAll.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution", bAll);

        // job-1 releases resource-1 first, while job-2 still holds resource-2, so job-all keeps waiting.
        SemaphoreStep.success("job-1/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        isPaused(bAll, 1, 1);
        SemaphoreStep.success("job-2/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));

        // job-all holds both resources, not only the one released last.
        SemaphoreStep.waitForStart("job-all/1", bAll);
        assertNotNull(manager.fromName("resource-1"));
        assertSame(bAll, manager.fromName("resource-1").getBuild());
        assertNotNull(manager.fromName("resource-2"));
        assertSame(bAll, manager.fromName("resource-2").getBuild());

        // So a new job-1 build waits for job-all instead of taking resource-1 at once.
        WorkflowRun b1Again = job1.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[resource-1] is locked by build " + bAll.getFullDisplayName(), b1Again);
        isPaused(b1Again, 1, 1);

        SemaphoreStep.success("job-all/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(bAll));
        SemaphoreStep.waitForStart("job-1/2", b1Again);
        assertSame(b1Again, manager.fromName("resource-1").getBuild());
        SemaphoreStep.success("job-1/2", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1Again));
    }

    @Test
    void lockWithMixedParameters(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setAllowEmptyOrNullValues(true);

        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
            timeout(time: 60, unit: 'SECONDS'){

              echo ""
              echo "----> Empty label"
              echo ""
              lock(label: '     ') {
                echo 'Nothing is locked because label is empty.'
              }

              echo ""
              echo "----> Empty label but resource"
              echo ""
              lock(label: '     ', resource: 'my-res') {
                echo 'Label is empty but resource is set to "my-res" -> "my-res" has been created'
              }

              echo ""
              echo "----> Unassigned/Undefined Label"
              echo ""
              catchError(buildResult: 'SUCCESS', stageResult: 'FAILURE') {
                lock(label: 'disko') {
                  echo 'This should not be possible since no resource with label "disko" has been defined.'
                }
              }

              echo ""
              echo "----> Request resource and extra resource"
              echo ""
              lock(resource: 'my-res', extra: [[resource: 'other-res']]) {
                echo 'Resources "my-res" and "other-res" are requested but need to be created first.'
              }

              echo ""
              echo "----> Request resource and extra resouce"
              echo ""
              lock(resource: '   ', label: null, extra: [[resource: 'extra-res']]) {
                echo 'Resource "extra-res" is requested but need to be created first.'
              }
            }
            echo 'Finish'""", true));
        WorkflowRun b1 = Objects.requireNonNull(p.scheduleBuild2(0)).waitForStart();
        j.assertBuildStatus(Result.SUCCESS, j.waitForCompletion(b1));
        j.assertLogContains("Nothing is locked because label is empty.", b1);
        j.assertLogContains("Label is empty but resource is set to \"my-res\" -> \"my-res\" has been created", b1);
        j.assertLogNotContains(
                "This should not be possible since no resource with label \"disko\" has been defined.", b1);
        j.assertLogContains("Resources \"my-res\" and \"other-res\" are requested but need to be created first.", b1);
        j.assertLogContains("Resource \"extra-res\" is requested but need to be created first.", b1);
    }

    @Test
    void lockWithLabel(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setAllowEmptyOrNullValues(true);

        lrm.createResourceWithLabel("resource1", "label1");
        lrm.createResourceWithLabel("resource2", "label-with-spaces");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                timeout(time: 60, unit: 'SECONDS'){
                  lock(label: 'label1', variable: 'var') {
                      echo "--> Resource locked: ${env.var}"
                  }
                  lock(label: ' label-with-spaces  ', variable: '    var_with_spaces ') {
                      echo "--> Resource locked (with spaces): ${env.var_with_spaces}"
                  }
                }
                echo 'Finish'""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));

        j.assertLogContains("--> Resource locked: resource1", b1);
        j.assertLogContains("Lock released on resource [Label: label1]", b1);
        assertNotNull(lrm.fromName("resource1"));

        j.assertLogContains("--> Resource locked (with spaces): resource2", b1);
        j.assertLogContains("Lock released on resource [Label: label-with-spaces]", b1);
        isPaused(b1, 2, 0);

        assertNotNull(lrm.fromName("resource2"));
    }

    @Test
    void lockRandomWithLabel(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1', variable: 'var', resourceSelectStrategy: 'random') {
                    echo "Resource locked: ${env.var}"
                }
                echo 'Finish'""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        j.assertLogContains("Lock released on resource [Label: label1]", b1);
        j.assertLogContains("Resource locked: resource1", b1);
        isPaused(b1, 1, 0);

        assertNotNull(LockableResourcesManager.get().fromName("resource1"));
    }

    @Test
    void lockOrderLabel(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        LockableResourcesManager.get().createResourceWithLabel("resource2", "label1");
        LockableResourcesManager.get().createResourceWithLabel("resource3", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1', quantity: 2) {
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait-inside/1", b1);

        WorkflowRun b2 = p.scheduleBuild2(0).waitForStart();
        // Ensure that b2 reaches the lock before b3
        j.waitForMessage("[Label: label1, Quantity: 2] is not free, waiting for execution ...", b2);
        j.waitForMessage("Found 1 available resource(s) with label [label1]. Waiting for correct amount: 2.", b2);
        isPaused(b2, 1, 1);
        WorkflowRun b3 = p.scheduleBuild2(0).waitForStart();
        // Both 2 and 3 are waiting for locking Label: label1, Quantity: 2
        j.waitForMessage("[Label: label1, Quantity: 2] is not free, waiting for execution ...", b3);
        j.waitForMessage("Found 1 available resource(s) with label [label1]. Waiting for correct amount: 2.", b3);
        isPaused(b3, 1, 1);

        // Unlock Label: label1, Quantity: 2
        SemaphoreStep.success("wait-inside/1", null);
        j.waitForMessage("Lock released on resource [Label: label1, Quantity: 2]", b1);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        isPaused(b1, 1, 0);

        // #2 gets the lock before #3 (in the order as they requested the lock)
        j.waitForMessage("Lock acquired on [Label: label1, Quantity: 2]", b2);
        SemaphoreStep.success("wait-inside/2", null);
        j.waitForMessage("Finish", b2);
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        isPaused(b2, 1, 0);
        j.waitForMessage("Lock acquired on [Label: label1, Quantity: 2]", b3);
        SemaphoreStep.success("wait-inside/3", null);
        j.waitForMessage("Finish", b3);
        j.assertBuildStatusSuccess(j.waitForCompletion(b3));
        isPaused(b3, 1, 0);

        assertNotNull(LockableResourcesManager.get().fromName("resource1"));
        assertNotNull(LockableResourcesManager.get().fromName("resource2"));
        assertNotNull(LockableResourcesManager.get().fromName("resource3"));
    }

    @Test
    void lockOrderLabelQuantity(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        LockableResourcesManager.get().createResourceWithLabel("resource2", "label1");
        LockableResourcesManager.get().createResourceWithLabel("resource3", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1', quantity: 2) {
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait-inside/1", b1);

        WorkflowRun b2 = p.scheduleBuild2(0).waitForStart();
        // Ensure that b2 reaches the lock before b3
        j.waitForMessage("[Label: label1, Quantity: 2] is not free, waiting for execution ...", b2);
        j.waitForMessage("Found 1 available resource(s) with label [label1]. Waiting for correct amount: 2.", b2);
        isPaused(b2, 1, 1);

        WorkflowJob p3 = j.jenkins.createProject(WorkflowJob.class, "p3");
        p3.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1', quantity: 1) {
                    semaphore 'wait-inside-quantity1'
                }
                echo 'Finish'""", true));
        WorkflowRun b3 = p3.scheduleBuild2(0).waitForStart();
        // While 2 continues waiting, 3 can continue directly
        SemaphoreStep.waitForStart("wait-inside-quantity1/1", b3);
        // Let 3 finish
        SemaphoreStep.success("wait-inside-quantity1/1", null);
        j.waitForMessage("Finish", b3);
        j.assertBuildStatusSuccess(j.waitForCompletion(b3));
        isPaused(b3, 1, 0);

        // Unlock Label: label1, Quantity: 2
        SemaphoreStep.success("wait-inside/1", null);
        j.waitForMessage("Lock released on resource [Label: label1, Quantity: 2]", b1);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        isPaused(b1, 1, 0);

        // #2 gets the lock before #3 (in the order as they requested the lock)
        j.waitForMessage("Lock acquired on [Label: label1, Quantity: 2]", b2);
        SemaphoreStep.success("wait-inside/2", null);
        j.waitForMessage("Finish", b2);
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        isPaused(b2, 1, 0);

        assertNotNull(LockableResourcesManager.get().fromName("resource1"));
        assertNotNull(LockableResourcesManager.get().fromName("resource2"));
        assertNotNull(LockableResourcesManager.get().fromName("resource3"));
    }

    @Test
    void lockOrderLabelQuantityFreedResources(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        LockableResourcesManager.get().createResourceWithLabel("resource2", "label1");
        LockableResourcesManager.get().createResourceWithLabel("resource3", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1') {
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait-inside/1", b1);

        JSONObject apiRes = TestHelpers.getResourceFromApi(j, "resource1", true);
        assertThat(apiRes, hasEntry("labels", "label1"));

        WorkflowJob p2 = j.jenkins.createProject(WorkflowJob.class, "p2");
        p2.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1', quantity: 2) {
                    semaphore 'wait-inside-quantity2'
                }
                echo 'Finish'""", true));
        WorkflowRun b2 = p2.scheduleBuild2(0).waitForStart();
        // Ensure that b2 reaches the lock before b3
        j.waitForMessage("[Label: label1, Quantity: 2] is not free, waiting for execution ...", b2);
        j.waitForMessage("Found 0 available resource(s) with label [label1]. Waiting for correct amount: 2.", b2);
        isPaused(b2, 1, 1);

        WorkflowJob p3 = j.jenkins.createProject(WorkflowJob.class, "p3");
        p3.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1', quantity: 1) {
                    semaphore 'wait-inside-quantity1'
                }
                echo 'Finish'""", true));
        WorkflowRun b3 = p3.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[Label: label1, Quantity: 1] is not free, waiting for execution ...", b3);
        j.waitForMessage("Found 0 available resource(s) with label [label1]. Waiting for correct amount: 1.", b3);
        isPaused(b3, 1, 1);

        // Unlock Label: label1
        SemaphoreStep.success("wait-inside/1", null);
        j.waitForMessage("Lock released on resource [Label: label1]", b1);
        isPaused(b1, 1, 0);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));

        // Both get their lock
        j.waitForMessage("Lock acquired on [Label: label1, Quantity: 2]", b2);
        j.waitForMessage("Lock acquired on [Label: label1, Quantity: 1]", b3);

        SemaphoreStep.success("wait-inside-quantity2/1", null);
        SemaphoreStep.success("wait-inside-quantity1/1", null);
        j.waitForMessage("Finish", b2);
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        j.waitForMessage("Finish", b3);
        j.assertBuildStatusSuccess(j.waitForCompletion(b3));
        isPaused(b2, 1, 0);
        isPaused(b3, 1, 0);

        assertNotNull(LockableResourcesManager.get().fromName("resource1"));
        assertNotNull(LockableResourcesManager.get().fromName("resource2"));
        assertNotNull(LockableResourcesManager.get().fromName("resource3"));
    }

    @Test
    void lockOrder(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResource("resource1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock('resource1') {
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait-inside/1", b1);

        WorkflowRun b2 = p.scheduleBuild2(0).waitForStart();
        // Ensure that b2 reaches the lock before b3
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b2);
        isPaused(b2, 1, 1);
        WorkflowRun b3 = p.scheduleBuild2(0).waitForStart();
        // Both 2 and 3 are waiting for locking resource1

        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b3);
        isPaused(b3, 1, 1);

        // Unlock resource1
        SemaphoreStep.success("wait-inside/1", null);
        j.waitForMessage("Lock released on resource [Resource: resource1]", b1);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        isPaused(b1, 1, 0);

        // #2 gets the lock before #3 (in the order as they requested the lock)
        j.waitForMessage("Trying to acquire lock on [Resource: resource1]", b2);
        SemaphoreStep.success("wait-inside/2", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        isPaused(b2, 1, 0);
        j.waitForMessage("Trying to acquire lock on [Resource: resource1]", b3);
        SemaphoreStep.success("wait-inside/3", null);
        j.waitForMessage("Finish", b3);
        j.assertBuildStatusSuccess(j.waitForCompletion(b3));
        isPaused(b3, 1, 0);
    }

    @Test
    void lockInverseOrder(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', inversePrecedence: true) {
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait-inside/1", b1);

        WorkflowRun b2 = p.scheduleBuild2(0).waitForStart();
        // Ensure that b2 reaches the lock before b3
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b2);
        isPaused(b2, 1, 1);
        WorkflowRun b3 = p.scheduleBuild2(0).waitForStart();
        // Both 2 and 3 are waiting for locking resource1

        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b3);
        isPaused(b3, 1, 1);

        // Unlock resource1
        SemaphoreStep.success("wait-inside/1", null);
        j.waitForMessage("Lock released on resource [Resource: resource1]", b1);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        isPaused(b1, 1, 0);

        // #3 gets the lock before #2 because of inversePrecedence
        j.waitForMessage("Trying to acquire lock on [Resource: resource1]", b3);
        SemaphoreStep.success("wait-inside/2", null);
        isPaused(b3, 1, 0);
        j.waitForMessage("Trying to acquire lock on [Resource: resource1]", b2);
        SemaphoreStep.success("wait-inside/3", null);
        j.waitForMessage("Finish", b3);
        j.assertBuildStatusSuccess(j.waitForCompletion(b3));
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        isPaused(b2, 1, 0);
    }

    @Test
    /*
      start time | job | resource  | inversePrecedence
      ------     |---  |---        |---
      00:01      | j1  | resource1 | false
      00:02      | j2  | resource1 | false
      00:03      | j3  | resource1 | **true**
      00:04      | j4  | resource1 | false
      00:05      | j5  | resource1 | **true**
      00:06      | j6  | resource1 | false

      expected lock order: j1 -> j5 -> j3 -> j2 -> j4 -> j6
    */
    @Issue("GITHUB-560")
    void lockInverseOrder2(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");

        /* *****
        00:01      | j1  | resource1 | false
        */
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', inversePrecedence: false) {
                     echo 'locked 1'
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait-inside/1", b1);

        /* *****
        00:02      | j2  | resource1 | false
        */
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', inversePrecedence: false) {
                     echo 'locked 2'
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b2 = p.scheduleBuild2(0).waitForStart();
        // Ensure that b2 reaches the lock before b3
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b2);

        /* *****
        00:03      | j3  | resource1 | true
        */
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', inversePrecedence: true) {
                     echo 'locked 3'
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b3 = p.scheduleBuild2(0).waitForStart();
        // Ensure that b3 reaches the lock before b4
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b3);

        /* *****
        00:04      | j4  | resource1 | false
        */
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', inversePrecedence: false) {
                     echo 'locked 4'
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b4 = p.scheduleBuild2(0).waitForStart();
        // Ensure that b4 reaches the lock before b4
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b4);

        /* *****
        00:05      | j5  | resource1 | true
        */
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', inversePrecedence: true) {
                     echo 'locked 5'
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b5 = p.scheduleBuild2(0).waitForStart();
        // Ensure that b5 reaches the lock before b6
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b5);

        /* *****
        00:06      | j6  | resource1 | false
        */
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', inversePrecedence: false) {
                     echo 'locked 6'
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b6 = p.scheduleBuild2(0).waitForStart();
        // Ensure that b6 reaches the lock
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b6);

        // check logs
        j.assertLogContains("locked 1", b1);
        j.assertLogNotContains("locked 2", b2);
        j.assertLogNotContains("locked 3", b3);
        j.assertLogNotContains("locked 4", b4);
        j.assertLogNotContains("locked 5", b5);
        j.assertLogNotContains("locked 6", b6);

        // release first lock (on build 1)
        SemaphoreStep.success("wait-inside/1", null);
        j.waitForMessage("Lock released on resource", b1);

        SemaphoreStep.waitForStart("wait-inside/2", b5);
        j.assertLogNotContains("locked 2", b2);
        j.assertLogNotContains("locked 3", b3);
        j.assertLogNotContains("locked 4", b4);
        j.assertLogContains("locked 5", b5);
        j.assertLogNotContains("locked 6", b6);

        // release 2. lock (on build 5)
        SemaphoreStep.success("wait-inside/2", null);
        j.waitForMessage("Lock released on resource", b5);

        SemaphoreStep.waitForStart("wait-inside/3", b3);
        j.assertLogNotContains("locked 2", b2);
        j.assertLogContains("locked 3", b3);
        j.assertLogNotContains("locked 4", b4);
        j.assertLogNotContains("locked 5", b6);

        // release 3. lock (on build 3)
        SemaphoreStep.success("wait-inside/3", null);
        j.waitForMessage("Lock released on resource", b3);

        SemaphoreStep.waitForStart("wait-inside/4", b2);
        j.assertLogContains("locked 2", b2);
        j.assertLogNotContains("locked 4", b4);
        j.assertLogNotContains("locked 6", b6);

        // release 4. lock (on build 2)
        SemaphoreStep.success("wait-inside/4", null);
        j.waitForMessage("Lock released on resource", b2);

        SemaphoreStep.waitForStart("wait-inside/5", b4);
        j.assertLogContains("locked 4", b4);
        j.assertLogNotContains("locked 6", b6);

        // release 5. lock (on build 4)
        SemaphoreStep.success("wait-inside/5", null);
        j.waitForMessage("Lock released on resource", b4);

        SemaphoreStep.waitForStart("wait-inside/6", b6);
        j.assertLogContains("locked 6", b6);

        // release 6. (last) lock (on build 6)
        SemaphoreStep.success("wait-inside/6", null);

        // wait for all jobs
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        j.assertBuildStatusSuccess(j.waitForCompletion(b3));
        j.assertBuildStatusSuccess(j.waitForCompletion(b4));
        j.assertBuildStatusSuccess(j.waitForCompletion(b5));
        j.assertBuildStatusSuccess(j.waitForCompletion(b6));
    }

    /**
     * start time | job | resource  | priority
     * ------     |---  |---        |---
     * 00:01      | j1  | resource1 | 0
     * 00:02      | j2  | resource1 | <default == 0>
     * 00:03      | j3  | resource1 | -1
     * 00:04      | j4  | resource1 | 10
     * 00:05      | j5  | resource1 | -2
     * 00:06      | j6  | resource1 | 100
     *
     * expected lock order: j1 -> j6 -> j4 -> j2 -> j3 -> j5
     */
    @Test
    @Issue("GITHUB-560")
    void lockWithPrio(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");

        // just dummy build to acquire lock
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', priority: 0) {
                     echo 'locked 1'
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait-inside/1", b1);

        // build with default priority
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1') {
                     echo 'locked 2'
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b2 = p.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b2);

        // build with negative prio
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', priority: -1) {
                     echo 'locked 3'
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b3 = p.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b3);

        // build with positive (low) prio
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', priority: 10) {
                     echo 'locked 4'
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b4 = p.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b4);

        // build with negative (lowest) prio
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', priority: -2) {
                     echo 'locked 5'
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b5 = p.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b5);

        // build with positive (highest) prio
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', priority: 100) {
                     echo 'locked 6'
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b6 = p.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b6);

        // check logs
        j.assertLogContains("locked 1", b1);
        j.assertLogNotContains("locked 2", b2);
        j.assertLogNotContains("locked 3", b3);
        j.assertLogNotContains("locked 4", b4);
        j.assertLogNotContains("locked 5", b5);
        j.assertLogNotContains("locked 6", b6);

        // release first lock (on build 1)
        SemaphoreStep.success("wait-inside/1", null);
        j.waitForMessage("Lock released on resource", b1);

        SemaphoreStep.waitForStart("wait-inside/2", b6);
        j.assertLogNotContains("locked 2", b2);
        j.assertLogNotContains("locked 3", b3);
        j.assertLogNotContains("locked 4", b4);
        j.assertLogNotContains("locked 5", b5);
        j.assertLogContains("locked 6", b6);

        // release 2. lock (on build 6)
        SemaphoreStep.success("wait-inside/2", null);
        j.waitForMessage("Lock released on resource", b6);

        SemaphoreStep.waitForStart("wait-inside/3", b4);
        j.assertLogNotContains("locked 2", b2);
        j.assertLogNotContains("locked 3", b3);
        j.assertLogContains("locked 4", b4);
        j.assertLogNotContains("locked 5", b5);

        // release 3. lock (on build 4)
        SemaphoreStep.success("wait-inside/3", null);
        j.waitForMessage("Lock released on resource", b4);

        SemaphoreStep.waitForStart("wait-inside/4", b2);
        j.assertLogContains("locked 2", b2);
        j.assertLogNotContains("locked 3", b3);
        j.assertLogNotContains("locked 5", b5);

        // release 4. lock (on build 2)
        SemaphoreStep.success("wait-inside/4", null);
        j.waitForMessage("Lock released on resource", b2);

        SemaphoreStep.waitForStart("wait-inside/5", b2);
        j.assertLogContains("locked 3", b3);
        j.assertLogNotContains("locked 5", b5);

        // release 5. lock (on build 3)
        SemaphoreStep.success("wait-inside/5", null);
        j.waitForMessage("Lock released on resource", b3);

        SemaphoreStep.waitForStart("wait-inside/6", b5);
        j.assertLogContains("locked 5", b5);

        // release 6. (last) lock (on build 5)
        SemaphoreStep.success("wait-inside/6", null);

        // wait for all jobs
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        j.assertBuildStatusSuccess(j.waitForCompletion(b3));
        j.assertBuildStatusSuccess(j.waitForCompletion(b4));
        j.assertBuildStatusSuccess(j.waitForCompletion(b5));
        j.assertBuildStatusSuccess(j.waitForCompletion(b6));
    }

    @Test
    void parallelLock(JenkinsRule j) throws Exception {
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                parallel a: {
                    semaphore 'before-a'
                    lock('resource1') {
                        semaphore 'inside-a'
                    }
                }, b: {
                    lock('resource1') {
                        semaphore 'wait-b'
                    }
                }
                """, true));

        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait-b/1", b1);
        SemaphoreStep.waitForStart("before-a/1", b1);
        // both messages are in the log because branch b acquired the lock and branch a is waiting to
        // lock
        j.waitForMessage("Trying to acquire lock on [Resource: resource1]", b1);
        SemaphoreStep.success("before-a/1", null);
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b1);
        isPaused(b1, 2, 1);

        SemaphoreStep.success("wait-b/1", null);

        j.waitForMessage("Trying to acquire lock on [Resource: resource1]", b1);
        SemaphoreStep.waitForStart("inside-a/1", b1);
        isPaused(b1, 2, 0);
        SemaphoreStep.success("inside-a/1", null);

        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        assertNull(LockableResourcesManager.get().fromName("resource1"));
    }

    @Test
    void parallelLockWithSpaces(JenkinsRule j) throws Exception {
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                parallel a: {
                    semaphore 'before-a'
                    lock('    resource1 ') {
                        semaphore 'inside-a'
                    }
                }, b: {
                    lock(' resource1   ') {
                        semaphore 'wait-b'
                    }
                }
                """, true));

        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait-b/1", b1);
        SemaphoreStep.waitForStart("before-a/1", b1);
        // both messages are in the log because branch b acquired the lock and branch a is waiting to
        // lock
        j.waitForMessage("Trying to acquire lock on [Resource: resource1]", b1);
        SemaphoreStep.success("before-a/1", null);
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b1);
        isPaused(b1, 2, 1);

        SemaphoreStep.success("wait-b/1", null);

        j.waitForMessage("Trying to acquire lock on [Resource: resource1]", b1);
        SemaphoreStep.waitForStart("inside-a/1", b1);
        isPaused(b1, 2, 0);
        SemaphoreStep.success("inside-a/1", null);

        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        assertNull(LockableResourcesManager.get().fromName("resource1"));
    }

    @Test
    void unlockButtonWithWaitingRuns(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResource("resource1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("lock('resource1') { semaphore('wait-inside') }", true));

        WorkflowRun prevBuild = null;
        try (TestHelpers testHelpers = new TestHelpers()) {
            for (int i = 0; i < 3; i++) {
                WorkflowRun rNext = p.scheduleBuild2(0).waitForStart();
                LOGGER.info("start build " + rNext);
                if (prevBuild != null) {
                    LOGGER.info(rNext + " waits for locked by " + prevBuild);
                    j.waitForMessage("[resource1] is locked by build " + prevBuild.getFullDisplayName(), rNext);
                    LOGGER.info("is paused " + rNext);
                    isPaused(rNext, 1, 1);
                    LOGGER.info("unlock resource1");
                    testHelpers.clickButton("unlock", "resource1");
                }

                LOGGER.info("wait for 1 " + rNext);
                j.waitForMessage("Trying to acquire lock on [Resource: resource1]", rNext);

                LOGGER.info("wait sem 1 " + rNext);
                SemaphoreStep.waitForStart("wait-inside/" + (i + 1), rNext);
                LOGGER.info("is paused 1 " + rNext);
                isPaused(rNext, 1, 0);

                if (prevBuild != null) {
                    LOGGER.info("wait sem 2" + rNext);
                    SemaphoreStep.success("wait-inside/" + i, null);
                    j.assertBuildStatusSuccess(j.waitForCompletion(prevBuild));
                }
                prevBuild = rNext;
            }
            LOGGER.info("wait sem 3");
            SemaphoreStep.success("wait-inside/3", null);
            j.assertBuildStatusSuccess(j.waitForCompletion(prevBuild));
        }
    }

    @Issue("JENKINS-40879")
    @Test
    void parallelLockRelease(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResource("resource1");
        LockableResourcesManager.get().createResource("resource2");
        WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "j");
        job.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1') {
                    semaphore 'wait-inside-1'
                }
                lock(resource: 'resource2') {\s
                    echo 'Entering semaphore now'
                    semaphore 'wait-inside-2'
                }
                """, true));

        List<WorkflowRun> nextRuns = new ArrayList<>();

        WorkflowRun toUnlock = null;
        for (int i = 0; i < 5; i++) {
            WorkflowRun rNext = job.scheduleBuild2(0).waitForStart();
            if (toUnlock != null) {
                j.waitForMessage("[resource1] is locked by build " + toUnlock.getFullDisplayName(), rNext);
                isPaused(rNext, 1, 1);
                SemaphoreStep.success("wait-inside-1/" + i, null);
            }
            SemaphoreStep.waitForStart("wait-inside-1/" + (i + 1), rNext);
            isPaused(rNext, 1, 0);
            nextRuns.add(rNext);
            toUnlock = rNext;
        }
        SemaphoreStep.success("wait-inside-1/" + nextRuns.size(), null);
        waitAndClear(j, 1, nextRuns);
    }

    private static void waitAndClear(JenkinsRule j, int semaphoreIndex, List<WorkflowRun> nextRuns) throws Exception {
        WorkflowRun toClear = nextRuns.get(0);

        LOGGER.info("Waiting for semaphore to start for " + toClear.getNumber());
        SemaphoreStep.waitForStart("wait-inside-2/" + semaphoreIndex, toClear);

        List<WorkflowRun> remainingRuns = new ArrayList<>();

        if (nextRuns.size() > 1) {
            remainingRuns.addAll(nextRuns.subList(1, nextRuns.size()));

            for (WorkflowRun r : remainingRuns) {
                LOGGER.info("Verifying no semaphore yet for " + r.getNumber());
                j.assertLogNotContains("Entering semaphore now", r);
            }
        }

        SemaphoreStep.success("wait-inside-2/" + semaphoreIndex, null);
        LOGGER.info("Waiting for " + toClear.getNumber() + " to complete");
        j.assertBuildStatusSuccess(j.waitForCompletion(toClear));

        if (!remainingRuns.isEmpty()) {
            waitAndClear(j, semaphoreIndex + 1, remainingRuns);
        }
    }

    @Test
    @WithPlugin("jobConfigHistory.hpi")
    void lockWithLabelConcurrent(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        final WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                import java.util.Random;\s
                Random random = new Random(0);
                lock(label: 'label1') {
                  echo 'Resource locked'
                  sleep random.nextInt(10)*100
                }
                echo 'Finish'""", true));
        final CyclicBarrier barrier = new CyclicBarrier(51);
        for (int i = 0; i < 50; i++) {
            Thread thread = new Thread(() -> {
                try {
                    barrier.await();
                    p.scheduleBuild2(0).waitForStart();
                } catch (Exception e) {
                    LOGGER.info("Failed to start pipeline job");
                }
            });
            thread.start();
        }
        barrier.await();
        j.waitUntilNoActivity();
    }

    @Test
    void lockMultipleResources(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResource("resource1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', extra: [[resource: 'resource2']]) {
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait-inside/1", b1);

        WorkflowJob p2 = j.jenkins.createProject(WorkflowJob.class, "p2");
        p2.setDefinition(new CpsFlowDefinition("""
                lock('resource1') {
                    semaphore 'wait-inside-p2'
                }
                echo 'Finish'""", true));
        WorkflowRun b2 = p2.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b2);
        isPaused(b2, 1, 1);

        WorkflowJob p3 = j.jenkins.createProject(WorkflowJob.class, "p3");
        p3.setDefinition(new CpsFlowDefinition("""
                lock('resource2') {
                    semaphore 'wait-inside-p3'
                }
                echo 'Finish'""", true));
        WorkflowRun b3 = p3.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[resource2] is locked by build " + b1.getFullDisplayName(), b3);
        isPaused(b3, 1, 1);

        // Unlock resources
        SemaphoreStep.success("wait-inside/1", null);
        j.waitForMessage("Lock released on resource [{Resource: resource1},{Resource: resource2}]", b1);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        isPaused(b1, 1, 0);

        // Both get their lock
        j.waitForMessage("Trying to acquire lock on [Resource: resource1]", b2);
        j.waitForMessage("Lock acquired on [Resource: resource2]", b3);

        SemaphoreStep.success("wait-inside-p2/1", null);
        SemaphoreStep.success("wait-inside-p3/1", null);
        j.waitForMessage("Finish", b2);
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        j.waitForMessage("Finish", b3);
        j.assertBuildStatusSuccess(j.waitForCompletion(b3));
        isPaused(b2, 1, 0);
        isPaused(b3, 1, 0);
    }

    @Test
    void lockWithLabelAndResource(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResource("resource1");
        LockableResourcesManager.get().createResourceWithLabel("resource2", "label1");
        LockableResourcesManager.get().createResourceWithLabel("resource3", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1   ', extra: [[resource: ' resource1    ']]) {
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait-inside/1", b1);

        WorkflowJob p2 = j.jenkins.createProject(WorkflowJob.class, "p2");
        p2.setDefinition(new CpsFlowDefinition("""
                lock('    resource1 ') {
                    semaphore 'wait-inside-p2'
                }
                echo 'Finish'""", true));
        WorkflowRun b2 = p2.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b2);
        isPaused(b2, 1, 1);

        WorkflowJob p3 = j.jenkins.createProject(WorkflowJob.class, "p3");
        p3.setDefinition(new CpsFlowDefinition("""
                lock(label: '   label1') {
                    semaphore 'wait-inside-p3'
                }
                echo 'Finish'""", true));
        WorkflowRun b3 = p3.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[Label: label1] is not free, waiting for execution ...", b3);
        isPaused(b3, 1, 1);

        // Unlock resources
        SemaphoreStep.success("wait-inside/1", null);
        j.waitForMessage("Lock released on resource [{Label: label1},{Resource: resource1}]", b1);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        isPaused(b2, 1, 0);

        // Both get their lock
        j.waitForMessage("Trying to acquire lock on [Resource: resource1]", b2);
        j.waitForMessage("Lock acquired on [Label: label1]", b3);

        SemaphoreStep.success("wait-inside-p2/1", null);
        SemaphoreStep.success("wait-inside-p3/1", null);
        j.waitForMessage("Finish", b2);
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        j.waitForMessage("Finish", b3);
        j.assertBuildStatusSuccess(j.waitForCompletion(b3));
        isPaused(b2, 1, 0);
        isPaused(b3, 1, 0);
    }

    @Test
    @Issue("https://github.com/jenkinsci/lockable-resources-plugin/issues/203")
    void lockExplainsLockedExtraResource(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResource("free-resource");
        LockableResourcesManager.get().createResource("busy-resource");
        WorkflowRun holder = holdResource(j, "busy-resource");

        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'free-resource', extra: [[resource: 'busy-resource']]) {
                    echo 'Inside'
                }""", true));
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution ...", b);
        j.assertLogContains("The resource [busy-resource] is locked by build " + holder.getFullDisplayName(), b);
        j.assertLogNotContains("The resource [free-resource]", b);

        SemaphoreStep.success("hold/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(holder));
        j.waitForMessage("Inside", b);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
    }

    @Test
    @Issue("https://github.com/jenkinsci/lockable-resources-plugin/issues/203")
    void lockNamesLabelWithoutAvailableResources(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResource("free-resource");
        LockableResourcesManager.get().createResourceWithLabel("busy-resource", "busy-label");
        WorkflowRun holder = holdResource(j, "busy-resource");

        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'free-resource', extra: [[label: 'busy-label', quantity: 1]]) {
                    echo 'Inside'
                }""", true));
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution ...", b);
        j.assertLogContains("Found 0 available resource(s) with label [busy-label]. Waiting for correct amount: 1.", b);

        SemaphoreStep.success("hold/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(holder));
        j.waitForMessage("Inside", b);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
    }

    @Test
    @Issue("https://github.com/jenkinsci/lockable-resources-plugin/issues/203")
    void lockExplainsBlockingLabelOnce(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("free-resource", "free-label");
        LockableResourcesManager.get().createResourceWithLabel("busy-resource", "busy-label");
        WorkflowRun holder = holdResource(j, "busy-resource");

        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(label: 'free-label', quantity: 1, extra: [[label: 'busy-label', quantity: 1]]) {
                    echo 'Inside'
                }""", true));
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        j.waitForMessage("is not free, waiting for execution ...", b);
        String log = JenkinsRule.getLog(b);
        assertEquals(
                1,
                occurrences(
                        log, "Found 0 available resource(s) with label [busy-label]. Waiting for correct amount: 1."),
                log);
        assertEquals(1, occurrences(log, "The resource [busy-resource] is locked by build"), log);

        SemaphoreStep.success("hold/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(holder));
        j.waitForMessage("Inside", b);
        j.assertBuildStatusSuccess(j.waitForCompletion(b));
    }

    /** Starts a build that locks {@code resource} and keeps it until the semaphore {@code hold/1} is released. */
    private static WorkflowRun holdResource(JenkinsRule j, String resource) throws Exception {
        WorkflowJob holder = j.jenkins.createProject(WorkflowJob.class, "holder");
        holder.setDefinition(new CpsFlowDefinition("lock('" + resource + "') { semaphore 'hold' }", true));
        WorkflowRun run = holder.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("hold/1", run);
        return run;
    }

    private static int occurrences(String text, String part) {
        return text.split(Pattern.quote(part), -1).length - 1;
    }

    @Test
    void lockWithLabelAndLabeledResource(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        LockableResourcesManager.get().createResourceWithLabel("resource2", "label1");
        LockableResourcesManager.get().createResourceWithLabel("resource3", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1', extra: [[resource: 'resource1']]) {
                    semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();

        j.waitForMessage("Extra filter tries to allocate pre-reserved resources.", b1);

        SemaphoreStep.waitForStart("wait-inside/1", b1);

        WorkflowJob p2 = j.jenkins.createProject(WorkflowJob.class, "p2");
        p2.setDefinition(new CpsFlowDefinition("""
                lock('resource1') {
                    semaphore 'wait-inside-p2'
                }
                echo 'Finish'""", true));
        WorkflowRun b2 = p2.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[resource1] is locked by build " + b1.getFullDisplayName(), b2);
        isPaused(b2, 1, 1);

        WorkflowJob p3 = j.jenkins.createProject(WorkflowJob.class, "p3");
        p3.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1') {
                    semaphore 'wait-inside-p3'
                }
                echo 'Finish'""", true));
        WorkflowRun b3 = p3.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[Label: label1] is not free, waiting for execution ...", b3);
        isPaused(b3, 1, 1);

        // Unlock resources
        SemaphoreStep.success("wait-inside/1", null);
        j.waitForMessage("Lock released on resource [{Label: label1},{Resource: resource1}]", b1);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        isPaused(b1, 1, 0);

        // #2 gets the lock before #3 (in the order as they requested the lock)
        j.waitForMessage("Trying to acquire lock on [Resource: resource1]", b2);
        SemaphoreStep.success("wait-inside-p2/1", null);
        j.waitForMessage("Finish", b2);
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        isPaused(b2, 1, 0);
        j.waitForMessage("Lock acquired on [Label: label1]", b3);
        SemaphoreStep.success("wait-inside-p3/1", null);
        j.waitForMessage("Finish", b3);
        j.assertBuildStatusSuccess(j.waitForCompletion(b3));
        isPaused(b3, 1, 0);

        assertNotNull(LockableResourcesManager.get().fromName("resource1"));
        assertNotNull(LockableResourcesManager.get().fromName("resource2"));
        assertNotNull(LockableResourcesManager.get().fromName("resource3"));
    }

    @Test
    void lockWithLabelAndLabeledResourceQuantity(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        LockableResourcesManager.get().createResourceWithLabel("resource2", "label1");
        LockableResourcesManager.get().createResourceWithLabel("resource3", "label1");
        LockableResourcesManager.get().createResourceWithLabel("resource4", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(variable: 'var', extra: [[resource: 'resource4'], [resource: 'resource2'], \
                [label: 'label1', quantity: 2]]) {
                  def lockedResources = env.var.split(',').sort()
                  echo "Resources locked: ${lockedResources}"
                  semaphore 'wait-inside'
                }
                echo 'Finish'""", true));
        // #1 should lock as few resources as possible
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait-inside/1", b1);

        j.waitForMessage("Extra filter tries to allocate pre-reserved resources.", b1);
        j.waitForMessage("Resources locked: [resource2, resource4]", b1);

        WorkflowJob p2 = j.jenkins.createProject(WorkflowJob.class, "p2");
        p2.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1', variable: 'var', quantity: 3) {
                    def lockedResources = env.var.split(',').sort()
                    echo "Resources locked: ${lockedResources}"
                    semaphore 'wait-inside-quantity3'
                }
                echo 'Finish'""", true));
        WorkflowRun b2 = p2.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[Label: label1, Quantity: 3] is not free, waiting for execution ...", b2);
        j.waitForMessage("Found 2 available resource(s) with label [label1]. Waiting for correct amount: 3.", b2);
        isPaused(b2, 1, 1);

        WorkflowJob p3 = j.jenkins.createProject(WorkflowJob.class, "p3");
        p3.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1', variable: 'var', quantity: 2) {
                    def lockedResources = env.var.split(',').sort()
                    echo "Resources locked: ${lockedResources}"
                    semaphore 'wait-inside-quantity2'
                }
                echo 'Finish'""", true));
        WorkflowRun b3 = p3.scheduleBuild2(0).waitForStart();
        // While 2 continues waiting, 3 can continue directly
        SemaphoreStep.waitForStart("wait-inside-quantity2/1", b3);
        // Let 3 finish
        SemaphoreStep.success("wait-inside-quantity2/1", null);
        j.waitForMessage("Finish", b3);
        j.assertBuildStatusSuccess(j.waitForCompletion(b3));
        j.assertLogContains("Resources locked: [resource1, resource3]", b3);
        isPaused(b3, 1, 0);

        // Unlock resources
        SemaphoreStep.success("wait-inside/1", null);
        j.waitForMessage(
                "Lock released on resource [{Resource: resource4},{Resource: resource2},{Label: label1, Quantity: 2}]",
                b1);
        j.assertLogContains("Resources locked: [resource2, resource4]", b1);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        isPaused(b1, 1, 0);

        // #2 gets the lock
        j.waitForMessage("Lock acquired on [Label: label1, Quantity: 3]", b2);
        SemaphoreStep.success("wait-inside-quantity3/1", null);
        j.waitForMessage("Finish", b2);
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        // Could be any 3 resources, so just check the beginning of the message
        j.assertLogContains("Resources locked: [resource", b2);
        isPaused(b2, 1, 0);

        assertNotNull(LockableResourcesManager.get().fromName("resource1"));
        assertNotNull(LockableResourcesManager.get().fromName("resource2"));
        assertNotNull(LockableResourcesManager.get().fromName("resource3"));
        assertNotNull(LockableResourcesManager.get().fromName("resource4"));
    }

    @Test
    void locksExposeResourceLabels(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1 fast");
        LockableResourcesManager.get().createResource("resource2");
        WorkflowJob project = j.jenkins.createProject(WorkflowJob.class, "labels");
        project.setDefinition(new CpsFlowDefinition("""
                                lock(resource: 'resource1', extra: [[resource: 'resource2']], variable: 'LOCKED') {
                                    assert env.LOCKED0_LABELS == 'label1 fast'
                                    assert env.LOCKED_LABELS == 'label1 fast'
                                      assert env.LOCKED1_LABELS == null
                                }
                                assert env.LOCKED0_LABELS == null
                                assert env.LOCKED_LABELS == null
                                assert env.LOCKED1_LABELS == null
                                """, true));
        j.assertBuildStatusSuccess(project.scheduleBuild2(0));
    }

    @Test
    void nestedLabelAliasShadowsAndRestoresOuterVariable(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("PLC", "hw fast");
        LockableResourcesManager.get().createResource("PLC_LABELS");
        WorkflowJob project = j.jenkins.createProject(WorkflowJob.class, "label-collision");
        project.setDefinition(new CpsFlowDefinition("""
                                lock(resource: 'PLC_LABELS', variable: 'PLC_LABELS') {
                                    assert env.PLC_LABELS == 'PLC_LABELS'
                                    lock(resource: 'PLC', variable: 'PLC') {
                                        assert env.PLC_LABELS == 'hw fast'
                                    }
                                    assert env.PLC_LABELS == 'PLC_LABELS'
                                }
                                assert env.PLC_LABELS == null
                                """, true));
        j.assertBuildStatusSuccess(project.scheduleBuild2(0));
    }

    @Test
    void multipleLocksFillVariables(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        LockableResourcesManager.get().createResourceWithLabel("resource2", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1', variable: 'someVar', quantity: 2) {
                  echo "VAR IS ${env.someVar.split(',').sort()}"
                  echo "VAR0or1 IS $env.someVar0"
                  echo "VAR0or1 IS $env.someVar1"
                  echo "VAR2 IS $env.someVar2"
                }""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));

        // Variable should have been filled
        j.assertLogContains("VAR IS [resource1, resource2]", b1);
        j.assertLogContains("VAR0or1 IS resource1", b1);
        j.assertLogContains("VAR0or1 IS resource2", b1);
        j.assertLogContains("VAR2 IS null", b1);
    }

    @Test
    void locksInVariablesAreInTheRequestedOrder(JenkinsRule j) throws Exception {
        List<String> extras = new ArrayList<>();
        List<String> eachVar = new ArrayList<>();
        for (int i = 0; i < 100; ++i) {
            LockableResourcesManager.get().createResource("extra" + i);
            extras.add("[resource: 'extra" + i + "', quantity:1]");
            eachVar.add("  echo \"VAR" + (i + 1) + " IS ${env.var" + (i + 1) + "}\"\n");
        }
        LockableResourcesManager.get().createResource("main");

        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(
                "lock(variable: 'var', resource: 'main', quantity: 1, extra: ["
                        + String.join(",", extras)
                        + "]) {\n"
                        + "  echo \"VAR IS ${env.var}\"\n"
                        + "  echo \"VAR0 IS ${env.var0}\"\n"
                        + String.join("\n", eachVar)
                        + "}",
                true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));

        // Variable should have been filled
        j.assertLogContains(
                "VAR IS main,extra0,extra1,extra2,extra3,extra4,extra5,extra6,extra7,extra8,extra9,extra10,extra11,"
                        + "extra12,extra13,extra14,extra15,extra16,extra17,extra18,extra19,extra20,extra21,extra22,extra23,extra24,extra25,extra26,"
                        + "extra27,extra28,extra29,extra30,extra31,extra32,extra33,extra34,extra35,extra36,extra37,extra38,extra39,extra40,extra41,"
                        + "extra42,extra43,extra44,extra45,extra46,extra47,extra48,extra49,extra50,extra51,extra52,extra53,extra54,extra55,extra56,"
                        + "extra57,extra58,extra59,extra60,extra61,extra62,extra63,extra64,extra65,extra66,extra67,extra68,extra69,extra70,extra71,"
                        + "extra72,extra73,extra74,extra75,extra76,extra77,extra78,extra79,extra80,extra81,extra82,extra83,extra84,extra85,extra86,"
                        + "extra87,extra88,extra89,extra90,extra91,extra92,extra93,extra94,extra95,extra96,extra97,extra98,extra99",
                b1);

        j.assertLogContains("VAR0 IS main", b1);
        for (int i = 0; i < 100; ++i) {
            j.assertLogContains("VAR" + (i + 1) + " IS extra" + i, b1);
        }
    }

    @Test
    @Issue("JENKINS-50176")
    void lockWithLabelFillsVariable(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1', variable: 'someVar') {
                  semaphore 'wait-inside'
                  echo "VAR IS $env.someVar"
                }""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait-inside/1", b1);

        WorkflowJob p2 = j.jenkins.createProject(WorkflowJob.class, "p2");
        p2.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1', variable: 'someVar2') {
                  echo "VAR2 IS $env.someVar2"
                }""", true));
        WorkflowRun b2 = p2.scheduleBuild2(0).waitForStart();
        j.waitForMessage(", waiting for execution ...", b2);
        isPaused(b2, 1, 1);

        // Unlock resources
        SemaphoreStep.success("wait-inside/1", null);
        j.waitForMessage("Lock released on resource", b1);
        isPaused(b1, 1, 0);

        // Now job 2 should get and release the lock...
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
        isPaused(b2, 1, 0);

        // Variable should have been filled in both cases
        j.assertLogContains("VAR IS resource1", b1);
        j.assertLogContains("VAR2 IS resource1", b2);
    }

    @Test
    @Issue("JENKINS-50176")
    void parallelLockWithLabelFillsVariable(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                parallel p1: {
                  lock(label: 'label1', variable: 'someVar') {
                    semaphore 'wait-inside'
                    echo "VAR IS $env.someVar"
                  }
                },
                p2: {
                  semaphore 'wait-outside'
                  lock(label: 'label1', variable: 'someVar2') {
                    echo "VAR2 IS $env.someVar2"
                  }
                }""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait-outside/1", b1);
        SemaphoreStep.waitForStart("wait-inside/1", b1);
        SemaphoreStep.success("wait-outside/1", null);

        j.waitForMessage(", waiting for execution ...", b1);
        isPaused(b1, 2, 1);

        // Unlock resources
        SemaphoreStep.success("wait-inside/1", null);
        j.waitForMessage("Lock released on resource", b1);

        // wait until both resources are free.
        // otherwise the next isPaused() check might fail
        j.waitForMessage("VAR2 IS", b1);
        // this sometimes fails, but it does not looks like a failure in the plugin self
        // and it is not necessary to check it here, because this test case will check
        // env variable resolution and not if the paused actions works
        // therefore, when it fails again, you can comment it out.
        // isPaused(b1, 2, 0);

        // Now the second parallel branch should get and release the lock...
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        isPaused(b1, 2, 0);

        // Variable should have been filled in both cases
        j.assertLogContains("VAR IS resource1", b1);
        j.assertLogContains("VAR2 IS resource1", b1);
    }

    @Test
    @Issue("JENKINS-54541")
    void unreserveSetsVariable(JenkinsRule j) throws Exception {
        LockableResourcesManager lm = LockableResourcesManager.get();
        lm.createResourceWithLabel("resource1", "label1");
        lm.reserve(Collections.singletonList(lm.fromName("resource1")), "test");

        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1', variable: 'someVar') {
                  echo "VAR IS $env.someVar"
                }""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();

        j.waitForMessage(", waiting for execution ...", b1);
        lm.unreserve(Collections.singletonList(lm.fromName("resource1")));
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));

        // Variable should have been filled
        j.assertLogContains("VAR IS resource1", b1);
    }

    @Test
    void reserveInsideLockHonoured(JenkinsRule j) throws Exception {

        // to see detailed lock causes
        System.setProperty(Constants.SYSTEM_PROPERTY_PRINT_BLOCKED_RESOURCE, "-1");
        System.setProperty(Constants.SYSTEM_PROPERTY_PRINT_QUEUE_INFO, "-1");

        // Use-case is a job keeping the resource reserved so it can use
        // it in other stages and free it later, not all in one closure
        // Variant: using the LockableResourcesManager to manipulate
        // the LockableResource object(s) (with its synchronized code)
        LockableResourcesManager lm = LockableResourcesManager.get();
        lm.createResourceWithLabel("resource1", "label1");

        // Can't store in CPS script variable because not serializable:
        String lmget = "org.jenkins.plugins.lockableresources.LockableResourcesManager.get()";
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "reserveInsideLockHonoured");
        p.setDefinition(new CpsFlowDefinition(
                "timeout(2) {\n"
                        + "parallel p1: {\n"
                        + "  org.jenkins.plugins.lockableresources.LockableResource lr = null\n"
                        + "  lock(label: 'label1', variable: 'LOCK_NAME') {\n"
                        + "    echo \"VAR IS $env.LOCK_NAME\"\n"
                        + "    lr = "
                        + lmget
                        + ".fromName(env.LOCK_NAME)\n"
                        + "    echo \"Locked resource cause 1-1: ${lr.getLockCause()}\"\n"
                        + "    echo \"Locked resource reservedBy 1-1: ${lr.getReservedBy()}\"\n"
                        + "    def res = "
                        + lmget
                        + ".reserve([lr], 'test2a')\n"
                        + "    echo \"Locked resource cause 1-2a: ${lr.getLockCause()}\"\n"
                        + "    echo \"Locked resource reservedBy 1-2a: ${lr.getReservedBy()}\"\n"
                        + "    if (!res) {\n"
                        + "        echo \"LockableResourcesManager did not reserve an already locked resource; hack it!\"\n"
                        + "        lr.setReservedBy('test2b')\n"
                        + "        echo \"Locked resource cause 1-2b: ${lr.getLockCause()}\"\n"
                        + "        echo \"Locked resource reservedBy 1-2b: ${lr.getReservedBy()}\"\n"
                        + "    }\n"
                        + "    echo \"Unlocking parallel closure 1\"\n"
                        + "    semaphore 'p1-inside'\n"
                        + "  }\n"
                        + "  echo \"Locked resource cause 1-3 (after unlock): ${lr.getLockCause()}\"\n"
                        + "  echo \"Locked resource reservedBy 1-3: ${lr.getReservedBy()}\"\n"
                        + "  echo \"Ended locked parallel closure 1 with resource reserved\"\n"
                        + "  echo \"Locked resource cause 1-4: ${lr.getLockCause()}\"\n"
                        + "  echo \"Locked resource reservedBy 1-4: ${lr.getReservedBy()}\"\n"
                        + "  semaphore 'p1-before-reset'\n"
                        + "  echo \"Resetting Locked resource via LRM\"\n"
                        + "  "
                        + lmget
                        + ".reset([lr])\n"
                        + "  echo \"Un-reserving Locked resource via LRM\"\n"
                        + "  "
                        + lmget
                        + ".unreserve([lr])\n"
                        + "  semaphore 'p1-after-reset'\n"
                        + "  echo \"Locked resource cause 1-5: ${lr.getLockCause()}\"\n"
                        + "  echo \"Locked resource reservedBy 1-5: ${lr.getReservedBy()}\"\n"
                        + "  if (lr.getLockCause() == null) {\n"
                        + "    echo \"LRM seems stuck; trying to reserve/unreserve this resource by LRM methods\"\n"
                        + "    if ("
                        + lmget
                        + ".reserve([lr], 'unstucker')) {\n"
                        + "        echo \"Secondary lock trick\"\n"
                        + "        "
                        + lmget
                        + ".unreserve([lr])\n"
                        + "    } else { echo \"Could not reserve by LRM methods as 'unstucker'\" }\n"
                        + "  }\n"
                        + "  echo \"Locked resource cause 1-6: ${lr.getLockCause()}\"\n"
                        + "  echo \"Locked resource reservedBy 1-6: ${lr.getReservedBy()}\"\n"
                        + "},\n"
                        + "p2: {\n"
                        + "  org.jenkins.plugins.lockableresources.LockableResource lr = null\n"
                        + "  echo \"Locked resource cause 2-1: not locked yet\"\n"
                        + "  lock(label: 'label1', variable: 'someVar2') {\n"
                        + "    echo \"VAR2 IS $env.someVar2\"\n"
                        + "    lr = "
                        + lmget
                        + ".fromName(env.someVar2)\n"
                        + "    echo \"Locked resource cause 2-2: ${lr.getLockCause()}\"\n"
                        + "    echo \"Locked resource reservedBy 2-2: ${lr.getReservedBy()}\"\n"
                        + "    echo \"Setting (directly) and dropping (via LRM) a reservation on locked resource\"\n"
                        + "    lr.reserve('test2-1')\n"
                        + "    "
                        + lmget
                        + ".unreserve([lr])\n"
                        + "    semaphore 'p2-holding'\n"
                        + "    echo \"Setting (directly) a reservation on locked resource\"\n"
                        + "    lr.reserve('test2-2')\n"
                        + "    echo \"Unlocking parallel closure 2\"\n"
                        + "  }\n"
                        + "  echo \"Locked resource cause 2-3: ${lr.getLockCause()}\"\n"
                        + "  echo \"Locked resource reservedBy 2-3: ${lr.getReservedBy()}\"\n"
                        + "  echo \"Recycling (via LRM) the reserved not-locked resource\"\n"
                        + "  semaphore 'p2-before-recycle'\n"
                        + "  "
                        + lmget
                        + ".recycle([lr])\n"
                        + "  semaphore 'p2-after-recycle'\n"
                        + "  echo \"Locked resource cause 2-4: ${lr.getLockCause()}\"\n"
                        + "  echo \"Locked resource reservedBy 2-4: ${lr.getReservedBy()}\"\n"
                        + "},\n"
                        // Test that reserve/unreserve in p2 did not "allow" p3 to kidnap the lock:
                        + "p3: {\n"
                        + "  org.jenkins.plugins.lockableresources.LockableResource lr = null\n"
                        + "  echo \"Locked resource cause 3-1: not locked yet\"\n"
                        + "  semaphore 'p3-wait'\n"
                        + "  lock(label: 'label1', variable: 'someVar3') {\n"
                        + "    echo \"VAR3 IS $env.someVar3\"\n"
                        + "    lr = "
                        + lmget
                        + ".fromName(env.someVar3)\n"
                        + "    echo \"Locked resource cause 3-2: ${lr.getLockCause()}\"\n"
                        + "    echo \"Locked resource reservedBy 3-2: ${lr.getReservedBy()}\"\n"
                        + "    echo \"Unlocking parallel closure 3\"\n"
                        + "    semaphore 'p3-in-lock'\n"
                        + "  }\n"
                        + "  echo \"Locked resource cause 3-3: ${lr.getLockCause()}\"\n"
                        + "  echo \"Locked resource reservedBy 3-3: ${lr.getReservedBy()}\"\n"
                        + "}\n"
                        + "\necho \"Survived the test\"\n"
                        + "}", // timeout wrapper
                false));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();

        j.waitForMessage("Locked resource cause 1-1", b1);
        j.assertLogNotContains("Locked resource cause 2-2", b1);

        j.waitForMessage("Locked resource cause 1-2", b1);
        j.assertLogNotContains("Locked resource cause 2-2", b1);

        SemaphoreStep.success("p1-inside/1", null);

        j.waitForMessage("Locked resource cause 1-3", b1);
        j.assertLogNotContains("Locked resource cause 2-2", b1);

        j.waitForMessage("Locked resource cause 1-4", b1);
        j.assertLogNotContains("Locked resource cause 2-2", b1);
        j.assertLogNotContains("Locked resource cause 2-3", b1);
        LOGGER.info("GOOD: Did not encounter Bug #1 " + "(parallel p2 gets the lock on a still-reserved resource)!");

        // Ensure p2 is in the waiting queue before p1 calls reset()
        j.waitForMessage("[Label: label1] is not free, waiting for execution ...", b1);

        SemaphoreStep.success("p1-before-reset/1", null);
        SemaphoreStep.waitForStart("p2-holding/1", b1);
        SemaphoreStep.success("p3-wait/1", null);
        SemaphoreStep.success("p1-after-reset/1", null);

        j.waitForMessage("Locked resource cause 1-5", b1);
        j.assertLogContains("Locked resource cause 2-1", b1);
        j.assertLogContains("Locked resource cause 2-2", b1);

        j.waitForMessage("Locked resource cause 1-6", b1);
        j.assertLogContains("Locked resource cause 2-2", b1);
        j.assertLogContains("Locked resource reservedBy 1-5: null", b1);
        for (String line : new String[] {
            "Locked resource cause 1-5: null", "LRM seems stuck; trying to reserve/unreserve", "Secondary lock trick"
        }) {
            j.assertLogNotContains(line, b1);
        }

        SemaphoreStep.success("p2-holding/1", null);

        SemaphoreStep.waitForStart("p2-before-recycle/1", b1);
        j.assertLogContains("Unlocking parallel closure 2", b1);
        j.assertLogNotContains("Locked resource cause 3-2", b1);
        LOGGER.info("GOOD: lock#3 was NOT taken just after we un-locked closure 2 (keeping lock#2 reserved)");

        SemaphoreStep.success("p2-before-recycle/1", null);
        j.waitForMessage("Locked resource cause 3-2", b1);
        SemaphoreStep.success("p2-after-recycle/1", null);

        j.waitForMessage("Locked resource cause 2-4", b1);
        j.assertLogContains("Locked resource cause 3-2", b1);
        LOGGER.info("GOOD: lock#3 was taken just after we recycled lock#2");

        SemaphoreStep.success("p3-in-lock/1", null);

        j.assertLogContains(", waiting for execution ...", b1);

        j.assertBuildStatusSuccess(j.waitForCompletion(b1));

        j.assertLogContains("Survived the test", b1);
    }

    @Test
    void setReservedByInsideLockHonoured(JenkinsRule j) throws Exception {
        // Use-case is a job keeping the resource reserved so it can use
        // it in other stages and free it later, not all in one closure
        // Variant: directly using the LockableResource object
        LockableResourcesManager lm = LockableResourcesManager.get();
        lm.createResourceWithLabel("resource1", "label1");

        // Can't store in CPS script variable because not serializable:
        String lmget = "org.jenkins.plugins.lockableresources.LockableResourcesManager.get()";
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "setReservedByInsideLockHonoured");
        p.setDefinition(new CpsFlowDefinition(
                "timeout(2) {\n"
                        + "parallel p1: {\n"
                        + "  org.jenkins.plugins.lockableresources.LockableResource lr = null\n"
                        + "  lock(label: 'label1', variable: 'LOCK_NAME') {\n"
                        + "    echo \"VAR IS $env.LOCK_NAME\"\n"
                        + "    lr = "
                        + lmget
                        + ".fromName(env.LOCK_NAME)\n"
                        + "    echo \"Locked resource cause 1-1: ${lr.getLockCause()}\"\n"
                        + "    echo \"Locked resource reservedBy 1-1: ${lr.getReservedBy()}\"\n"
                        + "    lr.setReservedBy('test')\n"
                        + "    echo \"Locked resource cause 1-2: ${lr.getLockCause()}\"\n"
                        + "    echo \"Locked resource reservedBy 1-2: ${lr.getReservedBy()}\"\n"
                        + "    echo \"Unlocking parallel closure 1\"\n"
                        + "    semaphore 'p1-inside'\n"
                        + "  }\n"
                        + "  echo \"Locked resource cause 1-3 (after unlock): ${lr.getLockCause()}\"\n"
                        + "  echo \"Locked resource reservedBy 1-3: ${lr.getReservedBy()}\"\n"
                        + "  echo \"Ended locked parallel closure 1 with resource reserved\"\n"
                        + "  echo \"Locked resource cause 1-4: ${lr.getLockCause()}\"\n"
                        + "  echo \"Locked resource reservedBy 1-4: ${lr.getReservedBy()}\"\n"
                        + "  semaphore 'p1-before-recycle'\n"
                        + "  echo \"Un-reserving Locked resource directly as `lr.recycle()`\"\n"
                        + "  lr.recycle()\n"
                        + "  semaphore 'p1-after-recycle'\n"
                        + "  echo \"Locked resource cause 1-5: ${lr.getLockCause()}\"\n"
                        + "  echo \"Locked resource reservedBy 1-5: ${lr.getReservedBy()}\"\n"
                        + "  if (lr.getLockCause() == null) {\n"
                        + "    echo \"LRM seems stuck; trying to reserve/unreserve this resource by lock step\"\n"
                        + "    lock(label: 'label1', skipIfLocked: true) { echo \"Secondary lock trick\" }\n"
                        + "  }\n"
                        + "  echo \"Locked resource cause 1-6: ${lr.getLockCause()}\"\n"
                        + "  echo \"Locked resource reservedBy 1-6: ${lr.getReservedBy()}\"\n"
                        + "},\n"
                        + "p2: {\n"
                        + "  org.jenkins.plugins.lockableresources.LockableResource lr = null\n"
                        + "  echo \"Locked resource cause 2-1: not locked yet\"\n"
                        + "  lock(label: 'label1', variable: 'someVar2') {\n"
                        + "    echo \"VAR2 IS $env.someVar2\"\n"
                        + "    lr = "
                        + lmget
                        + ".fromName(env.someVar2)\n"
                        + "    echo \"Locked resource cause 2-2: ${lr.getLockCause()}\"\n"
                        + "    echo \"Locked resource reservedBy 2-2: ${lr.getReservedBy()}\"\n"
                        + "    semaphore 'p2-holding'\n"
                        + "    echo \"Unlocking parallel closure 2\"\n"
                        + "  }\n"
                        + "  echo \"Locked resource cause 2-3: ${lr.getLockCause()}\"\n"
                        + "  echo \"Locked resource reservedBy 2-3: ${lr.getReservedBy()}\"\n"
                        + "},\n"
                        // Add some pressure to try for race conditions:
                        + "p3: { semaphore 'p3'; lock(label: 'label1') { semaphore 'p4' } },\n"
                        + "p4: { semaphore 'p5'; lock(label: 'label1') { semaphore 'p6' } },\n"
                        + "p5: { semaphore 'p7'; lock(label: 'label1') { semaphore 'p8' } },\n"
                        + "p6: { semaphore 'p9'; lock(label: 'label1') { semaphore 'p10' } },\n"
                        + "p7: { semaphore 'p11'; lock(label: 'label1') { semaphore 'p12' } },\n"
                        + "p8: { semaphore 'p13'; lock(label: 'label1') { semaphore 'p14' } },\n"
                        + "p9: { semaphore 'p15'; lock(label: 'label1') { semaphore 'p16' } }\n"
                        + "\necho \"Survived the test\"\n"
                        + "}", // timeout wrapper
                false));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();

        j.waitForMessage("Locked resource cause 1-1", b1);
        j.assertLogNotContains("Locked resource cause 2-2", b1);

        j.waitForMessage("Locked resource cause 1-2", b1);
        j.assertLogNotContains("Locked resource cause 2-2", b1);

        SemaphoreStep.success("p1-inside/1", null);

        j.waitForMessage("Locked resource cause 1-3", b1);
        j.assertLogNotContains("Locked resource cause 2-2", b1);

        j.waitForMessage("Locked resource cause 1-4", b1);
        j.assertLogNotContains("Locked resource cause 2-2", b1);
        j.assertLogNotContains("Locked resource cause 2-3", b1);
        LOGGER.info("GOOD: Did not encounter Bug #1 " + "(parallel p2 gets the lock on a still-reserved resource)!");

        // Ensure p2 is in the waiting queue before p1 calls recycle()
        j.waitForMessage("[Label: label1] is not free, waiting for execution ...", b1);

        SemaphoreStep.success("p1-before-recycle/1", null);
        SemaphoreStep.waitForStart("p2-holding/1", b1);
        // Release pressure stages to start competing
        for (int i = 3; i <= 15; i += 2) {
            SemaphoreStep.success("p" + i + "/1", null);
        }
        SemaphoreStep.success("p1-after-recycle/1", null);

        j.waitForMessage("Locked resource cause 1-5", b1);
        j.assertLogContains("Locked resource cause 2-1", b1);
        j.assertLogContains("Locked resource cause 2-2", b1);

        j.waitForMessage("Locked resource cause 1-6", b1);
        j.assertLogContains("Locked resource cause 2-2", b1);
        j.assertLogContains("Locked resource reservedBy 1-5: null", b1);
        for (String line : new String[] {
            "Locked resource cause 1-5: null", "LRM seems stuck; trying to reserve/unreserve", "Secondary lock trick"
        }) {
            j.assertLogNotContains(line, b1);
        }

        SemaphoreStep.success("p2-holding/1", null);

        j.waitForMessage("Locked resource cause 2-2", b1);
        j.assertLogContains("Locked resource cause 1-5", b1);
        j.assertLogContains(", waiting for execution ...", b1);

        // Release remaining pressure-stage locks as they complete
        for (int i = 4; i <= 16; i += 2) {
            SemaphoreStep.success("p" + i + "/1", null);
        }

        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        j.assertLogContains("Survived the test", b1);
    }

    @Test
    void lockWithInvalidLabel(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
            lock(label: 'invalidLabel') {
            }
            """, true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(b1));
        j.assertLogContains("The resource label does not exist: invalidLabel", b1);
        isPaused(b1, 0, 0);
    }

    @Test
    @Issue("613")
    void lockWithQuantityGreaterThanResourcesWithLabel(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().setFailFastOnInsufficientResources(true);
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
            lock(label: 'label1', quantity: 2) {
            }
            """, true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(b1));
        j.assertLogContains("Requested 2 resource(s) with label label1, but only 1 exist.", b1);
        isPaused(b1, 0, 0);
    }

    @Test
    @Issue("613")
    void lockWithQuantityEqualToResourcesWithLabel(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().setFailFastOnInsufficientResources(true);
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        LockableResourcesManager.get().createResourceWithLabel("resource2", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
            lock(label: 'label1', quantity: 2) {
                echo 'Locked both'
            }
            """, true));
        WorkflowRun b1 = j.buildAndAssertSuccess(p);
        j.assertLogContains("Locked both", b1);
    }

    @Test
    @Issue("613")
    void lockWithExtraQuantityGreaterThanResourcesWithLabel(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().setFailFastOnInsufficientResources(true);
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        LockableResourcesManager.get().createResourceWithLabel("resource2", "label2");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
            lock(label: 'label1', extra: [[label: 'label2', quantity: 2]]) {
            }
            """, true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(b1));
        j.assertLogContains("Requested 2 resource(s) with label label2, but only 1 exist.", b1);
        isPaused(b1, 0, 0);
    }

    @Test
    @Issue("613")
    void lockWithQuantityGreaterThanResourcesWithLabelWaitsByDefault(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("resource1", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
            lock(label: 'label1', quantity: 2) {
                semaphore 'wait-inside'
            }
            echo 'Finish'
            """, true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[Label: label1, Quantity: 2] is not free, waiting for execution ...", b1);
        j.waitForMessage("Found 1 possible resource(s) with label [label1]. Waiting for correct amount: 2.", b1);
        isPaused(b1, 1, 1);

        // a new resource appears later, e.g. a cloud node
        lrm.createResourceWithLabel("resource2", "label1");
        SemaphoreStep.waitForStart("wait-inside/1", b1);
        SemaphoreStep.success("wait-inside/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        j.assertLogContains("Finish", b1);
    }

    @Test
    void inversePrecedenceAndPriorityAreSet(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(
                "lock(label: 'label1', inversePrecedence: true, priority: -1000000000) {}", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(b1));
        j.assertLogContains("The \"inverse precedence\" option is not compatible with \"queue priority\" option!", b1);
    }

    @Test
    void skipIfLocked(JenkinsRule j) throws Exception {
        LockableResourcesManager lm = LockableResourcesManager.get();
        lm.createResourceWithLabel("resource1", "label1");
        lm.reserve(Collections.singletonList(lm.fromName("resource1")), "test");

        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', skipIfLocked: true) {
                  echo 'Running body'
                }""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        // check: The resource [resource1] is reserved by test at Sep 1, 2023, 8:29 PM, skipping
        // execution...
        j.assertLogContains("The resource [resource1] is reserved by test", b1);
        j.assertLogContains(", skipping execution ...", b1);
        j.assertLogNotContains("Running body", b1);
    }

    @Test
    void skipIfLockedClosesLockBlock(JenkinsRule j) throws Exception {
        LockableResourcesManager lm = LockableResourcesManager.get();
        lm.createResource("resource1");
        lm.reserve(Collections.singletonList(lm.fromName("resource1")), "test");

        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', skipIfLocked: true) {
                  echo 'Running body'
                }""", true));
        WorkflowRun b1 = j.buildAndAssertSuccess(p);
        j.assertLogNotContains("Running body", b1);

        FlowExecution execution = b1.getExecution();
        assertNotNull(execution);
        BlockStartNode lockStart = null;
        for (FlowNode node : new FlowGraphWalker(execution)) {
            if (node instanceof BlockStartNode start
                    && node instanceof StepNode step
                    && "lock".equals(step.getDescriptor().getFunctionName())) {
                lockStart = start;
            }
        }
        assertNotNull(lockStart, "the flow graph should contain the lock block");
        // Without an end node, the Pipeline Steps page shows the skipped lock as still running.
        assertNotNull(execution.getEndNode(lockStart), "the skipped lock block should be closed");
    }

    @Test
    void multipleLocksFillVariablesWithProperties(JenkinsRule j) throws Exception {
        LockableResourcesManager.get()
                .createResourceWithLabelAndProperties("resource1", "label1", ImmutableMap.of("MYKEY", "MYVAL1"));
        LockableResourcesManager.get()
                .createResourceWithLabelAndProperties("resource2", "label1", ImmutableMap.of("MYKEY", "MYVAL2"));
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1', variable: 'someVar', quantity: 2) {
                  echo "$env.someVar0 HAS MYKEY=$env.someVar0_MYKEY"
                  echo "$env.someVar1 HAS MYKEY=$env.someVar1_MYKEY"
                  echo "$env.someVar2 HAS MYKEY=$env.someVar2_MYKEY"
                }""", true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));

        // Variable should have been filled
        j.assertLogContains("resource1 HAS MYKEY=MYVAL1", b1);
        j.assertLogContains("resource2 HAS MYKEY=MYVAL2", b1);
        j.assertLogContains("null HAS MYKEY=null", b1);
    }

    @Test
    @Issue("154")
    void lockAcquiredMessageShowsResourceNames(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(
                new CpsFlowDefinition("lock(label: 'label1', quantity: 1) {\n" + "  echo 'inside'\n" + "}", true));
        WorkflowRun b1 = j.buildAndAssertSuccess(p);
        j.assertLogContains("Lock acquired on [Label: label1, Quantity: 1] at ", b1);
        j.assertLogContains(", resources: [resource1]", b1);
    }

    @Test
    @Issue("154")
    void lockAcquiredMessageLimitsResourceNames() {
        List<String> names = new ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            names.add("r" + i);
        }
        assertEquals("[r1, r2, r3, r4, r5, +2 more]", LockStepExecution.formatResourceNames(names));
        assertEquals("[r1, r2]", LockStepExecution.formatResourceNames(List.of("r1", "r2")));
    }

    @Test
    void lockNamedResourceAndSameLabelInExtra(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setRequireDistinctResources(true);
        lrm.createResourceWithLabel("resource1", "label1");
        lrm.createResourceWithLabel("resource2", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', variable: 'var', extra: [[label: 'label1', quantity: 1]]) {
                    echo "Locked: ${env.var.tokenize(',').sort().join(',')}"
                }
                """, true));
        WorkflowRun b1 = j.buildAndAssertSuccess(p);
        j.assertLogContains("Locked: resource1,resource2", b1);
        j.assertLogNotContains("Extra filter tries to allocate pre-reserved resources", b1);
    }

    @Test
    void lockOverlappingLabelsInExtra(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.setRequireDistinctResources(true);
        lrm.createResourceWithLabel("resource1", "label1 label2");
        lrm.createResourceWithLabel("resource2", "label1");
        lrm.createResourceWithLabel("resource3", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(label: 'label1 && label2', quantity: 1, variable: 'var',
                     extra: [[label: 'label1', quantity: 1], [label: 'label1', quantity: 1]]) {
                    echo "Locked: ${env.var.tokenize(',').sort().join(',')}"
                }
                """, true));
        WorkflowRun b1 = j.buildAndAssertSuccess(p);
        j.assertLogContains("Locked: resource1,resource2,resource3", b1);
        j.assertLogNotContains("Extra filter tries to allocate pre-reserved resources", b1);
    }

    @Test
    @Issue("154")
    void lockReleasedMessageShowsResourceNames(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResourceWithLabel("resource1", "label1");
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(
                new CpsFlowDefinition("lock(label: 'label1', quantity: 1) {\n" + "  echo 'inside'\n" + "}", true));
        WorkflowRun b1 = j.buildAndAssertSuccess(p);
        j.assertLogContains("Lock released on resource [Label: label1, Quantity: 1] at ", b1);
        j.assertLogContains(", resources: [resource1]", b1);
    }
}
