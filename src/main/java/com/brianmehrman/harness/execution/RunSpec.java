package com.brianmehrman.harness.execution;

import com.fasterxml.jackson.annotation.JsonInclude;

/** Immutable workflow input. Its identity is the accepted start payload digest. */
public record RunSpec(String runId, String commandId, String inputSha256, String benchmarkVersion,
        String definitionSha256, String evaluatorVersion, String profileRevision,
        String modelDigest, String seedSnapshotSha256, Limits limits, PausePolicy pausePolicy,
        RunTerms terms, @JsonInclude(JsonInclude.Include.NON_NULL) ProjectStepTerms projectStepTerms) {
    public RunSpec(String runId, String commandId, String inputSha256, String benchmarkVersion,
            String definitionSha256, String evaluatorVersion, String profileRevision,
            String modelDigest, String seedSnapshotSha256, Limits limits, PausePolicy pausePolicy, RunTerms terms) {
        this(runId, commandId, inputSha256, benchmarkVersion, definitionSha256, evaluatorVersion,
                profileRevision, modelDigest, seedSnapshotSha256, limits, pausePolicy, terms, null);
    }
    public RunSpec(String runId, String commandId, String inputSha256, String benchmarkVersion,
            String definitionSha256, String evaluatorVersion, String profileRevision,
            String modelDigest, String seedSnapshotSha256, Limits limits, PausePolicy pausePolicy) {
        this(runId, commandId, inputSha256, benchmarkVersion, definitionSha256, evaluatorVersion,
                profileRevision, modelDigest, seedSnapshotSha256, limits, pausePolicy, null);
    }
    public RunSpec(String runId, String commandId, String inputSha256, String benchmarkVersion,
            String definitionSha256, String evaluatorVersion, String profileRevision,
            String modelDigest, String seedSnapshotSha256, Limits limits) {
        this(runId, commandId, inputSha256, benchmarkVersion, definitionSha256, evaluatorVersion,
                profileRevision, modelDigest, seedSnapshotSha256, limits, null);
    }

    public PausePolicy policy() { return pausePolicy == null ? PausePolicy.defaults() : pausePolicy; }
}
