# Sprint 04 — Project workflow and independent review (M3)

Status: In progress. Brian chose **Project** and **agent review by default** on 2026-12-19. The [M3 design](../specs/m3-project-workflow.md) and [implementation plan](../plans/2026-12-19-m3-project-workflow.md) are approved. Task 1 merged in PR #47; the remaining tasks are being built on one integration branch for a single PR.

Milestone: [M3](../plans/roadmap.md#milestones)

## Objective

An operator supplies an exact spec and versioned plan. By default, a separate agent reviews those documents and each completed developer step, allowing the durable Project to continue until a hard stop. Human review mode is optional. The operator can inspect decisions, attempts, snapshots, diffs, and host receipts. M3 review does not constitute M5 QA or benchmark acceptance.

## Work packages

Mark a package done only after its PR merges. Plan checkboxes track work within a package.

| # | Work | Plan task | PR | Done |
| --- | --- | --- | --- | --- |
| 1 | Canonical plan and step path rules | 1 | [#47](https://github.com/BrianMehrman/continuous-agent-harness/pull/47) | [x] |
| 2 | Immutable documents and durable project records | 2 | — | [ ] |
| 3 | Independent reviewer contract and role | 3 | — | [ ] |
| 4 | Durable reviewer invocation | 4 | — | [ ] |
| 5 | Digest-bound gates and commands | 5 | — | [ ] |
| 6 | Developer child intake from snapshot | 6 | — | [ ] |
| 7 | Host check and path enforcement | 7 | — | [ ] |
| 8 | Parent workflow and correction loop | 8 | — | [ ] |
| 9 | Operator API and CLI | 9 | — | [ ] |
| 10 | Browser graph and decisions | 10 | — | [ ] |
| 11 | Evidence and handoff | 11 | — | [ ] |

The implementation plan may group adjacent packages into reviewed PRs. M4 project manager and specialized plan reviewer, M5 deeper QA, M6 architect, and M7 benchmark acceptance remain outside this sprint.
