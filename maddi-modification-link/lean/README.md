# The table of natures, checked in Lean

`TestLinkNatureLean` writes the engine's table of natures as a Lean file, and fails when the committed file is
not what the engine computes: `LinkAlgebra/TableWritten.lean` (no gate) and `LinkAlgebra/TableRaise.lean`
(`MONOTABLE=raise`). A table is three lists over the numbers 0..n-1, 0 being "no link": the implication between
natures, the composition, the reverse. Under `COMBOLABELS` a label is a set of these natures and composes member
by member, so the table is the same.

- `LinkAlgebra/Laws.lean`: each law as the list of its counterexamples.
- `LinkAlgebra/Proofs.lean`: the laws of the table under `MONOTABLE=raise`, as theorems proved by evaluation
  over all natures.
- `LinkAlgebra/Report.lean`: prints the counts for both tables, and the triples where composition is not
  associative.
- `check.sh`: builds all of it (`lake build`, Lean 4.36, no library beyond the core).

Proved for the table under `MONOTABLE=raise` (19 natures):

- the implication is a partial order, "no link" below every nature;
- composition is monotone in both arguments;
- the reverse is an involution, is monotone, and `reverse (a . b) = reverse b . reverse a`;
- `≡` is the unit of the composition, and the only one;
- composition is **not** associative, in 174 of 6859 triples; in every one of them one bracketing implies the
  other.

The written table (18 natures): the same order and reverse laws hold; 82 entries give less than an entry they
imply (the number of `TestLinkNatureImplication`); 424 triples are not associative, the bracketings comparable in
all of them.

## The fixpoint does not depend on the order of the work

- `LinkAlgebra/Fixpoint.lean`: labels are a join-semilattice with a least element, composition and reverse are
  monotone. A state gives every pair of vertices a label; a step raises one pair, by a raw edge, by the
  composition of two pairs held, or by the reverse of the opposite pair. `unique`: two runs, with any steps in
  any order, that both end in a state no step changes, end in the same state. `least`: it is the least state
  closed under the raw edges, composition and reverse. Composition may depend on the three vertices (the
  engine's filters) as long as it is monotone in the labels; it need not be associative.
- `LinkAlgebra/Labels.lean`: the labels of `COMBOLABELS` over a table, sets of natures closed under implication,
  are such an algebra. `comp_gen`: composing the members no other member implies, as the engine does, gives the
  composition of the labels; this is where the monotonicity of the table is used.
- `LinkAlgebra/RaiseFixpoint.lean`: the engine's table under `MONOTABLE=raise` is such a table
  (`Raise.order_independent`).

- `Label.filtered`: a composition followed by a filter per nature that depends on the three vertices only is
  monotone, whatever the filter accepts or refuses. The engine's `restrict` under `COMBOLABELS` is that.
- `Raise.overlaps_ideal`, `Raise.graph_natures_ideal`: `∩`, and `∩ ≤ ≥` together, can be left out of the closure
  without changing the other natures: what they imply is among them, and a composition with one of them is
  one of them or nothing.
- `LinkAlgebra/Pass.lean`: the identity with exceptions as a second component of the label, the set of methods
  whose modifications pass (union, intersection). `pass_order_independent`: with it the theorem holds. The code
  keeps the set inside the nature and does not meet the theorem there (`TestLinkNaturePass`).
- `LinkAlgebra/Groups.lean`: shared variables. `exact`: the least closed state on the members, with an
  identity between the members of a group, is the least closed state on the groups read at the members' groups.
  `representative_free`: the same label at any members of the same two groups. Asked: the identity passes what
  it is composed with inside a group, and a filter does not tell two members of a group apart.
  `Raise.idLabel_unitL`, `idLabel_unitR`: the first holds for the labels over the engine's table.

No axiom beyond `propext` and `Quot.sound` (two labels with the same members are equal, two states with the
same labels are equal); no `sorry`, no `native_decide`.

What the theorem does not say: that the engine's work is a sequence of such steps and ends in a state no step
changes (the witness's cycle test, the history and the work ceiling can stop it earlier); anything about shared
variables, whose groups replace vertices; anything about the production labels, where a pair holds one nature
and the better of two is chosen by rank.

See `notes/alias-faces-design.md`, section 39.
