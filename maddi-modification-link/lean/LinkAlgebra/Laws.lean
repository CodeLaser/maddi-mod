/-
The laws of a table of natures, as lists of counterexamples: a law holds when its list is empty.
A table is the three lists the engine exports (TestLinkNatureLean): implication, composition, reverse,
over the numbers 0..n-1, 0 being "no link".
-/
namespace LinkAlgebra

structure Table where
  n : Nat
  names : List String
  impliesT : List (List Nat)
  compT : List (List Nat)
  revT : List Nat

namespace Table
variable (t : Table)

def imp (a b : Nat) : Bool := (t.impliesT.getD a []).getD b 0 == 1
def comp (a b : Nat) : Nat := (t.compT.getD a []).getD b 0
def rev (a : Nat) : Nat := t.revT.getD a 0
def name (a : Nat) : String := t.names.getD a "?"

def all1 : List Nat := List.range t.n
def all2 : List (Nat × Nat) := t.all1.flatMap fun a => t.all1.map fun b => (a, b)
def all3 : List (Nat × Nat × Nat) := t.all1.flatMap fun a => t.all2.map fun bc => (a, bc)

/-- the tables have the shape they claim: every entry is a nature -/
def illFormed : List Nat :=
  t.all1.filter fun a => !(t.rev a < t.n && t.all1.all fun b => t.comp a b < t.n)

-- the implication is a partial order with "no link" at the bottom
def notReflexive : List Nat := t.all1.filter fun a => !t.imp a a
def notAntisymmetric : List (Nat × Nat) := t.all2.filter fun (a, b) => t.imp a b && t.imp b a && a != b
def notTransitive : List (Nat × Nat × Nat) :=
  t.all3.filter fun (a, b, c) => t.imp a b && t.imp b c && !t.imp a c
def notAboveNone : List Nat := t.all1.filter fun a => !t.imp a 0

/-- composition is monotone: a implies a', c implies c', then a . c implies a' . c' -/
def notMonotone : List ((Nat × Nat) × (Nat × Nat)) :=
  t.all2.flatMap fun (a, c) => (t.all2.filter fun (a', c') =>
    t.imp a a' && t.imp c c' && !t.imp (t.comp a c) (t.comp a' c')).map fun w => ((a, c), w)

/-- composition is associative -/
def notAssociative : List (Nat × Nat × Nat) :=
  t.all3.filter fun (a, b, c) => t.comp (t.comp a b) c != t.comp a (t.comp b c)

/-- weaker: the two bracketings are comparable (one implies the other) -/
def bracketingsIncomparable : List (Nat × Nat × Nat) :=
  t.all3.filter fun (a, b, c) =>
    let l := t.comp (t.comp a b) c; let r := t.comp a (t.comp b c)
    !(t.imp l r || t.imp r l)

-- the reverse: an involution, monotone, and it turns a composition around
def revNotInvolution : List Nat := t.all1.filter fun a => t.rev (t.rev a) != a
def revNotMonotone : List (Nat × Nat) := t.all2.filter fun (a, b) => t.imp a b && !t.imp (t.rev a) (t.rev b)
def revNotAntiHom : List (Nat × Nat) :=
  t.all2.filter fun (a, b) => t.rev (t.comp a b) != t.comp (t.rev b) (t.rev a)

/-- e is a unit of the composition -/
def notUnit (e : Nat) : List Nat := t.all1.filter fun a => t.comp e a != a || t.comp a e != a

/-- A set of natures that can be left out of the closure without changing the rest: what its members imply
is in it, and a composition with one of them is in it or no link. -/
def notIdeal (i : List Nat) : List (Nat × Nat) :=
  t.all2.filter fun (a, b) =>
    (i.contains a && t.imp a b && b != 0 && !i.contains b) ||
    ((i.contains a || i.contains b) && t.comp a b != 0 && !i.contains (t.comp a b))

def show3 (l : List (Nat × Nat × Nat)) : List String :=
  l.map fun (a, b, c) =>
    s!"({t.name a} . {t.name b}) . {t.name c} = {t.name (t.comp (t.comp a b) c)}, " ++
    s!"{t.name a} . ({t.name b} . {t.name c}) = {t.name (t.comp a (t.comp b c))}"

def report : String :=
  s!"natures {t.n - 1}; ill-formed {t.illFormed.length}; order: not reflexive {t.notReflexive.length}, " ++
  s!"not antisymmetric {t.notAntisymmetric.length}, not transitive {t.notTransitive.length}; " ++
  s!"entries that give less than an entry they imply {(t.notMonotone.map (·.1)).eraseDups.length}; not associative {t.notAssociative.length} " ++
  s!"(bracketings incomparable {t.bracketingsIncomparable.length}); reverse: not an involution " ++
  s!"{t.revNotInvolution.length}, not monotone {t.revNotMonotone.length}, does not turn a composition around " ++
  s!"{t.revNotAntiHom.length}"

end Table
end LinkAlgebra
