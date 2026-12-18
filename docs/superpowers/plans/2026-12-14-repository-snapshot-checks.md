# Repository Snapshot Checks (LAB-02) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let this harness's imported repository snapshot complete host-owned build and test checks while keeping benchmark evaluator code private, then verify a successful check in the console after merge.

**Architecture:** Move the evaluation interface and result record to `execution/`. Introduce a narrow `runs/BenchmarkDefinition` interface so `RunCommandService` no longer imports the private `TaskTrackerDefinition`. Keep the blanket benchmark exclusion and include moved contracts in the evaluator source digest.

**Tech Stack:** Java 21, Spring Boot 4.1.1, Gradle wrapper, pinned Docker repository runner.

**Spec:** [Repository snapshot checks design](../specs/2026-12-14-repository-snapshot-checks-design.md)

## Global Constraints

- Keep `TaskTrackerEvaluator`, `TaskTrackerCases`, `TaskTrackerDefinition.CASES`, and private fixtures outside repository snapshots and model context.
- Keep `src/test/resources` excluded; embed the two small public Ollama response fixtures in their test source instead of widening the snapshot policy.
- Preserve the `repository-v1` intake and trusted build/test receipts; do not change evaluator verdict semantics, run state, migrations, or the M3 roadmap.
- Use the committed Gradle wrapper. Do not add recovery, race, or deployment-continuity tests.
- Record command, date, commit, and environment for each pass/fail claim. Do not run a live model experiment.

## Review Focus

1. A new production or test source reference to an excluded benchmark implementation should fail the source-boundary test or filtered snapshot compile. Tasks 1 and 2 check both.
2. Benchmark cases, evaluator implementation, and private test fixtures must remain excluded. Task 1 adds a source-boundary test and extends the path-policy assertions; Task 2 inspects the staged source list.
3. Existing benchmark start must still freeze its version, starter and evaluator identities. Task 1 uses the existing command and evaluator tests after the type split.
4. Changing a moved evaluation contract must still change evaluator source provenance. Task 1 adds both files to the `build.gradle` digest inputs; Task 2 checks the generated digest.
5. A repository `BUILD` or `TEST` failure must remain visible as a failed host receipt, never a model-declared pass. Task 2 retains and runs the existing scripted repository task test if its services are available; Task 3 requires a successful post-merge console receipt before closure.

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
- Modify tests: `src/test/java/com/brianmehrman/harness/{execution/ToolRouterTest.java,execution/RepositoryTaskIT.java,benchmark/TaskTrackerEvaluatorIT.java,workspace/WorkspacePathPolicyTest.java,model/OllamaAdapterTest.java}`
- Delete: `src/test/resources/model/fixtures/{native-write-file-response,multiple-tool-response}.json` after embedding their contents in `OllamaAdapterTest`

**Interfaces:** `runs.BenchmarkDefinition` exposes `benchmarkVersion()`, `starterDigest()`, and `evaluatorVersion()` as `String`; `TaskTrackerDefinition` implements it. `execution.Evaluator.evaluate(...)` and `execution.Evaluation` retain their current signatures and JSON fields.

- [x] **Step 1: Write a source-boundary test and extend the path-policy test.** In `RepositorySnapshotBoundaryTest`, scan allowed production and test Java files for imports of `com.brianmehrman.harness.benchmark` and assert none remain. In `WorkspacePathPolicyTest`, assert that the three new public contract paths are allowed while benchmark evaluator, definition, cases, and fixtures are denied.
- [ ] **Step 2: Run the source-boundary test before the move.** `./gradlew test --offline --tests 'com.brianmehrman.harness.benchmark.RepositorySnapshotBoundaryTest'`; expect failure listing `RunCommandService`, `RunActivitiesImpl`, `ToolRouter`, `ToolRouterTest`, and `RepositoryTaskIT` as importing excluded benchmark types.
- [x] **Step 3: Move the two types and add `BenchmarkDefinition`.** Change `RunCommandService` constructor/field to the interface; update imports in production and tests. Keep the private definition's case list and implementation in `benchmark/`.
- [x] **Step 4: Preserve evaluator provenance.** Add the two moved Java files to `evaluatorInputs` in `build.gradle`, alongside the existing benchmark and runner inputs.
- [x] **Step 5: Embed the two small Ollama response fixtures in `OllamaAdapterTest` and remove their resource files.** Keep the test responses unchanged so the existing adapter assertions still exercise the same native tool-call shapes. Leave unrelated and private resources excluded.
- [x] **Step 6: Run focused unit checks.** `./gradlew test --offline --tests 'com.brianmehrman.harness.benchmark.RepositorySnapshotBoundaryTest' --tests 'com.brianmehrman.harness.workspace.WorkspacePathPolicyTest' --tests 'com.brianmehrman.harness.execution.ToolRouterTest' --tests 'com.brianmehrman.harness.model.OllamaAdapterTest'`; expect pass. Run `./gradlew test --offline` for the full unit suite; report the exact result.
- [x] **Step 7: Inspect the changed-file list and diff.** Verify only the intended package moves, imports, digest input, fixture relocation, and focused tests changed.

### Task 2: Demonstrate filtered repository checks and record evidence

**Files:**
- Modify: `docs/STATUS.md` with results, limits, and next action.
- Modify: this plan's checkboxes and verification record.
- Optional focused test change: `src/test/java/com/brianmehrman/harness/execution/RepositoryTaskIT.java` only if source inspection reveals an existing assertion that misstates check outcomes.

**Interfaces:** Consumes Task 1's package split and existing `RepositorySourceImporter`/`RepositoryWorkspacePolicy`; produces a recorded build/test result tied to the current commit and pinned image ID.

- [x] **Step 1: Assemble the filtered snapshot from the feature branch.** Use tracked files from this checkout and the same extensions, limits, and benchmark exclusion as `RepositorySourceImporter.allowed`; save the file list in a temporary directory outside the repository. Confirm no `benchmark/` Java or fixture path entered it.
- [x] **Step 2: Run `jar` and `test` against that source in the pinned repository image.** Use the image ID in `runner/repository-image.lock`, the committed `runner/repository-build.gradle`, network disabled, and a temporary input mount. Record the exact Docker commands, exit codes, and relevant bounded output. If Docker or the image is unavailable, record that blocker; do not infer a pass. Completed on 2026-12-17 under the owner-approved 2 GiB/512-process trial limits; see the verification record below.
- [ ] **Step 3: If PostgreSQL, Temporal, Docker, and the pinned image are already available, run `./gradlew integrationTest --offline --tests 'com.brianmehrman.harness.execution.RepositoryTaskIT'`.** This existing test intentionally keeps a failed check visible; it does not replace Step 2's positive build/test proof. Do not start persistent services solely for this optional check without recording ownership and cleanup.
- [x] **Step 4: Update `docs/STATUS.md`.** Record the actual verification commands, branch commit, observed check results, and the pending post-merge console check. Keep LAB-02 open and leave the M3-spec next step conditional until that check succeeds. This is an M2 follow-up, not a newly scoped sprint; do not add a sprint row or mark a package closed before merge.
- [x] **Step 5: Review the complete diff and Git status.** Check documentation links and privacy paths; leave any unrelated resources and user changes untouched.

### Task 3: Confirm the console path after the PR merges

**Files:**
- Modify: `docs/STATUS.md` on a new follow-up branch only after observing the result; update the lab's LAB-01 source map in a separate lab documentation branch because moved file links will be stale.

**Interfaces:** Consumes the merged harness `main`, existing repository intake limited to local `main`, and host-owned check receipts.

- [ ] **Step 1: Confirm the PR merged and update the primary checkout to the new `main`.** Verify both local and remote commits and preserve unrelated changes.
- [ ] **Step 2: Run a bounded repository task from the console against local `main`.** Use an approved model/profile and limits if a live call is needed; no live run is authorized by this plan alone. Request that authorization only after the pre-merge work and exact trial conditions are ready.
- [ ] **Step 3: Inspect the console's actual `BUILD` or `TEST` receipt.** Require `SUCCEEDED`, exit 0, the expected snapshot digest, and a visible check event; Ready for review alone does not count.
- [ ] **Step 4: Create a focused follow-up branch and record command, date, commits, profile, limits, receipt, and remaining uncertainty in `docs/STATUS.md`; integrate that handoff through a PR.** Only then mark the LAB-02 console demonstration complete and proceed to the M3 spec. Recheck and repair the LAB-01 source links in a separate lab branch and PR.

## Verification record — 2026-12-15

Branch HEAD was `37ddb6bfe85f71541d6a82f147d2031bdd4e476f`; the implementation was uncommitted when checked. Host: macOS, Java 21 at `/opt/homebrew/Cellar/openjdk@21/21.0.12.1/libexec/openjdk.jdk/Contents/Home`, Gradle wrapper 9.8.0. The pre-move `./gradlew test --offline --tests 'com.brianmehrman.harness.benchmark.RepositorySnapshotBoundaryTest'` could not resolve uncached Spring Boot 4.1.1, so the expected red assertion was not observed. After the move, `./gradlew test --tests 'com.brianmehrman.harness.benchmark.RepositorySnapshotBoundaryTest' --tests 'com.brianmehrman.harness.workspace.WorkspacePathPolicyTest' --tests 'com.brianmehrman.harness.execution.ToolRouterTest' --tests 'com.brianmehrman.harness.model.OllamaAdapterTest'` passed, followed by `./gradlew test --offline` passing. The generated evaluator digest `091b1d3aca8ca2ffd82624ad0720368dd2e94011ba788953c689323eb3abb8ed` matched an independent SHA-256 calculation over its 19 configured source inputs.

The filtered working-tree source matched `RepositorySourceImporter.allowed` file types and exclusions, with `RepositoryWorkspacePolicy` limits: 193 UTF-8 files, 1,242,405 bytes, no `benchmark/` path or test resource. The temporary input was `/tmp/lab02-snapshot-2jdky78j`; the image was `sha256:110814462406fbbddbcad02fecf2996d8965a8e3c6c43b106a58b69a8ee430a1`. The production-limit Docker invocation used `--rm --pull never --network none --read-only --user 1000:1000 --cpus 2 --memory 1g --memory-swap 1g --pids-limit 128 --cap-drop ALL --security-opt no-new-privileges:true`, a read-only input bind, and 512 MiB `/work` and 64 MiB `/tmp` tmpfs mounts. The image's trusted Gradle project files and offline cache were copied into `/work`. `/opt/gradle/bin/gradle --offline --no-daemon --console=plain --max-workers=1 jar --project-cache-dir /work/cache -p /work/project` exited 0. The corresponding separate `test` command exited 1 after `compileTestJava`: Gradle reported a disappeared daemon.

Diagnostic `test` repeats kept the same filtered source, pinned image, disabled network, and Gradle command. At `--memory 2g --pids-limit 128`, it exited 1 with `OutOfMemoryError: unable to create native thread`, naming `grpc-default-executor` and `worker-heartbeat-default`. At `--memory 1g --pids-limit 512`, the daemon disappeared again. At `--memory 2g --pids-limit 512`, `test` exited 0. The higher-limit result does not satisfy the production check. No PostgreSQL/Temporal integration test or console check was run. Task 2 Step 2 and post-merge acceptance remain open pending a reviewed resource-budget remedy.

## Verification record — 2026-12-17

Brian approved trying 2 GiB memory and 512 processes for the repository runner. Branch HEAD remains `37ddb6bfe85f71541d6a82f147d2031bdd4e476f` with uncommitted LAB-02 changes; this is a working-tree result, not a frozen commit. A focused `DockerCommandClientTest` assertion first failed to compile because `resourceLimits(boolean)` did not exist, then passed after the launcher change. `JAVA_HOME=/opt/homebrew/Cellar/openjdk@21/21.0.12.1/libexec/openjdk.jdk/Contents/Home ./gradlew test --offline` passed the full host unit suite. The launcher selects `--memory 2g --memory-swap 2g --pids-limit 512` only for repository checks; benchmark and evaluator containers retain `1g/1g/128`. The pinned repository image and its inherited `runner/commands.json` were not rebuilt; the host launcher sets the actual container limits.

The filtered working-tree snapshot captured after the launcher and test edits, before this documentation update, contained 193 UTF-8 files and 1,247,790 bytes; `SnapshotHasher.snapshot` format yielded `a5a28c74fd8ae780533ea763d1607964f3afac7ca6c5bb4548a7851121b11d17`. No `benchmark/` Java or `src/test/resources` paths entered it. It was mounted read-only from a temporary directory under the system temp folder. In separate disposable containers using image `sha256:110814462406fbbddbcad02fecf2996d8965a8e3c6c43b106a58b69a8ee430a1`, both `jar` and `test` exited 0 and reported `BUILD SUCCESSFUL`. Each invocation used `docker run --rm --pull never --network none --read-only --user 1000:1000 --cpus 2 --memory 2g --memory-swap 2g --pids-limit 512 --cap-drop ALL --security-opt no-new-privileges:true`, a read-only source bind, 512 MiB `/work` and 64 MiB `/tmp` tmpfs mounts, and the pinned image's trusted offline Gradle project and cache copied to `/work`. The fixed task command was `/opt/gradle/bin/gradle --offline --no-daemon --console=plain --max-workers=1 {jar|test} --project-cache-dir /work/cache -p /work/project` with `GRADLE_USER_HOME=/work/gradle-home`.

This manual check is not a persisted `DockerCommandClient` receipt or a post-merge console observation. PostgreSQL and Temporal were not both available, so the optional `RepositoryTaskIT` was not run. No live model or task-tracker benchmark ran. The branch still needs full diff review and a PR; LAB-02 remains open until a successful console receipt is observed after merge.
