package com.brianmehrman.harness.project;

import static org.junit.jupiter.api.Assertions.*;

import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProjectWorkflowTest {
    @Test void parentWaitsAndAdvancesWithoutTakingChildAdmission() {
        var fixture = new ScriptedActivities(List.of("WAITING_FOR_SPEC_REVIEW",
                "WAITING_FOR_PLAN_REVIEW", "RUNNING", "READY_FOR_REVIEW"));
        try (var environment = TestWorkflowEnvironment.newInstance()) {
            var worker = environment.newWorker("project-test");
            worker.registerWorkflowImplementationTypes(ProjectWorkflowImpl.class);
            worker.registerActivitiesImplementations(fixture);
            environment.start();
            var parent = environment.getWorkflowClient().newWorkflowStub(ProjectWorkflow.class,
                    WorkflowOptions.newBuilder().setWorkflowId("project-test-1")
                            .setTaskQueue("project-test").build());
            assertEquals("READY_FOR_REVIEW", parent.run("project-test-1"));
            assertEquals(List.of("project-test-1", "project-test-1", "project-test-1",
                    "project-test-1"), fixture.calls);
        }
    }

    @Test void hardStopWaitsForBoundedContinuation() {
        var fixture = new ScriptedActivities(List.of("RUNNING", "NEEDS_OPERATOR",
                "NEEDS_OPERATOR", "RESUME_REQUESTED", "READY_FOR_REVIEW"));
        try (var environment = TestWorkflowEnvironment.newInstance()) {
            var worker = environment.newWorker("project-stop-test");
            worker.registerWorkflowImplementationTypes(ProjectWorkflowImpl.class);
            worker.registerActivitiesImplementations(fixture);
            environment.start();
            var parent = environment.getWorkflowClient().newWorkflowStub(ProjectWorkflow.class,
                    WorkflowOptions.newBuilder().setWorkflowId("project-test-2")
                            .setTaskQueue("project-stop-test").build());
            assertEquals("READY_FOR_REVIEW", parent.run("project-test-2"));
            assertEquals(5, fixture.calls.size());
        }
    }

    private static final class ScriptedActivities implements ProjectActivities {
        private final List<String> states;
        private final List<String> calls = new ArrayList<>();
        private ScriptedActivities(List<String> states) { this.states = states; }
        @Override public String advance(String projectId) {
            calls.add(projectId);
            return states.get(Math.min(calls.size() - 1, states.size() - 1));
        }
        @Override public String fail(String projectId, String reason) { return "NEEDS_OPERATOR"; }
    }
}
