package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class KeepEphemeralResourcesRestartTest {

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @Test
    @Issue("381")
    void keptResourceSurvivesRestart() throws Throwable {
        // other test classes in the same JVM turn saving off
        System.clearProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE);
        sessions.then(j -> {
            LockableResourcesManager.get().setKeepEphemeralResources(true);
            LockableResourcesManager.get().save();
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("lock('kept') { echo 'inside' }", true));
            j.assertBuildStatusSuccess(p.scheduleBuild2(0));
            assertNotNull(LockableResourcesManager.get().fromName("kept"));
        });

        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            assertTrue(lrm.isKeepEphemeralResources());
            LockableResource kept = lrm.fromName("kept");
            assertNotNull(kept);
            assertFalse(kept.isEphemeral());
            assertTrue(kept.isFree());
        });
    }
}
