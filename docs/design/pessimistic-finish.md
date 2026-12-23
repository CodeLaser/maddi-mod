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

When a run was cut, and no later certification covers the cut (next section), after the eventual contraction and
before the fingerprint and the guard:

1. **Unsettled elements.** At an iteration cut, every element. (A first version took the readers' closure of what
   the last pass changed; on guava that closure already held 75-100% of the elements and still missed a reader of
   a field, `MoreFilesTest.root()`, which came out stronger than the full run.) At a round cut, the elements the
   last round changed, closed over their readers: the dependency graph's edge sources (who calls or reads what
   changed), the methods an unsettled method overrides, the owning type with its fields, and a field's owner's
   methods and constructors (their summaries read the field's verdict without a graph edge).
2. **Weak values.** Every unsettled element, unless its value is contracted (`contracted(..)`, a declared contract
   is not the analyzer's to weaken), gets the weak end of each verdict: `NON_MODIFYING_METHOD`,
   `STRUCTURALLY_NON_MODIFYING_METHOD`, `UNMODIFIED_PARAMETER` / `_FIELD` (and their structural variants) false;
   `INDEPENDENT_*` dependent; `IMMUTABLE_*` mutable; `CONTAINER_*` false; the eventual family removed (not
   eventual). Written by remove-then-set, past the controlled overwrite and the MODREACH freeze.
3. **Undecided values.** Every element of the analysis order, its parameters and fields included, whose
   modification, independence or immutability is still undecided gets the same weak value.

Gate `NOPESSIMISTICFINISH` switches the step off, for A/Bs.

## A cut that a later certification covers (maddi-mod#300)

A run goes on after an iteration cut when a later step (a MODREACH round, an ownership round, the eventual deferral)
grants a new pass budget, and it can certify then. Until 2026-12-23 it was weakened all the same: Exposed, which needs
about 30 passes, ended with 0 immutable types or 224, depending on the pass count.

The passes after the cut are the ones an uncut run makes, and a clean full pass covers everything they compute. That
includes the downgrades a pass refuses (`TolerantWrite`): an uncut run ends with the same ones. Measured on Exposed, cut
at 30 passes against never cut: 64 refused at the end of both, and all 24,287 verdict lines equal. A clean full pass
does not cover the three steps that run over the settled state and may have run over the cut one:

- **MODREACH** is the authority for the modification properties, which are frozen between its rounds. Its last round
  must have run over a certified state and written nothing. When the round cap leaves no round for that, the run stays
  weakened.
- **The ownership rounds** stop for good at the first one that finds nothing new.
- **The eventual deferral** runs once, and what it derives is write-once.

So at the first certified stop after a cut, the last two are re-armed, once per run. The iteration cut is dropped at the
end when the run is certified, no iteration cut came after the re-arming, and MODREACH has settled as above. Otherwise
every element is weakened, as before. A cut by the reachability round cap keeps its own mark and its own unsettled
elements either way. An incremental run keeps its mark: MODREACH does not run in it.

**Such a run ended stronger than an uncut one, and no longer does.** The call-cycle restart (#195) ran once, at the first
certification: before the first MODREACH round in an uncut run, after it in a run whose first round was cut. The later
restart clears modifications that kept themselves alive in a call cycle. Fernflower cut at 6, 9 or 12 passes: 7 verdicts
stronger; guava cut at 17, 18 or 19: 27, the same in all three. Read against the sources these verdicts are right
(guava's `Joiner` is immutable). Guava first had 7 more that were wrong, on `AbstractFutureState.listenersField`: a
modification the link engine did not see, right in the uncut run only because of test code (#306, fixed).

So every run now restarts the call cycles once more after its first MODREACH round, and an uncut run gives those same 7
and 27. Gate `NOLATECYCLERESTART`: once only, as before. No small example is known; the check is in
`TestFernflowerNullabilityCauses` (slow).

Gate `KEEPITERATIONCUT`: a run once cut stays weakened, for A/Bs.

## A last reachability round with nothing but upgrades (maddi-mod#210)

The round cap marks a run as cut because no round checks what the last one's writes lead to. When the last allowed round
runs over a certified state and has only FALSE->TRUE to write (structural twins included), it writes nothing. The state
it ran over then stands: every element that round reached is FALSE in it, and the verdicts not upgraded are at most too
weak. The run counts as settled. Writing the upgrades and trusting them would not do: an upgrade can lead to a downgrade
one round later (#137).

Trino needed this (245,220 elements, 2026-12-23). Its first round was cut by the iteration cap, which a later
certification covers only when MODREACH settles. Rounds 6 to 10 each upgraded one more caller in a single chain of
structural verdicts; round 10 met the cap, so MODREACH had not settled, and all 245,220 elements were weakened: 35 of
153,760 methods left non-modifying, no immutable type. Gate `NOLASTROUNDHOLD`: the old rule, for A/Bs.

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
