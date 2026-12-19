package com.brianmehrman.harness.project;

import static org.junit.jupiter.api.Assertions.*;

import com.brianmehrman.harness.execution.AgentRoleCatalog;
import com.brianmehrman.harness.workspace.SnapshotHasher;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

class ReviewContractTest {
    private final ReviewVerdictCodec codec = new ReviewVerdictCodec();
    private final String spec = "# Goal\nImplement the described behavior.\n";

    private ReviewRequest specRequest() {
        return ReviewRequest.spec("project-1", "Implement the feature", spec);
    }

    @Test void reviewerRoleHasOnlyReadToolsAndArtifactCriteria() {
        var role = AgentRoleCatalog.load(new DefaultResourceLoader()).get("reviewer");
        assertEquals(List.of("list_files", "read_file"), role.tools());
        assertFalse(role.prompt().contains("write_file"));
        assertTrue(specRequest().criteria().contains("clarity"));
        var plan = ReviewRequest.plan("project-1", "Implement the feature", spec,
                new ProjectPlanCodec().encode(new ProjectPlan(1, "project-1", 1,
                        SnapshotHasher.content(spec), List.of(step()))));
        assertTrue(plan.criteria().contains("coverage"));
        assertNotEquals(specRequest().inputSha256(), plan.inputSha256());
    }

    @Test void exactRequestDigestAndFindingsAreRequired() {
        var request = specRequest();
        var approved = new ReviewVerdict(request.gate(), request.inputSha256(),
                ReviewVerdict.Decision.APPROVE, List.of());
        assertEquals(approved, codec.decode(codec.encode(approved), request));
        assertThrows(IllegalArgumentException.class, () -> codec.decode(
                codec.encode(approved).replace(request.inputSha256(), "f".repeat(64)), request));
        assertThrows(IllegalArgumentException.class, () -> codec.decode(
                codec.encode(approved).replace("\"gate\":\"SPEC\"", "\"gate\":\"PLAN\""), request));
        assertThrows(IllegalArgumentException.class, () -> codec.decode(
                codec.encode(approved).replace("{", "{\"unknown\":1,"), request));
        assertThrows(IllegalArgumentException.class, () -> codec.decode(
                codec.encode(approved) + " {}", request));
        assertThrows(IllegalArgumentException.class, () -> codec.decode(codec.encode(
                new ReviewVerdict(request.gate(), request.inputSha256(),
                        ReviewVerdict.Decision.REVISE, List.of())), request));
    }

    @Test void stepReviewCarriesCandidateAndHostEvidenceReferences() {
        var plan = new ProjectPlan(1, "project-1", 1, SnapshotHasher.content(spec), List.of(step()));
        String diff = "diff --git a/README.md b/README.md\n+new text\n";
        String check = "{\"operation\":\"TEST\",\"status\":\"SUCCEEDED\"}";
        var request = ReviewRequest.step("project-1", "execution-1", spec,
                new ProjectPlanCodec().encode(plan), "step-1", 2, "a".repeat(64),
                List.of(new ReviewRequest.Evidence(ReviewRequest.EvidenceKind.DIFF,
                        SnapshotHasher.content(diff), diff), new ReviewRequest.Evidence(ReviewRequest.EvidenceKind.CHECK,
                        SnapshotHasher.content(check), check)));
        assertEquals(List.of("README explains the change"), request.criteria());
        assertEquals("a".repeat(64), request.candidateSha256());
        assertEquals(diff, request.evidence().getFirst().content());
        assertThrows(IllegalArgumentException.class, () -> ReviewRequest.step("project-1",
                "execution-1", spec, new ProjectPlanCodec().encode(plan), "missing", 2,
                "a".repeat(64), request.evidence()));
        assertThrows(IllegalArgumentException.class, () -> new ReviewRequest.Evidence(
                ReviewRequest.EvidenceKind.DIFF, SnapshotHasher.content(diff), "changed"));
        assertThrows(IllegalArgumentException.class, () -> new ReviewRequest(
                "other-project", request.gate(), request.executionId(), request.goal(),
                request.specMarkdown(), request.specSha256(), request.planJson(), request.planSha256(),
                request.planVersion(), request.stepId(), request.developerAttempt(),
                request.candidateSha256(), request.criteria(), request.evidence()));
        assertThrows(IllegalArgumentException.class, () -> new ReviewRequest(
                request.projectId(), request.gate(), request.executionId(), request.goal(),
                request.specMarkdown(), request.specSha256(), request.planJson(), request.planSha256(),
                request.planVersion(), request.stepId(), request.developerAttempt(),
                request.candidateSha256(), List.of("different criterion"), request.evidence()));
    }

    private ProjectPlan.Step step() {
        return new ProjectPlan.Step("step-1", "Change README", List.of("README explains the change"),
                5, List.of("README.md"), ProjectPlan.Check.TEST,
                com.brianmehrman.harness.execution.Limits.codingDefaults(),
                new ProjectPlan.ModelOptions(null, false, null, 10));
    }
}
