import LinkAlgebra.Labels
/-
The identity with exceptions as a second component of the label.

Next to what a pair's label says, keep the set of methods whose modifications pass along the pair: all of them
for a plain identity, the listed ones for an identity with exceptions, none without an identity. Joined by
union, composed by intersection, its own reverse. That is an algebra of the fixpoint theorem, and so is the
product with the labels over a table: with it the closure does not depend on the order of the work.

(The code keeps the set inside the nature, with the empty set for "all": there the join takes the first of two
identities and the empty intersection reads as "all"; TestLinkNaturePass.)
-/
namespace LinkAlgebra

/-- sets of methods, by inclusion -/
def passAlg (M : Type) : Alg (M → Prop) where
  le P Q := ∀ m, P m → Q m
  le_refl _ _ h := h
  le_trans h1 h2 m h := h2 m (h1 m h)
  le_antisymm h1 h2 := funext fun m => propext ⟨h1 m, h2 m⟩
  bot _ := False
  bot_le _ _ h := h.elim
  sup P Q m := P m ∨ Q m
  le_sup_left _ _ _ h := Or.inl h
  le_sup_right _ _ _ h := Or.inr h
  sup_le h1 h2 m h := h.elim (h1 m) (h2 m)
  rev P := P
  rev_mono h := h

/-- what passes along a path passes along both of its parts -/
def passComp (M V : Type) : Comp (M → Prop) V (passAlg M) where
  c _ _ _ P Q m := P m ∧ Q m
  mono := fun _ _ _ _ _ _ _ h1 h2 m h => ⟨h1 m h.1, h2 m h.2⟩

/-- two algebras side by side -/
def Alg.prod {L1 L2 : Type} (A1 : Alg L1) (A2 : Alg L2) : Alg (L1 × L2) where
  le x y := A1.le x.1 y.1 ∧ A2.le x.2 y.2
  le_refl x := ⟨A1.le_refl x.1, A2.le_refl x.2⟩
  le_trans h1 h2 := ⟨A1.le_trans h1.1 h2.1, A2.le_trans h1.2 h2.2⟩
  le_antisymm h1 h2 := Prod.ext (A1.le_antisymm h1.1 h2.1) (A2.le_antisymm h1.2 h2.2)
  bot := (A1.bot, A2.bot)
  bot_le x := ⟨A1.bot_le x.1, A2.bot_le x.2⟩
  sup x y := (A1.sup x.1 y.1, A2.sup x.2 y.2)
  le_sup_left x y := ⟨A1.le_sup_left x.1 y.1, A2.le_sup_left x.2 y.2⟩
  le_sup_right x y := ⟨A1.le_sup_right x.1 y.1, A2.le_sup_right x.2 y.2⟩
  sup_le h1 h2 := ⟨A1.sup_le h1.1 h2.1, A2.sup_le h1.2 h2.2⟩
  rev x := (A1.rev x.1, A2.rev x.2)
  rev_mono h := ⟨A1.rev_mono h.1, A2.rev_mono h.2⟩

def Comp.prod {L1 L2 V : Type} {A1 : Alg L1} {A2 : Alg L2} (C1 : Comp L1 V A1) (C2 : Comp L2 V A2) :
    Comp (L1 × L2) V (A1.prod A2) where
  c a m v x y := (C1.c a m v x.1 y.1, C2.c a m v x.2 y.2)
  mono := fun a m v _ _ _ _ h1 h2 => ⟨C1.mono a m v h1.1 h2.1, C2.mono a m v h1.2 h2.2⟩

/-- Labels over a table with the set of passing methods beside them: any raw edges, any filter on the natures;
two runs that both end, end in the same state. -/
theorem pass_order_independent {N M V : Type} [DecidableEq V] (B : Base N) (P : V → V → V → N → Prop)
    (E X X' : State (Label B × (M → Prop)) V) :
    let A := (Label.alg B).prod (passAlg M)
    let C := (Label.filtered V B P).prod (passComp M V)
    Reach A C E X → Reach A C E X' → Stable A C E X → Stable A C E X' → X = X' :=
  fun hX hX' sX sX' => unique _ _ E hX hX' sX sX'

end LinkAlgebra
