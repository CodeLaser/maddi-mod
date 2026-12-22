package io.codelaser.maddi.modification.link.impl;

import java.util.*;

import org.jetbrains.annotations.NotNull;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;

//https://unicodemap.com/range/47/Mathematical_Operators/

public class LinkNatureImpl implements LinkNature {
    // first: the constants below are built during static initialisation and take it
    private static final int[] NO_IDS = new int[0];

    /*
     Experiment gate MONOTABLE (convergence-in-call-cycles.adoc, the audit of the closure): the cells of the table of
     compositions where a nature derives less than a nature it implies, filled in under the reading "can hold".
     A comma-separated list of: 'sib' '⊆ ∘ ⊇ = ~' (two subsets of one set can share elements); 'sim' '⊆ ∘ ~ = ~' and
     '~ ∘ ⊇ = ~'; 'mem' '⊆ ∘ ∋ = ∋?' and '∈ ∘ ⊇ = ∈?'; 'may' '∈? ∘ ∈ = ∈?' and '∋ ∘ ∋? = ∋?'; 'all' for the four.
     Declared first, the table below is computed in a static initializer.
     */
    private static final Set<String> MONO_TABLE = monoTable(Gate.get("MONOTABLE"));
    // #279, see withItself; up here, as the table is computed in a static block
    private static final boolean SHARES_ONCE = Gate.isSet("SHARESONCE");

    private static Set<String> monoTable(String value) {
        if (value == null || value.isBlank()) return Set.of();
        Set<String> set = new HashSet<>(Arrays.asList(value.split(",")));
        if (set.contains("all")) set.addAll(List.of("sib", "sim", "mem", "may"));
        return Set.copyOf(set);
    }

    /*
     MONOTABLE=raise (notes/alias-faces-design.md sections 20, 21): the least table above the written one in which
     composition is monotone in the implication between natures: 'a . c' gives at least what 'a2 . c2' gives, for
     every a2 that a implies and c2 that c implies.
     Gate COMBOLABELS: a pair holds the combination of the natures it is given ('≻≈', '←≺') where the engine keeps
     the best one by rank. A combination composes, reverses and joins member by member; it exists only inside
     the engine, which shows the member of highest rank to its readers.
     */
    private static final boolean RAISE = MONO_TABLE.contains("raise");
    private static final boolean FILL = MONO_TABLE.contains("fill");
    /*
     MONOTABLE=raise,unit (a measurement, notes section 27): '≡' implies neither '←' nor '→', and stays the unit
     of composition ('≡ . → = →'). With the implication, '← . → = ≡' of the written table forces '≡ . → = ≡', and
     identity spreads along every assignment.
     */
    private static final boolean ID_UNIT = MONO_TABLE.contains("unit");
    // the direction since 2026-12-08 (notes section 22, decision 9): part of 'raise'; 'raise,ident' is the table
    // in which '← . →' stays '≡'
    public static final boolean SAME = RAISE && !MONO_TABLE.contains("ident") && !ID_UNIT;
    public static final boolean COMBO_LABELS = Gate.isSet("COMBOLABELS");

    // rank is from least interesting to most interesting


    public static final LinkNature NONE = new LinkNatureImpl("X", 0, -1);
    public static final LinkNature EMPTY = new LinkNatureImpl("∅", 1, -1);


    // see TestConsumers,2; necessary to make the connection between filtered and streamed
    // TODO extremely expensive
    public static final LinkNature OBJECT_GRAPH_OVERLAPS = new LinkNatureImpl("∩", 2, 20);
    public static final LinkNature IS_IN_OBJECT_GRAPH = new LinkNatureImpl("≤", 3, 9);
    public static final LinkNature OBJECT_GRAPH_CONTAINS = new LinkNatureImpl("≥", 4, 9);

    // helpers for moving between objects
    public static final LinkNature SHARES_FIELDS = new LinkNatureImpl("≈", 5, 8);
    public static final LinkNature IS_FIELD_OF = new LinkNatureImpl("≺", 6, 7);
    public static final LinkNature CONTAINS_AS_FIELD = new LinkNatureImpl("≻", 7, 7);

    public static final LinkNature SHARES_ELEMENTS = new LinkNatureImpl("~", 8, 6);

    public static final LinkNature IS_SUBSET_OF = new LinkNatureImpl("⊆", 9, 5);
    public static final LinkNature IS_SUPERSET_OF = new LinkNatureImpl("⊇", 10, 5);

    // these must have a lower rank than ∈, ∋
    public static final LinkNature COULD_BE_ELEMENT_OF = new LinkNatureImpl("∈?", 11, 4);
    public static final LinkNature COULD_CONTAIN_AS_MEMBER = new LinkNatureImpl("∋?", 12, 4);

    public static final LinkNature IS_ELEMENT_OF = new LinkNatureImpl("∈", 13, 3);
    public static final LinkNature CONTAINS_AS_MEMBER = new LinkNatureImpl("∋", 14, 3);

    // used for functional interfaces
    public static final LinkNature IS_DECORATED_WITH = new LinkNatureImpl("↗", 15, 2);
    public static final LinkNature CONTAINS_DECORATION = new LinkNatureImpl("↖", 16, 2);

    // identical as long as some methods are not involved (e.g. remove() on Iterator)
    private static final String IDENTICAL_TO_PASS_SYMBOL = "☷"; // tri-gram for earth, 0x2637
    private static final int IDENTICAL_TO_RANK = 17;
    private static final int IDENTICAL_TO_SCORE = 1;

    // real equivalence, used for §m mutation links
    private static final LinkNature IS_IDENTICAL_TO = new LinkNatureImpl("≡", IDENTICAL_TO_RANK, IDENTICAL_TO_SCORE);

    // java a=b implies a ← b
    public static final LinkNature IS_ASSIGNED_FROM = new LinkNatureImpl("←", 18, IDENTICAL_TO_SCORE);
    public static final LinkNature IS_ASSIGNED_TO = new LinkNatureImpl("→", 19, IDENTICAL_TO_SCORE);
    /*
     MONOTABLE=raise,same (notes section 28): 'a ← m → b' gives 'a ≡? b', the two may hold the same object, where the
     written table gives 'a ≡ b'. '≡?' is its own reverse, is implied by '←' and '→', and does not compose with
     itself: 'a ≡? m ≡? b' says nothing of a and b, as 'a → m ← b' says nothing. '≡' is the unit of composition.
     Never made without the gate.
     */
    public static final LinkNature MAY_BE_SAME = new LinkNatureImpl("≡?", 20, IDENTICAL_TO_SCORE);
    private static final int N = (SAME ? MAY_BE_SAME : IS_ASSIGNED_TO).rank() + 1;


    private static final LinkNature LN_THIS = new LinkNatureImpl("this", -1, -1);
    private static final LinkNature LN_OTHER = new LinkNatureImpl("other", -2, -1);

    // ← → are more important than ≡
    // they follow the flow of assignments

    private final String symbol;
    private final int rank;
    private final Set<MethodInfo> pass;
    // the pass set as method ids (methodId), ascending: what equality, hashing and the intersection read, so that
    // the core's label operations never touch a MethodInfo
    private final int[] passIds;
    private final int passHash;
    private final int score;
    // COMBOLABELS: the members of a combination as a set of ranks, 0 for a nature that is not one
    private final int members;

    private LinkNatureImpl(String symbol, int rank, int score) {
        this(symbol, rank, score, Set.of());
    }

    private LinkNatureImpl(String symbol, int rank, int score, int members) {
        this.symbol = symbol;
        this.rank = rank;
        this.score = score;
        this.pass = Set.of();
        this.passIds = NO_IDS;
        this.passHash = 0;
        this.members = members;
    }

    // a method is identified by its fully qualified name, as the pass set's order (and its equality) does
    private static final java.util.concurrent.ConcurrentHashMap<String, Integer> METHOD_IDS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger NEXT_METHOD_ID =
            new java.util.concurrent.atomic.AtomicInteger();

    /** The id of a method in pass sets: one per fully qualified name, for the life of the process. */
    public static int methodId(MethodInfo methodInfo) {
        return METHOD_IDS.computeIfAbsent(methodInfo.fullyQualifiedName(), _ -> NEXT_METHOD_ID.getAndIncrement());
    }

    /** The pass set as method ids, ascending; empty for a label without one. */
    public int[] passIds() {
        return passIds;
    }

    /** Whether the label lets some methods pass (a '☷'). */
    public static boolean hasPass(LinkNature ln) {
        return ((LinkNatureImpl) ln).passIds.length != 0;
    }

    /** Whether the two labels let the same methods pass. */
    public static boolean samePass(LinkNature a, LinkNature b) {
        return java.util.Arrays.equals(((LinkNatureImpl) a).passIds, ((LinkNatureImpl) b).passIds);
    }

    private LinkNatureImpl(String symbol, int rank, int score, Set<MethodInfo> pass) {
        this.symbol = symbol;
        this.rank = rank;
        this.members = 0;
        // canonical, sorted iteration order: the callers hand in Set.of/Set.copyOf, whose iteration is
        // per-JVM SALTED (java.util.ImmutableCollections) — consumers walking the pass set would inherit
        // run-to-run nondeterminism (the composed-dogfood 24 ↔ 10 bistability)
        if (pass.isEmpty()) {
            this.pass = pass;
            this.passIds = NO_IDS;
            this.passHash = 0;
        } else {
            TreeSet<MethodInfo> sorted =
                    new TreeSet<>(Comparator.comparing(MethodInfo::fullyQualifiedName));
            sorted.addAll(pass);
            this.pass = Collections.unmodifiableSortedSet(sorted);
            this.passIds = sorted.stream().mapToInt(LinkNatureImpl::methodId).sorted().toArray();
            this.passHash = this.pass.hashCode();
        }
        this.score = score;
    }

    private static final Map<String, LinkNature> stringMap = new HashMap<>();

    private static LinkNature[] with(LinkNature... more) {
        List<LinkNature> list = new ArrayList<>(List.of(BASE_NATURES));
        list.addAll(List.of(more));
        return list.toArray(LinkNature[]::new);
    }

    private static final LinkNature[] BASE_NATURES = {
            NONE, EMPTY, IS_FIELD_OF, CONTAINS_AS_FIELD, SHARES_FIELDS, OBJECT_GRAPH_OVERLAPS, IS_IN_OBJECT_GRAPH,
            COULD_BE_ELEMENT_OF, COULD_CONTAIN_AS_MEMBER,
            OBJECT_GRAPH_CONTAINS, SHARES_ELEMENTS, IS_SUBSET_OF, IS_SUPERSET_OF, IS_ELEMENT_OF,
            CONTAINS_AS_MEMBER, IS_DECORATED_WITH, CONTAINS_DECORATION, IS_ASSIGNED_FROM,
            IS_ASSIGNED_TO, IS_IDENTICAL_TO};

    private static final LinkNature[] linkNatures = SAME ? with(MAY_BE_SAME) : with();

    static {
        for (LinkNature ln : linkNatures) {
            stringMap.put(ln.toString(), ln);
        }
    }

    public static LinkNature decode(String s) {
        return Objects.requireNonNull(stringMap.get(s), "Unknown symbol " + s);
    }

    private static final LinkNature[][] combinations = new LinkNature[N][N];
    private static final int FIRST = 2; // the rank of the first nature that says something
    private static final LinkNature[] BY_RANK = new LinkNature[N];
    private static final int[] DIRECT = new int[N];
    private static final int[] DOWN = new int[N];
    private static final LinkNature[] reverse = new LinkNature[N];
    private static final int[] hashCode = new int[N];

    static {
        for (LinkNature ln1 : linkNatures) {
            LinkNature r = ((LinkNatureImpl) ln1).computeReverse();
            int r1 = ln1.rank();
            if (r != ln1) reverse[r1] = r;
            for (LinkNature ln2 : linkNatures) {
                combinations[r1][ln2.rank()] = ((LinkNatureImpl) ln1).computeCombine(ln2);
            }
            hashCode[r1] = Objects.hash(((LinkNatureImpl) ln1).symbol, r1);
            BY_RANK[r1] = ln1;
        }
        if (!ID_UNIT) direct(IS_IDENTICAL_TO, IS_ASSIGNED_FROM, IS_ASSIGNED_TO);
        if (SAME) {
            direct(IS_ASSIGNED_FROM, MAY_BE_SAME);
            direct(IS_ASSIGNED_TO, MAY_BE_SAME);
        }
        // an assignment does not imply shared fields: two assignments into one variable are alternatives
        // ('n ← a' before a loop, 'n ← b' in it), and with the implication 'a → n ← b' would make 'a ≈ b'
        direct(IS_ELEMENT_OF, COULD_BE_ELEMENT_OF, IS_IN_OBJECT_GRAPH);
        direct(CONTAINS_AS_MEMBER, COULD_CONTAIN_AS_MEMBER, OBJECT_GRAPH_CONTAINS);
        direct(COULD_BE_ELEMENT_OF, IS_IN_OBJECT_GRAPH);
        direct(COULD_CONTAIN_AS_MEMBER, OBJECT_GRAPH_CONTAINS);
        direct(IS_FIELD_OF, IS_IN_OBJECT_GRAPH);
        direct(CONTAINS_AS_FIELD, OBJECT_GRAPH_CONTAINS);
        direct(IS_SUBSET_OF, SHARES_ELEMENTS, IS_IN_OBJECT_GRAPH);
        direct(IS_SUPERSET_OF, SHARES_ELEMENTS, OBJECT_GRAPH_CONTAINS);
        direct(SHARES_ELEMENTS, OBJECT_GRAPH_OVERLAPS);
        direct(SHARES_FIELDS, OBJECT_GRAPH_OVERLAPS);
        direct(IS_IN_OBJECT_GRAPH, OBJECT_GRAPH_OVERLAPS);
        direct(OBJECT_GRAPH_CONTAINS, OBJECT_GRAPH_OVERLAPS);
        for (int r = FIRST; r < N; r++) DOWN[r] = down(r, 0);
        if (RAISE) {
            LinkNature[][] raised = new LinkNature[N][N];
            for (int a = FIRST; a < N; a++) {
                for (int c = FIRST; c < N; c++) {
                    int all = 0;
                    for (int a2 = FIRST; a2 < N; a2++) {
                        if ((DOWN[a] & 1 << a2) == 0) continue;
                        for (int c2 = FIRST; c2 < N; c2++) {
                            if ((DOWN[c] & 1 << c2) != 0) all |= downOf(combinations[a2][c2]);
                        }
                    }
                    int top = reduce(all);
                    if (Integer.bitCount(top) > 1) throw new IllegalStateException("MONOTABLE=raise: no single nature for "
                            + BY_RANK[a] + " . " + BY_RANK[c]);
                    raised[a][c] = top == 0 ? NONE : BY_RANK[Integer.numberOfTrailingZeros(top)];
                }
            }
            for (int a = FIRST; a < N; a++) System.arraycopy(raised[a], FIRST, combinations[a], FIRST, N - FIRST);
        }
        if (FILL) fill();
        for (LinkNature ln1 : linkNatures) {
            for (LinkNature ln2 : linkNatures) {
                LinkNature c = combinations[ln1.rank()][ln2.rank()];
                combinations[ln1.rank()][ln2.rank()] = c == ln1 ? LN_THIS : c == ln2 ? LN_OTHER : c;
            }
        }
    }

    /*
     #195, MONOTABLE=fill (use with 'raise'; alone it fails TestLinkNatureImplication): an entry that gives nothing takes what all of its stronger operand
     pairs have in common: the strongest nature implied by every result of 'a . c' with a implying a2 and c implying
     c2, those that give nothing left out. The criterion of the notes (section 21) allows a weaker operand to give
     nothing; this asks that weakening an operand weakens the result instead of removing it. The TypeResolver cycle
     alternated because '~ . ∋?' gave nothing where '~ . ∋' gave '∋?'. Repeated until no entry changes, as a filled
     entry is a stronger pair of others. Entries without a common nature stay nothing, and so do '→ . ←' and the
     entries of what '→' and '←' imply (decision 7: two assignments into one variable are alternatives). Measured
     (12-19): with 'raise' both monotonicity ratchets are at 0 but for that entry; it does not settle the TypeResolver
     cycle, which keeps a period of 2 (←↔≺), with and without COMBOLABELS.
     */
    private static void fill() {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int a2 = FIRST; a2 < N; a2++) {
                for (int c2 = FIRST; c2 < N; c2++) {
                    if (combinations[a2][c2] != NONE) continue;
                    // decision 7 (notes section 22): two assignments into one variable are alternatives; so the
                    // entries of what '→' and '←' imply stay as they are ('→ . ≡?' filled would raise '→ . ←' to '≡?',
                    // and '≡? . ≡?' does not compose, decision 9)
                    if ((DOWN[IS_ASSIGNED_TO.rank()] & 1 << a2) != 0 && (DOWN[IS_ASSIGNED_FROM.rank()] & 1 << c2) != 0) {
                        continue;
                    }
                    int common = -1;
                    for (int a = FIRST; a < N; a++) {
                        if ((DOWN[a] & 1 << a2) == 0) continue;
                        for (int c = FIRST; c < N; c++) {
                            if ((DOWN[c] & 1 << c2) == 0 || a == a2 && c == c2) continue;
                            LinkNature r = combinations[a][c];
                            if (r == NONE || r.rank() < FIRST) continue;
                            common &= DOWN[r.rank()];
                        }
                    }
                    if (common == -1 || common == 0) continue;
                    int top = reduce(common);
                    if (Integer.bitCount(top) != 1) {
                        throw new IllegalStateException("MONOTABLE=fill: no single nature for " + BY_RANK[a2] + " . "
                                                        + BY_RANK[c2]);
                    }
                    combinations[a2][c2] = BY_RANK[Integer.numberOfTrailingZeros(top)];
                    changed = true;
                }
            }
        }
    }

    private static void direct(LinkNature a, LinkNature... weaker) {
        for (LinkNature w : weaker) DIRECT[a.rank()] |= 1 << w.rank();
    }

    private static int down(int r, int seen) {
        seen |= 1 << r;
        for (int w = FIRST; w < N; w++) {
            if ((DIRECT[r] & 1 << w) != 0 && (seen & 1 << w) == 0) seen = down(w, seen);
        }
        return seen;
    }

    private static int downOf(LinkNature ln) {
        return ln.rank() < FIRST ? 0 : DOWN[ln.rank()];
    }

    // the natures of the set that no other nature of the set implies
    private static int reduce(int set) {
        int res = 0;
        for (int r = FIRST; r < N; r++) {
            if ((set & 1 << r) == 0) continue;
            boolean implied = false;
            for (int o = FIRST; o < N && !implied; o++) {
                implied = o != r && (set & 1 << o) != 0 && (DOWN[o] & 1 << r) != 0;
            }
            if (!implied) res |= 1 << r;
        }
        return res;
    }

    /** The implication between natures: whatever holds {@code a} holds {@code b} ('≡' implies '←', '≺' implies '≤'). */
    public static boolean implies(LinkNature a, LinkNature b) {
        int sa = ((LinkNatureImpl) a).set();
        int sb = ((LinkNatureImpl) b).set();
        if (sb < 0) return b == NONE || a.equals(b);
        if (sa < 0) return false;
        int downA = 0;
        for (int r = FIRST; r < N; r++) if ((sa & 1 << r) != 0) downA |= DOWN[r];
        return (downA & sb) == sb;
    }

    private static final Map<Integer, LinkNature> COMBOS = new java.util.concurrent.ConcurrentHashMap<>();

    /** COMBOLABELS: every combination made, for the report. */
    public static Collection<LinkNature> combinationsMade() {
        return COMBOS.values();
    }

    // the label of a set of ranks, reduced or not: one object per reduced set, found without reducing again
    private static final LinkNature[] BY_SET = new LinkNature[1 << N];

    private static LinkNature ofSet(int set) {
        LinkNature known = BY_SET[set];
        if (known != null) return known;
        LinkNature made = makeOfSet(set);
        BY_SET[set] = made; // a race writes the same object
        return made;
    }

    private static LinkNature makeOfSet(int set) {
        int reduced = reduce(set);
        if (reduced == 0) return NONE;
        if (Integer.bitCount(reduced) == 1) return BY_RANK[Integer.numberOfTrailingZeros(reduced)];
        return COMBOS.computeIfAbsent(reduced, m -> {
            StringBuilder sb = new StringBuilder();
            int top = 31 - Integer.numberOfLeadingZeros(m);
            for (int r = top; r >= FIRST; r--) if ((m & 1 << r) != 0) sb.append(BY_RANK[r]);
            return new LinkNatureImpl(sb.toString(), top, BY_RANK[top].score(), m);
        });
    }

    // the set of ranks of a nature that can be a member, -1 otherwise (X, ∅, an identity with exceptions)
    private int set() {
        if (members != 0) return members;
        return rank < FIRST || !pass.isEmpty() ? -1 : 1 << rank;
    }

    /** COMBOLABELS: the combination of the two; equal to {@code a} exactly when {@code a} implies {@code b}. */
    public static LinkNature join(LinkNature a, LinkNature b) {
        if (a == b) return a;
        if (PASS_JOIN_TRACE) passJoinTrace(a, b);
        int sa = ((LinkNatureImpl) a).set();
        int sb = ((LinkNatureImpl) b).set();
        if (sa < 0 || sb < 0) return a.best(b);
        if ((sa | sb) == sa) return a;
        if ((sa | sb) == sb) return b;
        LinkNature joined = ofSet(sa | sb);
        // the same object as before the cache: 'a' or 'b' when it is the join
        return joined.equals(a) ? a : joined.equals(b) ? b : joined;
    }

    /*
     Diagnostic PASSJOINTRACE: every distinct pair of unequal labels that is joined with an identity with exceptions
     among them, once. The join takes the label of higher rank and, at equal rank, the first: '≡' and '☷{remove}'
     in one order give '≡', in the other '☷{remove}' (TestLinkNaturePass; notes section 39).
     */
    private static final boolean PASS_JOIN_TRACE = Gate.isSet("PASSJOINTRACE");
    private static final Set<String> PASS_JOINS_SEEN = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void passJoinTrace(LinkNature a, LinkNature b) {
        if (a.pass().isEmpty() && b.pass().isEmpty() || a.equals(b)) return;
        String s = showPass(a) + " , " + showPass(b);
        if (PASS_JOINS_SEEN.add(s)) System.out.println("PASSJOINTRACE " + s);
    }

    private static String showPass(LinkNature ln) {
        return ln + (ln.pass().isEmpty() ? "" : ln.pass().stream().map(MethodInfo::fullyQualifiedName).toList().toString());
    }

    /**
     * SELFEDGES: what a raw edge between two variables that become one still says: its members without the
     * assignment ('≡', '←', '→', '≡?') and without the overlap, which a variable has with itself. Null when nothing.
     */
    public static LinkNature loop(LinkNature ln) {
        int set = ((LinkNatureImpl) ln).set();
        if (set < 0) return null;
        set &= ~(1 << IDENTICAL_TO_RANK | 1 << IS_ASSIGNED_FROM.rank() | 1 << IS_ASSIGNED_TO.rank()
                 | 1 << MAY_BE_SAME.rank() | 1 << OBJECT_GRAPH_OVERLAPS.rank());
        return set == 0 ? null : ofSet(set);
    }

    /** COMBOLABELS: the members of a combination, strongest first; the nature itself when it is not one. */
    public static List<LinkNature> split(LinkNature ln) {
        LinkNatureImpl l = (LinkNatureImpl) ln;
        List<LinkNature> known = l.splitList;
        if (known != null) return known;
        int m = l.members;
        List<LinkNature> list = new ArrayList<>();
        if (m == 0) list.add(ln);
        else for (int r = N - 1; r >= FIRST; r--) if ((m & 1 << r) != 0) list.add(BY_RANK[r]);
        return l.splitList = List.copyOf(list);
    }

    // computed once per label: its members, what it implies, and its composition with another label of ranks
    private volatile List<LinkNature> splitList;
    private volatile List<LinkNature> impliedList;
    private volatile java.util.concurrent.ConcurrentHashMap<LinkNature, LinkNature> combined;

    /**
     * COMBOLABELS: every nature the label says, its members and all they imply, strongest first. A filter that
     * refuses a member must still be asked about what that member implies: '←' refused between a variable and its
     * own field path leaves the '≡?' it implies.
     */
    public static List<LinkNature> implied(LinkNature ln) {
        LinkNatureImpl l = (LinkNatureImpl) ln;
        List<LinkNature> known = l.impliedList;
        if (known != null) return known;
        if (l.members == 0 && (l.rank < FIRST || !l.pass.isEmpty())) return l.impliedList = List.of(ln);
        int all = 0;
        for (LinkNature m : split(ln)) all |= DOWN[m.rank()];
        List<LinkNature> list = new ArrayList<>();
        for (int r = N - 1; r >= FIRST; r--) if ((all & 1 << r) != 0) list.add(BY_RANK[r]);
        return l.impliedList = List.copyOf(list);
    }

    /** COMBOLABELS: what a reader outside the engine sees, the member of highest rank. */
    public static LinkNature outward(LinkNature ln) {
        return ((LinkNatureImpl) ln).members == 0 ? ln : BY_RANK[ln.rank()];
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) return true;
        if (!(object instanceof LinkNatureImpl that)) return false;
        return rank == that.rank && Objects.equals(symbol, that.symbol) && java.util.Arrays.equals(passIds, that.passIds);
    }

    @Override
    public int hashCode() {
        // pass is never null (constructors normalize to Set.of()); the precomputed array serves the
        // common empty-pass singletons, Objects.hash the rare ☷ variants
        if (members != 0) return symbol.hashCode();
        if (pass.isEmpty()) return hashCode[rank];
        return Objects.hash(symbol, rank, passHash);
    }

    @Override
    public int compareTo(@NotNull LinkNature o) {
        return rank - o.rank();
    }

    public static LinkNature makeIdenticalTo(Collection<MethodInfo> exceptionsToPass) {
        if (exceptionsToPass == null || exceptionsToPass.isEmpty()) return IS_IDENTICAL_TO;
        return new LinkNatureImpl(IDENTICAL_TO_PASS_SYMBOL, IDENTICAL_TO_RANK, IDENTICAL_TO_SCORE,
                Set.copyOf(exceptionsToPass));
    }

    @Override
    public int score() {
        return score;
    }

    @Override
    public Set<MethodInfo> pass() {
        return pass;
    }

    // write ∈∈ when there are 2 array dimensions to be followed
    @Override
    public boolean multiplySymbols() {
        return this == IS_ELEMENT_OF || this == CONTAINS_AS_MEMBER;
    }

    @Override
    public boolean isIdenticalToOrAssignedFromTo() {
        return isIdenticalTo() || this == IS_ASSIGNED_FROM || this == IS_ASSIGNED_TO;
    }

    @Override
    public boolean isIdenticalTo() {
        return IDENTICAL_TO_RANK == rank;
    }

    @Override
    public boolean isDecoration() {
        return this == IS_DECORATED_WITH || this == CONTAINS_DECORATION;
    }

    @Override
    public int rank() {
        return rank;
    }

    @Override
    public LinkNature best(LinkNature other) {
        if (PASS_JOIN_TRACE && this != other) passJoinTrace(this, other);
        return rank < other.rank() ? other : this;
    }

    @Override
    public boolean valid() {
        return rank > EMPTY.rank();
    }

    @Override
    public boolean isAssignedFrom() {
        return this == IS_ASSIGNED_FROM;
    }

    @Override
    public LinkNature reverse() {
        if (members != 0) {
            int set = 0;
            for (int r = FIRST; r < N; r++) if ((members & 1 << r) != 0) set |= 1 << BY_RANK[r].reverse().rank();
            return ofSet(set);
        }
        LinkNature r = reverse[rank];
        return r == null ? this : r;
    }

    private LinkNature computeReverse() {
        if (this == IS_ELEMENT_OF) return CONTAINS_AS_MEMBER;
        if (this == CONTAINS_AS_MEMBER) return IS_ELEMENT_OF;
        if (this == IS_FIELD_OF) return CONTAINS_AS_FIELD;
        if (this == CONTAINS_AS_FIELD) return IS_FIELD_OF;
        if (this == IS_SUBSET_OF) return IS_SUPERSET_OF;
        if (this == IS_SUPERSET_OF) return IS_SUBSET_OF;
        if (this == OBJECT_GRAPH_CONTAINS) return IS_IN_OBJECT_GRAPH;
        if (this == IS_IN_OBJECT_GRAPH) return OBJECT_GRAPH_CONTAINS;
        if (this == IS_ASSIGNED_FROM) return IS_ASSIGNED_TO;
        if (this == IS_ASSIGNED_TO) return IS_ASSIGNED_FROM;
        if (this == IS_DECORATED_WITH) return CONTAINS_DECORATION;
        if (this == CONTAINS_DECORATION) return IS_DECORATED_WITH;
        if (this == COULD_BE_ELEMENT_OF) return COULD_CONTAIN_AS_MEMBER;
        if (this == COULD_CONTAIN_AS_MEMBER) return COULD_BE_ELEMENT_OF;
        return this;
    }

    @Override
    public String toString() {
        return symbol;
    }

    private LinkNature intersection(LinkNature other) {
        int[] otherIds = ((LinkNatureImpl) other).passIds;
        if (java.util.Arrays.equals(passIds, otherIds)) return makeIdenticalTo(pass);
        Set<MethodInfo> intersection = new HashSet<>();
        for (MethodInfo m : pass) {
            if (java.util.Arrays.binarySearch(otherIds, methodId(m)) >= 0) intersection.add(m);
        }
        return makeIdenticalTo(Set.copyOf(intersection));
    }

    @Override
    public LinkNature combine(LinkNature other) {
        if (members != 0 || ((LinkNatureImpl) other).members != 0) {
            if (other == EMPTY) return this;
            if (this == EMPTY) return other;
            // a function of the two sets of ranks: kept per label, for another label that is such a set
            boolean keep = set() > 0 && ((LinkNatureImpl) other).set() > 0;
            if (keep) {
                java.util.concurrent.ConcurrentHashMap<LinkNature, LinkNature> map = combined;
                if (map == null) combined = map = new java.util.concurrent.ConcurrentHashMap<>();
                LinkNature known = map.get(other);
                if (known != null) return known;
            }
            int set = 0;
            for (LinkNature a : split(this)) {
                for (LinkNature b : split(other)) {
                    int c = ((LinkNatureImpl) a.combine(b)).set();
                    if (c > 0) set |= c;
                }
            }
            LinkNature result = ofSet(set);
            if (keep) combined.put(other, result);
            return result;
        }
        if (this == other) return withItself();
        if (this == EMPTY) return other;
        if (other == EMPTY) return this;
        if (this == NONE || other == NONE) return NONE;
        if (RAISE && !ID_UNIT && !SAME && this == IS_IDENTICAL_TO && other == IS_ASSIGNED_TO) return this;
        if (RAISE && !ID_UNIT && !SAME && this == IS_ASSIGNED_FROM && other == IS_IDENTICAL_TO) return other;
        if (other == IS_IDENTICAL_TO) return this;
        if (this == IS_IDENTICAL_TO) return other;
        if (other.isIdenticalTo()) {
            if (this.isIdenticalTo()) {
                return intersection(other);
            }
            return this;
        }
        LinkNature c = combinations[rank][other.rank()];
        if (c == LN_THIS) return this;
        if (c == LN_OTHER) return other;
        return c;
    }

    /*
     CodeLaser/maddi-mod#279, gate SHARESONCE: 'a ~ b, b ~ c' does not say that a and c share elements: two lists copied
     into a third are unrelated. The rest of the table leaves one answer, since a stronger operand may not give a weaker
     result: '⊆ . ~' is '∩', so '~ . ~' is no stronger; '~ . ∩' is '∩', so it is no weaker.
     '∩ . ∩' stays '∩': the implicit facts are classes of overlapping variables (ImplicitOverlap).
     */
    // a composition of a nature with itself
    private LinkNature withItself() {
        if (this == MAY_BE_SAME) return NONE; // '≡? . ≡?': alternatives, nothing
        return SHARES_ONCE && this == SHARES_ELEMENTS ? OBJECT_GRAPH_OVERLAPS : this;
    }

    private LinkNature computeCombine(LinkNature other) {
        if (this == other) return withItself();
        if (this == EMPTY) return other;
        if (other == EMPTY) return this;
        if (this == NONE || other == NONE) return NONE;
        if (other == IS_IDENTICAL_TO) return this;
        if (this == IS_IDENTICAL_TO) return other;

        if (!MONO_TABLE.isEmpty()) {
            if (MONO_TABLE.contains("sib") && this == IS_SUBSET_OF && other == IS_SUPERSET_OF) return SHARES_ELEMENTS;
            if (MONO_TABLE.contains("sim")) {
                if (this == IS_SUBSET_OF && other == SHARES_ELEMENTS) return SHARES_ELEMENTS;
                if (this == SHARES_ELEMENTS && other == IS_SUPERSET_OF) return SHARES_ELEMENTS;
            }
            if (MONO_TABLE.contains("mem")) {
                if (this == IS_SUBSET_OF && other == CONTAINS_AS_MEMBER) return COULD_CONTAIN_AS_MEMBER;
                if (this == IS_ELEMENT_OF && other == IS_SUPERSET_OF) return COULD_BE_ELEMENT_OF;
            }
            /*
             #195: '~ . ∋' gives '∋?', but the weaker '~ . ∋?' gave nothing, so a callee that weakened its '∈' to
             '∈?' made its caller lose the link altogether (TypeTable.resolveInternal's 'rawType ∈? this.map...', the
             period-4 loop of the TypeResolver cycle). Same for the mirror '∈? . ~'.
             */
            if (MONO_TABLE.contains("maysim")) {
                if (this == SHARES_ELEMENTS && other == COULD_CONTAIN_AS_MEMBER) return COULD_CONTAIN_AS_MEMBER;
                if (this == COULD_BE_ELEMENT_OF && other == SHARES_ELEMENTS) return COULD_BE_ELEMENT_OF;
            }
            if (MONO_TABLE.contains("may")) {
                if (this == COULD_BE_ELEMENT_OF && other == IS_ELEMENT_OF) return COULD_BE_ELEMENT_OF;
                if (this == CONTAINS_AS_MEMBER && other == COULD_CONTAIN_AS_MEMBER) return COULD_CONTAIN_AS_MEMBER;
            }
        }

        if (this == MAY_BE_SAME || other == MAY_BE_SAME) {
            if (!SAME) return NONE;
            // '≡? . →' and '← . ≡?' stay '≡?'; against the flow, and with itself, nothing
            if (this == MAY_BE_SAME && other == IS_ASSIGNED_TO || this == IS_ASSIGNED_FROM && other == MAY_BE_SAME) {
                return MAY_BE_SAME;
            }
            if (this == MAY_BE_SAME && (other == IS_ASSIGNED_FROM || other == MAY_BE_SAME)) return NONE;
            if (other == MAY_BE_SAME && this == IS_ASSIGNED_TO) return NONE;
            if (this == IS_DECORATED_WITH || other == IS_DECORATED_WITH
                || this == CONTAINS_DECORATION || other == CONTAINS_DECORATION) return NONE;
            // content passes as it passes an assignment, in the direction both assignments allow
            if (this == MAY_BE_SAME) return other == IS_FIELD_OF ? IS_IN_OBJECT_GRAPH : other;
            return this == CONTAINS_AS_FIELD ? OBJECT_GRAPH_CONTAINS : this;
        }
        if (other == IS_ASSIGNED_TO) {
            if (this == IS_ASSIGNED_FROM) return SAME ? MAY_BE_SAME : makeIdenticalTo(null);
            return this; // a R b → c implies a R c;
        }
        if (this == IS_ASSIGNED_FROM) {
            //assert other != IS_ASSIGNED_TO;
            return other; // a ← b R c implies a R c
        }

        // no other interactions with IS_DECORATED_WITH
        if (this == IS_DECORATED_WITH ||
            other == IS_DECORATED_WITH ||
            this == CONTAINS_DECORATION ||
            other == CONTAINS_DECORATION) return NONE;

        if (other == IS_ASSIGNED_FROM && this != IS_ASSIGNED_TO
            && this != CONTAINS_AS_FIELD) {
            return this; //a R b ← c implies a R c, but not for →
        }
        if (this == IS_ASSIGNED_TO && other != IS_ASSIGNED_FROM
            && other != IS_FIELD_OF) {
            return other; // a → b R c implies a R c, but not for ←
        }

        if (this == IS_ELEMENT_OF) {
            if (other == IS_SUBSET_OF) return IS_ELEMENT_OF;
            if (other == COULD_BE_ELEMENT_OF || other == SHARES_ELEMENTS) return COULD_BE_ELEMENT_OF;
            if (other == IS_IN_OBJECT_GRAPH || other == IS_FIELD_OF) return IS_IN_OBJECT_GRAPH;
            // (*)
            if (other == OBJECT_GRAPH_OVERLAPS) return OBJECT_GRAPH_OVERLAPS;
        }

        if (this == COULD_BE_ELEMENT_OF) {
            if (other == IS_SUBSET_OF) return COULD_BE_ELEMENT_OF;
        }

        if (this == IS_FIELD_OF) {
            if (other == IS_ELEMENT_OF
                || other == IS_SUBSET_OF
                || other == IS_IN_OBJECT_GRAPH) return IS_IN_OBJECT_GRAPH;
        }

        if (this == IS_SUBSET_OF) {
            if (other == IS_ELEMENT_OF
                || other == IS_FIELD_OF
                || other == IS_IN_OBJECT_GRAPH) return IS_IN_OBJECT_GRAPH;
            if (other == SHARES_ELEMENTS || other == SHARES_FIELDS) return OBJECT_GRAPH_OVERLAPS;

            // (*)
            if (other == OBJECT_GRAPH_CONTAINS || other == OBJECT_GRAPH_OVERLAPS) return OBJECT_GRAPH_OVERLAPS;
        }

        if (this == CONTAINS_AS_MEMBER) {
            // A ∋ a, a ∈ B -> A ~ B
            if (other == IS_ELEMENT_OF) return SHARES_ELEMENTS;
            if (other == IS_FIELD_OF
                || other == IS_SUBSET_OF
                || other == SHARES_ELEMENTS
                || other == SHARES_FIELDS
                || other == IS_IN_OBJECT_GRAPH
                || other == OBJECT_GRAPH_OVERLAPS) return OBJECT_GRAPH_OVERLAPS;
            if (other == CONTAINS_AS_FIELD
                || other == IS_SUPERSET_OF
                || other == OBJECT_GRAPH_CONTAINS) return OBJECT_GRAPH_CONTAINS;
        }

        if (this == CONTAINS_AS_FIELD) {
            // the equivalent of a ∈ A, a ∈ B -> A ~ B
            if (other == IS_FIELD_OF) return SHARES_FIELDS;
            if (other == IS_SUBSET_OF
                || other == IS_ELEMENT_OF
                || other == SHARES_ELEMENTS
                || other == SHARES_FIELDS
                || other == IS_IN_OBJECT_GRAPH) return OBJECT_GRAPH_OVERLAPS;
            if (other == CONTAINS_AS_MEMBER
                || other == IS_SUPERSET_OF
                || other == OBJECT_GRAPH_CONTAINS) return OBJECT_GRAPH_CONTAINS;
        }

        if (this == IS_SUPERSET_OF) {
            if (other == IS_SUBSET_OF || other == SHARES_ELEMENTS) return SHARES_ELEMENTS;
            if (other == CONTAINS_AS_FIELD || other == OBJECT_GRAPH_CONTAINS) return OBJECT_GRAPH_CONTAINS;
            if (other == CONTAINS_AS_MEMBER) return CONTAINS_AS_MEMBER;
            // mirror of ∈? ∘ ⊆ = ∈? (symmetry gap found when TestLinkNature gained the ?-natures)
            if (other == COULD_CONTAIN_AS_MEMBER) return COULD_CONTAIN_AS_MEMBER;
            if (other == IS_ELEMENT_OF
                || other == IS_FIELD_OF
                || other == SHARES_FIELDS
                || other == OBJECT_GRAPH_OVERLAPS // (*)
                || other == IS_IN_OBJECT_GRAPH) return OBJECT_GRAPH_OVERLAPS;
        }

        if (this == IS_IN_OBJECT_GRAPH) {
            if (other == IS_ELEMENT_OF
                || other == IS_FIELD_OF
                || other == IS_SUBSET_OF) return IS_IN_OBJECT_GRAPH;
            if (other == IS_SUPERSET_OF) return OBJECT_GRAPH_OVERLAPS; // (*)
        }

        if (this == OBJECT_GRAPH_CONTAINS) {
            if (other == CONTAINS_AS_MEMBER
                || other == IS_SUPERSET_OF
                || other == CONTAINS_AS_FIELD) return OBJECT_GRAPH_CONTAINS;
            if (other == IS_IN_OBJECT_GRAPH
                || other == SHARES_ELEMENTS
                || other == SHARES_FIELDS
                || other == IS_SUBSET_OF
                || other == IS_ELEMENT_OF
                || other == OBJECT_GRAPH_OVERLAPS // (*)
                || other == IS_FIELD_OF) return OBJECT_GRAPH_OVERLAPS;
        }

        if (this == COULD_CONTAIN_AS_MEMBER) {
            // mirror of ∈ ∘ ∈? = ∈? (symmetry gap found when TestLinkNature gained the ?-natures)
            if (other == CONTAINS_AS_MEMBER) return COULD_CONTAIN_AS_MEMBER;
        }

        if (this == SHARES_ELEMENTS) {
            if (other == CONTAINS_AS_MEMBER) return COULD_CONTAIN_AS_MEMBER;
            if (other == IS_SUBSET_OF) return SHARES_ELEMENTS;
            if (other == IS_ELEMENT_OF
                || other == IS_FIELD_OF
                || other == IS_IN_OBJECT_GRAPH
                || other == OBJECT_GRAPH_OVERLAPS
                || other == IS_SUPERSET_OF) return OBJECT_GRAPH_OVERLAPS;
        }

        if (this == SHARES_FIELDS) {
            if (other == IS_ELEMENT_OF
                || other == IS_FIELD_OF
                || other == IS_SUBSET_OF
                || other == IS_SUPERSET_OF
                || other == IS_IN_OBJECT_GRAPH)
                return OBJECT_GRAPH_OVERLAPS;
        }

        /* (*)
           "object graph overlaps" is one less accurate than "~", shares elements.
           The latter degrades into the former when a ⊆ and ⊇ reversal is encountered (e.g. TestConstructor,1, method A)
           or when the hidden content is wrapped in some record (TestMap,2, TestStream,testWrap2)
           In this context, ⊆ ⊇ ∈ ∋ is seen as spanning all internal structures, while ∩ either selects or wraps one.
           Therefore, we can maintain that the outcome is again ∩.
         */
        if (this == OBJECT_GRAPH_OVERLAPS) {
            if (other == IS_SUBSET_OF
                || other == IS_SUPERSET_OF
                || other == CONTAINS_AS_MEMBER
                || other == IS_ELEMENT_OF
                || other == SHARES_ELEMENTS
                || other == IS_IN_OBJECT_GRAPH) return OBJECT_GRAPH_OVERLAPS;
        }
        return NONE;
    }

    @Override
    public List<LinkNature> redundantFromUp() {
        if (this == IS_ELEMENT_OF || this == IS_SUBSET_OF || this == IS_IN_OBJECT_GRAPH) {
            // a.b ∈⊆≤ c => a ≤ c
            return List.of(IS_IN_OBJECT_GRAPH, OBJECT_GRAPH_OVERLAPS);
        }
        if (this == CONTAINS_AS_MEMBER || this == IS_SUPERSET_OF || this == OBJECT_GRAPH_CONTAINS) {
            // a.b ∋⊇≥ c => a ≥ c
            return List.of(OBJECT_GRAPH_CONTAINS, OBJECT_GRAPH_OVERLAPS);
        }
        if (isIdenticalTo()
            || this == IS_ASSIGNED_FROM || this == IS_ASSIGNED_TO
            || this == SHARES_ELEMENTS || this == SHARES_FIELDS) {
            return List.of(OBJECT_GRAPH_OVERLAPS, IS_FIELD_OF, CONTAINS_AS_FIELD);
        }
        return List.of(OBJECT_GRAPH_OVERLAPS);
    }

    @Override
    public List<LinkNature> redundantToUp() {
        if (this == IS_ELEMENT_OF || this == IS_SUBSET_OF || this == IS_IN_OBJECT_GRAPH) {
            // a ∈⊆≤~ b.c => a ≤ c
            return List.of(IS_IN_OBJECT_GRAPH, OBJECT_GRAPH_OVERLAPS);
        }
        if (this == CONTAINS_AS_MEMBER || this == IS_SUPERSET_OF || this == OBJECT_GRAPH_CONTAINS) {
            // a ∋⊇≥ b.c => a ≥ c
            return List.of(OBJECT_GRAPH_CONTAINS, OBJECT_GRAPH_OVERLAPS);
        }
        if (isIdenticalTo() || this == IS_ASSIGNED_FROM || this == IS_ASSIGNED_TO
            || this == SHARES_ELEMENTS || this == SHARES_FIELDS) {
            return List.of(OBJECT_GRAPH_OVERLAPS, CONTAINS_AS_FIELD, IS_FIELD_OF);
        }
        return List.of(OBJECT_GRAPH_OVERLAPS);
    }


    @Override
    public List<LinkNature> redundantUp() {
        if (isIdenticalTo() || this == IS_ASSIGNED_FROM || this == IS_ASSIGNED_TO) {
            return List.of(SHARES_FIELDS, OBJECT_GRAPH_OVERLAPS);
        }
        return List.of(OBJECT_GRAPH_OVERLAPS);
    }
}
