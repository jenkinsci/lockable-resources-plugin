package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/**
 * Configuration as Code applies at startup before jobs are loaded, and declaring the resources
 * processes the lock queue. A queued request whose build can't be resolved yet must stay queued.
 */
class LockQueueAcrossCascRestartTest {

    private static final String CASC_PROPERTY = "casc.jenkins.config";

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @TempDir
    private Path tmp;

    @Test
    void queuedRequestSurvivesCascBeforeJobsLoad() throws Throwable {
        Path casc = tmp.resolve("jenkins.yaml");
        Files.writeString(casc, """
                unclassified:
                  lockableResourcesManager:
                    declaredResources:
                      - name: "resource1"
                """);

        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            lrm.createResource("resource1");
            // A user reservation keeps the resource taken across the restart.
            lrm.reserve(List.of(lrm.fromName("resource1")), "admin");
            WorkflowJob p = j.jenkins.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("""
                    lock('resource1') {
                      echo 'Lock acquired'
                    }""", true));
            WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
            j.waitForMessage("is not free, waiting for execution", b1);
            assertEquals(1, lrm.getCurrentQueuedContext().size());
        });

        System.setProperty(CASC_PROPERTY, casc.toString());
        try {
            sessions.then(j -> {
                LockableResourcesManager lrm = LockableResourcesManager.get();
                WorkflowRun b1 =
                        j.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
                assertEquals(
                        1,
                        lrm.getCurrentQueuedContext().size(),
                        "the queued request must survive Configuration as Code at startup");

                lrm.unreserve(List.of(lrm.fromName("resource1")));
                j.assertBuildStatusSuccess(j.waitForCompletion(b1));
                j.assertLogContains("Lock acquired", b1);
            });
        } finally {
            System.clearProperty(CASC_PROPERTY);
        }
    }
}
