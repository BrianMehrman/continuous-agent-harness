package com.brianmehrman.harness.project;

import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import io.temporal.workflow.SignalMethod;
import com.brianmehrman.harness.workspace.SnapshotHasher;

/** Durable Project parent; child runs retain their own admission and workflow identity. */
@WorkflowInterface
public interface ProjectWorkflow {
    @WorkflowMethod String run(String projectId);
    @SignalMethod void wake();

    static String workflowId(String projectId) {
        return "project-" + SnapshotHasher.content("project-parent-v1\n" + projectId);
    }
}
