# Linking — a working manual

A practical, session-to-session reference for the `maddi-modification-link` module: what linking is *for*, how the
pieces fit, the notation, the central class (`LinkMethodCall`), how to probe/test it, and the known rough edges.

It complements two existing docs — read them alongside this one:
- **`README.md`** (this module): the authoritative list of link natures and the fixpoint operator table.
- **`src/main/java/io/codelaser/maddi/modification/link/vf/virtual-fields.md`**: the `§` virtual-field / hidden-content model.
- Vocabulary of *mutable / immutable / independent / accessible vs hidden content* lives in the `road-to-immutability`
  asciidoc (authoritative for terminology).

---

## 1. What linking is for

Linking answers one question at every expression: **how do the variables here relate to one another, with a view to
proving or disproving modification and immutability?** A link is a triple `(from, linkNature, to)`. The set of links
for a method is summarized as its `MethodLinkedVariables` (mlv): how the **return value**, **parameters**, and **object
(receiver)** relate, plus which of them are **modified**.

Downstream, the analyzer uses this to decide `@NotModified`/`@Modified`, `@Independent`, and immutability. Linking
itself does not decide those — it produces the relational substrate.

---

## 2. The pipeline

```
parse (openjdk or maddi parser) → CST
   └─ PrepAnalyzer (maddi-modification-prepwork)   per method: VariableData (assignments, reads, scopes),
                                                    and the method's own MethodLinkedVariables (mlv) "summary"
        └─ LinkComputer / LinkComputerImpl (this module)
             per method body, statement by statement (doBlock/doStatement),
             expression by expression (ExpressionVisitor),
             applying each callee's mlv at the call site (LinkMethodCall)
             → the method's METHOD_LINKS (its own mlv), reached by a fixpoint
```

- **PrepAnalyzer** is upstream; it must run before LinkComputer (`new PrepAnalyzer(runtime, opts).doPrimaryType(t)`).
- **LinkComputerImpl.doMethod(mi)** computes one method's mlv; **doPrimaryType** does a whole type (with recursion via
  `recurseMethod`, guarded by `RecursionPrevention`). Results are stored in `analysis()` under `METHOD_LINKS`.
- A method's own mlv is reached by a **fixpoint propagation** over the link graph: the generic
  `impl/graph/IncrementalFixpointEngine` (facts, witnesses, incremental removal) runs under the domain
  graph of `impl/linkgraph/` (`LinkGraph` is the per-statement commit driver), combining link natures with
  a binary operator (see README table). The shared-variable collapse and its reconstruction are described
  in `sv-reconstruction-techniques.md`. The `LinkComputer.Options.Engine` option is vestigial: this is the
  only engine.
- **Alternatives are linked apart, then joined** (since 2026-09): the then- and else-blocks of an if/else each
  start from the graph as it stood before the statement; afterwards the graph is the union of the states they end
  in (plus the state before, without an else). A variable stays in an assignment group only when every alternative
  puts it there (`IdSharedVariables.planJoin`; evicted members keep detached provenance). Gate `NOFORK` restores
  sequential linking; switches, loops and `try` are linked sequentially, the old-style switch fork being opt-in
  (`SWITCHFORK`) until the defects it exposes are fixed (CodeLaser/maddi-mod#72).
- **Work ceiling**: a method whose closure costs more than `-Dmaddi.workCeiling` edge visits (10M; `NOWORKCEILING`)
  throws `DegradedAnalysisException`, keeps its shallow summary and is marked `DEGRADED_ANALYSIS_METHOD`; the
  analyzer reads a degraded method pessimistically. `LINKWORK` lines (above `-Dmaddi.workReport`) name the
  expensive methods. The cause is usually a saturated closure (`docs/roadmap/handoff-saturated-closure-collapse.md`).
- The analyzer skips a method's link computation when nothing it read during the previous one has changed
  (the link cache, CodeLaser/maddi-mod#76), and records which summaries a computation read
  (`LinkComputer.recordSummaryConsumption`) to wake the right consumers in its worklist.

---

## 3. Data model (key types)

- **`Result`** (`impl/Result.java`) — the output of visiting an expression. Fields:
  - `links` (`Links`) — the *primary* link set (its `primary()` is the expression's main variable).
  - `extra` (`LinkedVariables`) — links about *other* variables touched (a `Map<Variable,Links>`).
  - `modified` (`Map<Variable,Set<MethodInfo>>`) — variables modified, and by which method call.
  - plus `evaluated` (the possibly-rewritten expression), `casts`, `writeMethodCalls`, `variablesRepresentingConstants`.
  - `merge`, `addModified`, `copyLinksToExtra`, `moveLinksToExtra`, `expandFunctionalInterfaceVariables`.
- **`MethodLinkedVariables`** (mlv) — a method's summary: `ofReturnValue()` (a `Links`, primary is a `ReturnVariable`),
  `ofParameters()` (a `List<Links>`, one per formal parameter), `modified()` (a `Set<Variable>`), `translate(tm)`.
  `sortedModifiedString()` gives a stable string of the modified set (used heavily in tests).
  - `assigned()` (a `Set<Variable>`, `sortedAssignedString()`) — own-field **slots written** by the method:
    fields on a recursively-`this` scope chain that are assignment targets (`this.i = 3`, `i++`, `d.j = 1`),
    directly or transitively through calls on `this`/own-field receivers. Orthogonal to `modified()`, which
    tracks **object** modification: a slot write only puts the *scope chain* in `modified()`, and
    `list.add(x)` puts `this.list` in `modified()` but nothing in `assigned()`. Union them for "all own
    fields touched". Sources: prepwork's per-variable assignment record (swept in
    `LinkComputerImpl.go()`), plus callee summaries rehomed at the call site (`ExpressionVisitor.methodCall`).
    Not populated across `this(...)`/`super(...)` (ECIs are not evaluated). On the wire it is a trailing
    `["A", …]` entry in the `methodLinks` encoding, present only when non-empty (old files decode as empty).
- **`Links` / `Link` / `LinkNature`** — a `Link` is `(from, linkNature, to)`; `Links` is a set with a `primary()`.
  Two provenance bits, set at emission (`WriteLinksAndModification`) from registries the `Graph` keeps:
  `mediated()` (produced through a cast or pattern binding) and `derived()` (a product of the closure or the
  shared-variable reconstruction, as opposed to a link the statement's own evaluation inserted; the nullability
  pass reads the direct ones and composes them itself). Neither is encoded. Under `Options.nullConstantReturns`
  a null constant composes only as `x ← $_ce` (`LinkComputerImpl`, `nullOnlyAssigned`).
- **Variable kinds you will meet** (important for reading link output):
  - `ParameterInfo` (`0:box`, `1:x` — the index prefix), `FieldReference` (`box.t`, `this.myBox`), `This`,
    `DependentVariable` (array access `arr[0]`, `boxes[0]`), `ReturnVariable`.
  - synthetic/marker: `IntermediateVariable` (return-value/parameter placeholders `$__rv`, `$_..`),
    `FunctionalInterfaceVariable` (`Λ`/`$_fi`), `AppliedFunctionalInterfaceVariable` (`$_afi`),
    `ObjectCreationVariable`, `MarkerVariable`, and the `§`-virtual-field variables (see virtual-fields.md).

---

## 4. Notation cheat-sheet (how to read link strings)

The `toString()` of an mlv is `[<param links>] --> <return links>`, e.g. `[0:box*.t←1:x*, 1:x*→0:box*.t] --> -`.

- **Link natures** (full list + combination table in `README.md`):
  identity `≡`; element level `∈` (is element of) / `∋` (contains as member) / `⊆` / `⊇` / `~` (shares elements);
  field level `≺` (is field of) / `≻` / `≈`; object graph `≤` / `≥` / `∩`; decoration (functional interfaces)
  `↗` (is decorated with) / `↖` (contains decoration); assignment `←` (assigned from) / `→` (assigned to).
- **`*`** after a variable = it is (or may be) **modified** at that point (e.g. `box*`, `this.myBox*.t`).
- **`0:` / `1:`** = parameter index; **`.t` / `.a`** = a field; **`[0]`** = array access; **`§…`** = a virtual field
  / hidden content (e.g. `§xs`, `§es`, `§m`); **`∈∈`** = element-of-element (nested).
- **`$__rv`** return-value intermediate, **`$_ce`** constant expression (a literal/constant value; `MarkerVariable.constant`;
  the null constant is one), **`$_v`** some value, **`$__sv_`** a shared variable (an assignment group's representative;
  never in a summary), **`$_fi`** functional-interface variable, **`$_afi`** applied-functional-interface, **`Λ`**
  functional-interface marker.
- **`☷`** after a `≡` between `§m` faces: the identity survived the named modifying methods (print-only, summaries).
  **`∈?`/`∋?`**: tentative element relations.
- `[-]` = one parameter with no links; `[-, -]` = two; `--> -` = no return links.

---

## 5. `LinkMethodCall` — the central class

> The single most important class. It applies a callee's `mlv` to a concrete call site, translating the callee's
> formal `this` / parameters / return into the actual object / arguments / return, and emits the links.

Entry points (called from `ExpressionVisitor`):
- **`constructorCall(cc, object, params, mlv)`** — `new T(...)`. Copies arg links into `extra`, computes
  param→object links (`parametersToObject`), optionally records an `ObjectCreationVariable`.
- **`methodCall(methodInfo, concreteReturnType, object, paramsIn, mlv)`** — the core. Order:
  1. `expandParams` — expand functional-interface arguments *when the callee will actually invoke them* (external
     library, or a param link/return targets an `AppliedFunctionalInterfaceVariable`).
  2. `copyParamsIntoExtra` — non-functional-interface arg links flow into `extra`.
  3. **return value** links, three cases:
     - `samOfFunctionalInterface` — the call *is* the SAM of a standard functional interface (`apply`, `accept`…):
       decorate the object with an `AppliedFunctionalInterfaceVariable`.
     - `objectToReturnValue` — normal: walk `mlv.ofReturnValue()`, translate `this`+params→actuals; functional-interface
       arms go through `translateHandleFunctional`.
     - empty return.
  4. **object vs static**:
     - receiver present → `parametersToObject` (how arguments flow into the object; consumer-style FI params handled
       via `LinkFunctionalInterface`).
     - static (no receiver) → `linksBetweenParameters` (argument↔argument, incl. varargs fan-out via `downgrade`)
       and `appliedFunctionalInterfaces`.

Helper map: `objectToReturnValue`, `parametersToObject`, `linksBetweenParameters` / `addCrosslink` / `downgrade` /
`varargsLinkNature`, `samOfFunctionalInterface` / `appliedFunctionalInterfaces` / `translateHandleFunctional`,
`addThisHierarchyToObjectPrimaryToTmBuilder` (maps `this` and supertypes' `this` to the object primary — this is how
inherited-method receivers and `this.field` chains resolve).

**Behavioral spec:** `src/test/java/.../impl/TestLinkMethodCall.java` is the readable, parse-once
(`@TestInstance(PER_CLASS)`) specification-by-example. It uses self-contained holders (`Box<T>` one field,
`Pair<A,B>` two, `Triple<P,Q,R>` three, `SubBox extends Box`) so each test isolates one path. Start there to see the
exact links for: constructors (arg→field, multi-arg, generic factory, from-accessors); accessors/receivers
(field→return, static-receiver, inherited, `this.field` chain, nested `Box<Box<X>>`, array-index, 2-D array,
multi-field selectivity, identity pass-through, fluent/`this`-returning); mutations (arg→field with modification,
returns-`this`, no-arg modifier, holder-in, two-arg setter, field/array/nested receivers); static param↔param
(incl. varargs fan-out).

**Hardening already applied** (behavior-preserving unless noted):
- Removed a dead duplicated-`if` branch in `parametersToObject` (the from-side param→object case is deliberately
  *not* handled — activating a plausible variant breaks `TestForEachMethodReference`/`TestStreamBasics`).
- `downgrade` reworked: the plural-name logic (`vs`→`v`, with its `endsWith("s")` assert) now applies **only to
  multi-dimensional** varargs; a single dimension (`T... vs`) or an already-indexed element (`vs[0]`, a
  `DependentVariable`) resolves to the actual argument. Previously it *crashed* on single-dim `LocalVariable` varargs
  and on `vs[0]`.

---

## 6. Actual linking behavior — worked examples

This is the section to internalise. All examples are real, current output (`method :: <mlv> MOD[<modified>]`); they
come in **Box/List pairs** so you can see the *same relationship* expressed over a source type and over a JDK type.

### 6.1 Two field models: concrete `.t` vs virtual `§xs`

A link names a *place inside* a variable. How that place is named depends on whether the analyzer can see the type's
fields:

- **Source / seen types (`Box<T>` with `private T t`)** — the field is visible, so links name it directly: `box.t`,
  `pair.a`, `bb.t.t`. `Box` holds **one** value.
- **Abstract / shallow-analyzed types (`List<X>`, most JDK types)** — no field is visible. Their contents are a
  **virtual field** (hidden content), written `§xs` for a collection's elements (`§es`, `§kvs`, `§m` for the
  modification marker — see `vf/virtual-fields.md`). `List` holds **many** elements, so `§xs` is *multi-element*.

That single/multi distinction drives which link nature appears. `Box` (one value) tends to use assignment/identity
(`←`, `→`); `List` (many elements) uses element relations (`∈`, `∋`, `~`, `⊆`). Otherwise the shapes are identical.

Reading aids: `*` after a variable = *modified there*; a link and its **reverse** usually both appear
(`a←b` alongside `b→a`, `x∈y` alongside `y∋x`) — that is expected, not duplication.

### 6.2 Accessor — the container's content flows to the return value

```
Box:   X read(Box<X> box) { return box.get(); }     ->  [-] --> read←0:box.t
List:  X get(List<X> list){ return list.get(0); }   ->  [-] --> get∈0:list.§xs
```
`box.get()` returns *the* field value → `read ← box.t` (return **assigned from** the single field). `list.get(0)`
returns *one of many* elements → `get ∈ list.§xs` (return **is an element of** the hidden content). No `*`: neither
call modifies anything.

### 6.3 Mutator — an argument flows into the container, which is modified

```
Box:   void set(Box<X> box, X x){ box.set(x); }      ->  [0:box*.t←1:x*, 1:x*→0:box*.t] --> -   MOD[…:0:box, …:1:x]
List:  void add(List<X> list, X x){ list.add(x); }   ->  [0:list*.§xs∋1:x, 1:x∈0:list*.§xs] --> -  MOD[…:0:list]
```
Both put the argument *inside* the receiver and mark the receiver modified (`box*`, `list*`). Box: `box.t ← x` (the
one field is assigned from x). List: `list.§xs ∋ x` (x becomes a member of the hidden content). Each shows the
reciprocal (`x→box.t`, `x∈list.§xs`). Note Box also marks `x` modified (its content is now reachable-and-mutable via
`box`); the shallow List summary marks only `list`.

### 6.4 Construction / copy — the new object shares the source's content

```
Box:   Box<X> make(X x){ return new Box<>(x); }            ->  [-] --> make.t←0:x
Box:   Box<X> makeFromGet(Box<X> b){return new Box<>(b.get());} -> [-] --> makeFromGet.t←0:b.t
List:  List<X> copy(List<X> l){ return new ArrayList<>(l); }->  [-] --> copy.§xs⊆0:list.§xs
```
The constructor's return value is the new object; its content is fed from the arguments. `make.t ← x` (field from
argument). `copy.§xs ⊆ list.§xs` (the copy's elements are a **subset of** the source's — a copy *shares* elements,
it does not clone them deeply).

### 6.5 Static, argument-to-argument (`linksBetweenParameters`)

```
Box:   static <T> void transfer(Box<T> from, Box<T> to){ to.set(from.get()); }
                 ->  [0:from.t*→1:to*.t, 1:to*.t←0:from.t*] --> -   MOD[…:0:from, …:1:to, from.t]
List:  boolean addAll(List<X> dst, List<X> src){ return dst.addAll(src); }
                 ->  [0:dst*.§xs~1:src.§xs, 1:src.§xs~0:dst*.§xs] --> -   MOD[…:0:dst]
```
No receiver — links run **between the arguments**. Box: `from.t → to.t` (the value moves from one holder's field to
the other's). List: `dst.§xs ~ src.§xs` (`~` = *shares elements*; `addAll` makes dst's and src's element sets
overlap). `to`/`dst` are modified.

### 6.6 Pure and modify-only calls

```
List:  int size(List<X> list){ return list.size(); }   ->  [-] --> -    MOD[]       (pure: no links, no modification)
List:  void clear(List<X> list){ list.clear(); }        ->  [-] --> -    MOD[…:0:list] (modifies, but relates nothing)
Box:   void clear(Box<X> box){ box.clear(); }           ->  [-] --> -    MOD[…:0:box]
```
`size` is the pure case — nothing flows, nothing changes. `clear` changes the receiver but creates no relationships
(the content is dropped, not connected).

### 6.7 Nesting, fields-of-`this`, arrays — the same rules, deeper names

The place-names simply get longer; the natures are unchanged.

```
nested:      X nestedRead(Box<Box<X>> bb){ return bb.get().get(); }   ->  [-] --> nestedRead←0:bb.t.t
this.field:  X readField(){ return this.myBox.get(); }                ->  [] --> readField←this.myBox.t
array elt:   X arrayGet(Box<X>[] boxes){ return boxes[0].get(); }     ->  [-] --> arrayGet←0:boxes[0].t
array elt:   Box<X> arrayElement(Box<X>[] b){ return b[0]; }          ->  [-] --> arrayElement←0:boxes[0],arrayElement∈0:boxes
2-D return:  X grid2dElement(X[][] g){ return g[0][0]; }              ->  … g2dElement∈0:grid[0], g2dElement∈∈0:grid
```
`bb.t.t` = field of a field; `this.myBox.t` = field of `this`'s field; `boxes[0].t` = field of an array element;
`∈∈` = element-of-element (returning `grid[0][0]` is an element of a row which is an element of the grid).

> These are all pinned in `impl/TestLinkMethodCall.java` (Box/Pair/Triple/arrays) and, for JDK collections and
> language constructs, in `impl/TestList.java`, `impl/TestMap.java`, `impl/TestStream.java`,
> `typelink/TestLanguageConstructs.java`. When in doubt about a shape, add a probe (see §8) and read the actual output.

---

## 7. Functional interfaces

An FI link has two halves: **capturing** the lambda/method-reference value (producer), and **applying** it inside the
method that receives it (consumer). The callee's own summary marks an FI parameter with `Λ` (e.g. `map`'s summary is
`map.§rs⊆Λ0:function`, `Iterable.forEach`'s is `this.§ts⊇Λ0:action`, `Optional.orElseGet`'s is `orElseGet←Λ0:supplier`);
`ShallowMethodLinkComputer` builds these for JDK types.

### 7.1 Capturing an FI value (`ExpressionVisitor`)

| Form | Handler | Result |
|---|---|---|
| lambda `x -> …` | `lambda()` | a `FunctionalInterfaceVariable` (FIV, printed `Λ$_fi`) wrapping a `Result` (its links + modified), filtered by `doesNotBelongToLambda` (drops the lambda's own parameters, the void SAM's return variable, its `this`) |
| anonymous class implementing an FI | `anonymousClassAsLambda()` | same FIV shape |
| method reference | `methodReference()` | FIV wrapping the callee summary, re-homed onto the SAM |
| opaque `Consumer c` parameter/field | — | stays a plain variable (no FIV, empty `extra`) |

Method-reference sub-cases (`methodReference`):
- **bound instance** `target::add` — callee `this` → the scope variable; modifications leak to that *real* variable.
- **unbound instance** `M::clear` (scope is the type) — callee `this` **is the SAM's first parameter** (the element).
- **static** `C::sIdentity`, `String::valueOf` — no `this`.
- **constructor** `R::new` — the constructor has no return; its `param → this.field` effect is re-homed, *reversed*, onto a
  synthetic SAM return variable, so it reads like a factory (`rv.field ← param`) and lifts like `x -> new R<>(x)`.

**Internal-receiver modification filter.** For an unbound instance MR and a constructor reference
(`object.links().primary()==null && !isStatic`), the referenced method's own `this` is *internal* — the element
(`M::clear`) or the freshly-created object (`R::new`, which always "modifies" its `this` by setting fields). Its
self-modifications are dropped, not leaked as the enclosing `this`. So `M::clear`→`MOD[]`, `Box::new`→`MOD[]`.

Markers: `$_fi` FIV · `$_afi` applied-FIV · `$_ce` constant expression · `$__rv` return-value intermediate ·
`Λ` FI-typed variable · `↗`/`↖` decoration links.

### 7.2 Applying an FI (`LinkMethodCall.methodCall`) — three seams

1. **The call IS the SAM** — `f.apply(x)`, `c.accept(x)` (`isSAMOfStandardFunctionalInterface`) → `samOfFunctionalInterface`
   decorates the FI parameter with an `AppliedFunctionalInterfaceVariable` (`$_afi`), to be resolved later by the caller
   that passes the concrete lambda.
2. **FI relates to the return value** — `objectToReturnValue` → `translateHandleFunctional`, three leaves:
   `link.to()` is FI-typed → `LinkFunctionalInterface.go` (this is `map`, `orElseGet`); `link.to()` is an
   `AppliedFunctionalInterfaceVariable` → `LinkAppliedFunctionalInterface.go` (indirection method); else → plain link.
3. **FI relates to the object / other arguments** — `parametersToObject` (receiver present) or `linksBetweenParameters` +
   `appliedFunctionalInterfaces` (static): an FI arg with captured links in its `extra` → `LinkFunctionalInterface.go`
   (this is `forEach(target::add)`); an **opaque consumer** arg (no FIV, empty `extra`, SAM returns void) →
   conservatively mark source + consumer modified (matches the manual `for (x:list) c.accept(x)` loop).

`LinkAppliedFunctionalInterface` bridges seam 1 → a later 2/3: it finds `$_afi`, expands the concrete FIV bound to the
parameter, replaces SAM formal parameters by the actual arguments, and re-invokes `LinkFunctionalInterface.go`.

### 7.3 The lifting engine (`LinkFunctionalInterface.go`)

- **empty guard** (`noReturnValue && all links empty`) → keep only the `CONTAINS_AS_MEMBER` link to the primary.
- **SUPPLIER / CONSUMER** branch (`sam.parameters().isEmpty() || sam.noReturnValue()`): iterate the wrapped links; take
  the produced value's *external* target (supplier) or synthesize a virtual field per SAM parameter (`createVirtualField`,
  for BiConsumer/BiFunction). **Skips links whose primary is a `ReturnVariable`** — an independent fresh result
  (`String::valueOf`) has nothing external to link, so no phantom `∩valueOf`.
- **FUNCTION** branch (SAM has parameters *and* a return): `translateAndRecreateVirtualFields` maps each SAM link
  between source and target hidden content — translate the SAM's `this`/params to the map source/target, then "upscale"
  to the virtual field matching the concrete dimensions. Nature weakens with distance (`⊆`→`≤`→`∩`→nothing).

### 7.4 Shapes per SAM category

| SAM | Vehicle | Result |
|---|---|---|
| `Function<X,Y>` | `stream.map(f)` | `map.§ys ⊆ source.§xs` via f's return↔param; unrelated f → no link |
| `Consumer<X>` | `list.forEach(c)` | `list.§xs ~ captured.§…`; opaque consumer → conservative `MOD[list, c]` |
| `Supplier<T>` | `opt.orElseGet(s)` | `result ← <s's produced value's links>` (field/param/element/fresh-capture); fresh no-capture → no link |
| `Predicate<X>` | `stream.filter(p)` | link comes from filter's *own* summary (`result ⊆ source`); the boolean return has no hidden content, so p lifts nothing |
| `BiFunction`/`BiConsumer` | 2-parameter SAMs | `createVirtualField` synthesizes a virtual field per parameter slice |

Specs (spec-by-example, `@TestInstance(PER_CLASS)`): `typelink/TestStreamMapSpec`, `typelink/TestStreamForEachSpec`,
`typelink/TestSupplierSpec`.

**Kotlin function types are standard** (CodeLaser/maddi-mod#13, `FunctionTypes` in `maddi-modification-common`, gate `KFNCUSTOM`
restores the custom path): every Kotlin function type is `kotlin.jvm.functions.FunctionN`, and the engine's "standard
functional interface" tests (`LinkMethodCall` LEAF 1, `LinkAppliedFunctionalInterface`, `ExpressionVisitor`,
`VirtualFieldComputer`, `ShallowMethodAnalyzer`'s ignore-modifications default) go through `FunctionTypes`, which adds
`Function0..22`/`FunctionN` to `java.util.function`, `Runnable` and the synthetic SAM types. So `fun apply(f: (SB) ->
Unit, s: SB) { f(s) }` links `[0:f*↗$_afi0, -] --> -` like the Java `Consumer` twin: `s` is not modified and does not
flow into `f`'s hidden content, and `applyR`'s result comes FROM the applied function (`←$_afi0`), resolved where the
lambda is known. The CST's own `isStandardFunctionalInterface()` is unchanged: it also serves assignability. Open:
`suspend` function types (a trailing `Continuation` parameter) and receiver lambdas (`T.() -> R`, a `Function1`
whose first parameter is the receiver) take the same path and are not measured separately.

**Kotlin non-local returns** (CodeLaser/maddi-mod#11, `kotlin/TestKotlinLinkFunctions.nonLocalReturn*`): `xs.forEach { if (p(it))
return it }` returns from the method `exitLevels()` lambdas up. `LinkComputerImpl.doStatement` assigns the value to
THAT method's return variable (`Util.enclosingMethod`, which finds the lambda in between for a lambda nested in a
lambda, since the front end names the source method as every lambda's `enclosingMethod()`), never to the lambda's own.
The link to a lambda parameter, `0:it → find`, travels in the lambda's parameter summary; `LinkFunctionalInterface.go`
takes such links out first and lifts them onto the applied elements: `elements ∋ find`, as a `for` loop's `return x`
links, or a face of the parameter translated onto the elements for the nested case. Not covered: a value that is
neither a lambda parameter nor a constant (a captured variable: no slot in the summary), and a FUNCTION-shaped
application without an object (Kotlin's static `map` extension: no elements to name, CodeLaser/maddi#78's territory).

### 7.5 Collectors (next)

`Collector<T,A,R>` bundles four of the above: `Supplier<A>` (container), `BiConsumer<A,T>` (accumulator),
`BinaryOperator<A>` (combiner), `Function<A,R>` (finisher). No new engine is needed — the existing supplier +
BiConsumer(synthetic-field) + function paths must be **composed**: thread `T`'s hidden content through the accumulator
into `A`, then out through the finisher into `R`.

---

## 8. Probing & testing workflow

The reliable loop is **probe → read actual → assert** (link output is exact-string-pinned; do not hand-derive `$_ce`
counters — they depend on parse order, so isolate inputs or read them from a probe run).

Minimal harness (link module `CommonTest` gives `javaInspector`, `runtime`):
```java
TypeInfo c = javaInspector.parse("a.b.C", INPUT);
new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(c);
MethodLinkedVariables mlv = new LinkComputerImpl(javaInspector)
        .doMethod(c.methodStream().filter(m -> m.name().equals("m")).findFirst().orElseThrow());
System.out.println(mlv + "  MOD[" + mlv.sortedModifiedString() + "]");
```
- For a constructor, fall back to `c.constructors().getFirst()` (constructors aren't in `methodStream()`).
- Parse the **same fqn only once** per test method (a second `parse("a.b.C", …)` throws "already committed" — use
  distinct type names or parse once and cache, e.g. `@TestInstance(PER_CLASS)` as `TestLinkMethodCall` does).
- Use **self-contained holder types** (`Box`/`Pair`/`Triple`) instead of JDK collections when you want to control the
  callee `mlv` precisely and keep output stable (fields `t`/`a`/`b` instead of `§xs`).
- Language-construct coverage (var, ternary, switch/patterns, try-with-resources, wildcards, arrays, enum, inner
  classes, …) lives in `src/test/java/.../typelink/TestLanguageConstructs.java`.

**Baseline**: the full link suite is **green** (122 test classes, about 525 tests; `./gradlew
:maddi-modification-link:test`). Treat **any** enabled-test failure as a regression. The only intentionally
skipped items are documented `@Disabled` tests: four `impl/large/` files (`Test1`–`Test3`, `TestLinkGraph`:
synthetic mocks that do not type-check under the openjdk javac; the `*Bench` files there do run) and three
methods in `typelink/TestStaticBiFunction` (CongoCC parser regression). Watch for a flaky
`IllegalStateException: tree.starImportScope is null` / `CompilationProblems` — that is the openjdk
parser's javac concurrency issue (mitigated by `-XDuseUnsharedTable=true` and a synchronized lazy
`getOrLoad`); it is not a linking bug. For the full story see maddi's
`maddi-inspection-openjdk/parsing-stability.md`. Run `TestParSeqLinkBench` (in `maddi-run-analysis`,
`run/openjdkmain`) after every engine-level change (`sv-reconstruction-techniques.md` §6b): it needs a jfocus compile
log captured first (its class comment; `-Djfocus.log=`), and without one it is skipped, not passed. Run the corpus
A/B (`FPDUMP`, repository README) before quoting a verdict change.

---

## 9. Known gaps / quirks (running list)

- **Collectors** — not yet supported (§7.5); the compositional plan is sketched there.
- **FI gaps fixed** (don't re-break): constructor reference lifted like a factory (`R::new`); JDK static MR with an
  independent result no longer invents `∩valueOf`; `M::clear`/`Box::new` no longer leak an internal `this` as modified;
  opaque consumer conservatively marks source + consumer modified; peek/`toList` chain propagation. See the three §7.4
  specs for the exact pinned shapes.
- **`parametersToObject` from-side** — the param→object case where the object part is a link's `from` is not handled
  (dead branch removed + documented in code). Revisit if a legitimate case surfaces.
- **`TestList.shallow` / `TestShallowFunctional`** — the former pre-existing baseline failures in the
  HC/multiplicity area were fixed during the sv work (suite green, see §8).
- Historically fixed here (don't re-break): for-each over a *bare-type-parameter array* now links (`m∈0:arr`) while
  varargs-of-collections keeps the iterable path; try-with-resources now propagates resource modification (the
  resource declaration is processed as an LVC — `LinkComputerImpl.subBlocksForLinking`).

---

## 10. File map (module `maddi-modification-link`, package `…link.impl`)

- `LinkComputerImpl` — driver: `doMethod`/`doPrimaryType`, `doBlock`/`doStatement`, for-each/for handling
  (`ForEach`), `subBlocksForLinking` (try-with-resources), the fork/join of alternatives, the work ceiling and
  degradation, the per-method verdicts (`NON_MODIFYING_METHOD`, `UNMODIFIED_PARAMETER`, the structural twins,
  `VARIABLES_LINKED_TO_OBJECT`, `LINKED_VARIABLES_ARGUMENTS`). `LinkComputerRecursion`/`RecursionPrevention`: the
  on-demand computation of a callee's summary, and the cycle guard that falls back to the shallow summary.
- `ExpressionVisitor` — per-expression visit; dispatches method/constructor calls to `LinkMethodCall`, handles
  lambdas/method refs (`methodReference`), conditionals, switch expressions, array access (`DependentVariable`),
  `AssignLinksToLocal`.
- `LinkMethodCall` — §5. `MethodModification` decides what a call modifies (receiver, arguments), with the
  `@Finalizer` and `@IgnoreModifications` exemptions, `PassedFunction` (a parameter modified only by handing it to
  one of the method's own functional parameters, CodeLaser/maddi-mod#67, #69) and `ReceiverLevel` (the receiver's
  immutability level and cone, prototype behind `RECEIVERLEVEL`; `docs/design/receiver-level.md`).
- `LinkFunctionalInterface` (the lifting engine, §7.3), `LinkAppliedFunctionalInterface` (`$_afi` expansion) — FI
  application (§7). `ShallowMethodLinkComputer` builds the summaries of bodiless and library methods from virtual
  fields and annotations, among them the `Λ`-marked summaries of JDK FI-consuming methods.
- `LinkGraph`, `LinkNatureImpl`, `Result`, `LinkedVariablesImpl`, `Links`/`Link` (in prepwork `…variable.impl`);
  `LinkFactsImpl` reads a summary back as facts about a call's result (new or existing object, what it keeps);
  `SliceFactory` the `[-n]` slices; `Gate` the cached environment gates.
- `impl/translate/` — the translation maps that rewrite a callee's formal variables (and their virtual fields) to the
  call site's; `io/LinkCodec` — the on-the-wire encoding of links and summaries in the analysis results.
- `impl/graph/` — the GENERIC incremental fixpoint engine: `IncrementalFixpointEngine` (facts, witnesses,
  incremental removal), `Closure`, `LabeledGraph`, `Fact`, `Witness`, `WitnessIndex`. No domain knowledge;
  all semantics are injected at construction (see `LinkComputerImpl`).
- `impl/idgraph/` — the DOMAIN graph and the shared-variable collapse, on integer vertices (`id-graph.md`):
  `IdGraph` (edge admission, collapse write path, reconstruction read path), `IdSharedVariables` (assignment
  groups), `IdVirtualModificationIdenticals` (§m equivalence), `IdMakeGraph` (sub-propagation), `IdExpandSlice`.
  Design + guards: `sv-reconstruction-techniques.md`. `impl/vertex/` — the vertices: `VertexTable`.
- `impl/linkgraph/` — the same graph for callers that speak in variables: `Graph`, `LinkGraph` translate to ids and
  back; `FollowGraph` (summary extraction) and `RedundantLinks` work on variables.
- `WriteLinksAndModification` — per-statement writer: rehoming/expansion of collapsed links, the ⊇→~
  modification rewrite, the per-variable modification verdicts.
- `vf/VirtualFieldComputer`, `vf/VirtualFields` (+ `vf/virtual-fields.md`).
- `impl/localvar/…` — the synthetic variable kinds (`FunctionalInterfaceVariable`, `IntermediateVariable`, …).
- Tests: `impl/TestLinkMethodCall` (the spec), `typelink/TestLanguageConstructs`, plus many `impl/Test*` for
  specific shapes (List, Map, Stream, Record, GetSet, Varargs, Dependent, Cast, InstanceOf, …).

---

*Starting point for a new session: read §5 (`LinkMethodCall`) + §6 (worked examples) + `TestLinkMethodCall`; for
functional interfaces read §7 + the three §7.4 specs; for the engine underneath, `sv-reconstruction-techniques.md`.
Open work is in the GitHub issues of CodeLaser/maddi-mod. Prove changes with the §8 probe loop against the
green-suite baseline noted in §8.*
