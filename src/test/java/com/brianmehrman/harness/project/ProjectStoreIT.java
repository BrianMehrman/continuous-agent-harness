package com.brianmehrman.harness.project;

import static org.assertj.core.api.Assertions.*;

import com.brianmehrman.harness.execution.Limits;
import com.brianmehrman.harness.model.AnthropicProfile;
import com.brianmehrman.harness.model.OllamaProfile;
import com.brianmehrman.harness.model.Prices;
import com.brianmehrman.harness.model.ProfileRevisionStore;
import com.brianmehrman.harness.runs.BlobStore;
import com.brianmehrman.harness.workspace.SnapshotHasher;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("runner")
class ProjectStoreIT {
    @Autowired ProjectStore store;
    @Autowired ProfileRevisionStore profiles;
    @Autowired BlobStore blobs;
    @Autowired JdbcTemplate jdbc;

    private String id() { return "project-it-" + UUID.randomUUID(); }

    private String localProfile() {
        String id = "profile-" + UUID.randomUUID();
        profiles.save(new OllamaProfile(id, "ollama", "http://127.0.0.1:11434", "fixture-local",
                "a".repeat(64), 8192, 1024, 0, true, null));
        return id;
    }

    private String remoteProfile() {
        String id = "profile-" + UUID.randomUUID();
        profiles.save(new AnthropicProfile(id, "anthropic", "https://api.anthropic.com",
                "fixture-remote", "test_ref", 8192, 1024, 8192,
                new Prices(1000, 1000, 0, 0), true));
        return id;
    }

    private ProjectPlan plan(String projectId, int version, String spec) {
        return new ProjectPlan(1, projectId, version, SnapshotHasher.content(spec), List.of(
                new ProjectPlan.Step("step-1", "Change the README", List.of("README explains the change"),
                        5, List.of("README.md"), ProjectPlan.Check.TEST, Limits.codingDefaults(),
                        new ProjectPlan.ModelOptions(null, false, null, 10))));
    }

    @Test void createIsIdempotentAndConflictingIdentityFails() {
        String id = id();
        var request = new ProjectStore.CreateDraft(id, "create-" + id, "Explain the project",
                "# First spec\n", plan(id, 1, "# First spec\n"), null);
        var created = store.createDraft(request);
        assertThat(created.mode()).isEqualTo(ProjectStore.Mode.AGENT);
        assertThat(created.version()).isEqualTo(1);
        assertThat(created.baseCommit()).matches("[0-9a-f]{40}");
        assertThat(created.seedSha256()).matches("[0-9a-f]{64}");
        assertThat(store.createDraft(request)).isEqualTo(created);
        assertThatThrownBy(() -> store.createDraft(new ProjectStore.CreateDraft(id, request.commandId(),
                "Different goal", request.specMarkdown(), request.plan(), null)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void specRevisionPreservesHistoryAndInvalidatesPlan() {
        String id = id();
        var created = store.createDraft(new ProjectStore.CreateDraft(id, "create-" + id,
                "Explain the project", "# First spec\n", plan(id, 1, "# First spec\n"),
                ProjectStore.Mode.HUMAN));
        var revised = store.replaceSpec(id, created.version(), "# Revised spec\n");
        assertThat(revised.mode()).isEqualTo(ProjectStore.Mode.HUMAN);
        assertThat(revised.specVersion()).isEqualTo(2);
        assertThat(revised.planEligible()).isFalse();
        assertThat(store.specVersions(id)).extracting(ProjectStore.DocumentVersion::version)
                .containsExactly(1, 2);
        assertThat(store.planVersions(id)).extracting(ProjectStore.DocumentVersion::version)
                .containsExactly(1);
        assertThatThrownBy(() -> store.replacePlan(id, revised.version(), plan(id, 2, "# First spec\n")))
                .isInstanceOf(IllegalArgumentException.class);
        var updated = store.replacePlan(id, revised.version(), plan(id, 2, "# Revised spec\n"));
        assertThat(updated.planEligible()).isTrue();
        assertThat(store.detail(id)).isEqualTo(updated);
        assertThatThrownBy(() -> store.replaceSpec(id, created.version(), "stale"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void frozenTermsAndContiguousEventsSurviveReload() {
        String id = id();
        var created = store.createDraft(new ProjectStore.CreateDraft(id, "create-" + id,
                "Explain the project", "# First spec\n", plan(id, 1, "# First spec\n"), null));
        var terms = new ProjectStore.ProjectTerms(
                new ProjectStore.RoleTerms(localProfile(), false, null, 10),
                new ProjectStore.RoleTerms(remoteProfile(), true, 500_000L, 10));
        assertThatThrownBy(() -> store.freezeTerms(id, created.version(), new ProjectStore.ProjectTerms(
                new ProjectStore.RoleTerms("missing-profile", false, null, 10), terms.reviewer())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.freezeTerms(id, created.version(), new ProjectStore.ProjectTerms(
                terms.developer(), new ProjectStore.RoleTerms(terms.reviewer().profileRevision(), false, null, 10))))
                .isInstanceOf(IllegalArgumentException.class);
        var frozen = store.freezeTerms(id, created.version(), terms);
        assertThat(frozen.frozen()).isTrue();
        assertThat(store.detail(id)).isEqualTo(frozen);
        assertThat(store.events(id, 0)).extracting(ProjectStore.Event::sequence)
                .containsExactly(1L, 2L);
        assertThat(store.events(id, 1)).extracting(ProjectStore.Event::type)
                .containsExactly("TERMS_FROZEN");
        assertThatThrownBy(() -> store.replaceSpec(id, frozen.version(), "# Too late\n"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.freezeTerms(id, frozen.version(), terms))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void concurrentDuplicateCreationReturnsSameProject() throws Exception {
        String id = id();
        var request = new ProjectStore.CreateDraft(id, "create-" + id, "Explain the project",
                "# First spec\n", plan(id, 1, "# First spec\n"), null);
        var gate = new CountDownLatch(1);
        var first = CompletableFuture.supplyAsync(() -> { await(gate); return store.createDraft(request); });
        var second = CompletableFuture.supplyAsync(() -> { await(gate); return store.createDraft(request); });
        gate.countDown();
        assertThat(first.get()).isEqualTo(second.get());
    }

    @Test void revisedSpecCanHaveAnotherReviewAndVerdictCannotCrossProjects() {
        String one = id(), two = id();
        var first = store.createDraft(new ProjectStore.CreateDraft(one, "create-" + one, "First",
                "# First spec\n", plan(one, 1, "# First spec\n"), null));
        store.createDraft(new ProjectStore.CreateDraft(two, "create-" + two, "Second",
                "# First spec\n", plan(two, 1, "# First spec\n"), null));
        var revised = store.replaceSpec(one, first.version(), "# Revised spec\n");
        String profile = localProfile();
        String blob = blobs.put("application/json", "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        for (int version : List.of(1, 2)) {
            jdbc.update("insert into project_review_invocation(invocation_id,project_id,gate,gate_version," +
                            "retry,input_sha256,request_blob_id,profile_revision,status,ended_at) " +
                            "values (?,?,'SPEC',?,0,?, ?,?,'RECORDED',now())",
                    one + "-spec-" + version, one, version, revised.specSha256(), blob, profile);
        }
        assertThatThrownBy(() -> jdbc.update("insert into project_review_verdict(" +
                        "invocation_id,project_id,decision,input_sha256,verdict_json) " +
                        "values (?,?,'APPROVE',?,'{}'::jsonb)",
                one + "-spec-1", two, revised.specSha256()))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    private static void await(CountDownLatch gate) {
        try { gate.await(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
    }
}
