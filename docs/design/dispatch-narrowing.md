# Dispatch narrowing in every layer: one cone (2026-11-30)

**Status: steps 1 and 2 implemented (2026-11-30).** Step 1, maddi-mod `998e67c6`: `DispatchCone`, on by default,
gate `NODISPATCHCONE`; `RECEIVERLEVEL` is the level rule alone; `DISPATCHNARROW` is gone. Step 2, `e9cd141f`: the ECI
links on by default again, gate `NOECILINKS` (§6). Decisions of 2026-11-30: one cone, default-on behind its own gate; scope as §3.4; order as §7.3.
Follows `spec-eventually-unmodified-parameter.md` §11 and `receiver-level.md`. Measurement: §6, probe
`DISPATCHPROBE`.

## 1. The problem

An abstract method's verdict is the union over all its implementations (`AbstractMethodAnalyzerImpl`). A call
on a receiver whose declared type `R` is narrower than the callee's declaring type can only reach the
implementations that dispatch selects for the classes below `R`. Taking the union there charges the caller
with modifications that cannot happen: `typeInfo.fullyQualifiedName()` is modifying because
`MethodInfoImpl.fullyQualifiedName()` is, although a `TypeInfo` receiver only ever reaches `TypeInfoImpl`'s.

The eventual layer narrows (§11, opt-in) and the plain layer does not, and the two then contradict each
other. In `AssignmentImpl.parameterizedType()` (`target.parameterizedType()`), the eventual walk narrows the
call, finds nothing to excuse, and writes no label set. The plain layer, still taking the union, calls the
method modifying. A modifying method without labels sinks `Expression` in `TestEventualRatchet`. That is why
`DISPATCHNARROW` is opt-in, and why the ECI links (`ECILINKS`) are too: they reveal modifications that only
a narrowed plain layer can excuse.

So narrowing has to be one decision taken everywhere at once: the link engine's modification of receivers
and arguments, the reachability pass (MODREACH, the authority after convergence), and the eventual layer.

## 2. What exists

Two cones, written separately, which disagree.

| | `ReceiverLevel` (plain layer, `RECEIVERLEVEL`, 2026-09-29) | `TypeEventualAnalyzerImpl.dispatchCone` (eventual, `DISPATCHNARROW`, 2026-11-29) |
|---|---|---|
| members | the callee's `IMPLEMENTATIONS` whose **declaring type** is `R` or below | for each **concrete program class** at or below `R`, the method dispatch selects (walk up its superclass chain) |
| inherited implementation | **missed**: unsound (below) | found |
| lambdas, method references | only those registered in `IMPLEMENTATIONS` | no narrowing when a functional interface sits at or below `R` |
| default method selected | counted if in `IMPLEMENTATIONS` | no narrowing |
| contracted callee (`@Modified`/`@NotModified`) | no narrowing | not checked |
| jar `R` | no narrowing | no narrowing (`R` must be a program type) |
| cache | none: recomputed per call site, per pass | per (callee, `R`), per analysis |
| used by | `MethodModification` (receiver, parameters); `ShadowModificationPass` E1/E2 edges | the eventual commit walks |

`ReceiverLevel` also carries the **level rule** (an hc-immutable receiver cannot be modified), which is not
dispatch, under the same gate.

**The unsoundness**, pinned by `TestReceiverLevelInheritedImplementation` (disabled):

```java
interface Named { String name(); }
interface Ty extends Named { }
abstract class Base implements Named { int count; public String name() { count++; ... } }
class TyImpl extends Base implements Ty { }            // inherits Base.name()
class TyOther implements Ty { public String name() { return "o"; } }
static int len(Ty t) { return t.name().length(); }
```

`IMPLEMENTATIONS(Named.name)` is `{Base.name, TyOther.name}`. `Base` is no `Ty`, so `ReceiverLevel`'s cone is
`{TyOther.name}`, non-modifying, and `t` comes out unmodified in both modes. `TyImpl` is a `Ty` whose `name()`
modifies. The dispatch cone walks `TyImpl` up to `Base.name` and sees it.

## 3. The design: one cone, three consumers

**3.1 `DispatchCone`** (link module, beside `ReceiverLevel`; the analyzer already depends on it). One
instance per analysis, taking over `noteProgram` from `TypeEventualAnalyzerImpl`.

- *Program.* Once per analysis, from the analysis order: the program's types, anonymous and local classes
  included. Index: for every type, the concrete classes at or below it, built in one pass over the classes
  and their supertypes (Σ supertypes, not classes × types).
- *Cone of a call of `m` on `R`.* For each concrete class `c` at or below `R`, `dispatchTarget(c, m)`: the
  first non-abstract `m` or override of `m` on `c`'s superclass chain. Cached per (`m`, `R`); the dispatch
  target per (`c`, `m`).
- *No narrowing* (returns null, the union applies), each one an existing rule of one of the two cones:
  `m` not a union over implementations; `R` the declaring type, not a program type, an array or a type
  parameter; a functional interface at or below `R`; a class whose chain selects no class method (a default
  method); `m` contracted; an empty cone.
- *Soundness.* Closed world over the program's classes, the assumption `IMPLEMENTATIONS` already makes. A
  library class cannot extend a program type it does not see.

**3.2 The plain layer.** `ReceiverLevel.coneImplementations` and `coneImplementationsForParameter` ask
`DispatchCone`, and the folds over the cone stay as they are: an undecided member counts as modifying, and
every member read is reported through `dependsOn`, so the worklist re-links the caller when the member
decides. `MethodModification` (receiver, parameters) and `ShadowModificationPass` (E1, E2) then agree by
construction. Also in the pass: the ☷ edges (`projectModificationIdenticals`, the iterator rule) are wired to
the callee today. Under narrowing they go to the cone too, or MODREACH re-charges what the engine excused.

**3.3 The eventual layer.** `dispatchCone` delegates to `DispatchCone`. The commit walks keep their
narrowing points (spec §11), and the plain verdict they meet is now the narrowed one, which removes the
`AssignmentImpl` contradiction.

**3.4 What stays a union.** Independence, the links of an abstract callee's summary, and the type-level
interface walk (`TypeImmutableAnalyzerImpl`). They are sound as unions; narrowing them is a later, separate step.

**3.5 Gates.**
- The cone rule moves out of `RECEIVERLEVEL` to its own gate. On by default, `NODISPATCHCONE` restores the union.
- `DISPATCHNARROW` follows it: on by default, off under `NODISPATCHCONE`.
- The level rule stays opt-in under `RECEIVERLEVEL`.
- `ECILINKS` becomes the default again once the ratchet holds with both on.

## 4. Convergence

Nothing new in kind. A narrowed verdict reads fewer implementations than the union, each one already
read by the union. The fold starts pessimistic (an undecided member is modifying) and only improves, as
the union's does. The extra dependency edges are the cone members, recorded already by `ReceiverLevel`. The
reachability pass gains no nodes: a narrowed call site gets edges from the cone members instead of from the
callee, at most `|cone|` edges where there was one.

## 5. Validation

- Unit: `TestReceiverLevelInheritedImplementation` (enabled), `TestReceiverLevel`, `TestDispatchNarrowing`, plus
  new pins for the `AssignmentImpl` shape (plain and eventual agree), a lambda below `R`, an anonymous class
  below `R`, a default method selected, and the ☷ iterator rule at a narrowed call.
- `TestEventualRatchet` at least three runs, on and off (it is unstable run to run).
- `TestShadowCloneBench` (divergences, reverse), the clone-bench and corpus ratchets, the gate.
- vavr, where `receiver-level.md` measured the cone rule: the verdict table again with the sound cone.

## 6. Cost

Measured 2026-11-30 on dogfood (`TestEventualRatchet`'s composed run, 9,951 elements). Every configuration ran
twice, interleaved, inside one `lab run` on the Mac, maddi-mod `6b0fd7da`. The probe `DISPATCHPROBE` (presence)
counts and times every cone computation; it changes nothing else. The rounds ran at different machine loads, so
compare configurations within a round.

| round | configuration | analysis | passes | ratchet |
|---|---|---:|---:|---|
| 2 | baseline | 64.1 / 64.2 s | 84 | pass |
| 2 | `RECEIVERLEVEL` (cone + level rule) | 74.1 / 80.2 s | 104 / 105 | **fail**: `NamedType`, `TypeInfo.$8` lost |
| 2 | `RECEIVERLEVEL` + `DISPATCHNARROW` | 74.7 / 81.0 s | 105 | **fail**: the same two |
| 3 | baseline | 59.3 / 60.0 s | 84 | pass |
| 3 | cone rule only (`RECEIVERLEVEL NORECEIVERLEVELRULE`) | 58.5 / 59.5 s | 81 | pass |
| 4 | cone rule + `DISPATCHNARROW` | 57.2 / 59.7 s | 81 | pass |
| 4 | cone rule + `DISPATCHNARROW` + `ECILINKS` | 64.5 / 65.9 s | 86 | pass |

What it says:

- **Computing cones costs nothing that matters.**
  - `ReceiverLevel`, uncached: about 220,000 calls per run, 70–100 ms in all; 18,000 of them apply, with a
    mean cone of 5 implementations against a union of 23–31.
  - The eventual layer's dispatch cone: 335 (callee, receiver type) pairs computed, 85–100 ms, plus 200,000
    cached lookups, 70–105 ms.
  - The sound cone of §3.1 does the eventual layer's computation once per pair, so a few hundred
    milliseconds per dogfood run.
- **Time is passes.** A pass costs about 0.7 s here. The prototype's +16–25% is 20 extra passes.
- **The extra passes come from the level rule, not the cone.**
  - The cone rule alone converges in 81 passes instead of 84, excuses 965 receiver calls (542 with the level
    rule), and keeps the ratchet.
  - The level rule reads `IMMUTABLE_TYPE` of receiver types, which decide late in the run, and costs both the
    passes and the two survivors. It belongs outside this change (§3.5).
- **Eventual narrowing adds nothing** on top of the cone rule: same passes, same time, and the ratchet holds.
  The contradiction of §1 is gone once both layers narrow.
- **ECI links cost 5 passes, +8–10%.** That cost is theirs (more links), not narrowing's, and with narrowing
  on the ratchet holds with them. It is the price of re-enabling `ECILINKS`, to be weighed separately.
- **The unsound case does not occur on dogfood.** The probe compares the two cones wherever both apply and found
  no dispatch cone with an inherited member that `ReceiverLevel`'s misses. So the sound cone should not change
  these numbers; the fix matters for correctness elsewhere (`TestReceiverLevelInheritedImplementation`).

**After step 1** (`998e67c6`, the sound cone, on by default): cone on and off interleaved, three each, on the Mac
while two other lab runs shared it, so the times are noisier than above.

| configuration | analysis | passes | ratchet |
|---|---:|---:|---|
| cone on (default) | 71.0 / 72.2 / 72.2 s | 81 / 82 / 82 | pass ×3 |
| `NODISPATCHCONE` | 66.6 / 69.8 / 75.6 s | 85 / 84 / 83 | pass ×3 |

The sound cone excuses more than the prototype's: 1,276–1,302 receiver calls and 178 parameters per run (the
prototype: 965 and 14). It applies at 192,500 of 2.25 million queries; a mean cone holds 3.6 implementations;
computing them takes 134–168 ms per run. `TestShadowCloneBench` is unchanged (142 reverse, 41 divergences).

**Step 2** (`e9cd141f`, ECI links on by default): on and off interleaved, three each, at the same machine load as
step 1's runs (the module tests and the vavr runs below shared the Mac).

| configuration | analysis | passes | ratchet |
|---|---:|---:|---|
| ECI links on (default) | 77.0 / 79.0 / 72.5 s | 86 / 85 / 85 | pass ×3 |
| `NOECILINKS` (step 1) | 66.3 / 74.6 / 61.7 s | 83 / 81 / 81 | pass ×3 |

About 4 passes, +13% on the means: the price of the links, as round 4 above measured. `TestShadowCloneBench` is
unchanged (142 reverse, 41 divergences).

**vavr** (main sources, `maddi-cli`, work ceiling 30M, MODREACH default), the three configurations one after another
in one `lab run` on the Mac, results compared element by element:

| | base (`NODISPATCHCONE NOECILINKS`) | step 1 (`NOECILINKS`) | step 2 (default) |
|---|---:|---:|---|
| wall time (build included) | 15.4 min | 14.4 min | 15.5 min |
| iterations (two analyses) | 51 + 59 | 51 + 59 | 51 + 59 |
| non-modifying methods | 3,244 | 3,296 | 3,296 |
| unmodified parameters | 3,553 | 3,664 | 3,658 |
| unmodified fields | 531 | 542 | 542 |
| hc-immutable types (`immutableType` 2) | 98 | 98 | 95 |

- **Step 1 only gains:** 51 methods non-modifying, 102 parameters and 10 fields unmodified (mostly `API.Match`'s
  `Case`/`Pattern` classes), nothing the other way, no type changes level.
- **Step 2 loses, honestly.** `HashMultimap`, `LinkedHashMultimap` and `TreeMultimap` hand their `back` map to
  `AbstractMultimap`'s constructor through `super(..)`, which stores it in a field that is computed modified in every
  configuration. Linked, the parameter reads modified too: 3 constructor parameters, the 3 `Builder`s drop from hc to
  final fields, and with them the independence of about 90 builder methods. `StreamModule.ConsImpl` and
  `AppendElements` pass `tail` the same way (`Stream.cons`'s `tailSupplier`, `Stream`'s independence). These verdicts
  were optimistic for want of the link (#150); the field's verdict is the weakness, not the link. In all, 4
  parameters and 3 types, plus about 160 independence verdicts that follow from them.

Not measured yet: the closed-core corpus.

## 7. Decisions

1. Make the cone rule default-on behind its own gate (`NODISPATCHCONE`), separate from the level rule, which
   stays opt-in under `RECEIVERLEVEL`? §6: the cone alone is free on dogfood; the level rule is what costs.
2. Scope as in §3.4: modification and the eventual layer now; independence and links later?
3. Order: first `DispatchCone` (sound) with the plain layer, and `DISPATCHNARROW` with it; then `ECILINKS`, at
   +8–10% on dogfood. Each step is judged on three ratchet runs, plus vavr and the gate.
