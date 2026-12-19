package com.brianmehrman.harness.project;

import com.brianmehrman.harness.workspace.SnapshotHasher;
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
                    jdbc.update("update project_projection set status='RESUME_REQUESTED',updated_at=now() " +
                            "where project_id=?", projectId);
                    bump(projectId);
                    appendEvent(projectId, "CONTINUATION_AUTHORIZED", Map.of(
                            "commandId", commandId, "guidance", continuation.guidance(),
                            "maxAttempts", Integer.toString(continuation.maxAttempts())));
                }
                default -> throw new IllegalArgumentException("Unknown Project command kind");
            }
            return finish(commandId, projectId);
        });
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
