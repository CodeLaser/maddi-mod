# Identity of virtual fields and containers: execution plan

Written 2026-12-02. Status: stages 0-3 done (2026-12-03); stage 4 in progress; stages 5-6 not started. The gate `VFCANON` is off by default.

## The problem

A virtual field or container is equal to another when their fully qualified names are equal
(`FieldInfoImpl.equals`, `TypeInfoImpl.equals`), and a field reference when its name string is
(`VariableImpl.equals`). The name of a virtual field is its owner's name plus `§...`, which leaves out what
distinguishes two of them: the payload type, and whose type parameter it is (a method's `K` or a class's `K`).
Different things are therefore equal. Guava, per method, ungated (census `VFNAMECHECK`):

| names with more than one object | count | what they are                              |
|---------------------------------|-------|--------------------------------------------|
| pure duplicates                 | 125k  | one thing made many times                  |
| different types                 | 20k   | different things, one name: the root cause |
| different type parameters       | 3k    | the root cause                             |
| duplicate containers            | 2.8k  | one thing made many times                  |

`VFCANON` removes the duplicates (one object per definition). It does not touch the root cause. This plan does.

## The target

- Every virtual field and container is one object per definition, made through one table that is always on.
- Two of them are equal when they are the same definition: equality and hash on an interned identity, no string.
- A field reference with a virtual field is equal on (field identity, scope identity).
- Names are for printing. No order, key or stored form depends on a name being unique.
- Real fields, parameters and locals stay as they are.

## Rules for every stage

- Behind a gate until stage 6. One commit per rule, so that each can be bisected.
- An object merge may only drop what no code reads. A looser rule (wildcard as its bound, a subclass's type
  parameter as the supertype's) goes into the equality key, never into the object.
- A number given in creation order never reaches output, a stored form or a sort: creation order differs between
  threads. Order comes from the canonical token.
- Checks: tier 1 after every commit (gated link and analyzer suites, langchain4j census, langchain4j A/B, both
  arms in one run). Tier 2 at the end of a stage (Guava census, A/B and shadow; vavr A/B; fernflower shadow bench
  and census). Tier 3 before the default changes (the six proving corpora, time and memory).
- Known noise is listed and filtered, never explained away afterwards: a moved verdict outside the list is a
  finding.

## Stage 0: repair the gate

The review of 2026-12-02 found hazards that are harmless while equality is the name and wrong answers once it is
not. They come first.

1. Re-owned real fields: key on the declaration again. Two declarations of one name and type (a field hiding its
   superclass's) must not become one object.
2. Re-owned virtual fields: made by the same maker as the directly made field, so that the object does not depend
   on who came first.
3. Check who reads nullability and annotations of a virtual field's type. If anything does, they join the key.
4. Remove the dead switches (`VFCANON_OFF=wildcard`, `=root`), correct the stale javadoc, use
   `computedComponentName` inside `makeComputedContainer`.
5. A test class that runs with the gate: one object per definition, across a computation, a translation and a
   re-owning.

Exit: tier 1 clean, and three gated langchain4j runs give identical output (order dependence).

Done 2026-12-02 (maddi-mod 6212b660, b418fd58). Item 3: the link module reads no type nullability or annotations
directly, but compares virtual field types with `equals` (`LinkFunctionalInterface`, `LinkMethodCall`,
`ExpandSlice`), so the key holds the type exactly next to the token; only the origin is dropped. The wildcard and
root rules are gone. A re-owned copy re-owned again is traced to its declaration (keyed by the copy, a chain made a
field per step: up to 3222 objects for one name). Tier 1: suites clean, langchain4j A/B 0 lines, three gated runs
identical. langchain4j definition names with more than one object: ungated ~650, gate before stage 0 283, after 348.
The rest are distinct declarations of one name re-owned to one owner (29 `Filter` implementations' `key`), and
virtual fields whose types differ in nullability: real-field name sharing is outside this plan (real fields stay on
names), but it is the same defect for real fields and worth an issue of its own.

## Stage 1: one container form

Three makers give three forms: computed (fields of its own, no type parameters), translated (adopts the
components, type parameters added), decoded from a stored summary (fields of its own, type parameters added).

1. Make all three makers produce the single form (D1: fields of its own, owned by the container, named as a
   computation names them, and the components' type parameters on the container). Why: `hiddenContentOfTypeParameters`
   (#181) reads a container's type parameters, and answered no for a computed container, yes for the same container
   translated or decoded; an adopted component is named by its outer owner (`T.§k`), an own one by the container
   (`T.§KV.§k`). Three commits: type parameters on computed containers; own fields for translated ones; the computed
   modifiers on decoded ones.
2. Two components of one container never share a name: `Map.Entry.§$$` has two fields named `§$`. This changes
   printed names in test expectations, so it is a commit of its own (decision D2).
3. The container key and the container agree: today the key keeps a component's wildcard and the container drops
   it.

Exit: tier 1 clean; the census shows no container name with two objects of equal components.

Items 1 and 3 done 2026-12-02 (maddi-mod adf99f1f, 3 commits to 8d104c6d, cce7d178, 9594fa79), each tier 1 clean
with langchain4j 0 lines against ungated, against the gate without them, and between two gated runs. Found on the
way: the computed container's type was `asParameterizedType()`, which copies the container's type parameters in as
arguments (`§KV<K,V>`, where a translation makes raw `§KV`); it is raw now, neutral ungated.

Item 2 done 2026-12-02 (9163ff3e, D2): the second and later of equally named components get `~` and their count
before the array `s`es (`§$`, `§$~2`, `§$~2s`); a container's own name is made from the names without the mark
(`baseComponentName`). Tier 1 clean, langchain4j 0 lines. Tier 2 (Guava, one machine, ungated twice and gated once):
the two ungated runs identical, gated one line apart (`SortedIterable` independence, `@Independent` -> `@Dependent`,
on the noise list from an earlier flip between ungated runs, but here only the gated arm moved it: watch it);
exceptions identical (42); run time equal (289 s, 291 s). Census: no container name with two objects of equal
components; the 476 that remain differ in their components, true conflations for stage 4 (`EnumBiMap.§$$` with two
test classes' payloads, `MapDifferenceImpl.§KV` with a method's and the class's `K, V`).

## Stage 2: the table is complete

1. Containers and fields decoded from stored summaries (`LinkCodec`) go through the table.
2. Decide what the table does outside a running analysis (decision D3). Today every call makes a new object there,
   which identity equality cannot live with.
3. Find every remaining maker: a search for `newFieldInfo` and `newTypeInfo` in the link module, each either
   routed through the table or shown not to make a virtual.

Exit, measured by the census on Guava and fernflower under the gate: no pure duplicates left. Every name with
more than one object is then a true conflation, and that list is the worklist for stage 4.

Done 2026-12-02/03 (maddi-mod 27d45edc, 5b553ce9, 2dfa7e2a; maddi `Runtime.modelLocal`). Item 1: a decoded container
is made first (its fields' types may name it), then exchanged for the canonical one; decoded virtual fields and
`LinkFunctionalInterface`'s re-owning of a hidden-content field go through the table (`VFCANON_OFF=decoded,lfi`).
Item 2 (D3): the table is the model's, kept by its runtime and always on (`VFCANON_OFF=permodel`);
`TestAnalysedModelRelease` now checks, gated, that a dropped model goes with its table. Item 3, the makers left:
`VariableTranslationAllowHierarchy:41` makes a throwaway field to look a variable up by name; harmless now, but under
identity equality the lookup fails: stage 5. Tier 1 clean for each; tier 2 (one machine): Guava and fernflower 0 dump
lines gated vs ungated, exceptions and time equal. Census: what still looks identical is distinct real declarations
re-owned to one owner (Guava 13, fernflower 10 sampled), and two computed virtual fields per corpus
(`EndpointPairIterator.Undirected.§n`, `IfStatement.§$`) whose difference the census cannot print (nullability, or a
nested type's identity): stage 3's type ids will show it.

## Stage 3: interned identity

1. Types get an interned id: the canonical token is built once per type object, not once per lookup. Table keys
   become (owner, name, type id).
2. Each definition gets its identity object, holding the exact key and the equality key. The equality key applies
   the two looser rules (wildcard as its bound, subclass type parameter as the supertype's).
3. A neutral seam in `maddi`: a field or type can carry an identity that its `equals` and `hashCode` use when it is
   present (decision D4). Nothing sets it yet.

Exit: tier 1 and tier 2 neutral; time and memory on Guava and fernflower no worse than ungated.

Done 2026-12-03 (maddi-mod 6e49d493, c3ec9311, 3f367e58; maddi: `FieldInfo`/`TypeInfo.identity()`, D4). Item 1: a type
in a key is a `TypeShape` of small numbers interned per table, no string built per lookup. Item 2: each definition
gets an exact and an equality number in the table, computed after it is made and before it is published (where stage
4 sets the identity); the census counts definitions whose equality number an earlier one has. Item 3: the seam in
maddi, plain field (equals and hashCode are hot), neutral as nothing sets it. Checks: suites clean; langchain4j,
Guava, fernflower 0 dump lines gated vs ungated. Memory on fernflower without the census (laser3, one script): heap
after GC at most 757 MB gated vs 784/755 MB ungated, resident 7.3-7.9 GB all arms, time 185 s vs 184-192 s; the per-
model table costs nothing measurable. The census itself costs up to 7 GB resident on fernflower: never measure memory
with VFNAMECHECK on.

## Stage 4: equality changes (gate `VFIDENT`)

This is the stage that moves verdicts. Each rule is a commit; after each, every moved verdict is classified as a
fix, a regression or noise.

1. Virtual fields and containers are equal by identity (exact key).
2. Then the equality key: the wildcard rule, then the type-parameter rule.
3. A field reference with a virtual field is equal on (field identity, scope), with a hash from the two. A scope
   that is not a variable keeps the name.

Exit: suites clean under the gate with expectations explained one by one; the stage 2 worklist is empty in the
census; Guava shadow divergence on `§kv` no larger than before, and the difference accounted for.

Progress 2026-12-03. maddi: variables whose chain holds an identity compare structurally (field and scope, array and
index), others by name (neutral). maddi-mod 512068d6 gate `VFIDENT` (`exact` / `loose`), 6477758e container
equality without the enclosing type. Census (corrected): the looser rules put 4583 of 32971 Guava definitions with
an earlier one (14%), fernflower 126 of 2368 (5%).
- `exact` is too strict for equality: `T[]` and `? extends T[]` became two variables, and one container of K, V two
  (`Set.§KV`, `Map.Entry.§KV`: a translation encloses a container in the type the field came from). langchain4j 7
  elements moved, 9 suite classes failed.
- `loose` with container equality by name and components: analyzer suite clean, link 2 classes fail, langchain4j
  5 elements moved, deterministic. Open:
  - `TestStream`: `stream1.§xys` typed `Map.Entry.§XY[]` and `§XYS<X,Y>[]`: LinkFunctionalInterface's upscaling
    (`makeContainerType(.., "XYS", ..)`, `asParameterizedType()`) builds a second container for one thing.
  - `TestConsumers`: `$__rv3.§$$s` typed `Map.Entry.§$$[]` and `Map.Entry.§$$S[]`: two types under one field name,
    a true conflation the name hid.
  - langchain4j `ContentAggregator`, `aggregate`, `ReRankingContentAggregator.aggregate`: `@Independent(hc=true)` ->
    `@Independent`, a regression (the result holds the map's Content objects); likely the upscaling above.
  - langchain4j `GuardrailExecutor.execute`, `OutputGuardrailExecutor.execute`: `@Independent(hc=true)` ->
    `@Dependent`, weaker, to classify.
  - LinkGraph's duplicate-name assertion assumes printed names are unique per graph: under identity two distinct
    variables may print alike (stage 5, printing).
- d58e46a4: LinkFunctionalInterface's upscaling reuses the container it upscales (raw, more arrays) instead of making
  'XYS': TestStream and TestConsumers pass; under `loose` both suites are clean (link 158, analyzer 306 classes).
  langchain4j still moves the same 5 elements (the upscaling was not their cause). A reduction of
  ReRankingContentAggregator.aggregate (a map of collections of lists, fused per key and over values(), with a
  Function field applied to the map) is `@Independent` even ungated: the `hc=true` comes from something the
  reduction lacks. Next: trace the method on langchain4j itself, gated against ungated.
- Trace (FPDUMP_LINKS): under `loose` 52 langchain4j lines move, mostly link summaries. SystemMessage.findAll: the
  result's elements no longer a subset of the argument's (`§$s` typed SystemMessage vs ChatMessage: two variables).
  ebabedb4/4d975424 `VFIDENT=slot`: a concrete payload (and '?') does not count. Result (one machine): suites clean;
  langchain4j 0 verdicts, 0 link lines, deterministic; Guava 0 verdicts outside noise but 782 link tokens only
  ungated vs 363 only gated (Ordering.max/min lose `max ∈ iterable.§es` entirely; iteratorOrListIterator ⊆ -> ∩);
  fernflower 0 verdicts, 8 link lines. `max`: `iterable.§es` typed by Iterable's E in one place, by the method's E
  in the other, two views of one slot.

**Finding (2026-12-03), for decision:** every refinement of a type-based identity loses links that name equality
had right: exact splits wildcards, loose splits concrete payloads, slot splits type parameters across a translation.
For a virtual field the slot (owner and slot name) is the identity, which is what the name encodes. The real
conflations found were structural (two containers of different component layout under one name), and came from
naming bugs, fixed at the name: D2's repeat marks, LinkFunctionalInterface's upscaling (d58e46a4). Proposal: stop
stage 4 as designed (no type in equality); keep VFCANON (stages 0-3); treat structural conflation as a naming bug
(un-gate the upscaling fix and D2 after tier 2 each; a census check that flags a name whose objects differ in
structure); leave the maddi identity seams unused (neutral) or revert them.

Decision (Bart, 2026-12-03): keep refining the identity. 906f2292 `VFIDENT=shape`: only structure counts (a container
by its component layout, else nothing but the arrays). Result (Mac, one script): suites clean; langchain4j 0 verdicts,
0 link lines, deterministic; fernflower 0 verdicts, 8 link lines (60 tokens only ungated, 2 only gated, in 4
SwitchPatternHelper methods); Guava 2 verdicts (`Types.newParameterizedType`, `...WithOwner`: nonModifying true ->
false), 53 elements' links differ (589 tokens only ungated, 98 only gated) but 37 of them in
`com.google.common.reflect`, where the gated summaries fall back to the conservative `∈?oc` form (TypeToken.getSubtype
is on the noise list); outside reflect 16 elements, 57 tokens lost (40 in one test helper's constants), 9 gained,
mostly subset links weakened to overlap. `Ordering.max` keeps its link again. Next: a Guava a/a2 baseline with
FPDUMP_LINKS (how much of this moves between ungated runs), then the reflect package and the fernflower 4.
Baseline (Mac, one script, ungated twice and `shape` once, with links): Guava ungated vs ungated 39 elements (78 lines),
ungated vs `shape` 18 elements (36 lines): `shape` sits within run-to-run noise; the two `Types.newParameterizedType`
verdicts did not move this time (noise). Fernflower: 0 lines among all three (the earlier 8 were noise).
Left: 15 Guava elements where the two ungated runs agree and `shape` differs (87 tokens lost, 8 gained; mostly
subset/≥ links weakened to overlap, e.g. RegularImmutableMap.makeImmutable `entry.§kv ≺` -> `∩`, several reordering
only); one gated run cannot tell these from noise. Next: two gated runs against two ungated, and classify what
moves in neither pair.
Two and two (Mac, one script): noise 9 elements ungated, 1 gated; 46 elements differ stably between the arms. Nearly
all in one cluster, com.google.common.reflect (TypeToken, TypeResolver, NullPointerTester through them): precise
links to `oc:243-21` (`Type[] result = new Type[types.length]` in TypeResolver.resolveTypes) weaken: the resolved
type `∈` the array becomes `∈?`, `rawType.§$ ≤` becomes `∩`. Plus: five testing generators lose `create.§m☷create.§m`;
RegularImmutableMap.makeImmutable `entry.§kv ≺` -> `∩`; ClassToInstanceMapTesting.samples loses constant links. No
verdict moves. Two reductions of resolveTypes/resolveParameterizedType (own interface; java.lang.reflect Type,
ParameterizedType, Class<?>) give identical summaries under both: the effect needs more of Guava's context
(TypeVariable resolution through TypeTable, Types.newParameterizedTypeWithOwner, wildcard types). Next: LINKDUMP of
resolveParameterizedType and resolveTypes in Guava itself, both arms, to find the first edge that differs.
LINKDUMP (both arms): the same 46 summaries are computed, but the order of the recursive cycle (resolveType ↔
resolveTypes ↔ resolveWildcardType ↔ resolveParameterizedType ↔ resolveGenericArrayType ↔ resolveTypesInPlace)
differs from about the 13th on. Shuffle check (Mac, one script, ungated with PARSHUFFLE=1 and 2 against plain):
the shuffles alone move 42 and 44 `common.reflect` elements, with the same weakening (`∋` -> `∋?` on `oc:243-21`);
38 of shape's 40 are among them. **The cluster is order dependence in the cycle's fixpoint, not an identity
flaw** (#195); identity only changes the hash order. Shape stands as the stage 4 rule; #195 is a separate fix.

Side finding 2026-12-03 (ws/maddi-all bisection): maddi's `FieldReferenceImpl.onCreate` (589b7dc36), a public static
hook on a dogfooded CST class, sank TestEventualRatchet (LOST 191, all keystones). Removed; VFNAMECHECK now records
references from the link graphs (LinkGraph, after the graph is built). The FieldInfo/TypeInfo identity is a SetOnce
(ws/maddi-all's fix, cherry-picked) for the same reason.

### Proposal (awaiting Bart's decision): equality by (owner, slot, shape)

From a review by the ws/maddi-null session, 2026-12-03, by reading VirtualFieldComputer,
VirtualFieldTranslationMapImpl and CanonicalVirtuals at 2e113390; nothing was run. Not started: neither the census
check nor the rule is built until Bart decides.

**Diagnosis.** A virtual field stands for a position in its owner ("the content of List's first type parameter");
its type is how that position looks from one place (E, a method's T, ChatMessage, `? extends T`).
- exact, loose and slot put the seen type in the equality key: two views of one position became two variables.
- shape dropped the type but kept the name in EqualityFieldKey and EqualityContainerKey, and the name is made from
  the view too (`§es` for a type parameter E, `§ts` for T, `§$s` for a concrete type: newTypeNewName,
  multipleTypeParameters). So shape still separates `list.§es`, `list.§ts` and `list.§$s`, one position, and
  separates two positions that print alike only where their layout differs. Hence D2's repeat marks, the `m'`
  rename (#176) and the LinkFunctionalInterface upscaling fix, each needed at the name.
- loose's root rule applied to the type parameter of the seen type, not to the owner's position: Ordering.max
  split on `§es` typed by Iterable's E in one place and the method's E in the other, both position 0 of Iterable.

**Proposal.** The equality key is (owner, slot, shape):
- owner: as now;
- slot, of three kinds: modification (`§m`); modification of one type parameter (`§mT`, keyed by the parameter);
  hidden content, keyed by position (a container's components are positions 0, 1, ... of the owner's
  parameters; a one-parameter owner has position 0; a type without parameters "the whole");
- shape: arrays and container layout, as shape computes it now, without component names.

The makers know the position (multipleTypeParameters' component j is formal parameter j; the translation map
rebuilds a container component by component). Only the compared key changes: EqualityFieldKey's name becomes the
slot; EqualityContainerKey drops the name and the component names. The exact key and the objects stay. Expected:
the three naming fixes are no longer needed for correctness; names are for printing only; one position seen
through two names on one scope is one variable (whether that occurs in practice is not known from the code).

Further steps, each its own gate value:
1. Compare by identity at the three sites that compare virtual field types with equals (LinkFunctionalInterface,
   LinkMethodCall, ExpandSlice): once two views are equal variables, a map keeps the first, and these sites read
   the first one's type, an order dependence shape already has.
2. Normalise the owner to the type that declares the parameter (ArrayList.§es and List.§es one slot; the
   supertype probe in VariableTranslationAllowHierarchy goes). Riskier: multiplicity differs along a hierarchy
   (Option one T, Iterable many). Last.

**Check before building.** Extend the census, per method graph: (a) scope variables carrying two names for one
slot; (b) names on one scope standing for two slots. The slot can be approximated from what exists (component
index, the `m` prefix, the layout). Both zero on Guava and fernflower: name and slot coincide, no equality rule
improves on names, and VFIDENT can be dropped. Otherwise that list is the worklist and the expected effect.

**Census check (2026-12-03, Bart: identity rock solid, no equality may confound two different variables).**
VFNAMECHECK now lists, per graph scope under the active rule, merged views (distinct definitions equal on one scope)
and split views (hidden-content fields of one owner on one scope, unequal). VFIDENT=shape, Mac (79813117):

| corpus | merged kinds / occurrences | split kinds / occurrences |
|---|---|---|
| Guava | 159 / 27,626 | 905 / 129,781 |
| fernflower | 3 / 838 | 33 / 10,198 |
| langchain4j | 4 / 1,017 | 70 / 17,448 |

- Merged: every kind listed (Guava's top 60, all of the others) joins one owner, one name, one array depth; the
  definitions differ only in the container object that types them (`HashMap.§$$` against `Map.§$$`, made in two
  places). One position seen twice: no confounding found.
- Split: many are one position under two names with one shape, the proposal's case (a): `Iterator.§$s:String[] |
  Iterator.§ts:T[]`, `List.§$s:Path[] | List.§es:E[]`, `ImmutableList.§$s | ImmutableList.§es`. Others differ in
  shape and stay apart under any rule (`List.§$s:String[] | List.§$ss:String[][]`, `Network.§nes | Network.§ns`).
- Not covered by the census, and not safe by construction under shape: a position keyed by a type parameter
  (`§t`, `§mT`) is told apart by the name only. A class's T and a method's T of the same name on one owner get
  one name, and under shape one equality key, although they are two type parameters. No scope showed both, but
  nothing prevents it. The position must hold the type parameter itself.
- Correction (same day): that case confounds no variables. A virtual-field variable is a scope and a field; one
  scope has one type, so one modification slot and one hidden-content slot per shape, and a class's T and a
  method's T never meet on one scope. By the same argument shape cannot make two positions of one scope equal
  (the name already fixes the slot): a position key adds merges, not safety.

### Built (Bart, 2026-12-03: "go for (A)"): `VFIDENT=position`, one name per position

Taking the name out of the equality key alone would make a printed name depend on order: `x.§es` and `x.§ts` equal,
a hash structure keeps whichever came first, a name-sorted one (MethodLinkedVariablesImpl's TreeSets) keeps both.
Hence (A): the identity names the position, and variables carry that name.
- maddi (CST): `FieldInfo.NamedIdentity`; a field reference takes its fully qualified name and printed form from
  `FieldInfo#variableName` (the identity's name, else the field's). The field keeps its own name, which the code
  builds on (translation, container names, the codec, varargs downgrade). Neutral without such an identity;
  TestEventualConformance passes.
- maddi-mod: the equality key of a virtual field is PositionFieldKey(owner, slot, shape): slot `M` the modification
  (type AtomicBoolean, name `§m...`: `§m` and `§mT` are one), `H` the hidden content, `N` a field of a synthetic
  owner (keeps its name); shape as under `shape`. A container's is its layout (PositionContainerKey: the
  components' shapes; no names). Names, from the key alone: `§m`; `§$`, `§$s`, ... for hidden content of no
  container; `§<$$>s` for a container's (components `$`, nested containers in brackets, a component's arrays `S`);
  components `§$`, `§$~2`, `§$s`. Owner stays in the key: a type seen as Supplier<Integer> and as itself has two
  hidden contents.
- Expected: output names change wherever this gate is on (`list.§es` prints `list.§$s`); stored summaries keep
  the fields' own names.

**First check (Mac, 2bc936b3): position confounds.** langchain4j FPDUMP, shape against position, 12 elements
differ (link order aside). `AbstractGuardrailExecutor<C, P, R, ...>.fireObservabilityEvent`:
`2:result→super.§r` became `2:result→super.§p`: the contents of two type parameters of one class, on one scope,
of one shape, made equal. The argument above ("one scope, one hidden content per shape") is wrong: a scope of a
generic type carries one content field per type parameter (`this.§p`, `this.§r`). Two corrections follow:
- The type-parameter case of the census check is a real hole, not "no variables confounded": the slot must hold
  the type parameter (the proposal's keyed slot), and a translation that renames a type parameter's content
  (`§r` to `§$` for a concrete argument, to `§x` for a caller's type parameter) loses it unless the translated field
  takes the slot of the field it translates. Two arguments of one concrete type (P and R both String) give one
  name `§$` today, under every rule and ungated.
- The census cannot show a confounding of objects that are one: it compares distinct field objects only.
Also seen: `§m` and `§mT` on one scope made equal (ReciprocalRankFuserTest.list lost `list.§m←0:contents.§m`
beside `list.§m≡0:contents.§mT`), and `∩` becoming `~` between `§$s` and `§ts` views (Embedding.vectorAsList
`@Independent` became `@Independent(hc=true)`; PolymorphicTypes.flatten). Guava, two position runs: 42 elements
differ, 38 of them in common.reflect (#195). Suites: link 18 of 158 classes fail, analyzer 1 of 308 (names, not
yet triaged). The printer of the dumps (prepwork Util.simpleName) printed the fields' own names: fixed.

**The keyed slot (2026-12-04, Bart: "yes go ahead").** A hidden-content field's position now holds the type
parameter whose content it is, in both keys (the exact one too: P's and R's content bound to String were one
object). Four rules, each from a tier-1 failure:
- a computed field takes its owner's formal (an `Iterable<T>`'s elements are `Iterable`'s E's); a translated or
  re-owned field the slot of the field it translates;
- a type parameter counts as its root (Collection's E and List's E were two positions of one list); roots are
  distinct per type, as a type cannot implement one interface twice;
- a slot is the owner's: one of its own type parameters, else its only one; an owner of several keeps the slot it
  was given (TestSupplier: `xList.§es` and `xList.§t‹Optional›s` were one list's elements);
- an owner without type parameters has one content position, unless the slot is an enclosing type's (an inner class
  of a `Map<K, V>` holds K's and V's content apart).
`§mT` is no longer `§m`. Names follow the position: `§es` on a List, `§p`/`§r`, `§<$$>s` for a Map's entries, with
the root's owner in `‹›` when the owner has no type parameter of that root. Containers stay keyed by layout: a
component's index is its position. The ungated form of the P/R case is #200.

Tier 1 (Mac, 2b7d15e1): suites link 63 of 158 classes failing, analyzer 9 of 308; every failure compared with its
virtual names masked: 211 name-only, 5 not, of which 4 are name fragments in a `contains`/`matches` assertion and
one, TestMap.test2Reverse (`this.map≥entry.§kv` became `this.map.§<$$>s≥entry.§<$$>`: Map's and Entry's containers
have one layout), accepted (Bart, 2026-12-04). The name-only expectations change in one commit when the gate
becomes the default. Census, merged / split views: langchain4j 1021 / 15,702 (shape 1019 / 17,480), Guava
26,242 / 69,382, fernflower 841 / 6,225. Guava, two position runs: 7 elements differ, 4 in common.reflect (#195),
the others noise seen ungated (SortedIterable, CustomMultimap.wrapCollection) or #173 (LocalCache.containsKey); one
run before that, 0. langchain4j shape against position, names masked: 4 elements, all `∩` becoming `~` or `∈?`, as
in the first check (Embedding.vectorAsList `@Independent` to `@Independent(hc=true)`; PolymorphicTypes.flatten;
JsonSchemaElementUtils.addDiscriminator, polymorphicSchemaFrom). Accepted (Bart, 2026-12-04).
Name-only expectations (Bart, 2026-12-04, option 1): until the default changes, a gated suite run is clean when
every failure is name-only with the virtual names masked; the expectations change in one commit at stage 6.
A stored summary writes a virtual field's slot when its type does not say it (an optional fourth element, only
under the gate; a summary without it still reads, its field then a split, never a merge). Open: a method's type
parameter is its own slot when no formal or source is known (a split, never a merge).

**Tier 2 (Mac, 70195ce5), default against position.** Not neutral, unlike shape (Guava 4 verdict lines, fernflower 0
at stage 4). Bisected on fernflower: the change is in the first position commit (2bc936b3), the key without the
field's own name. Traced (MODREACH_EXPLAIN, LINKTRACE, a unit reproduction, FPDUMP_STRUCT): position merges two
views of one content that the default kept apart by name, and the links between them come back. A for-each over
`Object... elements` linked its copy as `§ts` and the element as `§$s`, two variables: the modification of the
cast element never reached `elements`. Under position `c ∈ 0:elements` holds and the engine's own rule (#25) does
the rest: `unmodified` false (the element object is modified), `structurallyUnmodified` true (hidden content only).
- Guava: 40 parameters `unmodified` true to false, structural unchanged (the case above, through
  `Sets.CartesianSet.$0.get`'s lazy `asList` cache and `Table.Cell.getRowKey`); 25 `@Independent` to
  `@Independent(hc=true)`; structural, outside common.reflect (#195): `Streams.concat(DoubleStream...)` (a terminal
  `spliterator()` on each element) and `AbstractCompositeHashFunction.fromHashers`/`makeHash(Hasher[])` (`putX`,
  `hash()` on each element), modifications the default lost.
- fernflower: `ExpressionStack.copy()` modifies its `Exprent` elements (`expr.copy()` is modifying: the copy shares
  `genericArgs`, which `inferExprType` clears); the default saw them as `ListStack`'s `§ts`, hidden. `ListStack.copy()`
  and two others follow through overriding.
- vavr: `Match.of(Case...)`'s `cases` the same shape, not traced; `degradedAnalysisMethod` flips both ways (work
  ceiling noise).
- Shadow bench: 37 to 36 divergences, 141 to 143 reverse (the bench's exact-count assertion fails under the gate).
Accepted (Bart, 2026-12-04). Option 1 of 2026-12-04 (hidden content by the scope's declared type) was chosen against a wrong reading of the
Guava case; the trace shows the engine does not decide it by the held field's type there, and it is not built.

**Tier 3 (Mac, 206e7f83), default against position, one machine, VFNAMECHECK off.** Six corpora: langchain4j (full),
Guava, fernflower, Timefold solver, Jenkins core, Elasticsearch server (the `cluster.routing` slice). No test fails.

| corpus | time a / b | peak RSS a / b | heap after GC max a / b | verdict lines |
|---|---|---|---|---|
| langchain4j | 81 / 77 s | 10.8 / 9.2 GB | 554 / 333 MB | 1 (accepted) |
| Guava | 360 / 367 s | 12.4 / 11.9 GB | 2010 / 2013 MB | 80 (tier 2) |
| fernflower | 253 / 246 s | 17.9 / 10.9 GB | 771 / 596 MB | 4 (accepted) |
| Timefold | 580 / 616 s | 12.6 / 14.9 GB | 5967 / 6356 MB | 46 |
| Jenkins | 148 / 160 s | 11.3 / 13.4 GB | 1706 / 847 MB | 98 |
| Elasticsearch | 190 / 227 s | 10.9 / 8.8 GB | 1811 / 1302 MB | 18 |

Single runs: the time differences are not yet shown to be more than noise. Traced (MODREACH_EXPLAIN, why-p3): the
new links are the tier-2 kind (a for-each over `this` or a parameter, the element modified: `ProcessTree.Unix.killAll`
through a lazy cache in `getEnvironmentVariables`, `ChainedServletFilter.destroy`, `DelegatingRoutingChangesObserver`),
but more reached modification now travels over links that were too loose all along, links both arms have and
nothing travelled over before: `ProcessTree.Remote.killAll`'s `0:modelEnvVars.§m≡this.proxy.§m` (handing the map to
the remoting proxy) makes `modelEnvVars`, only read, structurally modified once the proxy is. Timefold's chains run
the same way. These are regressions in verdicts that position exposes rather than makes.

### Review of the position key (2026-12-04)

A read of `CanonicalVirtuals`, the CST's equality and every maker of a virtual field, with a probe test on both
arms. What holds: every virtual field and container is made through the table and gets its identity before it is
published; equality and hash of a field, a field reference and an array element follow the identity along the whole
scope chain; a field without identity never equals one with it. A name alone no longer makes two fields equal.

Open, in order of weight:

1. **The owner rule merges type parameters of a supertype.** `onOwner` gives an owner without type parameters slot 0
   and an owner of one type parameter that one. So K's and V's content, re-owned from `Map` onto
   `class SS extends HashMap<String, String>` or onto `class One<X> extends HashMap<X, String>`, are one field
   (probe: `§$ / §$ equal=true`, `§x / §x equal=true`), where the default keeps `§k` and `§v` apart. Not reached on
   Guava, fernflower or langchain4j: the engine carries a map's content as a container, whose components are apart
   by index, and no merged view of the last census joins two differently named plain fields (the 1207 Guava
   occurrences with differing names are all one container seen with other bindings). The rule to replace it: an
   owner's positions are the root type parameters of its whole hierarchy, not only its own.
2. **Containers of one layout on one owner.** A container field's slot is 0 and its key is its layout. Confirmed
   at the key (probe, 2026-12-04): for `interface Quad<A, B, C, D> extends P1<A, B>, P2<C, D>`, P1's and P2's
   container re-owned onto Quad are one field. Never made by a computation (a type's own container has one
   component per type parameter); only by re-owning the containers of two unrelated supertypes of one layout and
   array depth onto one subtype. The default confounds them too when the type parameters are named alike, and
   keeps them apart otherwise. The rule to add: a container field's slot is the list of its components' slots,
   kept when all are in the owner's hierarchy and they are not the owner's own.
3. **A component's full name follows its container, not its position.** Two equal components of equal containers
   are `java.util.Map.§KV.§$#x` and `java.util.Map.Entry.§KV.§$#x`: equal variables, two names. Sorts by full name
   and the comparisons by full name in `ShadowModificationPass` then depend on which one is at hand.
4. **Decisions by `name()`.** Read one by one (2026-12-04): none decides equality. The names a translation, the
   function-interface code and the varargs downgrade compute only name the new object; the checks
   (`name().equals(oldName)`, a computed component name) pick between two makers of equal objects; '§' and the
   modification's '§m' with its type classify, and no hidden-content field is made with that name and type. What
   remains is the choice of representative: equal fields differ in own name and in type (K or String), and code
   that reads either acts on the one at hand. The repeated Guava runs are the check on that.
   A neighbour that is not a name: `LinkFunctionalInterface.correspondingField` and
   `ShallowMethodLinkComputer.findField` pick a container's component by the equality of its type, the first that
   matches: for K and V both String that is K's. Not reproduced (a stream over a map's entries links the whole
   container, `forEach((k, v) -> ..)` takes the components by the lambda's parameter index); to be replaced by
   the component's index.
5. **Split views**, the other direction: 69382 on Guava, one position seen as two (`One`'s `§xs` and the inherited
   `§x<$$>s`). Links can be lost there; nothing is confounded.

Outside the virtual fields, unchanged: a local variable and a re-owned real field are still equal by name.

### Fixes after the review (2026-12-04)

Built under `VFIDENT=position`, in this order, each followed by a tier-1 rerun:

| commit | what | review point |
|---|---|---|
| maddi 3afca64ba, maddi-mod 715ed415 | an owner's positions are those of its whole hierarchy; a component's identity names its container by layout (`NamedIdentity.ownerName`), so equal components give one full name | 1, 3 |
| 9984eaa1 | a container field's slot is the list of its components' slots, when they are the hierarchy's and not the owner's own, written in stored summaries; the hierarchy rule skips a field typed by a method's type parameter (its owner is only the declaring type); `LinkFunctionalInterface` and `ShallowMethodLinkComputer` take a component by its index, not the first of an equal type | 2, the neighbour of 4 |
| 921449a8 | a supertype's type parameter that the owner binds to one of its own, through any path, is that one: the root follows the first supertype only, so `OneSize<T, E> extends Sub<T>, P1<T, E>` had two positions for T (a split the container slot showed on Guava's test generators) | found by the rerun |

Each rerun against the tier-3 position arm, names masked:

| run | suites (name-only / other) | langchain4j | fernflower | Guava | Guava split views |
|---|---|---|---|---|---|
| after 715ed415 | 212 / 5 | 0 lines | 0 lines | 5 lines, verdicts equal | 69414 |
| after 9984eaa1 | 212 / 5 | 0 | 0 | 12, verdicts equal | 70053 |
| after the last | 212 / 5 | 0 | 0 | 6, verdicts equal | 69208 |

The five other failures are those of tier 1 (test2Reverse accepted, four name fragments the masking does not see).
The two Guava passes of the last run differ in 42 elements, 40 of them in `common.reflect` and one in
`NullPointerTester`, the known nondeterminism; the 42nd, `Multimaps.CustomMultimap.wrapCollection`, is also among
the six against the baseline.

Point 5 (split views) stays open: the counts are of one order before and after.

### Tier 3 triage: the loose links (Bart, 2026-12-04: "fix them first")

Of the 144 verdict lines position changed on Jenkins (98) and Timefold (46), two kinds of loose link carried
false modifications; both are fixed in the default engine, on by default:

| commit | cause | elements |
|---|---|---|
| 15a60004, 3ecd960a | an abstract method's parameter union fed by an implementation that only hands the parameter on into the union ('proxy.killAll(model)'), a self-supporting @Dependent whose summary tied the parameter to the receiver (`map.§m≡this.§m`); gate NOPARAMFAMILY | jenkins `killAll`/`Launcher.kill` `modelEnvVars`, about 15 |
| 15a60004 | the reach pass made a method-referenced method's parameter (`cls::isInstance`) a node, which carried a modification to every caller of that method; gate NOOWNPARAMETERNODE | timefold `problemFactOrEntity`, `problems`, about 10 |

Default engine, fixes off vs on: suites green (TestDelegatingImplementation's fixpoint pin now reads the correct
verdict), shadow bench unchanged, langchain4j, fernflower and Elasticsearch 0 lines, Jenkins 7, Timefold 9, Guava
113 (independence mostly; 9 parameters and 4 methods gain unmodified; two loosenings inherit optimistic
implementation verdicts, #205).

Position against the default, both with the fixes: Jenkins 85 lines, Timefold 33. What remains:

- link recoveries: getters returning a mutable object the receiver holds (`getLastBuild`, `getCloud`, 21) become
  @Dependent; the structural modifications of tier 3 that are correct (`ChainedServletFilter`, `killAll`'s own
  processes, `VariableResolver.Union`, `View.PropertyList`, `doRevokeAllSelected`, `AggregatedTupleLifecycle`,
  `SelectorTestUtils`);
- the tier-2 kind, deep-only through lazily loaded builds (`AbstractProject` parameters) and modified planning
  entities;
- #206, rediagnosed: not the rebinding. The 13 `Launcher` env parameters and fields were a name collision: an
  anonymous class's `for (String env : starter.envs)` hides the captured `EnvVars env` of the enclosing method,
  and locals were equal by name. Fixed by `LocalVariable.shadowIndex` (maddi 6bcf5e3da, openjdk front end; the
  other front ends are maddi#241): Jenkins position loses exactly those 13 lines, default mode and the bench do
  not move. `HistoryWidget` stays and is a library contract: the unannotated `StaplerRequest2.getView(page, ...)`
  modifies `page`, which reaches `this.baseList` through `page.widget`;
- conservative library contracts that position's recovered element links now reach: `MethodHandle.invoke`
  (timefold `ExhaustiveSearchLayer.entity`), Jandex's `getAnnotationsWithRepeatable` (the `DotNames` arrays);
- about 25 independence moves derived from the above, not traced one by one.

## Stage 5: what followed the name

1. Sorts by name (six sites in the link module, among them `Graph`, `FollowGraph`, `WitnessIndex`): a tie-break on
   the canonical token where two different things share a name.
2. Stored summaries: the decoder's maps keyed by name (`virtualTypes`) take the definition as key, and a written
   reference carries enough to rebuild the identity.
3. Representative names (#175): a representative is chosen and compared by identity.
4. Any consumer in another repository that keys vertices on names follows there.

Exit: three gated runs of Guava agree with each other apart from the listed noise; a summary written and read
back gives the same objects.

Results (2026-12-03, VFIDENT=shape):
1. Done (3c4985fb). An identity's number was its hash, and creation order reached hash-iteration order. An
   identity now carries a token, its equality key written with names (`Table#token`): equal by number, hashed by
   token. The sorts by name (the engine's vertex order, Graph, FollowGraph) break ties on the tokens along a
   variable's chain (`CanonicalVirtuals.TIE_BREAK`). Three gated Guava runs: two identical, one differing in 4
   elements, all `common.reflect` (#195).
2. Nothing to change. Containers are always written in full and decoded through the table; virtual fields
   decode through the table with their type. The name lookups (`virtualTypes`) only serve the short forms of
   older files. The round-trip tests pass gated.
3. #175: renaming reps so that no `[`/`.` can occur was tried (cca791eb) and reverted (b07b347f). Code reads those
   characters in a rep's name: two link classes failed and langchain4j and Guava lost links. The rename also left
   the Same/Other asymmetry of TestRepElementIdentity unchanged, so the collision is not its cause. Open.
- LinkGraph's duplicate-name check counts two of one name with different identities as two (9e0edb84).
- VariableTranslationAllowHierarchy's lookup goes through `CanonicalVirtuals.reowned` since stage 4.

Checks at b07b347f (Mac): gated suites 0 failures; langchain4j gated = ungated; Guava ungated vs gated 25
elements (9 reflect), gated vs gated 18 (16 reflect, #195).

## Stage 6: default

1. Tier 3, with time and memory.
2. The gate becomes the default; the old keys, the origin kinds and the opt-in switches go.
3. The census stays as a regression check: a new name with two definitions fails a test.

### Built (Bart, 2026-12-05: "proceed to stage 6")

- `VFCANON` and `VFIDENT=position` are the default; the switches go (`NOCANONICALVF`, `VFCANON_OFF`, the `KEEP_*`
  flags), with the static table, `giveIdentity`, the name keys (`FieldKey`, `TypeKey`, `ContainerKey`, the equality
  keys) and `looseTypeId`. `equalityTypeId` is shape only. The exact ids are filled only while the census runs;
  `begin/endAnalysis` stay for it.
- Three fixes that the default exposed:
  - a content link (`~`, `⊆`, `⊇`) on a type parameter's content is judged by its scope's type: the scope array's
    element type, or the scope's type argument at that parameter (#148; this builds D5 for `LinkToField` only);
  - a row's face lifts to the array's face only when the plain lift gives no virtual source;
  - a translation's leftover of a container's component, re-owned onto a container, is that container's component
    by index (`componentIndex`), never by name. Without it the analysis named a map's key component `§ks` and the
    decoded summary `§$s`, which looked like run-to-run variation in `TestWriteAnalysis2.test4`; by name, the fix
    turned `values()` into `keys` (`TestConsumers`).
- In `maddi`, a rewired type or field copy carries its original's identity (the StackOverflow in
  `TestWarmAnalysisWithCarry`, maddi#238).
- The test expectations change spelling and order; four files change beyond that (commit "Stage 6: test
  expectations under position identity").

Tier 3 (old default against position, both arms in one script on the Mac): all corpora pass; changed verdict lines
Jenkins 72, Timefold 33, Guava about 77, Elasticsearch 18, fernflower 4, langchain4j 1, each the same on a repeat.
Time Timefold +4%, Jenkins +10%, Elasticsearch and fernflower level; heap after GC lower or level. Guava census:
merged views 185 kinds / 26193 occurrences before the fixes, 138 / 17794 after; split views unchanged (546 / 69443).

Final run (Mac, 2026-12-05, maddi-mod 13f307c71 with devel merged, without #188): maddi cst-impl, cst-io,
java-openjdk 0 failures; maddi-mod suites 0 failures except TestMap.test2Reverse0, whose later statements the
round-6 rewrite had not reached (updated since). Against round 6: fernflower, Timefold, Jenkins, Elasticsearch 0
changed lines; Guava 1 (`SortedIterable` `@Independent` → `@Dependent`, the same in a second run, back to
`@Independent` with the container owner fix); langchain4j 1 (`fireObservabilityEvent` parameter 0 `@Dependent`,
`@Independent` in a second run of the same code: run-to-run variation, open). Guava census: merged views 138 kinds /
17747 occurrences, split views 546 / 69813. Times are not comparable: two runs shared the Mac.

The container owner fix, A/B in one script (gate `NOCONTAINEROWNERID` on against off): suites 0 failures apart from
that TestMap; langchain4j, fernflower, Elasticsearch, Timefold 0 changed lines; Jenkins 4
(`BuildWrapper.setUp`, both overloads and their `listener`: `@Independent` → `@Independent(hc=true)`); Guava 1
(`SortedIterable`, as above).

Item 3, the census as a check: `TestVirtualNameUnicity` analyses a type that gathers the shapes that confused
names before (K and V bound to one type, containers of containers, rows of arrays, entries and streams, varargs, a
subtype binding its supertype's parameters, three type parameters) and asks the table for names that unequal
virtual fields print alike (`CanonicalVirtuals.sharedNames`, the name `FieldReference` writes). The census's own
counts can't serve: it counts objects per name, and one position has many objects, of many types. The test found
one case: a field kept by name ('N') on a container was keyed by the container object, numbered once before the
container had its identity, so `Map.Entry.§KV.§k`, from translating `K` to another `K`, was two positions on two
equal containers. A container is now numbered by its identity (gate `NOCONTAINEROWNERID`).

Open:
- `fireObservabilityEvent` in langchain4j: one verdict differs between two runs of the same code.
- maddi-mod#188's fix (an element at a side-effecting index treated as one at a local index) is kept off this
  stage: on Guava it loses hidden content at calls on `this` (`ImmutableCollection.toArray(other)` drops `hc`),
  through an older gap where an argument's link to the receiver's own hidden content does not survive the call.

## Decisions needed

| id | question                                                                          | needed by | proposal                                              |
|----|-----------------------------------------------------------------------------------|-----------|-------------------------------------------------------|
| D1 | The single container form: own fields or adopted ones, type parameters or not     | stage 1   | decided 2026-12-02 (Bart): own fields, with type parameters |
| D2 | May printed virtual names change (the second `§$` of a container)                 | stage 1   | decided 2026-12-02 (Bart): a mark on repeats only, `§$~2` |
| D3 | The table outside an analysis                                                     | stage 2   | decided 2026-12-02 (Bart): per model, `Runtime.modelLocal` |
| D4 | The seam in `maddi`: an optional identity on a field and a type                   | stage 3   | decided 2026-12-03 (Bart): yes                        |
| D5 | Hidden or accessible content judged by the scope's declared type (`ExpressionStack` → `Exprent`, accessible; `Object[]` → `Object`, hidden), not by the type of the field object a structure holds | when a case shows it | built for `LinkToField`'s content links at stage 6 (#148); otherwise deferred 2026-12-04 (Bart): position makes fields of different types one variable, and any check that reads the held field's type depends on which object is held; tier 2 showed no such case (the differences were links the default lost by name, see "Tier 2"), so it is not built. Candidates: LinkFunctionalInterface, ShallowMethodLinkComputer and the analyzer's content checks read `fieldInfo().type()` |

## Risks

- **Verdicts move in stage 4, in both directions.** Conflation today both invents links and merges ones that
  should be apart; removing it can lose a link that was right by accident.
- **Memory.** Identities live as long as the table. Stage 2's lifetime decision bounds it; measure at stage 3.
- **Stored summaries.** A summary written before stage 5 has no identity. Either it is still read by name, or the
  stored results are regenerated; decide at stage 5.
- **Order dependence.** Every first-wins choice is a source of it. Stage 0 removes the known ones; the repeated
  runs at stages 0 and 5 are the check.
