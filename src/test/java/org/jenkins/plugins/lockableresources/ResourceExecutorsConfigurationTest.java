package org.jenkins.plugins.lockableresources;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.jenkins.plugins.casc.ConfigurationContext;
import io.jenkins.plugins.casc.ConfiguratorRegistry;
import io.jenkins.plugins.casc.misc.ConfiguredWithCode;
import io.jenkins.plugins.casc.misc.JenkinsConfiguredWithCodeRule;
import io.jenkins.plugins.casc.misc.Util;
import io.jenkins.plugins.casc.misc.junit.jupiter.WithJenkinsConfiguredWithCode;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The executor count of a resource in Configuration as Code. */
@WithJenkinsConfiguredWithCode
class ResourceExecutorsConfigurationTest {

    @BeforeEach
    void setUp() {
        System.setProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE, "true");
    }

    @Test
    @ConfiguredWithCode("configuration-as-code-executors.yml")
    void executorsAreReadAndExportedOnlyWhenNotTheDefault(JenkinsConfiguredWithCodeRule r) throws Exception {
        LockableResourcesManager lrm = LockableResourcesManager.get();
        assertEquals(8, lrm.fromName("server").getExecutors());
        assertEquals(1, lrm.fromName("device").getExecutors());

        ConfigurationContext context = new ConfigurationContext(ConfiguratorRegistry.get());
        String exported = Util.toYamlString(Util.getUnclassifiedRoot(context).get("lockableResourcesManager"));
        assertThat(exported, containsString("executors: 8"));
        // the default stays out of the export, so existing exports do not change
        assertThat(exported, not(containsString("executors: 1")));
    }

    @Test
    @ConfiguredWithCode("configuration-as-code-executors.yml")
    void lessThanOneExecutorIsRejected(JenkinsConfiguredWithCodeRule r) {
        LockableResource resource = LockableResourcesManager.get().fromName("server");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> resource.setExecutors(0));
        assertThat(e.getMessage(), containsString("server"));
        assertThat(resource.getExecutors(), is(8));
    }
}
