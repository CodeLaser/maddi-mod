# Finishing a cut-short analysis pessimistically

Status: design, 2026-12-14 (Bart's approval via test-manager). Code in `IteratingAnalyzerImpl`.

## Problem

The iterating analyzer stops in one of three ways: a certified fixpoint, a plateau, or a cap. Under a cap the
values it holds are provisional, and provisional values can be optimistic. The guava timing run (2026-12-14) showed
it: with `MAXITER=3` or `1`, 35 to 40 verdicts were *stronger* than the certified run (`nonModifying` false→true on
`AbstractFutureState.AtomicHelper.gasListeners`, `VarHandleAtomicHelper.casValue`; `@FinalFields`→`@Immutable(hc)`),
and with any cap thousands of verdicts stayed undecided. A coarser `--resolution` level may only weaken verdicts
(modified, dependent, mutable), never give a wrong unmodified; so a cap needs a finishing step.

## The two caps

- **The iteration cap**: `Configuration.maxIterations()`, the pass budget of each round (maddi's
  `ModificationOptions.maxIterations`, refactor-base's `jfocus.modification.analysis.max.iterations`, the
  diagnostic `MAXITER`). A round is cut when its last pass ends at the budget without certification.
- **The reachability round cap**: `Configuration.maxReachabilityRounds()`, the number of MODREACH
  pass / re-derivation rounds (until now the constant `MODREACH_MAX_ROUNDS`, env `MODREACH_ROUNDS`, default 10).
  The rounds are cut when the last allowed round still wrote changes: the re-derivation after it is not checked by
  another pass. Diagnostic env `MAXREACHROUNDS` in `AnalysisEngineImpl`; the formal option belongs in
  `ModificationOptions` (maddi-analysis-api, maddi-core's area).

A plateau exit is not a cap and keeps today's behaviour. So does a certified run: nothing below runs, and the
verdicts stay byte-identical.

## The finishing step

When a run was cut at least once, before the eventual contraction, the fingerprint and the guard:

1. **Unsettled elements.** At every cut, the elements whose summary changed in the last pass (the worklist's
   would-be seeds), or every element when the pass ran without a worklist, are added to the unsettled set. At a
   round cut, the elements the last round changed. The set is closed over the readers in the dependency graph
   (who calls, reads or overrides what changed), and every member brings in its owning type, that type's fields
   and its own parameters: their verdicts read its summary.
2. **Weak values.** Every unsettled element, unless its value is contracted (`contracted(..)`, a declared contract
   is not the analyzer's to weaken), gets the weak end of each verdict: `NON_MODIFYING_METHOD`,
   `STRUCTURALLY_NON_MODIFYING_METHOD`, `UNMODIFIED_PARAMETER` / `_FIELD` (and their structural variants) false;
   `INDEPENDENT_*` dependent; `IMMUTABLE_*` mutable; `CONTAINER_*` false; the eventual family removed (not
   eventual). Written by remove-then-set, past the controlled overwrite and the MODREACH freeze.
3. **Undecided values.** Every element of the analysis order, its parameters and fields included, whose
   modification, independence or immutability is still undecided gets the same weak value.

Gate `NOPESSIMISTICFINISH` switches the step off, for A/Bs.

## What it costs

Precision only where the run did not settle: the weaker counts per level are the price, measured on guava
against the certified run (iter10, iter3, iter1, reachability-round cap 1). Acceptance: 0 stronger, 0 undecided.

## The work ceiling (not changed now)

`IncrementalFixpointEngine`'s work ceiling (`-Dmaddi.workCeiling`) degrades a method to its shallow summary, and
the shallow summary is optimistic for independence (guava, ceiling 100k: 134 independence verdicts and 9
unmodified stronger). Making it pessimistic would take: marking the degraded methods (the engine knows them:
`DegradedAnalysisException`), and treating them as unsettled elements in the step above, i.e. their verdicts weak
and their readers closed over. The shallow summary's links themselves could stay, since the step only touches
verdicts; whether the links also need a weak form (every parameter linked to the return value and to `this`) is
the open question, to be measured the same way.
