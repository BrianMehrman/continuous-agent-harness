package com.brianmehrman.harness.project;

import static org.assertj.core.api.Assertions.*;

import com.brianmehrman.harness.execution.Limits;
import com.brianmehrman.harness.model.OllamaProfile;
import com.brianmehrman.harness.model.ProfileRevisionStore;
import com.brianmehrman.harness.workspace.SnapshotHasher;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("runner")
class ProjectCommandsIT {
    @Autowired ProjectStore store;
    @Autowired ProjectCommandService commands;
    @Autowired ProjectCommandDispatcher dispatcher;
    @Autowired ProfileRevisionStore profiles;
    @Autowired JdbcTemplate jdbc;

    private String id() { return "project-gate-it-" + UUID.randomUUID(); }

    private ProjectStore.Detail create(String id, ProjectStore.Mode mode) {
        String spec = "# Project spec\n";
        var plan = new ProjectPlan(1, id, 1, SnapshotHasher.content(spec), List.of(
                new ProjectPlan.Step("first", "Change README", List.of("README changed"), 5,
                        List.of("README.md"), ProjectPlan.Check.TEST, Limits.codingDefaults(),
                        new ProjectPlan.ModelOptions(null, false, null, 10))));
        var created = store.createDraft(new ProjectStore.CreateDraft(id, "create-" + id,
                "Change README", spec, plan, mode));
        String profile = "profile-" + UUID.randomUUID();
        profiles.save(new OllamaProfile(profile, "ollama", "http://127.0.0.1:11434",
                "fixture-local", "a".repeat(64), 8192, 1024, 0, true, null));
        var role = new ProjectStore.RoleTerms(profile, false, null, 10);
        return store.freezeTerms(id, created.version(), new ProjectStore.ProjectTerms(role, role));
    }

    @Test void humanDecisionsRequireExactDigestAndOrder() {
        String id = id();
        var created = create(id, ProjectStore.Mode.HUMAN);
        assertThatThrownBy(() -> commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "early-plan-" + id, id, created.version(), ReviewRequest.Gate.PLAN,
                created.planSha256(), ReviewVerdict.Decision.APPROVE, null)))
                .isInstanceOf(IllegalArgumentException.class);
        var spec = new ProjectCommandService.DocumentDecision("spec-" + id, id, created.version(),
                ReviewRequest.Gate.SPEC, created.specSha256(), ReviewVerdict.Decision.APPROVE, null);
        var approvedSpec = commands.decideDocument(spec);
        assertThat(commands.decideDocument(spec)).isEqualTo(approvedSpec);
        assertThatThrownBy(() -> commands.decideDocument(new ProjectCommandService.DocumentDecision(
                spec.commandId(), id, created.version(), ReviewRequest.Gate.SPEC,
                "f".repeat(64), ReviewVerdict.Decision.APPROVE, null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(approvedSpec.status()).isEqualTo("WAITING_FOR_PLAN_REVIEW");
        assertThatThrownBy(() -> commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "stale-" + id, id, created.version(), ReviewRequest.Gate.PLAN,
                created.planSha256(), ReviewVerdict.Decision.APPROVE, null)))
                .isInstanceOf(IllegalArgumentException.class);
        var plan = commands.decideDocument(new ProjectCommandService.DocumentDecision("plan-" + id,
                id, approvedSpec.version(), ReviewRequest.Gate.PLAN,
                approvedSpec.planSha256(), ReviewVerdict.Decision.APPROVE, null));
        assertThat(plan.status()).isEqualTo("READY_TO_EXECUTE");
        assertThat(jdbc.queryForObject("select count(*) from project_step_attempt where project_id=?",
                Integer.class, id)).isZero();
    }

    @Test void recordedAgentApprovalsOpenBothDocumentGates() {
        String id = id();
        create(id, null);
        String spec = "# Project spec\n";
        ReviewRequest specRequest = ReviewRequest.spec(id, "Change README", spec);
        recordApproval(id, specRequest, 1);
        assertThat(commands.applyReviewerVerdict(specRequest,
                approval(specRequest)).status()).isEqualTo("WAITING_FOR_PLAN_REVIEW");
        ReviewRequest planRequest = ReviewRequest.plan(id, "Change README", spec,
                store.planVersions(id).getFirst().content());
        recordApproval(id, planRequest, 1);
        assertThat(commands.applyReviewerVerdict(planRequest,
                approval(planRequest)).status()).isEqualTo("READY_TO_EXECUTE");
        assertThat(jdbc.queryForObject("select count(*) from project_step_attempt where project_id=?",
                Integer.class, id)).isZero();
    }

    private ReviewVerdict approval(ReviewRequest request) {
        return new ReviewVerdict(request.gate(), request.inputSha256(),
                ReviewVerdict.Decision.APPROVE, List.of());
    }

    private void recordApproval(String id, ReviewRequest request, int gateVersion) {
        String profile = jdbc.queryForObject("select terms_json->'reviewer'->>'profileRevision' " +
                "from project_record where project_id=?", String.class, id);
        String blob = jdbc.queryForObject("select sha256 from artifact_blob limit 1", String.class);
        String invocation = "gate-" + id + "-" + request.gate();
        jdbc.update("insert into project_review_invocation(invocation_id,project_id,gate,gate_version," +
                        "plan_version,retry,input_sha256,request_blob_id,profile_revision,status," +
                        "cost_micros,ended_at) values (?,?,?,?,?,0,?,?,?,'RECORDED',0,now())",
                invocation, id, request.gate().name(), gateVersion,
                request.gate() == ReviewRequest.Gate.SPEC ? null : request.planVersion(),
                request.inputSha256(), blob, profile);
        jdbc.update("insert into project_review_verdict(invocation_id,project_id,decision," +
                        "input_sha256,verdict_json) values (?,?,'APPROVE',?,?::jsonb)",
                invocation, id, request.inputSha256(),
                new ReviewVerdictCodec().encode(approval(request)));
    }

    @Test void agentGateRequiresRecordedVerdictAndRevisionCanRepeat() {
        String id = id();
        var created = create(id, null);
        ReviewRequest request = ReviewRequest.spec(id, "Change README", "# Project spec\n");
        var verdict = new ReviewVerdict(request.gate(), request.inputSha256(),
                ReviewVerdict.Decision.REVISE, List.of(new ReviewVerdict.Finding("clarity",
                        request.specSha256(), "Specify the expected behavior")));
        assertThatThrownBy(() -> commands.applyReviewerVerdict(request, verdict))
                .isInstanceOf(IllegalArgumentException.class);
        // Task 4 persists the verdict before the gate service may apply it.
        String profile = jdbc.queryForObject("select terms_json->'reviewer'->>'profileRevision' " +
                "from project_record where project_id=?", String.class, id);
        String blob = jdbc.queryForObject("select sha256 from artifact_blob limit 1", String.class);
        String invocation = "gate-" + id;
        jdbc.update("insert into project_review_invocation(invocation_id,project_id,gate,gate_version,retry," +
                        "input_sha256,request_blob_id,profile_revision,status,cost_micros,ended_at) " +
                        "values (?,?,'SPEC',1,0,?,?,?,'RECORDED',0,now())",
                invocation, id, request.inputSha256(), blob, profile);
        jdbc.update("insert into project_review_verdict(invocation_id,project_id,decision,input_sha256,verdict_json) " +
                        "values (?,?,'REVISE',?,?::jsonb)",
                invocation, id, request.inputSha256(), new ReviewVerdictCodec().encode(verdict));
        var rejected = commands.applyReviewerVerdict(request, verdict);
        assertThat(rejected.status()).isEqualTo("NEEDS_OPERATOR");
        var revised = store.replaceSpec(id, rejected.version(), "# Clarified Project spec\n");
        assertThat(revised.planEligible()).isFalse();
        assertThat(revised.mode()).isEqualTo(ProjectStore.Mode.AGENT);
        assertThat(revised.frozen()).isTrue();
    }

    @Test void acceptedCommandCanBeDeliveredAfterRetry() {
        String id = id();
        var created = create(id, ProjectStore.Mode.HUMAN);
        var spec = new ProjectCommandService.DocumentDecision("pending-" + id, id,
                created.version(), ReviewRequest.Gate.SPEC, created.specSha256(),
                ReviewVerdict.Decision.APPROVE, null);
        commands.acceptDocument(spec);
        assertThat(store.detail(id).status()).isEqualTo("WAITING_FOR_SPEC_REVIEW");
        assertThat(jdbc.queryForObject("select delivered_at is null from project_command where command_id=?",
                Boolean.class, spec.commandId())).isTrue();
        assertThat(dispatcher.dispatchPending()).isGreaterThanOrEqualTo(1);
        assertThat(commands.decideDocument(spec).status()).isEqualTo("WAITING_FOR_PLAN_REVIEW");
        assertThat(dispatcher.deliver(spec.commandId()).status()).isEqualTo("WAITING_FOR_PLAN_REVIEW");
        assertThat(jdbc.queryForObject("select count(*) from project_event where project_id=? and " +
                "type='HUMAN_DOCUMENT_DECISION'", Integer.class, id)).isEqualTo(1);
    }

    @Test void stopAndBoundedContinuationAreDurableCommands() {
        String id = id();
        var created = create(id, ProjectStore.Mode.HUMAN);
        var rejected = commands.decideDocument(new ProjectCommandService.DocumentDecision(
                "reject-" + id, id, created.version(), ReviewRequest.Gate.SPEC,
                created.specSha256(), ReviewVerdict.Decision.REVISE, "Missing acceptance detail"));
        assertThat(store.events(id, 0).getLast().payloadJson()).contains("Missing acceptance detail");
        assertThatThrownBy(() -> commands.continueBounded(new ProjectCommandService.Continuation(
                "ineligible-" + id, id, rejected.version(), "Investigate the criteria", 1)))
                .isInstanceOf(IllegalArgumentException.class);
        jdbc.update("update project_projection set needs_operator_reason='THREE_REJECTED_ATTEMPTS' " +
                "where project_id=?", id);
        var resumed = commands.continueBounded(new ProjectCommandService.Continuation(
                "continue-" + id, id, rejected.version(), "Investigate the criteria", 1));
        assertThat(resumed.status()).isEqualTo("RESUME_REQUESTED");
        assertThatThrownBy(() -> commands.continueBounded(new ProjectCommandService.Continuation(
                "too-many-" + id, id, resumed.version(), "Try again", 4)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(commands.stop(new ProjectCommandService.Stop("stop-" + id,
                id, resumed.version())).status()).isEqualTo("STOP_REQUESTED");
    }
}
