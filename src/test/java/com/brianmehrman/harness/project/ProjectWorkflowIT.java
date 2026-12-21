package com.brianmehrman.harness.project;

import static org.assertj.core.api.Assertions.*;

import com.brianmehrman.harness.execution.Limits;
import com.brianmehrman.harness.execution.RunSpec;
import com.brianmehrman.harness.execution.ResumeCommand;
import com.brianmehrman.harness.model.ModelReply;
import com.brianmehrman.harness.model.OllamaProfile;
import com.brianmehrman.harness.model.ProfileRevisionStore;
import com.brianmehrman.harness.runs.BlobStore;
import com.brianmehrman.harness.runs.ReviewArtifactService;
import com.brianmehrman.harness.runs.WorkflowGateway;
import com.brianmehrman.harness.workspace.SnapshotHasher;
import com.brianmehrman.harness.workspace.SnapshotRef;
import com.brianmehrman.harness.workspace.WorkspaceStore;
import com.brianmehrman.harness.workspace.WriteRequest;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("runner")
class ProjectWorkflowIT {
    @Autowired ProjectStore projects;
    @Autowired ProjectCommandService commands;
    @Autowired ProjectStepIntake intake;
    @Autowired ProjectDetailQuery details;
    @Autowired ProfileRevisionStore profiles;
    @Autowired BlobStore blobs;
    @Autowired ReviewArtifactService reviews;
    @Autowired WorkspaceStore workspaces;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    private final JsonMapper json = JsonMapper.builder().build();

    private ProjectStore.Detail create(ProjectStore.Mode mode) {
        String id = "workflow-it-" + UUID.randomUUID();
        String spec = "# Implement two changes\n";
        var options = new ProjectPlan.ModelOptions(null, false, null, 10);
        var plan = new ProjectPlan(1, id, 1, SnapshotHasher.content(spec), List.of(
                new ProjectPlan.Step("first", "Edit README", List.of("README changed"), 5,
                        List.of("README.md"), ProjectPlan.Check.TEST, Limits.codingDefaults(), options),
                new ProjectPlan.Step("second", "Add docs", List.of("Docs added"), 5,
                        List.of("docs/"), ProjectPlan.Check.BUILD, Limits.codingDefaults(), options)));
        var draft = projects.createDraft(new ProjectStore.CreateDraft(id, "create-" + id,
                "Implement two changes", spec, plan, mode));
        String profile = "profile-" + UUID.randomUUID();
        profiles.save(new OllamaProfile(profile, "ollama", "http://127.0.0.1:11434",
                "fixture-local", "a".repeat(64), 8192, 1024, 0, true, null));
        var role = new ProjectStore.RoleTerms(profile, false, null, 10);
        return projects.freezeTerms(id, draft.version(), new ProjectStore.ProjectTerms(role, role));
    }

    private ProjectActivitiesImpl activities(FakeGateway gateway, boolean reviseFirst) {
        return activities(gateway, reviseFirst ? 1 : 0);
    }

    private ProjectActivitiesImpl activities(FakeGateway gateway, int rejectedAttempts) {
        var reviewer = new ProjectReviewer(jdbc, transactions, profiles, blobs,
                profile -> call -> {
                    var messages = json.readTree(blobs.get(call.conversationBlobId())).path("messages");
                    var request = json.readValue(messages.get(1).path("content").asText(), ReviewRequest.class);
                    boolean revise = request.gate() == ReviewRequest.Gate.STEP &&
                            request.stepId().equals("first") &&
                            request.developerAttempt() <= rejectedAttempts;
                    var finding = revise ? List.of(new ReviewVerdict.Finding(request.criteria().getFirst(),
                            request.evidence().getFirst().sha256(), "Fix the first step")) :
                            List.<ReviewVerdict.Finding>of();
                    var verdict = new ReviewVerdict(request.gate(), request.inputSha256(),
                            revise ? ReviewVerdict.Decision.REVISE : ReviewVerdict.Decision.APPROVE, finding);
                    return new ModelReply(new ReviewVerdictCodec().encode(verdict), List.of(),
                            1L, 1L, "stop");
                });
        return new ProjectActivitiesImpl(jdbc, transactions, projects, commands, intake,
                reviewer, gateway, reviews, blobs);
    }

    @Test void agentGatesCorrectionThenSecondStepAdvanceAcceptedSnapshotInOrder() {
        var project = create(ProjectStore.Mode.AGENT);
        var gateway = new FakeGateway();
        var activities = activities(gateway, true);
        String id = project.projectId();
        assertThat(activities.advance(id)).isEqualTo("WAITING_FOR_PLAN_REVIEW");
        assertThat(activities.advance(id)).isEqualTo("READY_TO_EXECUTE");
        assertThat(jdbc.queryForObject("select count(*) from project_step_attempt where project_id=?",
                Integer.class, id)).isZero();
        assertThat(activities.advance(id)).isEqualTo("RUNNING");
        String first = attempt(id, "first", 1);
        assertThat(activities.advance(id)).isEqualTo("RUNNING");
        String candidate1 = finishChild(gateway, first, "README.md", "# First candidate\n", "TEST");
        assertThat(activities.advance(id)).isEqualTo("RUNNING");
        assertThat(accepted(id)).isEqualTo(project.seedSha256());
        assertThat(activities.advance(id)).isEqualTo("RUNNING");
        String correction = attempt(id, "first", 2);
        assertThat(jdbc.queryForObject("select seed_sha256 from project_step_attempt where run_id=?",
                String.class, correction)).isEqualTo(candidate1);
        assertThat(activities.advance(id)).isEqualTo("RUNNING");
        String candidate2 = finishChild(gateway, correction, "README.md", "# Corrected candidate\n", "TEST");
        assertThat(activities.advance(id)).isEqualTo("RUNNING");
        assertThat(accepted(id)).isEqualTo(candidate2);
        assertThat(activities.advance(id)).isEqualTo("RUNNING");
        String second = attempt(id, "second", 1);
        assertThat(jdbc.queryForObject("select seed_sha256 from project_step_attempt where run_id=?",
                String.class, second)).isEqualTo(candidate2);
        assertThat(activities.advance(id)).isEqualTo("RUNNING");
        String finalCandidate = finishChild(gateway, second, "docs/m3-test.md", "# Complete\n", "BUILD");
        assertThat(activities.advance(id)).isEqualTo("RUNNING");
        assertThat(activities.advance(id)).isEqualTo("READY_FOR_REVIEW");
        assertThat(projects.detail(id).status()).isEqualTo("READY_FOR_REVIEW");
        assertThat(accepted(id)).isEqualTo(finalCandidate);
        assertThat(projects.events(id, 0).stream().map(ProjectStore.Event::type))
                .contains("DEVELOPER_CHILD_STARTED", "DEVELOPER_STEP_REVIEWED", "PROJECT_READY_FOR_REVIEW");
        assertThat(gateway.starts).containsExactly(first, correction, second);
        var reloaded = details.detail(id);
        assertThat(reloaded.projection().status()).isEqualTo("READY_FOR_REVIEW");
        assertThat(reloaded.projection().acceptedSha256()).isEqualTo(finalCandidate);
        assertThat(reloaded.reviews()).hasSize(5);
        var specReview = reloaded.reviews().stream().filter(item -> item.gate().equals("SPEC"))
                .findFirst().orElseThrow();
        var planReview = reloaded.reviews().stream().filter(item -> item.gate().equals("PLAN"))
                .findFirst().orElseThrow();
        assertThat(json.readValue(blobs.get(specReview.requestBlobId()), ReviewRequest.class)
                .specSha256()).isEqualTo(project.specSha256());
        assertThat(json.readValue(blobs.get(planReview.requestBlobId()), ReviewRequest.class)
                .planSha256()).isEqualTo(project.planSha256());
        assertThat(reloaded.reviews().stream().filter(item -> item.gate().equals("STEP") &&
                item.developerAttempt() == 1 && item.stepId().equals("first"))
                .findFirst().orElseThrow().decision()).isEqualTo("REVISE");
        var correctionReview = reloaded.reviews().stream().filter(item -> item.gate().equals("STEP") &&
                item.developerAttempt() == 2 && item.stepId().equals("first"))
                .findFirst().orElseThrow();
        assertThat(json.readValue(blobs.get(correctionReview.requestBlobId()), ReviewRequest.class)
                .candidateSha256()).isEqualTo(candidate2);
        assertThat(reloaded.reviews().stream().filter(item -> item.gate().equals("STEP") &&
                item.stepId().equals("second"))
                .findFirst().orElseThrow().decision()).isEqualTo("APPROVE");
        assertThat(reloaded.attempts()).hasSize(3);
        assertThat(details.finalDiff(id)).contains("Corrected candidate", "Complete");
        String finalCheck = jdbc.queryForObject("select check_invocation_id from project_step_attempt " +
                "where run_id=?", String.class, second);
        assertThat(reloaded.attempts().stream().filter(item -> second.equals(item.runId()))
                .findFirst().orElseThrow()).satisfies(item -> {
                    assertThat(item.checkInvocationId()).isEqualTo(finalCheck);
                    assertThat(item.checkOperation()).isEqualTo("BUILD");
                    assertThat(item.checkSnapshotSha256()).isEqualTo(finalCandidate);
                    assertThat(item.checkStatus()).isEqualTo("SUCCEEDED");
                    assertThat(item.checkUncertain()).isFalse();
                });
        jdbc.update("update runner_invocation set result_json=jsonb_set(result_json,'{uncertain}'," +
                "'true'::jsonb) where invocation_id=?", finalCheck);
        assertThat(details.detail(id).attempts().stream().filter(item -> second.equals(item.runId()))
                .findFirst().orElseThrow().checkUncertain()).isTrue();
        jdbc.update("update runner_invocation set result_json=jsonb_set(result_json,'{uncertain}'," +
                "'false'::jsonb) where invocation_id=?", finalCheck);
        assertThat(details.detail(id).attempts().stream().filter(item -> second.equals(item.runId()))
                .findFirst().orElseThrow().checkUncertain()).isFalse();
        System.out.println("M3 scripted journey project=" + id + " runs=" + first + "," + correction + "," + second +
                " accepted=" + finalCandidate + " finalCheck=" + finalCheck);
    }

    @Test void humanDocumentGatesWaitAndCandidateNeedsExactDecision() {
        var project = create(ProjectStore.Mode.HUMAN);
        var gateway = new FakeGateway();
        var activities = activities(gateway, false);
        assertThat(activities.advance(project.projectId())).isEqualTo("WAITING_FOR_SPEC_REVIEW");
        assertThat(jdbc.queryForObject("select count(*) from project_step_attempt where project_id=?",
                Integer.class, project.projectId())).isZero();
        var spec = commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "spec-" + project.projectId(), project.projectId(), project.version(),
                ReviewRequest.Gate.SPEC, project.specSha256(), ReviewVerdict.Decision.APPROVE, null));
        assertThat(activities.advance(project.projectId())).isEqualTo("WAITING_FOR_PLAN_REVIEW");
        commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "plan-" + project.projectId(), project.projectId(), spec.version(),
                ReviewRequest.Gate.PLAN, spec.planSha256(), ReviewVerdict.Decision.APPROVE, null));
        assertThat(activities.advance(project.projectId())).isEqualTo("RUNNING");
        String first = attempt(project.projectId(), "first", 1);
        assertThat(activities.advance(project.projectId())).isEqualTo("RUNNING");
        String candidate = finishChild(gateway, first, "README.md", "# Human candidate\n", "TEST");
        assertThat(activities.advance(project.projectId())).isEqualTo("AWAITING_HUMAN_STEP_REVIEW");
        var pending = projects.detail(project.projectId());
        assertThat(details.detail(project.projectId()).projection().status())
                .isEqualTo("AWAITING_HUMAN_STEP_REVIEW");
        assertThatThrownBy(() -> commands.decideStep(new ProjectCommandService.StepDecision(
                "stale-step-" + project.projectId(), project.projectId(), pending.version(),
                1, "first", 1, "f".repeat(64), ReviewVerdict.Decision.APPROVE, null)))
                .isInstanceOf(IllegalArgumentException.class);
        commands.decideStep(new ProjectCommandService.StepDecision("step-" + project.projectId(),
                project.projectId(), pending.version(), 1, "first", 1, candidate,
                ReviewVerdict.Decision.APPROVE, null));
        assertThat(accepted(project.projectId())).isEqualTo(candidate);
        assertThat(activities.advance(project.projectId())).isEqualTo("RUNNING");
        assertThat(attempt(project.projectId(), "second", 1)).isNotBlank();
        System.out.println("M3 human gate project=" + project.projectId() + " candidate=" + candidate);
    }

    @Test void thirdRejectionPausesAndBoundedAuthorizationAllowsOnlyTwoMoreAttempts() {
        var project = create(ProjectStore.Mode.AGENT);
        var gateway = new FakeGateway();
        var activities = activities(gateway, 3);
        String id = project.projectId();
        activities.advance(id);
        activities.advance(id);
        for (int number = 1; number <= 3; number++) {
            assertThat(activities.advance(id)).isEqualTo("RUNNING");
            String runId = attempt(id, "first", number);
            assertThat(activities.advance(id)).isEqualTo("RUNNING");
            finishChild(gateway, runId, "README.md", "# Rejected " + number + "\n", "TEST");
            assertThat(activities.advance(id)).isEqualTo(number == 3 ? "NEEDS_OPERATOR" : "RUNNING");
        }
        assertThat(accepted(id)).isEqualTo(project.seedSha256());
        assertThat(details.detail(id).projection().needsOperatorReason())
                .contains("THREE_REJECTED_ATTEMPTS");
        assertThat(jdbc.queryForObject("select count(*) from project_step_attempt where project_id=? " +
                "and step_id='second'", Integer.class, id)).isZero();
        assertThatThrownBy(() -> intake.prepare(id, 1, "first", 4,
                jdbc.queryForObject("select candidate_sha256 from project_step_attempt where " +
                        "project_id=? and step_id='first' and attempt=3", String.class, id)))
                .isInstanceOf(IllegalArgumentException.class);
        var stopped = projects.detail(id);
        assertThat(commands.continueBounded(new ProjectCommandService.Continuation(
                "continue-" + id, id, stopped.version(), "Address recurring finding", 2))
                .status()).isEqualTo("RESUME_REQUESTED");
        assertThat(activities.advance(id)).isEqualTo("RUNNING");
        String fourth = attempt(id, "first", 4);
        assertThat(fourth).isNotBlank();
        RunSpec fourthSpec = json.readValue(jdbc.queryForObject("select spec_json::text from run_request " +
                "where run_id=?", String.class, fourth), RunSpec.class);
        assertThat(fourthSpec.projectStepTerms().guidance()).isEqualTo("Address recurring finding");
        String instructionBlob = jdbc.queryForObject("select instructions_blob_id from repository_work_item " +
                "where run_id=?", String.class, fourth);
        assertThat(new String(blobs.get(instructionBlob), StandardCharsets.UTF_8))
                .contains("Operator guidance: Address recurring finding");
        System.out.println("M3 hard stop project=" + id + " continuedRun=" + fourth);
    }

    @Test void stopWaitsForTerminalChildAcknowledgment() {
        var project = create(ProjectStore.Mode.HUMAN);
        var gateway = new FakeGateway();
        var activities = activities(gateway, false);
        var spec = commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "spec-" + project.projectId(), project.projectId(), project.version(),
                ReviewRequest.Gate.SPEC, project.specSha256(), ReviewVerdict.Decision.APPROVE, null));
        commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "plan-" + project.projectId(), project.projectId(), spec.version(),
                ReviewRequest.Gate.PLAN, spec.planSha256(), ReviewVerdict.Decision.APPROVE, null));
        activities.advance(project.projectId());
        activities.advance(project.projectId());
        var current = projects.detail(project.projectId());
        commands.stop(new ProjectCommandService.Stop("stop-" + current.projectId(),
                current.projectId(), current.version()));
        assertThat(activities.advance(project.projectId())).isEqualTo("STOP_REQUESTED");
        assertThat(projects.detail(project.projectId()).status()).isEqualTo("STOP_REQUESTED");
        assertThat(activities.advance(project.projectId())).isEqualTo("STOPPED");
        assertThat(gateway.cancellations).hasSize(1);
    }

    @Test void pausedChildRequiresDurableProjectResumeCommand() {
        var project = create(ProjectStore.Mode.HUMAN);
        var gateway = new FakeGateway();
        var activities = activities(gateway, false);
        var spec = commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "spec-" + project.projectId(), project.projectId(), project.version(),
                ReviewRequest.Gate.SPEC, project.specSha256(), ReviewVerdict.Decision.APPROVE, null));
        commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "plan-" + project.projectId(), project.projectId(), spec.version(),
                ReviewRequest.Gate.PLAN, spec.planSha256(), ReviewVerdict.Decision.APPROVE, null));
        activities.advance(project.projectId());
        String child = attempt(project.projectId(), "first", 1);
        activities.advance(project.projectId());
        gateway.paused(child);
        assertThat(activities.advance(project.projectId())).isEqualTo("PAUSED");
        var paused = projects.detail(project.projectId());
        assertThat(paused.status()).isEqualTo("PAUSED");
        assertThat(activities.advance(project.projectId())).isEqualTo("PAUSED");
        var resume = new ResumeCommand("resume-" + project.projectId(), 2, 1, 0, 0, null);
        assertThat(commands.resumeChild(new ProjectCommandService.ChildResume(
                project.projectId(), paused.version(), child, resume)).status()).isEqualTo("PAUSED");
        assertThat(activities.advance(project.projectId())).isEqualTo("RUNNING");
        assertThat(gateway.resumptions).containsExactly(child);
        assertThat(jdbc.queryForObject("select delivered_at is not null from project_command where command_id=?",
                Boolean.class, resume.commandId())).isTrue();
    }

    @Test void rejectedChildStopIsNotMarkedAcknowledged() {
        var project = create(ProjectStore.Mode.HUMAN);
        var gateway = new FakeGateway();
        gateway.rejectNextCancel = true;
        var activities = activities(gateway, false);
        var spec = commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "spec-" + project.projectId(), project.projectId(), project.version(),
                ReviewRequest.Gate.SPEC, project.specSha256(), ReviewVerdict.Decision.APPROVE, null));
        commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "plan-" + project.projectId(), project.projectId(), spec.version(),
                ReviewRequest.Gate.PLAN, spec.planSha256(), ReviewVerdict.Decision.APPROVE, null));
        activities.advance(project.projectId());
        String child = attempt(project.projectId(), "first", 1);
        activities.advance(project.projectId());
        var current = projects.detail(project.projectId());
        commands.stop(new ProjectCommandService.Stop("stop-" + current.projectId(),
                current.projectId(), current.version()));
        assertThat(activities.advance(project.projectId())).isEqualTo("STOP_REQUESTED");
        assertThat(jdbc.queryForObject("select status from project_step_attempt where run_id=?",
                String.class, child)).isEqualTo("STARTED");
        assertThat(activities.advance(project.projectId())).isEqualTo("STOP_REQUESTED");
        assertThat(activities.advance(project.projectId())).isEqualTo("STOPPED");
        assertThat(gateway.cancellations).containsExactly(child, child);
    }

    @Test void unresolvedChildStopCannotUseBoundedContinuation() {
        var project = create(ProjectStore.Mode.HUMAN);
        var gateway = new FakeGateway();
        var activities = activities(gateway, false);
        var spec = commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "spec-" + project.projectId(), project.projectId(), project.version(),
                ReviewRequest.Gate.SPEC, project.specSha256(), ReviewVerdict.Decision.APPROVE, null));
        commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "plan-" + project.projectId(), project.projectId(), spec.version(),
                ReviewRequest.Gate.PLAN, spec.planSha256(), ReviewVerdict.Decision.APPROVE, null));
        activities.advance(project.projectId());
        String child = attempt(project.projectId(), "first", 1);
        activities.advance(project.projectId());
        var current = projects.detail(project.projectId());
        commands.stop(new ProjectCommandService.Stop("stop-" + current.projectId(),
                current.projectId(), current.version()));
        assertThat(activities.fail(project.projectId(), "STOP_CHILD_OUTCOME_UNKNOWN"))
                .isEqualTo("NEEDS_OPERATOR");
        var unresolved = projects.detail(project.projectId());
        assertThatThrownBy(() -> commands.continueBounded(new ProjectCommandService.Continuation(
                "continue-" + unresolved.projectId(), unresolved.projectId(),
                unresolved.version(), "Investigate the child", 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> commands.reviseSpec(new ProjectCommandService.SpecRevision(
                "revise-" + unresolved.projectId(), unresolved.projectId(),
                unresolved.version(), "# New spec while child is unresolved\n")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(projects.detail(project.projectId()).status()).isEqualTo("NEEDS_OPERATOR");
        assertThat(jdbc.queryForObject("select status from project_step_attempt where run_id=?",
                String.class, child)).isEqualTo("STARTED");
    }

    @Test void unknownChildOutcomeCannotBeClearedByDocumentRevision() {
        var project = create(ProjectStore.Mode.HUMAN);
        var gateway = new FakeGateway();
        var activities = activities(gateway, false);
        var spec = commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "spec-" + project.projectId(), project.projectId(), project.version(),
                ReviewRequest.Gate.SPEC, project.specSha256(), ReviewVerdict.Decision.APPROVE, null));
        commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "plan-" + project.projectId(), project.projectId(), spec.version(),
                ReviewRequest.Gate.PLAN, spec.planSha256(), ReviewVerdict.Decision.APPROVE, null));
        activities.advance(project.projectId());
        String child = attempt(project.projectId(), "first", 1);
        activities.advance(project.projectId());
        assertThat(activities.fail(project.projectId(), "CHILD_OUTCOME_UNKNOWN"))
                .isEqualTo("NEEDS_OPERATOR");
        var unresolved = projects.detail(project.projectId());
        assertThatThrownBy(() -> commands.reviseSpec(new ProjectCommandService.SpecRevision(
                "revise-" + unresolved.projectId(), unresolved.projectId(),
                unresolved.version(), "# New spec\n")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Active Project child");
        assertThat(jdbc.queryForObject("select status from project_step_attempt where run_id=?",
                String.class, child)).isEqualTo("STARTED");
    }

    private String finishChild(FakeGateway gateway, String runId, String path, String content, String operation) {
        String seed = jdbc.queryForObject("select seed_sha256 from project_step_attempt where run_id=?",
                String.class, runId);
        var files = workspaces.files(runId, new SnapshotRef(seed));
        String old = files.get(path);
        SnapshotRef candidate = workspaces.write(new WriteRequest(runId, "write-" + UUID.randomUUID(),
                new SnapshotRef(seed), path, old == null ? "absent" : SnapshotHasher.content(old), content));
        String checkId = "check-" + UUID.randomUUID();
        jdbc.update("insert into runner_invocation(invocation_id,run_id,input_sha256,snapshot_sha256," +
                        "operation,image_id,deadline_at,container_name,status,uncertain,result_json) " +
                        "values (?,?,?,?,?,?,now()+interval '1 minute',?,'SUCCEEDED',false,?::jsonb)",
                checkId, runId, "a".repeat(64), candidate.sha256(), operation,
                "sha256:" + "b".repeat(64), "container-" + checkId,
                json.writeValueAsString(Map.of("exitCode", 0, "uncertain", false, "status", "SUCCEEDED")));
        reviews.packageReview(runId, candidate, "Submitted " + path);
        gateway.ready(runId, candidate.sha256());
        return candidate.sha256();
    }

    private String attempt(String projectId, String stepId, int number) {
        return jdbc.queryForObject("select run_id from project_step_attempt where project_id=? " +
                "and step_id=? and attempt=?", String.class, projectId, stepId, number);
    }

    private String accepted(String projectId) {
        return jdbc.queryForObject("select accepted_sha256 from project_record where project_id=?",
                String.class, projectId);
    }

    private static final class FakeGateway implements WorkflowGateway {
        private final Map<String,WorkflowDescription> states = new HashMap<>();
        private final java.util.ArrayList<String> starts = new java.util.ArrayList<>();
        private final java.util.ArrayList<String> cancellations = new java.util.ArrayList<>();
        private final java.util.ArrayList<String> resumptions = new java.util.ArrayList<>();
        private boolean rejectNextCancel;
        @Override public StartReceipt start(RunSpec spec) {
            var existing = states.get(spec.runId());
            if (existing != null) return new StartReceipt(StartOutcome.ALREADY_EXISTS, existing.inputSha256());
            starts.add(spec.runId());
            states.put(spec.runId(), new WorkflowDescription(spec.runId(), spec.inputSha256(),
                    1, "RUNNING", spec.seedSnapshotSha256(), null));
            return new StartReceipt(StartOutcome.STARTED, spec.inputSha256());
        }
        void ready(String runId, String snapshot) {
            var previous = states.get(runId);
            states.put(runId, new WorkflowDescription(runId, previous.inputSha256(),
                    2, "READY_FOR_REVIEW", snapshot, null));
        }
        void paused(String runId) {
            var previous = states.get(runId);
            states.put(runId, new WorkflowDescription(runId, previous.inputSha256(),
                    previous.version() + 1, "PAUSED", previous.snapshotSha256(), null));
        }
        @Override public WorkflowDescription describe(String runId) { return states.get(runId); }
        @Override public com.brianmehrman.harness.execution.CommandResult cancel(String runId,
                com.brianmehrman.harness.execution.CancelCommand command) {
            cancellations.add(runId);
            if (rejectNextCancel) {
                rejectNextCancel = false;
                return new com.brianmehrman.harness.execution.CommandResult(runId,
                        command.commandId(), "REJECTED_VERSION");
            }
            var previous = states.get(runId);
            states.put(runId, new WorkflowDescription(runId, previous.inputSha256(),
                    previous.version() + 1, "CANCELLED", previous.snapshotSha256(), null));
            return new com.brianmehrman.harness.execution.CommandResult(runId, command.commandId(), "APPLIED");
        }
        @Override public com.brianmehrman.harness.execution.CommandResult resume(String runId,
                ResumeCommand command) {
            resumptions.add(runId);
            var previous = states.get(runId);
            states.put(runId, new WorkflowDescription(runId, previous.inputSha256(),
                    previous.version() + 1, "RUNNING", previous.snapshotSha256(), null));
            return new com.brianmehrman.harness.execution.CommandResult(runId, command.commandId(), "APPLIED");
        }
    }
}
