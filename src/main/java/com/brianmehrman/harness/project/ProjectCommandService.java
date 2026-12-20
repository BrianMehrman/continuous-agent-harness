package com.brianmehrman.harness.project;

import com.brianmehrman.harness.workspace.SnapshotHasher;
import com.brianmehrman.harness.execution.ResumeCommand;
import com.brianmehrman.harness.execution.RunSpec;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Exact-digest document gates; commands and resulting Project state commit together. */
@Service
public class ProjectCommandService {
    public record DocumentDecision(String commandId, String projectId, long expectedVersion,
            ReviewRequest.Gate gate, String digest, ReviewVerdict.Decision decision, String reason) {
        public DocumentDecision {
            if (commandId == null || commandId.isBlank() || projectId == null || projectId.isBlank() ||
                    expectedVersion < 1 || gate == null || gate == ReviewRequest.Gate.STEP ||
                    digest == null || !digest.matches("[0-9a-f]{64}") || decision == null ||
                    decision == ReviewVerdict.Decision.REVISE &&
                    (reason == null || reason.isBlank() || reason.length() > 4000))
                throw new IllegalArgumentException("Invalid document decision");
        }
    }

    public record Stop(String commandId, String projectId, long expectedVersion) {
        public Stop { basic(commandId, projectId, expectedVersion); }
    }

    public record Freeze(String commandId, String projectId, long expectedVersion,
            ProjectStore.ProjectTerms terms) {
        public Freeze {
            basic(commandId, projectId, expectedVersion);
            Objects.requireNonNull(terms);
        }
    }

    public record SpecRevision(String commandId, String projectId, long expectedVersion,
            String markdown) {
        public SpecRevision {
            basic(commandId, projectId, expectedVersion);
            if (markdown == null || markdown.isBlank() || markdown.length() > 16_000)
                throw new IllegalArgumentException("Invalid Project spec revision");
        }
    }

    public record PlanRevision(String commandId, String projectId, long expectedVersion,
            ProjectPlan plan) {
        public PlanRevision {
            basic(commandId, projectId, expectedVersion);
            Objects.requireNonNull(plan);
            if (!projectId.equals(plan.projectId()))
                throw new IllegalArgumentException("Plan belongs to another Project");
        }
    }

    public record StepDecision(String commandId, String projectId, long expectedVersion,
            int planVersion, String stepId, int attempt, String candidateSha256,
            ReviewVerdict.Decision decision, String reason) {
        public StepDecision {
            basic(commandId, projectId, expectedVersion);
            if (planVersion < 1 || stepId == null || stepId.isBlank() || attempt < 1 ||
                    candidateSha256 == null || !candidateSha256.matches("[0-9a-f]{64}") ||
                    decision == null || decision == ReviewVerdict.Decision.REVISE &&
                    (reason == null || reason.isBlank() || reason.length() > 4000))
                throw new IllegalArgumentException("Invalid human step decision");
        }
    }

    public record ChildResume(String projectId, long expectedProjectVersion,
            String runId, ResumeCommand command) {
        public ChildResume {
            if (projectId == null || projectId.isBlank() || expectedProjectVersion < 1 ||
                    runId == null || runId.isBlank() || command == null)
                throw new IllegalArgumentException("Invalid Project child resume");
        }
    }

    public record Continuation(String commandId, String projectId, long expectedVersion,
            String guidance, int maxAttempts) {
        public Continuation {
            basic(commandId, projectId, expectedVersion);
            if (guidance == null || guidance.isBlank() || guidance.length() > 4000 ||
                    maxAttempts < 1 || maxAttempts > 3)
                throw new IllegalArgumentException("Invalid bounded continuation");
        }
    }

    private record AgentGate(ReviewRequest request, ReviewVerdict verdict) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ProjectStore store;
    private final ObjectProvider<ProjectCommandDispatcher> dispatchers;
    private final JsonMapper json = JsonMapper.builder().build();
    private final ReviewVerdictCodec verdicts = new ReviewVerdictCodec();

    public ProjectCommandService(JdbcTemplate jdbc, PlatformTransactionManager manager,
            ProjectStore store, ObjectProvider<ProjectCommandDispatcher> dispatchers) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(manager));
        this.transactions.setTimeout(10);
        this.store = Objects.requireNonNull(store);
        this.dispatchers = Objects.requireNonNull(dispatchers);
    }

    public ProjectStore.Detail decideDocument(DocumentDecision command) {
        acceptDocument(command);
        return dispatchers.getObject().deliver(command.commandId());
    }

    public void acceptDocument(DocumentDecision command) {
        Objects.requireNonNull(command);
        String payload = json.writeValueAsString(command);
        String inputSha = SnapshotHasher.content("project-command-v1\n" + payload);
        transactions.execute(tx -> {
            lock(command.projectId());
            if (existing(command.commandId(), inputSha)) return null;
            ProjectStore.Detail current = store.detail(command.projectId());
            if (current.mode() != ProjectStore.Mode.HUMAN)
                throw new IllegalArgumentException("Human decision requires HUMAN mode");
            if (current.version() != command.expectedVersion())
                throw new IllegalArgumentException("Stale Project version");
            validateGate(current, command.gate(), command.digest());
            insert(command.commandId(), command.projectId(), "HUMAN_" + command.gate().name(),
                    command.expectedVersion(), inputSha, payload);
            return null;
        });
    }

    public ProjectStore.Detail applyReviewerVerdict(ReviewRequest request, ReviewVerdict verdict) {
        Objects.requireNonNull(request);
        Objects.requireNonNull(verdict);
        verdicts.decode(verdicts.encode(verdict), request);
        if (request.gate() == ReviewRequest.Gate.STEP)
            throw new IllegalArgumentException("Step verdict belongs to parent workflow");
        String commandId = "agent-" + request.inputSha256();
        String payload = json.writeValueAsString(new AgentGate(request, verdict));
        String inputSha = SnapshotHasher.content("project-agent-gate-v1\n" + payload);
        transactions.execute(tx -> {
            lock(request.projectId());
            if (existing(commandId, inputSha)) return null;
            recorded(request, verdict);
            ProjectStore.Detail current = store.detail(request.projectId());
            if (current.mode() != ProjectStore.Mode.AGENT)
                throw new IllegalArgumentException("Agent decision requires AGENT mode");
            String digest = request.gate() == ReviewRequest.Gate.SPEC
                    ? request.specSha256() : request.planSha256();
            validateGate(current, request.gate(), digest);
            insert(commandId, request.projectId(), "AGENT_" + request.gate().name(), current.version(),
                    inputSha, payload);
            return null;
        });
        return dispatchers.getObject().deliver(commandId);
    }

    public ProjectStore.Detail stop(Stop command) {
        acceptSimple(command.commandId(), command.projectId(), command.expectedVersion(),
                "STOP", json.writeValueAsString(command), false);
        return dispatchers.getObject().deliver(command.commandId());
    }

    public ProjectStore.Detail freeze(Freeze command) {
        store.validateTerms(command.terms());
        acceptSimple(command.commandId(), command.projectId(), command.expectedVersion(),
                "FREEZE", json.writeValueAsString(command), false);
        return dispatchers.getObject().deliver(command.commandId());
    }

    public ProjectStore.Detail reviseSpec(SpecRevision command) {
        acceptSimple(command.commandId(), command.projectId(), command.expectedVersion(),
                "REVISE_SPEC", json.writeValueAsString(command), false);
        return dispatchers.getObject().deliver(command.commandId());
    }

    public ProjectStore.Detail revisePlan(PlanRevision command) {
        new ProjectPlanCodec().encode(command.plan());
        acceptSimple(command.commandId(), command.projectId(), command.expectedVersion(),
                "REVISE_PLAN", json.writeValueAsString(command), false);
        return dispatchers.getObject().deliver(command.commandId());
    }

    public ProjectStore.Detail decideStep(StepDecision command) {
        acceptStep(command);
        return dispatchers.getObject().deliver(command.commandId());
    }

    /** Accepted here; the parent Activity delivers it to the child outside this transaction. */
    public ProjectStore.Detail resumeChild(ChildResume request) {
        Objects.requireNonNull(request);
        String payload = json.writeValueAsString(request);
        String inputSha = SnapshotHasher.content("project-command-v1\n" + payload);
        transactions.execute(tx -> {
            lock(request.projectId());
            if (existing(request.command().commandId(), inputSha)) return null;
            ProjectStore.Detail current = store.detail(request.projectId());
            if (!"PAUSED".equals(current.status()) ||
                    current.version() != request.expectedProjectVersion())
                throw new IllegalArgumentException("Project child resume is stale or ineligible");
            var runs = jdbc.queryForList("select run_id from project_step_attempt where project_id=? " +
                    "and run_id=? and status='STARTED'", String.class,
                    request.projectId(), request.runId());
            if (runs.size() != 1) throw new IllegalArgumentException("Project child is not active");
            RunSpec spec = json.readValue(jdbc.queryForObject("select spec_json::text from run_request " +
                    "where run_id=?", String.class, request.runId()), RunSpec.class);
            var policy = spec.policy();
            if (request.command().extraTurns() > policy.resumeTurns() ||
                    request.command().extraToolCalls() > policy.resumeToolCalls() ||
                    request.command().extraMinutes() > policy.resumeMinutes())
                throw new IllegalArgumentException("Resume exceeds the child policy");
            insert(request.command().commandId(), request.projectId(), "CHILD_RESUME",
                    request.expectedProjectVersion(), inputSha, payload);
            return null;
        });
        dispatchers.getObject().wake(request.projectId());
        return store.detail(request.projectId());
    }

    public void acceptStep(StepDecision command) {
        Objects.requireNonNull(command);
        String payload = json.writeValueAsString(command);
        String inputSha = SnapshotHasher.content("project-command-v1\n" + payload);
        transactions.execute(tx -> {
            lock(command.projectId());
            if (existing(command.commandId(), inputSha)) return null;
            ProjectStore.Detail current = store.detail(command.projectId());
            if (current.mode() != ProjectStore.Mode.HUMAN ||
                    !"AWAITING_HUMAN_STEP_REVIEW".equals(current.status()) ||
                    current.version() != command.expectedVersion() ||
                    current.planVersion() != command.planVersion())
                throw new IllegalArgumentException("Human step decision is stale or ineligible");
            var candidates = jdbc.queryForList("select candidate_sha256 from project_step_attempt " +
                    "where project_id=? and plan_version=? and step_id=? and attempt=? " +
                    "and status='AWAITING_HUMAN_REVIEW'", String.class, command.projectId(),
                    command.planVersion(), command.stepId(), command.attempt());
            if (candidates.size() != 1 || !command.candidateSha256().equals(candidates.getFirst()))
                throw new IllegalArgumentException("Human step candidate digest is stale");
            insert(command.commandId(), command.projectId(), "HUMAN_STEP",
                    command.expectedVersion(), inputSha, payload);
            return null;
        });
    }

    public ProjectStore.Detail continueBounded(Continuation command) {
        acceptSimple(command.commandId(), command.projectId(), command.expectedVersion(),
                "CONTINUE", json.writeValueAsString(command), true);
        return dispatchers.getObject().deliver(command.commandId());
    }

    private void acceptSimple(String commandId, String projectId, long version,
            String kind, String payload, boolean needsOperator) {
        String inputSha = SnapshotHasher.content("project-command-v1\n" + payload);
        transactions.execute(tx -> {
            lock(projectId);
            if (existing(commandId, inputSha)) return null;
            ProjectStore.Detail current = store.detail(projectId);
            if (current.version() != version || needsOperator &&
                    !"NEEDS_OPERATOR".equals(current.status()))
                throw new IllegalArgumentException("Project command is stale or ineligible");
            if ("FREEZE".equals(kind) && (current.frozen() || !current.planEligible()) ||
                    ("REVISE_SPEC".equals(kind) || "REVISE_PLAN".equals(kind)) &&
                    current.frozen() && !"NEEDS_OPERATOR".equals(current.status()))
                throw new IllegalArgumentException("Project document command is ineligible");
            if ("REVISE_SPEC".equals(kind) || "REVISE_PLAN".equals(kind))
                store.requireRevisionEligible(current);
            if ("REVISE_PLAN".equals(kind)) {
                PlanRevision revision = json.readValue(payload, PlanRevision.class);
                if (revision.plan().version() != current.planVersion() + 1 ||
                        !revision.plan().specSha256().equals(current.specSha256()))
                    throw new IllegalArgumentException("Plan version or spec digest is stale");
            }
            if ("CONTINUE".equals(kind)) requireRejectedAttemptStop(projectId);
            insert(commandId, projectId, kind, version, inputSha, payload);
            return null;
        });
    }

    ProjectStore.Detail deliverAccepted(String commandId) {
        return transactions.execute(tx -> {
            var ids = jdbc.query("select project_id from project_command where command_id=?",
                    (rs,n) -> rs.getString(1), commandId);
            if (ids.isEmpty()) throw new IllegalArgumentException("Unknown Project command");
            String projectId = ids.getFirst();
            lock(projectId);
            var rows = jdbc.query("select kind,expected_version,payload_json::text,outcome_json::text " +
                            "from project_command where command_id=? for update",
                    (rs,n) -> new Object[]{rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4)},
                    commandId);
            Object[] row = rows.getFirst();
            if (row[3] != null) return json.readValue((String)row[3], ProjectStore.Detail.class);
            ProjectStore.Detail current = store.detail(projectId);
            if (current.version() != (long)row[1])
                throw new IllegalArgumentException("Project command became stale before delivery");
            String kind = (String)row[0];
            String payload = (String)row[2];
            switch (kind) {
                case "FREEZE" -> {
                    Freeze freeze = json.readValue(payload, Freeze.class);
                    store.freezeTerms(projectId, current.version(), freeze.terms());
                }
                case "REVISE_SPEC" -> {
                    SpecRevision revision = json.readValue(payload, SpecRevision.class);
                    store.replaceSpec(projectId, current.version(), revision.markdown());
                }
                case "REVISE_PLAN" -> {
                    PlanRevision revision = json.readValue(payload, PlanRevision.class);
                    store.replacePlan(projectId, current.version(), revision.plan());
                }
                case "HUMAN_SPEC", "HUMAN_PLAN" -> {
                    DocumentDecision decision = json.readValue(payload, DocumentDecision.class);
                    if (current.mode() != ProjectStore.Mode.HUMAN)
                        throw new IllegalArgumentException("Wrong Project review mode");
                    apply(current, decision.gate(), decision.digest(), decision.decision());
                    var event = new java.util.LinkedHashMap<String,String>();
                    event.put("gate", decision.gate().name());
                    event.put("digest", decision.digest());
                    event.put("decision", decision.decision().name());
                    if (decision.reason() != null) event.put("reason", decision.reason());
                    appendEvent(projectId, "HUMAN_DOCUMENT_DECISION", event);
                }
                case "AGENT_SPEC", "AGENT_PLAN" -> {
                    AgentGate agent = json.readValue(payload, AgentGate.class);
                    recorded(agent.request(), agent.verdict());
                    if (current.mode() != ProjectStore.Mode.AGENT)
                        throw new IllegalArgumentException("Wrong Project review mode");
                    String digest = agent.request().gate() == ReviewRequest.Gate.SPEC
                            ? agent.request().specSha256() : agent.request().planSha256();
                    apply(current, agent.request().gate(), digest, agent.verdict().decision());
                    appendEvent(projectId, "AGENT_DOCUMENT_DECISION", Map.of(
                            "gate", agent.request().gate().name(), "digest", digest,
                            "decision", agent.verdict().decision().name(),
                            "requestSha256", agent.request().inputSha256()));
                }
                case "HUMAN_STEP" -> {
                    StepDecision decision = json.readValue(payload, StepDecision.class);
                    if (current.mode() != ProjectStore.Mode.HUMAN ||
                            !"AWAITING_HUMAN_STEP_REVIEW".equals(current.status()) ||
                            current.planVersion() != decision.planVersion())
                        throw new IllegalArgumentException("Human step decision became stale");
                    var candidates = jdbc.query("select run_id,candidate_sha256 from project_step_attempt " +
                                    "where project_id=? and plan_version=? and step_id=? and attempt=? " +
                                    "and status='AWAITING_HUMAN_REVIEW'",
                            (rs,n) -> new String[]{rs.getString(1),rs.getString(2)}, projectId,
                            decision.planVersion(), decision.stepId(), decision.attempt());
                    if (candidates.size() != 1 || !decision.candidateSha256().equals(candidates.getFirst()[1]))
                        throw new IllegalArgumentException("Human step candidate digest became stale");
                    boolean approved = decision.decision() == ReviewVerdict.Decision.APPROVE;
                    jdbc.update("update project_step_attempt set status=?,updated_at=now() " +
                            "where run_id=?", approved ? "APPROVED" : "REVISE", candidates.getFirst()[0]);
                    if (approved) jdbc.update("update project_record set accepted_sha256=?," +
                            "version=version+1,updated_at=now() where project_id=?",
                            decision.candidateSha256(), projectId);
                    else bump(projectId);
                    String next = !approved && decision.attempt() + 1 > authorizedThrough(
                            projectId, decision.planVersion(), decision.stepId()) ? "NEEDS_OPERATOR" : "RUNNING";
                    jdbc.update("update project_projection set status=?,needs_operator_reason=?," +
                            "updated_at=now() where project_id=?", next,
                            "NEEDS_OPERATOR".equals(next) ? "THREE_REJECTED_ATTEMPTS" : null, projectId);
                    var evidence = new java.util.LinkedHashMap<String,String>();
                    evidence.put("stepId", decision.stepId());
                    evidence.put("attempt", Integer.toString(decision.attempt()));
                    evidence.put("candidateSha256", decision.candidateSha256());
                    evidence.put("decision", decision.decision().name());
                    if (decision.reason() != null) evidence.put("reason", decision.reason());
                    appendEvent(projectId, "HUMAN_STEP_DECISION", evidence);
                }
                case "STOP" -> {
                    jdbc.update("update project_projection set status='STOP_REQUESTED',updated_at=now() " +
                            "where project_id=?", projectId);
                    bump(projectId);
                    appendEvent(projectId, "STOP_REQUESTED", Map.of("commandId", commandId));
                }
                case "CONTINUE" -> {
                    Continuation continuation = json.readValue(payload, Continuation.class);
                    if (!"NEEDS_OPERATOR".equals(current.status()))
                        throw new IllegalArgumentException("Project is not awaiting operator guidance");
                    requireRejectedAttemptStop(projectId);
                    var position = jdbc.queryForMap("select current_step_id,current_attempt from " +
                            "project_projection where project_id=?", projectId);
                    jdbc.update("update project_projection set status='RESUME_REQUESTED',updated_at=now() " +
                            "where project_id=?", projectId);
                    bump(projectId);
                    var authorization = new java.util.LinkedHashMap<String,String>();
                    authorization.put("commandId", commandId);
                    authorization.put("guidance", continuation.guidance());
                    authorization.put("maxAttempts", Integer.toString(continuation.maxAttempts()));
                    authorization.put("planVersion", Integer.toString(current.planVersion()));
                    if (position.get("current_step_id") != null && position.get("current_attempt") != null) {
                        authorization.put("stepId", (String)position.get("current_step_id"));
                        authorization.put("throughAttempt", Integer.toString(
                                ((Number)position.get("current_attempt")).intValue() + continuation.maxAttempts()));
                    }
                    appendEvent(projectId, "CONTINUATION_AUTHORIZED", authorization);
                }
                default -> throw new IllegalArgumentException("Unknown Project command kind");
            }
            return finish(commandId, projectId);
        });
    }

    private void requireRejectedAttemptStop(String projectId) {
        String reason = jdbc.queryForObject("select needs_operator_reason from project_projection " +
                "where project_id=?", String.class, projectId);
        if (!"THREE_REJECTED_ATTEMPTS".equals(reason))
            throw new IllegalArgumentException("Bounded continuation requires three rejected attempts");
    }

    private void recorded(ReviewRequest request, ReviewVerdict verdict) {
        var rows = jdbc.query("select v.verdict_json::text from project_review_verdict v " +
                        "join project_review_invocation i on i.invocation_id=v.invocation_id " +
                        "where v.project_id=? and v.input_sha256=? and i.gate=?",
                (rs,n) -> json.readValue(rs.getString(1), ReviewVerdict.class),
                request.projectId(), request.inputSha256(), request.gate().name());
        if (rows.size() != 1 || !rows.getFirst().equals(verdict))
            throw new IllegalArgumentException("Reviewer verdict is not durably recorded");
    }

    private void apply(ProjectStore.Detail current, ReviewRequest.Gate gate, String digest,
            ReviewVerdict.Decision decision) {
        validateGate(current, gate, digest);
        String next;
        if (gate == ReviewRequest.Gate.SPEC) {
            next = decision == ReviewVerdict.Decision.APPROVE
                    ? "WAITING_FOR_PLAN_REVIEW" : "NEEDS_OPERATOR";
            jdbc.update("update project_projection set spec_approved_sha256=?,status=?,updated_at=now() " +
                            "where project_id=?", decision == ReviewVerdict.Decision.APPROVE ? digest : null,
                    next, current.projectId());
        } else if (gate == ReviewRequest.Gate.PLAN) {
            next = decision == ReviewVerdict.Decision.APPROVE
                    ? "READY_TO_EXECUTE" : "NEEDS_OPERATOR";
            jdbc.update("update project_projection set plan_approved_sha256=?,status=?,updated_at=now() " +
                            "where project_id=?", decision == ReviewVerdict.Decision.APPROVE ? digest : null,
                    next, current.projectId());
        } else throw new IllegalArgumentException("Invalid document gate");
        jdbc.update("update project_record set version=version+1,updated_at=now() where project_id=?",
                current.projectId());
    }

    private void validateGate(ProjectStore.Detail current, ReviewRequest.Gate gate, String digest) {
        if (!current.frozen()) throw new IllegalArgumentException("Project terms are not frozen");
        if (gate == ReviewRequest.Gate.SPEC) {
            if (!"WAITING_FOR_SPEC_REVIEW".equals(current.status()) ||
                    !current.specSha256().equals(digest))
                throw new IllegalArgumentException("Spec gate or digest is stale");
        } else if (gate == ReviewRequest.Gate.PLAN) {
            if (!"WAITING_FOR_PLAN_REVIEW".equals(current.status()) ||
                    !current.planSha256().equals(digest) || !current.planEligible() ||
                    !current.specSha256().equals(jdbc.queryForObject("select spec_approved_sha256 " +
                            "from project_projection where project_id=?", String.class, current.projectId())))
                throw new IllegalArgumentException("Plan gate or digest is stale");
        } else throw new IllegalArgumentException("Invalid document gate");
    }

    private void bump(String projectId) {
        jdbc.update("update project_record set version=version+1,updated_at=now() where project_id=?", projectId);
    }

    private int authorizedThrough(String projectId, int planVersion, String stepId) {
        Integer result = jdbc.queryForObject("select coalesce(max((payload_json->>'throughAttempt')::integer),3) " +
                "from project_event where project_id=? and type='CONTINUATION_AUTHORIZED' " +
                "and payload_json->>'planVersion'=? and payload_json->>'stepId'=?",
                Integer.class, projectId, Integer.toString(planVersion), stepId);
        return result == null ? 3 : result;
    }

    private ProjectStore.Detail finish(String commandId, String projectId) {
        ProjectStore.Detail result = store.detail(projectId);
        jdbc.update("update project_command set delivered_at=now(),outcome_json=?::jsonb where command_id=?",
                json.writeValueAsString(result), commandId);
        return result;
    }

    private boolean existing(String commandId, String inputSha) {
        var rows = jdbc.query("select input_sha256 from project_command where command_id=?",
                (rs,n) -> rs.getString(1), commandId);
        if (rows.isEmpty()) return false;
        if (!inputSha.equals(rows.getFirst()))
            throw new IllegalArgumentException("Project command ID reused with different input");
        return true;
    }

    private void insert(String commandId, String projectId, String kind, long expectedVersion,
            String inputSha, String payload) {
        jdbc.update("insert into project_command(command_id,project_id,kind,expected_version," +
                        "input_sha256,payload_json) values (?,?,?,?,?,?::jsonb)",
                commandId, projectId, kind, expectedVersion, inputSha, payload);
    }

    private void lock(String projectId) {
        var rows = jdbc.query("select version from project_record where project_id=? for update",
                (rs,n) -> rs.getLong(1), projectId);
        if (rows.isEmpty()) throw new IllegalArgumentException("Unknown Project");
    }

    private void appendEvent(String projectId, String type, Map<String,String> payload) {
        long next = jdbc.queryForObject("select last_sequence from project_projection where project_id=? for update",
                Long.class, projectId) + 1;
        jdbc.update("insert into project_event(project_id,sequence,event_id,type,payload_json) " +
                        "values (?,?,?,?,?::jsonb)", projectId, next, projectId + ":" + next,
                type, json.writeValueAsString(payload));
        jdbc.update("update project_projection set last_sequence=?,updated_at=now() where project_id=?",
                next, projectId);
    }

    private static void basic(String commandId, String projectId, long version) {
        if (commandId == null || commandId.isBlank() || projectId == null || projectId.isBlank() ||
                version < 1) throw new IllegalArgumentException("Invalid Project command identity");
    }
}
