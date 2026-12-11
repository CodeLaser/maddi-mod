/-
The closure as a fixpoint, and why its value does not depend on the order of the work.

Labels form a join-semilattice with a least element; composition and reverse are monotone. A state gives every
pair of vertices a label. The engine's work is a sequence of steps, each raising one pair: by a raw edge, by the
composition of two pairs it holds, or by the reverse of the opposite pair. Nothing is assumed about which steps
are taken or in which order, and composition need be neither associative nor distributive.

`unique`: two runs that both end in a state no step changes end in the same state.
`least`: that state is the least one closed under the raw edges, composition and reverse.
-/
namespace LinkAlgebra

structure Alg (L : Type) where
  le : L → L → Prop
  le_refl : ∀ a, le a a
  le_trans : ∀ {a b c}, le a b → le b c → le a c
  le_antisymm : ∀ {a b}, le a b → le b a → a = b
  bot : L
  bot_le : ∀ a, le bot a
  sup : L → L → L
  le_sup_left : ∀ a b, le a (sup a b)
  le_sup_right : ∀ a b, le b (sup a b)
  sup_le : ∀ {a b c}, le a c → le b c → le (sup a b) c
  rev : L → L
  rev_mono : ∀ {a b}, le a b → le (rev a) (rev b)

/-- Composition at a triple of vertices `a m c`: the engine's filters (no composite through a return value, no
identity between a variable and its own field) make it depend on the vertices. Monotone in the two labels. -/
structure Comp (L V : Type) (A : Alg L) where
  c : V → V → V → L → L → L
  mono : ∀ a m v {x x' y y' : L}, A.le x x' → A.le y y' → A.le (c a m v x y) (c a m v x' y')

abbrev State (L V : Type) := V → V → L

section
variable {L V : Type} [DecidableEq V] (A : Alg L)

def State.le (X Y : State L V) : Prop := ∀ a b, A.le (X a b) (Y a b)

def set (X : State L V) (a b : V) (l : L) : State L V :=
  fun a' b' => if a' = a ∧ b' = b then l else X a' b'

theorem set_self (X : State L V) (a b : V) (l : L) : set X a b l a b = l := by simp [set]

theorem set_le {X Y : State L V} {a b : V} {l : L} (h : State.le A X Y) (hl : A.le l (Y a b)) :
    State.le A (set X a b l) Y := by
  intro a' b'
  unfold set
  split
  · next h' => obtain ⟨rfl, rfl⟩ := h'; exact hl
  · exact h a' b'

variable (C : Comp L V A) (E : State L V)

inductive Step : State L V → State L V → Prop
  | seed (X : State L V) (a b : V) : Step X (set X a b (A.sup (X a b) (E a b)))
  | compose (X : State L V) (a m c : V) :
      Step X (set X a c (A.sup (X a c) (C.c a m c (X a m) (X m c))))
  | mirror (X : State L V) (a c : V) : Step X (set X c a (A.sup (X c a) (A.rev (X a c))))

/-- the states the work can be in: from "no link anywhere", by any steps in any order -/
inductive Reach : State L V → Prop
  | start : Reach (fun _ _ => A.bot)
  | step {X Y : State L V} : Reach X → Step A C E X Y → Reach Y

structure Closed (Y : State L V) : Prop where
  seed : ∀ a b, A.le (E a b) (Y a b)
  compose : ∀ a m c, A.le (C.c a m c (Y a m) (Y m c)) (Y a c)
  mirror : ∀ a c, A.le (A.rev (Y a c)) (Y c a)

/-- no step changes the state: the work has ended -/
def Stable (X : State L V) : Prop := ∀ Y, Step A C E X Y → Y = X

/-- a step only raises -/
theorem step_raises {X Y : State L V} (h : Step A C E X Y) : State.le A X Y := by
  cases h <;> intro a' b' <;> unfold set <;> split
  all_goals first
    | (next h' => obtain ⟨rfl, rfl⟩ := h'; exact A.le_sup_left _ _)
    | exact A.le_refl _

/-- whatever the order of the work, the state stays below every closed state -/
theorem below_closed {X Y : State L V} (hX : Reach A C E X) (hY : Closed A C E Y) : State.le A X Y := by
  induction hX with
  | start => intro a b; exact A.bot_le _
  | step _ hs ih =>
    cases hs with
    | seed a b => exact set_le A ih (A.sup_le (ih a b) (hY.seed a b))
    | compose a m c =>
      exact set_le A ih (A.sup_le (ih a c) (A.le_trans (C.mono a m c (ih a m) (ih m c)) (hY.compose a m c)))
    | mirror a c =>
      exact set_le A ih (A.sup_le (ih c a) (A.le_trans (A.rev_mono (ih a c)) (hY.mirror a c)))

theorem sup_eq_le {x y : L} (h : A.sup x y = x) : A.le y x := by
  have := A.le_sup_right x y
  rw [h] at this
  exact this

/-- a state no step changes is closed -/
theorem stable_closed {X : State L V} (h : Stable A C E X) : Closed A C E X where
  seed a b := by
    have e := congrFun (congrFun (h _ (Step.seed X a b)) a) b
    rw [set_self] at e
    exact sup_eq_le A e
  compose a m c := by
    have e := congrFun (congrFun (h _ (Step.compose X a m c)) a) c
    rw [set_self] at e
    exact sup_eq_le A e
  mirror a c := by
    have e := congrFun (congrFun (h _ (Step.mirror X a c)) c) a
    rw [set_self] at e
    exact sup_eq_le A e

/-- the state the work ends in is the least closed state -/
theorem least {X Y : State L V} (hX : Reach A C E X) (_ : Stable A C E X) (hY : Closed A C E Y) :
    State.le A X Y := below_closed A C E hX hY

/-- ORDER INDEPENDENCE: two runs, with any steps in any order, that both end, end in the same state -/
theorem unique {X X' : State L V} (hX : Reach A C E X) (hX' : Reach A C E X')
    (sX : Stable A C E X) (sX' : Stable A C E X') : X = X' := by
  funext a b
  exact A.le_antisymm (below_closed A C E hX (stable_closed A C E sX') a b)
    (below_closed A C E hX' (stable_closed A C E sX) a b)

end
end LinkAlgebra
