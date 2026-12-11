package org.jenkins.plugins.lockableresources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jenkinsci.plugins.scriptsecurity.sandbox.groovy.SecureGroovyScript;
import org.jenkinsci.plugins.scriptsecurity.scripts.ApprovalContext;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class LockableResourceScriptCacheTest {

    @Test
    void distinctBindingsDoNotShareCachedResult(JenkinsRule j) throws Exception {
        LockableResource resource = new LockableResource("cache-key-collision");
        SecureGroovyScript script =
                new SecureGroovyScript("return a == 'b'", true, null).configuring(ApprovalContext.create());

        assertFalse(resource.scriptMatches(script, new HashMap<>(Map.of("a", "b c=d"))));
        assertTrue(resource.scriptMatches(script, new HashMap<>(Map.of("a", "b", "c", "d"))));
    }

    @Test
    void cacheKeyKeepsDistinctInputsApart() {
        assertNotEquals(
                LockableResource.buildScriptCacheKey("s", Map.of("a", "b c=d")),
                LockableResource.buildScriptCacheKey("s", Map.of("a", "b", "c", "d")));
        assertNotEquals(
                LockableResource.buildScriptCacheKey("s a=b", null),
                LockableResource.buildScriptCacheKey("s", Map.of("a", "b")));
        Map<String, Object> nullValue = new HashMap<>();
        nullValue.put("a", null);
        assertNotEquals(
                LockableResource.buildScriptCacheKey("s", nullValue),
                LockableResource.buildScriptCacheKey("s", Map.of("a", "null")));
    }

    @Test
    void cacheKeyDoesNotDependOnParameterOrder() {
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("a", "1");
        first.put("b", "2");
        Map<String, Object> second = new LinkedHashMap<>();
        second.put("b", "2");
        second.put("a", "1");
        assertEquals(
                LockableResource.buildScriptCacheKey("s", first), LockableResource.buildScriptCacheKey("s", second));
        assertEquals(
                LockableResource.buildScriptCacheKey("s", null), LockableResource.buildScriptCacheKey("s", Map.of()));
    }
}
