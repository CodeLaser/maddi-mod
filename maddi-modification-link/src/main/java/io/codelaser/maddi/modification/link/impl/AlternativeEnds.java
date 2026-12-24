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
    private static final boolean TRACE = Gate.isSet("ALTERNATIVEENDSTRACE");
    private static final int MAX_CHOICES = 256;

    private record Edge(Variable a, Variable b) {
    }

    private final MethodInfo methodInfo;
    private final StatementLookup statements;
    private final Set<Edge> always = new LinkedHashSet<>();
    // per local, for each statement that assigns it: its alternatives, each with its edges
    private final Map<Variable, List<List<Set<Edge>>>> assignments = new LinkedHashMap<>();
    private final Set<Variable> inLoop = new HashSet<>();

    // a part of what a call returns, or a constructor makes, as its summary says: '.array ← e'
    private record Part(Variable result, List<String> path, LinkNature nature, Variable to) {
    }

    private final Set<Part> parts = new HashSet<>(); // by the temporary for the result
    private final Set<Part> partsOfStatement = new HashSet<>(); // the same without it, for the local it is assigned to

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
        }
    }

    private static Part part(Variable result, Link link) {
        List<String> path = new ArrayList<>();
        for (Variable v = link.from(); ; ) {
            if (v instanceof FieldReference fr && fr.scopeVariable() != null && !v.equals(Util.primary(v))) {
                path.add(fr.fieldInfo().name());
                v = fr.scopeVariable();
            } else if (v instanceof DependentVariable dv && dv.arrayVariable() != null) {
                path.add("[" + dv.indexExpression() + "]");
                v = dv.arrayVariable();
            } else {
                return new Part(result, path, link.linkNature(), link.to());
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
                Variable from = Util.primary(link.from());
                if (from instanceof LocalVariable && !(from instanceof MarkerVariable)
                    && !(from instanceof ObjectCreationVariable)) {
                    ofLocal.computeIfAbsent(from, _ -> new ArrayList<>()).add(link);
                } else {
                    add(always, link);
                }
            }
        }
        ofLocal.forEach((local, links) -> {
            Set<Variable> whole = new LinkedHashSet<>();
            for (Link link : links) {
                if (isWholeSource(local, link)) whole.add(Util.primary(link.to()));
            }
            if (whole.isEmpty()) {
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
                if (ofSource != null) add(ofSource, link);
                if (isWholeSource(local, link) ? ofSource == null : ofResult(local, link)) {
                    add(made, link);
                } else if (ofSource == null) {
                    add(always, link);
                }
            }
            List<Set<Edge>> alternatives = new ArrayList<>(perSource.values());
            if (!made.isEmpty()) alternatives.add(made);
            assignments.computeIfAbsent(local, _ -> new ArrayList<>()).add(alternatives);
            if (inLoop(statementIndex)) inLoop.add(local);
        });
        partsOfStatement.clear();
    }

    private static boolean isWholeSource(Variable local, Link link) {
        return local.equals(link.from()) && link.linkNature().isAssignedFrom();
    }

    private static void add(Set<Edge> edges, Link link) {
        Variable a = Util.primary(link.from());
        Variable b = Util.primary(link.to());
        // what is returned is read by the caller only: it connects nothing here
        if (a == null || b == null || a instanceof ReturnVariable || b instanceof ReturnVariable) return;
        if (!a.equals(b)) edges.add(new Edge(a, b));
        addScope(edges, a);
        addScope(edges, b);
    }

    // a field of this is a primary of its own
    private static void addScope(Set<Edge> edges, Variable v) {
        if (v instanceof FieldReference fr && fr.scopeVariable() instanceof This thisVar) edges.add(new Edge(v, thisVar));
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

        Groups(Map<Variable, Variable> parent) {
            this.parent = new HashMap<>(parent);
        }

        Variable find(Variable v) {
            Variable p = v;
            for (Variable q = parent.get(p); q != null; q = parent.get(p)) p = q;
            return p;
        }

        void add(Iterable<Edge> edges) {
            for (Edge e : edges) {
                Variable a = find(e.a);
                Variable b = find(e.b);
                if (!a.equals(b)) parent.put(a, b);
            }
        }

        boolean connected(Variable a, Variable b) {
            return find(a).equals(find(b));
        }
    }

    private Groups all;
    private List<Groups> choices;

    private void prepare() {
        Groups base = new Groups(Map.of());
        base.add(always);
        all = new Groups(base.parent);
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
        choices = new ArrayList<>(List.of(base));
        for (List<Set<Edge>> alternatives : open) {
            List<Groups> next = new ArrayList<>();
            for (Groups groups : choices) {
                for (Set<Edge> alternative : alternatives) {
                    Groups chosen = new Groups(groups.parent);
                    chosen.add(alternative);
                    next.add(chosen);
                }
            }
            choices = next;
        }
    }

    /** Whether no execution makes this link: its ends are in different alternatives of the variables they meet in. */
    boolean exclusive(Link link) {
        Variable from = Util.primary(link.from());
        Variable to = Util.primary(link.to());
        if (from == null || to == null || from.equals(to) || to instanceof LocalVariable || to instanceof ReturnVariable
            || to instanceof ObjectCreationVariable) return false;
        if (choices == null) prepare();
        if (choices.size() == 1 || !all.connected(from, to)) return false;
        if (choices.stream().anyMatch(c -> c.connected(from, to))) return false;
        if (TRACE) System.out.println("ALTERNATIVEENDS " + methodInfo.fullyQualifiedName() + " " + link);
        return true;
    }
}
