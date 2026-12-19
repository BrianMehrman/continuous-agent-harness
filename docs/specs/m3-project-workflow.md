# M3 — Project Workflow with Independent Review

Status: Approved design, merged in PR #46 on 2026-12-19. The owner chose **Project** for the multi-step unit and **agent review by default**. The [M1–M7 roadmap](../plans/roadmap.md) is updated with this M3 boundary.

## Intent and scope

A Project is one durable execution of a coding goal against a frozen repository base. It owns a spec, a versioned plan, ordered developer attempts, independent review decisions, snapshots, and host check receipts. The operator supplies the initial spec and plan in M3; the Project can then review and carry out the work continuously. The operator is called when the agents cannot safely decide or continue. The final result remains reviewable and is never applied to the live repository automatically.

M3 adds a parent Project workflow, a separate `reviewer` role, agent and human review modes, and a graph/plan view. Agent mode is the default. The reviewer approves the exact spec and plan, then reviews each completed developer step against its criteria, diff, allowed paths, and host receipts. M4 adds plan creation, sizing, splitting, and a specialized plan reviewer; M5 adds deeper QA and drift remediation; M6 adds goal-to-spec authoring; M7 requires a trusted task-tracker evaluator pass. M3 review is a bounded foundation for those later roles, not their final implementation.

## Approaches

| Approach | Benefit | Cost | Decision |
| --- | --- | --- | --- |
| Human approval at every gate | Simple first version | Stops the Project until the operator returns, so it does not meet the continuous goal | Set aside as the default; retained as an optional mode |
| Separate reviewer agent after each document and coding step | Lets the Project continue on recorded decisions while keeping review independent of the developer | Adds a reviewer role, verdict contract, feedback loop, and hard-stop policy to M3 | **Selected** |
| Developer approves its own work | Fewest roles | A check receipt alone cannot establish that the work meets the spec, and self-review is weak evidence | Set aside |

The parent workflow and child coding workflow follow the roadmap's [architecture direction](../plans/roadmap.md#architecture-direction). Temporal owns ordering and waits; PostgreSQL holds immutable documents, accepted commands, review records, and rebuildable views. External effects remain outside replayed workflow code.

## Project, documents, and identity

A Project has a stable ID, one captured repository base commit and seed snapshot, a mode (`AGENT` by default or `HUMAN`), and frozen role/profile terms. Its spec is UTF-8 Markdown stored by SHA-256. Its plan is canonical structured content with schema version, Project ID, monotonically increasing plan version, spec digest, and ordered steps; the plan digest is computed over those bytes. Each step has a stable ID, goal, observable acceptance criteria, estimated turn count, allowed paths, required `BUILD` or `TEST` check, and bounded developer limits and cost terms. A reviewer profile, remote-content opt-in, and cost budget are also frozen before the first agent review. A remote reviewer cannot start without the same explicit content opt-in and priced budget rules as M2.

The creation identity covers the initial request, base, mode, and first document digests. Editing drafts changes their digests and Project version, not that creation identity. The execution identity is frozen after the exact spec and plan versions are approved. Every developer attempt and reviewer decision names that identity, the plan version, step ID, attempt number, input digests, and its own command or invocation ID. Reusing an ID with different content fails.

An allowlist entry is one exact repository-relative file or one directory prefix ending in `/`, with no globs. Normalize separators and `.` segments; reject `..`, absolute paths, denied paths, and symlinks escaping the snapshot. The host enforces the allowlist on writes and on the final diff. Reads remain subject to the global deny list. M3 adds no delete or rename tool.

## Review modes and evidence

In `AGENT` mode, a committed `reviewer` role runs as a separate agent invocation with its own frozen profile and conversation. Spec review uses the original goal and checks clarity, simplicity, completeness, ambiguity, and redundancy. Plan review uses the approved spec and checks coverage, clear ordering, simplicity, and redundancy. Step review uses the approved spec and plan, step criteria, and host-selected diff, snapshot references, and check receipts. Each review uses criteria appropriate to the artifact. It may use read-only repository tools; it cannot write files, run arbitrary commands, change the plan, approve on behalf of the developer, or see private evaluator fixtures or secrets. A different profile may be configured from the developer's; independence requires separate role, context, and evidence even when both profiles use the same model runtime.

The reviewer returns a structured verdict: `APPROVE` or `REVISE`, concise findings tied to criteria and evidence references, and the exact input digests reviewed. The host validates the schema and digest match before recording the verdict. Model prose is not a host check, and a successful host check is not by itself a review approval. A malformed or uncertain verdict gets at most one bounded retry; if still unresolved, the Project enters `NEEDS_OPERATOR`. Reviewer cost and turn limits use M1/M2 hard-stop rules. Every verdict, retry, and model/profile identity is durable and visible.

In `HUMAN` mode, the operator makes the same digest-bound spec, plan, and step decisions through the API/CLI or browser. Changing mode after creation would change the review authority and is outside M3; start another Project instead. The operator can always inspect the Project and stop it. In agent mode the operator is requested only for a hard stop, not each turn or step.

## Project flow

```text
Create Project with spec + plan
  -> reviewer approves exact spec
  -> reviewer approves exact plan version
  -> developer attempt for step 1 -> host check -> reviewer verdict
       APPROVE -> record accepted snapshot -> step 2
       REVISE  -> bounded developer correction on candidate snapshot -> review again
       unresolved -> NEEDS_OPERATOR
  -> all steps approved -> READY_FOR_REVIEW
```

1. The operator submits the spec and plan. In agent mode, the reviewer examines each exact digest before any developer child starts. A `REVISE` verdict for the spec or plan pauses at `NEEDS_OPERATOR` because M3 has no architect or project manager to rewrite them. The operator can edit the draft, which creates a new digest or plan version, and the reviewer repeats its decision. In human mode, the operator decides at these gates directly.
2. The parent starts one developer child at a time. A child uses a stable Project/plan/step/attempt ID and the prior **accepted** snapshot for its first attempt. Child intake must accept that snapshot and step framing directly; existing standalone `RepositoryWorkService.create` always imports local `main` and cannot be reused unchanged. Only the active child holds the shared admission slot. PostgreSQL records the Project-to-child relationship and execution state. The parent coordinates child startup through Temporal, and the standalone dispatcher must exclude parent-owned starts.
3. The host enforces the step's allowed paths. A developer submission is eligible for review only when a host-owned `SUCCEEDED`, exit-0, non-uncertain receipt for the required check matches the **final** candidate snapshot. The current repository `submit` packages any recorded checks, so a Project child needs an explicit host check gate. The reviewer sees the accumulated diff from the step's original accepted seed to the candidate, not just the latest correction.
4. In agent mode, an `APPROVE` verdict records the final snapshot, diff digest, check receipt, plan version, and reviewer decision before the next step starts. A `REVISE` verdict sends the findings to a new developer attempt seeded from that candidate snapshot. The Project's accepted snapshot remains unchanged until approval. A step allows at most three automatic developer attempts; after the third rejected attempt it enters `NEEDS_OPERATOR`. The operator receives the original spec and criteria, all attempts and diffs, check results, reviewer findings, recurring disagreements, and a recommendation. The operator may stop, revise the spec or plan, or provide guidance and explicitly authorize a bounded continuation. Record the authorization and its attempt limit before continuing. M4 will add automatic step splitting.
5. A paused child keeps the Project paused under existing M1/M2 resume and cost semantics. Failed, expired, cancelled, or unresolved uncertain child/check outcomes never advance the accepted snapshot. A stop request cancels a running child or stops a paused one and waits for terminal acknowledgment. If no safe continuation is available, the Project enters `NEEDS_OPERATOR` with the evidence and available stop action. It never silently retries an uncertain external effect.
6. Once every step has an independent approval, the Project reaches `READY_FOR_REVIEW`. That means the full candidate is available to the operator with its approval chain and final snapshot; it is not an M7 benchmark pass, an M5 drift verdict, or an automatic Git merge.

All gate commands and reviewer decisions are accepted durably and applied once. Temporal redelivery recognizes the same parent and child input digest; a conflict fails closed. A replay or UI refresh cannot change an approved document, role, profile, snapshot, or verdict. The Project detail and event stream reconstruct the same state after reload.

## Operator surfaces

The API/CLI support Project creation, detail/events, draft document replacement, human-mode decisions, hard-stop resolution, and stop. Mutating commands carry a unique command ID and expected Project version. The browser shows the spec and plan digests, selected mode, Project graph, current step and attempt, reviewer findings, host checks, and final diff. It displays an in-page notification when operator action is required. In agent mode the approval controls are replaced by recorded reviewer decisions; the operator is not prompted for routine gates or steps. External notifications remain deferred.

## Safety and compatibility

Standalone `/api/runs` and `/api/work` keep their current behavior and serialized `RunSpec` compatibility. The new reviewer gets only read-only context selected by the host. The developer retains existing path and tool policies, narrowed by the step allowlist. Accepted plan versions are immutable; corrections create new drafts or developer attempts, not edits to accepted history. Host checks and the trusted evaluator remain the only sources of their respective machine verdicts. The reviewer cannot declare a check passed or a benchmark accepted.

## Acceptance evidence

On the final implementation commit, focused tests and a bounded local journey should establish:

1. Creating a Project with mode omitted selects `AGENT`. The reviewer approves the exact spec and plan digests without an operator click; a stale or mismatched verdict cannot start a child. In `HUMAN` mode the exact same gates wait for operator decisions.
2. A two-step Project starts one developer child at a time. The first child's final snapshot has a matching host check receipt and allowed diff. A reviewer `REVISE` verdict starts one correction attempt from its candidate snapshot; `APPROVE` advances the accepted snapshot and only then starts step 2.
3. A rejected third attempt, malformed verdict after the bounded retry, exhausted cost budget, or unresolved infrastructure outcome enters `NEEDS_OPERATOR` with evidence. No later step starts and no uncertain result is treated as approved.
4. A browser reload shows the same plan version, reviewer identity, verdicts, attempts, check receipts, and snapshots. After all steps are approved, `READY_FOR_REVIEW` is distinct from benchmark acceptance and automatic application.
5. Focused regression checks preserve standalone runs. Record exact commands, commit, environment, and limits. Do not claim a full build or live benchmark pass unless executed.

## Design risks for review

- M3 becomes larger because autonomous review moves forward from M4/M5. Implement it in vertical, reviewed slices; do not call M3 complete until the agent-review path works end to end.
- The M3 reviewer checks the explicit step criteria and evidence. M5 still owns broader drift analysis and remediation; M4 owns plan generation and splitting.
- An agent can reject but cannot rewrite the initial spec or plan in M3. That is a hard stop for the operator until M4/M6 provide authoring roles.
