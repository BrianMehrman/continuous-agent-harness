package com.brianmehrman.harness.project;

import com.brianmehrman.harness.model.ProfileRevisionStore;
import com.brianmehrman.harness.execution.AgentRoleCatalog;
import com.brianmehrman.harness.runs.RepositorySourceImporter;
import com.brianmehrman.harness.workspace.SnapshotHasher;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Transactional Project document store. Versions are append-only; current pointers are projections. */
@Repository
public class ProjectStore {
    public enum Mode { AGENT, HUMAN }

    public record CreateDraft(String projectId, String commandId, String goal,
            String specMarkdown, ProjectPlan plan, Mode mode) {}

    public record DocumentVersion(int version, String sha256, String content) {}

    public record RoleTerms(String profileRevision, boolean allowRemote, Long costLimitMicros,
            int costBufferPercent) {
        public RoleTerms {
            if (!id(profileRevision) || costLimitMicros != null && costLimitMicros <= 0 ||
                    costBufferPercent < 0 || costBufferPercent > 50)
                throw new IllegalArgumentException("Invalid role terms");
        }
    }

    public record ProjectTerms(RoleTerms developer, RoleTerms reviewer) {
        public ProjectTerms {
            Objects.requireNonNull(developer);
            Objects.requireNonNull(reviewer);
        }
    }

    public record Event(long sequence, String type, String payloadJson) {}

    public record Detail(String projectId, String goal, String baseCommit, String seedSha256,
            Mode mode, long version, int specVersion, int planVersion, String specSha256,
            String planSha256, boolean planEligible, boolean frozen, ProjectTerms terms,
            String status) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final RepositorySourceImporter importer;
    private final ProfileRevisionStore profiles;
    private final AgentRoleCatalog roles;
    private final ProjectPlanCodec codec = new ProjectPlanCodec();
    private final JsonMapper json = JsonMapper.builder().build();

    public ProjectStore(JdbcTemplate jdbc, PlatformTransactionManager manager,
            RepositorySourceImporter importer, ProfileRevisionStore profiles, AgentRoleCatalog roles) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(manager));
        this.transactions.setTimeout(20);
        this.importer = Objects.requireNonNull(importer);
        this.profiles = Objects.requireNonNull(profiles);
        this.roles = Objects.requireNonNull(roles);
    }

    public Detail createDraft(CreateDraft request) {
        if (request == null || request.plan() == null || !text(request.goal()) ||
                !text(request.specMarkdown()) || !id(request.commandId()) ||
                !request.plan().projectId().equals(request.projectId()))
            throw new IllegalArgumentException("Invalid Project draft");
        if (request.plan().version() != 1) throw new IllegalArgumentException("Initial plan version must be 1");
        Mode mode = request.mode() == null ? Mode.AGENT : request.mode();
        String specSha = SnapshotHasher.content(request.specMarkdown());
        if (!specSha.equals(request.plan().specSha256()))
            throw new IllegalArgumentException("Plan must reference the submitted spec");
        String canonical = codec.encode(request.plan());
        String planSha = codec.digest(request.plan());
        String inputSha = SnapshotHasher.content(json.writeValueAsString(List.of(
                request.projectId(), request.commandId(), request.goal(), specSha, planSha, mode.name())));
        Detail prior = existingCreation(request.commandId(), inputSha);
        if (prior != null) return prior;
        var source = importer.capture("main");
        return transactions.execute(tx -> {
            Detail winner = existingCreation(request.commandId(), inputSha);
            if (winner != null) return winner;
            jdbc.update("insert into workspace_snapshot(sha256,files_json,byte_count,file_count) " +
                            "values (?,?::jsonb,?,?) on conflict do nothing",
                    source.snapshotSha256(), json.writeValueAsString(source.files()),
                    source.byteCount(), source.files().size());
            int inserted = jdbc.update("insert into project_record(project_id,creation_command_id,creation_sha256,goal," +
                            "base_commit,seed_sha256,mode,accepted_sha256) values (?,?,?,?,?,?,?,?) " +
                            "on conflict do nothing",
                    request.projectId(), request.commandId(), inputSha, request.goal(),
                    source.commitSha(), source.snapshotSha256(), mode.name(), source.snapshotSha256());
            if (inserted == 0) {
                Detail concurrent = existingCreation(request.commandId(), inputSha);
                if (concurrent != null) return concurrent;
                throw new IllegalArgumentException("Project ID already exists");
            }
            jdbc.update("insert into project_spec_version(project_id,version,sha256,content) values (?,1,?,?)",
                    request.projectId(), specSha, request.specMarkdown());
            jdbc.update("insert into project_plan_version(project_id,version,spec_sha256,sha256,canonical_json) " +
                            "values (?,1,?,?,?)", request.projectId(), specSha, planSha, canonical);
            jdbc.update("insert into project_projection(project_id,status) values (?,'DRAFT')", request.projectId());
            appendEvent(request.projectId(), "CREATED", json.writeValueAsString(
                    java.util.Map.of("specSha256", specSha, "planSha256", planSha, "mode", mode.name())));
            return detail(request.projectId());
        });
    }

    public Detail replaceSpec(String projectId, long expectedVersion, String markdown) {
        if (!text(markdown)) throw new IllegalArgumentException("Spec is required");
        String digest = SnapshotHasher.content(markdown);
        return transactions.execute(tx -> {
            Detail current = lockedForRevision(projectId, expectedVersion);
            int version = jdbc.queryForObject("select spec_version from project_record where project_id=?",
                    Integer.class, projectId) + 1;
            jdbc.update("insert into project_spec_version(project_id,version,sha256,content) values (?,?,?,?)",
                    projectId, version, digest, markdown);
            jdbc.update("update project_record set spec_version=?,version=version+1,updated_at=now() where project_id=?",
                    version, projectId);
            if (current.frozen()) jdbc.update("update project_projection set status='WAITING_FOR_SPEC_REVIEW'," +
                    "spec_approved_sha256=null,plan_approved_sha256=null where project_id=?", projectId);
            appendEvent(projectId, "SPEC_REVISED", json.writeValueAsString(
                    java.util.Map.of("version", version, "sha256", digest)));
            return detail(projectId);
        });
    }

    public Detail replacePlan(String projectId, long expectedVersion, ProjectPlan plan) {
        if (plan == null || !plan.projectId().equals(projectId))
            throw new IllegalArgumentException("Plan belongs to another Project");
        String canonical = codec.encode(plan);
        String digest = codec.digest(plan);
        return transactions.execute(tx -> {
            Detail current = lockedForRevision(projectId, expectedVersion);
            if (!plan.specSha256().equals(current.specSha256()) ||
                    plan.version() != current.planVersion() + 1)
                throw new IllegalArgumentException("Plan version or spec digest is stale");
            jdbc.update("insert into project_plan_version(project_id,version,spec_sha256,sha256,canonical_json) " +
                            "values (?,?,?,?,?)", projectId, plan.version(), plan.specSha256(), digest, canonical);
            jdbc.update("update project_record set plan_version=?,version=version+1,updated_at=now() where project_id=?",
                    plan.version(), projectId);
            if (current.frozen()) jdbc.update("update project_projection set " +
                    "status=case when spec_approved_sha256=? then 'WAITING_FOR_PLAN_REVIEW' " +
                    "else 'WAITING_FOR_SPEC_REVIEW' end,plan_approved_sha256=null where project_id=?",
                    current.specSha256(), projectId);
            appendEvent(projectId, "PLAN_REVISED", json.writeValueAsString(
                    java.util.Map.of("version", plan.version(), "sha256", digest)));
            return detail(projectId);
        });
    }

    public Detail freezeTerms(String projectId, long expectedVersion, ProjectTerms terms) {
        validateTerms(terms);
        String roleJson = roles.get("reviewer").canonicalJson();
        String roleSha = SnapshotHasher.content(roleJson);
        return transactions.execute(tx -> {
            Detail current = lockedDraft(projectId, expectedVersion);
            if (!current.planEligible()) throw new IllegalArgumentException("Plan must match current spec");
            jdbc.update("update project_record set terms_json=?::jsonb,reviewer_role_json=?," +
                            "reviewer_role_sha256=?,frozen_at=now()," +
                            "version=version+1,updated_at=now() where project_id=?",
                    json.writeValueAsString(terms), roleJson, roleSha, projectId);
            jdbc.update("update project_projection set status='WAITING_FOR_SPEC_REVIEW' where project_id=?",
                    projectId);
            appendEvent(projectId, "TERMS_FROZEN", json.writeValueAsString(
                    java.util.Map.of("developerProfile", terms.developer().profileRevision(),
                            "reviewerProfile", terms.reviewer().profileRevision(),
                            "reviewerRoleSha256", roleSha)));
            return detail(projectId);
        });
    }

    public void validateTerms(ProjectTerms terms) {
        Objects.requireNonNull(terms);
        validateRoleTerms(terms.developer());
        validateRoleTerms(terms.reviewer());
    }

    private void validateRoleTerms(RoleTerms terms) {
        var profile = profiles.get(terms.profileRevision());
        if (profile.remote() && !terms.allowRemote())
            throw new IllegalArgumentException("Remote profile requires content opt-in");
        if (!profile.prices().free() && terms.costLimitMicros() == null)
            throw new IllegalArgumentException("Priced profile requires a cost limit");
    }

    public Detail detail(String projectId) {
        var rows = jdbc.query("select p.project_id,p.goal,p.base_commit,p.seed_sha256,p.mode,p.version," +
                        "p.spec_version,p.plan_version,s.sha256,l.sha256,l.spec_sha256," +
                        "p.frozen_at is not null,p.terms_json::text,q.status " +
                        "from project_record p join project_spec_version s on s.project_id=p.project_id " +
                        "and s.version=p.spec_version join project_plan_version l on l.project_id=p.project_id " +
                        "and l.version=p.plan_version join project_projection q on q.project_id=p.project_id " +
                        "where p.project_id=?",
                (rs,n) -> new Detail(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),
                        Mode.valueOf(rs.getString(5)),rs.getLong(6),rs.getInt(7),rs.getInt(8),
                        rs.getString(9),rs.getString(10),rs.getString(9).equals(rs.getString(11)),
                        rs.getBoolean(12),rs.getString(13) == null ? null :
                                json.readValue(rs.getString(13), ProjectTerms.class),rs.getString(14)), projectId);
        if (rows.isEmpty()) throw new IllegalArgumentException("Unknown Project");
        return rows.getFirst();
    }

    public List<DocumentVersion> specVersions(String projectId) {
        detail(projectId);
        return jdbc.query("select version,sha256,content from project_spec_version where project_id=? order by version",
                (rs,n) -> new DocumentVersion(rs.getInt(1),rs.getString(2),rs.getString(3)),projectId);
    }

    public List<DocumentVersion> planVersions(String projectId) {
        detail(projectId);
        return jdbc.query("select version,sha256,canonical_json from project_plan_version " +
                        "where project_id=? order by version",
                (rs,n) -> new DocumentVersion(rs.getInt(1),rs.getString(2),rs.getString(3)),projectId);
    }

    public List<Event> events(String projectId, long after) {
        if (after < 0) throw new IllegalArgumentException("Invalid Project event cursor");
        detail(projectId);
        return jdbc.query("select sequence,type,payload_json::text from project_event " +
                        "where project_id=? and sequence>? order by sequence limit 200",
                (rs,n) -> new Event(rs.getLong(1),rs.getString(2),rs.getString(3)),
                projectId, after);
    }

    private Detail existingCreation(String commandId, String inputSha) {
        var rows = jdbc.query("select project_id,creation_sha256 from project_record where creation_command_id=?",
                (rs,n) -> new String[]{rs.getString(1),rs.getString(2)}, commandId);
        if (rows.isEmpty()) return null;
        if (!inputSha.equals(rows.getFirst()[1]))
            throw new IllegalArgumentException("Creation command ID reused with different input");
        return detail(rows.getFirst()[0]);
    }

    private Detail lockedDraft(String projectId, long expectedVersion) {
        Detail current = lockedVersion(projectId, expectedVersion);
        if (current.frozen()) throw new IllegalArgumentException("Project terms are frozen");
        return current;
    }

    private Detail lockedForRevision(String projectId, long expectedVersion) {
        Detail current = lockedVersion(projectId, expectedVersion);
        requireRevisionEligible(current);
        return current;
    }

    void requireRevisionEligible(Detail current) {
        if (!current.frozen()) return;
        if (!"NEEDS_OPERATOR".equals(current.status()))
            throw new IllegalArgumentException("Project is not awaiting operator revision");
        Boolean active = jdbc.queryForObject("select exists(select 1 from project_step_attempt " +
                "where project_id=? and status in ('STARTING','STARTED','STOPPING'))",
                Boolean.class, current.projectId());
        if (Boolean.TRUE.equals(active))
            throw new IllegalArgumentException("Active Project child requires reconciliation");
        String reason = jdbc.queryForObject("select needs_operator_reason from project_projection " +
                "where project_id=?", String.class, current.projectId());
        if (reason != null && (reason.startsWith("STOP_CHILD_") ||
                "PARENT_ACTIVITY_FAILED".equals(reason)))
            throw new IllegalArgumentException("Unresolved child stop requires reconciliation");
    }

    private Detail lockedVersion(String projectId, long expectedVersion) {
        var rows = jdbc.query("select version,frozen_at from project_record where project_id=? for update",
                (rs,n) -> new Object[]{rs.getLong(1),rs.getTimestamp(2)}, projectId);
        if (rows.isEmpty()) throw new IllegalArgumentException("Unknown Project");
        if ((long)rows.getFirst()[0] != expectedVersion)
            throw new IllegalArgumentException("Project version is stale");
        return detail(projectId);
    }

    private void appendEvent(String projectId, String type, String payload) {
        long next = jdbc.queryForObject("select last_sequence from project_projection where project_id=? for update",
                Long.class, projectId) + 1;
        String eventId = projectId + ":" + next;
        jdbc.update("insert into project_event(project_id,sequence,event_id,type,payload_json) " +
                "values (?,?,?,?,?::jsonb)", projectId, next, eventId, type, payload);
        jdbc.update("update project_projection set last_sequence=?,updated_at=now() where project_id=?",
                next, projectId);
    }

    private static boolean id(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,199}");
    }

    private static boolean text(String value) {
        return value != null && !value.isBlank() && value.length() <= 16_000;
    }
}
