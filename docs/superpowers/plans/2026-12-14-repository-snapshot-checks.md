# Repository Snapshot Checks Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let this harness's imported repository snapshot complete host-owned build and test checks while keeping benchmark evaluator code private.

**Architecture:** Move the evaluation interface and result record to `execution/`. Introduce a narrow `runs/BenchmarkDefinition` interface so `RunCommandService` no longer imports the private `TaskTrackerDefinition`. Keep the blanket benchmark exclusion and include moved contracts in the evaluator source digest.

**Tech Stack:** Java 21, Spring Boot 4.1.1, Gradle wrapper, pinned Docker repository runner.

**Spec:** [Repository snapshot checks design](../specs/2026-12-14-repository-snapshot-checks-design.md)

## Global Constraints

- Keep `TaskTrackerEvaluator`, `TaskTrackerCases`, `TaskTrackerDefinition.CASES`, and private fixtures outside repository snapshots and model context.
- Preserve the `repository-v1` intake and trusted build/test receipts; do not change evaluator verdict semantics, run state, migrations, or the M3 roadmap.
- Use the committed Gradle wrapper. Do not add recovery, race, or deployment-continuity tests.
- Record command, date, commit, and environment for each pass/fail claim. Do not run a live model experiment.

## Review Focus

1. A new source reference to an excluded benchmark implementation should fail the filtered snapshot compile, rather than silently pass the ordinary application build. Task 2 runs the repository runner on the filtered source.
2. Benchmark cases, evaluator implementation, and private test fixtures must remain excluded. Task 1 adds a source-boundary test and extends the path-policy assertions; Task 2 inspects the staged source list.
3. Existing benchmark start must still freeze its version, starter and evaluator identities. Task 1 uses the existing command and evaluator tests after the type split.
4. Changing a moved evaluation contract must still change evaluator source provenance. Task 1 adds both files to the `build.gradle` digest inputs; Task 2 checks the generated digest.
5. A repository `BUILD` or `TEST` failure must remain visible as a failed host receipt, never a model-declared pass. Task 2 retains and runs the existing scripted repository task test if its services are available.

---

### Task 1: Separate shared contracts from private evaluator code

**Files:**
- Move: `src/main/java/com/brianmehrman/harness/benchmark/{Evaluator,Evaluation}.java` to `src/main/java/com/brianmehrman/harness/execution/`
- Create: `src/main/java/com/brianmehrman/harness/runs/BenchmarkDefinition.java`
- Modify: `src/main/java/com/brianmehrman/harness/benchmark/{TaskTrackerDefinition,TaskTrackerEvaluator}.java`
- Modify: `src/main/java/com/brianmehrman/harness/execution/{RunActivitiesImpl,ToolRouter}.java`
- Modify: `src/main/java/com/brianmehrman/harness/runs/RunCommandService.java`
- Modify: `build.gradle`
- Create test: `src/test/java/com/brianmehrman/harness/benchmark/RepositorySnapshotBoundaryTest.java`
- Modify tests: `src/test/java/com/brianmehrman/harness/{execution/ToolRouterTest.java,execution/RepositoryTaskIT.java,benchmark/TaskTrackerEvaluatorIT.java,workspace/WorkspacePathPolicyTest.java}`

**Interfaces:** `runs.BenchmarkDefinition` exposes `benchmarkVersion()`, `starterDigest()`, and `evaluatorVersion()` as `String`; `TaskTrackerDefinition` implements it. `execution.Evaluator.evaluate(...)` and `execution.Evaluation` retain their current signatures and JSON fields.

- [ ] **Step 1: Write a source-boundary test and extend the path-policy test.** In `RepositorySnapshotBoundaryTest`, scan allowed production Java files for imports of `com.brianmehrman.harness.benchmark` and assert none remain. In `WorkspacePathPolicyTest`, assert that the three new public contract paths are allowed while benchmark evaluator, definition, cases, and fixtures are denied.
- [ ] **Step 2: Run the source-boundary test before the move.** `./gradlew test --offline --tests 'com.brianmehrman.harness.benchmark.RepositorySnapshotBoundaryTest'`; expect failure listing `RunCommandService`, `RunActivitiesImpl`, and `ToolRouter` as importing excluded benchmark types.
- [ ] **Step 3: Move the two types and add `BenchmarkDefinition`.** Change `RunCommandService` constructor/field to the interface; update imports in production and tests. Keep the private definition's case list and implementation in `benchmark/`.
- [ ] **Step 4: Preserve evaluator provenance.** Add the two moved Java files to `evaluatorInputs` in `build.gradle`, alongside the existing benchmark and runner inputs.
- [ ] **Step 5: Run focused unit checks.** `./gradlew test --offline --tests 'com.brianmehrman.harness.benchmark.RepositorySnapshotBoundaryTest' --tests 'com.brianmehrman.harness.workspace.WorkspacePathPolicyTest' --tests 'com.brianmehrman.harness.execution.ToolRouterTest'`; expect pass. Run `./gradlew test --offline` for the full unit suite; report the exact result.
- [ ] **Step 6: Inspect the changed-file list and diff.** Verify only the intended package moves, imports, digest input, and focused tests changed.

### Task 2: Demonstrate filtered repository checks and record evidence

**Files:**
- Modify: `docs/STATUS.md` with results, limits, and next action.
- Modify: this plan's checkboxes and verification record.
- Optional focused test change: `src/test/java/com/brianmehrman/harness/execution/RepositoryTaskIT.java` only if source inspection reveals an existing assertion that misstates check outcomes.

**Interfaces:** Consumes Task 1's package split and existing `RepositorySourceImporter`/`RepositoryWorkspacePolicy`; produces a recorded build/test result tied to the current commit and pinned image ID.

- [ ] **Step 1: Assemble the filtered snapshot from the feature branch.** Use tracked files from this checkout and the same extensions, limits, and benchmark exclusion as `RepositorySourceImporter.allowed`; save the file list in a temporary directory outside the repository. Confirm no `benchmark/` Java or fixture path entered it.
- [ ] **Step 2: Run `jar` and `test` against that source in the pinned repository image.** Use the image ID in `runner/repository-image.lock`, the committed `runner/repository-build.gradle`, network disabled, and a temporary input mount. Record the exact Docker commands, exit codes, and relevant bounded output. If Docker or the image is unavailable, record that blocker; do not infer a pass.
- [ ] **Step 3: If PostgreSQL, Temporal, Docker, and the pinned image are already available, run `./gradlew integrationTest --offline --tests 'com.brianmehrman.harness.execution.RepositoryTaskIT'`.** This existing test intentionally keeps a failed check visible; it does not replace Step 2's positive build/test proof. Do not start persistent services solely for this optional check without recording ownership and cleanup.
- [ ] **Step 4: Update `docs/STATUS.md`.** Record the actual verification commands, branch commit, observed check results, remaining limits, and the M3-spec next step only after the LAB-02 result is established. Do not mark a sprint package closed before merge.
- [ ] **Step 5: Review the complete diff and Git status.** Check documentation links and privacy paths; leave any unrelated resources and user changes untouched.
