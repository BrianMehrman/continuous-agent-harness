package com.brianmehrman.harness.runs;

/** Public benchmark identity used when freezing run terms. */
public interface BenchmarkDefinition {
    String benchmarkVersion();
    String starterDigest();
    String evaluatorVersion();
}
