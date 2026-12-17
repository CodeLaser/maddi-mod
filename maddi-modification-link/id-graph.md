# The link graph on integer ids

Package `link.impl.idgraph` holds the classes of `impl/linkgraph` rewritten on the integer vertices of a
`VertexTable` (package `link.impl.vertex`, one per method through `LinkGraph.vertexIds()`). Variables are hashed and
compared once, at the translation; the graph itself works on ints. The analysis computes on it since 2026-12-17,
through `IdBackedGraph`, which has the methods of `Graph` for callers that hold variables. `NOIDPRIMARY` in the
environment goes back to `Graph`; that is temporary, `Graph` is to be removed.

`IDGRAPH=<n>` in the environment computes on `Graph` and runs the id graph next to it (`GraphShadow`, through
`GraphTap`; a tap always selects `Graph`): every call from outside is replayed, and one statement in `n` is compared (edges, closure, assignment groups, '≡' groups), up to
a method's first divergence. The counts and the first examples are logged when the JVM exits; the analysis results do
not change. `TRACEVAR=<part of a printed variable>` traces both sides: `TRACE` lines are the graph's, `CTRACE` the id
graph's. `TestGraphShadow` (maddi-modification-analyzer) does the same on small inputs and allows no difference.

State on 2026-12-17: the analysis verdicts are the same on either graph, on langchain4j (10,368 lines of `FPDUMP` with
`FPDUMP_PARAMS`) and on Guava (73,189). The statement comparison was last run on 2026-12-16: no difference on
langchain4j (99,717 method graphs), 8,260 of 1,029,880 (0.80%) on Guava.

A class here reproduces the original's behaviour exactly, including its iteration orders; it is not a redesign. Where
something cannot be reproduced, a comment starting with `PORT:` says so. A change to `Graph`, `SharedVariables` or
another class of `impl/linkgraph` has to be made here too; `TestGraphShadow` shows first when it was not.

Conventions:

- A class `X` of `impl/linkgraph` becomes `IdX` (`Graph` -> `IdGraph`, `SharedVariables` -> `IdSharedVariables`),
  with the same method names and the same order of methods. Comments are kept, shortened where they only tell
  history.
- Vertices are `int` (boxed `Integer` in collections), ids of the `VertexTable t` the class gets in its
  constructor. `NONE` (-1) stands for a null `Variable`.
- Imports: nothing from `io.codelaser.maddi.cst`, nothing of the link module's variable classes (`Variable` and
  subclasses, `Link`, `Links`, `Util`, `VariableTranslationMap`). Allowed: `LinkNature`, `LinkNatureImpl`, `Gate`,
  and the engine package `impl.graph` (`IncrementalFixpointEngine`, `Fact`, `LabeledGraph`, ...).
  `TestVertexIds.testIdGraphReadsNoCst` enforces the CST part; `IdGraph.methodName()` and `GraphShadow` are the
  exceptions.
- Translations:
  - `a.equals(b)` -> `a == b` (the table gives equal variables one id);
    `Variable::compareTo`, `Comparator.comparing(Variable::fullyQualifiedName)` -> `t::compare`.
  - `v instanceof FieldReference` -> `t.kind(v) == Kind.FIELD`; `fr.scopeVariable()` -> `t.parent(v)` (NONE for a
    static field or a scope that is no variable); `fr.fieldInfo()` -> `t.fieldOf(v)`;
    `Util.virtual(fi)` -> `t.fieldFlag(f, F_VIRTUAL)`, `Util.isVirtualModificationField(fi)` -> `F_MODIFICATION`.
  - `DependentVariable` -> `Kind.ELEMENT`; `arrayVariable()` -> `t.parent(v)`; `indexVariable()` -> `t.indexVertex(v)`.
  - `This`, `ParameterInfo`, `ReturnVariable`, `SharedVariable`, `MarkerVariable`, `IntermediateVariable`,
    `ObjectCreationVariable`, `FunctionalInterfaceVariable`, `AppliedFunctionalInterfaceVariable`, `LocalVariable`
    -> the `Kind` of the same name (`LOCAL` for a plain local only: a marker, intermediate or rep is also a
    `LocalVariable`, so `instanceof LocalVariable` is the set of those kinds). Marker and intermediate
    details are vertex flags (`SOME_VALUE`, `CONSTANT_MARKER`, `NULL_CONSTANT`, `NEW_OBJECT`).
  - `Util.primary`, `firstRealVariable`, `isPartOf`, `scopeVariables`, `variableAndScopes`, `virtual`,
    `isVirtualModification`, `isSlice`, `fieldsOf`, `realTypeStream` -> the `VertexTable` methods of the same name
    (`realTypes`); `Util.hasVirtualFields(v)` -> `t.flag(v, HAS_VIRTUAL_FIELDS)`.
  - `new VariableTranslationMap(runtime).put(a, b).translateVariableRecursively(v)` -> `t.rehome(v, a, b)`; a map
    with several entries -> a `Map<Integer, Integer>` and `t.translate(v, x -> map.getOrDefault(x, x))`.
  - `runtime.newFieldReference(fi, scope, type)` -> `t.field(scope, field, type)`;
    `runtime.newDependentVariable(array, sameIndex, type)` -> `t.elementLike(array, like, type)`, with a variable
    index -> `t.element(array, index, type)`.
  - `new SharedVariable(name, referenceVariable.parameterizedType(), ..)` -> `t.addShared(name, t.type(reference))`;
    a rep's group data (members, assignment records) lives in the ported class, keyed by the rep's id.
  - `v.parameterizedType().arrays()` -> `t.arrays(t.type(v))`; `isPrimitiveStringClass()` ->
    `t.typeFlag(t.type(v), T_PRIMITIVE_STRING_CLASS)`.
  - `LinksImpl.LinkImpl` -> `IdLink` (equal by its ends, as the original);
    `LinkImpl.doNotStackMOnTopOfVirtualField(v)` -> `t.doNotStackMOnTopOfVirtualField(v)`.
  - `v.toString()` / `simpleName()` in diagnostics -> `t.printed(v)`.
- Orders: keep `LinkedHashMap` / `LinkedHashSet` / `List` where the original has them. A `HashMap` or `HashSet`
  that is only looked up stays one. One that is *iterated* in a way that can affect a result iterates in the
  original in the `Variable`s' hash order, which a port cannot reproduce: make it a `LinkedHash*` and mark it
  `// PORT: order (HashMap over Variables in the original)`. The shadow tells whether that matters.
- Gates: the same `Gate.isSet("...")` names, read the same way (static final where the original has it).
- Debug output (`LOGGER.debug`, `TRACEVAR`, `IncrementalFixpointEngine.TRACE`) may be left out.
