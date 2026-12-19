package com.brianmehrman.harness.project;

import com.brianmehrman.harness.workspace.SnapshotHasher;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/** Canonical UTF-8 JSON for plan version 1. Ordered records and sorted allowlists define the encoding. */
public final class ProjectPlanCodec {
    private final JsonMapper json = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .build();

    public String encode(ProjectPlan plan) {
        if (plan == null) throw new IllegalArgumentException("Plan is required");
        String result = json.writeValueAsString(plan);
        // Reject malformed Unicode before computing or persisting a digest.
        SnapshotHasher.content(result);
        return result;
    }

    public ProjectPlan decode(String document) {
        if (document == null || document.length() > 1_000_000)
            throw new IllegalArgumentException("Invalid plan document");
        try {
            ProjectPlan plan = json.readValue(document, ProjectPlan.class);
            if (plan == null) throw new IllegalArgumentException("Plan is required");
            encode(plan);
            return plan;
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid plan document", invalid);
        }
    }

    public String digest(ProjectPlan plan) { return SnapshotHasher.content(encode(plan)); }
}
