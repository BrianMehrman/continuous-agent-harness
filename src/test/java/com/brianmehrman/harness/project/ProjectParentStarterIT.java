package com.brianmehrman.harness.project;

import static org.assertj.core.api.Assertions.assertThat;

import com.brianmehrman.harness.execution.Limits;
import com.brianmehrman.harness.model.OllamaProfile;
import com.brianmehrman.harness.model.ProfileRevisionStore;
import com.brianmehrman.harness.workspace.SnapshotHasher;
import io.temporal.testing.TestWorkflowEnvironment;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** A nominal Temporal start must have a durable Project receipt. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("runner")
class ProjectParentStarterIT {
    @Autowired ProjectStore projects;
    @Autowired ProfileRevisionStore profiles;
    @Autowired JdbcTemplate jdbc;

    @Test void frozenProjectStartHasStableTemporalIdentityAndReceipt() {
        String id = "parent-start-it-" + UUID.randomUUID();
        String profile = "profile-" + UUID.randomUUID();
        profiles.save(new OllamaProfile(profile,"ollama","http://127.0.0.1:11434",
                "fixture-local","a".repeat(64),8192,1024,0,true,null));
        String spec = "# Project spec\n";
        ProjectPlan plan = new ProjectPlan(1,id,1,SnapshotHasher.content(spec),List.of(
                new ProjectPlan.Step("first","Change README",List.of("README changed"),5,
                        List.of("README.md"),ProjectPlan.Check.TEST,Limits.codingDefaults(),
                        new ProjectPlan.ModelOptions(null,false,null,10))));
        var draft = projects.createDraft(new ProjectStore.CreateDraft(id,"create-" + id,
                "Change README",spec,plan,ProjectStore.Mode.HUMAN));
        var role = new ProjectStore.RoleTerms(profile,false,null,10);
        projects.freezeTerms(id,draft.version(),new ProjectStore.ProjectTerms(role,role));
        try (var temporal = TestWorkflowEnvironment.newInstance()) {
            temporal.start();
            var client = temporal.getWorkflowClient();
            new ProjectParentStarter(client,jdbc,"project-starter-it").start(id);
            assertThat(client.newUntypedWorkflowStub(ProjectWorkflow.workflowId(id))
                    .describe().getStatus().name()).isEqualTo("WORKFLOW_EXECUTION_STATUS_RUNNING");
            assertThat(jdbc.queryForObject("select count(*) from project_parent_start where project_id=?",
                    Integer.class,id)).isEqualTo(1);
        }
    }
}
