# M3 Project Workflow Implementation Plan

Status: Approved for implementation, 2026-12-19. Implements the merged [M3 design](../specs/m3-project-workflow.md). No task below is implemented merely because it appears here.

**Goal:** Run a durable, multi-step Project against a frozen repository base. An independent agent reviews the exact spec, plan, and each developer step by default. The operator is called for hard stops. `HUMAN` review mode remains available.

**Stack:** Java 21, Spring Boot, Temporal Java SDK, PostgreSQL/Flyway, Jackson 3, JUnit 5, Python 3 CLI, React/TypeScript.

**Implementation review:** Complete each task on a focused branch, run its focused checks, and have an independent agent inspect its diff, evidence, and design criteria before the next task. Record findings and fixes. Brian reviews the completed PR, not every implementation turn. This implementation review is distinct from the runtime reviewer built by M3.

## Invariants

- Preserve standalone `/api/runs`, `/api/work`, and serialized `RunSpec` compatibility. The Project parent never holds the single child run admission slot.
- Project execution identity binds the captured base, mode, exact spec and plan digests, and frozen reviewer/developer profiles. Reused command or invocation IDs with changed content fail closed.
- The reviewer has a separate role and context and sees host-selected evidence. It cannot write, run arbitrary commands, alter the plan, claim a host check passed, or claim benchmark acceptance.
- A developer candidate needs a host-owned `SUCCEEDED`, exit-0, non-uncertain `BUILD` or `TEST` receipt for its **final** snapshot. The host also validates the full step diff against allowed paths. `submit` alone is insufficient.
- Reviewer `REVISE` can seed a new developer attempt from the candidate; the accepted Project snapshot advances only on valid `APPROVE`. Allow at most three automatic developer attempts per step and one retry for an invalid reviewer verdict. Further attempts require a recorded, bounded operator authorization.
- Preserve M1/M2 pause, remote-content opt-in, and cost limits for every priced child. No secret or private evaluator fixture enters model, document, snapshot, event, or browser payload.
- Check migrations `V1`–`V10` and the Flyway journal before creating `V11__create_project_workflow_records.sql`; verify filename and journal tag before committing. Documentation-only edits need link and diff checks.

## File map

Java paths are relative to `src/main/java/com/brianmehrman/harness/`; tests mirror them under `src/test/java/`.

| Area | Intended files |
| --- | --- |
| Documents/path rules | `project/ProjectPlan.java`, `ProjectPlanCodec.java`, `StepPathPolicy.java` |
| Durable records/commands | `src/main/resources/db/migration/V11__create_project_workflow_records.sql`, `project/ProjectStore.java`, `ProjectCommandService.java`, `ProjectCommandDispatcher.java` |
| Reviewer | `project/ReviewRequest.java`, `ReviewVerdict.java`, `ReviewVerdictCodec.java`, `ProjectReviewer.java`, committed `reviewer` role YAML |
| Developer child/checks | `project/ProjectStepIntake.java`, `execution/ProjectStepTerms.java`, `RunSpec.java`, `RunActivitiesImpl.java`, `ToolRouter.java`, `runs/ReviewArtifactService.java` |
| Parent workflow | `project/ProjectWorkflow.java`, `ProjectWorkflowImpl.java`, `ProjectActivities.java`, `ProjectActivitiesImpl.java`, `config/TemporalConfiguration.java` |
| Operator surfaces | `api/ProjectController.java`, `scripts/harness.py`, `scripts/test_harness.py`, `web/src/api.ts`, `web/src/App.tsx`, `web/src/project-detail.tsx` |
| Evidence/handoff | `docs/api.md`, `docs/evidence/m3-project.md`, `docs/sprints/04-project-workflow.md`, `docs/STATUS.md` |

Use existing abstractions where they satisfy these invariants; record any interface changes during implementation.

## Tasks

### 1. Canonical plan and path rules

- [ ] Add `ProjectPlan` with schema version, Project ID, plan version, spec digest, and ordered steps. Each step has a stable ID, goal, observable criteria, estimated turns, exact-file or trailing-`/` directory allowlist, required `BUILD` or `TEST`, limits, and model options. Strictly decode JSON; canonicalize UTF-8 bytes and SHA-256 digest.
- [ ] Add `StepPathPolicy` using the existing repository/model path policies. Reject `..`, absolute paths, backslash aliases, symlink escapes, denied paths, and a directory prefix matching its sibling. Apply identical matching on writes and final diff.
- [ ] Test round-trip digest stability, ordered-step changes, invalid bounds/paths, and outside-allowlist diffs in `ProjectPlanTest`. Run `./gradlew test --tests 'com.brianmehrman.harness.project.ProjectPlanTest'` before and after implementation.

### 2. Immutable Project records

- [ ] Inspect migrations and Flyway history. Add the named V11 migration for Project, immutable spec/plan versions, commands, review requests/verdicts, developer attempts, events, and rebuildable projection. Enforce Project/version/step/attempt and command/invocation uniqueness.
- [ ] Add `ProjectStore`: create draft with one captured local `main` commit/snapshot; replace draft documents by expected version; preserve old bytes/digests; append contiguous events; reload detail. Mode defaults to `AGENT` and is immutable. Freeze profiles, opt-in, and cost terms before first review.
- [ ] Test duplicate/conflicting IDs, version preservation, spec revision invalidating plan eligibility, and reload in `ProjectStoreIT`. Run focused integration test when services are available; otherwise report it unrun. Verify migration filename and journal tag before commit.

### 3. Independent reviewer contract and role

- [ ] Commit a `reviewer` role with read-only repository tools and separate frozen profile/conversation. `ReviewRequest` binds Project/execution identity, exact spec/plan or step candidate digests, criteria, and host-selected evidence. Exclude secrets and evaluator fixtures.
- [ ] Define `ReviewVerdict` as `APPROVE` or `REVISE`, criterion-linked findings, evidence references, and exact reviewed digests. Reject unknown fields, missing revision findings, stale digests, and decisions for another gate. Reviewer prose cannot substitute for a host receipt.
- [ ] Test role/tool restrictions, valid/malformed verdicts, digest mismatch, and evidence scope. Record profile and cost terms. Reuse the M2 model adapter without sharing developer context.

### 4. Durable reviewer invocation

- [ ] Implement `ProjectReviewer` as a durable idempotent role invocation or Temporal child. Use stable Project/gate-or-step/attempt IDs and a frozen input digest. Persist request, response, profile, cost, and outcome before applying a verdict.
- [ ] Give a malformed or uncertain verdict one bounded retry with a new invocation ID, then `NEEDS_OPERATOR`. Reconcile uncertain effects before retry; follow M1/M2 cost and turn hard stops.
- [ ] Test duplicate delivery, conflicting ID payload, bounded retry, exhaustion, restart/replay, and remote reviewer without opt-in or budget. Record exact focused test command/result.

### 5. Digest-bound gates and commands

- [ ] Add `ProjectCommandService` and dispatcher following existing durable delivery. In default `AGENT` mode, reviewer approval of exact spec and plan starts execution without a click. Reviewer `REVISE` on either document yields `NEEDS_OPERATOR`; operator revision creates a new digest/version and repeats review. `HUMAN` mode waits for operator decisions bound to exact digest/version.
- [ ] Add idempotent stop and bounded hard-stop commands with command ID/expected Project version. Accept durably, deliver outside the transaction, reconcile redelivery, and reject stale decisions before a child starts.
- [ ] Test agent approval, human wait, stale digest, duplicate/conflicting commands, revision, and accepted-but-undelivered command in `ProjectCommandsIT`; assert no developer child before both approvals.

### 6. Developer child intake from snapshot

- [ ] Add optional `ProjectStepTerms` to `RunSpec` compatibly. `ProjectStepIntake.prepare(projectId, planVersion, stepId, attempt, seedSha256)` creates one stable child run/input from a supplied seed, never recapturing local `main`. First attempt uses previous accepted snapshot; correction uses rejected candidate.
- [ ] Include Project/plan/step/attempt and criteria in child framing. Resolve model cost/opt-in before inserting rows. Record the parent-child relationship in PostgreSQL and prepare the child start in the shape required by run admission. Exclude parent-owned starts from standalone dispatch.
- [ ] Test sequential and correction seeds, idempotent preparation, conflicting seed, cost/opt-in denial, and unchanged standalone intake in `ProjectStepIntakeIT`.

### 7. Host check and path enforcement

- [ ] For Project children, enforce step paths on `write_file` and full final diff. At `submit`, require a `ReviewArtifactService.CheckReceipt` for required operation, final snapshot SHA-256, `SUCCEEDED`, exit 0, and `uncertain == false`. Otherwise return a model-visible error and do not package a reviewable candidate. Preserve standalone semantics.
- [ ] Extend `ToolRouterTest` and focused `RepositoryTaskIT` for denied write/diff, prefix alias, stale/failed/uncertain receipt, and matching final receipt. Reviewer sees accumulated diff from the step's original accepted seed.

### 8. Parent workflow and correction loop

- [ ] Add `ProjectWorkflow`/Activities on existing worker queue; keep effects in Activities. Parent waits for mode-specific document gates, starts one stable developer child at a time, confirms Temporal child start before marking its command delivered, and never holds run admission.
- [ ] After eligible child completion, invoke reviewer. On `APPROVE`, durably record verdict, receipt, diff digest, and accepted snapshot before next step. On `REVISE`, persist findings and start a correction child from candidate. Third rejected attempt, exhausted verdict retry, failed/uncertain child, or unresolved budget pause yields `NEEDS_OPERATOR` without advancing. Stop waits for terminal child acknowledgment.
- [ ] Test agent/human gates, two ordered steps, one correction, third rejection, duplicate delivery, pause/stop, replay, and preserved accepted snapshot in `ProjectWorkflowTest` and focused `ProjectWorkflowIT`. Inspect history/events for a bounded scripted case.

### 9. API and CLI

- [ ] Add `/api/projects` create/detail/events/document revision/stop/hard-stop routes. Human-mode decisions carry command ID, expected version, exact document or candidate digest, and rejection reason. Agent-mode routine approvals are visible records. Return reviewer identity, verdict, attempts, snapshots, and receipt references without secrets.
- [ ] Add matching `project-*` commands to `scripts/harness.py` using local files for document input; update `docs/api.md`.
- [ ] Test default/human modes, revision, stale conflict, hard stop, and reload in `ProjectApiIT` and CLI tests. Run focused Java and `python3 -m unittest scripts/test_harness.py`.

### 10. Browser graph and decisions

- [ ] Show mode, digests, step/attempt graph, reviewer profile/verdict/findings, paths, receipts, and diff links. Agent mode displays decisions and prompts only at hard stops; human mode offers exact-digest approval controls. A stale conflict refetches state.
- [ ] Add focused `web/test/project-detail.test.mjs` coverage for modes, revision, ordering, hard stop, reload, and `READY_FOR_REVIEW` wording. Run `npm --prefix web test` and `npm --prefix web run build`.

### 11. Evidence and handoff

- [ ] On final head, run appropriate focused Java, CLI, and UI checks plus `./gradlew build` if services are available. Record exact commands, date, commit, environment, results, and unrun checks in `docs/evidence/m3-project.md`; check diff and touched Markdown links.
- [ ] Run a bounded scripted two-step journey: default reviewer approval of exact documents, one `REVISE`, correction with final-snapshot receipt, `APPROVE`, second step, reload, and `READY_FOR_REVIEW`. Exercise a hard stop and human-mode gate. Record IDs and limits. Scripted wiring is not live model quality or M7 evaluator acceptance.
- [ ] Update Sprint 04 packages only for merged PRs; update `docs/STATUS.md` with observed evidence/blockers. Review staged files for secrets. Do not close M3 until agent review works end to end.

## Review focus before coding

Confirm the reviewer can use the M2 role/model adapter without write tools, child intake satisfies run admission and snapshot tables, and Project events reconstruct the graph after reload. M4 owns plan authoring/splitting, M5 deeper QA/drift, M6 architect authoring, and M7 benchmark acceptance.
