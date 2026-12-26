package org.jenkins.plugins.lockableresources;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.casc.ConfigurationAsCode;
import io.jenkins.plugins.casc.ConfigurationContext;
import io.jenkins.plugins.casc.ConfiguratorRegistry;
import io.jenkins.plugins.casc.misc.ConfiguredWithCode;
import io.jenkins.plugins.casc.misc.JenkinsConfiguredWithCodeRule;
import io.jenkins.plugins.casc.misc.Util;
import io.jenkins.plugins.casc.misc.junit.jupiter.WithJenkinsConfiguredWithCode;
import io.jenkins.plugins.casc.model.CNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;

@WithJenkinsConfiguredWithCode
class ConfigurationAsCodeTest {

    @Test
    @ConfiguredWithCode("configuration-as-code-groups.yml")
    void resourceGroupsSurviveCascReloadAndExport(JenkinsConfiguredWithCodeRule r) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        assertEquals("common", manager.fromName("legacy-device").getGroup());
        assertEquals("production", manager.fromName("protected-device").getGroup());
        assertTrue(manager.getResourceGroups().stream()
                .anyMatch(group -> "production".equals(group.getName())
                        && "Devices dedicated to production validation".equals(group.getDescription())));
        assertTrue(manager.getResourceGroups().stream()
                .anyMatch(group -> "empty".equals(group.getName())
                        && "Devices planned for future validation".equals(group.getDescription())));
        assertTrue(manager.getResources().stream().noneMatch(resource -> "empty".equals(resource.getGroup())));
        ConfigurationContext context = new ConfigurationContext(ConfiguratorRegistry.get());
        String exported = Util.toYamlString(Util.getUnclassifiedRoot(context).get("lockableResourcesManager"));
        assertTrue(exported.contains("production"));
        assertTrue(exported.contains("Devices dedicated to production validation"));
        assertTrue(exported.contains("empty"));
        assertTrue(exported.contains("Devices planned for future validation"));
        ConfigurationAsCode.get().configure(ConfigurationAsCode.get().getSources());
        assertEquals("production", manager.fromName("protected-device").getGroup());
        assertTrue(manager.getResourceGroups().stream()
                .anyMatch(group -> "production".equals(group.getName())
                        && "Devices dedicated to production validation".equals(group.getDescription())));
        assertTrue(manager.getResourceGroups().stream()
                .anyMatch(group -> "empty".equals(group.getName())
                        && "Devices planned for future validation".equals(group.getDescription())));
        assertTrue(manager.getResources().stream().noneMatch(resource -> "empty".equals(resource.getGroup())));
    }

    // ---------------------------------------------------------------------------
    @BeforeEach
    void setUp() {
        // to speed up the test
        System.setProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE, "true");
    }

    @Test
    @ConfiguredWithCode("configuration-as-code.yml")
    void should_support_configuration_as_code(JenkinsConfiguredWithCodeRule r) {
        LockableResourcesManager LRM = LockableResourcesManager.get();
        assertTrue(LRM.isAllowEmptyOrNullValues());
        assertTrue(LRM.isAllowEphemeralResources());
        assertFalse(LRM.isKeepEphemeralResources());
        assertFalse(LRM.isRequireDistinctResources());
        assertFalse(LRM.isFailFastOnInsufficientResources());

        List<LockableResource> declaredResources = LRM.getDeclaredResources();
        assertEquals(
                3,
                declaredResources.size(),
                "The number of declared resources is wrong. Check your configuration-as-code.yml");

        LockableResource declaredResource = declaredResources.get(0);
        assertEquals("Resource_A", declaredResource.getName());
        assertEquals("Description_A", declaredResource.getDescription());
        assertEquals("Label_A", declaredResource.getLabelsAsString());
        // not supported in JCaC
        assertNull(declaredResource.getReservedBy());
        assertEquals("", declaredResource.getNote());

        assertEquals(
                3, LRM.getResources().size(), "The number of resources is wrong. Check your configuration-as-code.yml");

        LockableResource resource = LRM.getFirst();
        assertEquals("Resource_A", resource.getName());
        assertEquals("Description_A", resource.getDescription());
        assertEquals("Label_A", resource.getLabelsAsString());
        // not supported in JCaC
        assertNull(declaredResource.getReservedBy());
        assertEquals("", declaredResource.getNote());
    }

    @Test
    @ConfiguredWithCode("configuration-as-code.yml")
    void should_support_configuration_export(JenkinsConfiguredWithCodeRule r) throws Exception {
        ConfiguratorRegistry registry = ConfiguratorRegistry.get();
        ConfigurationContext context = new ConfigurationContext(registry);
        CNode yourAttribute = Util.getUnclassifiedRoot(context).get("lockableResourcesManager");
        String exported = Util.toYamlString(yourAttribute);
        String expected = Util.toStringFromYamlFile(this, "casc_expected_output.yml");

        assertThat(exported, is(expected));
    }

    @Test
    @ConfiguredWithCode("configuration-as-code.yml")
    void should_keep_reservations_after_reload(JenkinsConfiguredWithCodeRule r) {
        LockableResourcesManager LRM = LockableResourcesManager.get();

        LRM.reserve(Collections.singletonList(LRM.fromName("Resource_B")), "testUser");
        assertEquals("testUser", LRM.fromName("Resource_B").getReservedBy());
        Date timestampBeforeReload = LRM.fromName("Resource_B").getReservedTimestamp();
        String noteBeforeReload = LRM.fromName("Resource_B").getNote();

        // Get current sources and reconfigure with those sources
        List<String> srcs = ConfigurationAsCode.get().getSources();
        ConfigurationAsCode.get().configure(srcs);

        assertEquals("testUser", LRM.fromName("Resource_B").getReservedBy());
        assertEquals(timestampBeforeReload, LRM.fromName("Resource_B").getReservedTimestamp());
        assertEquals(noteBeforeReload, LRM.fromName("Resource_B").getNote());
    }

    @Test
    @ConfiguredWithCode("configuration-as-code-ephemeral-disabled.yml")
    void should_support_ephemeral_resources_disabled_via_casc(JenkinsConfiguredWithCodeRule r) {
        LockableResourcesManager LRM = LockableResourcesManager.get();
        assertTrue(LRM.isAllowEmptyOrNullValues());
        assertThat(LRM.isAllowEphemeralResources(), is(false));

        List<LockableResource> declaredResources = LRM.getDeclaredResources();
        assertEquals(1, declaredResources.size());
    }

    @Test
    @Issue("381")
    @ConfiguredWithCode("configuration-as-code-keep-ephemeral.yml")
    void should_support_keep_ephemeral_resources_via_casc(JenkinsConfiguredWithCodeRule r) {
        LockableResourcesManager LRM = LockableResourcesManager.get();
        assertTrue(LRM.isAllowEphemeralResources());
        assertTrue(LRM.isKeepEphemeralResources());
    }

    @Test
    @ConfiguredWithCode("configuration-as-code-distinct.yml")
    void should_support_distinct_matching_via_casc(JenkinsConfiguredWithCodeRule r) {
        assertTrue(LockableResourcesManager.get().isRequireDistinctResources());
    }

    @Test
    @ConfiguredWithCode("configuration-as-code-fail-fast.yml")
    void should_support_fail_fast_on_insufficient_resources_via_casc(JenkinsConfiguredWithCodeRule r) {
        assertTrue(LockableResourcesManager.get().isFailFastOnInsufficientResources());
    }

    @Test
    @ConfiguredWithCode("configuration-as-code-wait-for-missing-labels.yml")
    void should_support_wait_for_missing_labels_via_casc(JenkinsConfiguredWithCodeRule r) {
        assertTrue(LockableResourcesManager.get().isWaitForMissingLabels());
    }

    @Test
    @ConfiguredWithCode("configuration-as-code-remote.yml")
    void should_support_remote_server_side_config_via_casc(JenkinsConfiguredWithCodeRule r) {
        LockableResourcesManager LRM = LockableResourcesManager.get();
        assertTrue(LRM.isRemoteApiEnabled());
        assertEquals("remote-enabled", LRM.getExposeLabel());
        assertFalse(LRM.isAcceptNewAcquires());
    }

    @Test
    @ConfiguredWithCode("configuration-as-code-remote.yml")
    void should_support_remote_client_side_config_via_casc(JenkinsConfiguredWithCodeRule r) {
        LockableResourcesManager LRM = LockableResourcesManager.get();
        assertEquals("jenkins-client-1", LRM.getClientId());
        assertEquals("", LRM.getForcedServerId());
        List<RemoteConnection> remotes = LRM.getRemotes();
        assertEquals(2, remotes.size());
        assertEquals("server-a", remotes.get(0).getServerId());
        assertTrue(remotes.get(0).isEnabled(), "omitting enabled keeps the connection usable");
        assertFalse(remotes.get(1).isEnabled(), "enabled: false round-trips");
        assertEquals("http://jenkins-server-a:8080/jenkins", remotes.get(0).getUrl());
        assertEquals("server-a-token", remotes.get(0).getCredentialsId());
        assertEquals("server-b", remotes.get(1).getServerId());
        assertEquals("https://jenkins-server-b.example.com/", remotes.get(1).getUrl());
        assertEquals("server-b-token", remotes.get(1).getCredentialsId());
    }

    @Test
    @ConfiguredWithCode("configuration-as-code-remote.yml")
    void should_support_remote_resources_via_casc(JenkinsConfiguredWithCodeRule r) {
        LockableResourcesManager LRM = LockableResourcesManager.get();
        List<LockableResource> declared = LRM.getDeclaredResources();
        assertEquals(2, declared.size());
        assertEquals("plc-01", declared.get(0).getName());
        assertEquals("plc remote-enabled", declared.get(0).getLabelsAsString());
        assertEquals("plc-02", declared.get(1).getName());
    }

    @Test
    @ConfiguredWithCode("configuration-as-code-disabled.yml")
    void should_support_disabled_cause_via_casc(JenkinsConfiguredWithCodeRule r) throws Exception {
        LockableResourcesManager LRM = LockableResourcesManager.get();
        assertEquals("Broken power supply", LRM.fromName("Resource_A").getDisabledCause());
        assertTrue(LRM.fromName("Resource_A").isDisabled());
        assertNull(LRM.fromName("Resource_B").getDisabledCause());
        assertFalse(LRM.fromName("Resource_B").isDisabled());

        // export
        ConfigurationContext context = new ConfigurationContext(ConfiguratorRegistry.get());
        String exported = Util.toYamlString(Util.getUnclassifiedRoot(context).get("lockableResourcesManager"));
        assertThat(exported.contains("disabledCause: \"Broken power supply\""), is(true));

        // import the exported configuration again
        LRM.fromName("Resource_A").setDisabledCause(null);
        Path yaml = Files.createTempFile("casc-disabled", ".yml");
        Files.writeString(yaml, "unclassified:\n  lockableResourcesManager:\n" + exported.replaceAll("(?m)^", "    "));
        ConfigurationAsCode.get().configure(yaml.toString());
        Files.delete(yaml);
        assertEquals("Broken power supply", LRM.fromName("Resource_A").getDisabledCause());
        assertNull(LRM.fromName("Resource_B").getDisabledCause());
    }

    private static void configure(String declaredResources) throws Exception {
        Path yaml = Files.createTempFile("casc-disabled", ".yml");
        try {
            Files.writeString(
                    yaml, "unclassified:\n  lockableResourcesManager:\n    declaredResources:\n" + declaredResources);
            ConfigurationAsCode.get().configure(yaml.toString());
        } finally {
            Files.delete(yaml);
        }
    }

    @Test
    @ConfiguredWithCode("configuration-as-code-disabled.yml")
    void reload_keeps_runtime_disabled_cause_when_yaml_omits_it(JenkinsConfiguredWithCodeRule r) throws Exception {
        LockableResourcesManager LRM = LockableResourcesManager.get();
        assertFalse(LRM.fromName("Resource_B").isDisabled());

        // disable at runtime by a pipeline
        WorkflowJob p = r.createProject(WorkflowJob.class, "p");
        p.setDefinition(
                new CpsFlowDefinition("updateLock(resource: 'Resource_B', disabledCause: 'Broken cable')", true));
        r.buildAndAssertSuccess(p);
        assertEquals("Broken cable", LRM.fromName("Resource_B").getDisabledCause());

        // reload a YAML that does not mention disabledCause for Resource_B: it stays disabled
        configure("      - name: \"Resource_A\"\n"
                + "        disabledCause: \"Broken power supply\"\n"
                + "      - name: \"Resource_B\"\n"
                + "        description: \"reloaded\"\n");
        assertEquals("reloaded", LRM.fromName("Resource_B").getDescription());
        assertEquals("Broken cable", LRM.fromName("Resource_B").getDisabledCause());
        assertEquals("Broken power supply", LRM.fromName("Resource_A").getDisabledCause());

        // an explicit empty disabledCause enables it
        configure(
                "      - name: \"Resource_A\"\n" + "      - name: \"Resource_B\"\n" + "        disabledCause: \"\"\n");
        assertNull(LRM.fromName("Resource_B").getDisabledCause());
        assertFalse(LRM.fromName("Resource_B").isDisabled());
        // Resource_A was omitted this time, so it keeps its cause
        assertEquals("Broken power supply", LRM.fromName("Resource_A").getDisabledCause());
    }

    @Test
    @ConfiguredWithCode("configuration-as-code-disabled.yml")
    void reload_keeps_runtime_disabled_cause_of_locked_resource(JenkinsConfiguredWithCodeRule r) throws Exception {
        LockableResourcesManager LRM = LockableResourcesManager.get();

        WorkflowJob p = r.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("lock('Resource_B') { semaphore 'wait-inside' }", true));
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("wait-inside/1", b);
        LRM.setDisabledCause(LRM.fromName("Resource_B"), "Broken cable");

        // locked resources are merged instead of replaced, the cause must survive that path too
        configure("      - name: \"Resource_B\"\n");
        assertTrue(LRM.fromName("Resource_B").isLocked());
        assertEquals("Broken cable", LRM.fromName("Resource_B").getDisabledCause());

        configure("      - name: \"Resource_B\"\n        disabledCause: \"\"\n");
        assertFalse(LRM.fromName("Resource_B").isDisabled());

        SemaphoreStep.success("wait-inside/1", null);
        r.assertBuildStatusSuccess(r.waitForCompletion(b));
    }
}
