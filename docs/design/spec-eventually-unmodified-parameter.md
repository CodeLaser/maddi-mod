# Spec — `EVENTUALLY_UNMODIFIED_PARAMETER` (`@NotModified(after=…)` on parameters)

**Audience:** a fresh model implementing this without the 2026-07-23 session context. Companion to
`docs/design/handoff-eventual-interface-nonmodification.md` (Part B, the receiver twin) and
`docs/design/handoff-verification-residue.md` §7–§9 (why the honest modification state makes this the next
mechanism). **Status: IMPLEMENTED (2026-07-23, same session) — §8 below records what landed, the
measured outcome against §6, and the follow-on quests the measurements exposed.**
**Gate:** everything is behind `EVENTUALCLUSTER` (computation, consumption, propagation). The golden
rule for gated work applies: gate-off corpus FPDUMPs byte-identical by construction; prove it anyway.

---

## 0. TL;DR / the one mechanism

`EVENTUALLY_NON_MODIFYING_METHOD` (enm) says: *this method's modification of its RECEIVER is confined
to reads-through-eventual-fields; after the named marks have fired, calling it no longer modifies the
receiver.* The exact same statement is needed for a **parameter**:

> `EVENTUALLY_UNMODIFIED_PARAMETER` (eup), a `SetOfStrings` on a `ParameterInfo`: this method does
> not modify the argument's object graph EXCEPT through chains that an eventual verdict excuses —
> once every label in the set is committed **on the argument**, a call leaves the argument
> unmodified.

With eup, `commitLabels` can excuse handing a this-derived value (including bare `this`) to a helper
whose parameter is plainly `@Modified` — the shape that currently sinks the whole print/rewire family.

## 1. Motivation: the evidence from the honest (MODREACH) state

After the P3 shadow-pass redesign and the `@IgnoreModifications` sweep (commits `110695ec`…`84de3243`),
`Element` is unconditionally `@Immutable(hc=true)` gate-off, but under `MODREACH=1` six holdouts
remain, and they share one shape:

- `ParameterizedTypeImpl.print/fullyQualifiedName/descriptor/…` hand `this` to the static
  `ParameterizedTypePrinter.print(...)`.
- The printer's `parameterizedType` parameter is **honestly** `unmodified=false`: the printer calls
  `parameterizedType.typeInfo().isStatic()` → `inspection.get()` — the pre-mark modification of the
  *referenced* `TypeInfoImpl`, reached through the parameter's object graph.
- `TypeInfoImpl.isStatic()` itself already carries `eventuallyNonMod=[inspection]` — the receiver
  machinery has done its job. The information dies at the parameter boundary: nothing states "the
  printer stops modifying its argument once the argument's content is committed", so the caller
  (`print`) cannot be excused, `ParameterizedType` never gets its eventual verdict, and through
  `Element.print(Qualification)` the retraction cascades over the entire CST.

Same shape: `rewire(InfoMapView)` (the 17 remaining `infoMap` guard violations),
`Element.variableStream*` (stream helpers over this-derived content), and every future utility that
takes a CST object and reads it.

## 2. Semantics, precisely

For method `m` and its parameter `p` of type `P`:

- `eup(p) = L` (a non-empty set of labels) means: every modification `m` performs on `p`'s object
  graph is a chain that roots in `p` and is excused, under the eventual machinery, by the labels in
  `L`. **Labels are field names in `P`'s label space** — the same space `enm` uses for receivers:
  own eventually-immutable fields of `P` (or its cluster candidates), e.g. `inspection`, `typeInfo`.
- `eup(p) = ∅` is meaningful and is the property's vacuous-true: `m` touches `p`'s graph only
  harmlessly (this will coincide with plain `unmodified=true`; do not write ∅ — absence + plain TRUE
  already says it; write only non-empty sets, mirroring enm).
- No value = no statement (the parameter is modified in ways the machinery cannot excuse).
- The property is **additive and eventual-layer only**: it never overrides `UNMODIFIED_PARAMETER`,
  is invisible to the plain fixpoint and to MODREACH (which freezes only the three plain
  modification properties), and is written once per analysis like enm (TolerantWrite `set`).

## 3. Computation (in `TypeEventualAnalyzerImpl`, alongside `computeEventuallyNonModifying`)

For each analyzed method `m` (instance or static — static is the whole point) and each parameter `p`
with plain `UNMODIFIED_PARAMETER == FALSE`:

1. Re-run the body walk that `commitExcusedLabels`/`commitLabels` performs for the receiver, with the
   **root variable `p` instead of `this`**: collect every modification site (assignment through a
   `p`-rooted face; call whose receiver chain or modified argument roots in `p`).
2. Excuse each site with `commitLabels(ownerType = P's bestTypeInfo, expr, ctx)` where the
   "this-field" cases match **`p`-scoped FieldReferences** (`p.f` ↔ `this.f`), and `p` itself plays
   the bare-`this` role (candidate-owner rule applies when `P` is a cluster candidate). The existing
   `LocalContext` (freshness, local commit-map) machinery carries over unchanged — locals derived
   from `p` are `p`-derived.
3. Union the labels; any inexcusable site → no value. Write only when non-empty.

Implementation note: the cleanest cut is to parameterize the existing walk by a `root` (This vs a
specific ParameterInfo) rather than duplicating it; `rootedInFresh`, `handedOnValueSafe`,
`valueIsHarmless`, look-through and the ternary/cast unwraps are root-agnostic already.

## 4. Consumption (the `commitLabels` MethodCall/argument case)

Where `commitExcusedLabels`/`commitLabels` currently bails because a callee's parameter is plainly
modified and the argument is this-derived:

- If the callee's parameter carries `eup = L`, the call is excusable **iff every label in `L` is
  committable on the argument**, judged exactly like receiver labels: for argument = bare `this` of
  a candidate owner, `L ⊆` committable labels of the owner (they join the caller's enm set); for a
  this-field argument `this.f`, the labels must be committable on `f`'s type
  (`isEventuallyImmutableFieldType` route) and the caller's label is `f` (the receiver-labels rule:
  the field's own commitment covers its content's transitions — the §060 ride-along argument).
- The labels contributed to the CALLER are the translation of `L` into the caller's label space,
  identical to how `labelsOfReceiver` translates a field-rooted receiver chain today.
- Cluster provenance: if `L`'s committability leans on candidate assumptions, record witnessed
  assumption edges through the existing success-only buffers (`treatAsEventuallyImmutable` /
  `noteLabelInheritance`); the contraction then cascades correctly for free.

## 5. Propagation and the batch

- `AbstractMethodAnalyzerImpl`: union `eup` over implementations per parameter position, mirroring
  `methodEventuallyNonModifying` (weakest-common-guarantee union under the gate; a TRUE-unmodified
  impl parameter contributes nothing; a modified impl parameter without eup sinks the abstract's
  value). Call `noteLabelInheritance` for provenance, as enm does.
- FPDUMP: extend the `FPDUMP_PARAMS` param lines with ` eventuallyUnmod=[...]` (the separate gate
  keeps the corpus A/B format untouched).

## 6. Definition of done

- Unit: a `TestCommitLabels`-style fixture — a static helper `int size(T t) { return
  t.inspection().get().length(); }` over an eventual `T`; assert `eup(size:0) = [inspection]`, and a
  caller `int mySize() { return Helper.size(this); }` gains `enm = [inspection]`.
- Dogfood (composed `MODREACH=1 EVENTUALCLUSTER=1`):
  `ParameterizedTypePrinter.print(...):1:parameterizedType` gets a non-empty eup;
  `ParameterizedTypeImpl.print/fullyQualifiedName/descriptor` gain enm labels;
  `Element.print(Qualification)` leaves the unlabeled-holdout list; survivors strictly above the
  current **5**, retraction strictly below the current **63** (values at commit `84de3243`).
- Gate-off: corpus FPDUMPs byte-identical (all writes gated); full module suites green.

## 7. Edges and non-goals

- **Varargs**: apply per declared parameter; the varargs array itself is never committable (arrays
  are excluded from committability today) — expect no value there.
- **Generics**: labels name fields of the *declared* parameter type's best TypeInfo; if the concrete
  argument type differs (subtype candidate), the owner-candidacy rule already covers the receiver
  analog — reuse, do not invent new translation.
- **Constructors**: capture (`this.f = p`) is linking, not modification — out of scope; eup on
  constructor params only for genuine modification chains.
- **Non-goals**: no plain-layer or MODREACH changes; no contraction weakening; no attempt at
  `Qualification`-style parameters that are GENUINELY mutated by design (the printer's
  `qualification` accumulates imports — that one is honest modification and stays `@Modified`; only
  reads-before-mark qualify).

---

## 8. Implementation record (2026-07-23)

### 8.1 What landed

- **Property**: `PropertyImpl.EVENTUALLY_UNMODIFIED_PARAMETER` (`eventuallyUnmodifiedParameter`,
  `SetOfStrings`), registered in `PropertyProviderImpl` (codec support for free).
- **The root parameterization** (§3's "cleanest cut", taken literally): `TypeEventualAnalyzerImpl`
  gained a `WalkRoot(member, labelType, root)` record threading through the whole `commitLabels`
  family (`commitExcusedLabels`, `commitLabels`, `lambdaCommitLabels`,
  `methodReferenceCommitLabels`, `commitArguments`, `handedOnValueSafe`, `buildLocalContext`,
  `trackAssignment`, `referencesRootOrTracked`). `root == null` is the receiver walk
  (behavior-identical to the old `owner`-only code); `root == a ParameterInfo` is the eup walk,
  with `labelType` = the parameter's declared type and `member` staying the ANALYZED type (the
  witness assumer, so label provenance folds consumers correctly).
- **Two look-through extensions** the flagship chain required:
  - inlining an accessor body evaluates it **re-rooted at `this`** (inside the callee, `this` IS
    the root object) — `WalkRoot.inlineInto`;
  - **abstract-accessor bridge**: an abstract accessor on the bare root (an interface-typed eup
    parameter, or an inherited accessor in a receiver walk) inlines through its IMPLEMENTATIONS —
    every implementation must be a committable single-return, the union of the labels is the
    answer (implementation field names, the enm convention on interface methods).
- **Computation**: `computeEventuallyUnmodified` in the `go()` loop, per parameter, gated
  `EventualCluster.ENABLED`; honest-FALSE precondition per §3; conservative bails for parameter
  rebinding, stores through p-rooted faces, and p-derived capture into fields.
- **Consumption** (§4): in `commitArguments` — the bare root handed to a parameter carrying eup
  contributes the labels iff each is committable on the root's type (`labelsCommittableOnRoot`),
  **or** the callee parameter's declared type IS the walk's label type (same-label-space
  pass-through: the 5-arg → 6-arg printer overload forward; an interface label type has no fields
  to check, the check is deferred to the ultimate this-walk consumer). Provenance via
  `noteLabelInheritance(member, calleeOwner)`.
- **Propagation** (§5): `AbstractMethodAnalyzerImpl.parameterEventuallyUnmodified`, union over
  implementations, mirroring `methodEventuallyNonModifying`, gated.
- **FPDUMP_PARAMS**: ` eventuallyUnmod=[...]` appended when non-empty.
- **Annotation twins**: `DecoratorImpl` emits `@NotModified(after=…)` on parameters;
  `AnnotationToProperty` parses it back (honest floor `unmodified=FALSE` + the label set).
- **Unit test**: `TestEventuallyUnmodifiedParameter` — runs the COMPOSED analyzer
  (`setModificationViaReachability(true)` + gate), because the plain fixpoint freezes helper
  parameters optimistically `unmodified=TRUE` and eup only fires on an honest FALSE. Covers the
  §6 fixture (direct field read AND accessor route → `eup=[inspection]`; caller `mySize()` gains
  `enm=[inspection]`), the rebinding bail, and the gate-off no-op.

### 8.2 Measured outcome (composed dogfood, MODREACH=1 EVENTUALCLUSTER=1)

| metric | baseline `84de3243` | with eup |
|---|---|---|
| eup-labeled parameters | – | **265** |
| enm-labeled methods | 548 | **567** |
| modifying-unlabeled methods | 1382 | 1365 |
| survivors (`eventual=@`) | 5 | 5 (same set) |
| retracted | 63 | 63 |

- **§6 flagship: MET.** `ParameterizedTypePrinter.print(…):1:parameterizedType` (both overloads)
  = `eup=[typeInfo, typeParameter]`; `TypeNameImpl.typeName(…):0:typeInfo` = six labels — the §7.2
  evidence chain of the residue handoff, closed end-to-end. `ParameterizedTypeImpl.print` (both) /
  `fullyQualifiedName` / `descriptor` / `printFqn` / `printForMethodFQN` / `simpleString` /
  `toString` / `detailedString` / `mostSpecific` / `formalToConcrete`, and the matching
  `ParameterizedType` interface methods, all gain `enm=[typeInfo, typeParameter]`.
  `Variable.rewire` / `ParameterInfoImpl.rewire` join too. Net +21 enm.
- **§6 scoreboard: NOT met** — survivors stay 5, retraction stays 63,
  `Element.print(Qualification)` stays a holdout. But two survivors STRENGTHEN their level:
  `ModuleInfoImpl.ProvidesImpl`/`UsesImpl` go `@FinalFields(after=…)` → `@Immutable(hc=true)(after=…)`.
- **Two enm "losses" are honest corrections, not regressions**: the baseline's
  `Element.complexity()=[fieldInfo, inspection]` and `Element.translateComments()=[inspection]`
  were STALE OPTIMISTIC unions — their IMPLEMENTATIONS include `SwitchEntryImpl.complexity` /
  `TryStatementImpl.CatchClauseImpl.complexity`, honestly modifying-unlabeled in BOTH runs; the
  baseline's write-once union fired while those were still transiently `nonModifying=TRUE`
  (pre-modreach-downgrade). With eup shifting convergence timing, the batch now sees the honest
  state and correctly declines. (Write-once + downgrade-later is a known composed-mode wrinkle;
  the same mechanism, not new.)

### 8.2b Gate-off certification (the §0 golden rule)

Every write is gated `EVENTUALCLUSTER` (the ungated surfaces — property registration, the
`AnnotationToProperty` parameter arm, the `DecoratorImpl` emission — are inert without the
annotation resp. the property). Proven anyway, three-corpus A/B vs the `84de3243`-state dumps:
Fernflower = exactly the known `StatEdge.EdgeType.<init>(int)` flake line (both directions, nothing
else), Langchain4j = **0 lines**, Timefold = 6 lines, all inside the documented base-vs-base flake
envelope (`Testdata*Solution` independence + a `BiNeighborhoodsPredicate.$0` flip). Roll-calls
`tests="1" failures="0"`, dumps non-empty, `--rerun-tasks` forced. All four module suites green.

### 8.3 Why the cascade stops, precisely — the next quests

`ParameterizedTypeImpl`'s type verdict (and through it the big retraction cluster: the interface
`ParameterizedType` appears in almost every `ECRETRACT broken:` list) now dies on its REMAINING
modifying-unlabeled methods, which are new shapes, each a designed-mechanism decision:

1. **List-of-candidate-content fields** — `typesReferenced(nature, ds, visited)` bails on
   `this.parameters.stream()`: `parameters` is `List<ParameterizedType>`, and
   `fieldHoldsCommittableContent` rightly refuses a mutable `List` type. Excusing read-only
   stream/iteration chains over a final List field whose ELEMENT type is committable needs its own
   ride-along rule (and its own soundness argument: the list itself must never be mutated).
2. **The type-parameter-map family** — `initialTypeParameterMap`/`forwardTypeParameterMap`/
   `concreteSuperType`/`replaceByTypeBounds`: recursive map-building over `parameters` content.
3. **`rewire(InfoMapView, Map)`** and `withNullable` (fresh-copy constructors reading own state).

`Element.print(Qualification)`'s abstract union needs ~51 print implementations excused — those
bodies run through `OutputBuilder` chains and the printer interfaces (`TypePrinter`,
`MethodPrinter`), and mostly hit shape 1/2 again. eup is a necessary ingredient (it closed the
static-helper hop) but not sufficient for the print union.

---

## 9. §8.3 item 1 IMPLEMENTED — the container ride-along (2026-07-23, same day)

### 9.1 The mechanism (all gated `EVENTUALCLUSTER`)

The §060 ride-along one indirection deeper, granted **per site** rather than at the field level,
because a mutable wrapper never commits and its bare value is never safe to hand out
(`fieldHoldsCommittableContent` stays strong-only — that refusal is what poisons wrapper-aliasing
locals):

- **Read position** (`containerReadThroughLabels`): a call on a root-scoped final container field
  of committable content (`children.get(0)`, `parameters.stream()`) commits after the field's
  label, provided the read is non-modifying AND not `@Dependent` (an `iterator()`/`subList()` view
  shares the wrapper's accessible layer and could mutate it downstream), and
  `ownerNeverMutatesWrapper` holds: no own non-construction code calls a modifying method (or
  holds a method reference to one) with the field as receiver, on any instance. `UNMODIFIED_FIELD`
  cannot serve here — it is deep, and the pre-mark element modification being excused is exactly
  what makes it FALSE.
- **Argument position** (`containerArgumentLabels`): the bare wrapper handed to a callee that
  provably does not mutate it (`UNMODIFIED_PARAMETER`) and retains at most element content
  (independent/hc parameter), or — `@Dependent` — stores it only into fields that are themselves
  qualifying containers. For CONSTRUCTORS the plain properties cannot answer (a capturing ctor's
  parameter reads modified and `@Dependent` even for a defensive copy), so
  `ctorHandlesWrapperSafely` asks the body directly: non-modifying reads only, onward handoffs to
  unmodified+non-dependent parameters (`List.copyOf`), direct captures only into qualifying
  container fields; a local alias refuses.
- **ConstructorCall sites now visited**: the enm and eup walk visitors excuse `ConstructorCall`
  nodes with the full `commitLabels` value discipline (previously they were ignored entirely — a
  genuine capture hole: `new Foo(this.mutableThing)` cost nothing). This is the one
  strictness-increasing edge of the round.
- Consumption composes: `labelsCommittableOnRoot` accepts container labels
  (`containerContentCommittable`), so eup labels naming container fields translate at bare-this
  sites.

Unit pins in `TestCommitLabels` (`INPUT_CONTAINER`): `firstSize=[children]`,
`copyish=[children, inspection]` (ctor handoff via `List.copyOf`), `rawAppend=∅` (mutable element
type), `poolFirstSize=∅` (owner mutates the wrapper), gate-off dormant.

### 9.2 Measured outcome (composed dogfood; run-to-run FPDUMP noise ~28-30 lines applies)

| metric | `84de3243` baseline | + eup (§8) | + container ride-along |
|---|---|---|---|
| enm-labeled methods | 548 | 567 | **663** |
| eup-labeled parameters | – | 265 | 311 |
| modifying-unlabeled | 1382 | 1365 | **1273** |
| survivors | 5 | 5 | **6** |
| retracted | 63 | 63 | 66 |

- `ParameterizedTypeImpl.typesReferenced = [parameters, typeInfo, typeParameter]` — the §8.3-1
  flagship; `replaceByTypeBounds`/`withNullable` excused via the argument-position rule; the only
  remaining FALSE-unlabeled members of `ParameterizedTypeImpl` are its constructor and an
  anonymous supplier. **`ParameterizedTypeImpl` forms its own eventual verdict for the first
  time** — the contraction then retracts it on its lean on the `MethodInfo` INTERFACE
  (`ECRETRACT … <- broken: [api.info.MethodInfo]`): the frontier has moved from method excusal to
  the interface clique.
- Survivors 6: `Element.TypeReference` + `ElementImpl.TypeReference` join;
  `ParameterizedTypePrinter.TypeAndParameters` drops out by pure cascade this run (empty broken
  list — survivor-set churn at the margin is within the known run-to-run envelope).
- vs the certified baseline: enm **+122 / −7**; the 7 losses (`*Impl.rewire` ×5,
  `InlineConditional(Impl).Builder.build` ×2) are labels that rested on ConstructorCall sites
  being invisible — honest corrections, same class as §8.2's stale unions.
- Retraction 63→66: MORE optimistic verdicts now form before the interface clique kills them —
  movement toward the endgame, not away.

### 9.3 The next front, measured

Root broken candidates by lean count (never form a verdict; `EC_RETRACT_DEBUG` on the composed
run): `api.info.MethodInfo` 19, `ExpressionImpl` 19, `Element` 9, `TypeInfoImpl` 8,
`StatementImpl` 8, `ParameterInfo.Builder` 7, `VariableImpl` 6, plus the Builder interfaces and
the long tail of expression/statement interfaces. Breadth work: each needs its remaining
modifying-unlabeled methods excused (`rewire`/`translate`/print families — shapes 1–3 again, plus
the noted look-through gap for CONCRETE superclass-declared accessors like `StatementImpl
.comments()`, which neither the same-class inline nor the abstract bridge covers today).

---

## 10. DRAFT (2026-11-29, for review): capture — the eventually unmodified field

**Status: design only, nothing implemented.** Revisits §7's "Constructors: capture is linking, not
modification — out of scope".

### 10.1 Why now

maddi-mod `77050cec` links `this(..)` / an explicit `super(..)` as a call on `this` (on by default, gate
`NOECILINKS`; opt-in from 2026-11-29 until dispatch narrowing reached the plain layer, `dispatch-narrowing.md` step 2).
A delegating constructor's parameter now carries the storing constructor's link, so it reads
`@Modified` exactly when the field it lands in is `@Modified`, as it always should have. The field is
often honestly `@Modified` before the mark: `ParameterizedTypeImpl.typeInfo` and `.typeParameter` are
read through `inspection.get()` (`EventuallyFinalOnDemand`, `@NotModified(after = "isFinal")`). About 55
CST methods that build a fresh object through a public delegating constructor became modifying:
`copyWithOneMoreArray`, `copyWithArrays`, `asSimpleParameterizedType`, `isAssignableFrom`
(`new IsAssignableFrom(runtime, this, other).execute()`), and so on. `TestEventualRatchet` drops
`ParameterizedType`, `Info` and `MethodInfo` below `@Immutable(hc=true)` after the mark.

Traces (`EC_SITE_DEBUG`) of two of those methods:

- `copyWithOneMoreArray`: the `ConstructorCall` branch of `commitLabels` must commit each argument on its
  own. `this.typeParameter` is not committable in most iterations (`CC arg 1 bail`), so no enm.
- `isAssignableFrom`: the walk passes, but with labels `[]`. Bare `this` passes on the self-assumption,
  label-less, and an empty enm is never written. §4 turns exactly this label-less excusal into named
  labels for METHOD calls (the callee parameter's eup); a constructor call never asks.

Both need the same missing fact: once a constructor has stored its argument in a field, which labels end
the fresh object's modifications of it.

### 10.2 The property: `EVENTUALLY_UNMODIFIED_FIELD` (euf)

A `SetOfStrings` on a `FieldInfo` `g` of class `C`, with declared type `G`:

> `euf(g) = L` (non-empty): every modification that `C`'s code performs on the object graph held in
> `g`, on any instance of `C`, is a chain rooted in that field and excused by the labels in `L`. Labels
> are field names in `G`'s label space, as for eup.

- Only meaningful when `UNMODIFIED_FIELD == FALSE`; never written empty. Same write-once regime as enm
  and eup; eventual layer only, all writes gated.
- **Scope (first cut):** `g` private, final, non-static, and not `@IgnoreModifications` (that one is
  already disclaimed). Private makes "`C`'s code" a closed set: the methods of `C`'s primary type tree,
  nested and anonymous types included.
- **Handing the value out is not a modification by `C`.** A getter returning `g`, or `g` passed to a
  callee's unmodified parameter, does not count. Whoever receives the value is judged at their own site,
  and the link (dependent return) attributes that modification to them. This is the eup semantics
  ("modifications this method performs"), lifted from one method to a field's whole owner.

### 10.3 Computation

The eup walk (§3, `WalkRoot`) gains a third root kind: a field. `WalkRoot.ofField(C, G, g)` treats every
`FieldReference` to `g` as the root, whatever its scope. `this.g`, `that.g` and `o.g` all count: the
"on any instance" rule of `ownerNeverMutatesWrapper`, because a method of another instance can modify
the captured value as easily as the fresh object's own methods. Per method of `C`, constructors
excluded:

1. Visit the body as the eup walk does: modification sites rooted in the field's value; locals derived
   from it; lambdas through `lambdaCommitLabels`.
2. Excuse each site with `commitLabels` in `G`'s label space, as the parameter walk does with `p`. A call
   `g.m()` with enm(m) = `[inspection]` contributes `inspection`.
3. Bail on: assignment through a root-rooted face; capture of the root into another field (out of scope
   for the first cut); an anonymous or local class body that references `g` (conservative).

euf = the union over the methods, or no value on any bail. The cost per field is one pass over `C`'s
methods; it is cached, like `wrapperStableCache`.

### 10.4 Constructor parameters: eup for capture

In the eup walk for a constructor's parameter `p`:

- **Capture.** `this.g = p` (behind casts, a ternary branch or an `@Identity` forward, as
  `assignsParameter` already unwraps), with `g` in the 10.2 scope, contributes `euf(g)` instead of
  bailing. It needs the same-label-space condition as §8.1's pass-through: `G` is the walk's label type,
  or `p`'s type is a subtype of `G`. If `euf(g)` is absent, bail as today.
- **Delegation.** A `this(..)` or `super(..)` statement (`ExplicitConstructorInvocation`) that passes `p`
  at position `i` contributes `eup(target constructor's parameter i)`, under the same pass-through rule.
  Today the walk does not see this statement at all.

`ParameterizedTypeImpl(TypeInfo)` then gets eup = `euf(typeInfo)` through its chain of `this(..)`
calls, and `IsAssignableFrom(Predefined, ParameterizedType, ParameterizedType)` gets
`eup(1) = euf(target)`.

### 10.5 Consumption at `new C(args)`

In the `ConstructorCall` branch of `commitLabels` (§9.1), an argument whose own commitment fails, or
succeeds without a label (bare `this` on the self-assumption), consults the constructor parameter's eup
exactly as `commitArguments` does for a method call (§4): `labelsCommittableOnRoot` for bare `this`;
for `this.f`, the caller's label is `f` when `L` is committable on `f`'s type. Provenance goes through
`noteLabelInheritance` as for eup today. The container ride-along keeps priority where it applies.

`copyWithOneMoreArray` then excuses `this.typeParameter` after `typeParameter`, and `isAssignableFrom`
excuses `this` after the labels in `euf(IsAssignableFrom.target)`.

### 10.6 Soundness

- The fresh object is exactly `C`: an anonymous `ConstructorCall` is refused already, so no subclass
  can add code that touches `g`.
- Private `g`: no code outside `C`'s primary type tree reads the field directly. Everything else
  reaches the value only after `C` handed it out, and is judged where it receives it.
- Any instance: a method of `C` acting on another instance's `g` is in the walk (10.3).
- Cluster: euf leans on the same candidate assumptions as enm and eup (its callee enm sets), recorded
  through the success-only buffers, so the contraction retracts it like the others.

### 10.7 Risks

- **Recursion.** `IsAssignableFrom`'s methods call `target.isAssignableFrom(..)` and build new
  `IsAssignableFrom(runtime, target, bound, cache)` objects. Then euf(target) needs enm of
  `ParameterizedType` methods, whose enm needs euf(target). The walk's self-call exemption covers direct
  recursion only. A cycle through a field may need the fixpoint hypothesis made explicit: assume euf
  while it is being computed, witnessed, and retracted by the contraction.
- **Convergence.** Each euf adds leans. `60786352` showed what a lean refused in some iterations does
  (`TypeInspection` seed versus refused): the verdict never settled. euf on a `TypeParameter` field
  will meet the same oscillation, since `TypeParameter` is a survivor but not a candidate.

### 10.8 Gates and definition of done

- Gates: `NOFIELDEUP` (euf computation and capture contribution), `NOECIEUP` (delegation),
  `NOCTORARGEUP` (consumption at `new C(..)`), all inside `EVENTUALCLUSTER`.
- Unit, composed analyzer as in `TestEventuallyUnmodifiedParameter`, over an eventual `T` with an
  on-demand `inspection`:
  - `Holder { private final T t; Holder(T t) { this(t, 0); } private Holder(T t, int x) { this.t = t; }
    int size() { return t.size(); } }` gives `euf(t) = [inspection]`, eup = `[inspection]` on both
    constructors' `t`, and a method of `T` doing `return new Holder(this).size();` gains
    `enm = [inspection]`.
  - The copy shape: a method of `T` returning `new T(this.inner, …)` through a delegating constructor is
    excused after `inner`.
  - Negatives: a `Holder` method that genuinely mutates `t`; `Holder.poke(Holder o) { o.t.mutate(); }`;
    an anonymous class touching `t`. Each gives no euf, so the caller gets no enm.
  - Gate-off and `EVENTUALCLUSTER`-off: dormant.
- Dogfood: `TestEventualRatchet` passes with ECI links on (the default since 2026-11-30), keystones at or above
  `@Immutable(hc=true)` after the mark.

---

## 11. Dispatch narrowing in the eventual walks (2026-11-29)

**Status: implemented in the eventual layer only, opt-in `DISPATCHNARROW` (inside `EVENTUALCLUSTER`).** Narrowing
the eventual layer alone leaves an excuse empty where the plain layer, still taking the union, says modifying:
`AssignmentImpl.parameterizedType()` is `target.parameterizedType()`, non-modifying on a `VariableExpression`
receiver, so its walk finds nothing to excuse, the empty set is never written, and `Expression.parameterizedType()`
loses its abstract union (`TestEventualRatchet` drops `Expression`). Recomputing such an excuse without narrowing
made it worse (`Info`, `MethodInfo`, 3 of 3 runs). On by default once the plain layer narrows too.

An abstract method's verdict is the union over all its implementations. `ParameterizedTypeImpl`'s euf walk
for `typeInfo` (§10) gave up on `typeInfo.fullyQualifiedName()` and `typeInfo.asParameterizedType()`: the
callees are `Info.fullyQualifiedName()` and `NamedType.asParameterizedType()`, modifying because
`MethodInfoImpl`'s and `TypeParameterImpl`'s implementations are. On a receiver whose declared type is
`TypeInfo`, only `TypeInfoImpl`'s implementations can run, and they are non-modifying.

- **The cone.** For a call of abstract `m` on a receiver of declared type `R` (`R` narrower than `m`'s
  declaring type): the methods that dispatch selects for every concrete class of the program at or below
  `R`, walking each class's superclass chain to the first concrete override of `m`. The program's classes
  include anonymous and local classes; the list is taken once per analysis from the analysis order.
- **No narrowing** when `R` is not a program type (library implementations unknown), when a functional
  interface sits at or below `R` (lambdas and method references implement it without a class), when a class's
  chain has no concrete override (a default method), or when the cone is empty.
- **The verdict.** Non-modifying when every cone method is; otherwise the eventual excuse is the union of the
  cone methods' enm, each modifying one carrying labels (implementation field names, the abstract-union
  convention).
- **Soundness.** Closed world over the program's classes, the same assumption `IMPLEMENTATIONS` makes; a
  library class cannot extend a program type.
- **Where.** The receiver-call sites of the commit walks: the enm visitor, the rooted walk (eup, euf), the
  root-accessor value position, and the committed-receiver chain. In the rooted walk narrowing only ever
  turns a call non-modifying, so no existing promise is lost.
- **Not here: the plain layer.** The link engine, the fixpoint and the reachability pass keep the union, so
  plain modification verdicts are unchanged. Narrowing there (per call-site dispatch in summaries, per
  receiver-type nodes in the reachability graph) is a separate decision.
  Design and cost: `dispatch-narrowing.md` (one cone for both layers; `ReceiverLevel`'s cone rule is the
  plain layer's existing narrowing).

Unit pin: `TestDispatchNarrowing`.
