package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Result;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.structs.describable.DescribableModel;
import org.jenkinsci.plugins.structs.describable.UninstantiatedDescribable;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.Snippetizer;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** The {@code expandVariables} option of the lock step. */
@WithJenkins
@Issue("930")
class LockStepVariableExpansionTest {

    @BeforeEach
    void setUp() {
        System.setProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE, "true");
    }

    static String matrix(String matrixOptions, String stageOptions, String values) {
        return """
                pipeline {
                  agent none
                  stages {
                    stage('matrix') {
                      matrix {
                        axes {
                          axis {
                            name 'PLATFORM'
                            values %s
                          }
                        }
                        %s
                        stages {
                          stage('test') {
                            %s
                            steps {
                              echo "platform=${PLATFORM} locked=${env.LOCKED}"
                            }
                          }
                        }
                      }
                    }
                  }
                }
                """.formatted(values, matrixOptions, stageOptions);
    }

    private static String matrix(String matrixOptions, String stageOptions) {
        return matrix(matrixOptions, stageOptions, "'Windows', 'Linux'");
    }

    private static WorkflowRun run(JenkinsRule j, String script) throws Exception {
        WorkflowJob p = j.createProject(WorkflowJob.class);
        p.setDefinition(new CpsFlowDefinition(script, true));
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        j.waitForCompletion(b);
        return b;
    }

    private static void createPlatformLabels() {
        LockableResourcesManager.get().createResourceWithLabel("res-win", "LOCK_Windows");
        LockableResourcesManager.get().createResourceWithLabel("res-lin", "LOCK_Linux");
    }

    @Test
    void matrixOptionsLockLabelOfTheAxis(JenkinsRule j) throws Exception {
        createPlatformLabels();

        WorkflowRun b = run(
                j,
                matrix(
                        "options { lock(label: 'LOCK_${PLATFORM}', quantity: 1, variable: 'LOCKED',"
                                + " expandVariables: true) }",
                        ""));

        j.assertBuildStatus(Result.SUCCESS, b);
        j.assertLogContains("Expanded [LOCK_${PLATFORM}] to [LOCK_Windows]", b);
        j.assertLogContains("Lock acquired on [Label: LOCK_Windows, Quantity: 1]", b);
        j.assertLogContains("Lock acquired on [Label: LOCK_Linux, Quantity: 1]", b);
        j.assertLogContains("platform=Windows locked=res-win", b);
        j.assertLogContains("platform=Linux locked=res-lin", b);
    }

    @Test
    void matrixOptionsAcceptEnvPrefix(JenkinsRule j) throws Exception {
        createPlatformLabels();

        WorkflowRun b = run(
                j,
                matrix(
                        "options { lock(label: 'LOCK_${env.PLATFORM}', variable: 'LOCKED', expandVariables: true) }",
                        ""));

        j.assertBuildStatus(Result.SUCCESS, b);
        j.assertLogContains("Expanded [LOCK_${env.PLATFORM}] to [LOCK_Linux]", b);
        j.assertLogContains("platform=Windows locked=res-win", b);
        j.assertLogContains("platform=Linux locked=res-lin", b);
    }

    @Test
    void matrixStageOptionsLockResourceOfTheAxis(JenkinsRule j) throws Exception {
        WorkflowRun b = run(j, matrix("", "options { lock(resource: 'printer-${PLATFORM}', expandVariables: true) }"));

        j.assertBuildStatus(Result.SUCCESS, b);
        j.assertLogContains("Resource [printer-Windows] did not exist. Created.", b);
        j.assertLogContains("Resource [printer-Linux] did not exist. Created.", b);
        j.assertLogNotContains("Resource [printer-${PLATFORM}] did not exist.", b);
    }

    @Test
    void scriptedLockExpandsResourceLabelExtraAndCandidates(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("board-1", "BOARD_Linux");
        lrm.createResourceWithLabel("arch-1", "ARCH_linux-x64");
        lrm.createResource("phone-Linux");
        lrm.createResource("cand-Linux");
        lrm.createResource("cand-other");

        WorkflowRun b = run(j, """
                withEnv(['PLATFORM=Linux', 'ARCH=linux-x64']) {
                  lock(label: 'BOARD_${PLATFORM}', quantity: 1, expandVariables: true) {
                    echo 'label locked'
                  }
                  lock(label: 'ARCH_${ARCH}', expandVariables: true) {
                    echo 'hyphen label locked'
                  }
                  lock(resource: 'printer-${PLATFORM}', extra: [[resource: 'phone-${env.PLATFORM}']],
                       expandVariables: true) {
                    echo 'extra locked'
                  }
                  lock(candidates: ['cand-${PLATFORM}', 'cand-other'], quantity: 1, variable: 'PICKED',
                       expandVariables: true) {
                    echo "picked=${env.PICKED}"
                  }
                }
                """);

        j.assertBuildStatus(Result.SUCCESS, b);
        j.assertLogContains("Lock acquired on [Label: BOARD_Linux, Quantity: 1]", b);
        j.assertLogContains("Lock acquired on [Label: ARCH_linux-x64]", b);
        j.assertLogContains("Lock acquired on [{Resource: printer-Linux},{Resource: phone-Linux}]", b);
        j.assertLogContains("picked=cand-Linux", b);
    }

    @Test
    void withoutTheOptionTheTextIsUsedAsWritten(JenkinsRule j) throws Exception {
        createPlatformLabels();

        WorkflowRun matrixRun = run(j, matrix("options { lock(label: 'LOCK_${PLATFORM}', quantity: 1) }", ""));

        j.assertBuildStatus(Result.FAILURE, matrixRun);
        j.assertLogContains("The resource label does not exist: LOCK_${PLATFORM}.", matrixRun);

        WorkflowRun scripted = run(j, """
                withEnv(['PLATFORM=Linux']) {
                  lock('printer-${PLATFORM}') {
                    echo 'literal locked'
                  }
                }
                """);

        j.assertBuildStatus(Result.SUCCESS, scripted);
        j.assertLogContains("Resource [printer-${PLATFORM}] did not exist. Created.", scripted);
        j.assertLogNotContains("Expanded [", scripted);
    }

    @Test
    void unsetVariableStaysAsWritten(JenkinsRule j) throws Exception {
        WorkflowRun b = run(j, """
                withEnv(['PLATFORM=Linux']) {
                  lock(resource: 'printer-${NOT_SET}', expandVariables: true) {
                    echo 'unset locked'
                  }
                }
                """);

        j.assertBuildStatus(Result.SUCCESS, b);
        j.assertLogContains("Resource [printer-${NOT_SET}] did not exist. Created.", b);
        j.assertLogNotContains("Expanded [", b);
    }

    @Test
    void expandedNamesAreTrimmedLikeTheSetters(JenkinsRule j) throws Exception {
        LockableResourcesManager.get().createResource("c-x");

        // without trimming, the candidate "c-x " never exists and the step waits until the timeout
        WorkflowRun b = run(j, """
                withEnv(['V=x ']) {
                  timeout(time: 30, unit: 'SECONDS') {
                    lock(candidates: ['c-${V}'], quantity: 1, variable: 'PICKED', expandVariables: true) {
                      echo "picked=[${env.PICKED}]"
                    }
                    lock(resource: 'printer-${V}', extra: [[resource: 'phone-${V}']], expandVariables: true) {
                      echo 'trimmed locked'
                    }
                  }
                }
                """);

        j.assertBuildStatus(Result.SUCCESS, b);
        j.assertLogContains("picked=[c-x]", b);
        j.assertLogContains("Expanded [printer-${V}] to [printer-x]", b);
        j.assertLogContains("Lock acquired on [{Resource: printer-x},{Resource: phone-x}]", b);
    }

    @Test
    void lineBreakInAnExpandedNameFails(JenkinsRule j) throws Exception {
        WorkflowRun b = run(j, """
                withEnv(["V=a\\nb"]) {
                  lock(resource: 'printer-${V}', expandVariables: true) {
                    echo 'never'
                  }
                }
                """);

        j.assertBuildStatus(Result.FAILURE, b);
        j.assertLogContains("[printer-${V}] expands to a resource name that contains a line break.", b);
        j.assertLogNotContains("never", b);
        assertNull(LockableResourcesManager.get().fromName("printer-a\nb"));
    }

    @Test
    void labelOperatorInTheValueFails(JenkinsRule j) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        lrm.createResourceWithLabel("res-lin", "LOCK_Linux");
        lrm.createResourceWithLabel("res-prod", "prod");
        lrm.createResourceWithLabel("res-gpu", "gpu reserved-Linux");

        for (String value : new String[] {"Linux || prod", "Linux)", "a-", "x y"}) {
            WorkflowRun b = run(j, """
                    withEnv(['PLATFORM=%s']) {
                      lock(label: 'LOCK_${PLATFORM}', expandVariables: true) {
                        echo 'never'
                      }
                    }
                    """.formatted(value));

            j.assertBuildStatus(Result.FAILURE, b);
            j.assertLogContains("The value [" + value + "] of the variable PLATFORM cannot be used in a label", b);
            j.assertLogNotContains("never", b);
        }

        WorkflowRun exclude = run(j, """
                withEnv(['PLATFORM=Linux || !gpu']) {
                  lock(label: 'gpu && !reserved-${PLATFORM}', expandVariables: true) {
                    echo 'never'
                  }
                }
                """);

        j.assertBuildStatus(Result.FAILURE, exclude);
        j.assertLogNotContains("never", exclude);
        assertNull(lrm.fromName("res-gpu").getBuild());
    }

    @Test
    void optionRoundTripsAndIsOffByDefault(JenkinsRule j) throws Exception {
        DescribableModel<LockStep> model = DescribableModel.of(LockStep.class);
        LockStep step = model.instantiate(Map.of("label", "LOCK_${PLATFORM}", "expandVariables", true));
        assertTrue(step.isExpandVariables());

        UninstantiatedDescribable ud = model.uninstantiate2(step);
        assertEquals(Boolean.TRUE, ud.getArguments().get("expandVariables"));
        assertTrue(ud.instantiate(LockStep.class).isExpandVariables());
        String snippet = Snippetizer.object2Groovy(step);
        assertTrue(snippet.contains("expandVariables: true"), snippet);

        // the default is not written, so existing snippets do not change
        LockStep plain = model.instantiate(Map.of("label", "LOCK_${PLATFORM}"));
        assertFalse(plain.isExpandVariables());
        assertFalse(model.uninstantiate2(plain).getArguments().containsKey("expandVariables"));
        assertFalse(Snippetizer.object2Groovy(plain).contains("expandVariables"));

        // the snippet generator form has the checkbox and its help
        assertNotNull(LockStep.class.getResource("LockStep/help-expandVariables.html"));
        try (InputStream config = LockStep.class.getResourceAsStream("LockStep/config.jelly")) {
            assertNotNull(config);
            assertTrue(new String(config.readAllBytes(), StandardCharsets.UTF_8).contains("field=\"expandVariables\""));
        }
    }
}
