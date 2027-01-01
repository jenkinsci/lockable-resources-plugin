package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Result;
import java.util.Arrays;
import java.util.Collections;
import org.jenkins.plugins.lockableresources.actions.LockedResourcesBuildAction;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class LockableResourcesManagerUnlockTest {

    @Test
    void unlockResourcesHandlesNullAndEmptyList(JenkinsRule r) {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.unlockResources(null);
        manager.unlockResources(Collections.emptyList());
        manager.unlockResources(null, null);
        manager.unlockResources(Collections.emptyList(), null);
    }

    /** #712: a trusted script frees a resource held by another build, as unlock(resources, null) did before 1309. */
    @Test
    void unlockResourcesWithoutBuildFreesResourceHeldByAnotherBuild(JenkinsRule j) throws Exception {
        j.jenkins.setNumExecutors(4);
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("testSUT-1", "sut");

        WorkflowJob holder = j.jenkins.createProject(WorkflowJob.class, "holder");
        holder.setDefinition(new CpsFlowDefinition("lock('testSUT-1') { semaphore 'holder' }", true));
        WorkflowJob waiter = j.jenkins.createProject(WorkflowJob.class, "waiter");
        waiter.setDefinition(new CpsFlowDefinition("lock('testSUT-1') { semaphore 'waiter' }", true));
        WorkflowJob cleaner = j.jenkins.createProject(WorkflowJob.class, "cleaner");
        cleaner.setDefinition(new CpsFlowDefinition("""
                import org.jenkins.plugins.lockableresources.LockableResourcesManager
                @NonCPS
                def free() {
                    def lrm = LockableResourcesManager.get()
                    def lr = lrm.fromName('testSUT-1')
                    lrm.unlockResources([lr], null)
                }
                free()
                """, false));

        WorkflowRun holderRun = holder.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("holder/1", holderRun);
        WorkflowRun waiterRun = waiter.scheduleBuild2(0).waitForStart();
        j.waitForMessage("[testSUT-1] is locked by build " + holderRun.getFullDisplayName(), waiterRun);

        j.buildAndAssertSuccess(cleaner);

        // the holder no longer lists the resource, and the waiting build gets it
        LockableResource resource = lrm.fromName("testSUT-1");
        assertFalse(
                LockedResourcesBuildAction.findAndInitAction(holderRun)
                        .getCurrentUsedResourceNames()
                        .contains("testSUT-1"),
                "holder #1 still lists testSUT-1");
        SemaphoreStep.waitForStart("waiter/1", waiterRun);
        assertEquals(waiterRun, resource.getBuild(), "testSUT-1 is locked by " + resource.getBuildName());

        // the end of the holder's lock block leaves the resource of the waiter alone
        SemaphoreStep.success("holder/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(holderRun));
        assertEquals(waiterRun, resource.getBuild(), "testSUT-1 is locked by " + resource.getBuildName());
        SemaphoreStep.success("waiter/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(waiterRun));
        assertFalse(resource.isLocked());
    }

    /** #712: without a build, each listed resource is freed from the build that holds it. */
    @Test
    void unlockNamesWithoutBuildFreesResourcesOfSeveralBuilds(JenkinsRule j) throws Exception {
        j.jenkins.setNumExecutors(4);
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("free", null);
        lrm.createResourceWithLabel("r1", null);
        lrm.createResourceWithLabel("r2", null);

        WorkflowJob p1 = j.jenkins.createProject(WorkflowJob.class, "p1");
        p1.setDefinition(new CpsFlowDefinition("lock('r1') { semaphore 'p1' }", true));
        WorkflowJob p2 = j.jenkins.createProject(WorkflowJob.class, "p2");
        p2.setDefinition(new CpsFlowDefinition("lock('r2') { semaphore 'p2' }", true));
        WorkflowRun b1 = p1.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("p1/1", b1);
        WorkflowRun b2 = p2.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("p2/1", b2);

        // the first listed resource is free, the others are held by two different builds
        lrm.unlockNames(Arrays.asList("free", "r1", "r2"), null);

        assertNull(
                lrm.fromName("r1").getBuild(),
                "r1 is locked by " + lrm.fromName("r1").getBuildName());
        assertNull(
                lrm.fromName("r2").getBuild(),
                "r2 is locked by " + lrm.fromName("r2").getBuildName());
        assertFalse(LockedResourcesBuildAction.findAndInitAction(b1)
                .getCurrentUsedResourceNames()
                .contains("r1"));
        assertFalse(LockedResourcesBuildAction.findAndInitAction(b2)
                .getCurrentUsedResourceNames()
                .contains("r2"));

        SemaphoreStep.success("p1/1", null);
        SemaphoreStep.success("p2/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
    }

    /** #712: the one-argument form frees every listed resource, whatever build holds the first one. */
    @Test
    void unlockResourcesFreesResourcesOfSeveralBuilds(JenkinsRule j) throws Exception {
        j.jenkins.setNumExecutors(4);
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("r1", null);
        lrm.createResourceWithLabel("r2", null);

        WorkflowJob p1 = j.jenkins.createProject(WorkflowJob.class, "p1");
        p1.setDefinition(new CpsFlowDefinition("lock('r1') { semaphore 'p1' }", true));
        WorkflowJob p2 = j.jenkins.createProject(WorkflowJob.class, "p2");
        p2.setDefinition(new CpsFlowDefinition("lock('r2') { semaphore 'p2' }", true));
        WorkflowRun b1 = p1.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("p1/1", b1);
        WorkflowRun b2 = p2.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("p2/1", b2);

        lrm.unlockResources(Arrays.asList(lrm.fromName("r1"), lrm.fromName("r2")));

        assertNull(
                lrm.fromName("r1").getBuild(),
                "r1 is locked by " + lrm.fromName("r1").getBuildName());
        assertNull(
                lrm.fromName("r2").getBuild(),
                "r2 is locked by " + lrm.fromName("r2").getBuildName());
        assertFalse(LockedResourcesBuildAction.findAndInitAction(b1)
                .getCurrentUsedResourceNames()
                .contains("r1"));
        assertFalse(LockedResourcesBuildAction.findAndInitAction(b2)
                .getCurrentUsedResourceNames()
                .contains("r2"));

        SemaphoreStep.success("p1/1", null);
        SemaphoreStep.success("p2/1", null);
        j.assertBuildStatusSuccess(j.waitForCompletion(b1));
        j.assertBuildStatusSuccess(j.waitForCompletion(b2));
    }

    /** #712: an unlock without a build is explicit, so it also ends a pending release delay. */
    @Test
    void unlockResourcesWithoutBuildEndsReleaseDelay(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("resource1", null);
        WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                lock(resource: 'resource1', onReleaseDelay: 300, onCancelDelay: 300) {
                  error 'boom'
                }
                """, true));
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(b1));

        LockableResource resource = lrm.fromName("resource1");
        assertTrue(resource.isReleaseDelayed());

        lrm.unlockResources(Collections.singletonList(resource), null);

        assertFalse(resource.isReleaseDelayed());
        assertFalse(resource.isLocked());
    }
}
