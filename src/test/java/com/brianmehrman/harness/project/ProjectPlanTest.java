package com.brianmehrman.harness.project;

import static org.junit.jupiter.api.Assertions.*;

import com.brianmehrman.harness.execution.Limits;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProjectPlanTest {
    private static final String SPEC = "a".repeat(64);
    private final ProjectPlanCodec codec = new ProjectPlanCodec();

    private ProjectPlan.Step step(String id, List<String> paths) {
        return new ProjectPlan.Step(id, "Implement " + id, List.of("Behavior is verified"), 5,
                paths, ProjectPlan.Check.TEST, Limits.codingDefaults(),
                new ProjectPlan.ModelOptions(null, false, null, 10));
    }

    private ProjectPlan plan(List<ProjectPlan.Step> steps) {
        return new ProjectPlan(1, "project-1", 1, SPEC, steps);
    }

    @Test void canonicalRoundTripAndStepOrderAreBoundToDigest() {
        var first = step("first", List.of("src/main/java/example/"));
        var second = step("second", List.of("README.md"));
        var plan = plan(List.of(first, second));
        String json = codec.encode(plan);
        assertEquals(plan, codec.decode(json));
        assertEquals(json, codec.encode(codec.decode(json)));
        assertEquals(codec.digest(plan), codec.digest(codec.decode(json)));
        assertNotEquals(codec.digest(plan), codec.digest(plan(List.of(second, first))));
    }

    @Test void rejectsInvalidDocumentsAndDuplicateIds() {
        var step = step("first", List.of("README.md"));
        assertThrows(IllegalArgumentException.class, () -> plan(List.of(step, step)));
        assertThrows(IllegalArgumentException.class, () -> plan(List.of()));
        String json = codec.encode(plan(List.of(step)));
        assertThrows(IllegalArgumentException.class, () -> codec.decode(json.replace("{", "{\"unknown\":1,")));
        assertThrows(IllegalArgumentException.class, () -> codec.decode(json + " {}"));
        assertThrows(IllegalArgumentException.class, () -> codec.decode(json.replace("\"schemaVersion\":1",
                "\"schemaVersion\":1,\"schemaVersion\":1")));
        assertThrows(IllegalArgumentException.class, () -> codec.decode(json.replace("\"schemaVersion\":1",
                "\"schemaVersion\":1.5")));
        assertThrows(IllegalArgumentException.class, () -> codec.decode(json.replace("\"schemaVersion\":1",
                "\"schemaVersion\":\"1\"")));
    }

    @Test void rejectsUnsafePathsAndBounds() {
        for (String path : List.of("../README.md", "/README.md", "src\\main\\java\\X.java",
                "src/main/java/../X.java", ".secrets/", "src/main/java//", "src/main/java/*")) {
            assertThrows(IllegalArgumentException.class, () -> step("first", List.of(path)), path);
        }
        assertThrows(IllegalArgumentException.class, () -> new ProjectPlan.Step("first", "goal",
                List.of("criterion"), 41, List.of("README.md"), ProjectPlan.Check.BUILD,
                Limits.codingDefaults(), new ProjectPlan.ModelOptions(null, false, null, 10)));
    }

    @Test void directoryBoundaryAndFullDiffAreEnforced() {
        var policy = new StepPathPolicy(List.of("src/main/java/example/", "README.md"));
        assertTrue(policy.allows("src/main/java/example/A.java"));
        assertFalse(policy.allows("src/main/java/examples/A.java"));
        assertFalse(policy.allows("src/main/java/example/../Other.java"));
        assertTrue(policy.allows("README.md"));
        assertEquals(List.of("src/main/java/example/"),
                new StepPathPolicy(List.of("src/./main/java/example/")).entries());
        assertThrows(IllegalArgumentException.class, () -> new StepPathPolicy(List.of("README.md/")));
        assertDoesNotThrow(() -> policy.validateDiff(Map.of("README.md", "old"), Map.of("README.md", "new")));
        assertThrows(IllegalArgumentException.class, () -> policy.validateDiff(
                Map.of("src/main/java/Other.java", "old"), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> policy.validateDiff(
                Map.of(), Map.of("src/main/java/examples/A.java", "new")));
    }
}
