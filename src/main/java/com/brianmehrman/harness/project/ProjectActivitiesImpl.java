package com.brianmehrman.harness.project;

import com.brianmehrman.harness.execution.CancelCommand;
import com.brianmehrman.harness.execution.RunSpec;
import com.brianmehrman.harness.execution.RunStatus;
import com.brianmehrman.harness.execution.CommandResult;
import com.brianmehrman.harness.execution.ResumeCommand;
import com.brianmehrman.harness.execution.StopCommand;
import com.brianmehrman.harness.runs.BlobStore;
import com.brianmehrman.harness.runs.ReviewArtifactService;
import com.brianmehrman.harness.runs.WorkflowGateway;
import com.brianmehrman.harness.workspace.SnapshotHasher;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Idempotent host effects for one parent tick. No provider or Temporal call spans a DB transaction. */
@Component
@Profile("worker")
public class ProjectActivitiesImpl implements ProjectActivities {
    private record Attempt(String runId, String status, int number, String candidateSha256) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ProjectStore projects;
    private final ProjectCommandService commands;
    private final ProjectStepIntake intake;
    private final ProjectReviewer reviewer;
    private final WorkflowGateway gateway;
    private final ReviewArtifactService reviews;
    private final BlobStore blobs;
    private final JsonMapper json = JsonMapper.builder().build();
    private final ProjectPlanCodec plans = new ProjectPlanCodec();

    public ProjectActivitiesImpl(JdbcTemplate jdbc, PlatformTransactionManager manager,
            ProjectStore projects, ProjectCommandService commands, ProjectStepIntake intake,
            ProjectReviewer reviewer, WorkflowGateway gateway, ReviewArtifactService reviews,
            BlobStore blobs) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(manager));
        this.transactions.setTimeout(20);
        this.projects = Objects.requireNonNull(projects);
        this.commands = Objects.requireNonNull(commands);
        this.intake = Objects.requireNonNull(intake);
        this.reviewer = Objects.requireNonNull(reviewer);
        this.gateway = Objects.requireNonNull(gateway);
        this.reviews = Objects.requireNonNull(reviews);
        this.blobs = Objects.requireNonNull(blobs);
    }

    @Override public String advance(String projectId) {
        ProjectStore.Detail project = projects.detail(projectId);
        return switch (project.status()) {
            case "WAITING_FOR_SPEC_REVIEW" -> documentGate(project, ReviewRequest.Gate.SPEC);
            case "WAITING_FOR_PLAN_REVIEW" -> documentGate(project, ReviewRequest.Gate.PLAN);
            case "READY_TO_EXECUTE", "RUNNING", "RESUME_REQUESTED", "AWAITING_HUMAN_STEP_REVIEW" ->
                    execute(project);
            case "PAUSED" -> paused(project);
            case "STOP_REQUESTED" -> stop(project);
            case "READY_FOR_REVIEW", "NEEDS_OPERATOR", "STOPPED" -> project.status();
            default -> project.status();
        };
    }

    @Override public String fail(String projectId, String reason) {
        if ("STOP_REQUESTED".equals(projects.detail(projectId).status())) {
            return transactions.execute(tx -> {
                lock(projectId);
                if ("STOP_REQUESTED".equals(projects.detail(projectId).status())) {
                    jdbc.update("update project_projection set status='NEEDS_OPERATOR'," +
                            "needs_operator_reason=?,updated_at=now() where project_id=?",
                            reason, projectId);
                    jdbc.update("update project_record set version=version+1,updated_at=now() " +
                            "where project_id=?", projectId);
                    event(projectId, "PROJECT_NEEDS_OPERATOR",
                            Map.of("reason", reason));
                }
                return projects.detail(projectId).status();
            });
        }
        return hardStop(projectId, reason);
    }

    private String documentGate(ProjectStore.Detail project, ReviewRequest.Gate gate) {
        if (project.mode() == ProjectStore.Mode.HUMAN) return project.status();
        String spec = document("project_spec_version", project.projectId(), project.specVersion());
        ReviewRequest request = gate == ReviewRequest.Gate.SPEC
                ? ReviewRequest.spec(project.projectId(), project.goal(), spec)
                : ReviewRequest.plan(project.projectId(), project.goal(), spec,
                        document("project_plan_version", project.projectId(), project.planVersion()));
        ProjectReviewer.Result result = reviewer.review(request, project.terms().reviewer());
        if (result.status() == ProjectReviewer.Status.PENDING) return "REVIEW_PENDING";
        if (result.status() == ProjectReviewer.Status.NEEDS_OPERATOR)
            return hardStop(project.projectId(), result.reason());
        try { return commands.applyReviewerVerdict(request, result.verdict()).status(); }
        catch (IllegalArgumentException stale) {
            String status = projects.detail(project.projectId()).status();
            if ("STOP_REQUESTED".equals(status)) return status;
            throw stale;
        }
    }

    private String execute(ProjectStore.Detail project) {
        String planJson = document("project_plan_version", project.projectId(), project.planVersion());
        ProjectPlan plan = plans.decode(planJson);
        for (var step : plan.steps()) {
            Attempt latest = latest(project.projectId(), project.planVersion(), step.id());
            if (latest == null) {
                String accepted = accepted(project.projectId());
                intake.prepare(project.projectId(), project.planVersion(), step.id(), 1, accepted);
                return "RUNNING";
            }
            switch (latest.status()) {
                case "APPROVED" -> { continue; }
                case "PREPARED", "STARTING" -> { return start(project, latest); }
                case "STARTED", "STOPPING" -> { return inspect(project, planJson, step, latest); }
                case "AWAITING_HUMAN_REVIEW" -> { return "AWAITING_HUMAN_STEP_REVIEW"; }
                case "REVISE" -> {
                    if (latest.number() >= 3 && latest.number() + 1 > authorizedThrough(
                            project.projectId(), project.planVersion(), step.id()))
                        return hardStop(project.projectId(), "THREE_REJECTED_ATTEMPTS");
                    intake.prepare(project.projectId(), project.planVersion(), step.id(),
                            latest.number() + 1, latest.candidateSha256());
                    return "RUNNING";
                }
                default -> { return hardStop(project.projectId(), "UNKNOWN_CHILD_STATE"); }
            }
        }
        return finish(project.projectId());
    }

    private String start(ProjectStore.Detail project, Attempt attempt) {
        boolean mayStart = transactions.execute(tx -> {
            lock(project.projectId());
            String current = projects.detail(project.projectId()).status();
            if ("STOP_REQUESTED".equals(current)) return false;
            if (!List.of("RUNNING", "READY_TO_EXECUTE").contains(current)) return false;
            jdbc.update("update project_step_attempt set status='STARTING',updated_at=now() " +
                    "where run_id=? and status='PREPARED'", attempt.runId());
            return true;
        });
        if (!mayStart) return projects.detail(project.projectId()).status();
        String specJson = jdbc.queryForObject("select spec_json::text from run_request where run_id=?",
                String.class, attempt.runId());
        RunSpec spec = json.readValue(specJson, RunSpec.class);
        WorkflowGateway.StartReceipt receipt = gateway.start(spec);
        if (receipt == null || !spec.inputSha256().equals(receipt.inputSha256()))
            return hardStop(project.projectId(), "CHILD_START_IDENTITY_CONFLICT");
        // A confirmation from Temporal precedes the outbox acknowledgement.
        return transactions.execute(tx -> {
            lock(project.projectId());
            jdbc.update("update run_command set delivered_at=coalesce(delivered_at,now())," +
                    "outcome_json=coalesce(outcome_json,?::jsonb) where command_id=? and run_id=?",
                    json.writeValueAsString(receipt), spec.commandId(), attempt.runId());
            int changed = jdbc.update("update project_step_attempt set status='STARTED',updated_at=now() " +
                    "where project_id=? and run_id=? and status='STARTING'",
                    project.projectId(), attempt.runId());
            if (changed == 1) event(project.projectId(), "DEVELOPER_CHILD_STARTED",
                    Map.of("runId", attempt.runId(), "inputSha256", spec.inputSha256()));
            return projects.detail(project.projectId()).status();
        });
    }

    private String inspect(ProjectStore.Detail project, String planJson,
            ProjectPlan.Step step, Attempt attempt) {
        WorkflowGateway.WorkflowDescription state = gateway.describe(attempt.runId());
        if (state == null) return hardStop(project.projectId(), "CHILD_OUTCOME_UNKNOWN");
        String expectedInput = jdbc.queryForObject("select input_sha256 from project_step_attempt " +
                "where run_id=?", String.class, attempt.runId());
        if (!expectedInput.equals(state.inputSha256()))
            return hardStop(project.projectId(), "CHILD_IDENTITY_CONFLICT");
        if ("PAUSED".equals(state.status())) return markPaused(project.projectId(), attempt.runId());
        if (state.status().startsWith("WORKFLOW_EXECUTION_STATUS_") &&
                !"WORKFLOW_EXECUTION_STATUS_RUNNING".equals(state.status()))
            return hardStop(project.projectId(), "CHILD_VIEW_UNAVAILABLE");
        if (!RunStatus.isTerminal(state.status())) return "RUNNING";
        if (!"READY_FOR_REVIEW".equals(state.status()))
            return hardStop(project.projectId(), "CHILD_" + state.status());
        if (project.mode() == ProjectStore.Mode.HUMAN) return awaitHumanStep(project, attempt, state);
        return reviewStep(project, planJson, step, attempt, state);
    }

    private String reviewStep(ProjectStore.Detail project, String planJson,
            ProjectPlan.Step step, Attempt attempt, WorkflowGateway.WorkflowDescription state) {
        var artifact = jdbc.queryForMap("select review_blob_id,final_sha256 from repository_work_item " +
                "where run_id=?", attempt.runId());
        String diffId = (String)artifact.get("review_blob_id");
        String candidate = (String)artifact.get("final_sha256");
        if (diffId == null || candidate == null || !candidate.equals(state.snapshotSha256()))
            return hardStop(project.projectId(), "CHILD_CANDIDATE_UNVERIFIED");
        String diff = new String(blobs.get(diffId), StandardCharsets.UTF_8);
        if (diff.length() > 131_072) return hardStop(project.projectId(), "REVIEW_DIFF_TOO_LARGE");
        var check = reviews.checks(attempt.runId()).stream().filter(receipt ->
                step.requiredCheck().name().equals(receipt.operation()) &&
                candidate.equals(receipt.snapshotSha256()) && "SUCCEEDED".equals(receipt.status()) &&
                Integer.valueOf(0).equals(receipt.exitCode()) && !receipt.uncertain())
                .findFirst().orElse(null);
        if (check == null) return hardStop(project.projectId(), "FINAL_CHECK_MISSING");
        String checkJson = json.writeValueAsString(check);
        String spec = document("project_spec_version", project.projectId(), project.specVersion());
        String executionId = json.readValue(jdbc.queryForObject("select spec_json::text from run_request " +
                "where run_id=?", String.class, attempt.runId()), RunSpec.class)
                .projectStepTerms().executionId();
        ReviewRequest request = ReviewRequest.step(project.projectId(), executionId, spec, planJson,
                step.id(), attempt.number(), candidate, List.of(
                        new ReviewRequest.Evidence(ReviewRequest.EvidenceKind.DIFF, diffId, diff),
                        new ReviewRequest.Evidence(ReviewRequest.EvidenceKind.CHECK,
                                SnapshotHasher.content(checkJson), checkJson)));
        ProjectReviewer.Result result = reviewer.review(request, project.terms().reviewer());
        if (result.status() == ProjectReviewer.Status.PENDING) return "REVIEW_PENDING";
        if (result.status() == ProjectReviewer.Status.NEEDS_OPERATOR)
            return hardStop(project.projectId(), result.reason());
        return recordStepDecision(project, attempt, check.invocationId(), diffId, candidate,
                result.invocationId(), result.verdict());
    }

    private String awaitHumanStep(ProjectStore.Detail project, Attempt attempt,
            WorkflowGateway.WorkflowDescription state) {
        var artifact = jdbc.queryForMap("select review_blob_id,final_sha256 from repository_work_item " +
                "where run_id=?", attempt.runId());
        if (artifact.get("review_blob_id") == null ||
                !state.snapshotSha256().equals(artifact.get("final_sha256")))
            return hardStop(project.projectId(), "CHILD_CANDIDATE_UNVERIFIED");
        String required = json.readValue(jdbc.queryForObject("select spec_json::text from run_request " +
                "where run_id=?", String.class, attempt.runId()), RunSpec.class)
                .projectStepTerms().requiredCheck();
        var check = reviews.checks(attempt.runId()).stream().filter(receipt ->
                required.equals(receipt.operation()) &&
                state.snapshotSha256().equals(receipt.snapshotSha256()) &&
                "SUCCEEDED".equals(receipt.status()) && Integer.valueOf(0).equals(receipt.exitCode()) &&
                !receipt.uncertain()).findFirst().orElse(null);
        if (check == null) return hardStop(project.projectId(), "FINAL_CHECK_MISSING");
        return transactions.execute(tx -> {
            lock(project.projectId());
            if ("STOP_REQUESTED".equals(projects.detail(project.projectId()).status()))
                return "STOP_REQUESTED";
            int changed = jdbc.update("update project_step_attempt set status='AWAITING_HUMAN_REVIEW'," +
                    "candidate_sha256=?,diff_blob_id=(select review_blob_id from repository_work_item where run_id=?)," +
                    "check_invocation_id=?,updated_at=now() where run_id=? and status='STARTED'",
                    state.snapshotSha256(), attempt.runId(), check.invocationId(), attempt.runId());
            if (changed == 1) {
                jdbc.update("update project_projection set status='AWAITING_HUMAN_STEP_REVIEW'," +
                        "updated_at=now() where project_id=?", project.projectId());
                jdbc.update("update project_record set version=version+1,updated_at=now() " +
                        "where project_id=?", project.projectId());
                event(project.projectId(), "HUMAN_STEP_REVIEW_REQUIRED", Map.of(
                        "runId", attempt.runId(), "candidateSha256", state.snapshotSha256()));
            }
            return "AWAITING_HUMAN_STEP_REVIEW";
        });
    }

    private String recordStepDecision(ProjectStore.Detail project, Attempt attempt, String checkId,
            String diffId, String candidate, String invocationId, ReviewVerdict verdict) {
        return transactions.execute(tx -> {
            lock(project.projectId());
            ProjectStore.Detail locked = projects.detail(project.projectId());
            if (!"RUNNING".equals(locked.status()) ||
                    locked.planVersion() != project.planVersion() ||
                    !locked.planSha256().equals(project.planSha256()) ||
                    !locked.specSha256().equals(project.specSha256()))
                return locked.status();
            Attempt current = latest(project.projectId(), project.planVersion(),
                    jdbc.queryForObject("select step_id from project_step_attempt where run_id=?",
                            String.class, attempt.runId()));
            if (!attempt.runId().equals(current.runId()) || !"STARTED".equals(current.status()))
                return projects.detail(project.projectId()).status();
            boolean approved = verdict.decision() == ReviewVerdict.Decision.APPROVE;
            jdbc.update("update project_step_attempt set status=?,candidate_sha256=?," +
                    "check_invocation_id=?,diff_blob_id=?,review_invocation_id=?,updated_at=now() " +
                    "where run_id=?", approved ? "APPROVED" : "REVISE", candidate,
                    checkId, diffId, invocationId, attempt.runId());
            if (approved) jdbc.update("update project_record set accepted_sha256=?," +
                    "version=version+1,updated_at=now() where project_id=?", candidate, project.projectId());
            else jdbc.update("update project_record set version=version+1,updated_at=now() where project_id=?",
                    project.projectId());
            String stepId = jdbc.queryForObject("select step_id from project_step_attempt where run_id=?",
                    String.class, attempt.runId());
            String next = !approved && attempt.number() + 1 > authorizedThrough(
                    project.projectId(), project.planVersion(), stepId) ? "NEEDS_OPERATOR" : "RUNNING";
            jdbc.update("update project_projection set status=?,needs_operator_reason=?,updated_at=now() " +
                    "where project_id=?", next, "NEEDS_OPERATOR".equals(next)
                    ? "THREE_REJECTED_ATTEMPTS" : null, project.projectId());
            event(project.projectId(), "DEVELOPER_STEP_REVIEWED", Map.of("runId", attempt.runId(),
                    "candidateSha256", candidate, "diffBlobId", diffId,
                    "checkInvocationId", checkId, "reviewInvocationId", invocationId,
                    "decision", verdict.decision().name(), "findings", verdict.findings()));
            return next;
        });
    }

    private String stop(ProjectStore.Detail project) {
        var active = jdbc.query("select run_id,status,(updated_at<now()-interval '10 minutes') " +
                        "from project_step_attempt where project_id=? " +
                        "and status in ('PREPARED','STARTING','STARTED','STOPPING') " +
                        "order by created_at desc limit 1",
                (rs,n) -> new Object[]{rs.getString(1),rs.getString(2),rs.getBoolean(3)}, project.projectId());
        if (active.isEmpty() || "PREPARED".equals(active.getFirst()[1])) return finishStop(project.projectId());
        String runId = (String)active.getFirst()[0];
        WorkflowGateway.WorkflowDescription state = gateway.describe(runId);
        if (state == null) {
            if ("STARTING".equals(active.getFirst()[1]) && !(Boolean)active.getFirst()[2])
                return "STOP_REQUESTED"; // The start call may still be in flight.
            return fail(project.projectId(), "STOP_CHILD_OUTCOME_UNKNOWN");
        }
        if (state.status().startsWith("WORKFLOW_EXECUTION_STATUS_") &&
                !"WORKFLOW_EXECUTION_STATUS_RUNNING".equals(state.status()))
            return fail(project.projectId(), "STOP_CHILD_VIEW_UNAVAILABLE");
        if (RunStatus.isTerminal(state.status())) return finishStop(project.projectId());
        if (!"STOPPING".equals(active.getFirst()[1])) {
            String commandId = "project-stop-" + project.projectId() + "-" + state.version();
            CommandResult result = "PAUSED".equals(state.status())
                    ? gateway.stop(runId, new StopCommand(commandId, state.version()))
                    : gateway.cancel(runId, new CancelCommand(commandId, state.version()));
            if (result == null || !runId.equals(result.runId()) ||
                    !commandId.equals(result.commandId()))
                throw new IllegalStateException("Child stop identity mismatch");
            if (!"APPLIED".equals(result.deliveryStatus())) return "STOP_REQUESTED";
            jdbc.update("update project_step_attempt set status='STOPPING',updated_at=now() " +
                    "where run_id=? and status in ('STARTING','STARTED')", runId);
        }
        return "STOP_REQUESTED";
    }

    private String markPaused(String projectId, String runId) {
        return transactions.execute(tx -> {
            lock(projectId);
            String state = projects.detail(projectId).status();
            if ("STOP_REQUESTED".equals(state)) return state;
            if (!"PAUSED".equals(state)) {
                jdbc.update("update project_projection set status='PAUSED',updated_at=now() " +
                        "where project_id=?", projectId);
                jdbc.update("update project_record set version=version+1,updated_at=now() " +
                        "where project_id=?", projectId);
                event(projectId, "DEVELOPER_CHILD_PAUSED", Map.of("runId", runId));
            }
            return "PAUSED";
        });
    }

    private String paused(ProjectStore.Detail project) {
        var pending = jdbc.query("select command_id,payload_json::text from project_command " +
                        "where project_id=? and kind='CHILD_RESUME' and delivered_at is null " +
                        "order by accepted_at,command_id limit 1",
                (rs,n) -> new String[]{rs.getString(1),rs.getString(2)}, project.projectId());
        if (pending.isEmpty()) return "PAUSED";
        String commandId = pending.getFirst()[0];
        var payload = json.readTree(pending.getFirst()[1]);
        var command = payload.path("command");
        var request = new ProjectCommandService.ChildResume(payload.path("projectId").asText(),
                payload.path("expectedProjectVersion").asLong(), payload.path("runId").asText(),
                new ResumeCommand(command.path("commandId").asText(),
                        command.path("expectedVersion").asLong(), command.path("extraTurns").asInt(),
                        command.path("extraToolCalls").asInt(), command.path("extraMinutes").asInt(),
                        command.path("hint").isTextual() ? command.path("hint").asText() : null,
                        command.path("extraCostMicros").asLong(0)));
        CommandResult result;
        try {
            result = gateway.resume(request.runId(), request.command());
        } catch (RuntimeException uncertain) {
            return hardStop(project.projectId(), "CHILD_RESUME_OUTCOME_UNKNOWN");
        }
        if (result == null || !request.runId().equals(result.runId()) ||
                !commandId.equals(result.commandId()))
            return hardStop(project.projectId(), "CHILD_RESUME_IDENTITY_CONFLICT");
        if (!"APPLIED".equals(result.deliveryStatus()))
            return hardStop(project.projectId(), "CHILD_RESUME_" + result.deliveryStatus());
        return transactions.execute(tx -> {
            lock(project.projectId());
            if ("STOP_REQUESTED".equals(projects.detail(project.projectId()).status()))
                return "STOP_REQUESTED";
            jdbc.update("update project_command set delivered_at=now(),outcome_json=?::jsonb " +
                    "where command_id=? and delivered_at is null",
                    json.writeValueAsString(result), commandId);
            jdbc.update("update project_projection set status='RUNNING',updated_at=now() " +
                    "where project_id=? and status='PAUSED'", project.projectId());
            jdbc.update("update project_record set version=version+1,updated_at=now() " +
                    "where project_id=?", project.projectId());
            event(project.projectId(), "DEVELOPER_CHILD_RESUMED", Map.of("runId", request.runId(),
                    "commandId", commandId));
            return "RUNNING";
        });
    }

    private String finishStop(String projectId) {
        return transactions.execute(tx -> {
            lock(projectId);
            jdbc.update("update project_projection set status='STOPPED',updated_at=now() " +
                    "where project_id=? and status='STOP_REQUESTED'", projectId);
            event(projectId, "PROJECT_STOPPED", Map.of("projectId", projectId));
            return "STOPPED";
        });
    }

    private String finish(String projectId) {
        return transactions.execute(tx -> {
            lock(projectId);
            String current = projects.detail(projectId).status();
            if ("STOP_REQUESTED".equals(current)) return current;
            if (!"READY_FOR_REVIEW".equals(current)) {
                jdbc.update("update project_projection set status='READY_FOR_REVIEW'," +
                        "updated_at=now() where project_id=?", projectId);
                jdbc.update("update project_record set version=version+1,updated_at=now() " +
                        "where project_id=?", projectId);
                event(projectId, "PROJECT_READY_FOR_REVIEW", Map.of("acceptedSha256", accepted(projectId)));
            }
            return "READY_FOR_REVIEW";
        });
    }

    private String hardStop(String projectId, String reason) {
        return transactions.execute(tx -> {
            lock(projectId);
            String current = projects.detail(projectId).status();
            if ("STOP_REQUESTED".equals(current)) return current;
            if (!"NEEDS_OPERATOR".equals(current)) {
                jdbc.update("update project_projection set status='NEEDS_OPERATOR'," +
                        "needs_operator_reason=?,updated_at=now() where project_id=?", reason, projectId);
                jdbc.update("update project_record set version=version+1,updated_at=now() " +
                        "where project_id=?", projectId);
                event(projectId, "PROJECT_NEEDS_OPERATOR", Map.of("reason", reason));
            }
            return "NEEDS_OPERATOR";
        });
    }

    private Attempt latest(String projectId, int planVersion, String stepId) {
        var rows = jdbc.query("select run_id,status,attempt,candidate_sha256 from project_step_attempt " +
                        "where project_id=? and plan_version=? and step_id=? order by attempt desc limit 1",
                (rs,n) -> new Attempt(rs.getString(1),rs.getString(2),rs.getInt(3),rs.getString(4)),
                projectId, planVersion, stepId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private String document(String table, String projectId, int version) {
        if (!List.of("project_spec_version", "project_plan_version").contains(table))
            throw new IllegalArgumentException("Unknown Project document table");
        return jdbc.queryForObject("select " + (table.equals("project_spec_version") ? "content" : "canonical_json") +
                " from " + table + " where project_id=? and version=?", String.class, projectId, version);
    }

    private String accepted(String projectId) {
        return jdbc.queryForObject("select accepted_sha256 from project_record where project_id=?",
                String.class, projectId);
    }

    private int authorizedThrough(String projectId, int planVersion, String stepId) {
        Integer result = jdbc.queryForObject("select coalesce(max((payload_json->>'throughAttempt')::integer),3) " +
                "from project_event where project_id=? and type='CONTINUATION_AUTHORIZED' " +
                "and payload_json->>'planVersion'=? and payload_json->>'stepId'=?",
                Integer.class, projectId, Integer.toString(planVersion), stepId);
        return result == null ? 3 : result;
    }

    private void lock(String projectId) {
        jdbc.queryForObject("select version from project_record where project_id=? for update",
                Long.class, projectId);
    }

    private void event(String projectId, String type, Map<String, ?> payload) {
        long sequence = jdbc.queryForObject("select last_sequence from project_projection " +
                "where project_id=? for update", Long.class, projectId) + 1;
        jdbc.update("insert into project_event(project_id,sequence,event_id,type,payload_json) " +
                "values (?,?,?,?,?::jsonb)", projectId, sequence, projectId + ":" + sequence,
                type, json.writeValueAsString(payload));
        jdbc.update("update project_projection set last_sequence=?,updated_at=now() where project_id=?",
                sequence, projectId);
    }
}
