# Aliases after a join: where the spellings come from, and a proposal

Status: proposal for review, 2026-12-07. Nothing in the engine has changed. The experiments below used two
throwaway gates that are not committed.

## 1. The question

A 770-line find-or-create method in closed-core reaches the work ceiling of 30 million in each attempt, takes
six minutes, and falls back to a shallow summary. Its shape:

```java
for (Comp cur : comps) {
    Node node = find(schedule, cur);                 // an element of schedule.nodes, or null
    if (node == null) {
        node = new Node(schedule, cur, profile);     // node.parent = schedule
        schedule.setNodes(add(schedule.getNodes(), node));
    }
    ... node and schedule.gI().x are used, K field paths of the schedule ...
}
```

The object graph has a cycle (node → parent → nodes → slot → node), and `node` has two origins that are joined
after the `if`. Is the cost a property of cycles, and is there a structural remedy?

`TestParentPointerCycleWork` (scratch, not committed) generates this shape with K field paths, and variants
without the back pointer, without the find, without the append, and without all three.

## 2. What the trace shows

Every group creation in the K=2 method was traced to its caller, with the analyzer's link options.

| Where the group is made | Groups | Example |
|---|---|---|
| A statement's own assignment (`addStatementLink`) | 9 | `$__sv_parent: {node.parent, 0:schedule}` |
| The expansion mirroring an edge onto fields (`MakeGraph.expandGraph` → `mergeEdgeBi`) | 19 | `$__sv_parent1: {node.parent, $__sv_node1.parent}` |

Inside the create block the graph is canonical: six groups, one vertex per object, and `node.parent.nodes` is
spelled `$__sv_parent.nodes`. All 19 other groups appear after the join. The chain, step by step:

1. **The join evicts.** `node`, `node.parent`, `node.comp`, `node.profile` and the appended slot are in a group
   in one alternative only. `planJoin` evicts them and leaves a plain edge to the representative
   (`node ← $__sv_node1`, the created object). This is as designed: a group is an identity claim, and the join
   cannot make it.
2. **The next expansion mirrors the plain edge onto every field of both ends**, eagerly:
   `node.parent ← $__sv_node1.parent`, then `$__sv_node1.parent.nodes ← $__sv_parent.nodes`,
   `….c0.links ← $__sv_parent.c0.links`, and so on, one per field vertex the schedule has.
3. **Each mirror goes through `mergeEdgeBi`, which collapses an assignment into a group.** So the identity the
   join declined for the object is asserted for each of its fields: `$__sv_parent1: {node.parent,
   $__sv_node1.parent}`, a second variable for the schedule.
4. **The new representative is a new root.** `$__sv_parent1` is a variable of type `Sched` without a scope. Its
   fields are new vertices, and they are mirrored in turn.
5. **The lap guard restarts at each root.** `makeComparableSub` refuses a path that passes the same field owner
   twice, which bounds one path to one lap of the cycle. It counts from the path's root. A representative minted
   from a path (`$__sv_parent1.nodes[…].parent` → `$__sv_parent2`) starts the count again, so every generation
   of groups buys another lap. The expansion loop itself runs until nothing changes (30 rounds at most).

The result at K=2: four roots for the one schedule (`$__sv_parent`, `1`, `2`, `3`), three groups for its
`nodes` array, six for its two `links` arrays, and slot names whose index is itself respelled
(`$__sv_parent2.nodes[$__sv_parent2.nodes.length]`).

So the multiplication is not caused by the cycle as such. It is caused by steps 2 and 3, on any join of a
variable that has fields. A cycle makes it self-feeding through steps 4 and 5.

## 3. Two experiments

- **Gate D** (demand): for a plain edge `a ← b` with `a` a local variable, a real field of `b` is not copied
  onto `a` unless `a.f` is already a vertex. Fields of `a` are still mirrored onto `b`. Crude on purpose: it does
  nothing at extraction to compensate.
- **Gate P** (plain): a mirror of a plain assignment edge stays a plain edge; it never makes a group.

### On the reproducer

Work per method (the ceiling in the test is 10 million):

| Variant | Arm | K=2 | K=4 | K=8 | K=16 |
|---|---|---|---|---|---|
| no cycle, no find, no append | any | 21k | 98k | 619k | 4.5M |
| full | base | 1,071k | 2,244k | 6,700k | tripped |
| full | D | 238k | 419k | 1,058k | 3,947k |
| full | P | 370k | 889k | 3,245k | tripped |
| full | P+D | 231k | 482k | 1,403k | 5,612k |
| no append | base | 172k | 457k | 1,789k | 9,689k |
| no append | D | 121k | 257k | 781k | 3,341k |
| no append | P | 205k | 669k | 3,035k | tripped |

Mirror-made groups in the K=2 method: 19 at base, 4 with D (the four fields of `node`), none with P+D.

- D removes most of what the cycle adds: the full variant goes from 50 times the no-cycle baseline to 11 times
  at K=2, and below the baseline at K=16.
- P is worse than D everywhere from K=4, and worse than base for the variant without the append. A plain mirror
  keeps each spelling as its own vertex; a group at least folds two spellings into one.
- The baseline without any cycle grows eight-fold per doubling of K. That is a second problem (section 5).

### On the closed-core method

| Arm | Run until the method is done, startup included | Counted work | Graph, stored facts |
|---|---|---|---|
| base | 359 s | over 30M, tripped twice, shallow fallback | 421 vertices, 13,057 |
| P | 79 s | over 30M, tripped twice, shallow fallback | 463, 21,612 |
| P+D | 74 s | over 30M, tripped twice, shallow fallback | 474, 19,540 |
| D, ceiling lifted | 318 s, with two more heavy methods completing | 349M, completed | 749, 77,293 |
| P+D, ceiling lifted | 364 s | 586M, completed | 1,331, 287,526 |

- The statement after the join held 79% of the graph work counted at base. With D it holds 0.6% (1.5M of 258M).
  The hotspot the reproducer models is gone.
- The method is still 12 times over the ceiling. With D its work is spread over the statements that follow the
  loop joins, and its facts are 76% `∩` and 13% `≤`/`≥` (section 5).
- The same two attempts of 30M take 79 s instead of 359 s, because the scope-alias walk (half of the profile
  at base, not counted as work) shrinks with the number of groups: 142 group roots at base, 85 with P+D, at
  the trip.
- P+D costs more than D, as on the reproducer.

### On the link suite

620 tests. D changes 1, P changes 4. `TestAdapterChainGrowth` fails under both; under P it is the
duplicate-name check: two distinct field references print as `$__sv_return wrapList.delegate.delegate` (the
message under D was not kept). That is a unicity violation the gate exposes; it needs its own look before a
rule goes in. The three others under P are `TestReassignedSource` and `TestRecursiveResult` (other links than
pinned) and `TestRemoveChainWork` (255 links, over its bound).

## 4. Proposal: an alias has no fields of its own until the code names one

The engine already has a model for a variable that may hold an object without being it:
`SharedVariables.evictedFrom` and `detachedIn`, read by `detachedAliases` (modification) and by the
`detachedReps` loop in `WriteLinksAndModification` (the representative's facts, translated onto the evicted
variable at extraction). The expansion duplicates that model eagerly, per field, and as identities.

**Rule. Fields of an alias are created on demand.** For a plain edge `a ← b`:

- a field of `a` that exists (the code read or wrote through the alias) is mirrored onto `b`, as now;
- a field of `b` is not copied onto `a`. When a later statement names `a.f`, that statement creates the vertex
  and the next expansion links it.

What the eager copy gave, and what replaces it:

| Need | Replacement |
|---|---|
| The summary of an alias that is an endpoint (`return h` after `h = new H(v)` in one branch) | The `detachedReps` translation at extraction, extended from evicted members to every plain assignment source, transitively |
| A modification of the object reaching the alias, and the reverse | `detachedAliases`, unchanged; the `§m` faces live in `VirtualModificationIdenticals`, not in the engine, and stay mirrored |
| A fact that crosses a local alias between two endpoints (`p.f ← a ← b` with a fact on `b.g`) | The same transitive walk over sources at extraction; gate D does not cover this case |

With the rule, a representative is minted from a path only for a field the code names through the alias (four
at K=2, independent of K), so the lap guard of step 5 holds in practice.

**Left open: those remaining groups are still identities derived from a may-edge.** `{node.parent,
$__sv_node1.parent}` says the found node's parent is the created node's parent. Gate P removes the claim and
costs more, because under the object-graph labels every extra vertex is paid for quadratically. I would decide
this after section 5, not before.

**An invariant to assert.** No group consists only of fields of representatives, and no index expression
names a representative that has a member spelling. A census gate, like VFNAMECHECK, would count violations per
method on the corpora and measure how common the shape is.

What stays as it is: groups for assignments on every path, `planJoin`, the eviction edges, the records and
their reconstruction (sv-reconstruction-techniques.md §1 to §4). `Graph.mirrorFaces` already copies a member's
faces onto the representative at the join and deliberately not the other way round (activemq's
`BrokerService.addInterceptors`); the rule is that asymmetry, applied by the expansion as well.

## 5. The larger term: the object-graph labels

The completed closed-core method (arm D) has 725 vertices in its dump: 360 rooted at 188 group
representatives, 145 at constants, 109 at call intermediates, 105 at locals. The families of same-named groups
are small (14 at most), so after D the vertices are mostly distinct things. Its 315,516 facts are:

| Label | Facts | Share |
|---|---|---|
| `∩` (overlap, computed per statement, not stored) | 238,573 | 76% |
| `≤` / `≥` (in the object graph of) | 41,163 | 13% |
| everything else | 35,780 | 11% |

399 vertices overlap with at least 400 others: one class holding more than half of the method.

The analyzer builds its link options with the object-graph labels on (the builder's default; `LinkToField` and
`ShadowModificationPass` read them since maddi-mod#119). sv-reconstruction-techniques.md §6b, which says
production excludes them, is out of date.

Since maddi-mod#92 the engine keeps `∩` as classes. The extraction writes pairs again: a class of n vertices
is n links for each member, at every statement. `≤`/`≥` are stored pairwise and composed pairwise. This is the
eight-fold growth per doubling of K in the reproducer's variant that has no cycle and no alias, and it is why
gate P loses: more vertices, quadratically more facts.

Both labels are reachability over the sparse containment and assignment edges. A structural remedy answers
them as queries (is `a` in the object graph of `b`; do they share a part) for the pairs a reader asks about,
which are summary endpoints and modified variables, not all n² pairs at every statement. I have not traced
the readers, so this is a direction, not a design.

## 6. Is the shape representative?

The alias mechanism: yes, and more widely than cycles. The trigger is a variable with two origins
(find-or-create, a default, a loop-carried variable) whose object has fields the method uses; a parent pointer
adds the self-feeding. How often it decides a method's fate is not measured: the census of section 4 on guava,
trino and closed-core, next to the list of methods that trip, would say.

The closed-core method is representative of something else as well: a long method in which most variables
hang off one or two context objects. There the object-graph labels decide, with or without a cycle.

## 7. Suggested order

1. The census gate. Read-only.
2. The duplicate name in `TestAdapterChainGrowth` under the gates.
3. The rule of section 4 behind a gate, extraction side first; link suite A/B, then FPDUMP A/B on two corpora.
4. A trace of who reads `∩` and `≤`/`≥`, at which statements and for which pairs, then a design for section 5.
5. The reproducer as a regression test with work bounds.

Steps 3 and 4 are independent. Step 3 is small and removes the self-feeding; step 4 is what brings the
closed-core methods under the ceiling.

## 8. Open questions

- Is a group made by a mirror ever meant as an identity? My reading is that it is a remnant of the time when
  every assignment was collapsed, before alternatives were joined.
- Does anything read a local alias's field that no statement names, other than through a summary endpoint?
- The rule moves work from the graph to the extraction of endpoints. For a method with many returned aliases
  that could cost more than it saves; the census should count those too.

## 9. Progress on section 5 (2026-12-07)

**Readers.** Within a statement, `∩` between two real variables is read only by the modification cascade
(`WriteLinksAndModification.holderElementModified`, `verdictAndFlips`), about the variables modified in that
statement. `ShadowModificationPass` and `LinkToField` read `∩` with a hidden-content end, and `≤`/`≥`.

**Gate `OVERLAPONDEMAND`** (off by default): a `∩` link between two real variables is written only for the
variables modified in the statement, and in full at the last statement. `WORKOPS` counts what the extraction
writes per label. On the closed-core method, base, 2.17M links are written before the ceiling: 50% `∩` between
real variables, 19% `∩` with one hidden-content end, 14% `≤`/`≥`. With the gate the extraction share of the
tripped attempt falls from 72% to 41%; the method still trips on graph work.

**The stored facts.** Of the 77,293 stored facts of the completed method (arm D), 41,163 are `≤`/`≥` (53%), and
42,900 of all stored facts (55%) are materialised: kept as raw edges when a variable left its scope.

**Gate `REACHCHECK`** (diagnostic): `≥` computed from the raw `≥` edges and the stored facts of the other
labels (creation where two facts compose into `≥` through a middle, growth along every fact that keeps `≥`, to
the right and to the left, and along itself), compared at every refresh with what the closure stores. Composing
with `≤`/`≥` gives only `≤`, `≥` or `∩`, so leaving their composites out of the derivation changes no fact of
another label. Over the link suite: 28,279 checks, 396,373 stored pairs, 57 missing, 58 extra. The missing ones
seen are composites whose support was rewritten afterwards (`⊇` flipped to `~` by a modification); the extra
ones meet a filter of `acceptComposite` on another path than the engine took (a constant marker as target, a
variable and its own field).

**Next.** Make `≤`/`≥` implicit as maddi-mod#92 made `∩`: no composites derived or stored, the rows computed
per closure version; a variable that leaves its scope stays as a hidden vertex of that computation instead of
being materialised pair by pair; `ImplicitOverlap` reads the computed rows. Then the 115 differing pairs, one
kind at a time.

## 10. `≤`/`≥` implicit as all pairs: measured, and not the way (2026-12-07)

Gate `REACHIMPLICIT` (off by default). Composites of `≤`/`≥` are not derived or stored; the pairs are computed
from the raw edges of the label and the stored facts of the other labels, read through `implicitSuccessors`,
and a pair that held only through a removed variable is kept as a raw edge. The second version grows the pairs
with the closure (a journal of added facts) and starts again from nothing only after a removal or a changed
label; every step is charged to the work count.

**Answers.** Link suite: 12 of 618 fail, the same 12 whether the pairs are grown or recomputed each time.

**Cost.** The first version did not charge the computation, so its counted work fell (reproducer, full
variant, K=2: 1.07M to 0.44M). Charged, the same method costs 9.2M. The pairs were computed from nothing 185
times, about 47k steps each for a graph of 44 vertices: after a vertex removal (85), after facts were retracted
by a modification (59), after a changed label (16), on a fresh engine (25).

On the closed-core method, ceiling lifted to 2,000M, one machine, one script:

| gates | work | result | time |
|---|---|---|---|
| `ALIASFIELDSONDEMAND` | 348.6M | completes | 347 s |
| + `OVERLAPONDEMAND` | 320.3M | completes | 290 s |
| + `REACHIMPLICIT` | 2,000M | trips | 680 s, 240 s of it in the `≥` computation |

`OVERLAPONDEMAND` takes the extracted `∩` links between real variables from 3.40M to 0.57M. In that arm the
graph work is 258M: 195M adding edges, 62M recomputing after a modification, most of it in the statements of
one loop body.

**Why it cannot be cheap in this form.** A removal or a retraction can take away what a pair rested on, and
without a record of that, every pair has to be computed again. A record of what each pair rests on is the
witness index: the stored closure is the incremental form of this computation. All pairs without witnesses
loses to all pairs with witnesses.

**What the composition table says.** `≥` is made only by the three downward labels `∋`, `≻`, `⊇` composed in
mixed kinds, and kept by them and by the assignment labels on either side. So `a ≥ b` is reachability along
downward edges, and the pairs are its transitive closure. A form that could win keeps only the edges, keeps a
removed variable as a nameless node while it still connects live ones (instead of materialising its pairs: 55%
of the stored facts of this method), and answers `a ≥ b` or a row by search when a reader asks. `ImplicitOverlap`
would then have to make its classes from the edges, not from the pairs. That is a redesign of the engine's
state, not a gate.

**Size of the prize.** On this method `≤`/`≥` are 41k of 315k closure facts and about 14% of the links
extracted. The alias rule decides whether the method completes at all, and overlap on demand removes most of
the real-to-real extraction. The remaining work is edge insertion and recomputation in one loop body, which
none of the three gates touches.

## 11. Where the graph work goes (2026-12-07)

Diagnostic `WORKOPS-DETAIL` (with `WORKOPS=<method>`): every visit of a propagation, by phase (inference,
optimization), direction (forward, backward) and outcome. One unit of work is one visit: a queued fact against
one fact of a row. The closed-core method with `ALIASFIELDSONDEMAND` and `OVERLAPONDEMAND`, 256.7M visits:

| outcome of the visit | visits | share |
|---|---|---|
| the two labels compose to nothing (`X`) | 151.5M | 59% |
| they compose to `∩`, which is implicit | 39.5M | 15% |
| the fact is there already, no better witness | 56.9M | 22% |
| weaker than the stored fact | 9.5M | 3.7% |
| refused by a filter, a target, a witness, the history | 6.5M | 2.5% |
| a better witness for a stored fact | 0.43M | 0.17% |
| a new fact | 0.25M | 0.10% |

So 74% of the work is a composition whose two labels are known beforehand to give nothing the engine stores,
and one visit in 400 changes anything.

By direction: backward 72%, forward 27% of the inference phase; the optimization phase is 1.7%. Backward walks
the closure row of the fact's source; forward, in the inference phase, only the raw edges of its target.

The largest dead compositions: `≤ . ≥` 21% (two things inside one container: siblings, no relation), `≺ . ≻`
8% (two fields of one object), `≥ . ≤` 5.5% and `≥ . ≺` 3.3% (both `∩`), `≈ . ≻` and `≺ . ≈` 3.7% each.

`≤`/`≥` take part in 62% of all visits: 127.7M dead compositions with one of them as an operand, and 30.5M
visits that re-derive a stored `≤`/`≥` fact. As the queued fact of a dead composition: `≥` 19%, `≤` 18%, `≻`
12%, `≈` 9%, `≺` 7%.

**What follows.** A row read by label, with a table per label of the labels it composes with into something
storable, skips the 74% without changing one fact: the skipped visits add nothing, improve nothing, and touch
no witness. That is a change of the row's data structure and of the two propagation loops, not of the
semantics. The 22% of re-derivations is the cubic cost of a stored closure and stays.

## 12. Counted work against time (2026-12-07)

A profile (JFR execution samples, 20,706 of them) of the same run, without the diagnostics. Where the time is:

| part | share of samples | counted as work? |
|---|---|---|
| per-variable extraction (`doVariableReturnRecompute`) | 45% | only the links of `followGraph` |
| of which `Graph.sharedAssignmentEdgeStream` | 18% | no |
| of which `FollowGraph.followGraph` | 15% | 10 units per link |
| propagation, backward and forward | 26.5% | yes, one unit per visit |
| `consistencyCheckSucceeds` (an assertion; the CLI's launcher enables assertions) | 11% | no |
| `materializeWitnessOrphans` | 7% | no |
| `buildOverlap` | 3.4% | no |

The work count of section 11 describes the 26.5%. A dead composition is one table lookup, so skipping the 74%
of dead visits lowers the count a method is cut off at by about three quarters of its graph part, and the time
by less than a quarter. For the ceiling that matters; for the clock the first three rows matter more:

- `sharedAssignmentEdgeStream` rebuilds the assignment edges inside a group for every variable of every
  statement, and nothing charges it;
- the consistency check walks all raw edges after every update, because the launcher runs with assertions on;
- extraction is already lower with `OVERLAPONDEMAND` than without.

## 13. Is the closure a function of the raw edges? (2026-12-07)

Gate `PATHCHECK` (diagnostic). At every refresh, the row of every vertex is searched over the raw edges alone:
the label of a path is the fold of its edges' labels, the label of a pair the best over its paths, the mirror
the reverse of the other direction; `∩` left out. No witnesses, no stored composites.

Over the link suite, 2,036,243 pairs: 1,996,794 the same (98.06%), 21,039 with another label, 15,217 only in
the closure, 3,193 only in the search. In the test JVM that ran most of the suite: 99.83% of 1,548,845. The
largest kinds outside the JVM of the algebra's own unit tests: `≈` only in the closure (4,658), `≺`/`≻` only in
the closure (1,885), `≻` stored where the search finds `≺` (664). Not yet looked at one by one.

So, up to these kinds, the stored closure with its witnesses is a cache of path queries over the raw edges.

## 14. The pairs where closure and search differ (2026-12-07)

`PATHCHECK` now names, for each differing pair, the witness of the stored fact (direct, materialised,
composite), whether the pair has a raw edge, and which label is stronger. One of the four test JVMs runs the
engine's own unit tests on synthetic graphs with other `best` functions; without it: 1,669,370 pairs, 99.38%
the same, 10,393 different.

| kind | pairs |
|---|---|
| only in the closure, composite witness, vertices connected | 6,726 |
| only in the search | 1,255 |
| other label, composite witness, the stored one stronger | 1,146 |
| other label, direct witness and raw edge, the stored one stronger | 725 |
| only in the closure, direct witness and raw edge | 398 |
| other label, materialised, the stored one stronger | 105 |
| other label, composite witness, the searched one stronger | 38 |

**The largest kind, read through (4,511 of the 6,726: `≈` only in the closure).** The stored fact is
`rv ≈ e.§<$$>` through `rv ≻ ret.§$` and `ret.§$ ≺ e.§<$$>`. The second rests on
`ret.§$ ← rv.§$ ≺ rv → e.§<$$>.§$ ≺ e.§<$$>`: the path from `rv` goes down into its own field, comes back up
through `rv`, and goes on. The search never passes through its start. The direct route, `rv → e.§<$$>.§$ ≺
e.§<$$>`, is one the table refuses on purpose (`→ . ≺` gives nothing), so the stored `≈` exists only by the
detour through the variable's own field.

**Not yet read through.** The other kinds; among them stored facts with a direct witness of another label
than the fact (`a ≺ b` witnessed by the raw edge `a ∩ b`), seen in tests with parent pointers, and pairs the
search finds stronger than the closure (38).

## 15. `≈` is a wanted fact; the closure against a fixpoint over the raw edges

Bart, 2026-12-07: `≈` is a fact to keep. Its one consumer is modification propagation (`x ≈ y`, y modified: x
modified, unless what they share is immutable or only y's hidden content).

`PATHCHECK=fix` compares the stored closure with a fixpoint computed from the raw edges alone (every pair composed
with every pair of its target, mirrors included, the same filters). Link suite without the engine's unit tests:
1,669,556 pairs, 99.47% the same (the left-to-right search: 99.38%); `≈` only in the closure 4,511 -> 4,242. So
grouping (the composition is not associative) explains little.

`PATHDUMP='<a> -> <b>'` prints the raw edges and both closures for one pair. On `TestSelfReferentialReassignment`
(`n = n.next` in a loop):

- Only in the closure: `ce0 ≈ n`, from `ce0 ≻ n1`, `n1 ≺ n`; `ce0 ≻ n1` from `ce0 → ret`, `ret ≻ n1`. At the
  check, the pair (ret, n1) holds `←`: `n1` was assigned to `n`, which is returned. `←` has the higher rank and
  replaced `≻`, and `→ . ←` composes to nothing. Both relations are true at once (n1 is the returned object and a
  field of it), one label per pair keeps only the stronger, and what was derived from the weaker one stays. Had
  `←` arrived first, the `≈` would not exist: the result depends on the order.
- Only in the fixpoint: `ce0 ≈ n` again, in another method, from `ce0 → r`, `r ≻ n1`, `n1 ≺ n`, all three stored;
  the engine has not composed them at that point. Not explained yet.

So `best` is not monotone under composition: a stronger label can compose to less than the weaker one it
replaces. An order-independent form needs, per pair, every label not made redundant by another, not the best one.

## 16. Several labels per pair, and every edge ever added

`PATHCHECK=multi` (the fixpoint keeps every label of a pair) over the link suite, without the engine's unit tests:
the `≈` only in the closure stay at 4,240, and 13,988 `~` appear that the closure does not have. So keeping every
label is not what the engine computes either, and it does not explain the missing `≈`.

All 4,240 come from one test, `TestRemoveChainWork` (four bucket slots shuffled, each assigned null at some
point). The example: `ce14 ≈ ce2`, two constant markers for null, from `ce14 → bucket.zero`, `bucket.zero ≈ ce2`,
while the pair (`bucket.zero`, `ce2`) holds the raw edge `≺` at the check, and `→ . ≺` composes to nothing.

`PATHCHECK=ever` runs the fixpoint over every raw edge ever added (removed vertices and replaced labels included),
every label kept. On that test: no pair only in the closure, and 45,956 `≈` only in the fixpoint. So what the
closure stores lies inside what the history of edges gives, and is a small part of it: which part depends on what
was removed or replaced when. The stored closure is a function of the history, not of the current edges.

Without that one test the left-to-right search and the fixpoint differ from the closure in about 0.3% of pairs.

## 17. A defined order of edges (Bart, 2026-12-07): equivalence first, then by strength

Section 16's reading of `TestRemoveChainWork` as removal was wrong. One statement (a summary applied at a call
site) submits `ce2 ≈ bucket.zero` and then `ce2 ≻ bucket.zero`; between the two the engine derives `ce2 ≈ ce14`
from the `≈`, which the `≻` then replaces. No vertex is removed. `PATHCHECK=ever` recovered the facts because it
keeps replaced labels.

What the order was: a statement's links by variable; the seeds of one update by vertex name; derived facts first
in, first out; a fact taken from the queue is composed even when its pair holds a stronger label by then. And the
raw edge of a pair held the last label submitted, the closure the best one.

Two gates, off by default:

- `STRONGFIRST`: inside one update, equivalence first, then by strength; a fact whose pair holds another label
  when taken from the queue is dropped; the raw edge keeps the best label of its pair. (`←` outranks `≡`, and
  plain strength order is not enough: `ret ≡ n` is what gives the stronger `ret ← n1`.) The engine does not know
  its labels, so the experiment recognises `≡` by its symbol; the order belongs to the algebra.
- `STATEMENTORDER`: a statement's links, and the mirrors expanded from them, enter the graph in that order.

Link suite against the fixpoint over the current edges (`PATHCHECK=fix`), without the engine's unit tests:

| | pairs different | only in the closure | only in the fixpoint | other label |
|---|---|---|---|---|
| today | 8,912 (0.534%) | 6,533 | 1,441 | 938 |
| `STRONGFIRST` | 8,780 (0.526%) | 6,522 | 1,441 | 817 |
| both | 1,506 (0.094%) | 113 | 1,161 | 232 |

Tests, both gates: 9 of 618 fail. `TestEngine.test1` (another witness for the same facts);
`TestFieldOfElementOfLocalArray`, `TestPrimaryOfElementOfCallResult` (`tokens[0] ∈ tokens` lost);
`TestReassignedLocalFaces`, `TestRecursiveCaseOne`, `TestRecursiveResult`, `TestStaticValuesRecord` (2),
`TestLanguageConstructs` (links gained, among them `b.variables ∋ 0:s` and `0:g ∋∋ $_ce3`). Not triaged.

## 18. The order of a statement's variables is not free: `STATEMENTORDER=pair`

Six of section 17's nine failures have one cause. In `Token first = array[0];` the links are `first ← array[0]`
and `array[0] ∈ array`. Sorted by label, the `←` comes first, and the group of shared variables gets `first` as
its representative where it had `array[0]`: the fact becomes `first ∈ array` and the summary loses
`tokens[0] ∈ tokens`. Which variable stands for a group depends on the order of arrival: a third order
dependence, above the engine.

`STATEMENTORDER=pair` keeps the order of the pairs and brings only the links of one pair (either direction)
together, strongest first. With `STRONGFIRST`, link suite against the fixpoint, without the engine's unit tests:

| | pairs different | only in the closure | only in the fixpoint | other label | tests failing |
|---|---|---|---|---|---|
| today | 8,912 (0.534%) | 6,533 | 1,441 | 938 | 0 |
| all links by label | 1,506 (0.094%) | 113 | 1,161 | 232 | 9 |
| links of one pair by label | 2,824 (0.177%) | 177 | 1,801 | 846 | 3 |

The three: `TestEngine.test1` (another witness), and `TestRecursiveResult`, `TestRecursiveCaseOne` (#127), which
fail with `STRONGFIRST` alone since the raw edge keeps the best label of its pair: `fa.first ≺ 0:n` expected,
`fa.first ← 0:n` now, on a pair that holds both during the computation. Open: which one is right.

## 19. Work and time with the order gates; how many relations one pair holds

Closed-core method, CLI, all arms with `ALIASFIELDSONDEMAND`, one machine, ceiling 2,000M:

| arm | time | work, the method | closure | work, two other large methods |
|---|---|---|---|---|
| base | 270 s | 348.6M | 77,293 | 187.4M, 75.4M |
| `STRONGFIRST` | 271 s | 363.0M | 74,543 | 176.0M, 69.7M |
| + `STATEMENTORDER=pair` | 260 s | 362.7M | 62,752 | 209.2M, 55.4M |
| base again | 271 s | 348.6M | 77,293 | 187.4M, 75.4M |

The order costs nothing and gains nothing in time; the closure of the method is 19% smaller with both.

The table against rank: for 141 of the 153 pairs of labels, the higher-ranked one composes to less than the lower
one somewhere. Rank is a priority, not an implication. Against a proposed implication (`≡` implies `←`, `→`; `∈`
implies `∈?`, `≤`; `≺` implies `≤`; `⊆` implies `~`, `≤`; `~`, `≈`, `≤`, `≥` imply `∩`; mirrors; not ruled on) the
table has 104 entries where a label gives less than one it implies, most about `∩`; among the others
`→ . ≺ = X` though `→ . ≤ = ≤`, `≻ . ← = X` though `≥ . ← = ≥`, `⊆ . ∋ = X` though `~ . ∋ = ∋?`.

`PATHCHECK=multi` reports every set of labels one pair holds in the all-labels fixpoint (`LABELSET` lines, and the
table as `LABELTABLE`). Link suite without the engine's unit tests, 838,918 pair-checks: 99.0% hold one label;
after removing implied labels (and `←`, `→` implying `≈`), 2,413 (0.29%) hold several, in 46 distinct
combinations. The largest: `{≻ ≈}` 434, `{≺ ≈}` 373, `{← ≺}` 245, `{≥ ≤}` 169, `{≺ ≥}` 158, `{≈ ≥ ≤}` 146,
`{→ ≻}` 133, `{≺ ≈ ≥}` 110, `{≡ ≻ ≺}` 86, `{∋ ≺}` 61.

The combinations are one label out of each of a few families (identity `≡ ← →`; field `≻ ≺ ≈`; element
`∋ ∈ ~ ⊆ ⊇ ∈? ∋?`; object graph `≥ ≤`; decoration `↗ ↖`), plus both directions within one family (`{≻ ≺}`,
`{≥ ≤}`).

## 20. The implication is ruled; the table entries that give less than it implies

Bart, 2026-12-07: the implication of section 19 is right (`≡` implies `←`, `→`; `←`, `→` imply `≈`; `∈` implies
`∈?`, `≤`; `∈?` implies `≤`; `≺` implies `≤`; `⊆` implies `~`, `≤`; `~`, `≈`, `≤`, `≥` imply `∩`; mirrors).

Against it, 83 of the 324 table entries give less than the entry of weaker operands they imply (the 104 of
section 19 counted every weaker pair, not every entry). An entry and its mirror are one decision: 45 rows. The
"implied" column gives the strongest result a weaker pair has, and that pair. Of the 45, 33 would become `∩`:
the table lets overlap compose in some entries (`∩ . ∩ = ∩`, `∩ . ~ = ∩`, `∩ . ∋ = ∩`, `~ . ∩ = ∩`, `≈ . ≤ = ∩`)
and not in their neighbours (`∩ . ≈`, `∩ . ≥`, `≤ . ∩` give nothing). Whether overlap composes at all is one
decision that settles those 33 rows together. The 12 others are rows 1, 4, 5,
7, 10, 21, 25, 27, 31, 41, 42, 45.

**element with element  (14)**

| # | entry | gives | implied | deliberate? |
|---|---|---|---|---|
| 1 | `~ . ⊇`, `⊆ . ~` | `∩` | `~` (`~ . ~`) | |
| 2 | `~ . ∈?`, `∋? . ~` | nothing | `∩` (`~ . ∩`) | |
| 3 | `~ . ∋?`, `∈? . ~` | nothing | `∩` (`~ . ∩`) | |
| 4 | `⊆ . ⊇` | nothing | `~` (`~ . ~`) | |
| 5 | `⊆ . ∈?`, `∋? . ⊇` | nothing | `≤` (`⊆ . ≤`) | |
| 6 | `⊆ . ∋?`, `∈? . ⊇` | nothing | `∩` (`⊆ . ∩`) | |
| 7 | `⊆ . ∋`, `∈ . ⊇` | nothing | `∋?` (`~ . ∋`) | |
| 8 | `⊇ . ∈?`, `∋? . ⊆` | nothing | `∩` (`⊇ . ∩`) | |
| 9 | `∈? . ∋?` | nothing | `∩` (`∩ . ∩`) | |
| 10 | `∈? . ∈`, `∋ . ∋?` | nothing | `∈?` (`∈? . ∈?`) | |
| 11 | `∈? . ∋`, `∈ . ∋?` | nothing | `∩` (`∩ . ∋`) | |
| 12 | `∋? . ∈?` | nothing | `∩` (`∩ . ∩`) | |
| 13 | `∋? . ∈`, `∋ . ∈?` | nothing | `∩` (`∩ . ∈`) | |
| 14 | `∈ . ∋` | nothing | `∩` (`∈ . ∩`) | |

**element with field  (11)**

| # | entry | gives | implied | deliberate? |
|---|---|---|---|---|
| 15 | `≈ . ~`, `~ . ≈` | nothing | `∩` (`∩ . ~`) | |
| 16 | `≈ . ∈?`, `∋? . ≈` | nothing | `∩` (`≈ . ≤`) | |
| 17 | `≈ . ∋?`, `∈? . ≈` | nothing | `∩` (`∩ . ∩`) | |
| 18 | `≈ . ∋`, `∈ . ≈` | nothing | `∩` (`∩ . ∋`) | |
| 19 | `≺ . ~`, `~ . ≻` | nothing | `∩` (`∩ . ~`) | |
| 20 | `≺ . ⊇`, `⊆ . ≻` | nothing | `∩` (`∩ . ⊇`) | |
| 21 | `≺ . ∈?`, `∋? . ≻` | nothing | `≤` (`≺ . ≤`) | |
| 22 | `≺ . ∋?`, `∈? . ≻` | nothing | `∩` (`∩ . ∩`) | |
| 23 | `≺ . ∋`, `∈ . ≻` | nothing | `∩` (`∩ . ∋`) | |
| 24 | `≻ . ∈?`, `∋? . ≺` | nothing | `∩` (`≻ . ≤`) | |
| 25 | `≻ . ∋?`, `∈? . ≺` | nothing | `≥` (`≻ . ≥`) | |

**element with object graph  (6)**

| # | entry | gives | implied | deliberate? |
|---|---|---|---|---|
| 26 | `≤ . ~`, `~ . ≥` | nothing | `∩` (`∩ . ~`) | |
| 27 | `≤ . ∈?`, `∋? . ≥` | nothing | `≤` (`≤ . ≤`) | |
| 28 | `≤ . ∋?`, `∈? . ≥` | nothing | `∩` (`∩ . ∩`) | |
| 29 | `≤ . ∋`, `∈ . ≥` | nothing | `∩` (`∩ . ∋`) | |
| 30 | `≥ . ∈?`, `∋? . ≤` | nothing | `∩` (`≥ . ∩`) | |
| 31 | `≥ . ∋?`, `∈? . ≤` | nothing | `≥` (`≥ . ≥`) | |

**field with overlap  (3)**

| # | entry | gives | implied | deliberate? |
|---|---|---|---|---|
| 32 | `∩ . ≈`, `≈ . ∩` | nothing | `∩` (`∩ . ∩`) | |
| 33 | `∩ . ≺`, `≻ . ∩` | nothing | `∩` (`∩ . ∩`) | |
| 34 | `∩ . ≻`, `≺ . ∩` | nothing | `∩` (`∩ . ∩`) | |

**element with overlap  (2)**

| # | entry | gives | implied | deliberate? |
|---|---|---|---|---|
| 35 | `∩ . ∈?`, `∋? . ∩` | nothing | `∩` (`∩ . ∩`) | |
| 36 | `∩ . ∋?`, `∈? . ∩` | nothing | `∩` (`∩ . ∩`) | |

**field with object graph  (2)**

| # | entry | gives | implied | deliberate? |
|---|---|---|---|---|
| 37 | `≤ . ≈`, `≈ . ≥` | nothing | `∩` (`∩ . ∩`) | |
| 38 | `≤ . ≻`, `≺ . ≥` | nothing | `∩` (`∩ . ∩`) | |

**field with field  (2)**

| # | entry | gives | implied | deliberate? |
|---|---|---|---|---|
| 39 | `≈ . ≻`, `≺ . ≈` | nothing | `∩` (`∩ . ∩`) | |
| 40 | `≺ . ≻` | nothing | `∩` (`∩ . ∩`) | |

**identity with identity  (2)**

| # | entry | gives | implied | deliberate? |
|---|---|---|---|---|
| 41 | `≡ . →`, `← . ≡` | `→` | `≡` (`← . →`) | |
| 42 | `→ . ←` | nothing | `≈` (`→ . ≈`) | |

**object graph with overlap  (1)**

| # | entry | gives | implied | deliberate? |
|---|---|---|---|---|
| 43 | `∩ . ≥`, `≤ . ∩` | nothing | `∩` (`∩ . ∩`) | |

**object graph with object graph  (1)**

| # | entry | gives | implied | deliberate? |
|---|---|---|---|---|
| 44 | `≤ . ≥` | nothing | `∩` (`∩ . ∩`) | |

**field with identity  (1)**

| # | entry | gives | implied | deliberate? |
|---|---|---|---|---|
| 45 | `≻ . ←`, `→ . ≺` | nothing | `≥` (`≥ . ←`) | |

## 21. Monotonicity as the criterion (Bart, 2026-12-07)

The criterion for the rows of section 20: composition is monotone in the implication (`a` implies `a'` and `c`
implies `c'` give `a . c` implies `a' . c'`). With labels closed under combination (a pair holds the combination
of all it is given), a monotone composition has one least fixpoint, reached in any order; associativity is not
needed for that. Two tables are monotone and nearest to today's:

- raised (the least monotone table above today's): the 83 entries of section 20 change, each to the value in its
  "implied" column; every result is a single label, no combination is needed in the table itself;
- lowered (the greatest monotone table below today's): 53 entries change, among them `≤ . ≤`, `≈ . ≈`, `~ . ~`,
  `∈? . ∈?`, `∩ . ∩` to nothing and `← . → = ≡` to `≈`. Transitivity goes: not a candidate.

So monotonicity settles overlap (it composes) and all 45 rows, by raising. An entry kept at nothing on purpose
(`→ . ≺`, row 45) is then a statement about the implication, not about the table: with `≺` implying `≤` and
`→ . ≤ = ≤`, it cannot stay nothing; either it becomes `≤`, or `→ . ≤`, `→ . ∩` and `≈ . ≺` go too.

## 22. Order of work, and the decisions so far (Bart, 2026-12-07)

Order of work: first a stable fixpoint and as much monotonicity as can be had; ratchets for what is reached and a
record of every decision; only then speedups and approximations, each measured against the ratchets.

Decisions:

1. `≈` is a fact of its own; it is not to be replaced by what it is derived from.
2. Edges come in a defined order within a statement and within one update: equivalence first, then by strength.
3. The implication of section 19 holds.
4. Composition is monotone in the implication. The table is raised (section 21), not lowered: the 83 entries of
   section 20 take the value their weaker operands give. `→ . ≺` and `≻ . ←` become `≤` and `≥`.
5. A pair holds every label it is given, as a predefined combination written by concatenation (`≻≈`, `←≺`).

Ratchets:

- `TestLinkNatureImplication`: the number of table entries that give less than the implication asks, 83 for the
  written table, 0 under `MONOTABLE=raise`; the number may only go down. Reversal keeps the implication.
- to come: the closure equals the fixpoint of the raw edges over the link suite (`PATHCHECK=fix`, 0 different),
  and the closure does not depend on the order of the edges of a statement.

6. `≡` stands above `←` and `→` on one pair, as the implication says, where rank put `←` first.

7. `←` and `→` do not imply `≈` (section 24): two assignments into one variable are alternatives. `→ . ←`
   stays empty. This amends 3.
8. The join of two alternatives is the closure of the union of their edges, not the union of their closures
   (section 24).

9. (2026-12-08, section 28) `← . →` gives `≗`, may be the same object, not `≡`. `≗` is implied by `←` and `→`,
   is its own reverse and does not compose with itself. `≡` is the unit of composition again; the `≡ . → = ≡`
   that followed from 4 is gone. `MONOTABLE=raise` is this table; `raise,ident` the one with `← . → = ≡`.

Still open under 9: whether the co-recipient rule of the shared variables (`NOSIBEQ`) keeps `≡`; whether `≗`
passes content as an assignment does or weakens it; the symbol.

## 23. First measure of the raised table and the combination labels

Link suite against the fixpoint of the current raw edges (`PATHCHECK=fix`), without the engine's unit tests,
commit `bfa15ae49`:

| arm | same | different | closure has more | fixpoint has more |
|---|---|---|---|---|
| today | 1,660,644 | 8,912 (0.534%) | 7,337 | 1,575 |
| `MONOTABLE=raise` | 1,763,899 | 12,424 (0.70%) | 7,645 | 4,779 |
| + `COMBOLABELS` | 1,841,387 | 15,971 (0.86%) | 92 | 15,879 |
| + `COMBODIAG=both` | 1,832,587 | 13,235 (0.72%) | 186 | 13,049 |

"Closure has more" is a pair or a stronger label only the closure holds: a fact that exists by history. With the
raised table and combinations it is all but gone (92 of 1.86M). What remains is one-sided: the engine derives
less than the fixpoint of its own raw edges. The two shortcuts `COMBODIAG` switches off (forward over the raw
edges only; the witness cycle check) explain 2,800 of the 15,900; the rest is not traced yet (pairs absent from
the closure: `≺`, `≻`, `≡`, `≈` to and from shared variables and return variables lead the list).

120 distinct combinations were made in the whole suite. 23 distinct tests fail under the raised table (with or without
combinations): their expected links were written against the old table.

## 24. What the engine misses: the join of alternatives

`PATHCHECK` now reports per method the smallest graph in which a pair differs (`PATHSMALL`), and `PATHDUMP` shows
for each fact of the fixpoint the two facts it is composed of. Only 50 methods of the link suite hold a
difference; the smallest have three vertices.

Two findings, both about a variable that is assigned in alternatives (`n = root; if (c) n = n.next;` gives
`n ← $__sv_n` and `n ← $__sv_n1`):

1. The raised entry `→ . ← = ≈` is wrong in meaning. It follows from `→ . ≈ = ≈` once `←` implies `≈`, and it
   makes the two alternatives share fields because one variable is assigned from either. `MONOTABLE=alt` drops
   the implication from `←` and `→` to `≈`; the raised table is then the same but for this one entry, which
   stays empty (82 entries change, not 83). Effect on the suite: 13,357 to 13,018 different.
2. The join of two alternatives is the union of their closures, deliberately not closed again
   (`unionWith`: "a composition of a fact of one alternative with a fact of another describes no execution").
   The raw edges are united too, so the fixpoint of the raw edges does compose across the alternatives, and so
   does the engine itself for every edge added after the join. `COMBODIAG=join` closes the union.

| arm (raised table, `alt`, combinations) | same | different | closure has more | fixpoint has more |
|---|---|---|---|---|
| shortcuts off (`COMBODIAG=both`) | 1,839,600 | 13,018 (0.70%) | 220 | 12,798 |
| and the join closed (`COMBODIAG=join`) | 1,865,777 | 3,099 (0.17%) | 3,085 | 14 |

With the join closed the engine derives all the fixpoint has, but for 14 pairs. What is left is the other
direction, in 17 methods: facts the closure keeps after a raw edge was weakened or replaced (`⊇` where the raw
edge is `~` now, `≻` where it is `≥`), and `≤` facts with no raw edge left.

To decide: whether a join is the union of the closures or the closure of the union. The first is not a function
of the edges (what is composed depends on whether an edge came before or after the join); the second composes
facts of different alternatives.

## 25. The closure as the fixpoint of the raw edges, under `COMBOLABELS`

After the rulings 7 and 8 the gate makes the engine exact where it took shortcuts: a new fact is composed with
the closure's pairs of its target, there is no witness cycle check, a join closes the union, and a weakening or
replacement of a raw edge recomputes the closure from the raw edges (the facts it kept were derived from the
label the edge had before: `copy.§es ≤ list` from `copy.§es ⊆ list.§es` when that edge had become `~`).
Not incremental; speed comes after.

Link suite, `MONOTABLE=raise COMBOLABELS=1 PATHCHECK=fix`, commit `c43449caa`: three methods still hold a difference
(`fill` of `TestBranchReadsEvaluationStage`, `solveAndListen`, `removeFromChain` of `TestRemoveChainWork`), all
other methods of the suite hold none. 36 tests fail on an expected value; one method reaches the work ceiling
(`TestAlternativeSources`, which tests exactly that).

A vertex that goes out of scope was the last cause: a witness covers a pair, not a member of its label, so a
second member derived through the removed vertex stayed (`bucket.zero ←≈ $_ce17`, the `≈` stale). Under the gate
the closure is recomputed from the raw edges that are left, and what a surviving pair held and the recomputation
does not give becomes a raw edge.

Link suite after that (commit `1542815ea`): 1,902,146 pairs the same, 18 different (0.001%), in two methods of one
test (`Builder.run`, `Manager.solveAndListen`): `x.jobs ≡ x.jobs.§<$$>.§$` in the closure, an identity between
a variable and its own field path, and its counterpart from the return variable. Not traced further yet.

86 tests in 39 classes fail, all on an expected value. Counting the links that differ: `∩` added 156 times, `≥`
34, `←` 13, `≤` 10, a handful of others; removed: `≺` 5, `∩` 3. The bulk is overlap that now composes.

## 26. langchain4j, first run with the gates

`TestLangchain4jCollections`, commit `797e2544a`, one machine:

| | today | `MONOTABLE=raise COMBOLABELS` | and `NOWORKCEILING` |
|---|---|---|---|
| time | 98 s | 126 s | not finished in 40 min |
| methods at the work ceiling | 0 | 9 | |
| verdict lines that differ | | 75 of 10,368 | |

The run without the ceiling stays in `JsonSchemaElementJsonUtils.fromMap(Map)`. At statement 6.6.3 of that
method: today 192 vertices and 16,622 facts in the closure; with the gates 310 vertices and 73,725 facts (77% of
all pairs). So it is not only the recomputation that is slow: the graph itself is larger and the closure dense.
Why there are more vertices is the next thing to find (suspected: more identity edges, each of which copies the
fields of one side onto the other in `MakeGraph.expandGraph`). The 75 verdict lines cannot be judged before
that: nine methods are degraded by the ceiling.

## 27. The suite at zero, and what `fromMap` shows

**The last 18 pairs** came from one assumption: that the closure is symmetric. It is not, since no composite
targets a return variable: `return m → a` is held without `a ← return m`. Backward composition listed the
successors of a vertex and reversed their labels, which (a) composed with a label the closure does not hold in
that direction, and (b) never found the return variable as a predecessor. Under `COMBOLABELS` the predecessors
are now looked up as such (a scan, exact), and a composite is accepted per member of its label only.

Link suite, `MONOTABLE=raise COMBOLABELS PATHCHECK=fix`, commit `68d457137`: 1,902,164 pairs, **0 different**
from the fixpoint of the raw edges. The 86 failing expectations are the same as in section 25.

**Second ratchet**: `PATHCHECK=strict` is `fix` with an error for every pair of a method's graph that differs.
Run with the two gates over the link suite, no test may fail on that error.

**`fromMap`** (`GRAPHDUMP=<method>` prints vertices and raw edges per statement). In the first pass the graph is
smaller with the gates than without (126 against 136 vertices at statement 6.6.3). It grows in the pass where
the method reads its own summary at its recursive calls: at 6.6.3.0.0, 1,098 raw `≡` edges against 78, and
fields nested on fields of other schema types (`$__sv_reference.description.§$s`).

The algebra behind the `≡`: the written table has `← . → = ≡`, and `≡` implies `←`, so monotonicity forces
`≡ . → = ≡` and `← . ≡ = ≡`: identity spreads along every assignment. `MONOTABLE=raise,unit` measures the
alternative, `≡` implying neither `←` nor `→` and staying the unit of composition:

| at 6.6.3 | vertices | facts in closure | run |
|---|---|---|---|
| today | 192 | 16,622 | 99 s |
| raise | 310 | 73,725 | not finished in 40 min |
| raise,unit | 246 | 42,947 | not finished in 25 min |

With the ceiling on, both variants have the same nine methods at the ceiling and 75 verdict lines that differ.
So the spreading identity is part of the growth, not all of it: the fixpoint of this graph is larger than what
the engine stores today, and the recomputation from the raw edges, exact by choice, is too slow for it.

## 28. `← . → = ≗`: may be the same object (a measurement, `MONOTABLE=raise,same`)

Bart, 2026-12-08: explore a lower "may be assigned" label for the composition of the two assignments. In the
code `≡` is still declared as "real equivalence, used for §m mutation links", but it is made between ordinary
variables by the table (`← . → = ≡`), by the co-recipient rule of the shared variables (`NOSIBEQ` opts out), and
by field mirroring of both.

The gate adds `≗`, its own reverse, implied by `←` and by `→` (so by `≡`), and changes these entries:

| | written | with `≗` |
|---|---|---|
| `← . →` | `≡` | `≗` |
| `≡ . →`, `← . ≡` | `→`, `←` (raised: `≡`) | `→`, `←`: `≡` is the unit, and monotone, as `→` implies `≗` |
| `≗ . →`, `← . ≗` | | `≗` |
| `≗ . ≗`, `→ . ≗`, `≗ . ←` | | nothing, as `→ . ←` |
| `≗ . R`, `R . ≗`, R a content nature | | R, as an assignment passes it; `≗ . ≺ = ≤`, `≻ . ≗ = ≥` |

`≗` is not mirrored onto fields, and is refused between a variable and its own field path, as `←` is.
`TestLinkNatureImplication` has no entry that gives less. The raised table with `≗` is kept in the scratchpad
only; `operator.adoc` is the written table.

**An order dependence it exposed, in both tables.** A label is kept reduced by implication, so `←` absorbs `≗`,
and the filters were asked about a label's members only. `←` refused (own field path) took the `≗` with it, or
not, by order of arrival: 198 pairs of the link suite. `restrict` now asks the filters about all a label says,
its members and what they imply (`LinkNatureImpl.implied`).

Link suite, commit `df7f54c20`, `PATHCHECK=fix`: raise 1,902,164 pairs, 0 different, 86 expectations fail;
raise,same 1,877,938 pairs, 0 different, the same 86 and `TestLinkNatureAlgebra`, which does not know the label.

langchain4j, `fromMap` at statement 6.6.3 (commit `6a2b89b27`, before the `restrict` change):

| | vertices | facts in closure | with the ceiling |
|---|---|---|---|
| today | 192 | 16,622 | 99 s, 0 methods at the ceiling |
| raise | 310 | 73,725 | 126 s, 9 |
| raise,unit | 246 | 42,947 | 145 s, 9 |
| raise,same | 229 | 36,169 | 240 s, 10 |

None of the three finishes `fromMap` without the ceiling in 25 minutes. `≗` halves the closure of the raised
table and settles the algebra; the volume that is left is the fixpoint itself, which is denser than what the
engine stores today, and the recomputation from the raw edges.

## 29. The order of a statement's edges: first measure

`EDGEORDER=reverse` enters the links of a statement, and the mirrors of an expansion round, in the reverse of
their usual order. `CLOSUREDIGEST` prints per statement the number of vertices, of pairs, and a hash of the
sorted pairs; `CLOSUREDIGEST=<part of a method's name>` the pairs and raw edges too.

Link suite, `MONOTABLE=raise COMBOLABELS PATHCHECK=strict`, commit `dca8fd4c2`, both orders: no pair differs from
the fixpoint of its raw edges in either. Between the orders:

| | |
|---|---|
| statements | 16,013 |
| with another closure | 119 (0.7%), in 41 of 1,434 methods |
| of which another number of vertices | 54 |
| same vertices, another number of pairs | 35 |
| same numbers, other pairs | 27 |
| tests failing | 86 usual, 89 reversed (4 only reversed, 1 only usual) |

So the engine gives one closure for one set of raw edges, and the raw edges are what depends on the order. In
the smallest case looked at (`find` of `TestRecursiveResult`, statement 1) the reversed order has a vertex
`$__sv_first` the usual order lacks, and raw edges carrying members that were derived (`→≻≺≈` against `→`):
a group of shared variables that forms in one order only, and derived pairs made raw when a vertex goes.

Reversing one of the two only (`EDGEORDER=links`, `=mirrors`, commit `e23dc94e2`), against the usual order:

| reversed | statements that differ | methods | tests failing |
|---|---|---|---|
| the statement's own links | 82 | 37 | 89 |
| the mirrors of an expansion round | 54 | 7 | 86 |
| both | 119 | 41 | 89 |

Two runs in the usual order give the same digest for every statement: the differences are the order's.

**First cause, removed.** What a surviving pair held when a vertex goes was made a raw edge in both directions.
The closure is not symmetric (no composite targets a return variable), so a derived `return m ≻ x` kept this way
gave a raw `x ≺ return m`, in the order where the pair had been derived through the vertex that went and not in
the other (`twoPaths` of `TestChainedReassignment`). It is now a raw edge in its own direction only
(`LabeledGraph.addOneWayEdge`); a statement's edge joins each direction with what that direction holds.

After it, commit `158abff2c`, against the usual order (86 tests failing):

| reversed | statements that differ | methods | tests failing |
|---|---|---|---|
| the statement's own links | 78 | 36 | 90 |
| the mirrors of an expansion round | 28 | 5 | 86 |

Left for the mirrors: `removeLast`, `removeDeepChain`, `buildValueSelector`, `shiftRight`, `fa`. For the links
the suspects are the groups of shared variables, whose representative follows the order of arrival.

**Second cause, removed.** A collapse into a shared variable removed the member's vertices and added their raw
edges again, read through the engine's outward view: the strongest label of each only, and nothing of what had
been derived for the member. Under the gate it is a rename of the vertices in the raw edges
(`IncrementalFixpointEngine.renameVertices`), each direction by itself, and the closure is the fixpoint of the
result: a rename and an added edge commute.

Commit `2628969f3`: links 76 statements in 34 methods (89 tests failing), mirrors 21 in 3 (86).

**What is left is the collapse itself.** With `NOSV` (no shared variables; 155 tests fail, the same in every
order, none on a pair off the fixpoint):

| reversed | statements that differ | methods |
|---|---|---|
| the statement's own links | 35 of 15,448 | 8 |
| the mirrors of an expansion round | 0 | 0 |

The eight are the builder benches (`X100.build`, `X200.build`, `X400.build`), `ListAdapter.adapt`,
`CollectionAdapter.wrapList`, and the three methods of `TestBranchReadsEvaluationStage`; not opened yet (the
work ceiling is the first suspect for the benches). So the engine and the field mirrors give one closure
whatever the order, and the groups of shared variables are where the order still decides: whether an
assignment joins a group, stays an edge, or evicts a source is asked of the groups as they are when it arrives.

## 30. Without shared variables: two equal fields at two positions of a container

Decision 10 (Bart, 2026-12-08): the order ratchet is taken without the collapse into shared variables (`NOSV`)
first; the collapse comes back as a speedup that must leave the closure as it is.

Of the eight methods left under `NOSV` (section 29), the three of `TestBranchReadsEvaluationStage` have one
cause, and it is not in the engine. `jobs.compute(id, (key, old) -> ...)` on a `ConcurrentMap<Object, Job<S>>`:
the container `§KV` has the components `§k` and `§v`; translated to the call, both are named `§$`.
`CanonicalVirtuals.field` makes two field objects `§KV.§$`, kept apart by the slot in their table key
(`SlottedKey`), one remembered at index 0 (from `§k`), one at index 1 (from `§v`) in `componentIndex`, which is
keyed by the object. But their equality key (`equalityFieldKey`) takes no slot on a synthetic owner: the two
are equal. Whichever a map of variables holds first answers for both, and re-owned onto the translated container
`§$$` it becomes `§$` or `§$~2` by the index of the object that happened to be found
(`COMPONENTINDEXCHECK`: usual order 633 times index 0 and 7 times index 1, links reversed 640 times index 1).
In the usual order the second component `§$~2` never appears as a vertex in `Manager.solve`; reversed, 58 raw
edges carry it and the first component has none of them.

So: two distinct virtual fields under one owner and one name, equal to each other, at different positions.

Decision 11 (Bart, 2026-12-08): the position tells the two apart, not the name, which is for tests and
decoration. A field made on a container from one of its components carries that component's index in its
equality key (`PositionFieldKey.component`) and in its table key (`ComponentKey`): with the index in the
equality key alone, two components of one type (`Map<String, String>`) were still one object for two positions.
On by default, gate `NOCOMPONENTIDENTITY`.

Checked, commit `ed1dccde2`: the link suite without a gate passes; langchain4j, old against new, twice each:
the verdict dumps are identical (10,368 lines), and no field carrying a component's index is written to a
summary (`COMPONENTINDEXCHECK=written`). The codec reads a container's field back by name, so such a field
written would be read back without its position: not seen, and not excluded.

**After decision 11**, `NOSV`, commit `ed1dccde2`: mirrors 0 statements, links 33 in 7 methods (`Manager.solve`
closed). What is left is the work ceiling: the reversed order reaches it where the usual one does not (8 times
against 0 in `TestBranchReadsEvaluationStage` and `TestAdapterChainGrowth`), and a method stopped there gets a
shallow summary. `TestBranchReadsEvaluationStage` with `NOWORKCEILING`: the digests of the two orders are
identical, every statement, 64 s each. The whole suite with `NOSV NOWORKCEILING` does not finish in 50 minutes
in either order, so the builder benches and the adapter chain (unbounded by construction) are not compared yet.

Decision 12 (Bart, 2026-12-08): the third ratchet is "no statement's closure differs between the orders of its
edges, among methods that do not reach the work ceiling"; a method at the ceiling is reported, not compared.
Making the work itself independent of the order belongs with the speed work.

## 31. The ratchets as a script, and a name shared by two real fields

`maddi-modification-link/scripts/link-ratchets.sh` runs the three ratchets: the monotone table; no pair off the
fixpoint of its raw edges, with the collapse and without it in three orders; and the order comparison under
`NOSV`. The digest line of a statement ends in `C` when a method was abandoned before it in that link
computer, and an `A` line names a method that was abandoned or threw; neither is compared.

Second run, commit `99e9adb4e`: ratchets 1 and 2 hold (0 pairs off the fixpoint in the four runs; 86 tests fail
on an expected value with the collapse, 155 without). Order: mirrors 0 of 15,219 statements; links 6 of 15,214,
all in `TestAdapterChainGrowth`, where 7 methods are abandoned at the ceiling and left out.

The 6 are not the ceiling. Without the collapse that test stops on the duplicate-name check of
`LinkGraph.compute`: two vertices print `return wrapList.delegate.delegate`. (Corrected: not two declarations.)
Both inner fields are one declaration, `ArrayListAdapter.delegate` of type `ArrayList<E>`, re-owned onto two
owners: `java.util.ArrayList` in one variable and `java.util.List` in the other. A translation that changes a
field reference's scope re-owns the field to the type of the scope expression
(`VariableTranslationMap.translateVariableRecursively`), and the scope `…delegate`, one variable, is met as an
expression of type `ArrayList<E>` in one translation and of type `List<E>` in another: the adapters' `delegate`
fields have those types, and the scope's type is no part of what the scope variable is. A real field is one
object per declaration and owner (`CanonicalVirtuals.reowned`), so the two are unequal and print alike. Which
method meets it first follows the order
(`wrapList` in the usual one, `ListAdapter.adapt` reversed), and the statements computed before differ in
number. A method that throws is now an `A` line too. The name itself is the open point: the engine sorts its
seeds and its successors by printed name, and the digest compares by it.

Third run, commit `58c9b0600`: **the ratchets hold.** Table monotone; 0 pairs off the fixpoint in the four suite runs;
order, links reversed 0 of 15,188 statements (260 not compared, 12 methods abandoned or throwing), mirrors
reversed 0 of 15,199 (243 not compared, 10 methods).

## 32. Where the exact steps spend their work

`EXACTSTAT` counts the exact steps of the combination labels. langchain4j with the gates, 208 s against 97 s
without (commit `c9ac3c125`; the first printing of this table had the labels of rename and removal exchanged,
corrected here):

| step | calls | work | share |
|---|---|---|---|
| rename, a collapse into a shared variable | 35,278 | 783M | 80% |
| join of alternatives | 5,584 | 97M | 10% |
| removal of vertices | 2,671 | 64M | 6% |
| recompute after a weakening | 1,186 | 35M | 4% |

On the exchanged labels the removal was rewritten first (what went through a removed vertex becomes raw edges,
no recomputation; gate `THROUGHREMOVE`). It gained nothing, 249 s, and left 4 pairs of
`TestAdapterChainGrowth` off the fixpoint of their raw edges with the collapse on, not traced: it is off, and
the removal is the recomputation again. The rename is what is to be made incremental.

**Deferred** (commits `86336a9bc`, `b823bf350`; on with `COMBOLABELS`, gate `EAGEREXACT` for the old behaviour).
After a rename, a weakening or a join the closure is marked stale and recomputed when it is next read, or
changed by anything other than one of those three or a new raw edge. The link suite's 30,174 statement
digests are byte-identical to the eager ones, `PATHCHECK=strict` finds no pair off the fixpoint, the same 86
expectations differ. langchain4j:

| | recomputations | work | methods at the ceiling |
|---|---|---|---|
| eager | 41,938 + 2,677 removals | 910M + 64M | 9 |
| rename deferred | 13,028 renames, the rest as before | 307M for the renames | 2 |
| rename, weakening and join deferred | 20,082 + 2,881 removals | 519M + 86M | 2 |

Two thirds of the renames come in runs that one recomputation serves. A weakening and a join are read at once:
deferring them saves nothing (20,082 is the 13,028 renames plus the joins and weakenings). The time does not
drop, 268 s against 236 s, because 7 more methods now run to their end instead of stopping at the ceiling;
the work of the methods that finished goes from 366M to 387M. 37 verdict lines differ from the eager run; that
they all belong to the methods that now finish is expected, and not checked.

**Three further attempts** on the recomputation after a rename, each measured on the suite's digests and on
langchain4j:

- *Keep the closure of the vertices that stay, and enter the renamed edges as new ones* (`INCRRENAME`, commit
  `f5782412e`, removed in `0bf13de7e`). The renames cost 34M instead of some 300M, and it is not exact: a path
  that went through a renamed vertex and through its new name loses the part between the two, and the pair
  keeps a label the renamed raw edges no longer give. `PATHCHECK=strict` found 3 such pairs in
  `TestChainedReassignment`, 78 digests differed. This is why a rename is no monotone step.
- *Recompute only the vertices connected, by raw edges in either direction, to a renamed or weakened one*
  (`0bf13de7e`, on; gate `WHOLEEXACT`). Exact: digests identical, no verdict line of langchain4j changes. Of
  19,900 recomputations 5,800 cover a part only, and the work goes from 517M to 488M: most graphs are one
  connected piece.
- *All raw edges at once instead of statement by statement* (`REBUILDBATCH`, reverted in `d480d5185`): more work,
  565M against 495M, and two methods of `TestSimpleSharedVariable` throw.

**What the collapse is worth.** langchain4j with the gates and without the collapse (`NOSV`): 559 s, 21 methods
at the ceiling, 2,240M link work in the methods that finish, 181 verdict lines away from today's engine;
with the collapse 265 s, 2 methods, 354M; today's engine 92 s, none, 94M. The collapse is a speedup of a factor
of 6 in work also when each rename is paid in full, so it is to come back (decision 10), and the cost that
remains is the rename: some 300M of the 575M the exact steps take. An exact rename cheaper than a recomputation
needs to know which pairs were derived through both a renamed vertex and its new name; the closure does not
record that today.

## 33. The rules of `≡?` (Bart, 2026-12-09)

`a ≡? b`: a and b may hold the same object. It is what `a ← s`, `s → b` give. Written `≗` in sections 28 to 32;
the symbol is `≡?` from here on, in analogy to `∋?`.

- Decision 13, composition with an assignment: as section 28. `≡? . → = ≡?` and `← . ≡? = ≡?`; `→ . ≡?`,
  `≡? . ←` and `≡? . ≡?` give nothing. The fallback, if it turns out to be the main avenue for efficiency: `≡?`
  transitive and symmetric under every assignment, an equivalence that can be kept as classes, as the `§m`
  groups are. It is coarser: `a = x; b = x; b = y; c = y` links a and c.
- Decision 14, content: `≡?` passes content as an assignment does, weakened where it is definite
  (`≡? . ≺ = ≤`, a field becomes "in the object graph").
- Decision 15, the co-recipient rule of the shared variables (`NOSIBEQ`): it emits `≡?`, not `≡`. One meaning
  for one situation.
- Decision 16, modification: `≡?` carries it, as "may be modified".
- Decision 17, fields: `≡?` is not mirrored onto fields. A question of precision, open to change later.
- Decision 18: `≡?` between a variable and its own field path is refused, as `←` is.
- Decision 19: the symbol.

**Decision 15 built** (the co-recipient rule emits `≡?`). The link suite under the gates: the closures do not
change, and are the same with the rule switched off (`NOSIBEQ`): 30,174 digests identical three ways. The rule
only adds a link to the statement's view. Two more expectations differ, 88: `TestVariablesLinkedToObject`
reads `ii2≡?ii` where it expected `ii2≡ii`; `TestVl2oAliases` passes again once the set of variables linked to
a call's object leaves a `≡?` alias out as it leaves a `≡` alias out.

**Decision 16 needs no rule.** An assignment `a ← s` is mirrored onto the modification faces as
`a.§m ≡ s.§m` (`MakeGraph`), and those are kept as groups (`VirtualModificationIdenticals`). `≡?` only comes
from two assignments out of one source, so both sides are in the source's group already, and stay in it when
the source leaves; a reassigned variable leaves the group with its vertex. The expectation above shows it:
`ii2.§m≡ii.§m` beside `ii2≡?ii`. Modification is therefore carried as definite, as an assignment always
carried it, not as "may".

**Open: the consumers.** Some thirty places in the link module and the analyzers ask a link whether it is `≡`,
or `≡`, `←` or `→`. None of them knows `≡?`. Where the table now gives `≡?` and gave `≡` before, each of them
answers differently; that is part of the 86 expectations. They are to be gone through one by one.

## 34. The cheap rename against the exact one, rename by rename (`INCRTRACE`)

At every rename that finds the closure up to date, both are computed and compared, by vertex; the exact one
stays. (A first version compared by printed name and counted 19: two vertices that print alike made 8 of them,
see below.) Link suite under the gates: 1,004 renames compared, 993 the same, 11 different. In the 11 the two
closures hold the same pairs; some carry another label. Two shapes:

| renames | what is renamed | cheap | exact | raw edge of the pair |
|---|---|---|---|---|
| 4 | a return variable into the shared variable it is `←∈` of (`TestChainedReassignment`) | `→∈∋?~≈` | `→≈` | `→` |
| 7 | `$__sv_best` and its fields into `$__sv_jobs` (`TestBranchReadsEvaluationStage`) | `≻≺≈` | `≻≈≤` | `≻` |

The first is traced: before the rename `$__sv_return` reached `$__sv_valueSelector` through the return variable
and took the `∈` of the edge between the two. After the rename that edge would go from the shared variable to
itself, and it is dropped. The second has the same look (a `≺` that the pair held through the renamed vertex,
where the renamed edges give `≤`), and is not traced.

**Which of the two is right.** The fact the exact closure drops was true before the collapse: the returned
object may be an element of the selector's content. The closure without the collapse (`NOSV`) keeps the return variable and the edge, so it should hold
it; that is not checked on this method. So "the
fixpoint of the renamed raw edges" loses what the edge between a member and its group said beyond the
assignment, and the cheap rename, which keeps the old pairs, is the nearer of the two to the closure without
the collapse, which decision 10 takes as the reference. A way to have both, not built: keep that edge as an
edge from the shared variable to itself, with what it says beyond `←`/`→`. Then every path before the rename is
a path after it, the kept pairs are in the fixpoint, and the cheap rename is the exact one.

**Vertices that print alike**, reported by the same trace, 12 names in the suite: the key and the value of a
`ConcurrentMap`'s entry container, both `this.jobs.§<$$>.§$` (types `Object` and `Job<S>`, fields of owner
`ConcurrentMap.§KV`; the second has no `~2`); indexed variables such as `$__sv_return shiftRight[i-1]` (3
vertices), `$__rv30[i-1]`, `skillIds[i+1]`; slices `§tts[-1]`, `§tts[-2]`, `§$a$ss[-1]` (up to 8 vertices);
`items`; a parameter `e`. They are distinct vertices, the engine keeps them apart; the names do not.

## 35. Self-edges (gate `SELFEDGES`; Bart, 2026-12-09: "please start building the self-edges")

When variables collapse into one, a raw edge between two of them would go from the shared variable to itself.
It was dropped. It now stays as the vertex's *loop*: what the edge says without the assignment (`≡`, `←`, `→`,
`≡?`) and without the overlap, joined over all such edges in both directions (`LinkNatureImpl.loop`). For
`rv ←∈ sv` the loop of `sv` is `∈∋`: the selector's content may hold a selector.

A loop is a raw edge that is no pair of the closure. A fact `x P v` gives `x (P . loop) v`, a fact `v P y` gives
`v (loop . P) y`, under the filters of any composite and with the mirror, as often as the label still grows
(`throughLoops`). Loops follow a rename, are joined when two alternatives are joined, are copied with the
engine, and go with their vertex. The fixpoint check composes with them as well, so "the closure is the
fixpoint of its raw edges" now reads "of its raw edges and loops".

Why: every path before the rename is a path after it, so a rename loses nothing, and the pairs a rename keeps
are in the fixpoint. The cheap rename (keep the closure of the vertices that stay, enter the renamed edges as
new, pass the kept facts of a vertex that got a loop through it) is then to equal the exact one.

Link suite under the gates, commit `a6a8f9be8`, with and without the loops: the same 87 expectations differ,
no pair off the fixpoint either way, 57 of 30,174 statement digests differ (the labels the loops add). The
comparison at every rename, loops on: 1,004 renames, the cheap closure equal to the exact one in all of them
(11 different without the loops, section 34).

**The corpora** (`INCRTRACE=brief`, one line per rename that differs). Renames where the cheap closure is not the
exact one; in every pair that differs the cheap closure says more, never the exact one:

| corpus | renames compared | no loops | loops of the raw edges | loops of the closure |
|---|---|---|---|---|
| link suite | 1,004 | 11 | 0 | |
| langchain4j, collections | 34,300 | 33 | 7 | 0 |
| fernflower | 64,600 | 178 | 71 | 0 |
| timefold, stopped at 50 minutes | 152,550 | 79 | | |
| Guava | 373,393 | 596 | | |

What the raw edge's loop leaves, 7 and 71, is one shape, `←⊇⊆` against `←⊆`. Traced on langchain4j's
`replaceLast`: the return variable's `§es` collapses into its shared variable's; the raw edge between the two is
an assignment and leaves no loop; the closure had `⊇⊆` between them, derived through a third vertex
(`$__sv_result.§es`, assigned to the one and a subset of the other). After the rename that pair is from the
vertex to itself, and the engine holds no such pair. `SELFEDGES=closure` (commit `24b972c16`) puts on the loop
what the closure holds between two that become one, when the closure is up to date at the rename: no rename
differs on langchain4j and fernflower.

It is not the same kind of loop. The raw edge's loop is a function of the raw edges. The closure's loop is what
was derived by the time of the rename: an edge that arrives after the collapse and would have strengthened the
pair between the two does not reach it.

**The rename that keeps the closure** (`CHEAPRENAME` with `SELFEDGES=closure`, commit `d340b7145`). A pending
recomputation is done first, so the closure is up to date at every rename and the loop of the closure always
applies. Link suite, strict: no pair off the fixpoint, the same 87 expectations, 9 statement digests in 4 methods
differ from the exact rename's; there most renames find the closure stale and take the raw edge's loop only.
Guava with the loop of the closure: 4 of 373,994 renames differ, a `≡?` pair the exact closure does not have; not
traced.

langchain4j:

| | time | methods at the ceiling | link work, finished methods | work of the exact steps |
|---|---|---|---|---|
| today's engine | 91 s | 0 | 93M | |
| exact rename, loops | 241 s | 2 | 360M | 578M: 492M recomputations, 86M removals |
| keeping rename, loops | 227 s | 1 | 246M | 372M: 65M for 39,372 renames, 216M recomputations after a join or a weakening, 91M removals |

One verdict line differs between the two; 36 and 37 from today's engine. The rename is no longer the cost. What
is left is the recomputation after a join (deferring it, section 32, made it a recomputation from nothing where
it was a saturation of the two closures' union, 97M) and the removal.

**The join** (`EAGERJOIN`, commits `444d9a236`, then the one after). Saturating the whole union at once cost what
the deferred recomputation did, 167M against 172M. Both sides of a join are closed, so only a pair this side
gets or sees raised can compose into anything new: saturating from those alone costs 44M for 6,089 joins. The
link suite's digests and langchain4j's verdict lines are identical to the deferred join's, no pair off the
fixpoint.

langchain4j, exact steps with loops, keeping rename and this join: 305M (578M with the exact rename): removals
100M, renames 84M, recomputations after a weakening 77M, joins 44M. Link work of the methods that finish 192M
(360M; today's engine 93M). The wall time has not followed, some 230 to 250 s against 91 s, measured with
another job on the machine; where it goes is not known and is the next thing to measure, alone on the machine.

**The corpora, completed** (renames where the cheap closure is not the exact one):

| corpus | renames compared | no loops | loops of the raw edges | loops of the closure |
|---|---|---|---|---|
| link suite | 1,004 | 11 | 0 | 0 |
| langchain4j, collections | 34,300 | 33 | 7 | 0 |
| fernflower | 64,600 | 178 | 71 | 0 |
| timefold, stopped at 50 minutes | 151,000 | 79 | | 0 |
| Guava | 374,000 | 596 | | 4 |
| closed-core, one class with its callees (`ALIASFIELDSONDEMAND`) | 54,900 | 0 | | 0 |

The closed-core class has no rename that differs, with or without loops, against the expectation that its
parent-pointer cycles would show the most. 113 link computations there stop at the work ceiling and are compared
up to that point; a rename that finds a recomputation pending is not compared, in any corpus.

## 36. Where the time goes under the gates (2026-12-09)

**The closed-core class with its callees** (`ALIASFIELDSONDEMAND` in every arm; the work of the link
computations that finish, and the part of it charged by the extraction of links):

| | time | computations at the ceiling | work | extraction |
|---|---|---|---|---|
| today's engine | 138 s | 35 | 317M | 162M, 51% |
| the gates, exact rename | 198 s | 56 | 863M | 334M, 39% |
| the gates, keeping rename and join | 191 s | 44 | 825M | 451M, 55% |

For the largest computations the extraction is 72 to 79% of the work in all three. On this class the exact steps
were never the main cost; the extraction is, and it grows with what the closure holds.

**langchain4j**: 93M of work, 26M of it extraction, today; 192M and 66M with the gates, keeping rename and join.
The work halved against the exact rename (358M) and the time did not move, 249 s against 242 s. A profile of
that run: 82% of the samples in the engine (adding an edge 39.5%, renames 17.5%, the overlap classes 9.7%, joins
8.0%, removals 5.1%), and by the method executing, 40% in the arithmetic of combination labels: `reduce` 12.4%,
`ofSet` 8.5%, `combine` 7.4%, `split` 4.3%, `restrict` 3.5%, `implied` 2.7%.

**The arithmetic kept** (commit `2a6b8b7ca`): one label object per set of ranks, found in an array without
reducing the set again; a label's members, what it implies, and its composition with another label, computed
once. Nothing a label means changes: the link suite's 30,174 digests and langchain4j's verdict lines are
identical. langchain4j 249 s → 155 s (today's engine 94 s); the link suite under the strict check 274 s → 228 s.

Decision 20 (Bart, 2026-12-09, after the ratchets held with the three gates: table monotone, no pair off the
fixpoint in four runs, no statement of 15,188 and 15,199 differing between edge orders): under `COMBOLABELS` the
loops of the closure, the rename that keeps the closure and the join that saturates at once are the default.
Gates to go back: `NOSELFEDGES`, `SELFEDGES=raw`, `EXACTRENAME`, `DEFERJOIN`. Without `COMBOLABELS` nothing
changes.

## 37. The groups of shared variables and the order of a statement's edges (2026-12-09)

With the collapse on and the defaults of decision 20, statements whose closure differs from the usual order's
(link suite, 16,003 statements compared; no pair off the fixpoint in any order):

| | the statement's links reversed | the mirrors of a round reversed |
|---|---|---|
| as it is | 91 in 39 methods, 54 with another number of vertices | 23 in 5, 6 |
| a group written by its members (`SVCANONDIGEST`) | 84 in 36 | 15 in 5 |
| and the group-forming assignments first (`GROUPSFIRST`) | 32 in 13, 18 | 15 in 5, 6 |

**The name** of a group is that of the first assignment to arrive, and of two groups that merge the one on the
assigned side stays. It accounts for 7 and 8 statements.

**The spelling of an endpoint.** `find` of `TestRecursiveResult`, `return n.first == null ? null : find(n.first)`.
In the usual order `$__rv3 ← n.first` arrives first and puts `n.first` in a group; `return ← n.first` is then
written against that group. Reversed, `return ← n.first` arrives while `n.first` is in no group and is written
against `$__sv_return find.first` (n is a member of the return's group); the group of `n.first` forms after it,
the earlier vertex stays, its field is mirrored onto the return variable, and that mirror makes a group
`$__sv_first` the usual order does not have (`SVTRACE=<method>` prints what each assignment does to the groups).
An endpoint is spelled by the groups there are when its link arrives, and a group that forms later does not
spell again all that came before.

`GROUPSFIRST` (experiment, commit `c72b19d0d`): a statement's assignments that can make or join a group enter
before its other links, each part in its own order. The tests that fail are then the same in the three orders
(90). In the usual order it changes 148 statement digests and three expectations
(`TestFieldOfElementOfLocalArray`, `TestPrimaryOfElementOfCallResult`, one of `TestLanguageConstructs` for
another); not looked at. The mirrors are not touched by it, and neither is the order among the group-forming
assignments themselves.

**An edge between two members of one group** (commit `538b1c26e`, part of the loops). `fd` of
`TestRecursiveResult` ends with one group in both orders and other labels. Where two groups merge, a rename, the
edge between `n` and its field `n.first`, both members, becomes the group's loop. Where the members join one
by one, that edge arrives when its ends are one vertex already, and was dropped. It now goes onto the loop
(`IncrementalFixpointEngine.addSelfEdge`): the same loop whichever came first. In the usual order 18 statement
digests change and no expectation.

| | links reversed | mirrors reversed |
|---|---|---|
| with `GROUPSFIRST` and this | 20 in 9 methods, 18 with another number of vertices | 15 in 5, 6 |

**What is left, for the links: the order among the group-forming assignments.** `downcast` of
`TestChainedReassignment`, `if (flag) { s = new Wrapper(s); } return s;`. The reassignment has put `s` and
`s.inner` in one group. At `return s` two assignments arrive, `return ← s` and `s.inner.inner ← s.inner`, and each
changes how the ends of the other are spelled: 3 vertices one way round, 2 the other. Every such assignment is
read against the groups as the one before it left them. To be free of the order, the group-forming assignments
of a statement have to be read against the groups as they were before the statement, the new partition made from
all of them at once, and applied once. That is another way of building the groups, not a gate on this one. The
nine methods: `downcast`, `filter`, `nearby`, `buildValueSelector` (the same shape), `ifReturns`, `Caller.go`,
`use`, `Manager.solve`, `Builder.run`; only `downcast` is looked at.

The mirrors' five methods (`fa`, `fg`, `removeLast`, `removeDeepChain`, `buildValueSelector`) are not looked
at.

**Evidence for the order among the group-forming assignments** (asked for by Bart before building anything).

1. *The part put in one order.* `GROUPSFIRST=sorted` sorts the group-forming assignments of a statement, so that
   part is the same whichever order the links came in. Link suite: no statement of 16,003 differs between the
   usual order and the reversed links (20 without the sort). The mirrors' 15 in 5 methods stay. So for the links
   the order within that part is all that is left. The sort itself is no remedy: it makes the outcome follow the
   variables' names.
2. *Method by method* (`SVTRACE`, with `GROUPSFIRST`), eight of the nine: in `ifReturns`, `filter`, `Caller.go`,
   `X.use`, `Manager.solve` and `downcast` the same assignments arrive in both orders and join other groups; in
   `buildValueSelector` (70 against 112) and `Builder.run` (696 against 744) later expansion rounds add
   assignments in one order only. `ifReturns`, `if (..) return IList.of(elements[0]); else return
   IList.construct(other);`: at the join `return.element` is assigned from `elements[0]` and from `other[0]`.
   Usual order, `element ← other[0]` comes after `array[0] ← other[0]` and moves `element` into that group, 8
   vertices; reversed, it comes before, makes a group of its own that `array[0]` then joins, 9 vertices.
3. *langchain4j*, the collections corpus, with `GROUPSFIRST`, against the usual order: reversed links 1,291 of
   12,396 statements in 242 of 4,292 methods; reversed mirrors 291 in 59. A difference in a callee's summary
   reaches its callers, so the methods are not 242 independent cases; and two runs in the usual order were not
   compared with each other on this corpus.

**The mirrors of an expansion round.** `fa` of `TestRecursiveResult`: a round gives two mirrors between the
same two variables, `A → B` and `B ← A` (A is `n.first` written through the return's group, B the return's
field `first`); only the `←` makes a group. Usual order, `A → B` enters as an edge, the closure derives
`≻≺≈` between the two (A is assigned to the return, the return holds B as a field), and when `B ← A` makes them
one group that goes onto the group's loop. Reversed, the group comes first; the same derivation would go from
the vertex back to itself, which the engine does not derive, and the loop is empty. The groups are the same in
both orders; the loop is not.

Link suite, 16,003 statements, against the usual order (no pair off the fixpoint anywhere, 90 expectations
differ in every run):

| | links reversed | mirrors reversed |
|---|---|---|
| `GROUPSFIRST` for a statement's links only | 20 in 9 methods | 15 in 5 |
| `GROUPSFIRST` for the mirrors of a round too (commit `544da0453`) | 20 in 9 | 0 |
| `GROUPSFIRST=sorted`, both | 0 | 0 |

So the mirrors' five methods are the first cause again, an edge that enters before the group its ends are to be
in, and putting the group-forming mirrors of a round first removes them. In the usual order it changes 33
statement digests and no expectation.

`DERIVEDLOOPS` (experiment, commit `e53429029`): a path from a vertex back to itself adds to that vertex's loop.
It makes `fa` the same in both orders by itself, and it is not needed for the table above. With it 102 statement
digests of the usual order change, no expectation; langchain4j 189.6M → 196.1M work, 170 s → 175 s, no verdict
line. It answers another question, an edge of one statement and a group of a later one, where the order is the
program's and not ours; left off.

**What one design has to do, for both.** A batch is the links of a statement, or the mirrors of one expansion
round. (1) The group-forming assignments of the batch before its other edges. (2) Those assignments read against
the groups as they were before the batch, the partition made from all of them, applied once. (1) is
`GROUPSFIRST`; (2) is what the sort stands in for and is still to be built.

**Step 2, as far as it is** (`GROUPSFIRST=depth`, commits `a530bba3e` to the one of "the more specific of its two
candidates"). Not the partition made at once: two rules that take the order out of what was found.

- *Shallower first.* `ifReturns` again: `array ← other` and `array[0] ← other[0]` in one statement. `other[0]` is
  written as element 0 of the group of `other` when that group is there, and by itself when it is not; then the
  group's element 0 is a vertex beside the group it should be in. Among a batch's group-forming assignments those
  between shallower variables (fewer field and element steps) enter first. An order by structure, not by name.
- *The type of a group* is that of a member, and its virtual fields follow it (`§<$$>` or `§s<$$>`). It was the
  type of the first assignment's recipient, and at a merge of the group on the assigned side. Now the more
  specific of the two candidates (`II`, not `Object`, for `ii = (II) o`), and the first in a fixed order of
  types when neither is. By printed form alone `TestCast` failed and two methods came to differ.
- *Not needed:* what an assigned variable does to its own group (leave, eviction, plain edge) decided once per
  batch, `GROUPSFIRST=batch`: the same counts with and without. And the loops of the raw edges only, or the
  exact rename: the same 20.

Link suite, 16,003 statements, against the usual order; no pair off the fixpoint in any run:

| | links reversed | mirrors reversed | expectations |
|---|---|---|---|
| defaults of decision 20 | 91 in 39 methods | 23 in 5 | 87 |
| group-forming first, links and mirrors | 20 in 9 | 0 | 90 |
| and shallower first | 8 in 3 | 0 | 90 |
| and the type of a group | 5 in 2 | 0 | 90 |

In the usual order the last row differs from the defaults in 210 statement digests and in four expectations
(`TestFieldOfElementOfLocalArray`, `TestPrimaryOfElementOfCallResult`, two of `TestLanguageConstructs` exchanged).

Left: `buildValueSelector` (4 statements; the two orders write an assignment's source through groups of another
name, and the variable is then a reassignment in one and a source assigned anew in the other) and
`solveAndListen` (1; every field of the return is assigned from `this.jobs`, the groups merge in one order and
not in the other, 14 vertices against 20). Both not understood yet.

Decision 21 (Bart, 2026-12-09): with `COMBOLABELS`, the group-forming assignments of a batch first, the shallower
ones before the deeper, and a group of the more specific type, are the default (`GROUPSFIRST=depth`; gate
`NOGROUPSFIRST` to go back, `GROUPSFIRST=1` for the first of the three only). `buildValueSelector` and
`solveAndListen` are parked.

The four expectations it changes, looked at after the decision. Two tests exchange in `TestLanguageConstructs`
over an extra `m∩0:g[0][0]`, with it or without. In three the summary of a parameter loses a link of an element
to its array: `0:tokens.tokens[0]∈0:tokens.tokens` (`TestFieldOfElementOfLocalArray`, which gains
`viaGetterAndLocal≤0:tokens.tokens`; `TestPrimaryOfElementOfCallResult`) and `0:g[0][0]∈0:g[0]` (labeled
continue, which gains `0:g∋∋$_ce3`). An element now written through its array's group is not written back as
the parameter's element when the summary is made: open, to be repaired in the reconstruction, not in the order.

**After decision 21** (commit `36a5c1888`). The gated link suite gives the digests of `GROUPSFIRST=depth` set by
hand; the ungated suite passes; the ratchets hold (table; no pair off the fixpoint in four runs; no statement of
15,188 and 15,199 differing between edge orders without the collapse).

langchain4j, collections, against one run in the usual order:

| | statements that differ | methods |
|---|---|---|
| a second run in the usual order | 26 of 12,396 | 6 of 4,292 |
| mirrors reversed | 51 | 11 (291 in 59 before the decision) |
| links reversed | 1,057 of 12,356 | 194 (1,291 in 242 before) |

Two runs in the same order are not the same: 6 methods, the measure of what a difference means on this corpus.
The mirrors are close to that. The links are not: the suite's five statements do not stand for what real code
has. The run with the links reversed also did not end within 25 minutes (the others take 3) and printed half the
lines, so its count is of what it reached. The smallest methods that differ and are not among the six:
`ContentRetriever.addListener`, `DefaultAiServiceListenerRegistrar.register` and `unregister`,
`ChatRequest.Builder.build`, `GuardrailResult.Failure.asString`; not looked at. Why the reversed order is so
much slower is not known either.

**langchain4j, counted again.** The run with the links reversed stops at its time limit and never reaches the
later iterations of the analyzer; the count above took every closure the usual run has in those iterations only
for a difference (`GuardrailResult.Failure.asString` is the same in both orders wherever both got). Counted as
the statements where the other run has a closure the usual run never has:

| against one run in the usual order | statements | methods |
|---|---|---|
| a second run in the usual order | 22 | 4 |
| mirrors reversed | 51 | 11 |
| links reversed | 198 | 73 |
| links reversed, both with `GROUPSFIRST=batch` | 155 | 63 |

Two causes found.

- *The work ceiling.* About 45 of the 73 are `JsonSchemaElementJsonUtils` (`toMap` and `fromMap`, recursive, at
  the ceiling in both orders), `ToolSpecificationJsonUtils`, their callers and tests. A method cut off returns
  what it had, and that follows the order. `ToolSpecificationJsonUtils.fromJson(String)`: 299K work, 84 vertices
  and 1,312 pairs in the usual order; at the ceiling with 165 vertices and 13,166 pairs reversed, first
  different at its call of `fromMap`. One such attempt takes three minutes for 10M of counted work: work there
  is not counted. This is why the reversed run does not end.
- *Two group-forming assignments to one variable in one batch.* `ContentRetriever.addListeners`:
  `return.listeners` is assigned from the new object's field and from the group it is written through. The first
  joins, the second is a reassignment (the variable is a recipient elsewhere by then), leaves the group and joins
  again, and the leaving takes `return ← oc` out of the raw edges. Which is second is the order. Deciding once
  per batch (`GROUPSFIRST=batch`, which changed nothing on the link suite and was to be removed) takes the ten
  methods of that package off the list. In the usual order it changes 43 statements in 10 methods, against 22 in
  4 between two runs.

Left outside the ceiling's methods, not looked at: `DefaultChatRequestParameters.Builder.overrideWith` (12
statements), `ExceptionMapper.DefaultExceptionMapper.mapHttpStatusCode` (10),
`JsonSchemaElementUtils.polymorphicSchemaFrom` (11).

Decision 22 (Bart, 2026-12-10): what an assigned variable does to its group is decided once per batch, by
default with the rest of decision 21 (`GROUPSFIRST=depth` to go without).

## 38. The work ceiling, and what a method builds before its summary leaves

The ceiling is a budget, 10M units of engine work per method, not a guard on recursion or on cycles: over it in
the first round the method falls back to shallow links, in the second round (recursive methods only) the first
round stands. Both fallbacks are independent of the order; whether the method gets there is not, the work
follows the order (section 37). Bart, 2026-12-10: rather than making the cut independent of the order, bound the
expansion into fields that do not matter to the computation; and of the ways to do that, degrade a variable on
the safe side instead of the method (collapse the fields of one variable into one content vertex when they pass
a bound).

What exists: the export of a summary collapses a lap round a field cycle, the same field twice on the same type
(`2d6e80416`, then `ExportCollapse`, #158: "abstraction collapses, it does not delete"). It bounds what grows
across methods and rounds. Nothing bounds the graph of one method while its statements are read.

Tests added for this (`TestGraphGrowthWithinMethod`, sizes on `TestDeepStructureBench`,
`TestSchemaMapRoundTripBench`; `LinkComputerImpl.recordWork`). Vertices, closure pairs, work, new labels:

| | vertices | pairs | work |
|---|---|---|---|
| a chain of one field in one expression, depth 1 to 4 | 2 | 2 | 42 |
| the same through locals | 2 to 5 | 2 to 20 | 82 to 1,930 |
| through the elements of a collection | 3 to 12 | 5, 26, 65, 122 | 72 to 2,356 |
| cycles of locals, mutual recursion, decomposition | 4 to 12 | 10 to 82 | under 5,000 |
| deep-structure bench, `join` | 51 | 536 | 66,259 |
| schema round trip distilled (all kinds of element), `toMap` | 94 | 2,303 | 1,017,939 |
| and `fromMap` | 117 | 2,216 | 472,759 |
| langchain4j itself, `toMap`, before it trips | 125 to 131 | 4,514 to 6,039 | 7.7M to 8.7M |
| and `fromMap` | 167 | 5,190 | 2.9M to 3.2M |

(`COMBOLABELS` with `MONOTABLE=raise`. A first version of this table was measured without `MONOTABLE=raise`, a
shell loop that passed the gates as one word, and with eight kinds of element.)

The distillation is the largest method of the link suite, a tenth of the ceiling, and still a tenth of the real
one: a link-only test has neither the analyzer's iterations nor the corpus' library results. Work grows much
faster than pairs: three kinds of element more took `toMap` from 76 vertices and 455K to 94 and 1.02M.

What the 94 vertices of `toMap` are, at its last statement, by the printed name (several vertices print alike,
so this is rough): 28 results of calls, 20 locals, 24 virtual fields of those, the parameter and the return
value with their fields and groups for the rest. `toMap` is a row of `if (element instanceof T t) return f(t);`:
the pattern variable and the call result of every branch that has returned are still in the graph at the end
(`arr` has 36 pairs at statement 12, and it is bound in statement 1). About half the vertices are of that kind.
So for this shape the bound that pays is on what has left scope, more than on the fields of one variable.

Found on the way: a summary that names a call result of the method (maddi-mod#212), and a cast between two
map reads that loses the link to the parameter (maddi-mod#213).

**Why the pattern variables are still there** (2026-12-10; two experiments, both off).

- The variable data scopes a pattern variable to its `if`: `obj` is in the data of statement 01 and not of 02.
  The removal at the end of a statement takes what the sub-blocks have and the statement has not, so a variable
  of the statement itself, gone by the next, is never taken out. `GONELOCALS`: what the data of a statement has
  and that of the next has not leaves the graph, with every field of it the graph holds (the data does not list
  those; `arr.required.§es` is a field of another subtype, mirrored onto `arr`). On `toMap`: 94 vertices and
  2,303 pairs to 92 and 2,155, work 1.02M to 1.33M (the removals cost), no summary of the three tests changes.
- It gives little because the variables come back. At statement 12 `obj`, `arr`, ... are in the graph again
  with 34 pairs each. The lead, not verified: `carryReturn` (#127) puts what the return variable held before
  back at every later `return`, from the variable data, and that names the earlier branches' variables. A row
  of n returning branches then holds all of them at the end, and re-enters them n times.
- `DEADLOCALS`: a local of the method's own block that no later statement reads leaves after its last read.
  Does nothing for `toMap` (the pattern variables are not in the block's data); `local4` 1,930 to 1,310 work, and
  it changes a summary, `local2≤0:n.next` to `local2≺0:n.next,local2≺0:n`: taking a vertex out is not neutral.

So the first guess of this section, that half of `toMap` is what has left scope, holds for what the graph
contains and not for how it got there: the place to cut is what a branch that returns leaves behind for the
statements after it, not the scope of its locals.

**Followed further** (same day). The lead above was wrong: `NOCARRYRETURN` changes nothing on `toMap`.

- The removal does take `obj` out: right after it the graph holds no vertex of `obj` and no member of a group.
  The vertex is added again by the next statement's own links (`VERTEXDEBUG=obj`: `LinkGraph.compute`, from a
  statement of the method's block, not of a sub-block). So what brings it back is in what a statement is given
  to link: the links the variable data holds for the variables that stay (`element → obj`), which name the one
  that left. Not followed to the line yet.
- The join of alternatives is the larger factor: with `NOFORK` (branches linked one after the other, unsound,
  for measurement only) `toMap` has 1,196 pairs and 518K work in the place of 2,303 and 1.02M, `fromMap` 898
  and 135K in the place of 2,216 and 473K.
- Without the ceiling (`NOWORKCEILING`) langchain4j does not end in 45 minutes, against 3 with it: at the limit
  it was in `fromMap`, a graph of 284 vertices, writing 124,570 links for one variable. Whether it would end is
  not known; in practice it does not.

**What brings them back, and what withholding it gives.** A variable that is read brings the links the variable
data has for it; those name what was in scope when they were written. Every statement after the `if` that bound
`obj` and reads `element` is given `0:element → obj` and the links of the fields.

`GONELOCALS` (off), two forms:

- `=1`: the local leaves the graph and its groups when the next statement's data no longer has it, and links
  naming it are withheld. Unsound as built: four expectations of `TestVarargs` lose an overlap
  (`0:target*.§es∩1:collections.§ess` after a loop over `collections`; the removal at the end of a sub-block
  lifts what went through a loop variable, this one does not). And it costs: on langchain4j `toMap` has 93
  vertices in the place of 125 to 131 and is at the ceiling 12 times of 12 in the place of 10 of 16; a removal
  is a recomputation.
- `=filter`: only the links are withheld, and only those to locals that were seen to leave (a local in the arm
  of a switch expression is in no statement's data and is linked in that statement: withholding those lost
  `r←$_ce3` in `TestNullFlowProbe`). Link suite: the same 90 expectations, no pair off the fixpoint. Distilled
  `toMap` 94 vertices, 2,303 pairs, 1.02M to 84, 1,666, 767K. langchain4j: no verdict line of 10,368 differs;
  `toMap` at the ceiling 8 times of 20 in the place of 10 of 16, the others at 75 to 99% of it.

Sound in the second form, and small: the method stays at the ceiling.

Decision 23 (Bart, 2026-12-10): links to a local that has left scope are withheld by default, in every mode,
"because of the correction" (gate `KEEPGONELINKS` to go back; `GONELOCALS=remove` is the unsound removal, an
experiment).

Decision 23 verified (commit `a1cc79698`): the ungated link suite and the analyzer suite pass with it and
without; the ratchets hold (no pair off the fixpoint in four runs; no statement of 15,473 and 15,484 differing
between edge orders without the collapse); langchain4j ungated, no verdict line of 10,368 differs, 87 s against
94 s. Without the collapse 155 expectations differ where 154 did, and 13 methods are abandoned where 12 were:
one of the three new tests there, not looked at.

**The join of an alternative that leaves** (`EXITFORK`, experiment, off). After an `if` the graph is the union
of the state before and of the end state of every branch, also of a branch that returns or throws, from which
control does not reach the next statement. Each later branch is linked on a graph that holds all the earlier
ones, and the groups made inside a branch are undone at the join, member by member, into plain edges. Linking
the branches one after the other (`NOFORK`, unsound, to measure) halves `toMap` and takes `fromMap` to a third.

Dropping such an end state is unsound: summaries lose what the branch did to a parameter (`flatten` loses
`0:t.value∈1:out*.§es`). `EXITFORK` sets it aside, links the following statements from the other states, and
joins the states set aside back before the method's last statement; what each gave the return variable is kept
and carried to every later `return` (a later return clears the return variable, and the variable data of the
statements in between no longer has the earlier values: without this `pick←0:a` was lost).

Measured with the new labels (commit of "a method without a return value has none to carry"; a run before it
crashed on every such method and is void):

| | base | `EXITFORK` |
|---|---|---|
| distilled `toMap`, work | 767K | 389K |
| distilled `fromMap` | 473K | 502K |
| link suite, expectations differing | 90 | 91 (`TestAdapterChainGrowth`, "rv may hold the argument", not read) |
| pairs off the fixpoint | 0 | 0 |
| langchain4j `toMap`, work | 7.6M to 10M, at the ceiling 8 times of 20 | 3.3M to 4.5M, never |
| langchain4j `fromMap` | 2.9M to 3.2M | 8.2M to 9.3M |
| methods at the ceiling | 1 | 1 (which one not read) |
| run | 178 s, 364M reported | 158 s, 374M |
| verdict lines differing | | 35 of 10,368 |

The summaries of the 144 methods of the three growth tests are the same. Of the 35 lines most are `toMap`, its
helpers and callers reading as unmodified now that it is not cut off. Not explained:
`ContentRetriever.addListeners` and `addListener` from `@Dependent` to `@Independent(hc=true)` (one branch is
`return this`; a small copy of the shape keeps `add←this`), five `withAdditionalListeners`/`addListeners` from
`@Independent` to `@Independent(hc=true)`, `ChatRequest.<init>`'s builder from `@Independent(hc=true)` to
`@Dependent`. The cost moves: the one join of all the states set aside is where `fromMap` now spends.

**`EXITFORK`, joined after the last statement's own links.** `TestAdapterChainGrowth` (`wrapList`: four
branches that return, then a return) gave the cause of what was lost: joined before the last statement, the
last `return` cleared the return variable and with it what the earlier branches held of its fields
(`wrapList.delegate←Λ0:iterable`; only values are carried over a return). The states set aside are now joined
after the statement's own links and before they are written out, so the written links hold them and the merge
of the sub-blocks keeps them, as without the gate.

| new labels | base | `EXITFORK` |
|---|---|---|
| distilled `toMap`, work | 767K | 195K |
| distilled `fromMap` | 473K | 217K |
| link suite, expectations differing | 90 | the same 90 |
| pairs off the fixpoint | 0 | 0 |
| langchain4j, methods at the ceiling | `toMap` (8 times of 20) | none |
| `toMap`, work | 7.6M to 10M | 1.2M to 5.7M |
| `fromMap` | 2.9M to 3.2M | 1.1M |
| run | 171 s, 365M reported | 99 s, 187M |
| verdict lines differing | | 29 of 10,368 |

The 29 lines, read against the source. The `toMap` cluster reads as unmodified now that nothing is cut off.
The others all become weaker, and each is right where the base was wrong:
`ListeningEmbeddingModel.withAdditionalListeners` (`if (..) return this; ... return new ..;`) and
`EmbeddingModel.addListeners` (`return this`, `return new ListeningEmbeddingModel(this, listeners)`) were
`@Independent` and are `@Dependent`; the builder of `ChatRequest.<init>`
(`if (..) { this.parameters = builder.parameters ..; return; }` and an assignment of `this.parameters` further
down) was `@Independent(hc=true)` and is `@Dependent`. Without the gate what a branch that leaves established is
in the one graph the later statements write to: a later `return` clears the return variable, a later
assignment of the field erases the earlier one, though the two are on different paths. Setting the state aside
keeps them apart. So this is a correction first, and a saving.

**Decision 23 was wrong as built** (found in review by the worktree-maddi-null session, 2026-12-10, reproduced
here). The set of locals that left only grew, and a local is equal to a later local of the same name (a
local's fully qualified name is its name). Every link of the second `x` of
`for (Item x : a) ..; ..; for (Item x : b) ..` was withheld: the parameter `b` had no link at all, in four
shapes of five (`TestLocalNameReused`), and a pattern variable's `return t` lost `patternReturn←1:b`. The suites
and langchain4j did not show it. Repaired: a name that the variable data of a statement has again is taken out
of the set. With that the five methods are what they are with `KEEPGONELINKS`, and the distilled `toMap` keeps
its 84 vertices and 767K.

The test also pins something that is not right and is older: `loops` links `b`'s elements to `a`'s and not to
`out`'s, the two locals `x` being one variable in the graph. A name shared by two variables again (section 37),
here with a wrong link and a missing one in the summary of today's default.

From the same review: `addSelfEdge` while stale around a part now adds its vertex to that part (its loop was
not composed otherwise); when the method's last statement is a block without variable data, its last statement
is the method's last (`EXITFORK` never joined the states set aside there). Not done: the witness index is not
purged at a removal or a rename, so a pair that is only derived after a vertex comes back may keep a direct
witness, which `replaceReturnAffected` takes for a raw edge; to be settled with an assertion over the suite.

**`EXITFORK` without the new labels: not clean.** Ungated (commit before the review's fixes): five link tests
and two analyzer tests fail, 23 verdict lines of langchain4j differ, some stronger. The smallest:
`find1(Node n) { if (n.data != null) return n; return n.first; }` loses `find1←0:n`. The value is carried and
the state is joined, and the alias goes at the join: the return variable is in a group with `n` in the state
set aside and with `n.first` in the other, the join takes both members out and links each to the group's
vertex by an assignment, and `return ← group → n` composes to nothing with these labels. With the new labels
that pair is `≡?` (decision 16) and the test set is unchanged. `TestRecursiveResult` is among the 90 that differ
under the new labels anyway, which hid this from the first measurements.

Decision 24 (Bart, 2026-12-10, "proceed with that", given for every mode once the ungated run was clean; it was
not, so taken for the new labels only): with `COMBOLABELS` the end state of an alternative that returns or
throws is set aside and joined at the method's last statement (gate `NOEXITFORK` to go back; `EXITFORK` asks
for it with the other labels).

Decision 24 and the repair of decision 23 verified (commit `3acffd7dc`): the ungated link and analyzer suites
pass; with the new labels the link suite has the same 91 expectations differing with and without the handling
(the 91st is `TestLocalNameReused`, which pins strings of the other labels), no pair off the fixpoint; the
ratchets hold (no statement of 15,546 and 15,557 differing between edge orders without the collapse);
langchain4j with the new labels, 110 s and no method at the ceiling against 190 s and `toMap` at it, 29 verdict
lines of 10,368, the same as read above.

**langchain4j in the three edge orders, nothing cut off** (new labels, commit `e20d69259`). All four runs end
(138 to 170 s; the run with the links reversed did not end in 25 minutes before), no method at the ceiling in
any, and no verdict line of 10,368 differs between any two of them.

| against one run in the usual order | statements with a closure it never has | methods |
|---|---|---|
| a second run in the usual order | 22 | 4 |
| mirrors reversed | 23 | 5 |
| links reversed | 39 (198 before, 155 with decision 22) | 9 (73, 63) |

The mirrors are at the level of two runs in one order. With the links reversed five methods are over it:
`DefaultChatRequestParameters.Builder.overrideWith` (12 statements) and its test twin,
`ExceptionMapper.DefaultExceptionMapper.mapException`, `JsonParsingUtils.extractAndParseJson`, and the guardrail
executors, which also differ with the mirrors reversed and may be among the four of the second usual run (not
listed). That two runs in one order differ at all is its own question: 4 methods, no verdict.

**The last clear case with the links reversed, and what two runs differ by.**
`DefaultChatRequestParameters.Builder.overrideWith` (setters called with `getOrDefault(parameters.x(), x)`):
the closures are the same in both orders, the number of vertices is not. `this.name ← this.name` added a vertex
"as a safety measure", under the variable's own name; when the variable was in a group already, the vertex
stayed beside the group to the end of the method, and in the other order it was there first and went into the
group. A variable twice in one graph, as a member and as a vertex without edges. Under the name the variable is
written as, the vertex is left behind in the other order instead (a field of a group that joins a group of its
own). So `x ← x` adds no vertex (gate `SELFVERTEX` to go back).

langchain4j again (commit `67b06f639`), all four runs complete, no verdict line differing:

| against one run in the usual order | statements with a closure it never has | methods |
|---|---|---|
| a second run in the usual order | 31 | 9 |
| mirrors reversed | 24 | 9 |
| links reversed | 27 | 11 |

The nine of the second usual run are the guardrail executors and their tests
(`InputGuardrailExecutor.execute`, `OutputGuardrailExecutor.execute`, `InputGuardrailExecutorTests`) and
`DefaultRetrievalAugmentor.augment`; the same ones make up the other two rows. Beyond them, with the links
reversed: `ExceptionMapper.DefaultExceptionMapper.mapException` (2 statements) and
`JsonParsingUtils.extractAndParseJson` (1). So on this corpus the order of the edges is down to two or three
methods, under what two runs in one order differ by, and that is the next thing to explain.

The reviewer's witness point (`WITNESSCHECK`): no direct witness without a raw edge where a return is replaced,
over the link suite with both sets of labels and the analyzer suite.

**What two runs in one order differ by: the threads.** Three runs of one order link the methods in another
order from the first method on, neighbours exchanged: the analyzer runs a wave of 256 elements or more on up to
eight threads (`SingleIterationAnalyzerImpl`, `MINPARALLEL`), and a method is visited before or after the summary
of a callee is there. Within `InputGuardrailExecutor.execute` the set of closures per statement is the same in
two runs that differ; the number of visits and their sequence are not. No verdict differs.

On one thread (`MINPARALLEL=999999999`, commit `0859e4018`; 232 to 249 s a run where the parallel runs take
130 to 170):

| against one run in the usual order | statements that differ | methods |
|---|---|---|
| a second run in the usual order | 0 of 12,444 | 0 |
| mirrors reversed | 1 | 1 |
| links reversed | 4 | 3 |

No verdict line differs in any. The methods: `ExceptionMapper.DefaultExceptionMapper.mapException` (2),
`JsonParsingUtils.extractAndParseJson` (1), `JsonSchemaElementUtils.jsonObjectOrReferenceSchemaFrom` (1, the
one of the mirrors too). One method is abandoned in every run (not read which).

So a corpus can be a ratchet for the order of the edges, on one thread: two runs of one order are the same,
statement for statement.

**The three methods that remain, traced (one thread, both orders).** The method abandoned in every run is
`JsonSchemaElementJsonUtils.fromMap`: the work ceiling in its second round, the first round stands (so "no
method at the ceiling" above holds for first rounds only).

`mapException` differs through the summary of its callee alone, `mapHttpStatusCode`, a row of
`if (..) return new XException(cause);`. The statements' canonical closures are the same in both orders; the
groups are not, and they are wrong in both. A return variable is exempt from leaving its group when it is
assigned again (`Graph.mergeEdgeBi`: "a second 'return' statement is a merge over paths"), so at each return
it forms a group with the created object, and the values the earlier returns carried join it:

    mapHttpStatusCode <- oc:59-24: group $__sv_oc:59-24 [oc:59-24, return mapHttpStatusCode]
    mapHttpStatusCode <- oc:56-24: group $__sv_oc:59-24 [oc:56-24, oc:59-24, return mapHttpStatusCode]
    ..
    mapHttpStatusCode <- oc:68-24: group $__sv_oc:71-24 [oc:56-24, oc:59-24, oc:62-24, oc:65-24, oc:68-24, oc:71-24, return ..]

A group says its members are one object: six created exceptions are one. It links too much, it loses nothing;
it is a defect of unicity. The summary read from it has `← oc:56-24` for one object, `∩` for the others, and
in the usual order nothing for the last (`oc:71-24`), which is what the caller's statement shows.
`extractAndParseJson` and `jsonObjectOrReferenceSchemaFrom` have another partition into groups as well (in the
first, groups of the return variable); not traced to a cause. A copy of `mapException` in the link suite does
not show the difference (it takes the JDK's summary of an exception's cause).

Experiment `RVPLAIN` (off): a return variable joins no group, every value is a plain edge. Not to adopt as it is:

| | without | `RVPLAIN` |
|---|---|---|
| link suite, new labels: expectations that differ | 90 | 116 (28 more, 2 fewer), none off the fixpoint |
| langchain4j, one thread: statements that differ, links / mirrors reversed | 4 in 3 / 1 in 1 | 1 in 1 (`StreamingToSynchronousChatExecutor.execute`) / 0 |
| langchain4j: verdict lines against without | | 24 |
| langchain4j: at the ceiling | `fromMap`, second round | `polymorphicSchemaFrom`, first round |

It loses links: the group is what gives the return variable the fields of what it returns.
`TestSummaryObjectCreationFaces`: `fillAfter.keys←oc:15-31, fillAfter.keys.§es~0:keys.§es` are gone, the
summary is `[-] --> fillAfter←oc:15-20`; on langchain4j `toBuilder()` of five types and `withText` of two go
from `@Dependent` to `@Independent`. A plain edge `rv ← x` brings no `rv.f ← x.f`. So the return variable out
of the groups needs its fields linked to those of each value (as an assignment's mirrors do), and that is the
form to try next.

**`RVPLAIN`, second form (Bart 12-10: "try that form"): not it either.** Added: the return variable's fields
join no group; for `rv ← x`, the fields of `x` (of the members of its group) that are members of a group of
their own (`s.keys`) are linked to the return variable's (`rv.keys ← s.keys`, the modification field
identical); the return variable is the middle of no composition, nor of an implied overlap.

| | without | first form | second form |
|---|---|---|---|
| link suite, new labels: expectations that differ | 90 | 116 | 117, none off the fixpoint |
| langchain4j, one thread: statements that differ, links / mirrors reversed | 4 in 3 / 1 in 1 | 1 in 1 / 0 | 224 in 97 / 0 |
| langchain4j: verdict lines against without | | 24 | 58 |
| langchain4j: at the ceiling | `fromMap` (second round) | `polymorphicSchemaFrom` | `fromMap` (second round), `OutputGuardrailResult.response`, three abandoned |

The links of the first form's losses are back in the suite (`fillAfter.keys←oc:15-31`, `setS.s←this*.s`). On
langchain4j it is worse than both: the order of the links matters in 97 methods, and the verdicts move the
other way (`AbstractChatExecutor.execute` to `@Dependent`, parameters and fields to modified) with
`AiMessage.withText` still `@Independent(hc=true)`. Not read further. What the suite shows of it: a field of
the return value is assigned from the value's field where in a group it was that field (`writeReturn.t←0:box*.t`
without `→`); derived containment appears (`make≥0:x`); `TestMediatedLinks`' path check fails. A link in one
direction between fields is not what membership of a group gave, and the mirrors of the return variable's
fields are made in the order of the edges. The gate stays off; the groups of a row of returns stay as they are.

**The alias lost with the other labels: the write-out, not the join.** Issue CodeLaser/maddi-mod#223 holds the
row of returns. `find1(Node n) { if (n.data != null) return n; return n.first; }` with `EXITFORK` and the
production labels: after the join the return variable has `find1←0:n`, `find1←0:n.first` and the derived
`find1≺0:n`. `suppressRedundantScopeUps` takes `find1≺0:n` for a coarser form of `find1←0:n.first`, and removed
it with `toRemove::contains`: two links are equal when their ends are (`LinksImpl.LinkImpl.equals`), so
`find1←0:n` went with it. Now removed by identity (gate `SUPPRESSBYPAIR` to go back), in every mode.
Without `EXITFORK`: the analyzer suite passes, no verdict line of langchain4j differs, and one link test
changes, `TestRecursiveCaseOne`: `leaf`, `leaf2` and `leaf1` each gain the link the other form had
(`leaf.kids.§es∋0:n`, `leaf2∈0:n.kids.§es`), the three are alike now; expectation updated.

A second thing at the join, experiment `JOINRENAME` (off): a member the join keeps in its group because it is
a pure source (`n`, grouped with the return variable in the alternative that returned) is a vertex of its own
in the alternative that never grouped it. One variable, two vertices: its name reaches the group's, the other
stays with its edges. The gate renames it onto the group's vertex in that alternative before the union.
`JOINTRACE` prints what a join keeps, evicts and links.

`EXITFORK` with the production labels after the fix: still not clean. Link suite 6 tests (the same six with
and without `JOINRENAME`): `TestRecursiveResult` (with `JOINRENAME` only `fa`, which gains `fa←0:n.first`, and
`fd`, which has `fd.first←0:n`, not traced; without it five summaries, with an extra `find1.first≺0:n`),
`TestRecursiveCaseOne`, `TestSharedVariable` (`method.s1∈0:r.list1.§es` and three more gone),
`TestCastReceiver`, `TestBareBlockStatement`, `TestKotlinLinkFunctions`; analyzer suite `TestIdentity`,
`TestWholeObjectNull`, with `JOINRENAME` `TestVarious` too; langchain4j 23 verdict lines, as before the fix.
(The first run of these arms named both test tasks in one command; `--rerun` then holds for the last task
only and the link suite was skipped as up to date. Rerun alone.)

**The corpus stage of the ratchets** (`RATCHET_CORPUS=1` in `scripts/link-ratchets.sh`): langchain4j on one
thread in the three orders; fails on a verdict line, or on a statement outside the three known methods. First
run, at the commit before the fix: holds, 0 verdict lines, 4 statements (links) and 1 (mirrors), none outside.

**The ratchets at the fix (run at commit `b789d354f`, which has the updated expectation; the ungated link suite passes there): the corpus stage breaks, the others hold.** Table, fixpoint and
the suite's order: as before. langchain4j: no verdict line differs; `mapException` no longer differs;
`JsonSchemaElementUtils.polymorphicSchemaFrom` now does, 10 statements with the links reversed and 4 with the
mirrors (with `extractAndParseJson` 1 and `jsonObjectOrReferenceSchemaFrom` 1 as before). Not traced.
`polymorphicSchemaFrom` calls `jsonObjectOrReferenceSchemaFrom`, one of the two methods whose groups depend on
the order: a return's summary keeps more links since the fix, so what was already different there may now
reach the caller; a guess until traced. The known list of the script is not extended.

**`polymorphicSchemaFrom` traced (Bart 12-10: "keep the fix and trace polymorphicSchemaFrom"): not the
callee's summary; a false identity of its own, issue CodeLaser/maddi-mod#225.** The guess above was wrong: the
summaries of all its callees are the same in both orders, and so is the first pass over the method. On the
second pass the links of `withDiscriminator = addDiscriminator(subtypeSchema, baseType, subtype, ..)` include
`withDiscriminator.additionalProperties ← 0:baseType` and `withDiscriminator.description ← 0:baseType`, a
schema's field assigned from the `Class` parameter of the method, which no code does and the summary of
`addDiscriminator` does not say (no `←` for either field, its second parameter not named). They are the
statement's own links (`TRACEVAR`: `mergeEdgeBi`, no mirror). Each forms a group and the groups merge into one
that holds `additionalProperties`, `description`, `baseType`, a string constant and created objects; which
merge, by the order of the edges. Where the two edges are made: not found. Beside it: the summary of
`jsonObjectOrReferenceSchemaFrom` names `visited.get(type)@282-9.jsonSchemaElement` (#212), and the `modified`
set of `addDiscriminator`'s summary names another method's parameter (`JsonObjectSchema.Builder
.addProperties(java.util.Map):0:properties`). Object-creation markers of two files print alike (`oc:25-16`
four times in one group) and are distinct (#182).

The method is in the known list of the corpus stage (Bart, 12-10: "add it to the list, then proceed").

**Where the two edges are made (diagnostic `LINKORIGIN=<end of from>|<nature>|<end of to>`, the stack where such
a link is first made): an object of a one-method interface is read as a function.**
`LinkFunctionalInterface.addResultLinks`, from `LinkMethodCall.translateHandleFunctional` (LEAF A), from
`objectToReturnValue`. The summary of `addDiscriminator` links its result to `0:subtypeSchema`, of type
`JsonSchemaElement`: `interface JsonSchemaElement { String description(); }`. One abstract method, so
`ParameterizedType.isFunctionalInterface()` holds, and LEAF A takes the path of "the method applies the function
it was passed": the argument is a supplier, and what the argument is linked to is what the result's fields are
assigned from. The schema overlaps the keys of `visited`, `baseType` is a key, and the overlap becomes `←`. The
test is structural: `Iterable`, `Comparable`, `Closeable`, and any interface of an application with one abstract
method pass it.

**Experiment `SAMBYUSE` (off; commit `8657b23fd`, `TestSingleMethodInterfaceIsNoFunction`).** At LEAF A only, a type
with one abstract method is a function where it is declared one (`FunctionTypes.isLibraryFunctionType`) or the
argument is a lambda or a method reference (a `FunctionalInterfaceVariable` among the argument's links). The
other places that use the structural test are not touched (`LinkMethodCall` three more, `ExpressionVisitor` two,
`ShallowMethodLinkComputer`, `PassedFunction`, `DispatchCone`). Measured at `8657b23fd`, one lab job:

| | base | `SAMBYUSE` |
|---|---|---|
| link suite, production labels | passes | passes |
| analyzer suite, production labels | passes | 1 fails (`TestDelegatingUnion`) |
| langchain4j verdict lines, production labels (several threads) | | 72 differ from base |
| ratchets: table, fixpoint, the suite's order | hold | hold |
| corpus stage, links reversed | `polymorphicSchemaFrom` 10, `extractAndParseJson` 1, `jsonObjectOrReferenceSchemaFrom` 1; 0 verdict lines | `extractAndParseJson` 1, `DefaultRetrievalAugmentor.retrieveFromAll` 2, its `$3.apply` 1; 4 verdict lines |
| corpus stage, mirrors first | `polymorphicSchemaFrom` 4; 0 verdict lines | 0 statements; 0 verdict lines |

- `polymorphicSchemaFrom` and `jsonObjectOrReferenceSchemaFrom` no longer depend on the order: the cause of #225
  is this reading.
- The 72 verdict lines all go one way: 44 `@Independent` → `@Dependent` (11 of them also unmodified or
  non-modifying → modified), 17 `@Independent` → `@Independent(hc=true)`, 11 unmodified or non-modifying →
  modified with the independence unchanged. They are
  fields, constructor parameters and builders of one-method interface types (`EmbeddingModel`, `ContentRetriever`,
  `QueryRouter`, `WebSearchEngine`, `Filter`, `Comparable`), assigned as `this.delegate = ensureNotNull(delegate,
  "delegate")`. One class shows both: in `EmbeddingStoreIngestor`, `embeddingStore` (an interface of several
  methods) is `@Dependent` at base, `embeddingModel` (one abstract method), assigned by the same call, is
  `@Independent` at base and `@Dependent` with the gate. So base loses the identity through a method that
  returns its argument, for these types. Not checked line by line.
- New order dependence: `retrieveFromAll` (`retrievers.stream().map(retriever -> supplyAsync(() ->
  retriever.retrieve(query), executor))`, `ContentRetriever` of one abstract method) and its inner lambda, with
  the links reversed; 4 verdict lines (`@Dependent` usual, `@Independent` reversed). Not traced.
- `TestDelegatingUnion`: `interface Node { Stream<String> names(); }`, `Wrap.names() { return inner.names(); }`
  becomes `@Dependent` for the interface and every delegating implementation. With a second abstract method on
  `Node` (a probe, not committed) all are `@Independent` with and without the gate. So with the gate a
  one-method interface is not yet treated as an interface of two methods: one of the untouched places still reads
  it as a function, and the two readings together give the third result. Which place: not traced.

The gate at one place is half a change. It stays off.

**Verdicts between machines and between runs (Bart, 12-11: "that needs sorting out as well"): no difference on
langchain4j at `2b5666086`.** Production labels, the experiment off. Five runs on the Mac (24 processors) and five on
laser3 (32; both use 8 threads, `min(8, processors - 2)`): three on several threads, two on one
(`MINPARALLEL`). The ten verdict files (10,368 lines, `FPDUMP_PARAMS`) are identical. The difference of 12-02
(`polymorphicSchemaFrom`, `@Independent(hc=true)` on laser3, `@Independent` on the Mac) does not reproduce;
which commit removed it is not bisected. Three runs do not exclude a rare schedule, and intermediate closures do
differ between runs on several threads (above). Other corpora: not measured.

**`SAMBYUSE` per place (commit `060e462f6`; a list of places, or `all`; `1` stays the call's return value).**
`TestDelegatingUnion` is `@Independent` again with `leaf,shallow`: the place that mattered is the summary made
for a method without a body (`ShallowMethodLinkComputer`); none of the other places changes that test. `DispatchCone`
(a lambda may implement any interface of one method) and the anonymous class implementing one keep the
structural test. One lab job, production labels unless said:

| | base | `leaf,shallow` | `all` |
|---|---|---|---|
| link suite | passes | passes | 2 fail (`TestAdapterChainGrowth`, `TestShallowSamTwin`) |
| analyzer suite | passes | passes | 8 fail in 5 classes (`TestModificationFunctional`, `TestModificationThroughPassedFunction`, `TestHiddenContentToModifiedArgument`, `TestLinkConstructorInMethodCall`, `TestStructuralModification`) |
| langchain4j verdict lines against base | | 106 | 108 (2 against `leaf,shallow`) |
| ratchets 1-3 | | not run | hold |
| corpus stage, links reversed: statements; verdict lines | | `retrieveFromAll` 2, `$3.apply` 1, `extractAndParseJson` 1; 4 | those and `ToolSpecificationJsonUtils.fromJson` 15, `JsonSchemaElementJsonUtils.fromMap` 3; 4 |
| corpus stage, mirrors first | | 0; 0 | 0; 0 |

- `all` is rejected: where only the type is seen (a parameter, a variable), an application's own interface of one
  method that receives lambdas and is not annotated loses the function reading; the failing tests are those of
  functions passed as parameters. It moves 2 more verdict lines than `leaf,shallow` and adds two methods that
  depend on the order.
- The 106 lines of `leaf,shallow` go both ways. Towards dependence or modification, as with `leaf` alone: 35
  `@Independent` → `@Dependent` (11 also modified), 22 → `@Independent(hc=true)`, 11 modified only. The other way,
  new with `shallow`: 21 `@Dependent` → `@Independent(hc=true)` and 10 → `@Independent` (the `Filter` family:
  `And.left`, `Filter.test(Object):0:object`), 4 types `@FinalFields` → `@Immutable(hc=true)` (`Filter`, `And`,
  `Or`, `Not`), 3 `@Independent(hc=true)` → `@Independent` (`ImageModel`). Not checked line by line.
- `retrieveFromAll`, first look (digests of the corpus stage, `leaf,shallow`): the last closure of each statement
  is the same in both orders. With the links reversed the method is computed 9 times and not 4, its lambda
  `$3.apply` 9 and not 4, and the first 6 passes have a smaller closure (statement 0: 13 vertices and not 16;
  the lambda 7 and not 8). The verdicts that differ (`$3.apply` and `ContentRetriever.retrieve:0:query`,
  `@Dependent` usual, `@Independent` reversed) then come from a pass before the closure was complete and are
  not lowered afterwards; a reading of the digests, not traced. If so it is the analyzer's "decided before the
  union and cannot come down" (the note in `TestDelegatingUnion`), reached here through the order of the edges.

**`retrieveFromAll` traced (one thread, `leaf,shallow`, commit `26750319e` and the diagnostic `WRITETRACE`): the
reading above was wrong. It is the name shared by two fields of section 31, on a corpus, and it reaches the
verdicts.** The summary of the abstract `ContentRetriever.retrieve` alternates, with the links reversed,
between `[0:query*.§m≡this*.§m]` and `[-]` from one computation to the next; `retrieveFromAll` and its lambda
follow it. It is the union over the implementations, and one of them, `ListeningContentRetriever.retrieve`
(`delegate.retrieve(query)`, calling the abstract method), has another summary in the two orders with equal
closures: of the three pairs of `retrieve.§m`, `0:query.§m`, `this.delegate.§m` the usual order writes all
three at every computation, the reversed one never `0:query.§m≡this.delegate.§m` and in 4 of 8 computations
not `retrieve.§m≡0:query.§m`. `NORL` (no suppression of transitive links) changes nothing in this.

The pair is offered to the write-out in both orders, and kept only where the parameter already links to the
owner of the face (`builder.containsPrimaryOf`). Reversed, the builder holds `0:query∩Λthis.delegate` and the
test fails: two fields print `this.delegate`, both with scope `this` of type `ListeningContentRetriever`:

- the face's: the declaration `ListeningContentRetriever.delegate`;
- the builder's: that field re-owned to the interface, `ContentRetriever.delegate`.

The group of `this` and the `contentRetriever` fields of the context builders has `this` as representative in
the usual order (`0:query∩$__sv_this`) and `contentRetriever`, declared `ContentRetriever`, in the reversed one
(`0:query∩Λ$__sv_contentRetriever`). A field read through the representative is re-owned to the representative's
declared type (`CanonicalVirtuals.reowned`, one object per declaration and owner), and expanded back onto `this`
it keeps that owner. So which member represents a group decides which object `this.delegate` is, and every test
by equality after it (here the owner of a face; the modification of the field; a link's place in a set).
`SAMBYUSE=all` does not change the four verdict lines: the function reading is not part of this.

Two things, then: (1) a real field has one object per owner it was read through, and the owner follows the
group's representative (section 31; the decision on re-owning real fields is Bart's); (2) an abstract method
and an implementation that calls it through a field do not settle when the implementation's summary is not
stable. (2) is not looked at; with (1) repaired the summary is expected to be stable, not measured.

**Experiment `REALFIELDKEEP` (off; commit `d34a918c8`): a real field read through another scope stays its
declaration (`CanonicalVirtuals.reowned` returns the declaration; virtual fields as before).** One lab job:

| | base | `REALFIELDKEEP` |
|---|---|---|
| link suite, production labels | passes | 6 fail (`TestAdapterChainGrowth`, `TestCanonicalVirtuals`, `TestCastReceiver`, `TestMapManual`, `TestSchemaMapRoundTripBench`, `TestStaticValuesRecord`) |
| analyzer suite, production labels | passes | 6 fail (`TestModificationFunctional` 3, `TestLinkConstructorInMethodCall`, `TestModificationLoopTransform`, `TestNullGraph`) |
| langchain4j verdict lines, production labels | | 30 differ, all unmodified or non-modifying → modified (`ToolSpecification`, `JsonSchemaElementJsonUtils.toMap` and its callees) |
| corpus stage, links reversed, gate alone | (3 known methods; 0 verdict lines) | `extractAndParseJson` 1, `addDiscriminator` 1 (new); 0 verdict lines; 3 methods abandoned (base: 0) |
| corpus stage, links reversed, with `SAMBYUSE=leaf,shallow` | `retrieveFromAll` 2, `$3.apply` 1, `extractAndParseJson` 1; 4 verdict lines | `extractAndParseJson` 1, `addDiscriminator` 1; 0 verdict lines; 1 method abandoned (`toMap`) |
| corpus stage, mirrors first | 0 | 0 in both |

It confirms the cause: `retrieveFromAll`, its lambda and the 4 verdict lines no longer depend on the order. As
a repair it is too blunt: 12 tests change, 30 verdicts go to modified, `JsonSchemaElementJsonUtils.toMap` now
reaches the work ceiling, and `addDiscriminator` differs in one statement. None of these is looked at. The
re-owned copy is evidently relied on (a field lifted onto a supertype, `TestNullGraph`; a cast receiver,
`TestCastReceiver`). A narrower form to try: keep the re-owning, and make the owner not follow the group's
representative (the member a field is expanded onto gives the owner, not the representative it was read
through).

## 39. The laws of the table, checked in Lean (Bart, 2026-12-11)

Asked: "could we use Lean to prove monotonicity in the algebra, and then try to expand to other parts of the
linker?" Plan agreed: (1) export the table and check its laws; (2) prove that the fixpoint does not depend on
the order, from those laws; (3) the groups of shared variables as a quotient: under which conditions collapsing
a class commutes with the closure. This section is step 1. `maddi-modification-link/lean` (README there):
`TestLinkNatureLean` writes the engine's table as a Lean file and fails when the committed file is not the
engine's; `lean/check.sh` builds the proofs (Lean 4.36, core only, 15 seconds).

A table is the implication between natures, the composition and the reverse, over "no link" and the natures.
Each law is the list of its counterexamples; a theorem says the list is empty, proved by evaluation over all
natures. Under `COMBOLABELS` a label is a set of natures composed member by member, so the laws of the table
are what the labels inherit.

| | written table (18 natures) | `MONOTABLE=raise` (19, with `≡?`) |
|---|---|---|
| the implication is a partial order, "no link" at the bottom | holds | proved |
| composition monotone in both arguments | 82 entries give less than an entry they imply | proved |
| reverse an involution, monotone | holds | proved |
| `reverse (a . b) = reverse b . reverse a` | holds | proved |
| a unit of the composition | | `≡`, the only one; proved |
| composition associative | no: 424 of 5,832 triples | no: 174 of 6,859; proved |
| the two bracketings of a triple comparable | in all | in all; proved |

**What is new: the composition is not associative, also under `raise`.** In all 174 triples one bracketing
implies the other; in 108 the weaker one is "no link" (the stronger is the left one in 87, the right one in 87).
60 triples involve no assignment, `≡?` or decoration, e.g.

- `(∋ . ∈) . ∈ = ∩`, `∋ . (∈ . ∈) = ~`;
- `(∈ . ⊆) . ∈ = ∈`, `∈ . (⊆ . ∈) = ≤`;
- `(≻ . ≺) . ≺ = ∩`, `≻ . (≺ . ≺) = ≈`;
- `(~ . ∋) . ∈ = ∩`, `~ . (∋ . ∈) = ~`.

The rest come from the pairs that compose to nothing: `→ . ←` (two values assigned into one variable, kept
apart on purpose), `→ . ≡?`, `≡? . ←`, `≡? . ≡?`, and the decorations: `(∩ . →) . ← = ∩`, `∩ . (→ . ←)` nothing.

What it means for the fixpoint. The least fixpoint of "the raw edges, and every composition of two pairs held"
exists and is one, from monotonicity alone; associativity is not needed for that. But a path of three edges
then has two values, and the fixpoint holds the stronger only if both bracketings are composed. An iteration
that extends a pair by a raw edge on one side only computes one bracketing of each path and can stop below the
fixpoint, at a value that depends on which side it extends. The engine propagates over the closure, forward
and backward (its header, features 5 and 6), and `PATHCHECK` finds no pair off the fixpoint of the raw edges
in the suite; whether its work order covers both bracketings of every path is the first thing step 2 has to
state. Not looked at in the code yet.

Beside it: the engine's header says the reverse and the composition "do not play well together:
rev(∋ + ∈) = rev(~) != rev(∋) + rev(∈) = X". With the factors turned around they do, in both tables:
`reverse (a . b) = reverse b . reverse a` has no counterexample.

**Which bracketings are composed (read in `IncrementalFixpointEngine`, 12-11).** The reference of `PATHCHECK`
(`pathFixpointSets`) takes every pair it holds, raw or derived, and composes it with every pair of its target
and with every pair ending in its source: both operands are pairs of the closure, so for a path of three edges
both bracketings are made. The engine does the same under `COMBOLABELS`: `propagateForward` goes over
`closure.successors` and `propagateBackward` over the closure's predecessors. With the production labels the
first phase goes forward over the raw edges only (one bracketing), and the optimisation phase that follows
goes over the closure in both directions. So the two do not share a blind side, and the missing associativity
is covered by composing closure pairs on both sides; what else stops a composition (the witness's cycle test,
the history, a weaker label than the stored one) is no part of the algebra and is for step 2 to state.

**Step 2: the fixpoint does not depend on the order of the work, proved (`lean/LinkAlgebra/Fixpoint.lean`,
`Labels.lean`, `RaiseFixpoint.lean`; 23 seconds).** The model: labels are a join-semilattice with a least
element; composition and reverse are monotone; composition may depend on the triple of vertices, which covers
the engine's filters as long as a filter is monotone in the labels. A state gives every pair a label. A step
raises one pair: by its raw edge, by the composition of two pairs the state holds, or by the reverse of the
opposite pair. Nothing is assumed about which steps are taken or in which order.

- `below_closed`: whatever the steps, the state stays below every state closed under the raw edges,
  composition and reverse.
- `stable_closed`: a state no step changes is closed.
- `unique`: two runs that both end in a state no step changes end in the same state. `least`: the least closed
  one.
- `Label.alg`: the labels of `COMBOLABELS` over a table (sets of natures closed under implication, inclusion,
  union, composition member by member) are such an algebra.
- `Label.comp_gen`: composing the members that no other member implies, which is what the engine keeps and
  composes, gives the composition of the labels. This is the one place where the monotonicity of the table is
  needed; with the written table (82 entries that give less) a label's composition would depend on which of
  its members are kept.
- `Raise.order_independent`: the engine's table under `MONOTABLE=raise` is such a table, so the theorem holds
  for its labels, any vertices, any raw edges.

Associativity is not used, and neither is distributivity: the fixpoint is that of "raw edges, and every
composition of two pairs held", and both bracketings of a path are compositions of pairs held.

What the theorem leaves to the engine, each a statement about code and not about the algebra:

1. its work is a sequence of such steps (it never lowers a pair, and what it adds is a raw edge, a composition
   of two pairs it holds or a reverse);
2. it ends in a state no step changes. The cycle test of the witnesses, the history and the work ceiling can
   stop it earlier; `PATHCHECK=strict` is the check of exactly this, per method;
3. its filters are monotone in the labels (`restrict`, `acceptComposite`, `derivable`): a filter that refuses a
   label and accepts a weaker one is fine, one that accepts a label and refuses a stronger one is not. Not
   examined;
4. the removal of edges (a variable modified) is outside the model: it starts a new computation from other raw
   edges.

Not covered: shared variables (step 3, the quotient), and the production labels, where a pair holds one nature
and the better of two is chosen by rank, which is no join for the implication.

**Point 3, the filters (Bart, 12-11: "do point 3"): monotone under `COMBOLABELS`, by how `restrict` is built;
not with the production labels.** Read in `IncrementalFixpointEngine` and `LinkComputerImpl` (the engine's
construction), then stated in Lean.

Under `COMBOLABELS` a composition goes through `restrict(label, a, c, middle)`: over every nature the label
says (`implied`: its members and all they imply) it keeps those that pass `derivable` and `acceptComposite`,
and joins them. Each test is a function of one nature and the three vertices, and of nothing the engine
computes:

| filter | depends on |
|---|---|
| no composite targets a return variable or an opaque value (`acceptForComposite`) | the target |
| a constant marker is never the middle | the middle |
| a null constant is an end only of `←` / `→` (`nullOnlyAssigned`) | the ends, the nature |
| `~` through a middle of fewer array dimensions (`sharesAtElementDepth`) | the three types, the nature |
| no `≡ ← → ≡?` between a variable and its own field path | the ends, the nature |
| `valid`: without object-graph links, no `∩ ≤ ≥` | the nature |
| the implicit label `∩` is not derived | the nature |

`Label.filtered` (Lean): a composition followed by such a filter is monotone whatever the filter accepts, so it
is a composition of the theorem. It matters that `restrict` runs over all the label says and not over its
members: a filter over the members would depend on which members represent the label.

Two filters leave natures out of the closure altogether, and for those more is needed: that nothing else is
lost through them. Proved for the table: `∩` alone (`Raise.overlaps_ideal`; the engine's implicit label,
computed apart once per statement), and `∩ ≤ ≥` together (`Raise.graph_natures_ideal`; the production options),
are closed under implication and under composition with anything. A path through one of them gives one of them
or nothing.

Outside what is proved:

- **The production labels.** There `acceptComposite` judges the one nature of the composite: `← . →` between a
  variable and its own field path is refused as `≡` and nothing is kept, where a weaker composite of two weaker
  labels is accepted. With the choice of the better label by rank this is one more reason the theorem does not
  reach that mode.
- **An identity with exceptions** (`☷{remove}`): no member of a set, joined by rank also under `COMBOLABELS`
  (`join` falls back to `best`). Not in the model.
- **`REACHIMPLICIT`** (off): a filter that reads the reach relation the engine computes.
- That the implicit `∩` computed per statement (`refreshImplicit`) is the `∩` the closure would hold: the law
  says it can be computed apart, not that the code computes it right.
- Points 1, 2 and 4 of the list above.

**The identity with exceptions (Bart, 12-11: "proceed to the identity-with-exceptions labels").** `☷{remove}`
between two modification fields says: the modifications made by `remove` pass, no others
(`@Independent(hc = true, except = "remove")` on `Iterable.iterator()`; an inner class's methods that modify
the outer object). The plain `≡` has an empty set and lets all pass, so the empty set is the strongest and
every other set is weaker: `≡` says more than `☷{add,remove}`, which says more than `☷{remove}`. The reader is
`WriteLinksAndModification` (a modification passes when the set is empty or holds its cause).

What the operations do with it, from `TestLinkNaturePass` (a report; the same with the production labels and
under `MONOTABLE=raise COMBOLABELS`, where the label is no member of a set and falls back to the rank):

| operation | result | should be |
|---|---|---|
| join `≡`, `☷{add}` | the first of the two | `≡` |
| join `☷{add}`, `☷{remove}` | the first of the two | `☷{add,remove}` |
| join `☷{add}`, `☷{add,remove}` | the first of the two | `☷{add,remove}` |
| join `☷{add}`, `∈` or `{∈ *}` | `☷{add}`, in both orders: the rest is dropped | both |
| `☷{add} . ☷{remove}` | `≡`: all pass | nothing passes |
| `☷{add} . ☷{add,remove}` | `☷{add}` | the same |
| `← . ☷{add}`, `☷{add} . →` | `←`, `→`: the exception is dropped | open |
| `☷{add} . x`, `x . ☷{add}` for the others | `x` | the same |
| implies `≡ ⇒ ☷{add}`, `☷{add,remove} ⇒ ☷{add}` | false | true |
| reverse | itself | the same |

Three defects against the model of step 2, all in the code and none in the table:

1. **The join depends on the order** whenever two identities of different sets meet on one pair: the label
   stored first stays, since the engine's test "nothing new" (`best(stored, new).equals(stored)`) holds for
   any two labels of the identity's rank. A `≡` that arrives after a `☷{remove}` is lost.
2. **The join drops** every other nature on the pair: the identity has the highest rank but for the
   assignments.
3. **A composition of two identities with nothing in common gives the plain `≡`**: the empty intersection is
   read as "no exceptions". Two labels that each let one method's modifications pass compose to one that lets
   all pass. This is on the side of more modification, and it is not monotone against "nothing".

How often two such labels meet on one pair: diagnostic `PASSJOINTRACE` (every distinct pair of unequal labels
joined with such an identity among them), measured below.

*Measured (`PASSJOINTRACE`, laser1, at the commit of the diagnostic, production labels and
`MONOTABLE=raise COMBOLABELS`):* in the link suite the only such joins are those `TestLinkNaturePass` makes
itself (36 and 42 distinct pairs, all on its own `a.b.X`); the analyzer suite and langchain4j have none, in
either mode. So no pair in these runs carries an identity with exceptions together with another label, and
defects 1 and 2 are not what moves a verdict there. Not measured: whether such identities occur in these runs
at all (the diagnostic sees joins, not labels), the compositions (defect 3), and a corpus with many inner
classes and iterators (Guava), where they are made most.

*A form that meets the model (`lean/LinkAlgebra/Pass.lean`):* the set of methods whose modifications pass as a
second component of the label, all methods for a plain identity, joined by union, composed by intersection.
`pass_order_independent`: with it the theorem of step 2 holds. A model only; no engine code is changed.

**`EXPANDOWNER` measured (section 38's narrower form; Mac, at the commit of the gate, 12-11).** When a
representative's field is expanded onto a member, the member's declared type gives the owner. `real`: real
fields only; `all`: virtual fields too.

| | `real` | `all` | `REALFIELDKEEP` (the blunt form) |
|---|---|---|---|
| link suite, production labels | passes | `TestCast` (2) | 6 fail |
| analyzer suite | passes | `TestCast` (2) | 6 fail |
| langchain4j verdict lines against base | 5 | the same 5 | 30 |
| corpus stage, links reversed | 13 statements, 0 verdict lines | the same | 2 statements, 0 lines, 3 abandoned |
| the same with `SAMBYUSE=leaf,shallow` | 2 statements, 0 verdict lines, 0 abandoned | the same | 2 statements, 0 lines, 1 abandoned |
| mirrors reversed, with `SAMBYUSE=leaf,shallow` | 0 | 0 | 0 |

- With `SAMBYUSE=leaf,shallow` the statements of `retrieveFromAll` (2) and `$3.apply` (1) and the 4 verdict
  lines that depended on the order are gone. What remains: `extractAndParseJson` (1, as before) and
  `addDiscriminator` (1, new, as under `REALFIELDKEEP`; not looked at).
- Without `SAMBYUSE` the 13 statements are `polymorphicSchemaFrom` (10), `jsonObjectOrReferenceSchemaFrom` (1),
  both of #225, `extractAndParseJson` (1) and `addDiscriminator` (1); `fromMap` is abandoned in both orders.
- The 5 verdict lines are one family, `@Independent` to `@Dependent`: `EmbeddingModel.embed` and `embedAll`'s
  parameter, the same two of `ListeningEmbeddingModel`, and its field `delegate`. The delegating class of the
  same shape as `ListeningContentRetriever`; which of the two verdicts is right was not examined.
- `all` adds nothing on langchain4j and fails `TestCast`: `real` is the form to consider.

Not a default: the ownership of a real field is Bart's open question, and `addDiscriminator` and the 5 lines
come first.

**Decision 25 (Bart, 2026-12-11): a real field is one object, that of its declaration; that is the target.**
Asked for the pros and cons, Bart leaned to "unique declaration" and agreed to the order proposed: first the
triage of what the blunt form (`REALFIELDKEEP`) breaks, the 12 tests and the 30 verdict lines, to tell a real
cost from an artefact of a gate that only stops the re-owning and adapts no reader of the owner; then the
proper form. `EXPANDOWNER=real` stays off as a possible interim. Virtual fields stay per owner.

For: the unicity holds by construction and not by a rule at every place that makes a field reference; it is
Java's notion of a field (two declarations of one name, one hiding the other, stay two); "a field only a
subclass has is hidden" (11-19) becomes a comparison of the declaring type with the scope's declared type; the
vertices no longer depend on a group's representative (Lean step 3); no copies. Against, or not known:
something relies on the copies being apart (12 tests, 30 lines towards modified, methods at the work ceiling);
two rules, one for real and one for virtual fields; the larger change.

**Triage of the blunt form (`REALFIELDKEEP`), 12-11: the cost is real in one case and it names the case.**

The 30 verdict lines on langchain4j, three families:

| family | lines | reading |
|---|---|---|
| the constructors of the subclasses of `EmbeddingStoreRequestContext` (`Add`, `AddAll`, `Search`, `Remove...`), parameter `attributes` | 9 | corrections. At base the superclass's constructor has `attributes` modified and the field modified, and every subclass constructor that hands the same map to `super(...)` has it unmodified: the field inherited, read through the subclass, was another object |
| `EmbeddingModel`, `ListeningEmbeddingModel` | 5 | the 5 of `EXPANDOWNER`; corrections by the source (the field holds a constructor argument; the segment goes to listeners and to an abstract method) |
| `toMap` and what hangs on it (`JsonSchemaElementJsonUtils`, `ToolSpecification`, two schema fields, a test method) | 16 | `toMap` is abandoned at the work ceiling in these runs; see below for why |

The 12 tests (assertion messages read from the reports):

| test | what fails | kind |
|---|---|---|
| `TestSchemaMapRoundTripBench` | name check: `arr.items.description` is seven objects, the `description` of `AnyOf`, `Arr`, `Bool`, `En`, `Int`, `Num`, ..., all under one scope of declared type `Elem` | **the real cost** |
| `TestAdapterChainGrowth` | name check: `$__sv_return wrapList.delegate` is two objects | the same |
| `TestStaticValuesRecord` "interface in between" | `method←Λ$_fi1*` is lost | a reader of the owner, not adapted |
| `TestModificationFunctional` (3), `TestModificationLoopTransform` | a verdict expected true is false (the `LoopData` interface over `LoopDataImpl`) | the same, presumably; not traced |
| `TestNullGraph` "a field lifted onto a supertype" | the nullability graph follows the lifted field | a reader of the owner |
| `TestLinkConstructorInMethodCall` | `Exit.exception#LoopData.exit` is now `ExceptionThrown.exception#LoopDataImpl.exit` | the expectation follows the decision |
| `TestCanonicalVirtuals` "one hiding the other" | expects the re-owned copy | the expectation follows the decision |
| `TestMapManual` | the order of two links in a print | cosmetic |
| `TestCastReceiver` | not read | open |

So the re-owning does two different things, and only one of them is wrong:

- **Downwards, onto a type that inherits the field** (`attributes` of the superclass read through `Add`): the
  copy splits one field into two. Nothing was found that needs it, and it hides modifications (the 9 lines).
- **Upwards, onto a type that does not have the field** (`description` read through the interface `Elem`, each
  implementation declaring its own): the copy is the one field of the interface, standing for all of them.
  Without it a scope of the interface's type carries as many fields of one name as there are implementations:
  the name is no longer unique, and the work grows with the number of implementations (`toMap` at the
  ceiling, and with it the 16 lines). This is the engine's stand-in for a field that an abstract accessor
  promises, and it is a declaration of its own: one object per supertype, name and type.

A refinement of decision 25 to put to Bart: a real field is its declaration wherever the scope's declared
type has it (declares or inherits it); read through a type that does not have it, it is the one field of that
type, which is what the copy is today: the table keeps a copy per declaration, and two copies on one owner are
equal by their qualified name (`FieldInfoImpl.equals`, where no identity is set), so seven implementations give
seven objects that are one vertex. That they are equal objects and not one object is the open part. Experiment
`REALFIELDKEEP=inherited` (off): the declaration is kept exactly where the new owner inherits it. Measured
next, alone and with `EXPANDOWNER=real`.

**`addDiscriminator`, the statement left under `EXPANDOWNER` (dump with `CLOSUREDIGEST=addDiscriminator`
`SVTRACE`, one thread, `EXPANDOWNER=real SAMBYUSE=leaf,shallow`, 12-11).** Statement 10, the `return` of the
builder chain: 85 vertices and 1,669 printed pairs in both orders, and one pair differs:

    usual:  existing ∈ §$$s[-2]   existing ∈? §kvs[-2]     $__rv4 ∈ §$$s[-2]   $__rv4 ∈? §kvs[-2]
    links:  existing ∈ §$$s[-2]   existing ∈? §$$s[-2]     $__rv4 ∈ §$$s[-2]   $__rv4 ∈? §kvs[-2]

`existing ← $__rv4` (the pattern variable of `obj.properties().get(...) instanceof JsonEnumSchema existing`).
With the links reversed `existing` has `∈` and `∈?` to a target of one printed name: two objects print
`§$$s[-2]`, and the tentative membership that `$__rv4` has in the map's `§kvs` reaches `existing` on another
object than the one it has on `$__rv4`. The groups form in another sequence in the two orders (the builder
chain's representative is `$__rv19` in one and `$__rv27` in the other, the descriptions merge under
`$__sv_$__rv21` or `$__sv_description1`), with the same members at the end. So this is the same kind as
`retrieveFromAll`, for a virtual field: which object stands for the entries of the map follows the order, and
two of them share a name (the family of section 31 and the `VFNAMECHECK` census). No verdict depends on it
here. Not traced further: which two fields they are, and where the second is made.

**Step 3: shared variables, proved (`lean/LinkAlgebra/Groups.lean`).** `q` sends a variable to its group, `r`
picks a member of each group, any member. On the members the raw edges hold an identity between any two
variables of one group; on the groups the raw edge between two groups is the join of the edges between their
members (which gives a group of two or more its self edge, what `SELFEDGES` adds).

- `exact`: the least closed state on the members, read at two variables, is the least closed state on the
  groups read at their groups. Computing on representatives and substituting loses nothing and adds nothing.
- `representative_free`: a closed state on the members has the same label at any members of the same two
  groups. Which member stands for the group cannot show.
- `least_of_stable`: what step 2 gives (a state the work can reach and no step changes) is such a least state.

Two hypotheses, beyond those of step 2:

1. **The identity passes what it is composed with, on either side** (`unitL`, `unitR`). True of `≡` in the
   engine's table (`Raise.idLabel_unitL`, `idLabel_unitR`). Not true of the assignment: `→ . x` gives less
   than `x` for `≺` (`≤`), the decorations, `←` and `≡?` (nothing), and `x . ←` the mirror of it. The graph
   holds a member under its representative by `member ← representative`; so the theorem speaks for reading a
   member off by substitution (`expandRepToMembers`), which is what the engine does, and not for composing
   along that edge, which would lose those natures.
2. **A filter does not tell two members of one group apart** (`compat`). The filters read the kind of a
   variable (a return variable, a constant marker), its type (the array dimensions of `sharesAtElementDepth`)
   and its path (`notOwnFieldPath`). They are asked about the representative; so the hypothesis comes to: what
   a filter and the expansion read of a representative is a function of the group's members, not of which
   member came first.

Hypothesis 2 is where the code does not meet the theorem today, and it names the two cases this section
found by measurement: the representative's declared type gave the owner of a field expanded from it
(`retrieveFromAll`; `EXPANDOWNER`), and in `addDiscriminator` the object that stands for a map's entries
follows the order in which the groups formed. Not examined: the representative's kind and type as the filters
read them (`$__sv_...` is a variable of its own; where its type comes from when the members' declared types
differ), which is the next thing to read.

The Lean project now covers, for `MONOTABLE=raise COMBOLABELS`: the table's laws, the order independence of
the fixpoint, the filters, the leaving out of `∩ ≤ ≥`, a form of the identity with exceptions that fits, and
the groups. Left to the code in each case: that it is the model.

**`REALFIELDKEEP=inherited` measured (Mac, 12-11; the last stage rerun at the commit of step 3).** The
declaration is kept exactly where the new owner inherits the field.

| | `inherited` | with `EXPANDOWNER=real` |
|---|---|---|
| link suite, production labels | `TestCanonicalVirtuals` "one hiding the other" (expects the copy) | the same |
| analyzer suite | passes | passes |
| langchain4j verdict lines against base | 9: the subclass constructors' `attributes` | 14: those and the 5 of `EmbeddingModel` |
| corpus stage, links reversed | 13 statements, 0 verdict lines, `fromMap` abandoned (as `EXPANDOWNER` alone) | not run |
| the same with `SAMBYUSE=leaf,shallow` | 5 statements, 4 verdict lines: `retrieveFromAll`, `$3.apply` are back | 2 statements (`extractAndParseJson`, `addDiscriminator`), 0 verdict lines, none abandoned |
| mirrors reversed, with `SAMBYUSE=leaf,shallow` | 0 | 0 |

The two do different work and neither replaces the other: `inherited` takes away the split downwards (the 9
corrections, none of the 16 lines of `toMap`), and leaves `retrieveFromAll` as it was, which is the case
upwards; `EXPANDOWNER=real` takes away the dependence on the representative. Together: 1 test whose
expectation follows the decision, 14 verdict lines read as corrections, and the corpus stage down to the known
`extractAndParseJson` and the one tentative pair of `addDiscriminator`.

**Decision 26 (Bart, 2026-12-11): the refinement of decision 25 is accepted.** A real field is its declaration
wherever the scope's declared type has it, by declaring or inheriting it; read through a type that does not
have it, it is that type's one field of the name. Built as the default: `CanonicalVirtuals.reowned` keeps the
declaration on an owner that inherits it, and `Graph.expandedField` gives a real field expanded from a
representative the owner of the member's type. Opt-outs: `REALFIELDKEEP=none` (`all`: the blunt form),
`EXPANDOWNER=none` (`all`: virtual fields too). `TestCanonicalVirtuals` follows: the two cases are two tests.

**Decision 27 (Bart, 2026-12-11): `SAMBYUSE=leaf,shallow` is the default.** A type with one abstract method is
a function at a call's return value and in the shallow summaries only where it is declared one.
`SAMBYUSE=none` restores the structural test everywhere. Not checked before the decision: the 38 verdict
lines of the Filter family that move the other way.

**The representative against the second hypothesis of the groups theorem (read in `SharedVariables`,
12-11).** A representative is a variable of its own (`$__sv_...`), so its kind is the same for every group.
Its type is a member's, fixed when the group is made, and the group's virtual fields follow it:

- at the making of a group from two variables: the type that comes first in a fixed order of types
  (`typeOrder`: the more specific first, then by its printed form), under `GROUPSFIRST=depth`, the default
  with `COMBOLABELS` (decision 21);
- at the merge of two groups: the group whose type comes first stays;
- **when a variable joins an existing group: the group's type stays, whatever the variable's type.** So the
  type is not the first of the members' types but depends on which two made the group: `{a, b}` joined by `c`
  has the type of `a` or `b`, `{c, a}` joined by `b` has that of `c` when `c`'s comes first.

That is a way for `addDiscriminator`'s pair to follow the order (the representative of the builder chain is
`$__rv19` in one order and `$__rv27` in the other); not shown to be the way. Experiment `GROUPTYPEMIN` (off):
a joining variable whose type comes first gets a representative of its own type and the group merges into it,
so that the type is the first of the members' types on every path. With the gate the shared-variable tests
that fail under `MONOTABLE=raise COMBOLABELS PATHCHECK=strict` are the three that fail without it. To measure:
the gated link suite, and the corpus stage.

The name of a representative (`$__sv_<the member it was made for>`, numbered when taken) also follows the
order; the digests and the dumps name a group by its members (`SVCANONDIGEST`), and nothing was found that
reads the name otherwise. Not searched for exhaustively.

==== Pre-merge check of decisions 26 and 27 (12-11)

Run at `8c0917f7f` on the Mac, one script: four module suites, langchain4j verdicts with the three rules against
`REALFIELDKEEP=none EXPANDOWNER=none SAMBYUSE=none`, the full ratchets.

* prepwork and link suites pass. Ratchet 2: 0 pairs off the fixpoint in all four runs. Ratchet 3: 0 statements differ
  (10 and 9 methods abandoned). Ratchet 4 (langchain4j): 0 verdict lines in both orders; 2 statements differ in the
  links order (`addDiscriminator`, `extractAndParseJson`), 0 in mirrors, nothing abandoned.
* run-analysis: `TestRewireInheritedPrivateField` asserted a copy of `Base.map` owned by `Sub`. Under decision 26 `Sub`
  inherits the field and the links name the declaration; the assertion is removed, the generation check stays.
* analyzer: `TestAbstractMethodLoopThroughCopy.defaultMode` (#224) fails: `Chrono.withZone`, `Limit.withZone` and
  `User.use` are modifying again. It passes with either `REALFIELDKEEP=none` or `EXPANDOWNER=none`. The closure of
  `Limit.withZone` prints the same in both arms. What differs is the summaries at the end: in the failing arm the
  abstract `Chrono.withZone` has `0:z*.§$→this*.§$`, and `Limit.withZone` has `0:z*.§$→this.base*.§$`; in the passing
  arms neither has a link from `z`. Nothing in the source stores `z` in the receiver: the link is the first guess for
  the undecided abstract method, carried by `getBase().withZone(z)` into `Limit`'s summary and from there back into
  the abstract method's. Under `REALFIELDKEEP=none` the summary of `Limit.withZone` prints
  `withZone.base.§m≡this.base.§m` twice, two fields of one name that are not equal. Reading, not shown: in the old
  arms the loop was broken because those copies did not join; with one declaration they do, and the first guess
  sustains itself. If so the defect is the pessimistic first guess of the analyzer's iteration (a fixpoint that is
  not the least one), not the field rule.
* 115 verdict lines differ on langchain4j, same 10,368 elements. About 35 stronger (`Filter` family to `@Immutable`
  and `@Independent`, `EmbeddingSearchRequest`), 22 gain `hc=true`, about 55 weaker (14
  `EmbeddingStoreRequestContext` constructor parameters, the corrections triaged before; `ListeningEmbeddingModel`;
  `DefaultRetrievalAugmentor` and its builder; `ContentRetriever.addListener`; web search), 3 lose `hc=true`
  (`ImageModel.edit`). The `rag` lines (about 30) and the `Filter` family are not checked one by one.

The #224 test, traced (12-11). In the first iteration the parameter `z` of `Limit.withZone` has
`0:z≈this.lower, 0:z.§$→this.base.§$` in the old arms and is decided `@Independent`; under the defaults it has
`0:z.§m≡this.base.§m` as well and is decided `@Dependent`. That link is the abstract method's shallow summary
(`z.§m≡this.§m`, its parameter not decided yet, so dependent) on the receiver `getBase()`; the old arms lost it. The
fold over the implementations then writes the abstract parameter `@Dependent`, which is what `Limit` read: the
default confirms itself, and independence is only ever raised. So the reading above holds for independence. Fixed
in the fold, where the same loop was broken before for a parameter that only occurs as the argument of a call into
the union (`AbstractMethodAnalyzerImpl.handsOnWithinFamily`): now also as the argument of a method that cannot be
overridden and itself only hands it on (`m.setZone(z)`), and in a comparison with `==` or `!=`. Gate
`NOPARAMFAMILYDEEP`. As the rule it extends, it does not look at what the union returns.

The `rag` and web-search lines of the 115 (about 30, weaker) are corrections. Their root is constructors of the
form `this.f = ensureNotNull(p, "p")` or `getOrDefault(p, ...)` where a method of the type modifies `f`
(`WebSearchTool`, `ListeningContentRetriever`, `WebSearchContentRetriever`, `DefaultRetrievalAugmentor`): the old
arm had the parameter `@Independent` and unmodified, losing the link through the pass-through method; now it is
`@Dependent` and modified, and the builders' `build()` and `ContentRetriever.addListener`, which pass an object to
such a parameter, follow. Which of the three rules restores the link is not determined. The `Filter` family is
still not checked.

==== The corpus stage on Guava (12-11)

`RATCHET_CORPUS=TestGuava RATCHET_CORPUS_XMX=12G RATCHET_CORPUS_ONLY=1`, at `c2b296523` (the three rules are
defaults), laser3, one thread: about 31 minutes an order, 95 minutes in all, 8.9 GB. 99,977 statements compared,
73,189 verdict lines in each order, 3 methods abandoned in each (`LinkedListMultimap.addNode`,
`AbstractNetworkTest.validateNetwork`, `ImmutableNetwork.connectionsOf`).

* links against usual: 1,066 statements differ (1.07%), 64 verdict lines. The lines seen are eventual labels
  (`eventuallyUnmod`, `eventuallyNonMod` gaining `range`) on `ContiguousSet.intersection`,
  `ImmutableSortedSet.headSetImpl`, `subSetImpl`; the 64 are not all read.
* mirrors against usual: 155 statements differ, 0 verdict lines.
* Most statements are in test methods (`ImmutableRangeSetTest.testSubRangeSet` 26 and 23, `MapsTest`,
  `InetAddressesTest`, `ImmutableTableTest`).

langchain4j has 2 statements in 12,518 and no verdict line; Guava is the corpus where the order of a statement's
edges still shows. Not triaged.

Guava's 64 verdict lines, by place: `ContiguousSet`, `RegularContiguousSet`, `ImmutableSortedSet` 33;
`LinkedListMultimap` and its `Node` 13 (`addNode` is abandoned); modification and independence as well as
eventual labels.

The fold rule (`NOPARAMFAMILYDEEP`) checked at `6e46ac7a9` (Mac): analyzer and run-analysis suites pass;
langchain4j verdicts with the rule against without, 0 lines.

**Decision 27 checked (2026-12-11, measured on `ws/maddi-null` at `27e3e3fae`, before decision 27 was merged:
there `SAMBYUSE` was still off by default, so both settings were given explicitly).** Decision 27 left the verdict lines of the
`Filter` family that move towards independence unchecked. langchain4j (`TestLangchain4jCollections`, one thread,
`FPDUMP` with parameters), `SAMBYUSE=none` against `SAMBYUSE=leaf,shallow`: 107 of 10,368 lines differ.

- 38 move towards independence, and each is correct against the sources:
  - `Filter`, `And`, `Or`, `Not`: `@FinalFields` → `@Immutable(hc=true)`. No lambda implements `Filter` in
    the repository. Its twelve implementations in core hold only final fields of type `String`, `Object`,
    `Comparable`, or an unmodifiable copy of a collection (`IsIn`, `IsNotIn`).
  - `Filter.test(Object):0:object`, and the same parameter of `And`, `Or`, `Not`: `@Dependent` → `@Independent`.
    No implementation of `test` keeps its argument.
  - `And.left`/`right`, `Or.left`/`right`, `Not.expression`, `EmbeddingSearchRequest.filter` (and its
    builder), `RemoveAllFilter.filter`, with their accessors: `@Dependent` → `@Independent(hc=true)`. Each holds
    a `Filter`, which is now immutable with hidden content.
  - `ImageModel.generate(String,int)` and both `edit`: `@Independent(hc=true)` → `@Independent`. Their bodies
    only throw, so they return nothing.
  - `EmbeddingStoreContentRetriever`'s builder lambda `$2.apply`: `@Dependent` → `@Independent(hc=true)`. It
    returns a `Filter`.
  - The rest are fields and types of langchain4j's own tests that hold a `Filter`.
- 69 move towards dependence or modification, as with `leaf` alone in section 38: fields and parameters of
  one-method interface types (`EmbeddingModel`, `ContentRetriever`, `WebSearchEngine`, `QueryRouter`,
  `Comparable`) assigned through `ensureNotNull`. Nine of them are `Filter`-family lines in this direction, for
  example `IsGreaterThan(String,Comparable):1:comparisonValue` going from `@Independent` to
  `@Independent(hc=true)`: the value is stored, so this is right. One was checked against the code:
  - `EmbeddingModel.addListener` now reads as modifying. It wraps `this` in a `ListeningEmbeddingModel`, whose
    `delegate` field is modified through `delegate.embed(..)`.
  - That follows the rule that an object stored in a field that gets modified is itself modified.
  - The other 68 were not checked line by line.

Also seen: with decision 27, the one-method `SessionIf` of `TestModifiedThroughSelfReturningGetter` (#218,
bug F) passes. With `none` or `shallow` it fails: `viaInterface` is U in both modes. With `leaf` or `all` it
passes. The test's `SessionIf` has a second method, as jetty's (it extends `HttpSession`); with decision 27 in, the
one-method form of #218 passes as well.

Guava again at `8c4aa37c9`, usual (laser1) and links (laser3) with the digests kept. The same counts: 99,977
statements compared, 1,066 differ, in 344 methods; 122 of those are not test methods (206 statements). 61 verdict
lines (the usual order against the first run's: 3 lines, so a run is not exactly repeatable across machines or
commits; not looked into). `PASSJOINTRACE`: 0 lines in either order, so no join of two identities with
exceptions on Guava either.

Reading of the verdict lines: about 45 follow from one root, `RegularContiguousSet.range` and the parameter
`range` of `ContiguousSet.create` modified in the links order and not in the usual one. `Range` is immutable
and nothing writes it there, so the usual order is right. `ContiguousSet.create` has 5 statements that differ
(5, 5.1.0 to 5.1.2, 6). The `Multimap.put` lines are behind `LinkedListMultimap.addNode`, abandoned in every
order. `CLOSUREDIGEST` now takes several method parts separated by `;` and names the method of each dump
(`CLOSUREMETHOD`).

Six Guava methods dumped in both orders (`d3f70d466`; usual on the Mac, links on laser3), the last closure of each
statement compared. Three kinds of difference, by example:

. The representative's type. `TypeToken.isSubtypeOfParameterizedType`, statement 0
  (`Class<?> matchedClass = of(supertype).getRawType()`): one group `{matchedClass, $__rv0}` in both orders; its
  virtual field is `§$` in the usual order and `§t` in the links order. The two members have different types
  (`Class<?>` and the call's `Class<? super T>`), and the representative has one or the other. The same in
  `SortedIterables.comparator` (`§$` against `§t`). Equal numbers of pairs on both sides in every such statement.
  This is hypothesis 2 of the groups theorem failing, as read in the code before; `GROUPTYPEMIN` is its experiment.
. A discriminator on a virtual field. `ContiguousSet.create`, from statement 5 on:
  `$__SV{INSTANCE}.§c‹com.google.common.collect.Cut›` in the usual order, `$__SV{INSTANCE}.§c` in the links order;
  again equal numbers. Two fields `§c` on one owner are told apart in one order and not in the other. Not traced.
. A representative without members. `Stats.meanOf`, statement 2: the links order has a third representative
  (`$__sv_mean1`, canonical name `$__SV{}`: no member) with its own pairs (`≡? $__SV{NaN}`, `≡? mean`,
  `∈ 0:values`); the usual order has two groups and 20 pairs, the links order 26. A difference in content, not in
  names. Not traced.

Not yet connected to the verdict lines: whether the false modification of `range` comes from the second kind.

`GROUPTYPEMIN` on Guava (`85055dcc0`, usual on the Mac, links on laser3):

[cols="3,1,1"]
|===
| | off | `GROUPTYPEMIN`
| statements that differ, links against usual | 1,066 | 707
| methods with such a statement (not tests) | 344 (122) | 227 (78)
| verdict lines that differ | 61 | 26
| methods abandoned, usual / links | 3 / 2 | 4 / 2
|===

The whole `ContiguousSet` / `RegularContiguousSet` / `ImmutableSortedSet` cluster is gone: the false modification
of `range` came from the representative's type, not from the discriminator on `§c` as guessed. Of the 26 lines
left, 18 are the `LinkedListMultimap` family behind the abandoned `addNode`; the others are
`FreshValueGenerator` (2), `ServiceManagerState.transitionService`, `TimeoutsToUse`, `NullPointerTester.Visibility`,
`MathTesting`. The usual order abandons one more method with the gate (`ImmutableRangeSetTest.testSubRangeSet`).

The third kind reduced (`TestLoopLocalEdgeOrder`, `7c2d12f4e`). In the `else` branch of the loop body the groups
of `mean` and `value` merge. `planJoin` keeps a member whose representative is the same object at the end of
every alternative. In the usual order the merge left `$__sv_value`, which the other branch has too, so `value`
and `values[index]` were kept and `mean`, `values[0]` evicted; in the links order the survivor was a
representative made in that branch (`$__sv_mean1`) and all four were evicted. Experiment `MERGEOLDEST` (off): of
two groups of one type the one made first stays. The three orders then give the same closure dump (103 lines;
143, 205, 143 without). Whether that closure has every link it should is not checked. The join by members
instead of by representative (the meet of the alternatives' partitions) would not depend on a survivor at all;
not built.

==== Decision 26 and the nullability pass (12-11)

Reported by the nullability thread: `TestJavaToKotlinGuavaNullability` fails under the defaults (491 class files
against 494, 7 Kotlin type errors against 1) and passes with `REALFIELDKEEP=none`; the other two rules make no
difference. 31 translated files differ, all of one shape: a getter over a lazily initialised nullable field
(`ImmutableMap.keySet()`, the multisets' `entrySet()`, the tables' `rowKeySet()`), and callers or overrides
that return its result, now nullable.

Reduced in `TestLazyGetterThroughSubtype` (disabled, `fc7e89edc`). The nullability graph takes a real field reference
of a link as the node of its `FieldInfo`, and a call result's link `rv ← receiver.keys` as a source. With
`NULLWHY`: under the defaults `viaSub()` and `read()` are reached by `<- a.b.M.keys <- default value`; with
`REALFIELDKEEP=none` they are not, while the getter they return is reached in both arms. So the old result held
because the copy owned by the subtype was another node than the declaration, as with the #224 test. Proposed
to the nullability thread, not built: a call result of a method whose every return is known non-null takes no
source from its links to fields, as an argument already does (#88). Bart (12-11): no hurry to get the ratchet
green; the default stays.

==== MERGEOLDEST and both experiments on Guava; the suites and ratchets with both (12-11)

Guava, links against usual (statements that differ / methods, of which not tests / verdict lines / methods
abandoned in usual, links). The arms of a pair ran on different machines, and the "off" row comes from runs that
carried `PASSJOINTRACE`, in which 4,369 types end undecided (not so in any experiment run); a baseline without
that gate is running, so the "off" row and the count of 0 joins on Guava are not to be relied on yet.

|===
| gates | statements | methods | verdict lines | abandoned
| off (with `PASSJOINTRACE`) | 1,066 | 344 (122) | 61 | 3, 2
| `GROUPTYPEMIN` | 707 | 227 (78) | 26 | 4, 2
| `MERGEOLDEST` | 747 | 257 (90) | 37 | 2, 2
| both | 424 | 142 (46) | 5 | 2, 2
|===

With both, the remaining verdict lines are two in `FreshValueGenerator`, one each in `TimeoutsToUse` and
`NullPointerTester.Visibility`, and one in `collect`; `LinkedListMultimap.addNode` is no longer abandoned.

With both gates on, at `e4a682926`: langchain4j verdicts against the gates off, 0 lines. Ratchet 2, 0 pairs off
the fixpoint in the four runs; ratchet 3, 0 statements differ (10 and 9 methods abandoned, as without); ratchet 4,
0 verdict lines in both orders, and in links one statement differs, `addDiscriminator` (without the gates also
`extractAndParseJson`). The run-analysis suite passes. The link suite has two failures, both in
`TestReassignedLocalFaces` and both from `GROUPTYPEMIN` alone (the class passes with `MERGEOLDEST` alone): not
looked at yet, and the reason `GROUPTYPEMIN` cannot be a default as it is.

The analyzer suite has three failures that are not the experiments': `TestAbstractMethodLoopThroughCopy.defaultMode`
and `TestTolerance` #68 and #93 fail without any gate since the merge of the #218 commits. They pass at `a4f20365e`
and fail at `30e3d5fe0` (constructor arguments modified at `new` and `super(..)`), which holds none of this
note's changes. `NOCONSTRUCTORARGUMENTS=1` restores the first; the two `TestTolerance` tests stay red with it and
with `NOSUPERARGUMENTS=1`. Reported to the planning thread.

`TestReassignedLocalFaces` under `GROUPTYPEMIN`, looked at: no expected link is missing, and the summaries carry
more. `ofThenConstruct` gains `element∈1:other`; `switchReturns` gains `element→0:elements[0]`, `element∈0:elements`,
`element∈1:other` and `array∋element`. The first three follow from links both arms have (`element←1:other[0]` with
`other[0]∈other`; the test's own comment names `switchReturns.element → 0:elements[0]` as the composition of the
cases), so there the gate closes a gap of the default rather than adding something false. `array∋element` is of
the same kind as the expected `array[0]→element` (the two alternatives' fields related through the shared
parameters); not judged. If the gate becomes the default these two expectations change.

==== The Guava baseline without diagnostics; a member's edges at re-keying (12-11)

The baseline run again without `PASSJOINTRACE`, both orders at the same sources (the links arm one commit
later, notes and a disabled test only), both on the Mac: no type ends undecided, 1,066 statements differ in 344
methods (122 not tests), 59 verdict lines, 3 and 2 methods abandoned. So the "off" row of the table above stands
(61 lines there). Against this usual arm the usual arms of the experiments differ in 6 (`GROUPTYPEMIN`), 21
(`MERGEOLDEST`) and 26 (both) verdict lines. Why the earlier usual arm had 4,369 undecided types is not found
(it carried the diagnostic and was at the sources before the merge of that afternoon).

Found through CodeLaser/maddi-mod#228, and a candidate cause of order dependence not measured yet:
`Graph.transformToSharedVariable` (the path without `COMBOLABELS`) read a joining variable's edges through the
engine's view after removing its vertices. An edge between two of the removed vertices was gone by then, the
owner and its own face first of all (`$__c0 ≻ $__c0.§es`): the representative kept the face without its spine.
Whether the spine was there afterwards depended on whether a later edge added it again (`addField`), so on what
came after the group formed. The edges are now copied before the removal (gate `NOREKEYCOPY`). To do: Guava in
both orders with the copy, against the baseline above.

==== The re-keying copy does not touch the gated runs; #234 and #238 (12-12)

The Guava run in both orders with the copy (maddi-mod `95dc3e70a`, both on the Mac, no undecided type): 1,066
statements differ in 344 methods, 59 verdict lines, 3 and 2 methods abandoned: the baseline's numbers, and the
same statements (1,071 keys with the abandoned methods' included, all 1,071 common to both pairs of runs). The
reason is in the code, and the "candidate cause" of the previous subsection is withdrawn: with `COMBOLABELS` a
join renames the vertices (`engine.renameVertices`) and returns before the removal, so the copy is only on the
default path. The ratchets and the Guava runs all carry `COMBOLABELS`. (The usual arm differs from the
baseline's usual arm in 1,839 statements; the sources between them differ by the merge of devel and by #234,
not only by the copy, so that number says nothing about the copy.)

On the default path the copy changes results. Six test expectations had pinned the loss and gain links that
follow from the restored edge: summaries that now carry their statement's links (`TestSupplier`,
`TestRecursiveMethodSummary`, `TestRecursiveResult`), the closure of `TestSimpleSharedVariable` at statement 4,
which now has `$__sv_return method ≻ $__sv_return method.§es` as statement 3 has `copy ≻ copy.§es`, and
`s.r.function≺s.r` in `TestModificationFunctional` (true, and says nothing: a field of its owner). On
langchain4j-core, copy on against off: 3 verdict lines, the `listeners` parameter of three `addListeners`
default methods, `@Independent(hc=true)` to `@Independent`. The source agrees (no branch stores the parameter
in `this`). In a reduction the parameter goes from `@Dependent` to `@Independent`, and two variants that store
it in the receiver through a pattern variable stay `@Dependent` in both arms. Seen, not explained: with the
copy the groups of the fields form (`$__sv_listeners`, `$__sv_delegate`), without it they do not, and the
summary then has `0:listeners.§es∩Λthis` where it had `0:listeners.§es⊇this.listeners.§es`.

CodeLaser/maddi-mod#234, the rule: a container that a call modifies in its content modifies what was put into
it. An array has no hidden content (its elements are accessible), so "deep only" never holds for it; there the
rule asks for a call of a method with a body, or of a variable-arity method, and a slot write in the current
method does not count. An element of an immutable type is cut. An array initializer links each slot whose
value is not a constant as an element (`dv ∈ c`). Both writers carry the rule: `containedElements` in
`WriteLinksAndModification`, and in the reachability pass a `Content` node per parameter, reached from a
deep-only edge and leading to the co-elements of the argument (`handleCallSite`). #238 is the walk's side of
the same thing: `project` goes from a slot or an element of an array to what was put into the array. Gates
`NOCONTAINEDELEMENTMOD`, `NOINITIALIZERELEMENT`, `NOARRAYSLOTELEMENT`. Known imprecision: a library method
taking an array is covered only when it is variable-arity; `viaFill` in `TestContainerArgumentElements` is
marked modified though the filled value replaces the elements.

Suites at `0e8b36cd9`: link 639 tests, analyzer 984, failing only the six tests devel fails itself.

==== Decision 28: `GROUPTYPEMIN` and `MERGEOLDEST` are the default (Bart, 2026-12-12)

"make them the default". Gates to go back: `NOGROUPTYPEMIN`, `NOMERGEOLDEST`. On what it was decided: Guava,
order of a statement's edges, 1,066 statements and 59 verdict lines without them against 424 and 5 with both
(the copy at re-keying does not act under `COMBOLABELS`, so those runs stand); 26 verdict lines change in the
usual order; the ratchets hold and langchain4j's verdicts are unchanged with both on. In the suites two
expectations of `TestReassignedLocalFaces` gain four links, all following from links that were there
(`array∋element` from `array[0]→element` and `array[0]∈array`, which the earlier subsection left unjudged).

==== Guava after decision 28: two artefacts of the digest, one root in the summary (12-12)

With both defaults (usual order on the Mac, links order on laser3, so not one machine): 424 statements differ
in 142 methods, 4 verdict lines, no undecided type, 2 methods abandoned in each order.

`RAWDIGEST=1` adds a hash of a statement's raw edges to its digest line. It separates less than hoped: it
differs on 7,951 statements whose closures agree, because the groups' names in it are not canonical. What it
gave: 17 statements in 6 methods with equal raw edges and unequal closures. None of them is a difference of the
engine. The digest wrote a dependent variable by its simple name, which is made from its array's simple name
when the variable is created; two names of one virtual field (`§$vs`, `§e$s` for `x.§<$$>s`) are one vertex,
the stored object is the one that arrived first, and so the line followed the order. The digest now prints
through `LinkGraph.canonicalVertexPrinter` (a slice by its array as the vertex has it, the first member of a
group likewise). The same for `this`: `super.cacheEntry` and `this.cacheEntry` are one vertex (the name is the
type's and `.this`), printed two ways (`MapRetrievalCache.get`). After the first correction 400 statements in
137 methods differ; the second is not measured alone. Not checked: the stored vertex still carries the type of
the field that arrived first; equal closures on these statements say that it did not matter there.

A root, in the reconstruction of a summary from a group's records (`SharedVariables.assignmentEdgeStream`).
A member that is no part of the primary is keyed onto a field of the primary that was assigned from a face it
belongs to (`derivedFaceKeyed`), and the first match was taken, in the order in which the members joined.
Guava's `LinearTransformation`: `new RegularLinearTransformation(0.0, x, this)` gives `rv.yIntercept ← this.x`
and `rv.inverse ← this`. When the first came first, `this.x` was keyed `rv.yIntercept`, itself, and gave no
link; when the second came first it was keyed `rv.inverse.x` and gave `rv.inverse.x → rv.yIntercept`. The
caller, the lazy getter `inverse()`, then had 38 pairs against 36. Every spelling is emitted now (gate
`FIRSTDERIVEDFACE` to go back): one more member gives one more spelling and takes none away.
`TestDerivedFaceSpellings` is the reduction; it needs the analyzer, a link test of one class did not show it.
To measure: langchain4j with the gate against without, and Guava in both orders.

Still open from the dumps of this round: `TreeMultiset.AvlNode.rebalance` and `deleteMe` (the groups of `left`
and `right` differ already at the first statement), `ImmutableSortedMap.fromEntries`, `ImmutableBiMap.copyOf`.

==== One slot, one group: the partition is not closed, and three ways to close it (12-12)

The second root of Guava's order dependence (`TreeMultiset.AvlNode.rebalance`, reduced to one class of 40 lines
with `rotateLeft`, `rotateRight` and `rebalance`; 72 pairs against 48 at the method's end). A rotation's summary
has `rv.left ← this` and `rv ← this.right`, and `this.right.left` is in a group already. When the second comes
first, `rv.left` is found as a spelling of `this.right.left` (`groupOfWithSiblingSpelling`) and `this` joins that
group. When the first comes first, `rv.left` and `this` make a group of their own, and the later `rv ≡ this.right`
leaves two spellings of one slot in two groups. The rule "one runtime slot is one group" is applied when a face
without a group is looked up, not when its scope joins a group afterwards: the partition is not closed under
`a ≡ b gives a.f ≡ b.f`, and the order decides which part of the closure a statement gets.

Tried, all behind the gate `SLOTCONGRUENCE`, off by default (Bart, 12-12: restrict the variables that take part
first; if that does not solve nearly everything, one spelling per slot):

[cols="3,1"]
|===
|on the reduction, lines that differ between the usual and the links order |

|no gate |8
|`members`: after a join, merge the groups of two spellings of a face of the group's members |5 statements, the last closure equal
|the same with the representative as one more spelling |worse
|`members`, faces of primitive and immutable types left out, at most one self-typed field on a path |8
|`canon`, value faces left out |2
|`canon` with `SLOTVALUES=1` |0
|===

Leaving the value faces out does not help: they are grouped all the same, so outside the rule they keep following
the order. The depth bound has no clean definition: a face spelled through a representative (`$__sv_right.right`)
looks shallow and denotes a deep slot. What defeated `members` is that members themselves are spelled through
representatives, and a representative changes with every merge.

`canon`, one spelling per slot. The key of a member is its group's representative; the key of a face is the face
with its scope replaced by the scope's key, or the representative of the group that has a member of that
spelling. Three places use it: the lookup of a face (in place of the sibling lookup), the merge of two groups
that have a member of one key (no record: nothing was assigned), and `translateForward`, so that a vertex is
made under its key. The members keep their own spellings, which the records and the reconstruction read. The
index is rebuilt at every change of membership: no timing means anything yet.

Measured with `canon` and `SLOTVALUES=1` (maddi-mod 8a66ab43b):

* link suite: 5 tests fail (`TestExportCollapse.on`, `TestSummaryObjectCreationFaces`, `TestRecursiveCaseOne`,
  `TestStaticValuesRecord` twice), each by one to a few links. Two spellings of one slot are one vertex now, and
  what was an edge between them (`r.variables~b.variables`) is a loop that the extraction does not print; the
  `←` between them, from the record, stays. `TestRecursiveCaseOne` loses `leaf2.kids≡0:n.kids` and gains
  `leaf2.kids≤0:n`: not explained. The analyzer suite passes.
* langchain4j, both orders on one machine: 1,443 of 12,518 statements change against the default, in 279
  methods; no verdict line changes. The default has no statement that differs by order; `canon` has 13, in two
  methods (`OutputGuardrailExecutor.execute` from statement 6, one vertex less in one order;
  `BatchResponseTest.results_should...`). So the mode is not yet order-independent itself. Not explained.
  The time is the same (7 minutes).
* the reduction: the tree folds into one group, as it must. `rotateLeft` gains links that hold and were missing
  (`rv.left.right ← this.right`). `rebalance` gains `←` between the count fields of different nodes: could-be
  facts written as assignments, from an identity (`rv ≡ this.right`) that held before the call and not after.
  This is the stale identity that a full closure spreads; how many consumers read `←` as definite is not
  established.

The third corpus (Bart, 12-12: fernflower, then vavr). Fernflower, default engine, both orders on one machine: 95
of 19,581 statements differ, in 12 methods, no verdict line (`EcjStringRecognizer.recognize` 23,
`SwitchOnReferenceCandidate.remapWithPatterns` 19, `IdeaNotNullHelper.removeReturnCheck` 15,
`ConstExprent.toJava` 14, `TryHelper.collapseTry` 8). None looked at. `TestVavr` is new.

=== One spelling per slot, measured on the corpora; and one marker for two objects (12-12, later)

The 13 statements of langchain4j that differed by order under `canon` were the experiment's own: the map from a
merged representative to its successor was not part of what a branch's alternatives save and restore, and the
slots were not closed again after the join. With both repaired (maddi-mod 421757107): langchain4j, both orders
on one machine, 0 of 12,518 statements differ and no verdict line. The five link tests fail as before, all by
the loop that an edge between two spellings of one slot becomes (`TestRecursiveCaseOne` too).

Guava, `canon` with `SLOTVALUES=1`, both orders on one machine (421757107), against the default at a329fb790:

[cols="3,1,1"]
|===
| |default |`canon`

|statements that differ by order |391 |77
|methods |132 |39
|verdict lines that differ by order |5 |4
|methods abandoned |2 |0
|minutes for one order (other jobs ran: no timing) |56 |51
|===

Against the default, 7,819 of 100,119 statements change, in 1,814 methods, and 8 verdict lines: four are the
ones that follow the order in the mode itself (`FreshValueGenerator.generate` and `generateFresh`,
`NullPointerTester.Visibility.getStaticMethods`, `GeneratedMonitorTest.TimeoutsToUse.<init>`), the others are
`CacheBuilder.CACHE_STATS_COUNTER` (unmodified to modified), `CacheBuilder.from` twice (dependent to
independent), `ImmutableListMultimap.invert` and `ImmutableSetMultimap.invert` (to dependent),
`SubtypeTester.getSubtype` and `getSupertype`, `TypeTokenTest.$265.run`. None looked at. What still follows the
order: `StandardMutableNetwork.addEdge` 6, `StandardMutableValueGraph.putEdgeValue` 4, `RegularContiguousSet`,
`ImmutableBiMap.copyOf` 2, `CartesianList.create`, and the tests of `TypeToken.getSubtype`.

Vavr, default engine, both orders on one machine (8a66ab43b): 270 of 32,620 statements differ, in 149 methods, 81
of them not tests (most by one statement: `Array.ofAll`, `Array.range...`, `LinkedHashMap.ofEntries`); no verdict
line, nothing undecided. Two test methods are abandoned in both orders (`VectorPropertyTest.shouldBehaveLikeArray`,
`shouldCreateAndGet`) and account for 54 of the 270. 49 minutes an order, 7.2 GB.

The census of definite links. langchain4j, usual order, every statement's closure at its last visit, the lines
with `←` or `≡` in the label, the names of groups unwrapped: the default has 55,246, `canon` 52,506 (fewer
vertices), and 378 of `canon`'s are not in the default, in 26 methods (5 not tests:
`JsonSchemaElementJsonUtils.fromMap`, `ToolSpecificationJsonUtils.fromJson`, `OutputGuardrailExecutor.execute`,
`InputGuardrailRequest.rewriteUserMessage`, `DefaultContentInjector.inject`). Some hold and were missing
(`rewriteUserMessage.attributes.§m ← this.userMessage.attributes.§m`). The largest block, 130 lines in
`EmbeddingStoreWithFilteringIT.should_filter_by_metadata` and its twin, is false:

    for (Metadata a : as) { TextSegment sa = TextSegment.from("matching", a); segments.add(sa); }
    for (Metadata b : bs) { TextSegment sb = TextSegment.from("not matching", b); segments.add(sb); }

gives `b ← a`. The mode only draws the conclusion. The premise is the default engine's: `from` returns
`new TextSegment(..)`, its summary is `from ← oc:9-49`, and both calls are assigned from that one marker, so `sa`
and `sb` are one group, one vertex for two objects (in the default the group has `text ← "matching"` and
`text ← "not matching"` both). With one slot one group, `sa.metadata` and `sb.metadata` are one slot, and `a`
and `b` are merged. So a wrong group, which costs the default a few could-be links, costs the mode a definite
one; the groups have to be right before the slots are closed.

`CALLSITEOC` (opt-in; the commit after 421757107): at a call, a creation marker of the callee's summary is replaced
by a marker of the call: the position of the `new` stays, the call's return variable and the calling method are
added. A marker that went through a call before keeps its position and takes the new call in place of the old
one, so that a recursive method's summary does not grow; the price is that two objects of one `new` that reach
a method through one call are one marker again. Return values only; the markers that a callee stores in its
receiver or its arguments are not done. On the reduction the two calls are two groups, the closures with and
without `canon` are the same, and `b ← a` is gone.

`CALLSITEOC` measured (maddi-mod ececef889; suites, then langchain4j, all on one machine):

* link suite: 2 tests fail, `TestObjectCreationOrigin.off` and `TestSummaryObjectCreationFaces`, which print
  markers. The analyzer suite passes.
* against the default: 3,576 of 12,518 statements change, in 767 methods, and 34 verdict lines, all from
  modified to unmodified (19 parameters, 12 methods, 3 fields; `ToolSpecification.Builder.build`,
  `JsonSchemaElementJsonUtils.toMap` and its family). None checked for being right.
* by order, without `canon`: 47 statements differ in 15 methods, and 19 verdict lines; the default has none of
  either. All in the mutually recursive `JsonSchemaElementJsonUtils.toMap` / `objectSchemaToMap` /
  `arraySchemaToMap` / `anyOfSchemaToMap` and their callers: in one order they come out unmodified, in the other
  modified. Explained afterwards: `toMap` is abandoned at the work ceiling in the links order and not in the
  usual one. Its last statement has 20,947 facts in the default and 32,946 with the gate (28,158 with `canon`
  on top, where it passes in both orders): more markers, more vertices. Every other difference follows from its
  summary. So it is the ceiling, as in section 38, and no defect of the markers' names. A reduction of the
  family (five returns, three of them calls of one factory, two recursive) is the same in both orders.
  `toMap` only reads its argument: unmodified is the right verdict, and the default's modified was the price of
  the one marker.
* with `canon` on top: no statement and no verdict line differs by order, and the verdicts are those of
  `CALLSITEOC` alone in the usual order. Against `CALLSITEOC` alone 1,359 statements change in 259 methods.
* the census again, `canon` against no `canon`, both with `CALLSITEOC`: 219 definite lines only with the mode, in
  17 methods (378 in 26 without the gate). The two `EmbeddingStoreWithFilteringIT` methods are gone from the
  list. What stays: `JsonSchemaElementJsonUtils.fromMap` 58, `ToolSpecificationJsonUtils.fromJson` 32, the two
  `...ChatModelListenerIT.should_listen_request_and_response` 29 and 25 (`$__rv23.stopSequences.§es ←
  $__rv9.stopSequences.§es`), `OutputGuardrailExecutor.execute` 26. Not looked at one by one.

Where this leaves the three ways. Leaving faces out and bounding the depth solve nothing. One spelling per slot
removes the order from langchain4j and four fifths of it from Guava, abandons no method, and costs no time that
shows; it loses the links that become loops, and it makes definite facts out of every wrong group. The wrong
groups found so far come from one marker standing for several objects. So the order of work is: the groups
(per-call markers, done properly: stored markers too, and the recursion), then the slots, then the loops.

`CALLSITEOC`, second step (maddi-mod 90b6b16a8): one tag for a call (`$__c<n>`, from the method's counter), used
for its return value and for the markers it stores in its receiver. The links between two arguments are not
done.

The links `canon` loses in the suite, looked at one by one (12-12, evening). `TestRecursiveCaseOne`, `leaf2`:
in the default the slot `n.kids` has three vertices (`$__sv_kids`, and the field `kids` of the two
representatives of the return variable's groups), with `←`, `≡` and `≤` between them; in `canon` it has one.

* `leaf2.kids.§es ← 0:n.kids.§es` was lost because the mirrors of `leaf2 ← 0:n` walk the vertices under the
  return's representative, and there are none any more: the field is a member of another group, and its faces
  hang under that group's representative. Repaired inside the gate (`Graph.mirrorsOf`, the commit after
  90b6b16a8): the parts of a member field's representative are mirrored as the field is.
* `leaf2.kids ≡ 0:n.kids`, `≤`, and the same on `.§es`, stay lost: labels between two spellings of one vertex,
  beside a `←` that says more. The same for `r.variables ~ b.variables` in `TestStaticValuesRecord`. These are
  expectations to change, not links to bring back.
* gained, and wrong: `leaf2.kids.§es ≥ 0:n.kids`, from `$__sv_kids.§es ≥ $__sv_kids` in the closure: a list in
  its own elements. The return variable's group holds `n` (from `return n`) and `k` (from `return leaf2(k)`,
  whose summary is `leaf2 ← 0:n`), so `n` and `k` are one group, a node and its child, and with one slot one
  group `n.kids` and `k.kids` are one slot. This is the second kind of wrong group, the row of returns of
  section 38 (`RVPLAIN` did not solve it), and `canon` makes it definite as it does the first kind.

So two kinds of group say "one object" of several: one marker for the objects of several calls (`CALLSITEOC`),
and the return variable's group over the values of several returns. Both must go before one slot one group
can be adopted.

Guava with `CALLSITEOC` (12-12 night; one run each, none repeated).

`CALLSITEOC=1` alone, usual order only (maddi-mod 9003b83e8, one laser): 0 undecided, 2 methods abandoned
(`AbstractNetworkTest.validateNetwork`, `MediaTypeTest.testEquals`; the default abandons `validateNetwork` and
`ImmutableNetwork.connectionsOf`), 56 minutes as the default. 30 verdict lines change against the default, 24 of
them to unmodified or non-modifying; two go the other way (the field `PredicatesTest.FALSE`, and
`MediaTypeTest.testEquals`, the newly abandoned method). None checked one by one. The statement digests cannot
be compared with the default's: the marker names are in the hash.

`CALLSITEOC=1 SLOTCONGRUENCE=canon SLOTVALUES=1`, both orders (maddi-mod 90b6b16a8, so without the mirror
repair; the Mac, so the 72 and 73 minutes say nothing against the lasers' 51 to 56):

| | default | `canon` | `CALLSITEOC` + `canon` |
|---|---|---|---|
| statements that differ by order | 391 | 77 | 181 |
| methods | 132 | 39 | 78 (25 outside the tests) |
| verdict lines by order | 5 | 4 | 3 |
| abandoned | 2 | 0 | 0 |
| undecided | 0 | 0 | 0 |

So on Guava the per-call markers do not reduce what depends on the order under `canon`; the count goes up.
166 of the 181 differ in the number of vertices or facts, so it is content, not marker names. The three verdict
lines are three of `canon`'s four (`FreshValueGenerator.generate`, `generateFresh`,
`GeneratedMonitorTest.TimeoutsToUse.<init>`). Against `CALLSITEOC` alone 6 verdict lines change, against the
default 36.

Where the 181 are: `ImmutableBiMap` 84 statements in 45 methods (`of` in ten arities, `copyOf`, `ofEntries`,
`Builder.build*`, `RegularImmutableBiMap.fromEntries`, and their tests), `Lists.cartesianProduct` /
`CartesianList.create` 28 in 11, `PreconditionsTest` 22 in 4, the `MapsTest.testAsConverter_*` 21 in 6,
`StandardMutableNetwork.addEdge` and `StandardMutableValueGraph.putEdgeValue` 11 in 3, others 15 in 9. Only 12
methods are shared with `canon`'s 39: `canon`'s `TypeToken.getSubtype` tests and the `ImmutableMultimap.copyOf`
family no longer depend on the order, and `ImmutableBiMap.copyOf` and `CartesianList.create`, which did under
`canon` alone with 2 and 1 statements, now carry their callers along. Not established: that the callers differ
only because a per-call marker brings the callee's order-dependent content to them, where the shared marker
did not; and what makes those two roots depend on the order in the first place.

The roots of those 181 (12-13, morning; a second run of the same arm at d374b5de5, with the mirror repair, gives
181 in 78 again). The 25 methods outside the tests are 9 that depend on the order in the default and under
`canon` alone as well (`ImmutableBiMap.copyOf` twice, `CartesianList.create`, `ArrayTable.create`,
`RegularContiguousSet.size` and `indexOf`, `Sets.UnmodifiableNavigableSet.descendingSet`,
`StandardMutableNetwork.addEdge`, `StandardMutableValueGraph.putEdgeValue`), and 16 that do in this arm only:
the other `ImmutableBiMap` factories and builders, and `Lists.cartesianProduct`. Of the 53 test methods 4 are in
the default's list. So the per-call markers add no root that was found; they carry two old ones to the callers,
where the shared marker stopped them. (`PreconditionsTest.allSignatures` and the `asConverter` tests are taken
to be callers of the two, by what they call; not traced.)

What the two roots are, from the closures of both orders (`CLOSUREDIGEST=<parts>`):

* `RegularImmutableBiMap.fromEntries(entries)` is `return fromEntryArray(entries.length, entries)`. The
  callee's closures are the same in both orders, at every visit. In the caller, the group of the parameter
  `entries` (`Entry<K,V>[]`) and the callee's array marker (`ImmutableMapEntry<?,?>[]`, from
  `createEntryArray`) has the marker's name and the faces `§$s` and `§t‹Iterable›s` in the usual order, and the
  name `$__sv_entries` and the face `§es` in the links order: from the first visit on. So the type of the group
  follows the order, which `GROUPTYPEMIN` was to exclude; which path gets past it is not found yet.
* `CartesianList.create`: element 0 of the copied list's array is a group of its own (`$__sv_element1`, a
  member of `$__sv_array`) in the usual order, and the element face of the array's representative
  (`$__sv_array[0]`, with a member's vertex `copy.array[0]` left beside it) in the links order.

Two reductions (`TestProbeFace`, `TestProbeCart`, not committed) show no difference by order, with and without
the gates. `GROUPTRACE=<part of a variable's name>[;<part>]` (diagnostic, c715b7520, and a0fd587d1 for the null
pointer the first commit has when the gate is not set) prints what each assignment does to the groups; two
Guava runs with it, on the default engine, are to say where the two orders part.

==== Decisions 29 to 31: "is" and "is one of" (Bart, 2026-12-13)

The return variable's group over the values of several returns, the caller's group over the several sources of
one target of a summary, and `c ? a : b` are one question: a variable that is one of several objects was put in
a group, which says it is each of them, and so that they are one.

**Decision 29: a group means "is". "Is one of" is another representation.** A variable is in a group with a
value only when it is that value on every path that reaches the point.

**Decision 30: under "is one of", a field has the label of its owner.** `x.f` has toward `a.f` the label `x`
has toward `a` (decided earlier for the mirrors of an assignment; it holds here too), and a modification
through `x.f` is a possible modification of the `f` of every candidate.

**Decision 31: returns, calls and the conditional expression together.** Returns alone move the wrong group
from the callee to the caller.

The form to build (proposed 12-13, accepted with the three decisions): inside a method one return variable
for each `return` statement, each in a group with its own value only; the summary is the union over the exits,
and a target with several sources is marked "is one of"; at a call a group is made for "is" only, and for "is
one of" a `←` edge to each source with the fields linked to each source's fields, made from the summary in a
fixed order; `c ? a : b` as the call. A method with one `return` is as before. The risk is at the call: it is
the second form of `RVPLAIN` (section 38) again, for the several-sources case only and with the order fixed,
and it is not known that these two changes are enough. First a count: how many methods and calls have a
several-sources target, on langchain4j and Guava.

What exists of "is one of" already (read in the code after the decisions, 12-13; I proposed the form above
without having read it). `Graph.markMultiValuedRecipients` (#72, #89, #158, gate `NOALTSOURCES`): a recipient
of several values in one statement takes them as plain edges onto their representatives and joins no group.
That is decision 29, for a call result and for `c ? a : b`. A return is in it too where
`LinkGraph.carryReturn` (#127) brings the earlier returns' values next to this statement's. So the wrong
groups are the exceptions to that rule, each made for a recorded reason:

* all sources are objects created by a callee (`aliasingIsMoot`, gate `NOALTFRESH` to remove): "the group
  aliases nothing here"; as plain edges fernflower's `StructClass.create` grew past the work ceiling. The row
  of `return new XException(..)` is this one.
* the recipient is a primitive or a string (`NOALTPRIMITIVE`).
* an alternative shared by two recipients of the statement keeps the group: as plain edges Guava's
  `ImmutableMapTest.testEquals` grew past the ceiling. No gate.
* a field recipient keeps its group (`return f.entries ← 0:entries, ← oc`: the `ImmutableBiMap` root);
  experiment `ALTCHAIN` (off) makes it a recipient when every source is anchored outside the call results.
* over the work ceiling the method is computed once more with alternatives off.
* a return whose value does not arrive through an intermediate (`return n;`) is not reduced, nothing is
  carried, and the return variable stays in its group (`Graph.mergeEdgeBi`).

So the form is not built from nothing: it is the removal of these exceptions, one by one, each against the
ceiling it was made for. One return variable for each `return` may not be needed. `ALTCENSUS=1` (diagnostic,
b66474629) prints every recipient of several values with what was decided for it, and the return variable's
groups that hold several values that are no local and no intermediate (an upper bound: a parameter stored in a
field and returned counts as two).

The count (`ALTCENSUS=1`, default engine, usual order, one thread, b66474629; distinct lines, a line is a
recipient with its sources at one statement, or a method with the values in its return variable's group):

| | langchain4j | Guava |
|---|---|---|
| methods / statements | 4,295 / 12,518 | 30,962 / 100,119 |
| cases | 874 | 5,406 |
| alternatives already (plain edges) | 111 | 2,124 |
| group kept: a field | 661 (599 of a call result, 23 of the return variable, 39 other) | 1,888 (1,156 / 397 / 335) |
| group kept: all sources created by a callee | 57 | 485 |
| group kept: the return variable's group holds several values | 30, in 16 methods | 410, in 395 methods |
| group kept: an alternative shared by two recipients | 2 | 273 |
| group kept: primitive or string | 13 | 226 |

So the field is the largest exception on both, and on langchain4j three quarters of everything. The return
variable's row is in 16 and 395 methods (an upper bound, see above; two markers of one position in two files
print alike and count as two). Both Guava runs of today on the default engine report no abandoned method,
where the run of 12-12 had two (`validateNetwork`, `ImmutableNetwork.connectionsOf`); not looked at.

The two Guava roots, traced (`GROUPTRACE`, default engine, both orders on one machine, c715b7520 and a0fd587d1;
by order 389 statements in 130 methods, the 12-12 pair had 391 in 132). Both are the field exception of the
list above: a field of a call result that takes several sources and keeps a group.

* `ImmutableBiMap.copyOf`, statement 1.0.3. In both orders one group ends with `oc:49-40` (an
  `ImmutableMapEntry<?,?>[]`), `oc:392-16` (a `RegularImmutableList<E>`), `entryArray`, and the return value's
  `entries`, `keyTable` and `valueTable`: three arrays and a list, one object. In the usual order
  `return copyOf.entries` is first in the list's group (`$__sv_oc:392-16 : RegularImmutableList<E>`) and that
  group merges into the array's; in the links order it joins the array's group at once. The faces made while
  the representative was a list are a list's (`§es`), those made under the array an array's (`§$s`,
  `§t‹Iterable›s`), and a merge keeps what was made. `GROUPTYPEMIN` holds: the final type is the same. What
  differs is the type the group had on the way.
* `CartesianList.create`, statement 1.0.0, `copy = ImmutableList.copyOf(list)`. The group `$__sv_element`
  (the singleton list's field, respelled onto every `ImmutableList` the summary returns) holds
  `copy.element, EMPTY.element, oc:103-12.element` in the usual order and
  `copy.element, oc:392-16.element, oc:368-16.element, oc:103-12.element` in the links order: which of the
  result's alternatives lend their spelling of the field follows the order. At statement 2 the builder's
  `contents[0]` then joins that group in one order and makes `$__sv_array[0]` in the other.

So the remaining order dependence on Guava that was looked at, the wrong groups under one slot one group, and
the census agree on where to work: the field of a recipient of several values.

`NOALTFRESH` and `ALTCHAIN`, measured (12-13, maddi-mod 6e8f624ca, one laser, one thread; the census counts are
of the usual order, the links order gives the same):

| langchain4j | default | `NOALTFRESH` | `NOALTFRESH ALTCHAIN` |
|---|---|---|---|
| alternatives | 111 | 170 | 178 |
| group kept: a field | 661 | 660 | 298 |
| group kept: all created | 57 | 4 | 4 |
| group kept: return variable | 30 | 5 | 4 |
| group kept: shared alternative | 2 | 2 | 0 |
| group kept: primitive or string | 13 | 13 | 15 |
| statements that differ by order | 0 | 0 | 0 |
| verdict lines by order | 0 | 0 | 0 |
| verdict lines against the default | | 12 | 12 (the same; none between the two arms) |
| abandoned, undecided | 0, 0 | 0, 0 | 0, 0 |
| time, usual / links | 6m 39s / 8m 7s | 6m 42s / 8m 8s | 8m 21s / 7m 49s |

Suites with both gates: link 639 tests, 2 failed (`TestAlternativeSources`, the #89 test that asserts the
exception; `TestRecursiveResult`, "#127: the result of a recursive call links as the direct result does");
analyzer BUILD SUCCESSFUL.

So without the exception for created objects the return variable's row is all but gone (30 to 5), nothing is
abandoned and nothing depends on the order, on this corpus; `ALTCHAIN` takes a bit more than half of the
fields. The cost: all 12 verdict lines go to modified, and they are one family, `JsonSchemaElementJsonUtils.toMap`
with its lambdas, `arraySchemaToMap`, `ToolSpecification.toJson`, `Builder.build` and the fields
`ToolSpecification.parameters` and `JsonAnyOfSchema.anyOf`. `toMap(element)` reads a schema and fills a new map;
its parameter modified looks wrong, and it is what the exception's comment says of plain edges: the result's
fields go from `≺ oc` to `≈ oc`, both ways. Not traced yet. Guava and fernflower, where the exception was made
for the ceiling, are not measured.

The 12 verdict lines, traced on a reduction (12-13; `toMap(element)` dispatching to `objToMap`, `arrToMap`,
`anyToMap`, `typed`, each returning a map it creates, and `arrToMap` doing `map.put("items", toMap(arr.items()))`;
with `NOALTFRESH` the parameters of `toMap` and `arrToMap` and four fields turn modified, as on langchain4j).

The cause is the recursion, not the alternatives as such. `toMap`'s summary names the creation sites of all five
maps, `oc:54-35` (the `new LinkedHashMap` of `arrToMap`) among them, and says the result's values may hold each of
them (`toMap.§<$$>s[-2] ∋ oc:54-35`: a map of maps). Inside `arrToMap` that same marker is the local `map`. So
at the `put`, the call result is one of five maps of which one is spelled as the receiver, and its values hold
the receiver:

    map ∈ rv.§<$$>s[-2],  rv.§<$$>s[-2] ← oc:34-35.§<$$>s[-2]   gives   map ∈ oc:34-35.§<$$>s[-2]
    map.§<$$>s ≺ oc:34-35,  map ≈ oc:34-35

and the `put`'s modification of `map` reaches the other maps and from them the parameter. With the exception on,
the five are one group, the same conflation says "the map holds itself", and nothing follows from it.

Checked and ruled out: the fields are not grouped (`GROUPTRACE` shows no group but `map, oc:54-35`).

`CALLSITEOC` is the answer to exactly this conflation. Alone it gives the clean summary (`arrToMap ← oc:54-35`,
the callee's markers as `oc:$__c8|21-29`; it also clears `A.items`, modified in the default). With
`NOALTFRESH CALLSITEOC` together the call result is one of `oc:$__c8|27-39 .. oc:$__c8|60-35`, none of them the
local `map`, the receiver keeps `map ← oc:54-35` only, and every verdict of the reduction is as in the default
(parameters unmodified, no field modified). So on the reduction the exception for created objects can go once
the creation markers are per call.

Correction (same day): an earlier version of this paragraph said the two gates together changed nothing, and
that dropping `a.f ≺ a → r` in the composition changed nothing. Both came from runs in which the two gates were
passed as one word and only `NOALTFRESH` was set. The first is wrong, as above; the second was never tested.

Next: the three arms on langchain4j and Guava with `CALLSITEOC` in each, to see whether the 12 lines go and what
the ceiling says.

With `CALLSITEOC` in every arm, langchain4j (12-13, maddi-mod 9b3df17ff, one laser, one thread):

| | default | `CALLSITEOC` | `+ NOALTFRESH` | `+ NOALTFRESH ALTCHAIN` |
|---|---|---|---|---|
| alternatives | 111 | 126 | 236 | 250 |
| group kept: a field | 661 | 683 | 683 | 318 |
| group kept: all created | 57 | 95 | 0 | 0 |
| group kept: return variable | 30 | 36 | 5 | 4 |
| group kept: shared alternative | 2 | 2 | 2 | 0 |
| group kept: primitive or string | 13 | 13 | 13 | 15 |
| verdict lines against the arm to its left | | 34 | 0 | 0 (against `CALLSITEOC`) |
| statements, verdict lines by order | | not run | 0, 0 | 0, 0 |
| abandoned, undecided | 0, 0 | 0, 0 | 0, 0 | 0, 0 |
| time, usual order | 7m 16s | 7m 48s | 8m 43s | 8m 13s |

The 12 lines are gone: with per-call markers, taking the exception for created objects away moves no verdict,
and neither does `ALTCHAIN` on top (352 statements in 109 methods differ between `CALLSITEOC` and
`CALLSITEOC NOALTFRESH`; no verdict). The 34 lines `CALLSITEOC` itself moves all go to unmodified or
non-modifying (19 parameters, 12 methods, 3 fields); they are the 34 listed before, still not checked one by
one.

Guava without `CALLSITEOC`, usual order only (maddi-mod e53d051c1; the run of three arms in both orders was
stopped after two arms, the others measured a configuration the trace above had ruled out):

| | default | `NOALTFRESH` |
|---|---|---|
| alternatives | 2,124 | 2,668 |
| group kept: a field | 1,855 | 1,889 |
| group kept: all created | 485 | 64 |
| group kept: return variable | 410 | 191 |
| group kept: shared alternative | 273 | 284 |
| abandoned, undecided | 0, 0 | 0, 0 |
| time | 54m 50s | 53m 18s |

19 verdict lines differ, both ways, not looked at; 3,379 statements in 954 methods. No method over the
ceiling without the exception on Guava in this order; fernflower (`StructClass.create`, the case the exception
was made for) is not measured.

Also: `TestRecursiveResult` (#127) fails with `ALTCHAIN` alone and passes with `NOALTFRESH`, with or without
`CALLSITEOC`.

Guava with `CALLSITEOC` in both arms, usual order, one thread (maddi-mod cbe9c34e0, laser3, 2026-12-13):

| | `CALLSITEOC` | `CALLSITEOC NOALTFRESH` |
|---|---|---|
| alternatives | 2,605 | 3,362 |
| group kept: a field | 2,336 | 2,329 |
| group kept: all created | 776 | 11 |
| group kept: return variable | 416 | 183 |
| group kept: shared alternative | 303 | 314 |
| group kept: primitive or string | 241 | 241 |
| abandoned, undecided | 0, 0 | 0, 0 |
| time | 57m 8s | 57m 14s |

14 verdict lines differ, none of them a modification verdict: 13 methods and one type (`SortedIterable`) go
from `@Dependent` to `@Independent` (`hc=true` for the methods). The methods are the filtered views:
`Sets.FilteredNavigableSet.descendingSet/headSet/subSet/tailSet`, `Maps.FilteredKeyMap.createEntrySet/
createKeySet`, `Maps.ViewCachingAbstractMap.createEntrySet`, `Multisets.FilteredMultiset.createElementSet/
createEntrySet`, `AbstractMultiset.createEntrySet`, `FilteredEntrySetMultimap.createEntries`,
`FilteredKeyMultimap.createKeySet`, `FilteredKeyMultimap.Entries.delegate`. Read from the source, not traced:
`descendingSet()` is `Sets.filter(unfiltered().descendingSet(), predicate)`, a view over the receiver's own set,
so `@Dependent` is the right answer and the move is a loss. Without the exception the result of `filter` (one of
two created objects) no longer carries the structural link to `this.unfiltered`. So on Guava the exception for
created objects still protects something that per-call markers do not replace: 12 lines on langchain4j were
false positives it prevented, 14 here are dependences it keeps. The other order was not run for this arm.

**Checked further, same day; the paragraph above stands, and an intermediate "correction" of it was wrong.** The
tool: the maddi CLI on Guava's main source set alone (input configuration cut to source set `guava/9`): 3 minutes
an arm, 5.5 GB, runs on the Mac, and the same 13 methods differ, on laser3 in two runs of each arm. It prints each
summary in a warning, because the results writer has no encoding for object-creation variables (`oc:…`) and
skips every summary that holds one (5,526 on this source set: a problem of its own for seeded and incremental
runs, and the reason the results files seemed to say these methods had no summary).

The summaries, `CALLSITEOC` in both arms:

- `Sets.filter(NavigableSet, Predicate)` with the exception: `filter.unfiltered.§m≡0:unfiltered.§m`,
  `filter.unfiltered←0:unfiltered`, `filter←oc:1283-14`, `filter←oc:1286-12`, `filter≡?oc:1286-12`.
  Without it: `filter≈0:unfiltered`, `filter~oc:1283-14`, `filter~oc:1286-12`, `filter.unfiltered←0:unfiltered`
  still, and no `§m` link.
- `descendingSet()` with the exception: `descendingSet.unfiltered.§m≡this.unfiltered.§m` next to
  `descendingSet.unfiltered.§es⊆this.unfiltered.§es`. Without it only the `§es` link: independent up to hidden
  content. (`@Dependent` is the default and is not written to the results, which made that arm look undecided.)

So what is lost is the modification link between the returned object's field and the argument, in a method whose
result is one of two created objects, one of them built from a field of the downcast argument
(`new FilteredNavigableSet<>((NavigableSet<E>) filtered.unfiltered, combinedPredicate)`). Two hand reductions of
that shape keep the link without the exception, so something of Guava's is still missing from them
(`Predicate<? super E>`, `Preconditions.checkNotNull`, the `FilteredCollection`/`FilteredSet` classes in two
files). The class isolate of `Sets` does not compile for Guava (the printed verbatim files lose imports and
wildcards, the stubs name private nested types).

The same 13 methods (plus one field or type line that varies) differ in every Guava comparison so far: one thread
with and without `CALLSITEOC`, default threads, the main source set alone.

**Cause found, same day.** The modification identity of a field (`rv.f.§m ≡ 0:p.§m`) is made as the companion of
an assignment edge, in two places with different guards. The write-out, for an edge reconstructed inside a group,
skips a whole return value only, so a real field of the return gets it. The follow step
(`FollowGraph`), for an edge read from the graph, skipped every edge whose owner is a return value, its real
fields too. With the exception the two creations and the result are one group and `filter.unfiltered ←
0:unfiltered` takes the first path; without it there is no group, the edge takes the second, and no companion is
made: the write-out trace (`RVTRACE`) shows the result's face identical to the two creations' faces only.

Fix, gate `NORETURNFIELDFACE` (opt-out): the follow step uses the write-out's guard. Measured on the main source
set (laser3, `7d0644360`): markers without the exception now give `filter.unfiltered.§m≡0:unfiltered.§m` and
`descendingSet.unfiltered.§m≡this.unfiltered.§m`, and the number of methods with a written independence equals
the arm with the exception (9,869; 9,882 with the fix off). As a side effect `filter≈0:unfiltered` is gone from
that summary. Default settings: 9,866 with the fix on and off. Link suite passes.

No small test: five shapes (one of two creations, through a caller, as a view of a receiver field, with the
downcast, with and without markers) keep the companion with the fix off, so they do not reach the follow-step
path. The recipe above is the regression check until a reduction exists.

Found on the way, filed as CodeLaser/maddi-mod#243: `new V(in).list.add("x")` and `one(in).list.add("x")` leave
`in` unmodified in the engine (through a local it is modified); the reachability pass covers it in the verdicts.

Verdict comparisons with the fix (laser3, default threads, `FPDUMP_PARAMS`, all arms rc 0, 0 undecided, 0
abandoned):

- default settings, fix on vs `NORETURNFIELDFACE` (`7d0644360`): langchain4j 10,368 lines, 0 differ; Guava 73,189
  lines, 1 differs, the type `SortedIterable`'s independence.
- Guava with `CALLSITEOC`, exception on vs `NOALTFRESH` (`e915101a2`): 1 line differs, again `SortedIterable`.
  Before the fix this comparison gave 14.

`SortedIterable` is not an effect of either: two pairs of identical default Guava runs at `eeb6c5855` gave it
`@Independent` three times and `@Dependent` once, and the default arm of an A/B there `@Dependent`. A type's
independence that differs between identical runs is an open fixpoint item.

So on Guava and langchain4j, with markers, the exception for created objects decides no verdict any more.
What it was introduced for is fernflower's work ceiling (`StructClass.create`): that is the remaining check
before proposing its removal.

Fernflower, `CALLSITEOC`, exception on vs `NOALTFRESH` (laser3, `2fe5d6524`, default threads, both rc 0, 8,016
lines, 0 undecided, 0 abandoned; the second of two runs, the first gave the same verdict line and times):

| | with the exception | without |
|---|---|---|
| time | 8m30 | 10m25 |
| methods at the work ceiling | 15 | 21 |
| of which recomputed without alternatives | 5 | 11 |
| of which shallow fallback | 10 | 10 |

The six more are `IfHelper.collapseElse`, `MergeHelper.matchWhile`, `FlattenStatementsHelper.flattenStatement`,
`Statement.collapseNodesToStatement`, `SwitchPatternHelper.JavacReferenceFinder.tryToFindNestedSwitch` and
`SwitchPatternHelper.SwitchOnReferenceCandidate.remapWithPatterns`. None goes to the shallow fallback: each is
computed again without alternatives, which is what the exception gave them in the first place.

One verdict line: `SwitchStatement.mapEdgeIndicesToEdges(..):2:caseEdges` is `@Dependent` with the exception and
`@Independent` without. By the code `@Dependent` is right: `caseEdges.add(edges)`, and `edges` holds elements of
`first.getSuccessorEdges(..)`. It is stable (four runs without the exception, three with, on laser3 and the Mac).

It is not the exception's doing. Reduced, in default settings (CodeLaser/maddi-mod#244):
`if (c) { List<E> fs = first.get(1); out.add(fs); }` gives the summary `[-, -, -]` and `out` `@Independent`; the
same two statements without the block give `2:out*.§ess∩this.first.map.§<$$>s` and `@Dependent`. In a `for`,
`while` or for-each body as in the `if`. At the block's end the local is removed, its face `fs.§es` stays with
`out.§ess ≥ fs.§es` and `fs.§es ∩ this.first.map.§<$$>s[-1]`, and nothing connects the two survivors: the pair
was never in the closure (the write-out reached the field through `fs`), so the witness materialisation has
nothing to keep. With the exception, the call result on fernflower is a shared-variable group, which is not removed
with the local: the link survives there by accident.

So, with `CALLSITEOC`, the exception for created objects now decides no verdict on langchain4j and Guava, and on
fernflower one, which is #244 showing. What removing it costs on fernflower: six more methods recomputed without
alternatives, two minutes on eight. Vavr not measured. Removing it is Bart's decision; #244 first.
