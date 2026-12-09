#!/usr/bin/env bash
# The ratchets of the link engine's fixpoint work (notes/alias-faces-design.md, sections 22 and 27-30).
# Run from the maddi-mod root; four runs of the link suite, about an hour, 18 GB:
#   lab run --mb 18g --copy -- 'cd maddi-mod && maddi-modification-link/scripts/link-ratchets.sh'
# The gates: MONOTABLE=raise (the monotone table), COMBOLABELS (a pair holds all its labels).
#   1. the table is monotone in the implication between natures (TestLinkNatureImplication)
#   2. no pair of a method's graph differs from the fixpoint of its raw edges (PATHCHECK=strict)
#   3. without shared variables (NOSV), no statement's closure differs between the orders of its edges, among
#      statements computed before any method was abandoned at the work ceiling
# Test expectations are not part of it: under the gates 86 tests fail on an expected value (155 with NOSV).
set -u
OUT=${RATCHET_OUT:-build/link-ratchets}
mkdir -p "$OUT"
# With them: loops, the rename that keeps the closure, the join that saturates at once (decision 20).
# RATCHET_GATES adds gates to every run, e.g. RATCHET_GATES="EXACTRENAME=1 DEFERJOIN=1"
GATES="MONOTABLE=raise COMBOLABELS=1 ${RATCHET_GATES:-}"
echo "gates: $GATES"
fail=0

echo "== 1. monotone table"
env $GATES ./gradlew :maddi-modification-link:test --tests '*TestLinkNatureImplication' --rerun --no-daemon -q \
  > "$OUT/table.log" 2>&1 || { echo "FAIL: the table is not monotone"; tail -20 "$OUT/table.log"; fail=1; }
git checkout -q maddi-modification-link/operator.adoc 2>/dev/null

suite() { # name, extra environment
  local name=$1; shift
  env $GATES PATHCHECK=strict CLOSUREDIGEST=1 "$@" ./gradlew :maddi-modification-link:test --rerun --no-daemon \
    --continue -i > "$OUT/$name.log" 2>&1
  grep -a "tests completed" "$OUT/$name.log" | sed "s/^/   $name: /"
  local off; off=$(grep -ac 'The closure is not the fixpoint' "$OUT/$name.log")
  echo "   $name: pairs off the fixpoint of their raw edges: $off"
  [ "$off" = 0 ] || { fail=1; grep -a 'The closure is not the fixpoint' "$OUT/$name.log" | sort -u | head -5 | cut -c1-300; }
  grep -a "tests completed" "$OUT/$name.log" > /dev/null || { echo "FAIL: $name did not run to the end"; fail=1; }
  grep -a "CLOSUREDIGEST" "$OUT/$name.log" | sed 's/.*CLOSUREDIGEST/CLOSUREDIGEST/' | LC_ALL=C sort > "$OUT/$name.digest"
  rm -f "$OUT/$name.log"   # a gigabyte each
  git checkout -q maddi-modification-link/operator.adoc 2>/dev/null
}

echo "== 2. the closure is the fixpoint of its raw edges"
suite collapse
suite usual NOSV=1
suite links NOSV=1 EDGEORDER=links
suite mirrors NOSV=1 EDGEORDER=mirrors

echo "== 3. the order of a statement's edges"
python3 - "$OUT" <<'PY' || fail=1
import collections, sys
out = sys.argv[1]
def load(name):
    # 'A': the method was abandoned (work ceiling, ...); 'C': a statement computed after a method was abandoned
    digests = collections.defaultdict(set); after = set(); methods = set()
    for line in open(f'{out}/{name}.digest', errors='replace'):
        p = line.rstrip('\n').split('\t')
        if len(p) < 7: continue
        key = (p[1], p[2])
        if p[6] == 'A': methods.add(p[1])
        elif p[6] == 'C': after.add(key)
        else: digests[key].add(tuple(p[3:6]))
    return digests, after, methods
usual, usual_after, usual_methods = load('usual')
bad = 0
for name in ('links', 'mirrors'):
    other, other_after, other_methods = load(name)
    methods = usual_methods | other_methods
    every = set(usual) | set(other) | usual_after | other_after
    skip = {k for k in every if k in usual_after or k in other_after or k[0] in methods}
    keys = (set(usual) | set(other)) - skip
    differ = sorted(k for k in keys if usual.get(k) != other.get(k))
    print(f'   {name}: {len(keys)} statements compared, {len(differ)} differ; {len(skip)} not compared '
          f'({len(methods)} methods abandoned: {", ".join(sorted(m[:40] for m in methods)[:8])})')
    for method, n in collections.Counter(k[0] for k in differ).most_common(10): print(f'      {n} {method[:110]}')
    bad += len(differ)
sys.exit(1 if bad else 0)
PY

[ $fail = 0 ] && echo "RATCHETS HOLD" || echo "RATCHETS BROKEN"
exit $fail
