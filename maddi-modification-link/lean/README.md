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

See `notes/alias-faces-design.md`, section 39.
