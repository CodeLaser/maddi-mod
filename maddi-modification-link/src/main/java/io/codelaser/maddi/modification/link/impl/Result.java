package io.codelaser.maddi.modification.link.impl;

import java.util.*;

import org.jetbrains.annotations.NotNull;

import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.impl.localvar.FunctionalInterfaceVariable;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.LinkedVariables;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;

/*
primary = end result
links = additional links for parts of the result
extra = link information about unrelated variables
 */
public class Result {
    private final Links links;
    private final LinkedVariables extra;
    private final Map<Variable, Set<MethodInfo>> modified;
    // the subset of modified whose objects are modified only in their hidden content (#25): a variable that is
    // marked structurally anywhere in the evaluation leaves this set, so an entry here is deep-only everywhere
    private final Set<Variable> deepOnlyModified;
    private final List<ExpressionVisitor.WriteMethodCall> writeMethodCalls;
    private final Map<Variable, Set<TypeInfo>> casts;
    private final Set<Variable> erase;
    private final Set<LocalVariable> variablesRepresentingConstants;

    /*
     #224, gate NOSLOTONLYSHARES (WriteLinksAndModification.slotOnlyShares): per modified variable, whether every
     mark it has is a modification of its own fields only, by a call whose summary names what else it modifies
     (MethodModification.Modified.slotOnly). Absent: not known, read as false. Kept by the copies that keep the modified variables.
     */
    private final Map<Variable, Boolean> slotOnly = new HashMap<>();

    private Expression evaluated;
    // the primary of a field reference's scope when that scope is an EXPRESSION ('requireNonNull(t).next'): an
    // assignment to the field modifies it (see ExpressionVisitor.assignment). Not carried by merge.
    private Variable expressionScopePrimary;

    public Result(Links links,
                  LinkedVariables extra,
                  Map<Variable, Set<MethodInfo>> modified,
                  Set<Variable> deepOnlyModified,
                  List<ExpressionVisitor.WriteMethodCall> writeMethodCalls,
                  Map<Variable, Set<TypeInfo>> casts,
                  Set<Variable> erase,
                  Set<LocalVariable> variablesRepresentingConstants) {
        this.links = links;
        this.extra = extra;
        this.modified = modified;
        this.deepOnlyModified = deepOnlyModified;
        this.writeMethodCalls = writeMethodCalls;
        this.casts = casts;
        this.erase = erase;
        this.variablesRepresentingConstants = variablesRepresentingConstants;
        if (MOD_TRACE != null) traceModified(modified);
    }

    // DIAGNOSTIC (#174): MODTRACE=<fqn substring>. A result whose modified set holds a matching variable prints the
    // code path that built it, once per distinct path
    private static final String MOD_TRACE = Gate.get("MODTRACE");
    private static final java.util.Set<String> MOD_TRACE_SEEN = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void traceModified(Map<Variable, Set<MethodInfo>> modified) {
        if (modified == null) return;
        for (Variable v : modified.keySet()) {
            if (!v.fullyQualifiedName().contains(MOD_TRACE)) continue;
            StringBuilder sb = new StringBuilder();
            StackTraceElement[] st = new Throwable().getStackTrace();
            for (int i = 2; i < Math.min(st.length, 12); i++) {
                sb.append("\n    ").append(st[i].getClassName().replaceAll(".*\\.", "")).append('.')
                        .append(st[i].getMethodName()).append(':').append(st[i].getLineNumber());
            }
            String path = sb.toString();
            if (MOD_TRACE_SEEN.add(v + path)) System.out.println("MODTRACE-RESULT " + v + " causes=" + modified.get(v) + path);
        }
    }

    public Result(Links links, LinkedVariables extra) {
        this(links, extra, new HashMap<>(), new HashSet<>(), new ArrayList<>(), new HashMap<>(), new HashSet<>(),
                new HashSet<>());
    }

    @Override
    public String toString() {
        return "Result{" +
               "links=" + links +
               (extra.isEmpty() ? "" : ", extra=" + extra) +
               (modified.isEmpty() ? "" : ", modified=" + modified) +
               (deepOnlyModified.isEmpty() ? "" : ", deepOnly=" + deepOnlyModified) +
               (writeMethodCalls.isEmpty() ? "" : ", writeMethodCalls=" + writeMethodCalls) +
               (casts.isEmpty() ? "" : ", casts=" + casts) +
               (erase.isEmpty() ? "" : ", erase=" + erase) +
               (variablesRepresentingConstants.isEmpty() ? "" : ", variablesRepresentingConstants=" + variablesRepresentingConstants) +
               ", evaluated=" + evaluated +
               '}';
    }

    public Expression getEvaluated() {
        return evaluated;
    }

    public Variable expressionScopePrimary() {
        return expressionScopePrimary;
    }

    public Result setExpressionScopePrimary(Variable expressionScopePrimary) {
        this.expressionScopePrimary = expressionScopePrimary;
        return this;
    }

    public Result setEvaluated(Expression evaluated) {
        // ⛔ EMPTY is one JVM-wide instance (ExpressionVisitor.EMPTY), returned for a TypeExpression among others;
        // writing the evaluated expression INTO it made the last static scope of one parse the scope of every
        // later static field reference, in every later parse in the JVM (CodeLaser/maddi#83: Registry.INSTANCE printed as
        // List.INSTANCE). A constant gets a copy.
        if (this == ExpressionVisitor.EMPTY) {
            Result copy = new Result(links, extra);
            copy.evaluated = evaluated;
            return copy;
        }
        this.evaluated = evaluated;
        return this;
    }

    public void addErase(Variable variable) {
        this.erase.add(variable);
    }

    public @NotNull Result addExtra(Map<Variable, Links> linkedVariables) {
        if (!linkedVariables.isEmpty()) {
            return keepSlotOnly(new Result(links, extra.merge(new LinkedVariablesImpl(linkedVariables)),
                    modified, deepOnlyModified, writeMethodCalls, casts, erase,
                    variablesRepresentingConstants));
        }
        return this;
    }

    /** Structural modifications: the variables' objects themselves are modified. */
    public Result addModified(Set<Variable> variables, MethodInfo methodThatCausesModification) {
        return addModified(variables, Set.of(), methodThatCausesModification);
    }

    /**
     * Modifications, of which those in {@code deepOnly} touch only the hidden content of the variable's object
     * (#25). A variable already marked structurally stays structural; one marked deep-only here and structurally
     * later becomes structural.
     */
    public Result addModified(Set<Variable> variables, Set<Variable> deepOnly, MethodInfo methodThatCausesModification) {
        for (Variable variable : variables) {
            boolean wasStructural = this.modified.containsKey(variable) && !this.deepOnlyModified.contains(variable);
            Set<MethodInfo> methodInfos = this.modified.computeIfAbsent(variable, _ -> new HashSet<>());
            if (methodThatCausesModification != null) methodInfos.add(methodThatCausesModification);
            slotOnly.put(variable, false);
            if (deepOnly.contains(variable)) {
                if (!wasStructural) this.deepOnlyModified.add(variable);
            } else {
                this.deepOnlyModified.remove(variable);
            }
        }
        if (MOD_TRACE != null) traceModified(this.modified);
        return this;
    }

    /** The deep-only subset of {@code variables}, as this result has them. */
    public Set<Variable> deepOnlyAmong(Set<Variable> variables) {
        if (deepOnlyModified.isEmpty()) return Set.of();
        Set<Variable> result = new HashSet<>(variables);
        result.retainAll(deepOnlyModified);
        return result;
    }

    public Result add(ExpressionVisitor.WriteMethodCall writeMethodCall) {
        this.writeMethodCalls.add(writeMethodCall);
        return this;
    }

    public Result addCasts(Map<Variable, Set<TypeInfo>> map) {
        map.forEach((v, tiSet) -> this.casts.computeIfAbsent(v, _ -> new HashSet<>())
                .addAll(tiSet));
        return this;
    }

    public Result addCast(Variable variable, TypeInfo pt) {
        this.casts.computeIfAbsent(variable, _ -> new HashSet<>()).add(pt);
        return this;
    }

    public Result addVariableRepresentingConstant(LocalVariable lv) {
        this.variablesRepresentingConstants.add(lv);
        return this;
    }

    public Result addVariablesRepresentingConstant(List<Result> params) {
        params.forEach(p -> this.variablesRepresentingConstants.addAll(p.variablesRepresentingConstants));
        return this;
    }

    public Result addVariablesRepresentingConstant(Result object) {
        this.variablesRepresentingConstants.addAll(object.variablesRepresentingConstants);
        return this;
    }

    public Set<Variable> erase() {
        return erase;
    }

    public Map<Variable, Set<TypeInfo>> casts() {
        return casts;
    }

    public LinkedVariables extra() {
        return extra;
    }

    public Links links() {
        return links;
    }

    public List<ExpressionVisitor.WriteMethodCall> writeMethodCalls() {
        return writeMethodCalls;
    }

    /* a copy with the same modified variables keeps what is known of them (#224); absent reads as false */
    private Result keepSlotOnly(Result copy) {
        copy.slotOnly.putAll(slotOnly);
        return copy;
    }

    /** Marks modified variables whose only marks so far are this one call's modification of their own fields. */
    public Result markSlotOnly(Set<Variable> variables) {
        for (Variable v : variables) {
            if (modified.containsKey(v)) slotOnly.put(v, true);
        }
        return this;
    }

    /** The modified variables all of whose marks modify only their own fields (#224). */
    public Set<Variable> slotOnly() {
        Set<Variable> set = new HashSet<>();
        slotOnly.forEach((v, b) -> {
            if (b) set.add(v);
        });
        return set;
    }

    public Map<Variable, Set<MethodInfo>> modified() {
        return modified;
    }

    public Set<Variable> deepOnlyModified() {
        return deepOnlyModified;
    }

    public Set<LocalVariable> variablesRepresentingConstants() {
        return variablesRepresentingConstants;
    }

    public Result with(Links links) {
        return keepSlotOnly(new Result(links, extra, modified, deepOnlyModified, writeMethodCalls, casts,
                erase, variablesRepresentingConstants)).setEvaluated(evaluated);
    }

    public Result merge(Result other) {
        if (this == ExpressionVisitor.EMPTY) return other;
        if (other == ExpressionVisitor.EMPTY) return this;
        LinkedVariables combinedExtra = extra.isEmpty() ? other.extra : extra.merge(other.extra);
        if (other.links != null && other.links.primary() != null) {
            combinedExtra = combinedExtra.merge(new LinkedVariablesImpl(Map.of(other.links.primary(), other.links)));
        }
        Result r = new Result(this.links, combinedExtra,
                new HashMap<>(this.modified),
                new HashSet<>(this.deepOnlyModified),
                new ArrayList<>(this.writeMethodCalls),
                new HashMap<>(this.casts),
                new HashSet<>(this.erase),
                new HashSet<>(this.variablesRepresentingConstants));
        r.writeMethodCalls.addAll(other.writeMethodCalls);
        r.slotOnly.putAll(this.slotOnly);
        other.modified.forEach((v, set) -> {
            boolean otherSlot = Boolean.TRUE.equals(other.slotOnly.get(v));
            r.slotOnly.put(v, r.modified.containsKey(v) ? otherSlot && Boolean.TRUE.equals(r.slotOnly.get(v)) : otherSlot);
            boolean wasStructural = r.modified.containsKey(v) && !r.deepOnlyModified.contains(v);
            r.modified.computeIfAbsent(v, _ -> new HashSet<>()).addAll(set);
            if (other.deepOnlyModified.contains(v)) {
                if (!wasStructural) r.deepOnlyModified.add(v);
            } else {
                r.deepOnlyModified.remove(v);
            }
        });
        r.variablesRepresentingConstants.addAll(other.variablesRepresentingConstants);
        other.casts.forEach((v, set) ->
                r.casts.computeIfAbsent(v, _ -> new HashSet<>()).addAll(set));
        r.erase.addAll(other.erase);
        return r.setEvaluated(evaluated);
    }

    /** everything but the links and the extra links: what a sub-expression did, to merge into an enclosing result */
    public Result withoutLinks() {
        return keepSlotOnly(new Result(LinksImpl.EMPTY, LinkedVariablesImpl.EMPTY, modified, deepOnlyModified,
                writeMethodCalls, casts, erase, variablesRepresentingConstants)).setEvaluated(evaluated);
    }

    public Result moveLinksToExtra() {
        if (links.primary() != null) {
            LinkedVariables newExtra = this.extra.merge(new LinkedVariablesImpl(Map.of(links.primary(), links)));
            return keepSlotOnly(new Result(LinksImpl.EMPTY, newExtra, modified, deepOnlyModified, writeMethodCalls,
                    casts, erase, variablesRepresentingConstants)).setEvaluated(evaluated);
        }
        return this;
    }

    public Result copyLinksToExtra() {
        if (links.primary() != null) {
            LinkedVariables newExtra = this.extra.merge(new LinkedVariablesImpl(Map.of(links.primary(), links)));
            return keepSlotOnly(new Result(links, newExtra, modified, deepOnlyModified, writeMethodCalls, casts,
                    erase, variablesRepresentingConstants)).setEvaluated(evaluated);
        }
        return this;
    }

    public Result expandFunctionalInterfaceVariables() {
        if (links.primary() instanceof FunctionalInterfaceVariable fiv) {
            // TestSupplier, 1
            return fiv.result().setEvaluated(evaluated);
        }
        for (Link link : links) {
            if (link.from().equals(links.primary())
                && link.to() instanceof FunctionalInterfaceVariable fiv && link.linkNature().isAssignedFrom()) {
                // 3 cases in TestSupplier (1b, 5method2, 7)
                return fiv.result().setEvaluated(evaluated);
            }
        }
        return this;
    }

}
