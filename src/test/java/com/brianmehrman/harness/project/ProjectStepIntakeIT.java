package com.brianmehrman.harness.project;

import static org.assertj.core.api.Assertions.*;

import com.brianmehrman.harness.execution.Limits;
import com.brianmehrman.harness.execution.RunSpec;
import com.brianmehrman.harness.model.OllamaProfile;
import com.brianmehrman.harness.model.AnthropicProfile;
import com.brianmehrman.harness.model.Prices;
import com.brianmehrman.harness.model.ProfileRevisionStore;
import com.brianmehrman.harness.runs.CommandDispatcher;
import com.brianmehrman.harness.runs.RepositoryWorkService;
import com.brianmehrman.harness.runs.ReviewArtifactService;
import com.brianmehrman.harness.runs.BlobStore;
import com.brianmehrman.harness.workspace.SnapshotRef;
import com.brianmehrman.harness.runs.RunCommandService;
import com.brianmehrman.harness.execution.CancelCommand;
import com.brianmehrman.harness.execution.ResumeCommand;
import com.brianmehrman.harness.execution.StopCommand;
import com.brianmehrman.harness.execution.ToolRouter;
import com.brianmehrman.harness.execution.ToolInvocation;
import com.brianmehrman.harness.model.ToolRequest;
import com.brianmehrman.harness.workspace.WorkspaceStore;
import com.brianmehrman.harness.runs.WorkflowGateway;
import com.brianmehrman.harness.workspace.SnapshotHasher;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.core.type.TypeReference;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("runner")
class ProjectStepIntakeIT {
    @Autowired ProjectStore store;
    @Autowired ProjectCommandService commands;
    @Autowired ProjectStepIntake intake;
    @Autowired RepositoryWorkService work;
    @Autowired RunCommandService runCommands;
    @Autowired ReviewArtifactService reviews;
    @Autowired BlobStore blobs;
    @Autowired WorkspaceStore workspaces;
    @Autowired ProfileRevisionStore profiles;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    private final JsonMapper json = JsonMapper.builder().build();

    private ProjectStore.Detail ready() { return ready(false); }

    private ProjectStore.Detail ready(boolean remote) {
        String id = "intake-" + UUID.randomUUID();
        String spec = "# Change README\n";
        var options = new ProjectPlan.ModelOptions(null, false, null, 10);
        var steps = List.of(
                new ProjectPlan.Step("first", "Change README", List.of("README explains the change"),
                        5, List.of("README.md"), ProjectPlan.Check.TEST, Limits.codingDefaults(), options),
                new ProjectPlan.Step("second", "Update docs", List.of("Docs explain the change"),
                        5, List.of("docs/"), ProjectPlan.Check.BUILD, Limits.codingDefaults(), options));
        var plan = new ProjectPlan(1, id, 1, SnapshotHasher.content(spec), steps);
        var draft = store.createDraft(new ProjectStore.CreateDraft(id, "create-" + id,
                "Change README and docs", spec, plan, ProjectStore.Mode.HUMAN));
        String profile = "profile-" + UUID.randomUUID();
        if (remote) profiles.save(new AnthropicProfile(profile, "anthropic",
                "https://api.anthropic.com", "fixture-remote", "test_ref", 8192, 1024,
                8192, new Prices(1000, 1000, 0, 0), true));
        else profiles.save(new OllamaProfile(profile, "ollama", "http://127.0.0.1:11434",
                "fixture-local", "a".repeat(64), 8192, 1024, 0, true, null));
        var role = new ProjectStore.RoleTerms(profile, remote, remote ? 500_000L : null, 10);
        var frozen = store.freezeTerms(id, draft.version(), new ProjectStore.ProjectTerms(role, role));
        var approvedSpec = commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "spec-" + id, id, frozen.version(), ReviewRequest.Gate.SPEC,
                frozen.specSha256(), ReviewVerdict.Decision.APPROVE, null));
        commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "plan-" + id, id, approvedSpec.version(), ReviewRequest.Gate.PLAN,
                approvedSpec.planSha256(), ReviewVerdict.Decision.APPROVE, null));
        return store.detail(id);
    }

    @Test void firstAttemptIsStableAndStandaloneDispatcherSkipsItsStart() {
        var project = ready();
        var first = intake.prepare(project.projectId(), 1, "first", 1, project.seedSha256());
        assertThat(intake.prepare(project.projectId(), 1, "first", 1, project.seedSha256()))
                .isEqualTo(first);
        assertThatThrownBy(() -> intake.prepare(project.projectId(), 1, "first", 1, "f".repeat(64)))
                .isInstanceOf(IllegalArgumentException.class);
        String stored = jdbc.queryForObject("select spec_json::text from run_request where run_id=?",
                String.class, first.runId());
        RunSpec spec = json.readValue(stored, RunSpec.class);
        assertThat(spec.seedSnapshotSha256()).isEqualTo(project.seedSha256());
        assertThat(spec.projectStepTerms().criteria()).containsExactly("README explains the change");
        assertThat(spec.projectStepTerms().stepId()).isEqualTo("first");
        assertThat(jdbc.queryForObject("select count(*) from run_snapshot where run_id=? and sha256=?",
                Integer.class, first.runId(), project.seedSha256())).isEqualTo(1);
        // The parent owns START delivery, including when a standalone recovery pump scopes this run.
        var dispatcher = new CommandDispatcher(jdbc, transactions, new WorkflowGateway() {
            @Override public StartReceipt start(RunSpec run) { throw new AssertionError("Standalone START"); }
            @Override public WorkflowDescription describe(String runId) { return null; }
            @Override public com.brianmehrman.harness.execution.CommandResult cancel(String runId,
                    com.brianmehrman.harness.execution.CancelCommand command) { throw new AssertionError(); }
            @Override public com.brianmehrman.harness.execution.CommandResult resume(String runId,
                    com.brianmehrman.harness.execution.ResumeCommand command) { throw new AssertionError(); }
            @Override public com.brianmehrman.harness.execution.CommandResult stop(String runId,
                    com.brianmehrman.harness.execution.StopCommand command) { throw new AssertionError(); }
        });
        assertThat(dispatcher.dispatchOnce(first.runId())).isFalse();
        assertThat(work.list().toString()).doesNotContain(first.runId());
        assertThatThrownBy(() -> work.cancel(first.runId(), "cancel-" + UUID.randomUUID(), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Parent-owned Project child");
        assertThatThrownBy(() -> runCommands.cancel(first.runId(),
                new CancelCommand("generic-cancel-" + UUID.randomUUID(), 0)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Project command");
        assertThatThrownBy(() -> runCommands.resume(first.runId(),
                new ResumeCommand("generic-resume-" + UUID.randomUUID(), 0, 0, 0, 0, null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Project command");
        assertThatThrownBy(() -> runCommands.stop(first.runId(),
                new StopCommand("generic-stop-" + UUID.randomUUID(), 0)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Project command");
    }

    @Test void correctionUsesCandidateAndNextStepUsesAcceptedSnapshot() {
        var project = ready();
        var first = intake.prepare(project.projectId(), 1, "first", 1, project.seedSha256());
        String seedJson = jdbc.queryForObject("select files_json::text from workspace_snapshot where sha256=?",
                String.class, project.seedSha256());
        Map<String,String> files = new TreeMap<>(json.readValue(seedJson,
                new TypeReference<Map<String,String>>() {}));
        files.put("README.md", "# Candidate " + project.projectId() + "\n");
        String candidate = SnapshotHasher.snapshot(files);
        int bytes = files.values().stream().mapToInt(value ->
                value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).sum();
        jdbc.update("insert into workspace_snapshot(sha256,files_json,byte_count,file_count) " +
                "values (?,?::jsonb,?,?)", candidate, json.writeValueAsString(files), bytes, files.size());
        jdbc.update("update project_step_attempt set candidate_sha256=?,status='REVISE' where run_id=?",
                candidate, first.runId());
        var correction = intake.prepare(project.projectId(), 1, "first", 2, candidate);
        assertThat(correction.runId()).isNotEqualTo(first.runId());
        assertThat(correction.seedSha256()).isEqualTo(candidate);
        var accumulated = reviews.packageUnsubmitted(correction.runId(), new SnapshotRef(candidate));
        assertThat(accumulated.seedSha256()).isEqualTo(project.seedSha256());
        assertThat(new String(blobs.get(accumulated.diffBlobId()),
                java.nio.charset.StandardCharsets.UTF_8)).contains("# Candidate " + project.projectId());
        jdbc.update("update project_step_attempt set candidate_sha256=?,status='APPROVED' where run_id=?",
                candidate, correction.runId());
        jdbc.update("update project_record set accepted_sha256=? where project_id=?",
                candidate, project.projectId());
        var second = intake.prepare(project.projectId(), 1, "second", 1, candidate);
        assertThat(second.seedSha256()).isEqualTo(candidate);
        assertThat(second.seedSha256()).isNotEqualTo(project.seedSha256());
    }

    @Test void correctionCannotHideEarlierOutsidePathChange() {
        var project = ready();
        var first = intake.prepare(project.projectId(), 1, "first", 1, project.seedSha256());
        String seedJson = jdbc.queryForObject("select files_json::text from workspace_snapshot where sha256=?",
                String.class, project.seedSha256());
        Map<String,String> files = new TreeMap<>(json.readValue(seedJson,
                new TypeReference<Map<String,String>>() {}));
        files.put("docs/outside.md", "outside\n");
        String candidate = SnapshotHasher.snapshot(files);
        int bytes = files.values().stream().mapToInt(value ->
                value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).sum();
        jdbc.update("insert into workspace_snapshot(sha256,files_json,byte_count,file_count) " +
                "values (?,?::jsonb,?,?) on conflict do nothing",
                candidate, json.writeValueAsString(files), bytes, files.size());
        jdbc.update("update project_step_attempt set candidate_sha256=?,status='REVISE' where run_id=?",
                candidate, first.runId());
        var correction = intake.prepare(project.projectId(), 1, "first", 2, candidate);
        var router = new ToolRouter(workspaces, new com.brianmehrman.harness.runner.Runner() {
            public void ensureStarted(com.brianmehrman.harness.runner.InvocationRequest request) { throw new AssertionError(); }
            public java.util.Optional<com.brianmehrman.harness.runner.InvocationResult> result(String id) { throw new AssertionError(); }
            public void cancel(String id) { throw new AssertionError(); }
            public boolean stopConfirmed(String id) { throw new AssertionError(); }
        }, (run, invocation, snapshot, randomSeed, deadline) -> { throw new AssertionError(); },
                blobs, jdbc, reviews);
        var submitted = router.route(new ToolInvocation(correction.runId(), "submit-" + UUID.randomUUID(),
                new SnapshotRef(candidate), new ToolRequest("provider-1", "submit",
                "{\"summary\":\"done\"}"), System.currentTimeMillis() + 10_000));
        assertThat(submitted.responseJson()).contains("outside the step allowlist");
        assertThat(submitted.attemptedSubmission()).isFalse();
    }

    @Test void approvalsAreRequiredBeforeIntake() {
        var project = ready();
        jdbc.update("update project_projection set plan_approved_sha256=null where project_id=?",
                project.projectId());
        assertThatThrownBy(() -> intake.prepare(project.projectId(), 1, "first", 1,
                project.seedSha256())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void remoteStepRequiresItsOwnOptInBeforeAnyRunRows() {
        var project = ready(true);
        assertThatThrownBy(() -> intake.prepare(project.projectId(), 1, "first", 1,
                project.seedSha256())).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("REMOTE_NOT_ALLOWED");
        assertThat(jdbc.queryForObject("select count(*) from project_step_attempt where project_id=?",
                Integer.class, project.projectId())).isZero();
    }

    @Test void standaloneWorkStillCapturesMainWithoutProjectTerms() {
        var project = ready();
        String profile = project.terms().developer().profileRevision();
        var accepted = work.create(new RepositoryWorkService.CreateWorkRequest(
                "standalone-" + UUID.randomUUID(), "Standalone work", "Change a file", profile));
        String stored = jdbc.queryForObject("select spec_json::text from run_request where run_id=?",
                String.class, accepted.workId());
        assertThat(stored).doesNotContain("projectStepTerms");
        assertThat(json.readValue(stored, RunSpec.class).projectStepTerms()).isNull();
        assertThat(work.detail(accepted.workId()).get("seedSnapshotSha256"))
                .isEqualTo(project.seedSha256());
    }
}
