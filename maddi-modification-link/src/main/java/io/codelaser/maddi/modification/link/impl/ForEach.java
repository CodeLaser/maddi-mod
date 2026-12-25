package io.codelaser.maddi.modification.link.impl;

import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.Stage;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;

public record ForEach(Runtime runtime, ExpressionVisitor expressionVisitor) {

    // for-each over an ARRAY: the loop variable is arr[i], an element of the array. Synthesize 'arr[0]' (the index
    // is irrelevant for linking; what matters is the element-of link to the array) and link the loop variable from
    // it. Arrays are not Iterable, so linkIntoIterable (iterator().next()) does not apply.
    public Result linkIntoArray(Expression forEachExpression,
                                VariableData previousVd,
                                Stage stageOfPrevious) {
        var dependentVariable = runtime.newDependentVariable(forEachExpression, runtime.intZero());
        return expressionVisitor.visit(runtime.newVariableExpression(dependentVariable), previousVd, stageOfPrevious);
    }

    /*
     Whether the links of iterator().next() lead from its result to the array. iterator() and next() can name the
     content of the iterator between them differently ('$__rv0.§es', '$__rv0.§e<$$>s'): then nothing connects them.
     */
    static boolean connected(Result result, Variable array) {
        if (result.links().primary() == null) return false;
        List<Link> links = Stream.concat(Stream.of(result.links()), result.extra().map().values().stream())
                .flatMap(Links::stream).toList();
        Set<Variable> reached = new HashSet<>();
        reached.add(result.links().primary());
        for (Link link : result.links()) reached.add(link.from());
        boolean change = true;
        while (change) {
            change = false;
            for (Link link : links) {
                if (reached.contains(link.from())) change |= reached.add(link.to());
                else if (reached.contains(link.to())) change |= reached.add(link.from());
            }
        }
        Variable primary = Util.primary(array); // of 'this.elements[i]' it is 'this.elements'
        return reached.stream().anyMatch(v -> primary.equals(Util.primary(v)));
    }

    // the array's content by the name that the link of iterator() gives it: '$__rv0.§es ⊆ this.segments.§ts'
    static Variable contentOfArray(Result result, Variable array) {
        return result.extra().map().values().stream().flatMap(Links::stream)
                .filter(link -> link.linkNature() == LinkNatureImpl.IS_SUBSET_OF && isContentOf(link.to(), array))
                .map(Link::to).findFirst().orElse(null);
    }

    private static boolean isContentOf(Variable variable, Variable array) {
        return variable instanceof FieldReference fr && array.equals(fr.scopeVariable()) && Util.virtual(variable);
    }

    public Result linkIntoIterable(ParameterizedType elementType,
                                   Expression forEachExpression,
                                   VariableData previousVd,
                                   Stage stageOfPrevious) {
        TypeInfo iterator = runtime.getFullyQualified(Iterator.class, false);
        TypeInfo iterableType = runtime.getFullyQualified(Iterable.class, false);
        MethodInfo iterableIterator = iterableType.findUniqueMethod("iterator", 0);
        ParameterizedType concreteIteratorType = runtime.newParameterizedType(iterator,
                List.of(elementType.ensureBoxed(runtime)));
        MethodCall mcIterator = runtime.newMethodCallBuilder()
                .setSource(runtime.noSource())
                .setObject(forEachExpression)
                .setMethodInfo(iterableIterator)
                .setParameterExpressions(List.of())
                .setConcreteReturnType(concreteIteratorType)
                .build();
        MethodInfo iteratorNext = iterator.findUniqueMethod("next", 0);
        MethodCall mc = runtime.newMethodCallBuilder()
                .setSource(runtime.noSource())
                .setObject(mcIterator)
                .setMethodInfo(iteratorNext)
                .setParameterExpressions(List.of())
                .setConcreteReturnType(elementType)
                .build();
        return expressionVisitor.visit(mc, previousVd, stageOfPrevious);
    }
}
