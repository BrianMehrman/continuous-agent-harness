package com.brianmehrman.harness.project;

import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.common.VersioningBehavior;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowVersioningBehavior;
import io.temporal.failure.ActivityFailure;
import java.time.Duration;
import java.util.Set;

/** Temporal owns ordering and waits; the Activity reconciles every durable host effect. */
public class ProjectWorkflowImpl implements ProjectWorkflow {
    private static final Set<String> TERMINAL = Set.of("READY_FOR_REVIEW", "STOPPED");
    private final ProjectActivities activities = Workflow.newActivityStub(ProjectActivities.class,
            ActivityOptions.newBuilder().setStartToCloseTimeout(Duration.ofMinutes(8))
                    .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(1).build()).build());
    private long wakeSequence;

    @Override public void wake() { wakeSequence++; }

    @WorkflowVersioningBehavior(VersioningBehavior.PINNED)
    @Override public String run(String projectId) {
        if (projectId == null || projectId.isBlank())
            throw new IllegalArgumentException("Project ID is required");
        int failures = 0;
        while (true) {
            long observedWake = wakeSequence;
            try {
                String state = activities.advance(projectId);
                failures = 0;
                if (TERMINAL.contains(state)) return state;
                Duration wait = switch (state) {
                    case "WAITING_FOR_SPEC_REVIEW", "WAITING_FOR_PLAN_REVIEW",
                            "AWAITING_HUMAN_STEP_REVIEW", "NEEDS_OPERATOR", "PAUSED" ->
                            Duration.ofMinutes(30);
                    case "REVIEW_PENDING" -> Duration.ofSeconds(5);
                    case "STOP_REQUESTED" -> Duration.ofSeconds(2);
                    default -> Duration.ofSeconds(10);
                };
                Workflow.await(wait, () -> wakeSequence != observedWake);
            } catch (ActivityFailure failure) {
                failures++;
                if (failures >= 3) {
                    try { activities.fail(projectId, "PARENT_ACTIVITY_FAILED"); failures = 0; }
                    catch (ActivityFailure stillUnavailable) { /* Keep the parent alive for reconciliation. */ }
                }
                Workflow.sleep(Duration.ofSeconds(5));
            }
        }
    }
}
