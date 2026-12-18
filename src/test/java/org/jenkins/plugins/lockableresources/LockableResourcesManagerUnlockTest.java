package org.jenkins.plugins.lockableresources;

import java.util.Collections;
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
    }
}
