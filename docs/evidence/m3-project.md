# M3 Project workflow verification

Date: 2026-12-20 (CST). Implementation branch: `codex/m3-project-workflow`. Code head for the final checks: `d3f679b`; `origin/main` remained `205e37a`. This is local, unmerged work.

## Environment and checks

macOS Darwin 27.0.0 arm64; Java 21.0.12.1 from Homebrew, Node 22.23.4, npm 10.9.9, Python 3.14.6, Docker 29.6.2, Compose 5.3.1. Local PostgreSQL 17 and Temporal ran in the repository's Compose project with its existing volume. Both immutable runner image IDs in `runner/image.lock` and `runner/repository-image.lock` were present. The `harness` Temporal namespace existed. Gradle used the committed wrapper, offline dependencies, and Java 21. The commands below were run from the repository root.

| Code | Command | Result |
| --- | --- | --- |
| `84292ca` | `JAVA_HOME=/opt/homebrew/Cellar/openjdk@21/21.0.12.1/libexec/openjdk.jdk/Contents/Home ./gradlew integrationTest --tests 'com.brianmehrman.harness.api.ProjectApiIT' --tests 'com.brianmehrman.harness.project.ProjectWorkflowIT' --offline` | Passed after Task 10 reviewer fixes. The API test checks the action list and scoped final diff; the workflow test checks query visibility of JSON uncertainty. |
| `84292ca` | `npm --prefix web test` and `npm --prefix web run build` | Passed: 8 UI tests; TypeScript and Vite production build. |
| `d3f679b` | `python3 -m unittest scripts/test_harness.py` | Passed: 15 tests. Python emitted a resource warning from a mocked HTTP 503 fixture. |
| `d3f679b` | `npm --prefix web run build` | Passed: 8 UI tests; TypeScript and Vite production build. |
| `d3f679b` | `JAVA_HOME=/opt/homebrew/Cellar/openjdk@21/21.0.12.1/libexec/openjdk.jdk/Contents/Home HARNESS_RUNNER_IMAGE=sha256:d23f21b02cef0ea7be5c77eeb7cb1c18694952b9278db8264c4a3661de8d7b02 HARNESS_REPOSITORY_RUNNER_IMAGE=sha256:110814462406fbbddbcad02fecf2996d8965a8e3c6c43b106a58b69a8ee430a1 ./gradlew build --offline` | Passed in 5m 27s: 112 unit tests and 58 integration tests discovered; zero failures/errors. One integration test skipped: the opt-in `LocalOllamaProbeIT` because `HARNESS_OLLAMA_MODEL` was unset. Both image values came from the committed lock files. |

## Bounded scripted Project journey

`ProjectWorkflowIT.agentGatesCorrectionThenSecondStepAdvanceAcceptedSnapshotInOrder` uses an explicit `AGENT` Project, a separate scripted reviewer adapter, a fake child gateway, and synthetic successful check receipts. It runs the host Project Activities and PostgreSQL records. The reviewer approves the exact spec and plan before child intake; its first step verdict is `REVISE`, the correction begins from the rejected candidate, and its `APPROVE` advances the accepted snapshot before the second child starts. A second `APPROVE` yields `READY_FOR_REVIEW`. The test reloads durable Project detail, review request blobs, attempts, receipts, events, and final diff. It verifies that the request blobs bind the spec, plan, and corrected candidate digests; the final `BUILD` receipt binds the final candidate and is successful and non-uncertain. An extra display regression temporarily sets `result_json.uncertain=true`, verifies the query reflects it, then restores and rechecks the durable record.

`ProjectApiIT` separately tests omitted-mode creation defaults to `AGENT`. `ProjectWorkflowIT.humanDocumentGatesWaitAndCandidateNeedsExactDecision` exercises `HUMAN` document gates and rejection of a stale candidate digest; `thirdRejectionPausesAndBoundedAuthorizationAllowsOnlyTwoMoreAttempts` checks the hard stop, blocked fourth intake, and explicit bounded operator guidance. `web/test/project-detail.test.mjs` checks browser graph ordering, available controls in each mode, hard-stop information, reload-derived rendering, and the `READY_FOR_REVIEW` wording. These are separate focused tests, not one browser-driven run.

The two scripted steps each estimate 5 turns and freeze `Limits.codingDefaults()`: at most 40 model turns, 100 tool calls, 80 model attempts, 2 attempts per turn, 2 runner attempts, 180 seconds per model attempt, 120 seconds per build/test, 180 seconds per evaluation, 10 seconds per file operation, and 30 minutes per run. Both role terms use a local fixture Ollama profile (`fixture-local`), `allowRemote=false`, no cost limit, and a 10% cost buffer. The script does not invoke that model. The hard-stop test grants exactly two extra attempts after three rejected attempts and passes the guidance text into the next child spec.

Generated IDs from the passing `ProjectWorkflowIT` XML on `d3f679b`:

| Scenario | Project and evidence IDs |
| --- | --- |
| Two-step agent journey | Project `workflow-it-95ff1532-2164-4645-b751-6322365f53c4`; first run `run-fdee97c3bf1ca7db0b2d8d923c60228978d1cfca0d262291f263bdbfb154345c`; correction `run-3f46945fefb2f9b8b616f0d567820a647831b827fd66a8ed55d3acd7f6f9fd71`; second step `run-226fbff1dfbb844308169cd0da53bdf3254b989695c38d99b761ee919cffc091`; accepted snapshot `4b76d45fb95cec83cfa6efd819e3f5d47ed70d46853c4b273df7d9c7914ffe25`; final scripted check `check-c509fd55-db51-4419-a7a0-e47b60255de1`. |
| Human gate | Project `workflow-it-fe50ffa7-9930-4b1e-b39d-28a656f15a02`; reviewed candidate `e29676a9b0107f3d717efc889e6c5da2d200a58a6aaa4a9456153cc588d0f00a`. |
| Three-rejection stop | Project `workflow-it-6cd0fa82-ef45-48db-8da2-7e4560220b4c`; bounded continuation run `run-70ce45767b6e6c6c19f5eda1cd4fab086456d714c6a00f048c6eb9b9b38e2fca`. |

## Limits and handoff

The scripted child gateway does not start a real Temporal child or call a model. Its receipt is inserted directly rather than produced by the Docker runner; the test verifies the Project gate and references, not check execution. The full build exercises the existing Temporal and Docker main-feature integration suites separately. No live Ollama Project journey, browser visual smoke, evaluator acceptance, or deployment continuity run was performed. The scripted result is not evidence of model quality or M7 benchmark acceptance. A merged PR and owner review are still required before Sprint 04 packages are marked done. M3 is not closed by this local evidence alone.

`git diff --check` and `git diff --cached --check` passed on the final documentation edit. Relative Markdown links in `docs/STATUS.md`, `docs/api.md`, and this file resolved locally. The staged paths were only `docs/STATUS.md` and this evidence file; a staged-diff scan for credential assignments, private-key headers, and key-like values found no matches. The staged diff was inspected before the handoff commit.
