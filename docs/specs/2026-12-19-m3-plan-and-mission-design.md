# M3 — Versioned Plan and Mission Workflow Design

Status: Design approved for implementation planning, 2026-12-19. This document specifies M3 behavior; it does not alter the [M1–M7 roadmap](../plans/roadmap.md).

## Intent and scope

M3 turns the existing single developer coding run into one step of a durable mission. An operator supplies a spec and a right-sized plan, approves each at a separate human gate, then watches the mission run one developer step at a time. The plan, decisions, step inputs, code snapshots, and check receipts must remain inspectable after a reload or worker restart. This makes a later project manager, plan reviewer, QA agent, and architect possible without pretending those roles exist in M3.

M3 includes the plan document, mission admission and workflow, human spec and plan gates, a mission graph and plan view, and approve/reject controls in the browser and operator API. It uses the existing `developer` role and frozen model profile. It does not add agent approvals, automatic plan writing or splitting (M4), independent QA or drift verdicts (M5), goal-to-spec generation (M6), or task-tracker mission acceptance (M7). Existing standalone benchmark and repository runs keep their current behavior.

## Approaches

| Approach | Benefit | Cost | Decision for this draft |
| --- | --- | --- | --- |
| Put all steps inside the current `CodingWorkflow` | Fewer workflow types | Mixes mission gate and plan state with the established coding loop; makes each step's budget and snapshot boundary hard to inspect | Set aside |
| Durable parent mission workflow with one developer child workflow per step | Matches the roadmap's role graph; each child keeps its own frozen inputs, limits, and receipts | Requires a mission identity, projection, and parent-child reconciliation | **Proposed** |
| Application service schedules independent runs from PostgreSQL | Reuses run creation | Creates a second scheduler and recovery authority beside Temporal | Set aside |

The second approach follows the [roadmap's architecture direction](../plans/roadmap.md#architecture-direction). Temporal owns ordering, waits, and mission decisions; PostgreSQL stores accepted commands, immutable documents, receipts, and rebuildable views. External effects remain outside replayed workflow code. This is a specification proposal, not a new accepted ADR.

## Documents and identity

An M3 mission starts with an operator supplied spec and plan. The spec is a UTF-8 Markdown document; the plan is a structured, versioned document rendered alongside readable Markdown in the UI. Both are host stored blobs addressed by SHA-256. The plan's canonical content includes a schema version, mission ID, monotonically increasing plan version, spec digest, and ordered steps; its document digest is computed over that content. A version is immutable once accepted. A revised plan is a new version; an approval always names the exact version and digest. M3 permits replacing a draft before plan approval, but not editing an approved plan or splitting a step while a mission runs. M4 will define post-approval splitting and version transitions.

Each step has a stable ID unique within the mission, a short goal, acceptance criteria, an estimated turn count for sizing, allowed repository paths, a required host-check kind (`BUILD` or `TEST`), a frozen `developer` role/profile reference, and explicit limits for turns, tool calls, active time, model attempts, repository checks, and cost where the profile is priced. The mission freezes one initial repository base commit and snapshot. Each child receives the parent's current accepted snapshot at dispatch; that resolved seed is recorded with the child and is not a fixed field in later plan steps. The plan has at least one step; IDs and order are frozen with the approved version.

An allowlist entry is either one exact repository-relative file path or one directory prefix ending in `/`; there are no globs. Normalize separators and `.` segments, reject `..`, absolute paths, symlinks escaping the snapshot, and entries that overlap the global deny list. The host applies the allowlist to every write or new file and checks the final diff against it before accepting a step. Reads remain governed by the existing global deny list. A future delete/rename tool must apply the rule to both old and new paths; M3 adds no such tool.

Mission creation has a stable identity covering the creation command, initial base, and first draft digests. Before approval, revisions change document digests and mission version but not that creation identity. The second, frozen execution identity is established only after both gates approve; it covers the approved spec digest, plan version/digest, initial repository base, and role/profile terms. Child IDs and input digests derive from that frozen identity and step ID. A repeated command ID with identical content returns the prior result; reuse with different content is rejected.

The operator supplies the initial plan rather than asking the current `developer` role to invent one. Approval means the operator accepts the exact displayed document, not merely the current mission ID. Uploaded or generated documents are untrusted data; they cannot override the role's tool permissions, file deny list, resource limits, or the host's evaluator boundary.

## Mission flow

```text
Draft spec -> Awaiting spec approval -> Awaiting plan approval
                                         |
                                         v
                                 Step 1 developer child
                                         |
                               record result and receipts
                                         |
                                 Step 2 developer child ... -> Ready for review
```

1. Mission creation stores the draft spec and plan and exposes their digests. A spec approval records the decision, local operator attribution, command ID, expected mission version, spec digest, and time. M3's loopback API does not establish authenticated user identity. The plan gate opens only for that approved spec digest. A changed spec invalidates the draft plan and its approval eligibility.
2. Plan approval records the same provenance plus plan version and digest. Rejection at either gate records a reason and returns the mission to an editable draft of that document; it never silently approves another revision. A rejected plan can be replaced and resubmitted as the next plan version. There is no model call or repository mutation before both approvals.
3. The parent starts exactly one developer child for the first step. A child gets a stable mission/step execution ID, the approved plan version and step ID, the prior accepted snapshot, its own frozen budgets and role terms, and the step goal and criteria as task framing. Mission child intake must accept that parent snapshot and step framing directly; the current standalone `RepositoryWorkService.create` imports local `main` and cannot be reused unchanged. The parent waits for the child's durable terminal outcome before considering another step. It never runs two developer children for the same mission concurrently. Only the active child competes for the existing single run-admission slot; the parent does not hold it while waiting at a gate.
4. A child uses the existing repository snapshot and host-owned build/test path. Its edits are constrained to the step's allowed paths by the host, not by prompt alone. An attempted edit outside that set is rejected and recorded. The required `BUILD` or `TEST` check must have a host-owned `SUCCEEDED`, exit-0, non-uncertain receipt for the child's **final** snapshot. Submit alone is insufficient: current repository `submit` packages whatever checks exist, so the M3 child must add an explicit check gate. The parent advances its snapshot only after both that receipt and a successful submission; it never runs a check merely because the model claimed one. A child that pauses retains its own M1/M2 resume and cost semantics; the mission shows the pause and waits. Cancellation or stop is delivered to the active child and reconciled before the parent marks the mission terminal.
5. In M3, completing a step means the child submitted within its allowed paths and has the specified host check for its final snapshot. The UI calls this **developer complete**, not QA approved. The parent records the child's final snapshot, diff digest, check receipt ID, and plan version before starting the next child. A child that finishes `FAILED`, `EXPIRED`, `CANCELLED`, or `INFRASTRUCTURE_FAILED` makes the mission terminal with the matching outcome and does not advance the snapshot. An uncertain check is reconciled by the existing runner path; if it remains uncertain, the child and mission end `INFRASTRUCTURE_FAILED` without retrying or advancing. The operator can inspect the evidence and use existing bounded resume/stop controls for a paused child. M4 and M5 define escalation, splitting, and independent QA.
6. When every step is developer complete, the mission becomes `READY_FOR_REVIEW`. It does not claim benchmark acceptance or independent QA. A mission result includes the approved spec and plan digests, ordered step outcomes, final snapshot digest, and any unresolved uncertainty.

The parent is the sole ordering authority. Start and gate commands are durably accepted before Temporal delivery, following the existing command outbox pattern. Workflow IDs and input digests allow redelivery to recognize the same parent or child; a conflicting digest fails rather than attaching to another execution. Each accepted decision is recorded once and remains visible after projection rebuild. Temporal replay and pinned worker deployments must not reissue a child with changed inputs.

## Operator surfaces

The API supports mission creation, draft document replacement before approval, spec approval/rejection, plan approval/rejection, mission stop, mission detail, and mission events. Mutating commands carry a unique command ID and expected mission version; stale versions return a conflict with the current version. A mission stop cancels a running child or stops a paused child and waits for its terminal acknowledgment. The caller can read the full document and digest before deciding. The CLI provides the same gate, stop, and read operations for local operation; the browser is the main M3 surface.

The browser shows a mission graph with the two gates and ordered developer steps. Its plan view shows the immutable approved version, each step's criteria, allowed paths, budget, current status, and links to the child diff and check receipts. Approve/reject controls show the exact document digest and version and require an explicit action. A reload reconstructs the same graph and decisions from durable records. In-page notification marks a gate needing action or a blocked child; external notifications remain deferred.

## Safety and compatibility

- Existing `CodingWorkflow`, standalone `/api/runs` and `/api/work` starts, role/profile freezing, remote-content opt-in, cost accounting, and host-owned evaluator semantics continue unchanged for old runs. M3 adds a separate mission path and reuses the developer loop through a child boundary; it does not reinterpret old runs as missions.
- A mission with a remote developer profile requires the same explicit per-mission remote-content opt-in and cost limit as M2. The frozen approval record cannot grant additional model or tool permissions. Secrets, private benchmark fixtures, and evaluator details remain outside model context and imported snapshots.
- A stale gate decision, duplicated command, or changed document digest cannot launch work. A parent waits through temporarily unavailable child or receipt state rather than guessing success. An unresolved uncertain child ends as infrastructure failed without advancing the mission snapshot.
- An approved plan version cannot be silently rewritten by a deployment, database projection repair, or UI refresh. Existing mission histories retain their pinned worker compatibility; no new crash or deployment test suite is implied by this document.

## Acceptance evidence

On the final implementation commit, focused tests and one local operator journey should establish:

1. An operator creates a mission with a spec and two ordered steps, reviews both exact digests, rejects a draft plan, submits version 2, then approves it. No developer child starts before both gates are approved; stale or mismatched approval commands fail.
2. The first scripted developer child changes only allowed files and produces a host-owned check receipt. The mission records its snapshot and receipt before starting the second child. An attempted out-of-scope write is refused by the host.
3. A paused child keeps the mission waiting until a bounded resume or stop decision; duplicate delivery does not start another child. A failed child, including one whose check remains uncertain after reconciliation, terminates the mission without advancing its snapshot.
4. After both children submit with required checks, the mission displays `READY_FOR_REVIEW`, its plan version, step evidence, and final snapshot after a browser reload. The result is explicitly not an M5 QA verdict or M7 evaluator pass.
5. Existing standalone run behavior remains covered by focused regression checks. Record commands, commit, service prerequisites, and limits with any live evidence. Do not claim a full build or benchmark pass unless run.

## Design risks and decisions for review

- **Plan authoring in M3:** The operator supplies the spec and plan. This keeps M3 usable before M4/M6. The exact plan editor format is an implementation decision if it preserves the canonical fields and readable review surface above.
- **Step completion:** M3 uses developer submission plus specified host checks, not independent acceptance. The UI and status must keep that distinction clear until M5.
- **Failure policy:** No automatic retry, split, or skip after a child fails. A paused child can be resumed or stopped within M1's limits; a failed child ends the M3 mission. Replanning after failure belongs in M4.
- **Scope size:** A parent mission, immutable documents, command delivery, child linkage, and UI make this a substantial milestone. The implementation plan should divide it into independently reviewable slices without changing the roadmap's M3 acceptance boundary.
