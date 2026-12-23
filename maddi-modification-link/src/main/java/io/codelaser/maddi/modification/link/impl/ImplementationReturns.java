package io.codelaser.maddi.modification.link.impl;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.expression.*;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.InfoOrder;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.statement.ReturnStatement;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;
import io.codelaser.maddi.modification.link.vf.VirtualFieldComputer;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;
import io.codelaser.maddi.modification.prepwork.variable.impl.ReturnVariableImpl;

/*
 CodeLaser/maddi-mod#306, on by default, opt-out NOIMPLEMENTATIONRETURNS: an abstract source method returns what its
 implementations return. The shallow summary is computed from verdicts, and those cannot say WHICH part of an argument is returned:
 with 'Node get(X f) { return f.field; }' as an implementation, a caller of the abstract 'get' that modified the result
 did not modify 'field'. Only a parameter or a real field of one, returned as is ('get ← 0:f.field'); the rest is as before.
 */
class ImplementationReturns {
    private ImplementationReturns() {
    }

    // settable for tests
    static boolean enabled = !Gate.isSet("NOIMPLEMENTATIONRETURNS");

    // on by default, opt-out NOGENERICRETURNED: also 'E intern(E sample)', a parameter whose type is a type parameter (guava's
    // Interner: the link from InternerFunction.apply's result to its input was lost). Settable for tests
    static boolean typeParameters = !Gate.isSet("NOGENERICRETURNED");

    // more than this says little and multiplies in every caller
    private static final int CAP = 8;

    static MethodLinkedVariables add(Runtime runtime, VirtualFieldComputer virtualFieldComputer, MethodInfo methodInfo,
                                     MethodLinkedVariables shallow) {
        if (!enabled || !Util.unionOverImplementations(methodInfo) || !methodInfo.hasReturnValue()
            || methodInfo.returnType().isPrimitiveExcludingVoid()
            || methodInfo.typeInfo().compilationUnit().externalLibrary()) return shallow;
        Value.SetOfMethodInfo implementations = methodInfo.analysis().getOrDefault(PropertyImpl.IMPLEMENTATIONS,
                ValueImpl.SetOfMethodInfoImpl.EMPTY);
        if (implementations.isEmpty()) return shallow;
        List<MethodInfo> ordered = java.util.stream.StreamSupport.stream(implementations.methodInfoSet().spliterator(), false)
                .sorted(InfoOrder.INSTANCE).toList();
        Links ofReturn = shallow.ofReturnValue();
        Variable rv = ofReturn.primary() != null ? ofReturn.primary() : new ReturnVariableImpl(methodInfo);
        LinksImpl.Builder builder = ofReturn.primary() != null ? new LinksImpl.Builder(ofReturn)
                : new LinksImpl.Builder(rv);
        Set<Variable> added = new HashSet<>();
        for (MethodInfo implementation : ordered) {
            if (implementation == methodInfo || implementation.isAbstract()) continue;
            if (typeParameters && onlyForwards(implementation, methodInfo)) continue;
            MethodLinkedVariables mlv = implementation.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                    MethodLinkedVariablesImpl.class);
            if (mlv == null && ContentOfFields.enabled) {
                // not known yet: it may keep what it can. Said to keep nothing, a caller's argument is @Independent in the
                // first iteration, and stays so (TolerantWrite)
                if (!mayKeepInContent(runtime, virtualFieldComputer, methodInfo, rv, added, builder)) return shallow;
                continue;
            }
            if (mlv == null || !(mlv.ofReturnValue().primary() instanceof ReturnVariable own)) continue;
            for (Link link : mlv.ofReturnValue()) {
                if (ContentOfFields.enabled && link.from() instanceof FieldReference kept && own.equals(kept.scopeVariable())
                    && link.linkNature().isAssignedFrom() && link.to() instanceof ParameterInfo pi
                    && pi.methodInfo() == implementation && pi.index() < methodInfo.parameters().size()) {
                    // #205: 'Ref<V> make(V value) { return new Strong<>(value); }', 'make.referent ← value': the content of
                    // what the abstract method returns
                    FieldInfo content = virtualFieldComputer.compute(methodInfo.returnType(), false).virtualFields().hiddenContent();
                    ContentOfFields.Held held = content == null ? null : ContentOfFields.holds(runtime, content,
                            runtime.newFieldReference(content, runtime.newVariableExpression(rv), content.type()),
                            kept.fieldInfo(), methodInfo.returnType());
                    ParameterInfo mine = methodInfo.parameters().get(pi.index());
                    if (held != null && mine.parameterizedType().typeParameter() != null && added.add(mine)) {
                        if (added.size() > CAP) return shallow;
                        builder.add(held.content(), held.nature(), mine);
                    }
                    continue;
                }
                if (!link.from().equals(own) || !link.linkNature().isAssignedFrom()
                    || !(link.to() instanceof ParameterInfo)
                       && !(link.to() instanceof FieldReference fr && !Util.virtual(fr))) continue;
                ParameterInfo pi = Util.parameterPrimaryOrNull(link.to());
                if (pi == null || pi.methodInfo() != implementation || pi.index() >= methodInfo.parameters().size()) continue;
                ParameterInfo mine = methodInfo.parameters().get(pi.index());
                // a type parameter made concrete in the implementation has no such field here; the parameter itself is
                // returned when the method's type is the same type parameter
                if (!(typeParameters && link.to() instanceof ParameterInfo && sameTypeParameter(methodInfo, mine))
                    && (mine.parameterizedType().typeInfo() == null
                        || mine.parameterizedType().typeInfo() != pi.parameterizedType().typeInfo())) continue;
                if (typeParameters && link.to() instanceof ParameterInfo && throughTheObject(shallow, mine)) continue;
                Variable to = new VariableTranslationMap(runtime).put(pi, mine).translateVariableRecursively(link.to());
                if (added.add(to)) {
                    if (added.size() > CAP) return shallow;
                    builder.add(rv, link.linkNature(), to);
                }
            }
        }
        return added.isEmpty() ? shallow : new MethodLinkedVariablesImpl(builder.build(), shallow.ofParameters(),
                shallow.modified(), shallow.assigned(), shallow.deepOnlyModified());
    }

    // 'Ref<V> make(Entry<V> e, V value)': value may be the content of the result; false when there are too many
    private static boolean mayKeepInContent(Runtime runtime, VirtualFieldComputer virtualFieldComputer, MethodInfo methodInfo,
                                            Variable rv, Set<Variable> added, LinksImpl.Builder builder) {
        ParameterizedType returnType = methodInfo.returnType();
        if (returnType.typeInfo() == null || returnType.arrays() > 0) return true;
        FieldInfo content = virtualFieldComputer.compute(returnType, false).virtualFields().hiddenContent();
        if (content == null) return true;
        Variable whole = runtime.newFieldReference(content, runtime.newVariableExpression(rv), content.type());
        for (ParameterInfo pi : methodInfo.parameters()) {
            if (pi.parameterizedType().typeParameter() == null || pi.parameterizedType().arrays() > 0) continue;
            for (int i = 0; i < returnType.parameters().size(); i++) {
                if (!pi.parameterizedType().typeParameter().equals(returnType.parameters().get(i).typeParameter())) continue;
                ContentOfFields.Held held = ContentOfFields.part(runtime, content, whole, i, returnType);
                if (held != null && added.add(pi)) {
                    if (added.size() > CAP) return false;
                    builder.add(held.content(), held.nature(), pi);
                }
            }
        }
        return true;
    }

    /*
     'T apply(T t) { seen.add(t); return t; }' has 't → this.§t' and 'apply ← this.§t': that the result can be t follows
     already. Said once more, a call 'c.apply(value)' puts its result and value in one group, 'c.§t ← value' is found to go
     through the result, and leaves with it: c lost its link to value (API.Match of vavr).
     */
    private static boolean throughTheObject(MethodLinkedVariables shallow, ParameterInfo pi) {
        if (pi.index() >= shallow.ofParameters().size()) return false;
        Links ofReturn = shallow.ofReturnValue();
        if (ofReturn.primary() == null) return false;
        for (Link link : shallow.ofParameters().get(pi.index())) {
            if (!pi.equals(link.from()) || !link.linkNature().equals(LinkNatureImpl.IS_ASSIGNED_TO)) continue;
            if (ofReturn.stream().anyMatch(l -> l.from().equals(ofReturn.primary()) && l.linkNature().isAssignedFrom()
                                                && l.to().equals(link.to()))) return true;
        }
        return false;
    }

    /*
     'E intern(E sample)', not 'EndpointPair<N> incidentNodes(E edge)': guava's ForwardingNetwork returns what the abstract
     method returns, which returns what its implementations do; a link between the two, wrong by its types, then stays because
     it is there. 'T apply(F f)' is left out as well, although an implementation with F = T may return f.
     */
    private static boolean sameTypeParameter(MethodInfo methodInfo, ParameterInfo pi) {
        return pi.parameterizedType().typeParameter() != null
               && pi.parameterizedType().typeParameter().equals(methodInfo.returnType().typeParameter())
               && pi.parameterizedType().arrays() == methodInfo.returnType().arrays();
    }

    /*
     'Integer next(Integer value) { return integers().next(value); }' returns what the abstract method returns: nothing that
     the other implementations do not say. Taken along, a link of the first pass, when little is known, stays because it is
     there (guava's DiscreteDomain). Any other returned expression, a local say, and the implementation counts.
     */
    private static boolean onlyForwards(MethodInfo implementation, MethodInfo methodInfo) {
        boolean[] seen = {false, false}; // forwards, something else
        implementation.methodBody().visit(e -> {
            if (e instanceof ReturnStatement rs && rs.expression() != null) {
                returned(rs.expression(), methodInfo, seen);
            }
            return true;
        });
        return seen[0] && !seen[1];
    }

    private static void returned(Expression expression, MethodInfo methodInfo, boolean[] seen) {
        switch (expression) {
            case EnclosedExpression ee -> returned(ee.inner(), methodInfo, seen);
            case Cast cast -> returned(cast.expression(), methodInfo, seen);
            case InlineConditional ic -> {
                returned(ic.ifTrue(), methodInfo, seen);
                returned(ic.ifFalse(), methodInfo, seen);
            }
            case ConstantExpression<?> _ -> {
            }
            case MethodCall mc when mc.methodInfo() == methodInfo -> seen[0] = true;
            default -> seen[1] = true;
        }
    }
}
