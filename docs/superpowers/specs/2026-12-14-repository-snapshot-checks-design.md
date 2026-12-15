# Repository snapshot checks design

Status: Owner-approved approach, 2026-12-14. Implementation and verification remain open.

## Intent

Repository tasks created from this harness should be able to run their own build and test checks in the isolated repository runner. The current snapshot excludes all `benchmark/` Java sources, while `RunCommandService`, `RunActivitiesImpl`, and `ToolRouter` depend on three types there. The [handoff](../../STATUS.md) reports failed console checks; this design addresses that source-level dependency gap without making evaluator cases or fixtures model-visible.

## Boundaries

- Keep repository snapshots immutable, bounded, and selected from the committed Git tree. Preserve the existing blanket exclusion of `benchmark/` sources and fixtures.
- Keep `TaskTrackerEvaluator`, `TaskTrackerCases`, and the case-name list in `TaskTrackerDefinition` host-only. Do not change evaluator decisions, tool semantics, run state, database schema, or M3 scope.
- Preserve the benchmark evaluator's source digest coverage when public contracts move out of `benchmark/`.
- A successful check means the repository runner's host-owned `BUILD` and `TEST` receipts succeed for a representative snapshot. A scripted repository task reaching Ready for review is not by itself proof that those checks passed.

## Approaches

1. **Move shared contracts out of `benchmark/` (selected).** Put `Evaluator` and `Evaluation` in `execution/`; add a small `BenchmarkDefinition` interface in `runs/` for the three metadata methods used by `RunCommandService`. Keep `TaskTrackerDefinition` as the private implementation. Update callers and tests, and add the moved contracts to evaluator source digest inputs. The snapshot policy can remain a blanket exclusion, so future evaluator files stay private by default.
2. **Allow individual benchmark files in snapshots.** This needs exceptions in both import and workspace policies. `TaskTrackerDefinition` also exposes case identifiers, so it must still be split. The path exceptions would be easy to widen accidentally and create a second privacy rule to maintain.
3. **Omit harness classes from repository checks.** This can hide the failure but would not check the submitted repository source as a whole, so it does not meet the goal.

## Proposed change and verification

Move only the contracts and the dependency edge; keep JSON field names and evaluator outcomes unchanged. Update benchmark-side imports, `RunCommandService` injection, and affected tests. Check that the imported source set contains the shared contracts but no benchmark Java source or private fixtures. Run focused unit tests, then build and test the filtered source in the pinned repository runner using a temporary snapshot from this branch. Record the exact commands, commit, receipt statuses, and environmental limits. A full console task on `main` can be repeated after the PR merges because repository intake intentionally accepts only local `main`.

This design does not approve a live model experiment or the M3 implementation.
