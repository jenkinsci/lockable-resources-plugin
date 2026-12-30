package org.jenkins.plugins.lockableresources.actions;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Builds recorded by plugin versions up to 1301 keep their lock data (#705). */
@WithJenkins
class LockedResourcesBuildActionLegacyDataTest {

    private static final String ACTION = "org.jenkins.plugins.lockableresources.actions.LockedResourcesBuildAction";

    /** The action as written by plugin version 1255, taken from the issue. */
    private static final String OLD_ACTION = """
            <org.jenkins.plugins.lockableresources.actions.LockedResourcesBuildAction plugin="lockable-resources@1255.vf48745da_35d0">
              <lockedResources>
                <org.jenkins.plugins.lockableresources.actions.LockedResourcesBuildAction_-ResourcePOJO>
                  <name>stash-r1</name>
                  <description></description>
                  <count>224</count>
                </org.jenkins.plugins.lockableresources.actions.LockedResourcesBuildAction_-ResourcePOJO>
                <org.jenkins.plugins.lockableresources.actions.LockedResourcesBuildAction_-ResourcePOJO>
                  <name>cache-r2</name>
                  <description>shared cache</description>
                  <count>15</count>
                </org.jenkins.plugins.lockableresources.actions.LockedResourcesBuildAction_-ResourcePOJO>
              </lockedResources>
            </org.jenkins.plugins.lockableresources.actions.LockedResourcesBuildAction>
            """;

    /** Versions before 1212 wrote no count. */
    private static final String ACTION_WITHOUT_COUNT = """
            <org.jenkins.plugins.lockableresources.actions.LockedResourcesBuildAction>
              <lockedResources>
                <org.jenkins.plugins.lockableresources.actions.LockedResourcesBuildAction_-ResourcePOJO>
                  <name>printer</name>
                  <description>office printer</description>
                </org.jenkins.plugins.lockableresources.actions.LockedResourcesBuildAction_-ResourcePOJO>
              </lockedResources>
            </org.jenkins.plugins.lockableresources.actions.LockedResourcesBuildAction>
            """;

    @Test
    void oldBuildKeepsItsLockedResources(JenkinsRule j) throws Exception {
        FreeStyleProject p = j.createFreeStyleProject("old");
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        Path buildXml = new File(b.getRootDir(), "build.xml").toPath();
        writeOldAction(buildXml, OLD_ACTION);

        FreeStyleBuild loaded = reload(j, p.getFullName(), b.getNumber());
        assertLegacyData(loaded);

        HtmlPage page = j.createWebClient().withJavaScriptEnabled(false).getPage(loaded, "locked-resources/");
        String text = page.asNormalizedText();
        assertThat(text, containsString("Recorded by an older plugin version"));
        assertThat(text, containsString("stash-r1"));
        assertThat(text, containsString("224"));
        assertThat(text, containsString("shared cache"));

        // the next save must not drop the old data
        loaded.save();
        assertThat(Files.readString(buildXml, StandardCharsets.UTF_8), containsString("<count>224</count>"));
        assertLegacyData(reload(j, p.getFullName(), b.getNumber()));
    }

    @Test
    void entryWithoutCountCountsOnce(JenkinsRule j) throws Exception {
        FreeStyleProject p = j.createFreeStyleProject("older");
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        writeOldAction(new File(b.getRootDir(), "build.xml").toPath(), ACTION_WITHOUT_COUNT);

        List<LockedResourcesBuildAction.ResourcePOJO> legacy = reload(j, p.getFullName(), b.getNumber())
                .getAction(LockedResourcesBuildAction.class)
                .getLegacyResources();
        assertEquals(1, legacy.size());
        assertEquals("printer", legacy.get(0).getName());
        assertEquals("office printer", legacy.get(0).getDescription());
        assertEquals(1, legacy.get(0).getCounter());
    }

    @Test
    void newBuildHasNoLegacyData(JenkinsRule j) throws Exception {
        FreeStyleProject p = j.createFreeStyleProject("new");
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        LockedResourcesBuildAction.addLog(b, List.of("r1"), "acquired", "test");
        b.save();

        String xml = Files.readString(new File(b.getRootDir(), "build.xml").toPath(), StandardCharsets.UTF_8);
        assertThat(xml, not(containsString("lockedResources")));
        LockedResourcesBuildAction action =
                reload(j, p.getFullName(), b.getNumber()).getAction(LockedResourcesBuildAction.class);
        assertTrue(action.getLegacyResources().isEmpty());
        assertEquals(1, action.getReadOnlyLogs().size());

        HtmlPage page = j.createWebClient().withJavaScriptEnabled(false).getPage(b, "locked-resources/");
        assertThat(page.asNormalizedText(), not(containsString("Recorded by an older plugin version")));
    }

    private static void writeOldAction(Path buildXml, String oldAction) throws Exception {
        String xml = Files.readString(buildXml, StandardCharsets.UTF_8);
        // drop any action written by this version, so only the old one is left
        String tag = ACTION.replace(".", "\\.");
        xml = xml.replaceAll("(?s)\\s*<" + tag + "[^>]*>.*?</" + tag + ">", "");
        String old = Matcher.quoteReplacement(oldAction);
        xml = xml.contains("<actions>")
                ? xml.replaceFirst("<actions>", "<actions>\n" + old)
                : xml.replaceFirst("<actions/>", "<actions>\n" + old + "</actions>");
        assertEquals(1, xml.split("<" + tag + "[ >]", -1).length - 1, xml);
        Files.writeString(buildXml, xml, StandardCharsets.UTF_8);
    }

    private static FreeStyleBuild reload(JenkinsRule j, String job, int number) throws Exception {
        j.jenkins.reload();
        return j.jenkins.getItemByFullName(job, FreeStyleProject.class).getBuildByNumber(number);
    }

    private static void assertLegacyData(FreeStyleBuild build) {
        List<LockedResourcesBuildAction> actions = build.getActions(LockedResourcesBuildAction.class);
        assertEquals(1, actions.size());
        List<LockedResourcesBuildAction.ResourcePOJO> legacy = actions.get(0).getLegacyResources();
        assertEquals(2, legacy.size());
        assertEquals("stash-r1", legacy.get(0).getName());
        assertEquals("", legacy.get(0).getDescription());
        assertEquals(224, legacy.get(0).getCounter());
        assertEquals("cache-r2", legacy.get(1).getName());
        assertEquals("shared cache", legacy.get(1).getDescription());
        assertEquals(15, legacy.get(1).getCounter());
        assertTrue(actions.get(0).getReadOnlyLogs().isEmpty());
    }
}
