package com.brianmehrman.harness.execution;

import static org.assertj.core.api.Assertions.*;

import com.brianmehrman.harness.model.OllamaProfile;
import com.brianmehrman.harness.model.ProfileRevisionStore;
import com.brianmehrman.harness.model.ToolRequest;
import com.brianmehrman.harness.project.ProjectCommandService;
import com.brianmehrman.harness.project.ProjectPlan;
import com.brianmehrman.harness.project.ProjectStepIntake;
import com.brianmehrman.harness.project.ProjectStore;
import com.brianmehrman.harness.project.ReviewRequest;
import com.brianmehrman.harness.project.ReviewVerdict;
import com.brianmehrman.harness.runs.BlobStore;
import com.brianmehrman.harness.runs.ReviewArtifactService;
import com.brianmehrman.harness.workspace.SnapshotHasher;
import com.brianmehrman.harness.workspace.SnapshotRef;
import com.brianmehrman.harness.workspace.WorkspaceStore;
import com.brianmehrman.harness.workspace.WriteRequest;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("runner")
class ProjectToolRouterIT {
    @Autowired ProjectStore projects;
    @Autowired ProjectCommandService commands;
    @Autowired ProjectStepIntake intake;
    @Autowired ProfileRevisionStore profiles;
    @Autowired WorkspaceStore workspaces;
    @Autowired ReviewArtifactService reviews;
    @Autowired BlobStore blobs;
    @Autowired JdbcTemplate jdbc;
    private final JsonMapper json = JsonMapper.builder().build();

    private ProjectStepIntake.Prepared child() { return child(ProjectPlan.Check.TEST); }

    private ProjectStepIntake.Prepared child(ProjectPlan.Check required) {
        String id = "router-" + UUID.randomUUID();
        String spec = "# Edit README\n";
        var step = new ProjectPlan.Step("first", "Edit README", List.of("README has a new line"),
                5, List.of("README.md"), required, Limits.codingDefaults(),
                new ProjectPlan.ModelOptions(null, false, null, 10));
        var plan = new ProjectPlan(1, id, 1, SnapshotHasher.content(spec), List.of(step));
        var created = projects.createDraft(new ProjectStore.CreateDraft(id, "create-" + id,
                "Edit README", spec, plan, ProjectStore.Mode.HUMAN));
        String profile = "profile-" + UUID.randomUUID();
        profiles.save(new OllamaProfile(profile, "ollama", "http://127.0.0.1:11434",
                "fixture-local", "a".repeat(64), 8192, 1024, 0, true, null));
        var role = new ProjectStore.RoleTerms(profile, false, null, 10);
        var frozen = projects.freezeTerms(id, created.version(), new ProjectStore.ProjectTerms(role, role));
        var specDecision = commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "spec-" + id, id, frozen.version(), ReviewRequest.Gate.SPEC,
                frozen.specSha256(), ReviewVerdict.Decision.APPROVE, null));
        commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "plan-" + id, id, specDecision.version(), ReviewRequest.Gate.PLAN,
                specDecision.planSha256(), ReviewVerdict.Decision.APPROVE, null));
        return intake.prepare(id, 1, "first", 1, created.seedSha256());
    }

    private ToolRouter router() {
        return new ToolRouter(workspaces, new com.brianmehrman.harness.runner.Runner() {
            public void ensureStarted(com.brianmehrman.harness.runner.InvocationRequest request) { throw new AssertionError(); }
            public java.util.Optional<com.brianmehrman.harness.runner.InvocationResult> result(String id) { throw new AssertionError(); }
            public void cancel(String id) { throw new AssertionError(); }
            public boolean stopConfirmed(String id) { throw new AssertionError(); }
        }, (run, invocation, snapshot, seed, deadline) -> { throw new AssertionError(); }, blobs, jdbc, reviews);
    }

    private ToolOutcome call(ToolRouter router, String run, SnapshotRef snapshot, String name, String args) {
        return router.route(new ToolInvocation(run, "tool-" + UUID.randomUUID(), snapshot,
                new ToolRequest("provider-1", name, args), System.currentTimeMillis() + 10_000));
    }

    @Test void refusesOutsideWriteAndOutsideFinalDiff() {
        var child = child();
        var router = router();
        var seed = new SnapshotRef(child.seedSha256());
        var outside = call(router, child.runId(), seed, "write_file",
                "{\"path\":\"docs/outside.md\",\"expectedSha256\":\"absent\",\"content\":\"x\"}");
        assertThat(outside.responseJson()).contains("outside the step allowlist");
        var files = new TreeMap<>(workspaces.files(child.runId(), seed));
        files.put("docs/outside.md", "x\n");
        var modified = new SnapshotRef(SnapshotHasher.snapshot(files));
        int bytes = files.values().stream().mapToInt(s -> s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).sum();
        jdbc.update("insert into workspace_snapshot(sha256,files_json,byte_count,file_count) " +
                "values (?,?::jsonb,?,?) on conflict do nothing",
                modified.sha256(), json.writeValueAsString(files), bytes, files.size());
        jdbc.update("insert into run_snapshot(run_id,sha256) values (?,?)", child.runId(), modified.sha256());
        var submitted = call(router, child.runId(), modified, "submit", "{\"summary\":\"done\"}");
        assertThat(submitted.responseJson()).contains("outside the step allowlist");
        assertThat(submitted.attemptedSubmission()).isFalse();
    }

    @Test void finalSnapshotRequiresSuccessfulCertainHostTest() {
        var child = child();
        var router = router();
        var seed = new SnapshotRef(child.seedSha256());
        String original = workspaces.files(child.runId(), seed).get("README.md");
        var edited = workspaces.write(new WriteRequest(child.runId(), "write-" + UUID.randomUUID(),
                seed, "README.md", SnapshotHasher.content(original), original + "\nchanged\n"));
        assertThat(call(router, child.runId(), edited, "submit", "{\"summary\":\"done\"}")
                .responseJson()).contains("required TEST check");
        receipt(child.runId(), seed.sha256(), "SUCCEEDED", 0, false);
        assertThat(call(router, child.runId(), edited, "submit", "{\"summary\":\"done\"}")
                .responseJson()).contains("required TEST check");
        receipt(child.runId(), edited.sha256(), "FAILED", 1, false);
        assertThat(call(router, child.runId(), edited, "submit", "{\"summary\":\"done\"}")
                .responseJson()).contains("required TEST check");
        receipt(child.runId(), edited.sha256(), "SUCCEEDED", 0, true);
        assertThat(call(router, child.runId(), edited, "submit", "{\"summary\":\"done\"}")
                .responseJson()).contains("required TEST check");
        receipt(child.runId(), edited.sha256(), "SUCCEEDED", 0, false);
        var submitted = call(router, child.runId(), edited, "submit", "{\"summary\":\"done\"}");
        assertThat(submitted.responseJson()).contains("READY_FOR_REVIEW");
        assertThat(submitted.attemptedSubmission()).isTrue();
    }

    @Test void buildRequirementRejectsPassingTestReceipt() {
        var child = child(ProjectPlan.Check.BUILD);
        receipt(child.runId(), child.seedSha256(), "SUCCEEDED", 0, false);
        var submitted = call(router(), child.runId(), new SnapshotRef(child.seedSha256()),
                "submit", "{\"summary\":\"done\"}");
        assertThat(submitted.responseJson()).contains("required BUILD check");
        assertThat(submitted.attemptedSubmission()).isFalse();
    }

    private void receipt(String runId, String snapshot, String status, int exit, boolean uncertain) {
        String id = "check-" + UUID.randomUUID();
        jdbc.update("insert into runner_invocation(invocation_id,run_id,input_sha256,snapshot_sha256," +
                "operation,image_id,deadline_at,container_name,status,uncertain,result_json) " +
                "values (?,?,?,?,'TEST',?,now()+interval '1 minute',?,?,?,?::jsonb)", id,
                runId, "a".repeat(64), snapshot, "sha256:" + "b".repeat(64), "container-" + id,
                status, uncertain, json.writeValueAsString(java.util.Map.of("exitCode", exit,
                        "uncertain", uncertain, "status", status)));
    }
}
