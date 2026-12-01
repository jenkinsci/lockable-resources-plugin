/* SPDX-License-Identifier: MIT */
package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.jenkins.plugins.lockableresources.util.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class ResourceOrderRestartTest {
    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    private static List<String> names(LockableResourcesManager lrm) {
        return LockableResourcesManager.getResourcesNames(lrm.getReadOnlyResources());
    }

    @Test
    void movedOrderSurvivesSaveAndRestart() throws Throwable {
        System.clearProperty(Constants.SYSTEM_PROPERTY_DISABLE_SAVE);
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            lrm.setDeclaredResources(
                    List.of(new LockableResource("r1"), new LockableResource("r2"), new LockableResource("r3")));
            assertTrue(lrm.moveResource(lrm.fromName("r3"), true));
            assertTrue(lrm.moveResource(lrm.fromName("r1"), false));
            assertFalse(lrm.moveResource(lrm.fromName("r3"), true), "r3 is already the first one");
            assertEquals(List.of("r3", "r1", "r2"), names(lrm));
        });
        sessions.then(j -> {
            LockableResourcesManager lrm = LockableResourcesManager.get();
            assertEquals(List.of("r3", "r1", "r2"), names(lrm));
            assertEquals(
                    List.of("r3", "r1", "r2"), LockableResourcesManager.getResourcesNames(lrm.getDeclaredResources()));
        });
    }
}
