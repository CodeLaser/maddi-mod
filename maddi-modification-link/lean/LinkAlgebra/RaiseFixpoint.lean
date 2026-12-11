import LinkAlgebra.Labels
import LinkAlgebra.Proofs
/-
The engine's table under MONOTABLE=raise is a base, so for its labels the closure does not depend on the order
of the work.
-/
namespace Raise
open LinkAlgebra

abbrev N := Fin 20

def imp (a b : N) : Bool := t.imp a.val b.val
def cmp (a b : N) : N := if h : t.comp a.val b.val < 20 then ⟨_, h⟩ else 0
def rev (a : N) : N := if h : t.rev a.val < 20 then ⟨_, h⟩ else 0

theorem imp_refl : ∀ a : N, imp a a = true := by decide +kernel
theorem imp_trans : ∀ a b c : N, imp a b = true → imp b c = true → imp a c = true := by decide +kernel
theorem cmp_mono : ∀ a a' b b' : N, imp a' a = true → imp b' b = true → imp (cmp a' b') (cmp a b) = true := by
  decide +kernel
theorem rev_mono : ∀ a b : N, imp b a = true → imp (rev b) (rev a) = true := by decide +kernel

/-- `le x g`: g implies x -/
def base : Base N where
  le x g := imp g x = true
  le_refl := imp_refl
  le_trans h1 h2 := imp_trans _ _ _ h2 h1
  cmp := cmp
  cmp_mono h1 h2 := cmp_mono _ _ _ _ h1 h2
  rev := rev
  rev_mono h := rev_mono _ _ h

/-- For the labels over the engine's table, any vertices, any raw edges, and any composition with monotone
filters: two runs that both end, whatever steps they took in whatever order, end in the same state. -/
theorem order_independent {V : Type} [DecidableEq V] (C : Comp (Label base) V (Label.alg base))
    (E X X' : State (Label base) V)
    (hX : Reach (Label.alg base) C E X) (hX' : Reach (Label.alg base) C E X')
    (sX : Stable (Label.alg base) C E X) (sX' : Stable (Label.alg base) C E X') : X = X' :=
  unique (Label.alg base) C E hX hX' sX sX'

end Raise
