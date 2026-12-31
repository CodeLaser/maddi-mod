package io.codelaser.maddi.modification.link.impl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.statement.LoopStatement;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.impl.localvar.IntermediateVariable;
import io.codelaser.maddi.modification.link.impl.localvar.MarkerVariable;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.modification.prepwork.variable.ObjectCreationVariable;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;

/*
 CodeLaser/maddi-mod#246, on by default, opt-out NOALTERNATIVEENDS. 'r = pick(e)' where pick returns EMPTY, or a new object that holds e: the
 facts 'r ← EMPTY' and 'r.array ← e' are about two executions. Composed through r they link e to EMPTY, which none makes.

 The method's own facts, statement by statement, as edges between the primaries of their two ends. A local that is assigned
 once, not in a loop, holds one of its alternatives in an execution. A link of a parameter to another variable stays when the
 two are connected under some choice of alternatives: 'r.next = q', both from pick, connects e and EMPTY under one. It also
 stays when they are not connected with all alternatives together: then the facts here are incomplete.
 */
class AlternativeEnds {
    // settable for tests
    static boolean enabled = !Gate.isSet("NOALTERNATIVEENDS");
    /*
     On by default since 2026-12-28, opt-out NOALTERNATIVEFACES (#246): three more things that are about one alternative only. When the result is EMPTY, 'r.element ←
     EMPTY.element' says nothing more, and nothing about the new object that it is otherwise. A method returns once: what two
     return statements say is about two executions. And in the links of the returned value, 'rv.array[0] → EMPTY.element', a field of
     the new object with another field of EMPTY, has no execution either. For a shared object only, in a static field: the facts
     here are incomplete ('entries.forEach(e -> contents.add(e)); return this;'), and what is not seen of 'this' may be there
     (guava's ImmutableMultiset.Builder.addAll). Settable for tests.
     */
    static boolean faces = !Gate.isSet("NOALTERNATIVEFACES");
    /*
     On by default since 2026-12-29, opt-out NOFLOWENDS (#246): 'r = empty(); for (T t : es) r = r.prepend(t);' has no choices, as r is assigned in a loop. But a
     fact 'x ← y', and what a call or a constructor says of its result, has a direction: x may be y, or the result holds e. y and
     e hold nothing more by it, and two values that flow into one variable have nothing to do with each other. All other facts,
     'r.next = t' first, connect both ends, and whatever each end may be. For a shared object only, as with faces. Settable
     for tests.
     */
    static boolean flow = !Gate.isSet("NOFLOWENDS");
    private static final boolean TRACE = Gate.isSet("ALTERNATIVEENDSTRACE");
    private static final int MAX_CHOICES = 256;

    // same: 'a ← b', the two are one object
    private record Edge(Variable a, Variable b, boolean same, Rule rule) {
    }

    // which of the two rules goes by a fact: the one from before ALTERNATIVEFACES, whose choices stay as they were, or the new one
    private enum Rule {
        BOTH, OLD, NEW
    }

    private final Flow flows = new Flow();

    private final MethodInfo methodInfo;
    private final StatementLookup statements;
    private final Set<Edge> always = new LinkedHashSet<>();
    // per local, for each statement that assigns it: its alternatives, each with its edges
    private final Map<Variable, List<List<Set<Edge>>>> assignments = new LinkedHashMap<>();
    private final Set<Variable> inLoop = new HashSet<>();
    // what is returned: an alternative per return statement, and per alternative of the value there
    private final List<Set<Edge>> returned = new ArrayList<>();

    // a part of what a call returns, or a constructor makes, as its summary says: '.array ← e'
    private record Part(Variable result, List<String> path, LinkNature nature, Variable to) {
    }

    private final Set<Part> parts = new HashSet<>(); // by the temporary for the result
    private final Set<Part> partsOfStatement = new HashSet<>(); // the same without it, for the local it is assigned to
    // both without the nature, to look up what is said of a part: a method can have thousands of links and parts
    private final Set<Part> said = new HashSet<>();
    private final Set<Part> saidInStatement = new HashSet<>();

    AlternativeEnds(MethodInfo methodInfo) {
        this.methodInfo = methodInfo;
        this.statements = new StatementLookup(methodInfo);
    }

    /** The links of the result of a call or a constructor, before anything is done with that result. */
    void result(Links links) {
        if (links == null || links.primary() == null) return;
        for (Link link : links) {
            if (!links.primary().equals(Util.primary(link.from()))) continue;
            Part part = part(links.primary(), link);
            parts.add(part);
            partsOfStatement.add(new Part(null, part.path, part.nature, part.to));
            said.add(new Part(part.result, part.path, null, part.to));
            saidInStatement.add(new Part(null, part.path, null, part.to));
        }
    }

    /**
     What a callee stores of its arguments in a static field, 'store(e)' with '0:e → EMPTY.array'. It is not among the links of the
     statement, and is no alternative.
     */
    void stored(MethodLinkedVariables callee, List<Result> arguments) {
        if (!faces) return;
        for (int i = 0; i < Math.min(callee.ofParameters().size(), arguments.size()); i++) {
            Links ofArgument = arguments.get(i).links();
            if (ofArgument == null || ofArgument.primary() == null) continue;
            Variable argument = Util.primary(ofArgument.primary());
            for (Link link : callee.ofParameters().get(i)) {
                Variable to = Util.primary(link.to());
                if (argument != null && isShared(to)) {
                    always.add(new Edge(argument, to, false, Rule.NEW));
                    flows.connect(argument, to);
                }
            }
        }
    }

    // 'n.m = e', a statement that stores in a field of a local: by path and value
    private final Set<Part> storedIn = new HashSet<>();

    /**
     #341: 'n.m = e' has e in whatever n is, 'n = c ? q : new N(e)' in the new object only. Whether a statement stores the value in
     that field. A store of a local counts: it may be the value under another name.
     */
    boolean isStored(Variable field, Variable value) {
        List<String> path = path(field);
        return storedIn.stream().anyMatch(p -> p.path.equals(path)
                                               && (p.to.equals(value) || Util.primary(p.to) instanceof LocalVariable));
    }

    // '(c ? q : new N()).m = e': by the field of the expression, what the expression can be
    private final Map<Variable, Set<Variable>> expressionOwners = new HashMap<>();

    /**
     #341, a store in a field of an expression. The graph says of both q.next and q that they contain '(c ? q.next : p).m': the
     values the expression is assigned from are the owners.
     */
    void storedInExpression(Variable target, Variable scopePrimary, Map<Variable, Links> links) {
        Variable field = fieldOfExpression(target);
        if (field == null) return;
        Set<Variable> owners = expressionOwners.computeIfAbsent(field, _ -> new LinkedHashSet<>());
        Set<Variable> done = new HashSet<>();
        List<Variable> todo = new ArrayList<>(List.of(scopePrimary));
        while (!todo.isEmpty()) {
            Variable v = todo.removeLast();
            if (!done.add(v)) continue;
            Links ofV = links.get(v);
            if (ofV == null) continue;
            for (Link link : ofV) {
                if (!isWholeSource(v, link)) continue;
                if (link.to() instanceof IntermediateVariable) todo.add(link.to());
                else if (!(link.to() instanceof ObjectCreationVariable) && !(link.to() instanceof MarkerVariable)) {
                    owners.add(link.to());
                }
            }
        }
        if (TRACE) System.out.println("EXPRESSIONOWNERS " + methodInfo.fullyQualifiedName() + " " + field + " " + owners);
    }

    /** The owners of what a statement stores in this field of an expression, or below it; empty for any other variable. */
    Set<Variable> expressionOwners(Variable variable) {
        if (expressionOwners.isEmpty()) return Set.of();
        Variable field = fieldOfExpression(variable);
        return field == null ? Set.of() : expressionOwners.getOrDefault(field, Set.of());
    }

    // '(..).next' of '(..).next.value'; null when it does not start at an expression
    static Variable fieldOfExpression(Variable variable) {
        Variable v = variable;
        while (v instanceof FieldReference fr && fr.scopeVariable() != null) v = fr.scopeVariable();
        return v instanceof FieldReference fr && !fr.isStatic() ? v : null;
    }

    void traceStored(Link link, Variable through, Variable field) {
        if (!TRACE) return;
        List<String> path = path(field);
        System.out.println("CHOICESTORE " + methodInfo.fullyQualifiedName() + " " + link + " also " + through + " stored "
                           + storedIn.stream().filter(p -> p.path.equals(path)).map(p -> String.valueOf(p.to)).toList());
    }

    // 'n.m ← e' and 'e → n.m'; in 'k.left ← n.m' n.m is read
    private void store(Link link) {
        if (link.linkNature().isAssignedFrom()) store(link.from(), link.to());
        else if (link.linkNature() == LinkNatureImpl.IS_ASSIGNED_TO) store(link.to(), link.from());
    }

    private void store(Variable field, Variable value) {
        List<String> path = path(field);
        if (path.isEmpty() || !(Util.primary(field) instanceof LocalVariable local)) return;
        // not what a call or a constructor in this statement says of its result, seen from either end
        if (isSaid(local, path, value)) return;
        // 'bal(ln.color(1))': a part of the result is ln.color(1).e; nothing is stored in what color returned
        if (local instanceof IntermediateVariable && isSaid(Util.primary(value), path(value), field)) return;
        storedIn.add(new Part(null, path, null, value));
    }

    private boolean isSaid(Variable result, List<String> path, Variable to) {
        return said.contains(new Part(result, path, null, to)) || saidInStatement.contains(new Part(null, path, null, to));
    }

    private static Part part(Variable result, Link link) {
        return part(result, link.from(), link.linkNature(), link.to());
    }

    private static Part part(Variable result, Variable of, LinkNature nature, Variable to) {
        List<String> path = new ArrayList<>();
        for (Variable v = of; ; ) {
            if (v instanceof FieldReference fr && fr.scopeVariable() != null && !v.equals(Util.primary(v))) {
                path.add(fr.fieldInfo().name());
                v = fr.scopeVariable();
            } else if (v instanceof DependentVariable dv && dv.arrayVariable() != null) {
                path.add("[" + dv.indexExpression() + "]");
                v = dv.arrayVariable();
            } else {
                return new Part(result, path, nature, to);
            }
        }
    }

    // 'getCurrent().properties.put(k, v)': v is in the result of the first call because this method puts it there. It is no
    // alternative to what that call returns
    private boolean ofResult(Variable local, Link link) {
        return local instanceof IntermediateVariable ? parts.contains(part(local, link))
                : partsOfStatement.contains(part(null, link));
    }

    void record(String statementIndex, Iterable<Links> newLinks) {
        Map<Variable, List<Link>> ofLocal = new LinkedHashMap<>();
        for (Links links : newLinks) {
            for (Link link : links) {
                store(link);
                if (flow) flow(link);
                Variable from = Util.primary(link.from());
                if (faces && from instanceof ReturnVariable) {
                    ofLocal.computeIfAbsent(from, _ -> new ArrayList<>()).add(link);
                } else if (from instanceof LocalVariable && !(from instanceof MarkerVariable)
                    && !(from instanceof ObjectCreationVariable)) {
                    ofLocal.computeIfAbsent(from, _ -> new ArrayList<>()).add(link);
                } else {
                    add(always, link);
                }
            }
        }
        ofLocal.forEach((local, links) -> {
            boolean isReturned = local instanceof ReturnVariable;
            Set<Variable> whole = new LinkedHashSet<>();
            for (Link link : links) {
                if (isWholeSource(local, link)) whole.add(Util.primary(link.to()));
            }
            if (whole.isEmpty()) {
                if (isReturned) {
                    Set<Edge> only = new LinkedHashSet<>();
                    links.forEach(link -> add(only, link, true));
                    returned.add(only);
                    return;
                }
                links.forEach(link -> add(always, link));
                return;
            }
            Map<Variable, Set<Edge>> perSource = new LinkedHashMap<>();
            // the objects made on the way, with all that is said of the parts
            Set<Edge> made = new LinkedHashSet<>();
            whole.stream().filter(s -> !(s instanceof ObjectCreationVariable))
                    .forEach(s -> perSource.put(s, new LinkedHashSet<>()));
            for (Link link : links) {
                Set<Edge> ofSource = perSource.get(Util.primary(link.to()));
                if (ofSource != null) add(ofSource, link, isReturned);
                if (isWholeSource(local, link) ? ofSource == null : isReturned || ofResult(local, link)) {
                    boolean face = faces && ofSource != null && isShared(Util.primary(link.to())) && sameFace(link);
                    add(made, link, isReturned, face ? Rule.OLD : Rule.BOTH);
                } else if (ofSource == null) {
                    add(always, link);
                }
            }
            List<Set<Edge>> alternatives = new ArrayList<>(perSource.values());
            if (!made.isEmpty()) alternatives.add(made);
            if (isReturned) {
                returned.addAll(alternatives);
                return;
            }
            assignments.computeIfAbsent(local, _ -> new ArrayList<>()).add(alternatives);
            if (inLoop(statementIndex)) inLoop.add(local);
        });
        partsOfStatement.clear();
        saidInStatement.clear();
    }

    private void flow(Link link) {
        Variable from = Util.primary(link.from());
        Variable to = Util.primary(link.to());
        // what is returned is read by the caller only
        if (from == null || to == null || from instanceof ReturnVariable || to instanceof ReturnVariable) return;
        for (Variable v : new Variable[]{from, to}) {
            if (v instanceof FieldReference fr && fr.scopeVariable() instanceof This thisVar) flows.connect(v, thisVar);
        }
        if (from.equals(to)) return;
        LinkNature reverse = link.linkNature().reverse();
        if (isWholeSource(from, link) || saysOfResult(from, link.from(), link.linkNature(), link.to())) {
            flows.direct(from, to);
        } else if (to.equals(link.to()) && reverse.isAssignedFrom()
                   || saysOfResult(to, link.to(), reverse, link.from())) {
            flows.direct(to, from);
        } else {
            flows.connect(from, to);
        }
    }

    private boolean saysOfResult(Variable local, Variable of, LinkNature nature, Variable to) {
        return local instanceof IntermediateVariable ? parts.contains(part(local, of, nature, to))
                : local instanceof LocalVariable && partsOfStatement.contains(part(null, of, nature, to));
    }

    /*
     Which variables may have an object in common. 'direct': the first may be, or holds, the second. 'connect': a part of the one
     is a part of the other, and so for whatever each of them may be.
     */
    private static final class Flow {
        private final Map<Variable, Set<Variable>> direct = new LinkedHashMap<>();
        private final Set<List<Variable>> connected = new LinkedHashSet<>();
        private final Map<Variable, Variable> parent = new HashMap<>();
        private boolean closed;

        void direct(Variable from, Variable to) {
            direct.computeIfAbsent(from, _ -> new LinkedHashSet<>()).add(to);
            closed = false;
        }

        void connect(Variable a, Variable b) {
            connected.add(List.of(a, b));
            closed = false;
        }

        private Variable find(Variable v) {
            return Groups.find(parent, v);
        }

        // by representative
        private Set<Variable> reach(Variable start, Map<Variable, Set<Variable>> edges) {
            Set<Variable> seen = new LinkedHashSet<>();
            List<Variable> todo = new ArrayList<>(List.of(find(start)));
            while (!todo.isEmpty()) {
                Variable v = todo.removeLast();
                if (seen.add(v)) todo.addAll(edges.getOrDefault(v, Set.of()));
            }
            return seen;
        }

        private Map<Variable, Set<Variable>> edges() {
            Map<Variable, Set<Variable>> edges = new HashMap<>();
            direct.forEach((from, tos) -> tos.forEach(to ->
                    edges.computeIfAbsent(find(from), _ -> new LinkedHashSet<>()).add(find(to))));
            return edges;
        }

        // every round but the last joins two groups
        private void close() {
            for (boolean changed = true; changed; ) {
                changed = false;
                Map<Variable, Set<Variable>> edges = edges();
                for (List<Variable> pair : connected) {
                    Set<Variable> together = reach(pair.getFirst(), edges);
                    together.addAll(reach(pair.getLast(), edges));
                    Variable first = find(together.iterator().next());
                    for (Variable v : together) {
                        Variable root = find(v);
                        if (!root.equals(first)) {
                            parent.put(root, first);
                            changed = true;
                        }
                    }
                }
            }
            closed = true;
        }

        boolean meet(Variable a, Variable b) {
            if (!closed) close();
            Map<Variable, Set<Variable>> edges = edges();
            Set<Variable> ofA = reach(a, edges);
            return reach(b, edges).stream().anyMatch(ofA::contains);
        }
    }

    private static boolean isWholeSource(Variable local, Link link) {
        return local.equals(link.from()) && link.linkNature().isAssignedFrom();
    }

    // 'r.element ← EMPTY.element': what 'r ← EMPTY' says already
    private static boolean sameFace(Link link) {
        return !path(link.from()).isEmpty() && path(link.from()).equals(path(link.to()));
    }

    private static boolean isShared(Variable v) {
        return v instanceof FieldReference fr && fr.isStatic();
    }

    private static List<String> path(Variable v) {
        return part(null, v, null, null).path;
    }

    private static void add(Set<Edge> edges, Link link) {
        add(edges, link, false);
    }

    private static void add(Set<Edge> edges, Link link, boolean ofReturned) {
        add(edges, link, ofReturned, Rule.BOTH);
    }

    private static void add(Set<Edge> edges, Link link, boolean ofReturned, Rule rule) {
        Variable a = Util.primary(link.from());
        Variable b = Util.primary(link.to());
        // what is returned is read by the caller only: it connects nothing here
        if (a == null || b == null || !ofReturned && (a instanceof ReturnVariable || b instanceof ReturnVariable)) return;
        if (!a.equals(b)) edges.add(new Edge(a, b, isWholeSource(a, link) && b.equals(link.to()), rule));
        addScope(edges, a);
        addScope(edges, b);
    }

    // a field of this is a primary of its own
    private static void addScope(Set<Edge> edges, Variable v) {
        if (v instanceof FieldReference fr && fr.scopeVariable() instanceof This thisVar) edges.add(new Edge(v, thisVar, false, Rule.BOTH));
    }

    private boolean inLoop(String statementIndex) {
        // '2.0.1': statement 1 in block 0 of statement 2
        for (int dot = statementIndex.indexOf('.'); dot > 0; ) {
            Statement enclosing = statements.get(statementIndex.substring(0, dot));
            // not an index of this body: no choices
            if (enclosing == null || enclosing instanceof LoopStatement) return true;
            int block = statementIndex.indexOf('.', dot + 1);
            dot = block < 0 ? -1 : statementIndex.indexOf('.', block + 1);
        }
        Statement statement = statements.get(statementIndex);
        return statement == null || statement instanceof LoopStatement;
    }

    private static final class Groups {
        final Map<Variable, Variable> parent;
        final Map<Variable, Variable> parentSame;

        final Rule rule;

        Groups(Rule rule) {
            this.rule = rule;
            parent = new HashMap<>();
            parentSame = new HashMap<>();
        }

        Groups(Groups groups) {
            rule = groups.rule;
            parent = new HashMap<>(groups.parent);
            parentSame = new HashMap<>(groups.parentSame);
        }

        private static Variable find(Map<Variable, Variable> parent, Variable v) {
            Variable p = v;
            for (Variable q = parent.get(p); q != null; q = parent.get(p)) p = q;
            return p;
        }

        void add(Iterable<Edge> edges) {
            for (Edge e : edges) {
                if (e.rule != Rule.BOTH && e.rule != rule) continue;
                join(parent, e);
                if (e.same) join(parentSame, e);
            }
        }

        private static void join(Map<Variable, Variable> parent, Edge e) {
            Variable a = find(parent, e.a);
            Variable b = find(parent, e.b);
            if (!a.equals(b)) parent.put(a, b);
        }

        boolean connected(Variable a, Variable b) {
            return find(parent, a).equals(find(parent, b));
        }

        boolean same(Variable a, Variable b) {
            return find(parentSame, a).equals(find(parentSame, b));
        }
    }

    // the facts together, and per choice of alternatives
    private record Facts(Groups all, List<Groups> choices) {
        // connected, but not by any choice
        boolean apart(Variable from, Variable to) {
            return choices.size() > 1 && all.connected(from, to) && choices.stream().noneMatch(c -> c.connected(from, to));
        }
    }

    private Facts old;
    private Facts withFaces;
    // the same with what is returned
    private Facts withReturned;

    private Facts prepare(Rule rule) {
        Groups base = new Groups(rule);
        base.add(always);
        Groups all = new Groups(base);
        List<List<Set<Edge>>> open = new ArrayList<>();
        int product = 1;
        for (Map.Entry<Variable, List<List<Set<Edge>>>> e : assignments.entrySet()) {
            e.getValue().forEach(alternatives -> alternatives.forEach(all::add));
            List<Set<Edge>> once = e.getValue().getFirst();
            if (e.getValue().size() == 1 && once.size() > 1 && !inLoop.contains(e.getKey())
                && product * once.size() <= MAX_CHOICES) {
                open.add(once);
                product *= once.size();
            } else {
                e.getValue().forEach(alternatives -> alternatives.forEach(base::add));
            }
        }
        List<Groups> choices = new ArrayList<>(List.of(base));
        for (List<Set<Edge>> alternatives : open) choices = chosen(choices, alternatives);
        return new Facts(all, choices);
    }

    private static List<Groups> chosen(List<Groups> choices, List<Set<Edge>> alternatives) {
        List<Groups> next = new ArrayList<>();
        for (Groups groups : choices) {
            for (Set<Edge> alternative : alternatives) {
                Groups chosen = new Groups(groups);
                chosen.add(alternative);
                next.add(chosen);
            }
        }
        return next;
    }

    private Facts withReturned() {
        if (withReturned == null) {
            withFaces = prepare(Rule.NEW);
            Groups all = new Groups(withFaces.all);
            returned.forEach(all::add);
            int product = withFaces.choices.size() * returned.size();
            withReturned = new Facts(all, product < 2 || product > MAX_CHOICES ? List.of()
                    : chosen(withFaces.choices, returned));
        }
        return withReturned;
    }

    /** Whether no execution makes this link: its ends are in different alternatives of the variables they meet in. */
    boolean exclusive(Link link) {
        Variable from = Util.primary(link.from());
        Variable to = Util.primary(link.to());
        if (from == null || to == null || from.equals(to) || to instanceof LocalVariable || to instanceof ReturnVariable
            || to instanceof ObjectCreationVariable) return false;
        boolean exclusive = from instanceof ReturnVariable ? acrossFields(link, from, to) : exclusive(from, to);
        if (exclusive && TRACE) System.out.println("ALTERNATIVEENDS " + methodInfo.fullyQualifiedName() + " " + link);
        return exclusive;
    }

    private boolean exclusive(Variable from, Variable to) {
        if (old == null) old = prepare(Rule.OLD);
        if (old.apart(from, to)) return true;
        if (flow && isShared(to) && old.all.connected(from, to) && !flows.meet(from, to)) return true;
        if (!faces || !isShared(to)) return false;
        Facts returned = withReturned();
        // connected by what is returned only, or not at all: the first counts for the shared object
        return withFaces.all.connected(from, to) ? withFaces.apart(from, to) : returned.apart(from, to);
    }

    /*
     'rv.array[0] → EMPTY.element': in one alternative the returned value is EMPTY, and its array is EMPTY's; in no other has it to
     do with EMPTY. Real fields only: what a virtual field holds has to do with the other fields.
     */
    private boolean acrossFields(Link link, Variable rv, Variable to) {
        if (!faces || !isShared(to) || Util.virtual(link.from()) || Util.virtual(link.to())) return false;
        List<String> from = path(link.from());
        List<String> of = path(link.to());
        if (from.isEmpty() || of.isEmpty() || from.equals(of)) return false;
        List<Groups> choices = withReturned().choices;
        return choices.stream().anyMatch(c -> c.same(rv, to))
               && choices.stream().noneMatch(c -> c.connected(rv, to) && !c.same(rv, to));
    }
}
