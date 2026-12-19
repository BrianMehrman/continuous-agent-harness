# Sprint 04 — Plan document and mission workflow (M3)

Status: Planning. The [M3 design](../specs/2026-12-19-m3-plan-and-mission-design.md) was approved for implementation planning on 2026-12-19. The [implementation plan](../plans/2026-12-19-m3-plan-and-mission.md) awaits owner review. No M3 implementation PR has merged.

Milestone: [M3](../plans/roadmap.md#milestones)

## Objective

An operator approves an exact spec and versioned plan, then a durable mission runs one developer child per step. The operator can inspect each step's snapshot, diff, host check receipt, and plan version. Developer completion does not constitute independent QA or benchmark acceptance.

## Work packages

Mark a package done only after its PR merges. Plan checkboxes track work within a package.

| # | Work | Plan task | PR | Done |
| --- | --- | --- | --- | --- |
| 1 | Canonical plan and step path rules | 1 | — | [ ] |
| 2 | Immutable documents and durable mission records | 2 | — | [ ] |
| 3 | Human gate decisions and command delivery | 3 | — | [ ] |
| 4 | Developer child intake from parent snapshot | 4 | — | [ ] |
| 5 | Host enforcement of paths and final-snapshot check | 5 | — | [ ] |
| 6 | Temporal parent and sequential children | 6 | — | [ ] |
| 7 | Operator API and CLI | 7 | — | [ ] |
| 8 | Browser graph and plan view | 8 | — | [ ] |
| 9 | Acceptance evidence and handoff | 9 | — | [ ] |

The implementation plan may group adjacent packages into reviewed PRs. M4 project-manager and reviewer roles, M5 QA, M6 architect, and M7 benchmark acceptance remain outside this sprint.
