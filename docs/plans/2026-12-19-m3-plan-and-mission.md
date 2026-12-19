# M3 Plan Document and Mission Workflow Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Admit a human-approved, versioned plan and run its developer steps sequentially as a durable Temporal mission with inspectable snapshots and check receipts.

**Architecture:** A Temporal parent owns gates and step order. PostgreSQL stores immutable documents, accepted commands, child links, and rebuildable views. Each child is the existing coding workflow with mission terms and a seed inherited from the previous completed step. The host enforces step paths and a final-snapshot check before developer completion.

**Tech Stack:** Java 21, Spring Boot, Temporal Java SDK, PostgreSQL/Flyway, Jackson 3, JUnit 5, Python 3 CLI, React/TypeScript.

**Spec:** [M3 design](../specs/2026-12-19-m3-plan-and-mission-design.md).

## Global Constraints

- Keep existing standalone `/api/runs` and `/api/work` behavior and their serialized `RunSpec` inputs compatible. Use the existing `developer` role; M4–M7 behavior remains future work.
- Mission IDs, plan versions, document SHA-256 values, command IDs, child run IDs, snapshots, and check receipts must remain linked after projection rebuild and Temporal replay.
- A step's `BUILD` or `TEST` receipt must be host-owned, `SUCCEEDED`, exit 0, non-uncertain, and for its final snapshot. Repository `submit` alone is insufficient for mission children.
- A mission parent does not acquire the single run-admission slot; only its active developer child does. A child starts from the parent's recorded snapshot, not a new import of local `main`.
- Reuse `RepositoryWorkspacePolicy` and `ModelPathPolicy`; step allowlists can narrow writable paths but cannot widen either policy. No new delete/rename tool.
- Preserve remote-content opt-in and the M2 cost limit for every priced child. No secrets or evaluator fixtures enter the plan, prompt, snapshot, or browser payload.
- Name the schema migration `V11__create_mission_workflow_records.sql` after verifying the current migration filenames and Flyway history. Do not rename it after it is committed or applied.
- Follow the main-feature test scope in `AGENTS.md`: focused tests for documents, gates, child execution, API, and UI; no additional crash, race, or deployment suite. Documentation-only changes need link and diff checks.

## File map

| Responsibility | Files |
| --- | --- |
| Canonical plan and validation | `mission/MissionPlan.java`, `mission/MissionPlanCodec.java`, `mission/StepPathPolicy.java` |
| Durable mission records and commands | `V11__create_mission_workflow_records.sql`, `mission/MissionStore.java`, `mission/MissionCommandService.java` |
| Mission child intake and policy | `mission/MissionStepIntake.java`, `execution/MissionStepTerms.java`, `RunSpec.java`, `RunActivitiesImpl.java`, `ToolRouter.java`, `ReviewArtifactService.java` |
| Parent workflow and delivery | `mission/MissionWorkflow.java`, `mission/MissionWorkflowImpl.java`, `mission/MissionActivities.java`, `mission/MissionActivitiesImpl.java`, `mission/MissionCommandDispatcher.java`, `TemporalConfiguration.java` |
| Operator surfaces | `api/MissionController.java`, `scripts/harness.py`, `web/src/api.ts`, `web/src/App.tsx`, a focused `web/src/mission-detail.tsx` |
| Status and evidence | `docs/sprints/04-plan-and-mission.md`, `docs/STATUS.md`, `docs/plans/roadmap.md`, `docs/evidence/m3-mission.md` |

Paths in this map are relative to `src/main/java/com/brianmehrman/harness/` unless they begin with `docs/`, `web/`, `scripts/`, or `V11__` (under `src/main/resources/db/migration/`).

## Review Focus

1. **Draft changed after approval click:** a stale spec or plan digest must reject the gate command without starting a child. Test in Task 3.
2. **Check passed before the last edit:** a receipt for the prior snapshot must not complete the step. Test in Task 5.
3. **Duplicate child preparation or delivery:** the same mission, plan version, and step must resolve to one child ID and identical frozen input. Test in Task 6.
4. **Unsafe path aliases:** an exact file, directory prefix, `..`, backslash, or global-denied path must follow the same rule on write and final diff. Test in Task 1 and Task 5.
5. **Remote profile without opt-in or budget:** mission approval must fail before child admission. Test in Task 4.

---

### Task 1: Canonical plan and step path rules

**Files:** Create `mission/MissionPlan.java`, `mission/MissionPlanCodec.java`, `mission/StepPathPolicy.java`; test `src/test/java/com/brianmehrman/harness/mission/MissionPlanTest.java`.

**Interfaces:** `MissionPlan(int schemaVersion, String missionId, int version, String specSha256, List<Step> steps)` with nested `Step(String id, String goal, List<String> acceptanceCriteria, int estimatedTurns, List<String> allowedPaths, Operation requiredCheck, Limits limits, RunOptions model)`. `MissionPlanCodec.validate(MissionPlan)` rejects invalid structure; `canonicalJson(MissionPlan)` returns fixed-order UTF-8 JSON; `digest(MissionPlan)` returns SHA-256 of those bytes. `StepPathPolicy` has `validateEntries(List<String>)`, `boolean allows(List<String>, String)`, and `validateDiff(List<String>, Map<String,String> before, Map<String,String> after)`.

- [ ] Write `MissionPlanTest`: version 1 with two ordered steps has a stable canonical digest after JSON round trip; changing an ordered step changes it. Empty criteria, duplicate IDs, `estimatedTurns` above `limits.modelTurns`, a check other than `BUILD`/`TEST`, and invalid or denied paths fail validation. Exact file and trailing-`/` directory entries allow only their matching writes; `..`, backslash, absolute paths, and a changed file outside the list fail.
- [ ] Run `./gradlew test --tests 'com.brianmehrman.harness.mission.MissionPlanTest'`; expect compilation failure.
- [ ] Implement the records and validation using existing Jackson and path policies. Canonical content excludes its own digest. Keep list order significant; reject unknown JSON fields at intake rather than silently changing identity.
- [ ] Rerun that test; expect pass. Commit this isolated model and test.

### Task 2: Immutable documents and durable mission records

**Files:** Create `V11__create_mission_workflow_records.sql`, `mission/MissionStore.java`; test `src/test/java/com/brianmehrman/harness/mission/MissionStoreIT.java`.

**Interfaces:** `MissionStore.createDraft(CreateMission)` captures local `main` once, stores its commit and snapshot, UTF-8 spec blob, plan version 1 canonical blob, creation identity, and a pending mission `START` command in one transaction. `replaceSpec(missionId, expectedVersion, markdown)` invalidates plan approval; `replacePlan(missionId, expectedVersion, plan)` inserts the next immutable version. `detail(missionId)` returns documents, digests, version, status, ordered step links, and decisions. `appendEvent(...)` and `events(missionId, after)` provide a contiguous mission sequence. The migration creates `mission`, `mission_plan_version`, `mission_command`, `mission_step`, `mission_event`, and `mission_projection` with foreign keys and unique mission/plan/step and command identities.

- [ ] Inspect `V1`–`V10` and the local Flyway journal before writing `V11__create_mission_workflow_records.sql`; record any installed migration conflict before proceeding.
- [ ] Write `MissionStoreIT`: create one draft, repeat the same command ID without a duplicate, reject changed content under that ID, replace plan version 1 with version 2, and prove version 1 bytes and digest remain readable. Changing the spec invalidates plan approval eligibility. Check event sequence after reading through a fresh store instance.
- [ ] Run `./gradlew integrationTest --tests 'com.brianmehrman.harness.mission.MissionStoreIT'` with documented PostgreSQL/Temporal prerequisites; expect failure before implementation. If services are unavailable, run the focused pure-Java tests and report this integration test as unrun, not passed.
- [ ] Implement the schema and store with bounded document sizes and transactional compare-and-set on `expectedVersion`. Rerun the focused test when prerequisites are available; commit after verifying migration filename and journal tag.

### Task 3: Human gate decisions and idempotent command delivery

**Files:** Create `mission/MissionCommandService.java`, `mission/MissionCommandDispatcher.java`; extend `MissionStore.java`; test `src/test/java/com/brianmehrman/harness/mission/MissionCommandsIT.java`.

**Interfaces:** `MissionCommandService.decide(String missionId, GateDecision)` accepts `APPROVE_SPEC`, `REJECT_SPEC`, `APPROVE_PLAN`, `REJECT_PLAN`, or `STOP_MISSION`, with `commandId`, `expectedVersion`, exact document digest and plan version for gate decisions, and optional rejection reason. It returns accepted/delivered status. `MissionCommandDispatcher` leases pending mission commands, starts the draft parent for `START`, and delivers decisions to `MissionWorkflow` updates outside the database transaction, reconciling a previously applied command by ID. Plan approval freezes the execution identity from the approved spec/plan digests, base, and resolved role/profile terms. The stored decision records local operator attribution only, not authenticated identity.

- [ ] Write tests for exact-digest approval, stale version rejection, duplicate identical command, changed payload under reused ID, rejection then new plan version, `STOP_MISSION`, and a decision accepted in PostgreSQL but not yet delivered. Assert no child record exists before both approvals.
- [ ] Run the focused `MissionCommandsIT`; expect failure. Implement transactional acceptance and leased delivery following `RunCommandService`/`CommandDispatcher`, with explicit command outcomes and contiguous events.
- [ ] Rerun the focused test; expect pass. Commit the gate service separately from workflow execution.

### Task 4: Prepare a developer child from the parent snapshot

**Files:** Create `mission/MissionStepIntake.java`, `execution/MissionStepTerms.java`; modify `execution/RunSpec.java`, `execution/RunActivitiesImpl.java`, `runs/ReviewArtifactService.java`; test `src/test/java/com/brianmehrman/harness/mission/MissionStepIntakeIT.java`.

**Interfaces:** `MissionStepIntake.prepare(String missionId, int planVersion, MissionPlan.Step step, String seedSha256)` returns a stable `RunSpec` plus child run ID. It inserts the child `run_request`, `run_workspace`, `run_snapshot`, repository task framing, and mission-step link idempotently; it never calls `RepositorySourceImporter.capture`. `MissionStepTerms(missionId, planVersion, stepId, List<String> allowedPaths, Operation requiredCheck)` is optional in `RunSpec`, so old serialized runs still deserialize. The child's frozen input digest includes those terms and the resolved seed.

- [ ] Write tests: first child uses the mission base; second uses the prior accepted child snapshot; repeat preparation returns the same ID/input; a different seed under the same ID conflicts. A priced remote step without opt-in or sufficient cost budget is rejected before child rows appear. Existing standalone work still imports `main`.
- [ ] Run the focused `MissionStepIntakeIT`; expect failure. Implement intake using `RunTermsResolver` and existing repository rows, with mission step framing read by `RunActivitiesImpl.startConversation`. Preserve the standalone intake path and old `RunSpec` constructors.
- [ ] Insert a pending `START` command for the child so the existing admission query can find it after Temporal confirms child start. Rerun the focused test; expect pass. Commit the child intake and compatibility change.

### Task 5: Enforce step writes and final-snapshot check

**Files:** Modify `execution/ToolRouter.java`, `runs/ReviewArtifactService.java`; test `src/test/java/com/brianmehrman/harness/execution/ToolRouterTest.java` and `src/test/java/com/brianmehrman/harness/execution/RepositoryTaskIT.java`.

**Interfaces:** For a mission child, `write_file` applies `StepPathPolicy.allows` before `WorkspaceStore.write`. On `submit`, validate the final diff against the step allowlist and find a `ReviewArtifactService.CheckReceipt` with matching operation, final snapshot, `SUCCEEDED`, exit 0, and `uncertain == false`. If absent, return a model-visible tool error `REQUIRED_CHECK_MISSING`; do not mark submission passed or package a completed step. Standalone repository `submit` retains current semantics.

- [ ] Extend `ToolRouterTest`: allowed and denied writes, a directory prefix that does not match a sibling name, a final diff outside the allowlist, a stale check receipt after the last edit, an uncertain receipt, a failed receipt, and a matching final-snapshot receipt. Assert only the last permits mission submit.
- [ ] Run `./gradlew test --tests 'com.brianmehrman.harness.execution.ToolRouterTest'`; expect failure. Implement the host checks without relying on model text.
- [ ] Run the focused unit test, then `RepositoryTaskIT` when its documented services and pinned image are available. Report unavailable integration prerequisites rather than claiming a pass. Commit this mission-only enforcement.

### Task 6: Durable parent workflow and sequential children

**Files:** Create `mission/MissionWorkflow.java`, `mission/MissionWorkflowImpl.java`, `mission/MissionActivities.java`, `mission/MissionActivitiesImpl.java`; modify `config/TemporalConfiguration.java`; test `src/test/java/com/brianmehrman/harness/mission/MissionWorkflowTest.java` and one focused `MissionWorkflowIT.java`.

**Interfaces:** `MissionWorkflow.run(MissionStart)` starts at draft creation and owns the approved spec/plan digests, current snapshot, and current step index. Gate and stop updates accept the Task 3 command IDs and exact digests. `MissionActivities.prepareStep(...)` delegates to Task 4. The parent starts `CodingWorkflow` as a Temporal child with the prepared stable run ID, waits for child-start confirmation, then marks its pending `START` command delivered so admission can proceed. It waits for the child's terminal result, reads the Task 5 review bundle, and records a completed step before starting the next. `STOP_MISSION` stops a paused child or cancels a running child, waits for its terminal acknowledgment, and ends the parent `CANCELLED`. The parent waits at a paused child, never reserves `RunAdmissionStore` itself, and returns `READY_FOR_REVIEW` only after all steps are developer complete.

- [ ] Write workflow tests: no child before both approvals; two steps start in order with the second seeded from the first completed snapshot; duplicate update/start produces no second child; a failed or unresolved uncertain child ends the mission without snapshot advancement; a paused child waits for bounded resume/stop. Check the parent result includes plan version, child IDs, receipt IDs, and final snapshot.
- [ ] Run the focused workflow test; expect failure. Implement with deterministic Temporal workflow code, Activities for database and external effects, and stable child workflow IDs. Register parent workflow and Activities on the existing worker queue.
- [ ] Rerun the workflow test and focused integration test when services are available. Commit the workflow after inspecting the Temporal history and mission events for a scripted two-step case.

### Task 7: Local operator API and CLI

**Files:** Create `api/MissionController.java`; modify `scripts/harness.py`, `scripts/test_harness.py`, `docs/api.md`; test `src/test/java/com/brianmehrman/harness/api/MissionApiIT.java`.

**Interfaces:** `POST /api/missions` creates a draft from a mission ID, command ID, title, spec Markdown, and plan JSON; the host captures local `main`. `POST /api/missions/{id}/spec` and `/plan` replace drafts. `POST /api/missions/{id}/approve-spec`, `/reject-spec`, `/approve-plan`, `/reject-plan`, and `/stop` accept command ID and expected version; gate decisions also carry the exact digest and plan version where relevant, and rejection carries a reason. `GET /api/missions/{id}` and `/events?after=N` return documents, gate decisions, ordered child links, snapshots, and check receipt IDs. CLI commands `mission-create`, `mission-show`, `mission-events`, `mission-spec`, `mission-plan`, `mission-approve-spec`, `mission-reject-spec`, `mission-approve-plan`, `mission-reject-plan`, and `mission-stop` mirror these calls using local files for document input.

- [ ] Write API and CLI tests for create/read/reject/revise/approve, stale version and digest conflicts, invalid plan, and no model call before gates. Assert response bodies never contain secret values or private fixture content.
- [ ] Run focused `MissionApiIT` and `python3 -m unittest scripts/test_harness.py`; expect failure. Add controller parsing and error mapping consistent with `WorkController`; keep CLI on Python standard library.
- [ ] Rerun focused tests; expect pass. Commit the operator API, CLI, and its documentation.

### Task 8: Browser graph, plan view, and gate controls

**Files:** Modify `web/src/api.ts`, `web/src/App.tsx`, `web/src/styles.css`; create `web/src/mission-detail.tsx`; test `web/test/mission-detail.test.mjs`.

**Interfaces:** The UI reads the Task 7 mission detail/events API. A mission view shows spec and plan version/digest, two gates, ordered step statuses, estimates and budgets, allowed paths, criteria, child diff/check links, and a `READY_FOR_REVIEW` label after developer completion. Approve/reject submits the displayed exact digest and current version. A stale conflict refetches detail instead of silently retrying. In-page notification marks a gate or paused/uncertain child requiring operator action.

- [ ] Write focused UI tests for gate labels, exact digest payload, stale conflict refresh, two-step order, reload reconstruction, and a developer-complete label that does not imply QA or evaluator acceptance.
- [ ] Run `npm --prefix web test` and `npm --prefix web run build`; expect the new test to fail before implementation. Implement the mission route and components using existing console patterns.
- [ ] Rerun UI checks; expect pass. Commit the browser slice.

### Task 9: End-to-end evidence and milestone handoff

**Files:** Create `docs/evidence/m3-mission.md`; update `docs/sprints/04-plan-and-mission.md`, `docs/STATUS.md`, `docs/plans/roadmap.md`, and `docs/development.md` as needed.

- [ ] On the final head commit, run focused Java tests, CLI tests, UI tests, and `./gradlew build` with documented services if available. Record exact command, date, commit, and result. Check `git diff --check` and all touched local Markdown links.
- [ ] Use a scripted or bounded local two-step mission: reject plan version 1, approve version 2, run two steps in order, reload the browser, and inspect final-snapshot check receipts and child linkage. Record run IDs, plan digest, limits, and any failure or unrun check in `docs/evidence/m3-mission.md`. A scripted journey proves workflow wiring, not live model or M7 benchmark acceptance.
- [ ] Update the sprint work-package table only for merged PRs. Update roadmap sprint state and `docs/STATUS.md` with actual evidence and blockers; keep incomplete work open. Review staged files and PR text for secrets. Commit the evidence and handoff separately.

## Self-review before implementation

The nine tasks cover document identity, gates, mission child intake, host enforcement, parent ordering, operator surfaces, and evidence. Before coding, verify the Task 2 migration against local Flyway history and ensure Task 4's child rows satisfy the existing admission query. The acceptance boundary stays developer completion with host checks; M4 planning agents, M5 QA, M6 architect, and M7 benchmark pass remain separate. An independent agent reviews each implementation task before the next one begins; Brian reviews the completed PR, not every task. No task is marked merged until its PR lands.
