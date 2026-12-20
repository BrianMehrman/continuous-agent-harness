package com.brianmehrman.harness.project;

import java.util.List;
import java.util.Objects;
import com.brianmehrman.harness.runs.BlobStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Operator evidence from durable Project records; never reads provider credentials. */
@Service
public class ProjectDetailQuery {
    public record Projection(String status, String currentStepId, Integer currentAttempt,
            String needsOperatorReason, String acceptedSha256, boolean parentStarted) {}
    public record Attempt(int planVersion, String stepId, int attempt, String runId, String status,
            String seedSha256, String candidateSha256, String checkInvocationId,
            JsonNode checkResult, String diffBlobId, String reviewInvocationId) {}
    public record Review(String invocationId, String gate, Integer planVersion, String stepId,
            Integer developerAttempt, int retry, String inputSha256, String profileRevision,
            String status, String requestBlobId, String responseBlobId, String decision,
            JsonNode verdict) {}
    public record Detail(ProjectStore.Detail project, Projection projection,
            List<ProjectStore.DocumentVersion> specs, List<ProjectStore.DocumentVersion> plans,
            List<Attempt> attempts, List<Review> reviews) {}

    private final ProjectStore store;
    private final JdbcTemplate jdbc;
    private final BlobStore blobs;
    private final JsonMapper json = JsonMapper.builder().build();

    public ProjectDetailQuery(ProjectStore store, JdbcTemplate jdbc, BlobStore blobs) {
        this.store = Objects.requireNonNull(store);
        this.jdbc = Objects.requireNonNull(jdbc);
        this.blobs = Objects.requireNonNull(blobs);
    }

    public Detail detail(String projectId) {
        ProjectStore.Detail project = store.detail(projectId);
        Projection projection = jdbc.queryForObject("select q.status,q.current_step_id,q.current_attempt," +
                        "q.needs_operator_reason,p.accepted_sha256,s.project_id is not null " +
                        "from project_projection q join project_record p on p.project_id=q.project_id " +
                        "left join project_parent_start s on s.project_id=q.project_id where q.project_id=?",
                (rs,n) -> new Projection(rs.getString(1),rs.getString(2),
                        (Integer)rs.getObject(3),rs.getString(4),rs.getString(5),rs.getBoolean(6)), projectId);
        List<Attempt> attempts = jdbc.query("select a.plan_version,a.step_id,a.attempt,a.run_id,a.status," +
                        "a.seed_sha256,a.candidate_sha256,a.check_invocation_id,r.result_json::text," +
                        "a.diff_blob_id,a.review_invocation_id from project_step_attempt a " +
                        "left join runner_invocation r on r.invocation_id=a.check_invocation_id " +
                        "where a.project_id=? order by a.created_at,a.plan_version,a.step_id,a.attempt",
                (rs,n) -> new Attempt(rs.getInt(1),rs.getString(2),rs.getInt(3),rs.getString(4),
                        rs.getString(5),rs.getString(6),rs.getString(7),rs.getString(8),
                        rs.getString(9) == null ? null : json.readTree(rs.getString(9)),
                        rs.getString(10),rs.getString(11)), projectId);
        List<Review> reviews = jdbc.query("select i.invocation_id,i.gate,i.plan_version,i.step_id," +
                        "i.developer_attempt,i.retry,i.input_sha256,i.profile_revision,i.status," +
                        "i.request_blob_id,i.response_blob_id,v.decision,v.verdict_json::text " +
                        "from project_review_invocation i left join project_review_verdict v " +
                        "on v.invocation_id=i.invocation_id where i.project_id=? " +
                        "order by i.created_at,i.invocation_id",
                (rs,n) -> new Review(rs.getString(1),rs.getString(2),(Integer)rs.getObject(3),
                        rs.getString(4),(Integer)rs.getObject(5),rs.getInt(6),rs.getString(7),
                        rs.getString(8),rs.getString(9),rs.getString(10),rs.getString(11),
                        rs.getString(12),rs.getString(13) == null ? null : json.readTree(rs.getString(13))),
                projectId);
        return new Detail(project, projection, store.specVersions(projectId),
                store.planVersions(projectId), attempts, reviews);
    }

    public byte[] diff(String projectId, String digest) {
        store.detail(projectId);
        if (digest == null || !digest.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Invalid Project diff digest");
        Boolean linked = jdbc.queryForObject("select exists(select 1 from project_step_attempt " +
                "where project_id=? and diff_blob_id=?)", Boolean.class, projectId, digest);
        if (!Boolean.TRUE.equals(linked)) throw new IllegalArgumentException("Unknown Project diff");
        return blobs.get(digest);
    }
}
