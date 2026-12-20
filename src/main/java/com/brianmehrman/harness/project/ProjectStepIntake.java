package com.brianmehrman.harness.project;

import com.brianmehrman.harness.execution.PausePolicy;
import com.brianmehrman.harness.execution.ProjectStepTerms;
import com.brianmehrman.harness.execution.RunSpec;
import com.brianmehrman.harness.model.OllamaProfile;
import com.brianmehrman.harness.runs.BlobStore;
import com.brianmehrman.harness.runs.RunOptions;
import com.brianmehrman.harness.runs.RunTermsResolver;
import com.brianmehrman.harness.workspace.SnapshotHasher;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Prepares a parent-owned developer run from an existing Project snapshot. */
@Service
public class ProjectStepIntake {
    public record Prepared(String runId, String commandId, String seedSha256) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ProjectStore projects;
    private final RunTermsResolver resolver;
    private final BlobStore blobs;
    private final ProjectPlanCodec plans = new ProjectPlanCodec();
    private final JsonMapper json = JsonMapper.builder().build();

    public ProjectStepIntake(JdbcTemplate jdbc, PlatformTransactionManager manager,
            ProjectStore projects, RunTermsResolver resolver, BlobStore blobs) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(manager));
        this.transactions.setTimeout(20);
        this.projects = Objects.requireNonNull(projects);
        this.resolver = Objects.requireNonNull(resolver);
        this.blobs = Objects.requireNonNull(blobs);
    }

    public Prepared prepare(String projectId, int planVersion, String stepId, int attempt, String seedSha256) {
        if (projectId == null || projectId.isBlank() || stepId == null || stepId.isBlank() ||
                planVersion < 1 || attempt < 1 ||
                seedSha256 == null || !seedSha256.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Invalid Project step identity");
        return transactions.execute(tx -> prepareLocked(projectId, planVersion, stepId, attempt, seedSha256));
    }

    private Prepared prepareLocked(String projectId, int planVersion, String stepId, int attempt,
            String seedSha256) {
        var locks = jdbc.queryForList("select project_id from project_record where project_id=? for update",
                String.class, projectId);
        if (locks.isEmpty()) throw new IllegalArgumentException("Unknown Project");
        String commandId = "project-step-" + SnapshotHasher.content(
                projectId + "\n" + planVersion + "\n" + stepId + "\n" + attempt);
        var existing = jdbc.query("select run_id,seed_sha256 from project_step_attempt where " +
                        "project_id=? and plan_version=? and step_id=? and attempt=?",
                (rs,n) -> new Prepared(rs.getString(1), commandId, rs.getString(2)),
                projectId, planVersion, stepId, attempt);
        if (!existing.isEmpty()) {
            Prepared prior = existing.getFirst();
            if (!seedSha256.equals(prior.seedSha256()))
                throw new IllegalArgumentException("Project step identity reused with a different seed");
            return prior;
        }
        var project = projects.detail(projectId);
        if (attempt > 3 && attempt > authorizedThrough(projectId, planVersion, stepId))
            throw new IllegalArgumentException("Developer attempts require bounded operator authorization");
        if (!project.frozen() || planVersion != project.planVersion() ||
                !List.of("READY_TO_EXECUTE", "RUNNING", "RESUME_REQUESTED").contains(project.status()))
            throw new IllegalArgumentException("Project is not ready for developer intake");
        var gates = jdbc.queryForMap("select spec_approved_sha256,plan_approved_sha256 from " +
                "project_projection where project_id=?", projectId);
        if (!project.specSha256().equals(gates.get("spec_approved_sha256")) ||
                !project.planSha256().equals(gates.get("plan_approved_sha256")))
            throw new IllegalArgumentException("Project document approvals are stale");
        String document = jdbc.queryForObject("select canonical_json from project_plan_version " +
                "where project_id=? and version=?", String.class, projectId, planVersion);
        ProjectPlan plan = plans.decode(document);
        if (!project.planSha256().equals(plans.digest(plan)))
            throw new IllegalStateException("Stored plan digest differs from canonical document");
        int index = -1;
        for (int i = 0; i < plan.steps().size(); i++)
            if (plan.steps().get(i).id().equals(stepId)) { index = i; break; }
        if (index < 0) throw new IllegalArgumentException("Unknown plan step");
        var step = plan.steps().get(index);
        String originalSeed;
        if (attempt == 1) {
            if (index > 0) {
                String previous = plan.steps().get(index - 1).id();
                var approved = jdbc.queryForList("select candidate_sha256 from project_step_attempt " +
                        "where project_id=? and plan_version=? and step_id=? and status='APPROVED' " +
                        "order by attempt desc limit 1", String.class, projectId, planVersion, previous);
                if (approved.isEmpty() || !seedSha256.equals(approved.getFirst()))
                    throw new IllegalArgumentException("Previous step has not advanced the accepted snapshot");
            }
            String accepted = jdbc.queryForObject("select accepted_sha256 from project_record where project_id=?",
                    String.class, projectId);
            if (!seedSha256.equals(accepted))
                throw new IllegalArgumentException("First attempt must use the accepted Project snapshot");
            originalSeed = seedSha256;
        } else {
            var previous = jdbc.query("select candidate_sha256,status from project_step_attempt " +
                            "where project_id=? and plan_version=? and step_id=? and attempt=?",
                    (rs,n) -> new String[]{rs.getString(1),rs.getString(2)},
                    projectId, planVersion, stepId, attempt - 1);
            if (previous.isEmpty() || !"REVISE".equals(previous.getFirst()[1]) ||
                    !seedSha256.equals(previous.getFirst()[0]))
                throw new IllegalArgumentException("Correction must use the rejected candidate");
            originalSeed = jdbc.queryForObject("select seed_sha256 from project_step_attempt " +
                    "where project_id=? and plan_version=? and step_id=? and attempt=1",
                    String.class, projectId, planVersion, stepId);
        }
        if (jdbc.queryForObject("select count(*) from workspace_snapshot where sha256=?",
                Integer.class, seedSha256) != 1)
            throw new IllegalArgumentException("Seed snapshot is missing");
        var role = project.terms().developer();
        var options = step.modelOptions();
        if (options.profileRevision() != null && !options.profileRevision().equals(role.profileRevision()))
            throw new IllegalArgumentException("Step profile differs from frozen developer profile");
        Long costLimit = role.costLimitMicros();
        if (options.costLimitMicros() != null)
            costLimit = costLimit == null ? options.costLimitMicros() :
                    Math.min(costLimit, options.costLimitMicros());
        var resolved = resolver.resolve(new RunOptions("developer", role.profileRevision(),
                role.allowRemote() && options.allowRemote(), costLimit,
                Math.max(role.costBufferPercent(), options.costBufferPercent())));
        var profile = resolved.profile();
        String guidance = attempt > 3 ? guidance(projectId, planVersion, stepId, attempt) : null;
        String executionId = SnapshotHasher.content("project-execution-v1\n" +
                json.writeValueAsString(Map.of("projectId", projectId, "baseCommit",
                        project.baseCommit(), "mode", project.mode().name(), "specSha256",
                        project.specSha256(), "planSha256", project.planSha256(),
                        "terms", project.terms())));
        var stepTerms = new ProjectStepTerms(projectId, executionId, planVersion, project.planSha256(),
                project.specSha256(), stepId, attempt, originalSeed, step.criteria(),
                step.allowedPaths(), step.requiredCheck().name(), guidance);
        String inputSha = SnapshotHasher.content("project-step-input-v1\n" +
                json.writeValueAsString(Map.of("terms", stepTerms, "seed", seedSha256,
                        "profile", profile.id(), "runTerms", resolved.terms(), "limits", step.limits(),
                        "base", project.baseCommit())));
        String runId = "run-" + SnapshotHasher.content("run-id-v1\n" + commandId);
        String instruction = "Project goal: " + project.goal() + "\nStep goal: " + step.goal() +
                "\nAllowed paths: " + String.join(", ", step.allowedPaths()) +
                "\nRequired check: " + step.requiredCheck() +
                (guidance == null ? "" : "\nOperator guidance: " + guidance);
        String instructionBlob = blobs.put("text/plain; charset=utf-8",
                instruction.getBytes(StandardCharsets.UTF_8));
        var spec = new RunSpec(runId, commandId, inputSha, "repository-v1", project.planSha256(),
                "repository-review-v1", profile.id(), profile instanceof OllamaProfile ollama ?
                ollama.fullDigest() : profile.modelName(), seedSha256, step.limits(),
                PausePolicy.defaults(), resolved.terms(), stepTerms);
        jdbc.update("insert into run_request(run_id,command_id,input_sha256,spec_json,kind) " +
                "values (?,?,?,?::jsonb,'REPOSITORY')", runId, commandId, inputSha,
                json.writeValueAsString(spec));
        jdbc.update("insert into run_workspace(run_id,benchmark_version,seed_sha256) " +
                "values (?,'repository-v1',?)", runId, seedSha256);
        jdbc.update("insert into run_snapshot(run_id,sha256) values (?,?)", runId, seedSha256);
        if (!originalSeed.equals(seedSha256))
            jdbc.update("insert into run_snapshot(run_id,sha256) values (?,?)", runId, originalSeed);
        jdbc.update("insert into repository_work_item(run_id,title,instructions_blob_id," +
                "profile_revision,base_commit,seed_sha256) values (?,?,?,?,?,?)", runId,
                step.goal().substring(0, Math.min(160, step.goal().length())), instructionBlob,
                profile.id(), project.baseCommit(), seedSha256);
        jdbc.update("insert into run_command(command_id,run_id,kind,payload_sha256,payload_json) " +
                "values (?,?,'START',?,?::jsonb)", commandId, runId, inputSha,
                json.writeValueAsString(Map.of("projectId", projectId, "planVersion", planVersion,
                        "stepId", stepId, "attempt", attempt, "seedSha256", seedSha256)));
        jdbc.update("insert into run_projection(run_id,version,status,snapshot_sha256) " +
                "values (?,0,'QUEUED',?)", runId, seedSha256);
        jdbc.update("insert into project_step_attempt(project_id,plan_version,step_id,attempt," +
                "input_sha256,seed_sha256,run_id,status) values (?,?,?,?,?,?,?,'PREPARED')",
                projectId, planVersion, stepId, attempt, inputSha, seedSha256, runId);
        long sequence = jdbc.queryForObject("select last_sequence from project_projection where project_id=? " +
                "for update", Long.class, projectId) + 1;
        jdbc.update("insert into project_event(project_id,sequence,event_id,type,payload_json) " +
                "values (?,?,?,'DEVELOPER_CHILD_PREPARED',?::jsonb)", projectId, sequence,
                projectId + ":" + sequence, json.writeValueAsString(Map.of("runId", runId,
                        "planVersion", planVersion, "stepId", stepId, "attempt", attempt,
                        "seedSha256", seedSha256, "executionId", executionId,
                        "inputSha256", inputSha)));
        jdbc.update("update project_record set version=version+1,updated_at=now() where project_id=?",
                projectId);
        jdbc.update("update project_projection set last_sequence=?,current_step_id=?," +
                "current_attempt=?,status='RUNNING',updated_at=now() where project_id=?",
                sequence, stepId, attempt, projectId);
        return new Prepared(runId, commandId, seedSha256);
    }

    private int authorizedThrough(String projectId, int planVersion, String stepId) {
        Integer result = jdbc.queryForObject("select coalesce(max((payload_json->>'throughAttempt')::integer),3) " +
                "from project_event where project_id=? and type='CONTINUATION_AUTHORIZED' " +
                "and payload_json->>'planVersion'=? and payload_json->>'stepId'=?",
                Integer.class, projectId, Integer.toString(planVersion), stepId);
        return result == null ? 3 : result;
    }

    private String guidance(String projectId, int planVersion, String stepId, int attempt) {
        var rows = jdbc.queryForList("select payload_json->>'guidance' from project_event " +
                "where project_id=? and type='CONTINUATION_AUTHORIZED' " +
                "and payload_json->>'planVersion'=? and payload_json->>'stepId'=? " +
                "and (payload_json->>'throughAttempt')::integer>=? " +
                "order by sequence desc limit 1", String.class, projectId,
                Integer.toString(planVersion), stepId, attempt);
        if (rows.isEmpty() || rows.getFirst() == null)
            throw new IllegalArgumentException("Bounded continuation guidance is missing");
        return rows.getFirst();
    }
}
