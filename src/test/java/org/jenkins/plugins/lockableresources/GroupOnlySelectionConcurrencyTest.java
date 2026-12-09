package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.jenkins.plugins.lockableresources.queue.LockableResourcesStruct;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class GroupOnlySelectionConcurrencyTest {

    @Test
    @Timeout(90)
    void groupOnlySelectionCanReadWhileResourcesChange(JenkinsRule j) throws Exception {
        LockableResourcesManager manager = LockableResourcesManager.get();
        manager.setRequireDistinctResources(false);
        List<LockableResource> initial = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            initial.add(new LockableResource("stable-" + i));
        }
        for (LockableResource resource : initial) {
            manager.addResource(resource, false);
        }

        LockableResourcesStruct requirement = new LockableResourcesStruct(List.of(), null, 1);
        requirement.setGroupOnly(true);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            try {
                for (int i = 0; i < 5_000 && failure.get() == null; i++) {
                    LockableResource changing = new LockableResource("changing-" + i);
                    manager.addResource(changing, false);
                    manager.removeResources(List.of(changing));
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        });
        writer.start();
        try {
            for (int i = 0; i < 2_000 && failure.get() == null; i++) {
                try {
                    List<LockableResource> selected = manager.getAvailableResources(List.of(requirement));
                    assertNotNull(selected, "the stable resources should satisfy the group-only request");
                    assertFalse(selected.isEmpty(), "the stable resources should produce a selection");
                    assertNotNull(selected.get(0), "the selection must not include a null list entry");
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                    break;
                }
            }
        } finally {
            writer.join();
        }
        if (failure.get() != null) {
            throw new AssertionError("Concurrent group-only selection failed", failure.get());
        }
    }
}
