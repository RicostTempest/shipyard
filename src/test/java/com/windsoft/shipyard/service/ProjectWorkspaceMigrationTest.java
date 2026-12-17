package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.windsoft.shipyard.dto.ProjectConsoleSettings;
import com.windsoft.shipyard.dto.ProjectDeliveryModels.WorkspacePathChange;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 验证工作空间标记、路径边界、JSON挂载及跨平台导入保护
 */
class ProjectWorkspaceMigrationTest {
    @TempDir Path temp;
    private final ObjectMapper mapper = new ObjectMapper();

    private ObjectNode project(String runtime, String root) {
        ObjectNode project = mapper.createObjectNode();
        project.put("format", "shipyard-project").put("version", 1).put("code", "demo");
        project.put("compatibilityDeployType", "BACKEND");
        project.put("deployPath", root + "/sources").put("workingDirectory", root + "/scripts");
        project.put("command", "bash '" + root + "/scripts/shipyard-" + runtime.toLowerCase() + "-start.sh'");
        project.putObject("profile").put("runtime", runtime).put("script", "shipyard-" + runtime.toLowerCase() + "-start.sh").putArray("parameters");
        return project;
    }
    private void parameter(ObjectNode project, String name, String value, boolean secret) {
        ((com.fasterxml.jackson.databind.node.ArrayNode) project.path("profile").path("parameters"))
                .addObject().put("name", name).put("defaultValue", value).put("value", value).put("secret", secret);
    }
    private ProjectConsoleSettings settings(String runtime, String root) {
        ProjectConsoleSettings settings = new ProjectConsoleSettings();
        if ("JAVA".equals(runtime)) settings.setJavaRoot(root); else settings.setPythonRoot(root);
        return settings;
    }
    private ObjectNode export(ObjectNode project, ProjectConsoleSettings settings) {
        Map<String, Object> exported = mapper.convertValue(project, LinkedHashMap.class);
        ProjectWorkspaceMigration.mark(exported, settings, mapper);
        return mapper.valueToTree(exported);
    }
    private String target(String name) throws Exception {
        return Files.createDirectory(temp.resolve(name)).toRealPath().toString().replace('\\', '/');
    }

    @Test
    void marksWithoutChangingSourceAndResolvesBothManagedRuntimes() throws Exception {
        for (String runtime : new String[]{"JAVA", "PYTHON"}) {
            ObjectNode original = project(runtime, "/ktwork/" + runtime.toLowerCase());
            String source = "/ktwork/" + runtime.toLowerCase();
            parameter(original, "PROJECT_LOG_PATH", source + "/logs/demo", false);
            ObjectNode exported = export(original, settings(runtime, source));
            assertEquals(source + "/scripts", exported.path("workingDirectory").asText());
            assertEquals(source, exported.at("/workspaceMigration/sourceRoot").asText());
            assertFalse(original.has("workspaceMigration"));
            String target = target(runtime);
            List<WorkspacePathChange> changes = new ArrayList<>();
            JsonNode imported = ProjectWorkspaceMigration.resolve(exported, settings(runtime, target), mapper, changes);
            assertEquals(target + "/sources", imported.path("deployPath").asText());
            assertEquals(target + "/scripts", imported.path("workingDirectory").asText());
            assertEquals("bash '" + target + "/scripts/shipyard-" + runtime.toLowerCase() + "-start.sh'", imported.path("command").asText());
            assertEquals(target + "/logs/demo", imported.at("/profile/parameters/0/value").asText());
            assertEquals(5, changes.size());
            assertFalse(imported.has("workspaceMigration"));
            assertEquals(source + "/sources", exported.path("deployPath").asText());
        }
    }

    @Test
    void rewritesJsonMountSourcesButPreservesDestinationsSecretsUrlsAndExternalPaths() throws Exception {
        String root = "/ktwork/python", target = target("mounts");
        ObjectNode original = project("PYTHON", root);
        parameter(original, "PYTHON_MOUNTS_JSON", "[\"/ktwork/python/run/demo/browsers:/ktwork/python/container/browsers:ro\",\"/data/fonts:/etc/fonts:ro\"]", false);
        parameter(original, "PATHS_JSON", "{\"logs\":\"/ktwork/python/logs/demo\",\"url\":\"http://host/ktwork/python\"}", false);
        parameter(original, "API_TOKEN", root + "/token", false);
        parameter(original, "PRIVATE_PATH", root + "/private", true);
        parameter(original, "EXTERNAL", root + "-other/data", false);
        parameter(original, "TRAVERSAL", root + "/../external", false);
        parameter(original, "URL", "https://example.test/ktwork/python/file", false);
        original.put("command", "bash '" + root + "/scripts/shipyard-python-start.sh' https://host/ktwork/python " + root + "-other/scripts");
        ObjectNode exported = export(original, settings("PYTHON", root));
        List<WorkspacePathChange> changes = new ArrayList<>();
        JsonNode result = ProjectWorkspaceMigration.resolve(exported, settings("PYTHON", target), mapper, changes);
        JsonNode mounts = mapper.readTree(result.at("/profile/parameters/0/value").asText());
        assertEquals(target + "/run/demo/browsers:/ktwork/python/container/browsers:ro", mounts.get(0).asText());
        assertEquals("/data/fonts:/etc/fonts:ro", mounts.get(1).asText());
        assertEquals(target + "/logs/demo", mapper.readTree(result.at("/profile/parameters/1/value").asText()).path("logs").asText());
        for (int i = 2; i < 7; i++) assertEquals(original.at("/profile/parameters/" + i), result.at("/profile/parameters/" + i));
        assertTrue(result.path("command").asText().endsWith("https://host/ktwork/python " + root + "-other/scripts"));
        assertTrue(changes.stream().noneMatch(change -> change.getLabel().contains("TOKEN") || change.getLabel().contains("PRIVATE_PATH")));
    }

    @Test
    void customPartialManagedAndLegacyProjectsKeepOriginalPaths() {
        for (String runtime : new String[]{"CUSTOM", "JAVA", "PYTHON"}) {
            ObjectNode original = project(runtime, "/work/old");
            ((ObjectNode) original.path("profile")).put("script", "custom-start.sh");
            assertFalse(export(original, settings(runtime, "/work/old")).has("workspaceMigration"));
        }
        ObjectNode partial = project("JAVA", "/work/old");
        partial.put("deployPath", "/external/sources");
        assertFalse(export(partial, settings("JAVA", "/work/old")).has("workspaceMigration"));
        ObjectNode legacy = project("PYTHON", "/work/old");
        List<WorkspacePathChange> changes = new ArrayList<>();
        assertEquals(legacy, ProjectWorkspaceMigration.resolve(legacy, new ProjectConsoleSettings(), mapper, changes));
        assertTrue(changes.isEmpty());
    }

    @Test
    void missingTargetsAndInvalidMarkersFailWithoutChangingSource() throws Exception {
        ObjectNode exported = export(project("JAVA", "/work/java"), settings("JAVA", "/work/java"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> ProjectWorkspaceMigration.resolve(exported,
                new ProjectConsoleSettings(), mapper, new ArrayList<>())).getMessage().contains("目标平台"));
        ObjectNode bad = exported.deepCopy();
        ((com.fasterxml.jackson.databind.node.ArrayNode) bad.at("/workspaceMigration/paths")).add("/profile/healthUrl");
        assertThrows(IllegalArgumentException.class, () -> ProjectWorkspaceMigration.resolve(bad,
                settings("JAVA", temp.toString()), mapper, new ArrayList<>()));
        ObjectNode changed = exported.deepCopy();
        ((ObjectNode) changed.path("profile")).put("runtime", "CUSTOM");
        assertThrows(IllegalArgumentException.class, () -> ProjectWorkspaceMigration.resolve(changed,
                settings("JAVA", temp.toString()), mapper, new ArrayList<>()));
        ObjectNode malformed = exported.deepCopy();
        ((ObjectNode) malformed.path("profile")).putObject("parameters");
        assertThrows(IllegalArgumentException.class, () -> ProjectWorkspaceMigration.resolve(malformed,
                settings("JAVA", temp.toString()), mapper, new ArrayList<>()));
        assertEquals("/work/java/sources", exported.path("deployPath").asText());
    }

    @Test
    void sameRootDoesNotReportChangesAndWindowsSourcePathsCanMoveToAnotherPlatform() throws Exception {
        String target = target("same");
        ObjectNode exported = export(project("JAVA", target), settings("JAVA", target));
        List<WorkspacePathChange> unchanged = new ArrayList<>();
        ProjectWorkspaceMigration.resolve(exported, settings("JAVA", target), mapper, unchanged);
        assertTrue(unchanged.isEmpty());
        ObjectNode windows = project("JAVA", "C:/work/java");
        windows.put("workingDirectory", "C:\\work\\java\\scripts");
        parameter(windows, "LIBS", "[\"C:\\\\work\\\\java\\\\run\\\\demo:/srv/demo:ro\"]", false);
        JsonNode moved = ProjectWorkspaceMigration.resolve(export(windows, settings("JAVA", "C:\\work\\java")),
                settings("JAVA", target), mapper, new ArrayList<>());
        assertEquals(target + "/scripts", moved.path("workingDirectory").asText());
        assertEquals(target + "/run/demo:/srv/demo:ro", mapper.readTree(moved.at("/profile/parameters/0/value").asText()).get(0).asText());
    }
}
