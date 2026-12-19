package com.brianmehrman.harness.project;

import java.util.List;
import java.util.Objects;

/** Reviewer judgment only; check and evaluator outcomes remain host-owned. */
public record ReviewVerdict(ReviewRequest.Gate gate, String requestSha256, Decision decision,
        List<Finding> findings) {
    public enum Decision { APPROVE, REVISE }
    public record Finding(String criterion, String evidenceSha256, String explanation) {
        public Finding {
            if (criterion == null || criterion.isBlank() || evidenceSha256 == null ||
                    !evidenceSha256.matches("[0-9a-f]{64}") || explanation == null ||
                    explanation.isBlank() || explanation.length() > 4000)
                throw new IllegalArgumentException("Invalid reviewer finding");
        }
    }

    public ReviewVerdict {
        Objects.requireNonNull(gate);
        Objects.requireNonNull(decision);
        if (requestSha256 == null || !requestSha256.matches("[0-9a-f]{64}") ||
                findings == null || findings.size() > 64 || findings.stream().anyMatch(Objects::isNull))
            throw new IllegalArgumentException("Invalid reviewer verdict");
        findings = List.copyOf(findings);
    }
}
