import LinkAlgebra.Fixpoint
/-
The labels of COMBOLABELS over a table of natures, and that they are an algebra the fixpoint theorem applies to.

A base is the table: natures ordered by "says no more than" (`le x g`: g implies x), with a monotone composition
and reverse. A label is a set of natures closed under implication: all that the label says. Labels are ordered
by inclusion, joined by union, composed member by member.

The engine keeps a label as the natures no other member implies and composes those. `comp_gen`: that gives the
same label as composing all members, and this is where the monotonicity of the table is needed.
-/
namespace LinkAlgebra

structure Base (N : Type) where
  le : N → N → Prop
  le_refl : ∀ a, le a a
  le_trans : ∀ {a b c}, le a b → le b c → le a c
  cmp : N → N → N
  cmp_mono : ∀ {a a' b b'}, le a a' → le b b' → le (cmp a b) (cmp a' b')
  rev : N → N
  rev_mono : ∀ {a b}, le a b → le (rev a) (rev b)

structure Label {N : Type} (B : Base N) where
  mem : N → Prop
  down : ∀ {x y}, B.le x y → mem y → mem x

namespace Label
variable {N : Type} {B : Base N}

theorem ext' {D D' : Label B} (h : ∀ x, D.mem x ↔ D'.mem x) : D = D' := by
  cases D; cases D'
  simp only [mk.injEq]
  funext x
  exact propext (h x)

def le (D D' : Label B) : Prop := ∀ x, D.mem x → D'.mem x
def bot : Label B := ⟨fun _ => False, fun _ h => h⟩
def sup (D D' : Label B) : Label B :=
  ⟨fun x => D.mem x ∨ D'.mem x, fun h m => m.elim (fun m => Or.inl (D.down h m)) (fun m => Or.inr (D'.down h m))⟩
def comp (D D' : Label B) : Label B :=
  ⟨fun x => ∃ a b, D.mem a ∧ D'.mem b ∧ B.le x (B.cmp a b),
   fun h ⟨a, b, ha, hb, hx⟩ => ⟨a, b, ha, hb, B.le_trans h hx⟩⟩
def rev (D : Label B) : Label B :=
  ⟨fun x => ∃ a, D.mem a ∧ B.le x (B.rev a), fun h ⟨a, ha, hx⟩ => ⟨a, ha, B.le_trans h hx⟩⟩

theorem comp_mono {D1 D1' D2 D2' : Label B} (h1 : le D1 D1') (h2 : le D2 D2') : le (comp D1 D2) (comp D1' D2') :=
  fun _ ⟨a, b, ha, hb, hx⟩ => ⟨a, b, h1 a ha, h2 b hb, hx⟩

/-- the labels over a table are an algebra of the fixpoint theorem -/
def alg (B : Base N) : Alg (Label B) where
  le := le
  le_refl _ _ h := h
  le_trans h1 h2 x h := h2 x (h1 x h)
  le_antisymm h1 h2 := ext' fun x => ⟨h1 x, h2 x⟩
  bot := bot
  bot_le _ _ h := h.elim
  sup := sup
  le_sup_left _ _ _ h := Or.inl h
  le_sup_right _ _ _ h := Or.inr h
  sup_le h1 h2 x h := h.elim (h1 x) (h2 x)
  rev := rev
  rev_mono h _ := fun ⟨a, ha, hx⟩ => ⟨a, h a ha, hx⟩

/-- composition without filters, the same at every triple of vertices -/
def plain (V : Type) (B : Base N) : Comp (Label B) V (alg B) where
  c _ _ _ := comp
  mono := fun _ _ _ _ _ _ _ h1 h2 => comp_mono h1 h2

/-- What the engine's `restrict` does to a composition at the triple `a m c`: of all the natures the label
says, those the predicate accepts, and what they imply. -/
def restrict (P : N → Prop) (D : Label B) : Label B :=
  ⟨fun x => ∃ y, D.mem y ∧ P y ∧ B.le x y, fun h ⟨y, hy, hp, hx⟩ => ⟨y, hy, hp, B.le_trans h hx⟩⟩

theorem restrict_mono (P : N → Prop) {D D' : Label B} (h : le D D') : le (restrict P D) (restrict P D') :=
  fun _ ⟨y, hy, hp, hx⟩ => ⟨y, h y hy, hp, hx⟩

/-- Composition with a filter per nature that depends on the three vertices only, whatever the filter accepts
or refuses: an algebra's composition in the sense of the fixpoint theorem. -/
def filtered (V : Type) (B : Base N) (P : V → V → V → N → Prop) : Comp (Label B) V (alg B) where
  c a m v D1 D2 := restrict (P a m v) (comp D1 D2)
  mono := fun a m v _ _ _ _ h1 h2 => restrict_mono (P a m v) (comp_mono h1 h2)

/-- G generates D: its members are in D, and every member of D is implied by one of them -/
def Gen (G : N → Prop) (D : Label B) : Prop := (∀ g, G g → D.mem g) ∧ ∀ a, D.mem a → ∃ g, G g ∧ B.le a g

/-- composing the generators (the engine's reduced set) gives the composition of the labels -/
theorem comp_gen {G1 G2 : N → Prop} {D1 D2 : Label B} (h1 : Gen G1 D1) (h2 : Gen G2 D2) (x : N) :
    (comp D1 D2).mem x ↔ ∃ g1 g2, G1 g1 ∧ G2 g2 ∧ B.le x (B.cmp g1 g2) := by
  constructor
  · intro ⟨a, b, ha, hb, hx⟩
    obtain ⟨g1, hg1, l1⟩ := h1.2 a ha
    obtain ⟨g2, hg2, l2⟩ := h2.2 b hb
    exact ⟨g1, g2, hg1, hg2, B.le_trans hx (B.cmp_mono l1 l2)⟩
  · intro ⟨g1, g2, hg1, hg2, hx⟩
    exact ⟨g1, g2, h1.1 g1 hg1, h2.1 g2 hg2, hx⟩

theorem rev_gen {G : N → Prop} {D : Label B} (h : Gen G D) (x : N) :
    (rev D).mem x ↔ ∃ g, G g ∧ B.le x (B.rev g) := by
  constructor
  · intro ⟨a, ha, hx⟩
    obtain ⟨g, hg, l⟩ := h.2 a ha
    exact ⟨g, hg, B.le_trans hx (B.rev_mono l)⟩
  · intro ⟨g, hg, hx⟩
    exact ⟨g, h.1 g hg, hx⟩

end Label
end LinkAlgebra
