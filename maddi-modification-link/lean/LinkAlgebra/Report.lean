import LinkAlgebra.Laws
import LinkAlgebra.TableRaise
import LinkAlgebra.TableWritten
open LinkAlgebra

def raise : Table := ⟨TableRaise.n, TableRaise.names, TableRaise.impliesT, TableRaise.compT, TableRaise.revT⟩
def written : Table := ⟨TableWritten.n, TableWritten.names, TableWritten.impliesT, TableWritten.compT, TableWritten.revT⟩

#eval IO.println s!"written: {written.report}"
#eval IO.println s!"raise:   {raise.report}"
#eval IO.println s!"raise, units: {(raise.all1.filter fun e => (raise.notUnit e).isEmpty).map raise.name}"

-- where the two bracketings differ under raise: which side is the stronger, and whether the weaker is no link
def sides (t : Table) : Nat × Nat × Nat × Nat :=
  t.notAssociative.foldl (fun (ln, l, rn, r) (a, b, c) =>
    let x := t.comp (t.comp a b) c; let y := t.comp a (t.comp b c)
    if t.imp x y then (if y == 0 then (ln + 1, l, rn, r) else (ln, l + 1, rn, r))
    else (if x == 0 then (ln, l, rn + 1, r) else (ln, l, rn, r + 1))) (0, 0, 0, 0)
#eval IO.println s!"raise, (left stronger: right is no link, right is a link; right stronger: left is no link, left is a link) = {sides raise}"
-- the middle natures of the triples, and the inner products that are no link
#eval IO.println s!"raise, pairs that compose to no link: {(raise.all2.filter fun (a, b) => a != 0 && b != 0 && raise.comp a b == 0).map fun (a, b) => s!"{raise.name a}.{raise.name b}"}"
#eval IO.println s!"raise, not associative with no decoration, assignment or mayBeSame: {((raise.notAssociative.filter fun (a, b, c) => [a, b, c].all fun x => x < 14)).length}"
#eval (raise.show3 (raise.notAssociative.filter fun (a, b, c) => [a, b, c].all fun x => x < 14)) |>.forM IO.println
