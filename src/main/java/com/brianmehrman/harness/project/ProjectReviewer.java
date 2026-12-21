package com.brianmehrman.harness.project;

import com.brianmehrman.harness.execution.AgentRole;
import com.brianmehrman.harness.execution.CostTerms;
import com.brianmehrman.harness.execution.ModelAdapterFactory;
import com.brianmehrman.harness.model.ModelCall;
import com.brianmehrman.harness.model.ModelReply;
import com.brianmehrman.harness.model.ProfileRevision;
import com.brianmehrman.harness.model.ProfileRevisionStore;
import com.brianmehrman.harness.runs.BlobStore;
import com.brianmehrman.harness.workspace.SnapshotHasher;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** One bounded, durable reviewer call per gate and retry; provider calls occur outside transactions. */
@Service
@Profile("worker")
public class ProjectReviewer {
    public enum Status { APPROVED, REVISE, PENDING, NEEDS_OPERATOR }
    public record Result(Status status, ReviewVerdict verdict, String invocationId, String reason) {}
    private record Invocation(String inputSha256, String profileRevision, String status,
            String responseBlobId, Instant leaseUntil) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ProfileRevisionStore profiles;
    private final BlobStore blobs;
    private final ModelAdapterFactory adapters;
    private final JsonMapper json = JsonMapper.builder().build();
    private final ReviewVerdictCodec verdicts = new ReviewVerdictCodec();

    public ProjectReviewer(JdbcTemplate jdbc, PlatformTransactionManager manager,
            ProfileRevisionStore profiles, BlobStore blobs,
            ModelAdapterFactory adapters) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(manager));
        this.transactions.setTimeout(10);
        this.profiles = Objects.requireNonNull(profiles);
        this.blobs = Objects.requireNonNull(blobs);
        this.adapters = Objects.requireNonNull(adapters);
    }

    public Result review(ReviewRequest request, ProjectStore.RoleTerms terms) {
        Objects.requireNonNull(request);
        Objects.requireNonNull(terms);
        var frozenRows = jdbc.query("select terms_json::text,reviewer_role_json," +
                        "reviewer_role_sha256 from project_record " +
                        "where project_id=? and frozen_at is not null",
                (rs,n) -> new String[]{rs.getString(1),rs.getString(2),rs.getString(3)},
                request.projectId());
        if (frozenRows.isEmpty() || !json.readValue(frozenRows.getFirst()[0],
                ProjectStore.ProjectTerms.class).reviewer().equals(terms))
            throw new IllegalArgumentException("Reviewer terms differ from frozen Project");
        String roleJson = frozenRows.getFirst()[1];
        if (roleJson == null || !SnapshotHasher.content(roleJson).equals(frozenRows.getFirst()[2]))
            throw new IllegalStateException("Frozen reviewer role integrity check failed");
        AgentRole role = json.readValue(roleJson, AgentRole.class);
        if (!role.name().equals("reviewer") || !role.tools().equals(List.of("list_files", "read_file")))
            throw new IllegalStateException("Reviewer role must be read-only");
        ProfileRevision profile = profiles.get(terms.profileRevision());
        if (profile.remote() && !terms.allowRemote())
            return new Result(Status.NEEDS_OPERATOR, null, null, "REMOTE_NOT_ALLOWED");
        if (!profile.prices().free() && terms.costLimitMicros() == null)
            return new Result(Status.NEEDS_OPERATOR, null, null, "COST_LIMIT_REQUIRED");
        int gateVersion = currentGateVersion(request);
        var cost = new CostTerms(profile.prices(), profile.contextTokens() - profile.outputTokens(),
                profile.outputTokens(), terms.costLimitMicros(), terms.costBufferPercent());
        String requestJson = json.writeValueAsString(request);
        String requestBlob = blobs.put("application/vnd.harness.project-review-request+json",
                requestJson.getBytes(StandardCharsets.UTF_8));
        for (int retry = 0; retry <= 1; retry++) {
            String invocationId = invocationId(request, gateVersion, retry);
            Invocation state = begin(request, terms, gateVersion, retry, invocationId, requestBlob, cost);
            if ("BUDGET_LIMIT".equals(state.status()))
                return new Result(Status.NEEDS_OPERATOR, null, null, "COST_LIMIT");
            if ("IN_FLIGHT_EXISTING".equals(state.status()))
                return new Result(Status.PENDING, null, invocationId, "REVIEW_IN_FLIGHT");
            if ("UNKNOWN".equals(state.status()))
                return new Result(Status.NEEDS_OPERATOR, null, invocationId, "REVIEW_OUTCOME_UNKNOWN");
            ModelReply reply;
            if ("RECORDED".equals(state.status())) {
                reply = json.readValue(blobs.get(state.responseBlobId()), ModelReply.class);
            } else {
                reply = call(request, terms, profile, role.prompt(), cost, invocationId);
                if (reply == null)
                    return new Result(Status.NEEDS_OPERATOR, null, invocationId, "REVIEW_OUTCOME_UNKNOWN");
            }
            ReviewVerdict verdict;
            try {
                if (!reply.tools().isEmpty()) throw new IllegalArgumentException("Reviewer requested a tool");
                verdict = verdicts.decode(reply.text(), request);
            } catch (RuntimeException invalid) {
                // The response remains durable; a new invocation ID is the sole retry.
                continue;
            }
            recordVerdict(request, invocationId, verdict);
            return new Result(verdict.decision() == ReviewVerdict.Decision.APPROVE
                    ? Status.APPROVED : Status.REVISE, verdict, invocationId, null);
        }
        return new Result(Status.NEEDS_OPERATOR, null, null, "REVIEW_VERDICT_UNRESOLVED");
    }

    private int currentGateVersion(ReviewRequest request) {
        var rows = jdbc.query("select p.spec_version,p.plan_version,s.sha256,l.sha256 " +
                        "from project_record p join project_spec_version s on s.project_id=p.project_id " +
                        "and s.version=p.spec_version join project_plan_version l on l.project_id=p.project_id " +
                        "and l.version=p.plan_version where p.project_id=?",
                (rs,n) -> new Object[]{rs.getInt(1),rs.getInt(2),rs.getString(3),rs.getString(4)},
                request.projectId());
        if (rows.isEmpty()) throw new IllegalArgumentException("Unknown Project");
        Object[] row = rows.getFirst();
        if (!request.specSha256().equals(row[2]))
            throw new IllegalArgumentException("Review request has stale spec");
        if (request.gate() != ReviewRequest.Gate.SPEC &&
                (!request.planSha256().equals(row[3]) || request.planVersion() != (int)row[1]))
            throw new IllegalArgumentException("Review request has stale plan");
        return request.gate() == ReviewRequest.Gate.SPEC ? (int)row[0] : (int)row[1];
    }

    private String invocationId(ReviewRequest request, int version, int retry) {
        return "review-" + SnapshotHasher.content("project-review-invocation-v1\n" +
                request.projectId() + "\n" + request.gate() + "\n" + version + "\n" +
                request.stepId() + "\n" + request.developerAttempt() + "\n" + retry);
    }

    private Invocation read(String id) {
        return jdbc.query("select input_sha256,profile_revision,status,response_blob_id,lease_until " +
                        "from project_review_invocation where invocation_id=?",
                (rs,n) -> new Invocation(rs.getString(1),rs.getString(2),rs.getString(3),
                        rs.getString(4),rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant()),
                id).stream().findFirst().orElse(null);
    }

    private Invocation begin(ReviewRequest request, ProjectStore.RoleTerms terms, int version,
            int retry, String id, String requestBlob, CostTerms cost) {
        return transactions.execute(tx -> {
            jdbc.queryForObject("select version from project_record where project_id=? for update",
                    Long.class, request.projectId());
            Invocation current = read(id);
            if (current == null && exceedsBudget(request.projectId(), cost))
                return new Invocation(request.inputSha256(), terms.profileRevision(),
                        "BUDGET_LIMIT", null, null);
            int inserted = jdbc.update("insert into project_review_invocation(invocation_id,project_id,gate," +
                            "gate_version,plan_version,step_id,developer_attempt,retry,input_sha256," +
                            "request_blob_id,profile_revision,status,lease_until,cost_micros) " +
                            "values (?,?,?,?,?,?,?,?,?,?,?,'IN_FLIGHT',now()+interval '190 seconds',?) " +
                            "on conflict do nothing",
                    id, request.projectId(), request.gate().name(), version,
                    request.gate() == ReviewRequest.Gate.SPEC ? null : request.planVersion(),
                    request.stepId(), request.gate() == ReviewRequest.Gate.STEP
                            ? request.developerAttempt() : null,
                    retry, request.inputSha256(), requestBlob, terms.profileRevision(),
                    cost.worstCase().micros());
            if (inserted == 1) return new Invocation(request.inputSha256(), terms.profileRevision(),
                    "STARTED", null, null);
            Invocation existing = read(id);
            if (existing == null) throw new IllegalStateException("Review invocation disappeared");
            if (!existing.inputSha256().equals(request.inputSha256()) ||
                    !existing.profileRevision().equals(terms.profileRevision()))
                throw new IllegalArgumentException("Review invocation ID reused with different input");
            if ("IN_FLIGHT".equals(existing.status())) {
                if (existing.leaseUntil() != null && !existing.leaseUntil().isAfter(Instant.now())) {
                    jdbc.update("update project_review_invocation set status='UNKNOWN'," +
                                    "lease_until=null,cost_micros=?,ended_at=now() " +
                                    "where invocation_id=? and status='IN_FLIGHT'",
                            cost.worstCase().micros(), id);
                    return new Invocation(existing.inputSha256(), existing.profileRevision(),
                            "UNKNOWN", null, null);
                }
                return new Invocation(existing.inputSha256(), existing.profileRevision(),
                        "IN_FLIGHT_EXISTING", null, existing.leaseUntil());
            }
            return existing;
        });
    }

    private ModelReply call(ReviewRequest request, ProjectStore.RoleTerms terms,
            ProfileRevision profile, String prompt, CostTerms cost, String invocationId) {
        String conversation = json.writeValueAsString(Map.of("version", 1, "messages", List.of(
                Map.of("role", "system", "content", prompt + " Return only JSON matching the verdict contract."),
                Map.of("role", "user", "content", json.writeValueAsString(request)))));
        String conversationBlob = blobs.put("application/vnd.harness.conversation+json",
                conversation.getBytes(StandardCharsets.UTF_8));
        long deadline = System.currentTimeMillis() + 180_000;
        ModelCall call = new ModelCall(request.projectId(), invocationId, 1,
                terms.profileRevision(), conversationBlob, deadline, List.of());
        try {
            ModelReply reply = adapters.forProfile(profile).call(call);
            String responseBlob = blobs.put("application/vnd.harness.model-reply+json",
                    json.writeValueAsBytes(reply));
            var charge = cost.charge(reply);
            int updated = transactions.execute(tx -> jdbc.update("update project_review_invocation " +
                            "set status='RECORDED',response_blob_id=?,cost_micros=?,lease_until=null,ended_at=now() " +
                            "where invocation_id=? and status='IN_FLIGHT'",
                    responseBlob, charge.micros(), invocationId));
            if (updated != 1) return null;
            return reply;
        } catch (RuntimeException failure) {
            var worst = cost.worstCase();
            transactions.execute(tx -> jdbc.update("update project_review_invocation " +
                            "set status='UNKNOWN',cost_micros=?,lease_until=null,ended_at=now() " +
                            "where invocation_id=? and status='IN_FLIGHT'",
                    worst.micros(), invocationId));
            return null;
        }
    }

    private void recordVerdict(ReviewRequest request, String invocationId, ReviewVerdict verdict) {
        transactions.execute(tx -> {
            String jsonVerdict = verdicts.encode(verdict);
            jdbc.update("insert into project_review_verdict(invocation_id,project_id,decision," +
                            "input_sha256,verdict_json) values (?,?,?,?,?::jsonb) on conflict do nothing",
                    invocationId, request.projectId(), verdict.decision().name(),
                    request.inputSha256(), jsonVerdict);
            return null;
        });
    }

    private boolean exceedsBudget(String projectId, CostTerms cost) {
        if (cost.limitMicros() == null) return false;
        Long spent = jdbc.queryForObject("select coalesce(sum(cost_micros),0) " +
                "from project_review_invocation where project_id=?", Long.class, projectId);
        return spent == null || spent > cost.effectiveLimit(cost.limitMicros()) - cost.worstCase().micros();
    }
}
