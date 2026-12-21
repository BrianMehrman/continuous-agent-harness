package com.brianmehrman.harness.project;

import io.temporal.api.enums.v1.WorkflowIdConflictPolicy;
import io.temporal.api.enums.v1.WorkflowIdReusePolicy;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowNotFoundException;
import io.temporal.client.WorkflowOptions;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Reconciles nonterminal Projects to stable Temporal parent IDs after API interruption. */
@Component
@Profile("api")
public class ProjectParentStarter {
    private static final Logger LOG = Logger.getLogger(ProjectParentStarter.class.getName());
    private final WorkflowClient client;
    private final JdbcTemplate jdbc;
    private final String taskQueue;

    public ProjectParentStarter(WorkflowClient client, JdbcTemplate jdbc,
            @Value("${harness.temporal.task-queue:coding-v1}") String taskQueue) {
        this.client = Objects.requireNonNull(client);
        this.jdbc = Objects.requireNonNull(jdbc);
        this.taskQueue = Objects.requireNonNull(taskQueue);
    }

    public void start(String projectId) {
        boolean acknowledged = Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists(select 1 from project_parent_start where project_id=?)",
                Boolean.class, projectId));
        if (acknowledged) {
            try {
                if ("WORKFLOW_EXECUTION_STATUS_RUNNING".equals(client.newUntypedWorkflowStub(
                        ProjectWorkflow.workflowId(projectId)).describe().getStatus().name())) return;
            } catch (WorkflowNotFoundException expiredHistory) {
                // The immutable Project records still determine safe work after retention expiry.
            }
        }
        var options = WorkflowOptions.newBuilder()
                .setWorkflowId(ProjectWorkflow.workflowId(projectId)).setTaskQueue(taskQueue)
                .setWorkflowIdConflictPolicy(WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_FAIL)
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE)
                .build();
        try { WorkflowClient.start(client.newWorkflowStub(ProjectWorkflow.class, options)::run, projectId); }
        catch (WorkflowExecutionAlreadyStarted alreadyStarted) { /* Another caller started the stable parent. */ }
        jdbc.update("insert into project_parent_start(project_id) values (?) " +
                        "on conflict (project_id) do update set started_at=now()",
                projectId);
    }

    @Scheduled(fixedDelayString = "${harness.project.start-delay-ms:60000}")
    public void reconcile() {
        var pending = jdbc.queryForList("select p.project_id from project_record p " +
                "join project_projection q on q.project_id=p.project_id " +
                "where p.frozen_at is not null and q.status not in ('READY_FOR_REVIEW','STOPPED') " +
                "order by p.created_at", String.class);
        for (String projectId : pending) {
            try { start(projectId); }
            catch (RuntimeException unavailable) {
                LOG.log(Level.WARNING, "Project parent start reconciliation failed for {0}: {1}",
                        new Object[]{projectId, unavailable.getClass().getSimpleName()});
            }
        }
    }
}
