package com.brianmehrman.harness.project;

import io.temporal.client.WorkflowClient;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("api | worker")
public class TemporalProjectWake implements ProjectWake {
    private final WorkflowClient client;

    public TemporalProjectWake(WorkflowClient client) { this.client = client; }

    @Override public void wake(String projectId) {
        client.newWorkflowStub(ProjectWorkflow.class, ProjectWorkflow.workflowId(projectId)).wake();
    }
}
