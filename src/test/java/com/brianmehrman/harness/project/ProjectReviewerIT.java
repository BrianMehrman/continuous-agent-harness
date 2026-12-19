package com.brianmehrman.harness.project;

import static org.assertj.core.api.Assertions.*;

import com.brianmehrman.harness.model.ModelReply;
import com.brianmehrman.harness.model.AnthropicProfile;
import com.brianmehrman.harness.model.OllamaProfile;
import com.brianmehrman.harness.model.Prices;
import com.brianmehrman.harness.model.ProfileRevisionStore;
import com.brianmehrman.harness.model.ScriptedModelAdapter;
import com.brianmehrman.harness.runs.BlobStore;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("runner")
class ProjectReviewerIT {
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager manager;
    @Autowired ProfileRevisionStore profiles;
    @Autowired BlobStore blobs;
    @Autowired ProjectStore projects;

    private String id() { return "project-review-it-" + UUID.randomUUID(); }

    private String profile() {
        String id = "review-profile-" + UUID.randomUUID();
        profiles.save(new OllamaProfile(id, "ollama", "http://127.0.0.1:11434", "fixture-local",
                "a".repeat(64), 8192, 1024, 0, true, null));
        return id;
    }

    private ReviewRequest request(String id) {
        String spec = "# Review this Project\n";
        var plan = new ProjectPlan(1, id, 1,
                com.brianmehrman.harness.workspace.SnapshotHasher.content(spec), List.of(
                new ProjectPlan.Step("first", "Change README", List.of("README changed"), 5,
                        List.of("README.md"), ProjectPlan.Check.TEST,
                        com.brianmehrman.harness.execution.Limits.codingDefaults(),
                        new ProjectPlan.ModelOptions(null, false, null, 10))));
        projects.createDraft(new ProjectStore.CreateDraft(id, "create-" + id, "Review this Project",
                spec, plan, null));
        return ReviewRequest.spec(id, "Review this Project", spec);
    }

    private ProjectReviewer reviewer(ScriptedModelAdapter scripted) {
        return new ProjectReviewer(jdbc, manager, profiles, blobs, profile -> scripted);
    }

    private ProjectStore.RoleTerms freeze(String id, String profile) {
        var role = new ProjectStore.RoleTerms(profile, false, null, 10);
        projects.freezeTerms(id, projects.detail(id).version(),
                new ProjectStore.ProjectTerms(role, role));
        return role;
    }

    @Test void recordedApprovalReplaysWithoutSecondModelCall() {
        String id = id();
        ReviewRequest request = request(id);
        String profile = profile();
        var terms = freeze(id, profile);
        String approved = new ReviewVerdictCodec().encode(new ReviewVerdict(request.gate(),
                request.inputSha256(), ReviewVerdict.Decision.APPROVE, List.of()));
        var scripted = new ScriptedModelAdapter(List.of(new ModelReply(approved, List.of(),
                100L, 20L, "stop")));
        var reviewer = reviewer(scripted);
        var first = reviewer.review(request, terms);
        assertThat(first.status()).isEqualTo(ProjectReviewer.Status.APPROVED);
        assertThat(reviewer.review(request, terms)).isEqualTo(first);
        assertThat(scripted.callCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from project_review_verdict where project_id=?",
                Integer.class, id)).isEqualTo(1);
    }

    @Test void malformedVerdictsStopAfterOneRetry() {
        String id = id();
        ReviewRequest request = request(id);
        var scripted = new ScriptedModelAdapter(List.of(
                new ModelReply("not json", List.of(), null, null, "stop"),
                new ModelReply("still not json", List.of(), null, null, "stop")));
        var result = reviewer(scripted).review(request,
                freeze(id, profile()));
        assertThat(result.status()).isEqualTo(ProjectReviewer.Status.NEEDS_OPERATOR);
        assertThat(scripted.callCount()).isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(*) from project_review_invocation where project_id=?",
                Integer.class, id)).isEqualTo(2);
    }

    @Test void reviewRejectsTermsThatDifferFromFrozenProject() {
        String id = id();
        ReviewRequest request = request(id);
        String profile = profile();
        freeze(id, profile);
        var scripted = new ScriptedModelAdapter(List.of());
        assertThatThrownBy(() -> reviewer(scripted).review(request,
                new ProjectStore.RoleTerms(profile(), false, null, 10)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(scripted.callCount()).isZero();
    }

    @Test void uncertainProviderCallStopsWithoutAutomaticSecondCall() {
        String id = id();
        ReviewRequest request = request(id);
        var scripted = new ScriptedModelAdapter(List.of());
        var result = reviewer(scripted).review(request, freeze(id, profile()));
        assertThat(result.status()).isEqualTo(ProjectReviewer.Status.NEEDS_OPERATOR);
        assertThat(scripted.callCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from project_review_invocation where project_id=?",
                Integer.class, id)).isEqualTo(1);
    }

    @Test void reviewerBudgetReservesWorstCaseBeforeAnotherGate() {
        String id = id();
        ReviewRequest request = request(id);
        String remote = "review-profile-" + UUID.randomUUID();
        profiles.save(new AnthropicProfile(remote, "anthropic", "https://api.anthropic.com",
                "fixture-remote", "test_ref", 8192, 1024, 8192,
                new Prices(1_000_000, 1_000_000, 0, 0), true));
        var terms = new ProjectStore.RoleTerms(remote, true, 10_000L, 10);
        projects.freezeTerms(id, projects.detail(id).version(),
                new ProjectStore.ProjectTerms(new ProjectStore.RoleTerms(profile(), false, null, 10), terms));
        String approved = new ReviewVerdictCodec().encode(new ReviewVerdict(request.gate(),
                request.inputSha256(), ReviewVerdict.Decision.APPROVE, List.of()));
        var scripted = new ScriptedModelAdapter(List.of(new ModelReply(approved, List.of(),
                null, null, "stop")));
        var reviewer = reviewer(scripted);
        assertThat(reviewer.review(request, terms).status()).isEqualTo(ProjectReviewer.Status.APPROVED);
        var planRequest = ReviewRequest.plan(id, "Review this Project", "# Review this Project\n",
                projects.planVersions(id).getFirst().content());
        assertThat(reviewer.review(planRequest, terms).status())
                .isEqualTo(ProjectReviewer.Status.NEEDS_OPERATOR);
        assertThat(scripted.callCount()).isEqualTo(1);
    }
}
