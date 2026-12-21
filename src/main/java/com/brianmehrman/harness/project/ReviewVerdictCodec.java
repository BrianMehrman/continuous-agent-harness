package com.brianmehrman.harness.project;

import java.util.HashSet;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/** Strict verdict parsing and exact request/evidence binding. */
public final class ReviewVerdictCodec {
    private final JsonMapper json = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .build();

    public String encode(ReviewVerdict verdict) {
        if (verdict == null) throw new IllegalArgumentException("Verdict is required");
        return json.writeValueAsString(verdict);
    }

    public ReviewVerdict decode(String document, ReviewRequest request) {
        if (document == null || document.length() > 64_000 || request == null)
            throw new IllegalArgumentException("Invalid reviewer verdict");
        try {
            ReviewVerdict verdict = json.readValue(document, ReviewVerdict.class);
            if (verdict == null || verdict.gate() != request.gate() ||
                    !verdict.requestSha256().equals(request.inputSha256()) ||
                    verdict.decision() == ReviewVerdict.Decision.REVISE && verdict.findings().isEmpty())
                throw new IllegalArgumentException("Verdict does not match request");
            var evidence = new HashSet<String>();
            evidence.add(request.specSha256());
            if (request.planSha256() != null) evidence.add(request.planSha256());
            if (request.candidateSha256() != null) evidence.add(request.candidateSha256());
            request.evidence().forEach(item -> evidence.add(item.sha256()));
            for (var finding : verdict.findings()) {
                if (!request.criteria().contains(finding.criterion()) ||
                        !evidence.contains(finding.evidenceSha256()))
                    throw new IllegalArgumentException("Finding is outside review evidence");
            }
            return verdict;
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid reviewer verdict", invalid);
        }
    }
}
