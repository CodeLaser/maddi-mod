import LinkAlgebra.Laws
import LinkAlgebra.TableRaise
open LinkAlgebra

/-!
The laws of the table under MONOTABLE=raise, proved by evaluation over all natures (`decide`).
The table is the engine's: TestLinkNatureLean fails when TableRaise.lean is not what the engine computes.
-/
namespace Raise

def t : Table := ⟨TableRaise.n, TableRaise.names, TableRaise.impliesT, TableRaise.compT, TableRaise.revT⟩

theorem wellFormed : t.illFormed = [] := by decide

/-- the implication is a partial order, with "no link" below every nature -/
theorem implies_reflexive : t.notReflexive = [] := by decide
theorem implies_antisymmetric : t.notAntisymmetric = [] := by decide
theorem implies_transitive : t.notTransitive = [] := by decide +kernel
theorem implies_none : t.notAboveNone = [] := by decide

/-- composition is monotone in both arguments -/
theorem comp_monotone : t.notMonotone = [] := by decide +kernel

/-- the reverse is an involution, monotone, and reverse (a . b) = reverse b . reverse a -/
theorem rev_involution : t.revNotInvolution = [] := by decide
theorem rev_monotone : t.revNotMonotone = [] := by decide
theorem rev_comp : t.revNotAntiHom = [] := by decide

/-- '≡' (16) is the unit of the composition -/
theorem identical_unit : t.notUnit 16 = [] := by decide

/-- composition is NOT associative: 174 triples, e.g. (∋ . ∈) . ∈ = ∩ and ∋ . (∈ . ∈) = ~ -/
theorem comp_not_associative : t.notAssociative.length = 174 := by decide +kernel
/-- but the two bracketings of a triple are always comparable: one implies the other -/
theorem bracketings_comparable : t.bracketingsIncomparable = [] := by decide +kernel

/-- '∩' (1) can be left out of the closure and computed apart (the engine's implicit label): whatever is
composed with it is '∩' or nothing -/
theorem overlaps_ideal : t.notIdeal [1] = [] := by decide +kernel
/-- so can '∩', '≤', '≥' together (the production options leave the three out) -/
theorem graph_natures_ideal : t.notIdeal [1, 2, 3] = [] := by decide +kernel

end Raise
