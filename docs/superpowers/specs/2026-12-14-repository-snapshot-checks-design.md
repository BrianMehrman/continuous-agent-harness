# Repository snapshot checks design

Status: Owner-approved contract approach, 2026-12-14; review findings incorporated 2026-12-15. Implementation and verification remain open. Cross-reference: [LAB-02 backlog](https://github.com/BrianMehrman/ai-engineering-lab/blob/72dbe981239437123553718c49fffb588672f63e/plan/08%20-%20Backlog.md).

## Intent

Repository tasks created from this harness should be able to run their own build and test checks in the isolated repository runner. The current snapshot excludes all `benchmark/` Java sources, while `RunCommandService`, `RunActivitiesImpl`, and `ToolRouter` depend on three types there. The [handoff](../../STATUS.md) reports failed console checks; this design addresses that source-level dependency gap without making evaluator cases or fixtures model-visible.

## Boundaries

- Keep repository snapshots immutable, bounded, and selected from the committed Git tree. Preserve the existing blanket exclusion of `benchmark/` sources and fixtures.
- Keep `TaskTrackerEvaluator`, `TaskTrackerCases`, and the case-name list in `TaskTrackerDefinition` host-only. Do not change evaluator decisions, tool semantics, run state, database schema, or M3 scope.
- Preserve the benchmark evaluator's source digest coverage when public contracts move out of `benchmark/`.
- Preserve the existing snapshot exclusion of `src/test/resources`. The two small public Ollama response fixtures currently needed by unit tests can live inside their test source; do not broaden model-visible paths to fix a test resource dependency.
- A successful pre-merge check means the repository runner's host-owned `BUILD` and `TEST` receipts succeed for a representative filtered snapshot. LAB-02 closes only after a post-merge repository console task, based on local `main`, records a successful check and shows that receipt in the console. Ready for review alone is not proof that the check passed. Any live model run needs its own bounded authorization and evidence.

## Approaches

1. **Move shared contracts out of `benchmark/` (selected).** Put `Evaluator` and `Evaluation` in `execution/`; add a small `BenchmarkDefinition` interface in `runs/` for the three metadata methods used by `RunCommandService`. Keep `TaskTrackerDefinition` as the private implementation. Update callers and tests, and add the moved contracts to evaluator source digest inputs. The snapshot policy can remain a blanket exclusion, so future evaluator files stay private by default.
2. **Allow individual benchmark files in snapshots.** This needs exceptions in both import and workspace policies. `TaskTrackerDefinition` also exposes case identifiers, so it must still be split. The path exceptions would be easy to widen accidentally and create a second privacy rule to maintain.
3. **Omit harness classes from repository checks.** This can hide the failure but would not check the submitted repository source as a whole, so it does not meet the goal.

## Proposed change and verification

For production code, move only the contracts and the dependency edge; keep JSON field names and evaluator outcomes unchanged. Update benchmark-side imports, `RunCommandService` injection, and affected tests. Embed the two small public Ollama response fixtures in `OllamaAdapterTest`, then remove their unused resource files. Scan imported production and test Java for excluded benchmark imports. Check that the imported source set contains the shared contracts but no benchmark Java source or private fixtures. Run focused unit tests, then build and test the filtered source in the pinned repository runner using a temporary snapshot from this branch. Record the exact commands, commit, receipt statuses, and environmental limits. After the PR merges, verify the console path on local `main` and confirm a successful host check receipt is visible before marking LAB-02 complete; if that needs a live model run, obtain bounded authorization first. Repository intake intentionally accepts only local `main`.

This design does not approve a live model experiment or the M3 implementation.
