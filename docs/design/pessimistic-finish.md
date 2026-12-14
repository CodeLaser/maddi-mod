# Finishing a cut-short analysis pessimistically

Status: built, 2026-12-14 (Bart's approval via test-manager). Code: `IteratingAnalyzerImpl`, `PessimisticFinish`,
`SettledTracker`; test `TestPessimisticFinish`.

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

1. **Unsettled elements**: the elements not provably final (next section).
2. **Weak values.** Every unsettled element, unless its value is contracted (`contracted(..)`, a declared contract
   is not the analyzer's to weaken), gets the weak end of each verdict: `NON_MODIFYING_METHOD`,
   `STRUCTURALLY_NON_MODIFYING_METHOD`, `UNMODIFIED_PARAMETER` / `_FIELD` (and their structural variants) false;
   `INDEPENDENT_*` dependent; `IMMUTABLE_*` mutable; the eventual family removed (not eventual). A method's
   parameters go with the method; a type's fields are elements of their own. Written by remove-then-set, past the
   controlled overwrite and the MODREACH freeze.
3. **Reachability.** With modification decided by reachability (MODREACH), a fresh pass over the current state
   with extra seeds; settled nodes it reaches go to modified, and their consumers become unsettled; repeated until
   a round weakens nothing (next section).
4. **Undecided values.** Every element whose modification, independence or immutability is still undecided gets
   the same weak value.

Gate `NOPESSIMISTICFINISH` switches the step off, for A/Bs; it also switches the clock off.

## Which elements are settled, and why the set is complete

History: the first version weakened the readers' closure of what the last pass changed, over the dependency graph
plus a list of edge kinds. On guava (`MAXITER=3`) it missed `MoreFilesTest.root()`, which reads the static field
`FS`: a list of edge kinds can always miss one. The second version weakened everything at an iteration cut: safe,
but a capped one-pass run of an acyclic project then said nothing positive (`Point.x()` modifying).

The present version does not list edge kinds; it observes them. `SettledTracker` keeps a clock:

- **Reads.** Every element's analysis (`processElement`, the abstract-method fold, the field sweep, the type pass,
  the cycle restart, the shallow settling) runs with the element as `ConsumptionEdgeRecorder`'s current element, and
  every `Info.analysis()` call made meanwhile records an edge from it to the element whose map was touched. That
  hook sits in `InfoImpl.analysis()` and `ParameterInfoImpl.analysis()`, the only way to an element's analysis
  map: there is no reader the recorder does not see. Parameters count as their method.
- **Starts and changes.** Per element, the clock time its last analysis started; and the last time its map (or a
  parameter's) changed: at the end of its own analysis, compared with a snapshot, or by anyone else, seen by
  comparing every map with its snapshot before each pass and at the finish (cross-element writes, MODREACH's
  writes, the clearing of the derived family).
- **Stale.** An element is stale when it was never analyzed, when its own map was changed by someone else after
  its analysis started, or when an element it touched changed after its analysis started.
- **Unsettled** = the stale elements closed over their consumers (the reverse edges), plus a bond in both
  directions between a local or anonymous type's members and their enclosing method (the one place where one
  method's statement-level maps, which the recorder does not hook, are read by another).

Why an element outside that set is final: the next pass recomputes an element from its own map and what it reads.
Nothing a settled element read changed after it read it; so, by induction over the following passes, the elements
that change in pass k+1 are consumers of elements that changed in pass k, and the unsettled set is closed under
consumers. The argument rests on four properties, stated so they can be checked:

1. Every cross-element read goes through `Info.analysis()` (true by construction: it is the only accessor), apart
   from statement-level maps, covered by the enclosing-method bond.
2. An element's analysis, rerun on the same inputs, writes nothing (its own change does not make it stale): the
   acyclic test checks one pass in dependency order leaves nothing stale and gives the full run's verdicts.
3. The analysis is monotone: an element computed from inputs that are weaker than the final ones is not stronger
   than its final value. This is what lets a settled element keep a value computed from an input the finish later
   keeps weak.
4. One analysis at a time per JVM: the recorder and the clock are static (as they already were for the recorder).

Passes the clock does not cover, ownership and nullability, make every element unsettled when they are on.

**Reachability.** The MODREACH pass decides the three modification properties as reachability over a graph built
from every method's links: a global function, not an element reading elements. Settled methods' links are final,
so their edges and seeds are; unknown are only what unsettled methods' links will become. A method's links can
modify only its own nodes (receiver, parameters) and fields its links name; those links name variables of its
body and of the summaries it reads, and a settled summary names only variables of its own method's statements. So
the extra seeds are: every unsettled element's own nodes, every field in the statement-level links of an unsettled
method and of every method it consumed (an abstract method: its implementations), and every field it consumed
directly. The reach from the pass's own seeds plus these, over the current graph (a superset of the final graph's
edges between settled nodes), holds every node any completion of the run can reach. A settled node inside it that
is not yet modified goes to modified, which makes its consumers unsettled; the loop repeats until nothing moves.

Two of the pass's outcomes are not functions of the graph but of the run's history, and a capped run does not share
its history with the full one: a node with an incomplete frontier (tainted) keeps the value the fixpoint had when
the first round froze the three properties, and a node that oscillated over the rounds settles at FALSE (#137).
Guava, `MAXITER=3` and `1`, first version of this clock: `ChecksumMethodHandles.updateByteBuffer` (a
`MethodHandle.invokeExact` call without argument links, so tainted) kept a TRUE frozen from a provisional pass. So
at a cut a settled node with an incomplete frontier, or whose main value was FALSE after any round, goes to
modified as well.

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
