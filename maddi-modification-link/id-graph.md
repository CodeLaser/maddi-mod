# The link graph on integer ids

A method's link graph computes on integers. Package `link.impl.vertex` gives every variable of the method an id in one
`VertexTable`; package `link.impl.idgraph` holds the graph (`IdGraph`, `IdSharedVariables`, `IdMakeGraph`, ...), which
sees ids only. Variables are hashed and compared once, at the translation. `linkgraph.Graph` and `linkgraph.LinkGraph`
have the same questions for callers that speak in variables: they translate, ask, and translate back
(`VertexTableBuilder.materialize`).

Until 2026-12-17 the same graph existed on variables. The id graph began as an exact port of it, became the default
when the analysis verdicts were the same on both (langchain4j, 10,368 lines of `FPDUMP` with `FPDUMP_PARAMS`; Guava,
73,189), and the one on variables was removed. Maddi-mod commit 7239edc81 is the last one that has both, with
`NOIDPRIMARY` and `IDGRAPH=<n>` (`GraphShadow`) to select or compare them.

## Rules

- No import from `io.codelaser.maddi.cst` in a file `Id*`, nor of the link module's variable classes (`Variable`,
  `Link`, `Links`, `Util`, `VariableTranslationMap`): `TestVertexIds.testIdGraphReadsNoCst`. What the graph needs to
  know about a type or a field, `VertexTableBuilder` puts into the table.
- A vertex is an `int` (`Integer` in collections); `VertexTable.NONE` (-1) stands for no variable.
- Nothing that is iterated and can affect a result is a `HashMap` or `HashSet`.
- The table gives equal variables one id, and keeps the type of the first one it saw; `enterAs` replaces it when a
  name comes back with another type and its vertex is not in the graph.

## The boundary

The *core* is the part a Rust engine would replace: `link.impl.idgraph`, `link.impl.graph` (the fixpoint engine),
`VertexTable` and `IdPairMap`. `LinkNature`, `LinkNatureImpl` and `Gate` are *shared*: values both sides hold.
Everything else is Java's side; `linkgraph.Graph`, `LinkGraph` and `VertexTableBuilder` are where it meets the core.

`core-boundary.txt` writes the boundary down, generated from the bytecode by `TestCoreBoundary`, which fails when the
file and the code disagree (the actual text is then in `build/core-boundary.txt`):

- *reaches*: what the core and the shared values use outside themselves. Each line is a leak to remove.
- *calls in*: the members of the core that Java's side calls, and from where; `[callback]` marks a call that hands
  the core a function.
- *implemented by Java*: core interfaces with a Java implementation, through which the core calls Java.
- *labels*: the members of the shared values the core uses: the label algebra a Rust core implements. A label's
  pass set reaches the core as method ids (`LinkNatureImpl.passIds`, one per fully qualified name); the
  `MethodInfo`s stay Java's payload.

## From variables to ids

| on variables | on ids (`t` is the table) |
|---|---|
| `a.equals(b)`; `compareTo` | `a == b`; `t.compare` |
| `v instanceof FieldReference`, `DependentVariable`, `This`, ... | `t.kind(v)`: `FIELD`, `ELEMENT`, `THIS`, ... (`LOCAL` is a plain local only: a marker, an intermediate and a representative have their own kinds) |
| `scopeVariable()`, `arrayVariable()` | `t.parent(v)` (`NONE` for a static field, or a scope that is no variable) |
| `indexVariable()` | `t.indexVertex(v)` |
| `fieldInfo()`; `Util.virtual(fi)`, `isVirtualModificationField(fi)` | `t.fieldOf(v)`; `t.fieldFlag(f, F_VIRTUAL)`, `F_MODIFICATION` |
| details of a marker or an intermediate | `t.flag(v, SOME_VALUE)`, `CONSTANT_MARKER`, `NULL_CONSTANT`, `NEW_OBJECT` |
| `Util.primary`, `firstRealVariable`, `isPartOf`, `isSlice`, ... | the `VertexTable` method of that name |
| `VariableTranslationMap`, one entry; several | `t.rehome(v, from, to)`; `t.translate(v, map)` |
| `runtime.newFieldReference`, `newDependentVariable` | `t.field(scope, field, type)`; `t.element(array, index, type)`, `t.elementLike(array, like, type)` |
| `new SharedVariable(..)` | `t.addShared(name, type)`; the group's members and records are in `IdSharedVariable` |
| `parameterizedType().arrays()` | `t.arrays(t.type(v))` |
| `toString()` | `t.printed(v)` |

## Observing it

`TRACEVAR=<part of a printed variable>` prints the edges of that variable as they enter. `CLOSUREDIGEST`,
`SVCANONDIGEST` and `EDGEORDER` serve the ratchets (`scripts/link-ratchets.sh`). `EngineTap` follows one fixpoint
engine; its vertices are ids, printed by the engine's vertex printer.

## Experiments that went with the graph on variables

All were off by default and not adopted. They were not ported; commit 7239edc81 has them.

- alternatives: `PARTIALALT` (CodeLaser/maddi-mod#246, open: right on its tests, but more parameters modified on Guava and
  2.4 times the time), `ALTCHAIN`, `ALTCENSUS`, `RVPLAIN`, `PRIMITIVELEAF`
- groups: `JOINRENAME`, `IMPORTNOGROUP`, `REPFIELDFACE` (#169), `ALIASFIELDSONDEMAND`, `REDUCEBYOBJECT`, and
  `SLOTCONGRUENCE`, `SLOTVALUES`, `SLOTDEPTH`, `NOSLOTMIRROR`
- order and scope: `STATEMENTORDER`, `DEADLOCALS`, `GONELOCALS=remove` (unsound after a loop)
- opt-outs of speedups, and checks on them: `NOREPMEMO`, `NODIRECTINDEX`, `NOMIRRORDEDUP`, `MIRRORDEDUPCHECK`
- traces: `SVTRACE`, `GROUPTRACE`, `JOINTRACE`, `PATRACE`, `VERTEXDEBUG`, `GROUPEDGESTATS`
