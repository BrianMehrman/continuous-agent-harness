package com.brianmehrman.harness.project;

import com.brianmehrman.harness.workspace.SnapshotHasher;
import java.util.List;
import java.util.Objects;
import tools.jackson.databind.json.JsonMapper;

/** Host-selected, immutable reviewer input; no developer conversation or private fixture is copied in. */
public record ReviewRequest(String projectId, Gate gate, String executionId, String goal,
        String specMarkdown, String specSha256, String planJson, String planSha256,
        int planVersion, String stepId, int developerAttempt, String candidateSha256,
        List<String> criteria, List<Evidence> evidence) {
    public enum Gate { SPEC, PLAN, STEP }
    public enum EvidenceKind { DIFF, CHECK, SNAPSHOT }
    private static final List<String> SPEC_CRITERIA = List.of(
            "clarity", "simplicity", "completeness", "ambiguity", "redundancy");
    private static final List<String> PLAN_CRITERIA = List.of(
            "coverage", "ordering", "simplicity", "redundancy");

    public record Evidence(EvidenceKind kind, String sha256, String content) {
        public Evidence {
            Objects.requireNonNull(kind);
            digest(sha256);
            if (content == null || content.length() > 131_072 ||
                    !SnapshotHasher.content(content).equals(sha256))
                throw new IllegalArgumentException("Evidence content differs from SHA-256");
        }
    }

    public ReviewRequest {
        if (projectId == null || projectId.isBlank() || goal == null || goal.isBlank() ||
                specMarkdown == null || specMarkdown.isBlank() || gate == null ||
                criteria == null || criteria.isEmpty() || criteria.stream().anyMatch(s -> s == null || s.isBlank()) ||
                evidence == null || evidence.stream().anyMatch(Objects::isNull) ||
                evidence.stream().mapToInt(e -> e.content().length()).sum() > 262_144 ||
                !SnapshotHasher.content(specMarkdown).equals(specSha256))
            throw new IllegalArgumentException("Invalid review request");
        criteria = List.copyOf(criteria);
        evidence = List.copyOf(evidence);
        if (gate == Gate.SPEC) {
            if (!criteria.equals(SPEC_CRITERIA) || planJson != null || planSha256 != null || planVersion != 0 || stepId != null ||
                    developerAttempt != 0 || candidateSha256 != null || executionId != null || !evidence.isEmpty())
                throw new IllegalArgumentException("SPEC review has unexpected inputs");
        } else {
            digest(planSha256);
            ProjectPlan plan = new ProjectPlanCodec().decode(planJson);
            if (planVersion < 1 || !plan.projectId().equals(projectId) ||
                    !plan.specSha256().equals(specSha256) || plan.version() != planVersion ||
                    !new ProjectPlanCodec().encode(plan).equals(planJson) ||
                    !new ProjectPlanCodec().digest(plan).equals(planSha256))
                throw new IllegalArgumentException("Plan digest differs from reviewed bytes");
            if (gate == Gate.PLAN && (!criteria.equals(PLAN_CRITERIA) || stepId != null || developerAttempt != 0 ||
                    candidateSha256 != null || executionId != null || !evidence.isEmpty()))
                throw new IllegalArgumentException("PLAN review has unexpected inputs");
            if (gate == Gate.STEP) {
                if (executionId == null || executionId.isBlank() || stepId == null || stepId.isBlank() ||
                        developerAttempt < 1 || evidence.stream().noneMatch(e -> e.kind() == EvidenceKind.DIFF) ||
                        evidence.stream().noneMatch(e -> e.kind() == EvidenceKind.CHECK))
                    throw new IllegalArgumentException("STEP review needs execution, diff and check evidence");
                digest(candidateSha256);
                var step = plan.steps().stream().filter(item -> item.id().equals(stepId)).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("Unknown review step"));
                if (!step.criteria().equals(criteria) || !step.goal().equals(goal))
                    throw new IllegalArgumentException("Review criteria differ from plan");
            }
        }
    }

    public static ReviewRequest spec(String projectId, String goal, String specMarkdown) {
        return new ReviewRequest(projectId, Gate.SPEC, null, goal, specMarkdown,
                SnapshotHasher.content(specMarkdown), null, null, 0, null, 0, null,
                SPEC_CRITERIA, List.of());
    }

    public static ReviewRequest plan(String projectId, String goal, String specMarkdown, String planJson) {
        ProjectPlan plan = new ProjectPlanCodec().decode(planJson);
        if (!plan.projectId().equals(projectId) || !plan.specSha256().equals(SnapshotHasher.content(specMarkdown)))
            throw new IllegalArgumentException("Plan does not match Project spec");
        String canonical = new ProjectPlanCodec().encode(plan);
        return new ReviewRequest(projectId, Gate.PLAN, null, goal, specMarkdown,
                plan.specSha256(), canonical, new ProjectPlanCodec().digest(plan), plan.version(),
                null, 0, null, PLAN_CRITERIA, List.of());
    }

    public static ReviewRequest step(String projectId, String executionId, String specMarkdown,
            String planJson, String stepId, int developerAttempt, String candidateSha256,
            List<Evidence> evidence) {
        ProjectPlan plan = new ProjectPlanCodec().decode(planJson);
        if (!plan.projectId().equals(projectId) || !plan.specSha256().equals(SnapshotHasher.content(specMarkdown)))
            throw new IllegalArgumentException("Plan does not match Project spec");
        var step = plan.steps().stream().filter(item -> item.id().equals(stepId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown review step"));
        return new ReviewRequest(projectId, Gate.STEP, executionId, step.goal(), specMarkdown,
                plan.specSha256(), new ProjectPlanCodec().encode(plan), new ProjectPlanCodec().digest(plan),
                plan.version(), stepId, developerAttempt, candidateSha256, step.criteria(), evidence);
    }

    public String inputSha256() {
        return SnapshotHasher.content("project-review-v1\n" +
                JsonMapper.builder().build().writeValueAsString(this));
    }

    private static void digest(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Review reference must be SHA-256");
    }
}
