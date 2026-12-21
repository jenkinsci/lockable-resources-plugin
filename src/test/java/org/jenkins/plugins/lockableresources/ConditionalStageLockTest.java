/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;

import hudson.EnvVars;
import hudson.model.Result;
import hudson.slaves.EnvironmentVariablesNodeProperty;
import java.util.List;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Runs the Pipelines of {@code src/doc/examples/lock-a-stage-only-when-a-condition-is-true.md} exactly as written,
 * on the main branch and on another branch. On the other branch {@code staging-server} is reserved, so a build that
 * asked for it would wait; the {@link Timeout} turns such a wait into a failure.
 */
@WithJenkins
@Issue("134")
@Timeout(120)
class ConditionalStageLockTest {

    private static final String LOCK_IN_SCRIPT = """
            pipeline {
              agent any
              stages {
                stage('Deploy') {
                  steps {
                    script {
                      def deploy = {
                        echo 'Deploying'
                      }
                      if (env.BRANCH_NAME == 'main') {
                        lock('staging-server') {
                          deploy()
                        }
                      } else {
                        deploy()
                      }
                    }
                  }
                }
              }
            }
            """;

    private static final String TWO_STAGES_WITH_WHEN = """
            pipeline {
              agent any
              stages {
                stage('Deploy on main') {
                  when {
                    beforeOptions true
                    expression { env.BRANCH_NAME == 'main' }
                  }
                  options {
                    lock('staging-server')
                  }
                  steps {
                    echo 'Deploying'
                  }
                }
                stage('Deploy on other branches') {
                  when {
                    not {
                      expression { env.BRANCH_NAME == 'main' }
                    }
                  }
                  steps {
                    echo 'Deploying'
                  }
                }
              }
            }
            """;

    private static final String LOCK_OR_NULL = """
            pipeline {
              agent any
              stages {
                stage('Deploy') {
                  options {
                    lock(resource: env.BRANCH_NAME == 'main' ? 'staging-server' : null)
                  }
                  steps {
                    echo 'Deploying'
                  }
                }
              }
            }
            """;

    private static final String LOCKED_STAGING_SERVER = "Lock acquired on [Resource: staging-server]";

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule j) {
        this.j = j;
        // to speed up the test
        System.setProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE, "true");
        LockableResourcesManager.get().createResourceWithLabel("staging-server", null);
    }

    private void setBranch(String branch) throws Exception {
        EnvironmentVariablesNodeProperty property = new EnvironmentVariablesNodeProperty();
        EnvVars env = property.getEnvVars();
        env.put("BRANCH_NAME", branch);
        j.jenkins.getGlobalNodeProperties().replaceBy(List.of(property));
    }

    /** On another branch the resource is busy, so asking for it would make the build wait. */
    private void onAnotherBranchWithTheResourceInUse() throws Exception {
        setBranch("feature");
        LockableResourcesManager.get().fromName("staging-server").setReservedBy("someone else");
    }

    private WorkflowRun run(String pipeline) throws Exception {
        WorkflowJob p = j.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(pipeline, true));
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        j.waitForCompletion(b);
        return b;
    }

    private void assertDeployedOnce(WorkflowRun b) throws Exception {
        j.assertBuildStatus(Result.SUCCESS, b);
        assertEquals(1, b.getLog(1000).stream().filter("Deploying"::equals).count(), "the work runs once");
    }

    @Test
    void scriptBlockLocksOnMain() throws Exception {
        setBranch("main");

        WorkflowRun b = run(LOCK_IN_SCRIPT);

        assertDeployedOnce(b);
        j.assertLogContains(LOCKED_STAGING_SERVER, b);
    }

    @Test
    void scriptBlockDoesNotLockOnAnotherBranch() throws Exception {
        onAnotherBranchWithTheResourceInUse();

        WorkflowRun b = run(LOCK_IN_SCRIPT);

        assertDeployedOnce(b);
        j.assertLogNotContains("Lock acquired", b);
        j.assertLogNotContains("is not free", b);
    }

    @Test
    void twoStagesLockOnMain() throws Exception {
        setBranch("main");

        WorkflowRun b = run(TWO_STAGES_WITH_WHEN);

        assertDeployedOnce(b);
        j.assertLogContains(LOCKED_STAGING_SERVER, b);
        j.assertLogContains("Stage \"Deploy on other branches\" skipped due to when conditional", b);
    }

    @Test
    void twoStagesDoNotLockOnAnotherBranch() throws Exception {
        onAnotherBranchWithTheResourceInUse();

        WorkflowRun b = run(TWO_STAGES_WITH_WHEN);

        assertDeployedOnce(b);
        j.assertLogNotContains("Lock acquired", b);
        j.assertLogNotContains("is not free", b);
        j.assertLogContains("Stage \"Deploy on main\" skipped due to when conditional", b);
    }

    @Test
    void nullResourceLocksOnMain() throws Exception {
        LockableResourcesManager.get().setAllowEmptyOrNullValues(true);
        setBranch("main");

        WorkflowRun b = run(LOCK_OR_NULL);

        assertDeployedOnce(b);
        j.assertLogContains(LOCKED_STAGING_SERVER, b);
    }

    @Test
    void nullResourceLocksNothingOnAnotherBranch() throws Exception {
        LockableResourcesManager.get().setAllowEmptyOrNullValues(true);
        onAnotherBranchWithTheResourceInUse();

        WorkflowRun b = run(LOCK_OR_NULL);

        assertDeployedOnce(b);
        j.assertLogContains("Lock acquired on [nothing]", b);
        j.assertLogNotContains(LOCKED_STAGING_SERVER, b);
        j.assertLogNotContains("is not free", b);
    }

    @Test
    void nullResourceFailsWithoutTheGlobalOption() throws Exception {
        LockableResourcesManager.get().setAllowEmptyOrNullValues(false);
        setBranch("feature");

        WorkflowRun b = run(LOCK_OR_NULL);

        j.assertBuildStatus(Result.FAILURE, b);
        j.assertLogContains("Either resource label or resource name must be specified.", b);
        j.assertLogNotContains("Deploying", b);
    }

    @Test
    void emptyExtraFailsWithoutTheGlobalOption() throws Exception {
        LockableResourcesManager.get().setAllowEmptyOrNullValues(false);

        WorkflowRun b = run("""
                lock(extra: false ? [[resource: 'staging-server']] : []) {
                  echo 'Deploying'
                }
                """);

        j.assertBuildStatus(Result.FAILURE, b);
        j.assertLogContains("Either resource label or resource name must be specified.", b);
    }
}
