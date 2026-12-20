package com.brianmehrman.harness.execution;

import java.util.List;
import com.fasterxml.jackson.annotation.JsonInclude;

/** Parent-owned identity and frozen criteria for one developer child. */
public record ProjectStepTerms(String projectId, String executionId, int planVersion, String planSha256,
        String specSha256, String stepId, int attempt, String originalSeedSha256,
        List<String> criteria, List<String> allowedPaths, String requiredCheck,
        @JsonInclude(JsonInclude.Include.NON_NULL) String guidance) {
    public ProjectStepTerms {
        if (projectId == null || projectId.isBlank() ||
                executionId == null || !executionId.matches("[0-9a-f]{64}") || planVersion < 1 ||
                planSha256 == null || !planSha256.matches("[0-9a-f]{64}") ||
                specSha256 == null || !specSha256.matches("[0-9a-f]{64}") ||
                stepId == null || stepId.isBlank() || attempt < 1 ||
                originalSeedSha256 == null || !originalSeedSha256.matches("[0-9a-f]{64}") ||
                criteria == null || criteria.isEmpty() || allowedPaths == null ||
                requiredCheck == null) throw new IllegalArgumentException("Invalid Project step terms");
        criteria = List.copyOf(criteria);
        allowedPaths = List.copyOf(allowedPaths);
        if (guidance != null && (guidance.isBlank() || guidance.length() > 4000))
            throw new IllegalArgumentException("Invalid bounded operator guidance");
    }
}
