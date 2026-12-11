import LinkAlgebra.Fixpoint
/-
Shared variables: the closure over the representatives of groups is the closure over their members.

`q` sends a variable to its group, `r` picks a member of each group (any member). On the members the raw edges
hold an identity between any two variables of one group; on the groups the raw edge between two groups is the
join of the edges between their members. Asked of the algebra and the filters:

* the identity `e` passes what it is composed with, on either side, inside a group (`unitL`, `unitR`);
* a filter does not tell two members of one group apart (`compat`).

Then (`exact`) the least closed state on the members, read at any two variables, is the least closed state on
the groups read at their groups; and (`representative_free`) it is the same at any two members of the same two
groups: the choice of the representative does not show.
-/
namespace LinkAlgebra

variable {L V W : Type} (A : Alg L)

/-- the least state closed under the raw edges, composition and reverse -/
structure Least {U : Type} (C : Comp L U A) (E X : State L U) : Prop where
  closed : Closed A C E X
  least : ∀ Y, Closed A C E Y → State.le A X Y

structure Quotient (q : V → W) (r : W → V) (e : L) (CV : Comp L V A) (CW : Comp L W A)
    (EV : State L V) (EW : State L W) : Prop where
  section_ : ∀ w, q (r w) = w
  compat : ∀ a m c x y, CV.c a m c x y = CW.c (q a) (q m) (q c) x y
  unitL : ∀ a m c x, q a = q m → A.le x (CV.c a m c e x)
  unitR : ∀ a m c x, q m = q c → A.le x (CV.c a m c x e)
  ident : ∀ v v', q v = q v' → A.le e (EV v v')
  upper : ∀ v1 v2, A.le (EV v1 v2) (EW (q v1) (q v2))
  join : ∀ w1 w2 l, (∀ v1 v2, q v1 = w1 → q v2 = w2 → A.le (EV v1 v2) l) → A.le (EW w1 w2) l

variable {A} {q : V → W} {r : W → V} {e : L} {CV : Comp L V A} {CW : Comp L W A}
  {EV : State L V} {EW : State L W}

/-- a closed state on the members holds the same between any members of the same two groups -/
theorem transport (Q : Quotient A q r e CV CW EV EW) {X : State L V} (hX : Closed A CV EV X)
    {a a' b b' : V} (ha : q a' = q a) (hb : q b = q b') : A.le (X a b) (X a' b') := by
  have h1 : A.le (X a b) (X a' b) :=
    A.le_trans (Q.unitL a' a b _ ha)
      (A.le_trans (CV.mono a' a b (A.le_trans (Q.ident a' a ha) (hX.seed a' a)) (A.le_refl _))
        (hX.compose a' a b))
  have h2 : A.le (X a' b) (X a' b') :=
    A.le_trans (Q.unitR a' b b' _ hb)
      (A.le_trans (CV.mono a' b b' (A.le_refl _) (A.le_trans (Q.ident b b' hb) (hX.seed b b')))
        (hX.compose a' b b'))
  exact A.le_trans h1 h2

/-- the closure on the groups, read on the members, is closed there -/
theorem pull_closed (Q : Quotient A q r e CV CW EV EW) {Y : State L W} (hY : Closed A CW EW Y) :
    Closed A CV EV (fun v1 v2 => Y (q v1) (q v2)) where
  seed a b := A.le_trans (Q.upper a b) (hY.seed _ _)
  compose a m c := by rw [Q.compat]; exact hY.compose _ _ _
  mirror a c := hY.mirror _ _

/-- the closure on the members, read at the chosen members, is closed on the groups -/
theorem push_closed (Q : Quotient A q r e CV CW EV EW) {X : State L V} (hX : Closed A CV EV X) :
    Closed A CW EW (fun w1 w2 => X (r w1) (r w2)) where
  seed w1 w2 := Q.join w1 w2 _ fun v1 v2 h1 h2 =>
    A.le_trans (hX.seed v1 v2)
      (transport Q hX (by rw [Q.section_, h1]) (by rw [Q.section_, h2]))
  compose a m c := by
    have h := hX.compose (r a) (r m) (r c)
    rw [Q.compat, Q.section_, Q.section_, Q.section_] at h
    exact h
  mirror a c := hX.mirror _ _

/-- EXACT: the closure on the members is the closure on the groups -/
theorem exact [DecidableEq V] [DecidableEq W] (Q : Quotient A q r e CV CW EV EW) {X : State L V} {Y : State L W}
    (hX : Least A CV EV X) (hY : Least A CW EW Y) (v1 v2 : V) : X v1 v2 = Y (q v1) (q v2) := by
  apply A.le_antisymm
  · exact hX.least _ (pull_closed Q hY.closed) v1 v2
  · have h := hY.least _ (push_closed Q hX.closed) (q v1) (q v2)
    exact A.le_trans h (transport Q hX.closed (by rw [Q.section_]) (by rw [Q.section_]))

/-- the choice of the representative does not show: the same label at any members of the same two groups -/
theorem representative_free (Q : Quotient A q r e CV CW EV EW) {X : State L V} (hX : Closed A CV EV X)
    {a a' b b' : V} (ha : q a = q a') (hb : q b = q b') : X a b = X a' b' :=
  A.le_antisymm (transport Q hX ha.symm hb) (transport Q hX ha hb.symm)

/-- what the fixpoint theorem gives is such a least state -/
theorem least_of_stable [DecidableEq V] {X : State L V} (hX : Reach A CV EV X) (sX : Stable A CV EV X) :
    Least A CV EV X :=
  ⟨stable_closed A CV EV sX, fun _ hY => below_closed A CV EV hX hY⟩

end LinkAlgebra
