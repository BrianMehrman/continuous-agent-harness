package com.brianmehrman.harness.project;

import com.brianmehrman.harness.execution.Limits;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** Immutable, versioned input to a Project. Step order is significant. */
public record ProjectPlan(int schemaVersion, String projectId, int version, String specSha256,
        List<Step> steps) {
    public ProjectPlan {
        if (schemaVersion != 1 || !id(projectId) || version < 1 ||
                specSha256 == null || !specSha256.matches("[0-9a-f]{64}") ||
                steps == null || steps.isEmpty() || steps.size() > 128 ||
                steps.stream().anyMatch(Objects::isNull))
            throw new IllegalArgumentException("Invalid project plan");
        steps = List.copyOf(steps);
        var ids = new HashSet<String>();
        for (Step step : steps) {
            if (!ids.add(step.id())) throw new IllegalArgumentException("Duplicate step ID");
        }
    }

    public enum Check { BUILD, TEST }

    public record Step(String id, String goal, List<String> criteria, int estimatedTurns,
            List<String> allowedPaths, Check requiredCheck, Limits limits, ModelOptions modelOptions) {
        public Step {
            if (!ProjectPlan.id(id) || !text(goal) || criteria == null || criteria.isEmpty() ||
                    criteria.size() > 64 || criteria.stream().anyMatch(value -> !text(value)) ||
                    new HashSet<>(criteria).size() != criteria.size() || requiredCheck == null ||
                    limits == null || modelOptions == null || estimatedTurns < 1 ||
                    estimatedTurns > limits.modelTurns())
                throw new IllegalArgumentException("Invalid project step");
            criteria = List.copyOf(criteria);
            allowedPaths = new StepPathPolicy(allowedPaths).entries();
        }
    }

    /** The selected profile is resolved and frozen by the host before execution. */
    public record ModelOptions(String profileRevision, boolean allowRemote, Long costLimitMicros,
            int costBufferPercent) {
        public ModelOptions {
            if (profileRevision != null && !text(profileRevision) ||
                    costLimitMicros != null && costLimitMicros <= 0 ||
                    costBufferPercent < 0 || costBufferPercent > 50)
                throw new IllegalArgumentException("Invalid model options");
        }
    }

    private static boolean id(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    }

    private static boolean text(String value) {
        return value != null && !value.isBlank() && value.length() <= 16_000;
    }
}
