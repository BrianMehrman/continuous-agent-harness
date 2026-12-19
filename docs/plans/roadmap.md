# Delivery roadmap

Status: Revised 2026-12-19 by owner direction: Project is the durable unit; independent agent review is the M3 default; benchmark acceptance remains M7

Date: 2026-09-20; revised 2026-10-17 and 2026-12-19

This is a high-level roadmap. Project status lives in [STATUS.md](../STATUS.md). The [durable foundation](../specs/spring-boot-durable-foundation.md) governs execution semantics. Each milestone below gets its own spec, implementation plan, and pull request.

## Goal

A durable harness that takes a coding goal and carries it through spec, plan, and implemented, verified steps, using role agents on local and remote models. It runs in two modes, and an operator can watch it live in a browser UI:

- **Agent review (default from M3):** an independent reviewer approves the exact spec and plan and checks every completed developer step. The operator is called at hard stops. M4 adds plan authorship and automatic splitting; M5 deepens QA and drift handling.
- **Human review (optional from M3):** the operator makes the same digest-bound decisions and is called at hard stops.

Roles and their intended model class:

| Role | Responsibility | Model class |
|---|---|---|
| Architect | Turn a goal into a design and spec | Strongest available, usually remote |
| Project manager | Turn a spec into a plan of right-sized steps; split steps that are too large | Strong |
| Plan reviewer (M4) | Check that an authored or split plan covers the spec and that each step fits a run budget | Strong, independent of the project manager |
| M3 reviewer | Independently approve exact spec/plan inputs and each developer candidate against criteria, diff, and host receipts; return bounded findings | Separate context and role from developer; profile may be independently selected |
| Developer | Implement one step: edit, build, test | Fast; local is acceptable |
| QA | Verify a step against its acceptance criteria; detect drift between plan and implementation | Strong, independent of the developer |

The task-tracker benchmark becomes an acceptance test of this harness: run as a project, it must end with a trusted evaluator pass.

## Architecture direction

Temporal runs the role graph. A parent Project workflow holds the plan and moves between roles; developer work runs as child workflows, and independent reviewer decisions are durable. A role is a model profile, an allowed tool set, and a prompt. Gates and pauses are durable whether an operator or an agent resolves them. The plan is a durable, versioned document: steps with acceptance criteria, allowed files, and a size estimate. Agents never hold the plan only in memory; M4 splitting creates a new plan version, and M5 QA adds deeper drift checks. The UI's graph and plan views read the same durable records.

## Milestones

Each milestone ships something usable and adds its own UI slice.

| # | Milestone | Delivers | UI slice |
|---|---|---|---|
| M1 | Stall detection and pause-at-limit | The coding run detects no-progress loops from recorded facts and pauses at its limits instead of ending; the operator resumes with extra budget or a hint, or stops it. [Spec](../superpowers/specs/2026-10-17-stall-detection-and-pause-design.md) | Paused state, reason and evidence, resume/stop, in-UI notification |
| M2 | Role profiles and a remote provider | Role = model profile + tools + prompt; a remote API adapter with file-based credentials; per-run cost accounting and a cost hard stop | Role and model per turn; cost so far |
| M3 | Project workflow with independent review | Operator supplies a spec and versioned plan; separate agent reviewer approves exact documents and every completed developer step by default; bounded correction loop and human review mode ([spec](../specs/m3-project-workflow.md), [plan](2026-12-19-m3-project-workflow.md)) | Project graph, plan, reviewer decisions, hard stops and optional human controls |
| M4 | Project manager and specialized plan reviewer | Plan creation, sizing and splitting into new versions; dedicated plan review and stall escalation build on M3's generic reviewer | Plan version history, sizing/split decisions |
| M5 | QA and drift detection | Deeper verification beyond M3's criterion/receipt review; drift remediation or hard-stop escalation | Drift findings per step |
| M6 | Architect | Goal to spec, feeding M3's spec gate | Spec view |
| M7 | Benchmark acceptance | The task tracker, run as a project, ends with a trusted evaluator pass. Unassisted (no operator hints) is the proposed criterion; budget extensions are allowed and reported | — |

Notifications outside the UI (email, push, chat) are deferred; the first UI pass shows an in-page notification.

## Sprints

A sprint is a group of work with no dates. Each sprint file holds its objective, work packages and completion evidence; its work-package table records which pieces have merged. [STATUS.md](../STATUS.md) remains the handoff.

| Sprint | Scope | State |
|---|---|---|
| [01](../sprints/01-observable-loop.md) | Durable local coding loop, workspace, runner, evaluator, operator API/CLI, browser console (original Tasks 1–9) | Closed; the Task 10 benchmark pass moved to M7 |
| [02](../sprints/02-stall-detection-and-pause.md) | M1 stall detection and pause-at-limit | Closed ([PR #28](https://github.com/BrianMehrman/continuous-agent-harness/pull/28)) |
| [03](../sprints/03-role-profiles-and-remote-provider.md) | M2 role profiles and a remote provider | Closed ([PR #42](https://github.com/BrianMehrman/continuous-agent-harness/pull/42)) |
| [04](../sprints/04-project-workflow.md) | M3 Project workflow and independent review | Planning; revised design and implementation plan await review; no implementation PR merged |
| — | M4–M7 | Not yet scoped; each gets a sprint when its spec is written |

## After M7

These earlier Phase 1 items remain and follow M7: the local acceptance script and `liveLocalTest`, crash and deployment-continuity scenarios against real services, and the local-versus-remote comparison of the same coding task. The original Phases 3 (coded graphs and workflows) and 4 (delegation, mixed backends) are largely absorbed into M3–M6; recurring execution and checkpoint forks still need separate specifications.

## History

The 2026-09-20 roadmap ran four phases: a durable observable loop, interactive continuity, coded graphs, and fleets. The first slice delivered the durable coding loop, workspace, runner, evaluator, operator API/CLI, and loop console. Five live `qwen3.5:9b` runs on 2026-10-17 bounded context successfully but never passed the benchmark; each fixed failure exposed another, including a fixed-point loop a turn budget alone cannot recognize ([evidence](../evidence/local-task-tracker.md)). That led to this revision.

## Delivery discipline

Implementation plans map reviewed specifications to exact files, interfaces, and test steps. Never integrate directly into the default branch. Name database migrations for their schema purpose and verify filenames/history entries before committing.
