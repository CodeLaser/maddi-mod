import LinkAlgebra.Labels
import LinkAlgebra.Proofs
import LinkAlgebra.Groups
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

/-- '≡' (16) composed with a nature, on either side, is that nature -/
theorem id_unit : ∀ x : N, cmp 16 x = x ∧ cmp x 16 = x := by decide +kernel

/-- the label of an identity: '≡' and all it implies -/
def idLabel : Label base := ⟨fun x => imp 16 x = true, fun h m => imp_trans _ _ _ m h⟩

/-- the hypotheses `unitL`, `unitR` of the theorem on groups hold for the labels over the engine's table when
no filter stands between: the identity's label passes what it is composed with -/
theorem idLabel_unitL (D : Label base) : Label.le D (Label.comp idLabel D) :=
  fun x hx => ⟨16, x, imp_refl 16, hx, by show imp (cmp 16 x) x = true; rw [(id_unit x).1]; exact imp_refl x⟩

theorem idLabel_unitR (D : Label base) : Label.le D (Label.comp D idLabel) :=
  fun x hx => ⟨x, 16, hx, imp_refl 16, by show imp (cmp x 16) x = true; rw [(id_unit x).2]; exact imp_refl x⟩

end Raise
