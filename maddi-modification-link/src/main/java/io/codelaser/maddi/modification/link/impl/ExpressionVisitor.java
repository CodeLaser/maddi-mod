package io.codelaser.maddi.modification.link.impl;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.modification.common.getset.ApplyGetSetTranslation;
import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.element.Source;
import io.codelaser.maddi.cst.api.element.RecordPattern;
import io.codelaser.maddi.cst.api.expression.*;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.statement.ExpressionAsStatement;
import io.codelaser.maddi.cst.api.statement.LocalVariableCreation;
import io.codelaser.maddi.cst.api.statement.Block;
import io.codelaser.maddi.cst.api.statement.SwitchEntry;
import io.codelaser.maddi.cst.api.translate.TranslationMap;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.*;
import io.codelaser.maddi.cst.impl.analysis.AnalysisAccessRecorder;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.modification.common.FunctionTypes;
import io.codelaser.maddi.modification.common.util.TolerantWrite;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.localvar.FunctionalInterfaceVariable;
import io.codelaser.maddi.modification.link.impl.localvar.SharedVariable;
import io.codelaser.maddi.modification.link.impl.localvar.IntermediateVariable;
import io.codelaser.maddi.modification.link.impl.localvar.MarkerVariable;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.link.impl.translate.VirtualFieldTranslationMapForMethodParameters;
import io.codelaser.maddi.modification.link.vf.VirtualFieldComputer;
import io.codelaser.maddi.modification.link.vf.VirtualFields;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.*;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;
import io.codelaser.maddi.modification.prepwork.callgraph.LazyCacheField;

public record ExpressionVisitor(Runtime runtime,
                                JavaInspector javaInspector,
                                LinkComputer.Options linkComputerOptions,
                                VirtualFieldComputer virtualFieldComputer,
                                LinkComputerRecursion linkComputer,
                                LinkComputerImpl.SourceMethodComputer sourceMethodComputer,
                                MethodInfo currentMethod,
                                RecursionPrevention recursionPrevention,
                                AtomicInteger variableCounter) {

    public record WriteMethodCall(Expression methodCall, Links linksFromObject) {
    }

    // #224: a mark without a calling cause is the current method's own (Util.VARIABLE_CAUSES); before, it had none
    private MethodInfo own() {
        return Util.NO_VARIABLE_CAUSES ? null : currentMethod;
    }

    /*
     #224: modifications a sub-expression's result recorded, carried forward (a chain's object, the arguments), with
     the causes that result has for them; the current method's own where it has none. Before, without a cause.
     */
    private Result carried(Result r, Set<Variable> variables, Set<Variable> deepOnly, List<Result> sources) {
        if (variables.isEmpty()) return r;
        if (Util.NO_VARIABLE_CAUSES) return r.addModified(variables, deepOnly, null);
        for (Variable v : variables) {
            Set<MethodInfo> causes = new HashSet<>();
            for (Result source : sources) {
                Set<MethodInfo> c = source.modified().get(v);
                if (c != null) causes.addAll(c);
            }
            causes.remove(null);
            if (causes.isEmpty()) causes.add(currentMethod);
            Set<Variable> one = Set.of(v);
            Set<Variable> deep = deepOnly.contains(v) ? one : Set.of();
            for (MethodInfo cause : causes) r = r.addModified(one, deep, cause);
        }
        return r;
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(ExpressionVisitor.class);

    /*
     The call modifies its receiver, and the receiver is an element of a variable this method does not know: a getter
     handed it out ('C c = getClass(n)', 'getClass ∈ this.classes.§$$s[-2]'; 'getClass(n).getPool()'). A known
     container takes the modification over its own '∋' link (WriteLinksAndModification.notLinkedToModified, the
     direct 'classes.get(n)'); an unknown one has no variable to carry it, and the modification was lost
     (CodeLaser/maddi-mod#100, fernflower's StructContext.instanceOf). Its nearest known scope ('this') is modified
     instead, deep-only: what changed is an element of its hidden content. The element counterpart of #80.
     */
    private static Set<Variable> ownersOfModifiedElement(Variable objectPrimary, Links objectLinks,
                                                         Set<Variable> modified, VariableData variableData,
                                                         Stage stage) {
        if (objectPrimary == null || objectLinks == null || !modified.contains(objectPrimary)) {
            return Set.of();
        }
        Set<Variable> out = new HashSet<>();
        Iterable<Link> links = objectLinks.linkSet();
        if (objectLinks.isEmpty() && variableData != null && variableData.isKnown(objectPrimary.fullyQualifiedName())) {
            // a local holding the element: its links are in the variable data
            VariableInfo vi = variableData.variableInfo(objectPrimary, stage);
            Links ofLocal = vi == null ? null : vi.linkedVariables();
            links = ofLocal == null ? Set.of() : ofLocal.linkSet();
        }
        for (Link link : links) {
            if (link.linkNature() != LinkNatureImpl.IS_ELEMENT_OF) continue;
            Variable container = Util.firstRealVariable(link.to());
            if (container == null || variableData != null && variableData.isKnown(container.fullyQualifiedName())) {
                continue;
            }
            // 'this' stands for the receiver whether or not the body names it; without variable data (an expression
            // evaluated on its own, a return value's) only 'this' and a parameter are certainly the method's own
            Util.variableAndScopes(container)
                    .filter(v -> v != container && !v.isIgnoreModifications()
                                 && (v instanceof This || v instanceof ParameterInfo
                                     || variableData != null && variableData.isKnown(v.fullyQualifiedName())))
                    .findFirst().ifPresent(out::add);
        }
        return out;
    }

    static final Result EMPTY = new Result(LinksImpl.EMPTY, LinkedVariablesImpl.EMPTY, Map.of(), Set.of(), List.of(),
            Map.of(), Set.of(), Set.of());

    public Result visit(Expression expressionIn, VariableData variableData, Stage stage) {
        // #9 (gate PARAMLOCAL): a reassigned parameter is read and written as its local in the body
        io.codelaser.maddi.cst.api.translate.TranslationMap parameterLocals =
                io.codelaser.maddi.modification.prepwork.ParameterLocals.ON
                        ? io.codelaser.maddi.modification.prepwork.ParameterLocals.translation(runtime, currentMethod)
                        : null;
        Expression expression = parameterLocals == null ? expressionIn : expressionIn.translate(parameterLocals);
        Result r = switch (expression) {
            case VariableExpression ve -> variableExpression(ve, variableData, stage);
            case Assignment a -> assignment(variableData, stage, a);
            case MethodCall mc -> methodCall(variableData, stage, mc);
            case MethodReference mr -> methodReference(variableData, stage, mr);
            case ConstructorCall cc -> {
                if (cc.anonymousClass() != null) {
                    yield anonymousClass(variableData, stage, cc);
                }
                if (cc.arrayInitializer() != null) {
                    yield arrayInitializer(variableData, stage, cc.arrayInitializer());
                }
                yield constructorCall(variableData, stage, cc);
            }
            case Lambda lambda -> lambda(variableData, lambda);
            case Cast cast -> cast(variableData, stage, cast);
            case InstanceOf instanceOf -> instanceOf(variableData, stage, instanceOf);
            case ConstantExpression<?> ce -> constantExpression(ce);
            case InlineConditional ic -> inlineConditional(ic, variableData, stage);
            case ArrayInitializer ai -> arrayInitializer(variableData, stage, ai);
            case And and -> and.expressions().stream().map(e -> visit(e, variableData, stage))
                    .reduce(EMPTY, Result::merge);
            case Or or -> or.expressions().stream().map(e -> visit(e, variableData, stage))
                    .reduce(EMPTY, Result::merge);
            case CommaExpression ce -> ce.expressions().stream().map(e -> visit(e, variableData, stage))
                    .reduce(EMPTY, Result::merge);
            case ArrayLength al -> arrayLength(al, variableData, stage);
            case EnclosedExpression ee -> visit(ee.inner(), variableData, stage);
            case UnaryOperator uo -> unaryOperator(variableData, stage, uo);
            case GreaterThanZero gt0 -> greaterThanZero(variableData, stage, gt0);
            case BinaryOperator bo -> binaryOperator(variableData, stage, bo);
            case TypeExpression _, EmptyExpression _ -> EMPTY;
            case SwitchExpression se -> switchExpression(se, variableData, stage);
            // C#'s '&x', '&a[i]' (maddi#239): the pointer is the variable's own storage, linked as the variable itself,
            // so that a write through it ('*p = 2', 'p[i] = v') modifies x, a. Its value stays the address.
            case AddressOf ao -> visit(ao.expression(), variableData, stage).setEvaluated(ao);
            default -> {
                // CodeLaser/maddi#22: an expression kind the linker does not enumerate contributes no links; before, this threw
                // and (under fault tolerance) cost the whole method its link analysis
                LOGGER.warn("Link engine: no visitor for {} in {}; contributes no links", expression.getClass().getName(),
                        currentMethod);
                yield EMPTY;
            }
        };
        if (expression instanceof MethodCall || expression instanceof ConstructorCall) {
            r = assignedByReference(r, expression, variableData, stage);
        }
        // ⛔ the return value matters: for the shared EMPTY, setEvaluated returns a copy (CodeLaser/maddi#83). Ignoring it wrote the
        // first TypeExpression ever visited into EMPTY, and every later EMPTY in the JVM carried that expression
        if (r.getEvaluated() == null) r = r.setEvaluated(expression);
        return r;
    }

    /*
     maddi#239: an argument at a ref or out parameter is the caller's variable, which the callee may assign
     ('Interlocked.CompareExchange(ref _entries, ..)', 'Volatile.Write(ref entry.Transformed, v)'): as for an assignment
     of it, its scopes are modified (this, for a field of this; the array, for an element). A local passed so is
     reassigned, which modifies nothing. Its links stay: a 'ref' argument may keep its value.
     */
    private Result assignedByReference(Result r, Expression call, VariableData variableData, Stage stage) {
        List<Variable> assigned = io.codelaser.maddi.modification.prepwork.ByReference.assignedArguments(call);
        if (assigned.isEmpty()) return r;
        r = keepRefArguments(eraseOutArguments(r, call), call, variableData, stage);
        Set<Variable> scopes = new HashSet<>();
        for (Variable v : assigned) scopes.addAll(writtenScopes(v));
        if (scopes.isEmpty()) return r;
        MethodInfo callee = call instanceof MethodCall mc ? mc.methodInfo() : ((ConstructorCall) call).constructor();
        Result base = r == EMPTY ? new Result(LinksImpl.EMPTY, LinkedVariablesImpl.EMPTY) : r;
        return base.addModified(scopes, callee);
    }

    /*
     #192: an 'out' argument is assigned by the call, whatever the callee: a local or parameter no longer holds what it
     did. Not one that the call reads as well ('Out(out x, x)'): the new value may be the old one.
     */
    private static Result eraseOutArguments(Result r, Expression call) {
        List<Expression> arguments = call instanceof MethodCall mc ? mc.parameterExpressions()
                : ((ConstructorCall) call).parameterExpressions();
        Expression object = call instanceof MethodCall mc ? mc.object() : ((ConstructorCall) call).object();
        Result result = r;
        for (int i = 0; i < arguments.size(); i++) {
            ParameterInfo pi = io.codelaser.maddi.modification.prepwork.ByReference.parameterOfArgument(call, i);
            if (pi == null || pi.passing() != ParameterInfo.Passing.OUT
                || !(arguments.get(i) instanceof VariableExpression ve)
                || !(ve.variable() instanceof LocalVariable || ve.variable() instanceof ParameterInfo)) {
                continue;
            }
            Variable v = ve.variable();
            boolean read = object != null && mentions(object, v);
            for (int j = 0; j < arguments.size() && !read; j++) read = j != i && mentions(arguments.get(j), v);
            if (read) continue;
            if (result == EMPTY) result = new Result(LinksImpl.EMPTY, LinkedVariablesImpl.EMPTY);
            result.addErase(v);
        }
        return result;
    }

    /*
     #192: a 'ref' argument may keep its value ('if (c) loc = value;'). The link to what the callee assigns replaces the
     argument's earlier links, as an assignment does; hand those in again, so that it may hold either.
     */
    private static Result keepRefArguments(Result r, Expression call, VariableData variableData, Stage stage) {
        if (variableData == null) return r;
        List<Expression> arguments = call instanceof MethodCall mc ? mc.parameterExpressions()
                : ((ConstructorCall) call).parameterExpressions();
        Map<Variable, Links> kept = new HashMap<>();
        for (int i = 0; i < arguments.size(); i++) {
            ParameterInfo pi = io.codelaser.maddi.modification.prepwork.ByReference.parameterOfArgument(call, i);
            if (pi == null || pi.passing() != ParameterInfo.Passing.REF
                || !(arguments.get(i) instanceof VariableExpression ve)
                || !variableData.isKnown(ve.variable().fullyQualifiedName())) {
                continue;
            }
            Links now = r.extra().map().get(ve.variable());
            if (now == null || now.isEmpty()) continue;
            Links before = variableData.variableInfo(ve.variable(), stage).linkedVariables();
            if (before != null && before.primary() != null && !before.isEmpty()) kept.put(ve.variable(), before);
        }
        return kept.isEmpty() ? r : r.addExtra(kept);
    }

    private static boolean mentions(Expression expression, Variable variable) {
        return expression.variableStreamDescend().anyMatch(variable::equals);
    }

    // the variables a write of this variable modifies: its scopes, as for an Assignment; none for a memo slot
    private static Set<Variable> writtenScopes(Variable target) {
        if (target instanceof FieldReference fr && LazyCacheField.isMemoSlot(fr.fieldInfo())) return Set.of();
        return Util.scopeVariables(target);
    }

    private @NotNull Result greaterThanZero(VariableData variableData, Stage stage, GreaterThanZero gt0) {
        Result r = visit(gt0.expression(), variableData, stage);
        GreaterThanZero newGt0 = runtime.newGreaterThanZero(r.getEvaluated(), gt0.allowEquals());
        return r.setEvaluated(newGt0);
    }

    private @NotNull Result unaryOperator(VariableData variableData, Stage stage, UnaryOperator uo) {
        Result result = visit(uo.expression(), variableData, stage);
        UnaryOperator newUnary = runtime.newUnaryOperator(uo.comments(), uo.source(), uo.operator(),
                result.getEvaluated(), uo.precedence());
        return result.with(LinksImpl.EMPTY).setEvaluated(newUnary);
    }

    private Result binaryOperator(VariableData variableData, Stage stage, BinaryOperator bo) {
        Result rLhs = visit(bo.lhs(), variableData, stage);
        Result rRhs = visit(bo.rhs(), variableData, stage);
        BinaryOperator evaluated = runtime.newBinaryOperatorBuilder()
                .setLhs(rLhs.getEvaluated())
                .setOperator(bo.operator()).setRhs(rRhs.getEvaluated())
                .setParameterizedType(bo.parameterizedType()).setPrecedence(bo.precedence())
                .setSource(bo.source())
                .build();
        // '(y = t) != null': y has its value whatever becomes of the comparison's; merge keeps the right operand's links
        Result left = ASSIGNED_OPERAND && isAssignment(bo.lhs()) ? rLhs.moveLinksToExtra() : rLhs;
        return left.merge(rRhs)
                .with(LinksImpl.EMPTY)
                .setEvaluated(evaluated);
    }

    // CodeLaser/maddi-mod#298, on by default since 2026-12-23, opt-out NOASSIGNEDOPERAND: 'while ((y = next()) != null)'
    // links y. Settable for tests
    public static boolean ASSIGNED_OPERAND = !Gate.isSet("NOASSIGNEDOPERAND");

    private static boolean isAssignment(Expression e) {
        return e instanceof Assignment || e instanceof EnclosedExpression ee && isAssignment(ee.inner())
               || e instanceof Cast c && isAssignment(c.expression());
    }

    private static final boolean NO_INITIALIZER_LINKS = Gate.isSet("NOINITIALIZERLINKS");

    Result arrayInitializer(VariableData variableData, Stage stage, ArrayInitializer ai) {
        // #218 plan (a): an element's own links ('$__c0.lines ← 0:a' of '{ new Box(a) }') describe its object; the
        // array's links replace the merged result's below ('with'), so they go to the extra links first, as a call's
        // argument's do. Without it 'Box[] arr = { new Box(a) }; arr[0].add(..)' left a unmodified. Gate
        // NOINITIALIZERLINKS.
        List<Result> rs = ai.expressions().stream()
                .map(e -> visit(e, variableData, stage))
                .map(r -> NO_INITIALIZER_LINKS || r.links().primary() == null ? r : r.copyLinksToExtra())
                .toList();
        // make new object of the correct array type; this will become the primary
        // then assignments per index
        int i = 0;
        LocalVariable c = IntermediateVariable.newObject(runtime, variableCounter.getAndIncrement(),
                ai.parameterizedType());
        VariableExpression cVe = runtime.newVariableExpression(c);
        LinksImpl.Builder builder = new LinksImpl.Builder(c);
        Result combined = null;
        Map<Variable, Links> slots = new HashMap<>();
        for (Result r : rs) {
            if (combined == null) {
                combined = r;
            } else {
                combined = combined.merge(r);
            }
            if (r.links().primary() != null) {
                DependentVariable dv = runtime.newDependentVariable(cVe, runtime.newInt(i));
                builder.add(dv, LinkNatureImpl.IS_ASSIGNED_FROM, r.links().primary());
                // #234: the slot is an element of the array, as 'a[0] = c' says of 'a[0]' (variableExpression). Not
                // for a constant: nothing can be modified through it, and a table of constants has many
                if (!(r.links().primary() instanceof MarkerVariable)) {
                    slots.put(dv, new LinksImpl.Builder(dv).add(LinkNatureImpl.IS_ELEMENT_OF, c).build());
                }
            }
            ++i;
        }
        Links links = builder.build();
        if (rs.isEmpty()) return new Result(links, LinkedVariablesImpl.EMPTY);
        Result result = combined.with(links);
        return slots.isEmpty() ? result : result.merge(new Result(LinksImpl.EMPTY, new LinkedVariablesImpl(slots))).with(links);
    }

    /*
     CodeLaser/maddi-mod#180, on by default since 2026-12-01; it was the experiment gate
     CALLEECONSTANTS. Constants are numbered per method
     ('$_ce1'), and a variable's identity is its name: a callee's constant applied at a call site was the same vertex as
     the caller's constant of the same number, two different literals (Timefold's solve: its '-1' and the 'true' of
     TerminationStatus.early). The callee's constants are renamed at the call site to '$_ceN@<calling method>:<position of
     the call in it>' (callSite): still constants, stable from pass to pass and under edits elsewhere in the file, never
     one of the caller's, one per call site.
     */

    private MethodLinkedVariables calleeConstants(MethodLinkedVariables mlv, Expression call) {
        if (mlv == null || call.source() == null) return mlv;
        Set<MarkerVariable> constants = new LinkedHashSet<>();
        Stream.concat(Stream.ofNullable(mlv.ofReturnValue()), mlv.ofParameters().stream())
                .filter(Objects::nonNull)
                .flatMap(Links::stream)
                .flatMap(l -> Stream.concat(l.from().variableStreamDescend(), l.to().variableStreamDescend()))
                .forEach(v -> addConstant(v, constants));
        Stream.concat(mlv.modified().stream(), mlv.assigned().stream())
                .flatMap(Variable::variableStreamDescend)
                .forEach(v -> addConstant(v, constants));
        if (constants.isEmpty()) return mlv;
        String suffix = "@" + callSite(call.source());
        VariableTranslationMap tm = new VariableTranslationMap(runtime);
        for (MarkerVariable c : constants) {
            if (c.simpleName().contains("@")) continue; // already a call site's, inside a summary passed through
            tm.put(c, new MarkerVariable(c.simpleName() + suffix, c.parameterizedType(), c.assignmentExpression()));
        }
        return tm.isEmpty() ? mlv : mlv.translate(tm);
    }

    /*
     The call site in the name: the calling method (its fully qualified name, hashed to keep the name short) and the
     call's position relative to the method's first line. Not the position in the file: an edit elsewhere in the file
     shifted every later call, renamed constants in summaries whose methods had not changed, and the incremental
     analysis' early cutoff saw a changed summary (fernflower's Statement.id, TestIncrementalFernflower, 2026-12-02).
     */
    private String callSite(Source call) {
        if (currentMethod == null || currentMethod.source() == null || currentMethod.source().isNoSource()) {
            return call.compact2();
        }
        int first = currentMethod.source().beginLine();
        return Integer.toHexString(currentMethod.fullyQualifiedName().hashCode()) + ":"
               + (call.beginLine() - first) + "-" + call.beginPos() + ":"
               + (call.endLine() - first) + "-" + call.endPos();
    }

    private static void addConstant(Variable v, Set<MarkerVariable> constants) {
        if (v instanceof MarkerVariable mv && mv.isConstant()) constants.add(mv);
    }

    Result constantExpression(ConstantExpression<?> ce) {
        LocalVariable lv = MarkerVariable.constant(variableCounter.getAndIncrement(), ce.parameterizedType(), ce);
        return new Result(new LinksImpl.Builder(lv).build(), LinkedVariablesImpl.EMPTY)
                .addVariableRepresentingConstant(lv).setEvaluated(ce);
    }

    /*
    simple passthrough, except
    1. narrowing casts on primitives return ERASE (as for an operation on a primitive)
    2. variable casts are stored for the DOWNCAST info
     */
    private Result cast(VariableData variableData, Stage stage, Cast cast) {
        Result r = visit(cast.expression(), variableData, stage);
        if (narrowingCast(cast.expression().parameterizedType(), cast.parameterizedType())) {
            return r.with(LinksImpl.EMPTY);
        }
        // use r.getValuated() rather than cast.expression(); in this way, getters get resolved
        // see e.g. analyzer/TestCast,3
        if (r.getEvaluated() instanceof VariableExpression ve && cast.parameterizedType().typeInfo() != null) {
            return r.addCast(ve.variable(), cast.parameterizedType().typeInfo());
        }
        return r;
    }

    // long -> int etc.
    private boolean narrowingCast(ParameterizedType from, ParameterizedType to) {
        return from.isPrimitiveExcludingVoid()
               && to.isPrimitiveExcludingVoid()
               && !from.equals(to)
               && runtime.widestType(from, to).equals(from);
    }

    /*
     The binding's links -- `a ≡ b`, a record pattern's `a ≻ x` -- are links of the variables, side links of the
     expression, whose VALUE is a boolean and has none. As the value they became the links of whatever held the
     boolean: `return o instanceof U x && t == x.t` returned `←0:o`, so a caller's `a.equals(b)` was linked to `b`
     (CodeLaser/maddi-mod#155, fernflower's VarExprent.equals reached through Kotlin's `!=`).
     */
    private Result instanceOf(VariableData variableData, Stage stage, InstanceOf instanceOf) {
        if (instanceOf.patternVariable() != null) {
            Result r = visit(instanceOf.expression(), variableData, stage);
            // the tested object: a variable, or what an expression evaluates to, as an assignment links it.
            // 'pairs.get(0) instanceof Sep s' left s linked to nothing, so 's.set(x)' did not reach pairs, where
            // 'Sep s = (Sep) pairs.get(0)' did (TestPatternVariableModification, from joda-time)
            Variable tested = r.getEvaluated() instanceof VariableExpression ve ? ve.variable()
                    : r.links() != null ? r.links().primary() : null;
            if (tested != null) {
                if (instanceOf.testType().typeInfo() != null) {
                    r.addCast(tested, instanceOf.testType().typeInfo());
                }
                Links.Builder linksBuilder = new LinksImpl.Builder(tested);
                // a instanceof B b -> a ≡ b
                if (instanceOf.patternVariable().localVariable() != null) {
                    LocalVariable lv = instanceOf.patternVariable().localVariable();
                    if (!lv.isUnnamed()) {
                        // MEDIATED: the pattern binding re-mediates the declared type (task #39)
                        ((LinksImpl.Builder) linksBuilder).add(LinkNatureImpl.IS_ASSIGNED_TO, lv, true);
                        // 'o instanceof Set set' where o is itself a bound deconstruction component: the cast
                        // alias is the same object, hence a component of o's containers too
                        sourceMethodComputer.followGraph.graph().markPatternBindingAlias(tested, lv);
                        return r.moveLinksToExtra().with(linksBuilder.build()).moveLinksToExtra();
                    }
                } else if (instanceOf.patternVariable().recordType() != null) {
                    // a instanceof Point(Coord x, Coord y) -> x is field of a, y is field of a
                    recursivelyAddToBuilder(linksBuilder, instanceOf.patternVariable());
                    // side-band mark: these ≻ links are GENUINE containment (deconstruction components), which
                    // isInvalidFieldContainment must not drop as it does accessor-copy expansions
                    for (Link link : linksBuilder.linkSet()) {
                        sourceMethodComputer.followGraph.graph().markPatternBinding(link.from(), link.to());
                    }
                    return r.moveLinksToExtra().with(linksBuilder.build()).moveLinksToExtra();
                }
            }
            // no need to set expression, it will be lost
            return r.moveLinksToExtra(); // result is a boolean
        }
        return EMPTY;
    }

    /*
     A switch binds its patterns as a pattern-matching instanceof does: 'case B b' makes b the selector, 'case
     Point(Coord x, Coord y)' makes x and y components of it, and the pattern's type is a downcast of the selector.
     Nothing tied a case's binding to the selector, so 'switch (o) { case StringBuilder sb -> sb.append(1); }' left
     o unmodified and without a recorded downcast (TestSwitchPatternModification). Called for a switch expression
     and for both forms of the switch statement; 'r' is the selector's result.
     */

    // the tested object: a variable, or what an expression evaluates to, as an assignment links it
    private static Variable testedVariable(Result r) {
        return r.getEvaluated() instanceof VariableExpression ve ? ve.variable()
                : r.links() != null ? r.links().primary() : null;
    }

    Result bindSwitchPatterns(Result r, List<RecordPattern> patterns) {
        if (patterns.isEmpty()) return r;
        Variable tested = testedVariable(r);
        if (tested == null) return r;
        Links.Builder linksBuilder = new LinksImpl.Builder(tested);
        for (RecordPattern pattern : patterns) bindPattern(linksBuilder, tested, pattern, r);
        Links links = linksBuilder.build();
        // the selector's own links stay, as extra: a binding of 'switch (pairs.get(0))' reaches pairs through them
        return links.isEmpty() ? r : r.moveLinksToExtra().with(links).moveLinksToExtra().setEvaluated(r.getEvaluated());
    }

    // the links of one pattern into the builder, whose primary is the tested variable; its downcast into r, if any
    private void bindPattern(Links.Builder linksBuilder, Variable tested, RecordPattern pattern, Result r) {
        if (pattern == null || pattern.unnamedPattern()) return;
        LocalVariable lv = pattern.localVariable();
        ParameterizedType type = lv != null ? lv.parameterizedType() : pattern.recordType();
        if (r != null && type != null && type.typeInfo() != null && !type.isPrimitiveExcludingVoid()) {
            r.addCast(tested, type.typeInfo());
        }
        if (lv != null) {
            if (!lv.isUnnamed()) {
                // MEDIATED, as the binding of an instanceof
                ((LinksImpl.Builder) linksBuilder).add(LinkNatureImpl.IS_ASSIGNED_TO, lv, true);
                sourceMethodComputer.followGraph.graph().markPatternBindingAlias(tested, lv);
            }
        } else if (pattern.recordType() != null) {
            Links.Builder components = new LinksImpl.Builder(tested);
            recursivelyAddToBuilder(components, pattern);
            for (Link link : components.linkSet()) {
                sourceMethodComputer.followGraph.graph().markPatternBinding(link.from(), link.to());
                linksBuilder.add(link.linkNature(), link.to());
            }
        }
    }

    private void recursivelyAddToBuilder(Links.Builder linksBuilder, RecordPattern recordPattern) {
        if (recordPattern.patterns() != null) {
            for (RecordPattern rp : recordPattern.patterns()) {
                recursivelyAddToBuilder(linksBuilder, rp);
            }
        }
        if (recordPattern.localVariable() != null && !recordPattern.localVariable().isUnnamed()) {
            linksBuilder.add(LinkNatureImpl.CONTAINS_AS_FIELD, recordPattern.localVariable());
        }
    }

    // Capture a method reference as a functional-interface value: wrap the referenced method's summary in a
    // FunctionalInterfaceVariable, re-homed onto the SAM. Sub-cases (see linking-manual.md §7.1): bound instance
    // ('target::add', scope is an instance), unbound instance ('M::clear', scope is the type — callee 'this' is the
    // SAM's first parameter), static ('String::valueOf'), and constructor ('R::new' — re-homed like a factory below).
    private Result methodReference(VariableData variableData, Stage stage, MethodReference mr) {
        MethodLinkedVariables mlv = calleeConstants(sourceMethodComputer.calleesAtObjectLevel
                ? ExportCollapse.calleeAtObjectLevel(linkComputer.recurseMethod(mr.methodInfo()))
                : linkComputer.recurseMethod(mr.methodInfo()), mr);
        Result object = visit(mr.scope(), variableData, stage);
        MethodLinkedVariables tMlv;
        if (object.links().primary() != null) {
            This thisVar = runtime.newThis(mr.methodInfo().typeInfo().asParameterizedType());
            TranslationMap tm = new VariableTranslationMap(runtime).put(thisVar, object.links().primary());
            tMlv = mlv.translate(tm);
        } else {
            tMlv = mlv;
        }
        Links newRv;
        int i = 0;
        Map<Variable, Links> map = new HashMap<>();
        if (mr.methodInfo().isConstructor()) {
            // A constructor reference's SAM returns the newly created object (the constructor's 'this'). The
            // constructor's own summary has no return value; its effect is 'param → this.field'. Re-home those onto
            // a synthetic return variable, reversed, so the SAM return links to its parameters ('rv.field ← param')
            // — the same shape a factory method ('Y wrap(Y y){return new R<>(y);}' -> 'wrap.v←0:y') produces, so
            // that e.g. stream.map(R::new) lifts like stream.map(this::wrap). See TestStreamMapSpec.
            Variable rv = IntermediateVariable.returnValue(runtime, variableCounter.getAndIncrement(),
                    mr.methodInfo().typeInfo().asParameterizedType());
            Links.Builder rvBuilder = new LinksImpl.Builder(rv);
            for (Links paramLinks : tMlv.ofParameters()) {
                ParameterInfo pi = mr.methodInfo().parameters().get(i);
                Links.Builder paramSelf = new LinksImpl.Builder(pi);
                for (Link link : paramLinks) {
                    if (rootVariable(link.to()) instanceof This actualThis) {
                        TranslationMap thisToRv = new VariableTranslationMap(runtime).put(actualThis, rv);
                        rvBuilder.add(thisToRv.translateVariableRecursively(link.to()),
                                link.linkNature().reverse(), link.from());
                    } else {
                        paramSelf.add(link.from(), link.linkNature(), link.to());
                    }
                }
                Links ps = paramSelf.build();
                if (ps.primary() != null && !ps.isEmpty()) map.put(pi, ps);
                ++i;
            }
            newRv = rvBuilder.build();
        } else {
            newRv = unboundReceiverAsSamParameter(mr, object, tMlv.ofReturnValue());
            for (Links paramLinks : tMlv.ofParameters()) {
                map.put(mr.methodInfo().parameters().get(i), paramLinks);
                ++i;
            }
        }
        if (object.links().primary() != null) {
            map.merge(object.links().primary(), object.links(), Links::merge);
            object.extra().forEach(e -> map.merge(e.getKey(), e.getValue(), Links::merge));
        }
        // A method reference whose receiver is not a caller-scope instance carries an INTERNAL 'this' whose
        // self-modifications must not leak into the caller's modified set:
        //  - an unbound instance MR ('M::clear', scope is the type): the receiver is the SAM's first parameter (the
        //    stream/collection element); its mutation maps to the source's hidden content, which LinkFunctionalInterface
        //    would have to express (it carries only links), so we conservatively drop it. See TestStreamForEachSpec.
        //  - a constructor reference ('Box::new'): the receiver is the freshly-created object; a constructor always
        //    "modifies" its own 'this' (it sets the fields), but that is internal to construction, not a caller effect.
        //    See TestSupplierSpec.
        // In both, the referenced method's own 'this' (typeInfo == mr.methodInfo().typeInfo()) is internal; filter it.
        boolean internalReceiver = object.links().primary() == null && !mr.methodInfo().isStatic();
        Set<Variable> leakedModified = internalReceiver
                ? tMlv.modified().stream()
                .filter(v -> !(Util.primary(v) instanceof This t && t.typeInfo() == mr.methodInfo().typeInfo()))
                .collect(Collectors.toUnmodifiableSet())
                : tMlv.modified();
        Set<Variable> leakedDeepOnly = deepOnlyAmong(tMlv, leakedModified);
        Result wrapped = new Result(newRv, new LinkedVariablesImpl(map)).addModified(leakedModified, leakedDeepOnly, own());
        FunctionalInterfaceVariable fiv = new FunctionalInterfaceVariable(
                runtime,
                variableCounter.getAndIncrement(),
                mr.parameterizedType(),
                wrapped);
        Links iterable = iterableObject(mr.parameterizedType(), newRv, _ -> true, null, null);
        Links links = iterable != null ? iterable : new LinksImpl.Builder(fiv).build();
        return new Result(links, LinkedVariablesImpl.EMPTY)
                .addModified(leakedModified, leakedDeepOnly, own());
    }

    /*
     An unbound instance method reference ('Order::customer') is applied to the SAM's first parameter, as the lambda
     'o -> o.customer()' is. Its summary speaks of the referenced method's 'this' ('customer←this.customer'), and a
     field of 'this' is a primary of its own: the lifting engine would map the whole 'this.customer' onto the source,
     as if the function were the identity (CodeLaser/maddi-mod#58). Re-homed onto the SAM's parameter, it reads
     'customer←0:t.customer', the lambda's shape.
     */
    private Links unboundReceiverAsSamParameter(MethodReference mr, Result object, Links rv) {
        MethodInfo target = mr.methodInfo();
        if (object.links().primary() != null || target.isStatic() || target.isConstructor()
            || rv == null || rv.isEmpty()) return rv;
        MethodInfo sam = mr.parameterizedType().typeInfo() == null ? null
                : mr.parameterizedType().typeInfo().singleAbstractMethod();
        if (sam == null || sam.parameters().isEmpty()) return rv;
        This thisVar = runtime.newThis(target.typeInfo().asParameterizedType());
        TranslationMap tm = new VariableTranslationMap(runtime).put(thisVar, sam.parameters().getFirst());
        return rv.translate(tm);
    }

    /** the deep-only subset of {@code variables}: deep-only in every result that has them (#25) */
    private static Set<Variable> deepOnlyAmong(List<Result> results, Set<Variable> variables) {
        Set<Variable> deepOnly = new HashSet<>();
        Set<Variable> structural = new HashSet<>();
        for (Result r : results) {
            for (Variable v : r.modified().keySet()) {
                if (!variables.contains(v)) continue;
                if (r.deepOnlyModified().contains(v)) deepOnly.add(v);
                else structural.add(v);
            }
        }
        deepOnly.removeAll(structural);
        return deepOnly;
    }

    /** the deep-only subset of {@code variables}, taken from the summary they came from (#25) */
    private static Set<Variable> deepOnlyAmong(MethodLinkedVariables mlv, Set<Variable> variables) {
        if (mlv.deepOnlyModified().isEmpty()) return Set.of();
        return variables.stream().filter(mlv.deepOnlyModified()::contains).collect(Collectors.toUnmodifiableSet());
    }

    // the raw root of a variable, descending through both field scopes (including real, non-virtual fields, unlike
    // Util.primary) and array accesses; e.g. this.v -> this, this.a.b -> this, arr[0].f -> arr
    private static Variable rootVariable(Variable variable) {
        Variable v = variable;
        while (true) {
            if (v instanceof FieldReference fr && fr.scopeVariable() != null) v = fr.scopeVariable();
            else if (v instanceof DependentVariable dv && dv.arrayVariable() != null) v = dv.arrayVariable();
            else return v;
        }
    }

    private @NotNull Result inlineConditional(InlineConditional ic, VariableData variableData, Stage stage) {
        Result rc = visit(ic.condition(), variableData, stage);
        Result rt = visit(ic.ifTrue(), variableData, stage);
        Result rf = visit(ic.ifFalse(), variableData, stage);
        Variable newPrimary = IntermediateVariable.inlineCondition(runtime, variableCounter.getAndIncrement(),
                ic.parameterizedType());
        // we must link the new primary to both rt and rf links
        AssignLinksToLocal atl = new AssignLinksToLocal(runtime);
        Links rtChanged = atl.go(newPrimary, rt.links());
        Links rfChanged = atl.go(newPrimary, rf.links());
        Links newLinks = rtChanged.merge(rfChanged);
        // the condition's own links go to `extra`: `with(newLinks)` below replaces the main links, and a pattern
        // binding in the condition (`o instanceof T t ? t : …`) IS the condition's main links, `o → t`. Replaced, `t`
        // linked to nothing and the ternary's value lost `o` (CodeLaser/maddi#79); an `if` statement's condition keeps them.
        Result merge = rc.moveLinksToExtra().merge(rt).merge(rf);
        // ⛔ `new Result(links, extra)` keeps only those two and resets the other five — including `modified`,
        // the record of which variables a call in here modifies. It threw away every modification made by the
        // condition and both arms, so `cond ? c.add(t) : 0` left `c` unmodified. `with()` replaces the links
        // and preserves the rest, which is what `switchExpression` two methods down already did. `evaluated`
        // goes back to `ic`: `merge` inherits it from the leftmost operand, and the ternary's value is the
        // ternary, not its condition.
        return merge.with(newLinks).setEvaluated(ic);
    }

    // this part of the switchExpression code is very similar to inlineConditional
    private @NotNull Result switchExpression(SwitchExpression se, VariableData variableData, Stage stage) {
        Result rs = visit(se.selector(), variableData, stage);
        Variable selector = testedVariable(rs);
        Result rc = bindSwitchPatterns(rs, se.entries().stream()
                .map(SwitchEntry::patternVariable).filter(Objects::nonNull).toList());
        Links newLinks = null;
        Result merge = rc;
        Variable primary = IntermediateVariable.returnValue(javaInspector.runtime(),
                variableCounter.getAndIncrement(), se.parameterizedType());
        for (SwitchEntry entry : se.entries()) {
            ResultVd resultVd = evaluateSwitchEntry(entry, variableData, stage, primary, selector);
            if (newLinks == null) newLinks = resultVd.result.links();
            else newLinks = newLinks.merge(resultVd.result.links());
            merge = merge.merge(resultVd.result);
        }

        assert newLinks != null;
        return merge.with(newLinks);
    }

    private record ResultVd(Result result, VariableData variableData) {
    }

    // an arm that is an expression keeps its own links; opt-out gate NOSWITCHARMLINKS. Settable for tests
    static boolean switchArmLinks = !Gate.isSet("NOSWITCHARMLINKS");

    /*
     CodeLaser/maddi-mod#285, opt-out gate NOSWITCHARMOUTSIDE: what an arm's value says of its own parts ('$rv.args.§es ∋ $rv.left')
     stays out. The value of the switch would say it of all arms at once, and through the created objects ('$rv.left ≤ oc:..')
     the parts of one arm's object were linked to those of every other's: n arms, n*n links, for callers n*n*n work. trino's
     TranslationMap.translate has 50 arms, and 56 methods around it went over the work ceiling. Settable for tests.
     */
    static boolean switchArmOutside = !Gate.isSet("NOSWITCHARMOUTSIDE");

    private static Links outsideOnly(Links links) {
        Variable primary = links.primary();
        Links.Builder builder = new LinksImpl.Builder(primary);
        for (Link link : links) {
            Variable to = Util.primary(link.to());
            // that the value is a new object is said of all of it
            if (to instanceof ObjectCreationVariable ? link.from().equals(primary) && link.linkNature().isAssignedFrom()
                    : !primary.equals(to)) {
                builder.add(link.from(), link.linkNature(), link.to(), link.mediated());
            }
        }
        return builder.build();
    }

    // this part of the switchExpression code copies from instanceof and ...
    private ResultVd evaluateSwitchEntry(SwitchEntry entry, VariableData variableData, Stage stage, Variable primary,
                                         Variable selector) {
        Result rc = Stream.concat(entry.conditions().stream(), Stream.ofNullable(entry.whenExpression()))
                .map(e -> visit(e, variableData, stage))
                .reduce(EMPTY, Result::merge);
        if (entry.statement() instanceof ExpressionAsStatement eas) {
            Result r = visit(eas.expression(), variableData, stage);
            Links.Builder linksBuilder = new LinksImpl.Builder(primary);
            if (r.links().primary() != null) {
                linksBuilder.add(primary, LinkNatureImpl.IS_ASSIGNED_FROM, r.links().primary());
            }
            // ⛔ the same drop as in `inlineConditional`: `new Result(links, extra)` kept the arm's links and
            // threw away its `modified`, so `case 0 -> c.add(t)` left `c` unmodified. The BLOCK arm below never
            // had the bug — it re-adds `d.modified` explicitly.
            // `evaluated` back to null as the two-arg constructor left it: switchExpression's merge keeps the
            // SELECTOR's evaluated expression, and an arm's must not displace it.
            // 'case 1 -> y = t': y's own link stays, beside the arm's value (#298)
            Result arm = ASSIGNED_OPERAND && isAssignment(eas.expression()) ? r.copyLinksToExtra() : r;
            // 'default -> f(l)': what f's summary says of its result holds for the value of the switch, as in inlineConditional
            Links armLinks = switchArmLinks && r.links().primary() != null
                    ? new AssignLinksToLocal(runtime).go(primary, switchArmOutside ? outsideOnly(r.links()) : r.links())
                    .merge(linksBuilder.build())
                    : linksBuilder.build();
            return new ResultVd(arm.with(armLinks).merge(rc).setEvaluated(null), null);
        }
        // The block is linked now, during the evaluation, so before the statement's links are in the graph: the
        // binding of this arm goes in first, as a switch statement's is there before its blocks. Without it the
        // block's own variable data has the binding linked to nothing, and that is what the reachability pass reads.
        Block block = entry.statementAsBlock();
        if (selector != null && entry.patternVariable() != null && !block.isEmpty()) {
            Links.Builder binding = new LinksImpl.Builder(selector);
            bindPattern(binding, selector, entry.patternVariable(), null);
            sourceMethodComputer.linkGraph.addBeforeBlock(block.statements().getFirst().source().index(),
                    binding.build());
        }
        sourceMethodComputer.startSwitchExpression(primary);
        VariableData vd = sourceMethodComputer.doBlock(block, variableData);
        Links yieldResult = sourceMethodComputer.endSwitchExpression();
        D d = copyLinksFromSwitchExpressionBlock(variableData, vd);
        bindingModifications(entry.patternVariable(), false, selector, vd, d);
        // #253 BLOCKENDGROUPS: the arm's locals leave at the arm's end ('case "a" -> { B builder = ..; yield ..; }'
        // in sibling arms). The arm's links of outer variables drop their links to them, which would put them back
        // in the graph; what the yield still names leaves when the enclosing statement ends.
        // Not yet when the arm is evaluated without outer variable data ('String r = switch (k) { .. yield s; }'):
        // removing 's' at the statement's end lost all of 'r''s links (TestNullFlowProbe).
        if (io.codelaser.maddi.modification.link.impl.idgraph.IdGraph.BLOCK_END_GROUPS && vd != null
            && variableData != null) {
            Set<Variable> leaving = new HashSet<>();
            vd.variableInfoContainerStream().map(VariableInfoContainer::variable)
                    .filter(v -> v instanceof LocalVariable lv && !lv.fullyQualifiedName().startsWith("$")
                                 && !lv.isUnnamed()
                                 && variableData.variableInfoContainerOrNull(v.fullyQualifiedName()) == null)
                    .forEach(leaving::add);
            if (!leaving.isEmpty()) {
                d.map.replaceAll((v, links) -> links.removeIfFromTo(leaving::contains));
                // what the yield names ('yield r') stays until the enclosing statement ends
                Set<Variable> yielded = new HashSet<>();
                for (Link l : yieldResult) {
                    Stream.concat(l.from().variableStreamDescend(), l.to().variableStreamDescend())
                            .filter(leaving::contains).forEach(yielded::add);
                }
                Set<Variable> now = new HashSet<>(leaving);
                now.removeAll(yielded);
                if (!now.isEmpty()) sourceMethodComputer.linkGraph.graph().remove(now, block.source().index());
                sourceMethodComputer.armLocals.addAll(yielded);
            }
        }
        return new ResultVd(new Result(yieldResult, new LinkedVariablesImpl(d.map))
                .merge(rc)
                .addModified(d.modified, d.deepOnly, own())
                .addCasts(d.casts), vd);
    }

    /*
     The binding is local to the block of its arm, and the selector need not be known in there: what the block
     modifies through the binding is carried over to the selector here. A component of a record pattern counts as
     the selector too: the stronger reading.
     */
    private void bindingModifications(RecordPattern pattern, boolean component, Variable selector, VariableData vd,
                                      D d) {
        if (pattern == null || selector == null || vd == null) return;
        LocalVariable lv = pattern.localVariable();
        if (lv != null && !lv.isUnnamed() && vd.isKnown(lv.fullyQualifiedName())) {
            VariableInfo vi = vd.variableInfo(lv);
            if (vi.isModified()) {
                boolean structuralAlready = d.modified.contains(selector) && !d.deepOnly.contains(selector);
                d.modified.add(selector);
                if (!component && vi.isStructurallyUnmodified() && !structuralAlready) d.deepOnly.add(selector);
                else d.deepOnly.remove(selector);
            }
        }
        if (pattern.patterns() != null) {
            for (RecordPattern sub : pattern.patterns()) bindingModifications(sub, true, selector, vd, d);
        }
    }

    private record D(Map<Variable, Links> map, Set<Variable> modified, Set<Variable> deepOnly,
                     Map<Variable, Set<TypeInfo>> casts) {
    }

    private D copyLinksFromSwitchExpressionBlock(VariableData outer, VariableData vd) {
        Map<Variable, Links> map = new HashMap<>();
        Set<Variable> modified = new HashSet<>();
        Set<Variable> deepOnly = new HashSet<>();
        Map<Variable, Set<TypeInfo>> casts = new HashMap<>();
        for (VariableInfo vi : vd.variableInfoIterable()) {
            // don't copy: variables local to the switch expression block
            boolean accept = !(vi.variable() instanceof LocalVariable)
                             || outer != null && outer.isKnown(vi.variable().fullyQualifiedName());
            if (accept) {
                Links links = vi.linkedVariablesOrEmpty();
                if (links.primary() != null) {
                    map.merge(links.primary(), links, Links::merge);
                }
                if (vi.isModified()) {
                    modified.add(vi.variable());
                    if (vi.isStructurallyUnmodified()) deepOnly.add(vi.variable());
                }
                Set<TypeInfo> castTypes = vi.downcast();
                if (!castTypes.isEmpty()) {
                    casts.computeIfAbsent(vi.variable(), _ -> new HashSet<>()).addAll(castTypes);
                }
            }
        }
        return new D(map, modified, deepOnly, casts);
    }

    // the length of the array as evaluated: 'a.length', not 'a'. An index 'a[a.length - 1]' evaluated to 'a[a - 1]',
    // another variable than the element's own.
    private Result arrayLength(ArrayLength al, VariableData variableData, Stage stage) {
        Result r = visit(al.scope(), variableData, stage).moveLinksToExtra();
        Expression evaluated = r.getEvaluated();
        // as for an element below: not an evaluated scope that is no array (TestArrayVariable)
        if (evaluated == null || evaluated == al.scope() || evaluated.parameterizedType().arrays() == 0) {
            return r.setEvaluated(al);
        }
        return r.setEvaluated(runtime.newArrayLengthBuilder().setSource(al.source()).setExpression(evaluated).build());
    }

    private @NotNull Result variableExpression(VariableExpression ve, VariableData variableData, Stage stage) {
        Variable v = ve.variable();
        LinkedVariables extra = LinkedVariablesImpl.EMPTY;
        if (v instanceof DependentVariable dv) {
            Result rIndex = visit(dv.indexExpression(), variableData, stage).copyLinksToExtra();
            Result rArray = visit(dv.arrayExpression(), variableData, stage);
            DependentVariable newDv;
            if (rIndex.getEvaluated() != dv.indexExpression()
                || rArray.getEvaluated() != dv.arrayExpression()
                   // but do not use the evaluated version if it is not of array type (see TestArrayVariable)
                   && rArray.getEvaluated().parameterizedType().arrays() > 0) {
                newDv = runtime.newDependentVariable(rArray.getEvaluated(), rIndex.getEvaluated());
            } else {
                newDv = dv;
            }
            extra = extra.merge(rIndex.extra());
            if (rArray.getEvaluated() instanceof VariableExpression ve2) {
                v = ve2.variable();

                Links vLinks = new LinksImpl.Builder(newDv).add(LinkNatureImpl.IS_ELEMENT_OF, v).build();
                extra = extra.merge(new LinkedVariablesImpl(Map.of(newDv, vLinks)));
            }
            // the element as evaluated, as for a field below: 'tokens.tokens()[0]' is 'tokens.tokens[0]' once the
            // getter is inlined. Built on the unevaluated element, 'first = tokens.tokens()[0]' linked 'first' to a
            // variable that reaches no parameter: neither 'return first.ids' nor 'first.ids.add(x)' did
            // (TestPrimaryOfElementOfCallResult).
            // #236: the array is an expression ('getArray(null, a)[0] = 1', 'same(a)[0] = 1'): keep what it evaluates
            // to, and its links, so that a store into the element modifies it, and through its links what it stands
            // for, as for a field of an expression ('requireNonNull(tail).next = node').
            Variable arrayScopePrimary = null;
            if (!(rArray.getEvaluated() instanceof VariableExpression)
                && rArray.links() != null && rArray.links().primary() != null) {
                arrayScopePrimary = rArray.links().primary();
                extra = extra.merge(new LinkedVariablesImpl(Map.of(arrayScopePrimary, rArray.links())));
            }
            Links.Builder builder = new LinksImpl.Builder(newDv);
            Result res = new Result(builder.build(), extra).merge(rArray).merge(rIndex);
            VariableExpression newVe = dv == newDv ? ve : runtime.newVariableExpression(newDv);
            res = res.setEvaluated(newVe);
            return arrayScopePrimary == null ? res : res.setExpressionScopePrimary(arrayScopePrimary);
        }
        VariableExpression newVE;
        Variable expressionScopePrimary = null;
        Result scopeResult = EMPTY;
        if (v instanceof FieldReference fr) {
            Result r = visit(fr.scope(), variableData, stage);
            if (fr.scope() instanceof MethodCall scopeCall) r = callResultEvaluated(r, scopeCall);
            // what the scope did travels on (its links are handled below): 'return lookup(y).year' lost lookup's
            // modification of this, and the method read non-modifying (TestModifyingCallFieldAccess)
            scopeResult = r.withoutLinks();
            extra = extra.merge(r.extra());
            if (fr.scopeVariable() == null && r.links() != null && r.links().primary() != null) {
                // the scope is an expression ('requireNonNull(tail).next', 'self().next'): keep what it evaluates
                // to, and its links, so that an assignment to the field can modify it
                expressionScopePrimary = r.links().primary();
                extra = extra.merge(new LinkedVariablesImpl(Map.of(expressionScopePrimary, r.links())));
            }
            if (r.getEvaluated() != fr.scope()) {
                newVE = runtime.newVariableExpression(runtime.newFieldReference(fr.fieldInfo(), r.getEvaluated(),
                        fr.parameterizedType()));
            } else if (!NO_EXPRESSION_SCOPE_PART && expressionScopePrimary != null
                       && linksField(r.links(), expressionScopePrimary, fr.fieldInfo())) {
                // the scope's links speak about this very field of what it evaluates to ('new V(in).list',
                // 'one(in).list': 'result.list ← 0:in, result.list.§m ≡ 0:in.§m'): the field reference is that
                // variable, as 'v.list' is after 'V v = one(in)'. Named after the expression, it was a variable of its
                // own, only held by the result, and '.add("x")' did not reach 'in' (CodeLaser/maddi-mod#243).
                // Gate NOEXPRSCOPEPART.
                newVE = runtime.newVariableExpression(runtime.newFieldReference(fr.fieldInfo(),
                        runtime.newVariableExpression(expressionScopePrimary), fr.parameterizedType()));
            } else {
                newVE = ve;
            }
            if (expressionScopePrimary != null && !Util.scopeVariables(newVE.variable()).contains(expressionScopePrimary)) {
                // and it holds the field: a modification of 'parent.self().data' ('.add(x)') reaches the result,
                // and through its links 'parent'. The variable's scope chain stops at the call, so without this
                // link the modification stopped there (CodeLaser/maddi-mod#72). Not when the scope already is that
                // result's variable (an inlined getter, 'parent.next.data').
                Links holds = new LinksImpl.Builder(expressionScopePrimary)
                        .add(LinkNatureImpl.CONTAINS_AS_FIELD, newVE.variable()).build();
                extra = extra.merge(new LinkedVariablesImpl(Map.of(expressionScopePrimary, holds)));
            }
        } else {
            newVE = ve;
        }

        if (newVE.variable() instanceof FieldReference constant && ImmutableConstant.is(constant.fieldInfo())) {
            // as a literal: a value of its own, each time it is read (#280)
            LocalVariable lv = MarkerVariable.constant(variableCounter.getAndIncrement(), constant.parameterizedType(), newVE);
            return new Result(new LinksImpl.Builder(lv).build(), extra).merge(scopeResult)
                    .addVariableRepresentingConstant(lv).setEvaluated(newVE);
        }
        Links.Builder builder = new LinksImpl.Builder(newVE.variable());
        if (Util.functionalAt("var", newVE.variable().parameterizedType())
            && variableData != null && variableData.isKnown(newVE.variable().fullyQualifiedName())) {
            VariableInfo vi = variableData.variableInfo(newVE.variable(), stage);
            Links links = Objects.requireNonNullElse(vi.linkedVariables(), LinksImpl.EMPTY);
            links.forEach(l -> builder.add(l.from(), l.linkNature(), l.to()));
        }
        return new Result(builder.build(), extra).merge(scopeResult).setEvaluated(newVE)
                .setExpressionScopePrimary(expressionScopePrimary);
    }

    private Result assignment(VariableData variableData, Stage stage, Assignment a) {
        Result rValue = visit(a.value(), variableData, stage);
        Result rTarget = visit(a.target(), variableData, stage);
        Links.Builder builder = new LinksImpl.Builder(((VariableExpression) rTarget.getEvaluated()).variable());
        // 'k -= 1000', 'k++': the target holds a new value, not the operand (CodeLaser/maddi-mod#289). Values without
        // identity only: C#'s 'handler += f' keeps f. Gate NOCOMPOUNDVALUE.
        boolean newValue = !NO_COMPOUND_VALUE && a.assignmentOperator() != null
                           && valueWithoutIdentity(a.variableTarget().parameterizedType());
        if (!newValue && rValue.links() != null && rValue.links().primary() != null) {
            // cast-mediated assignment 'x = (II) o' (task #39): the cast is link-transparent, so the
            // mediation provenance is recovered from the casts side-record of the value's evaluation
            boolean mediated = rValue.casts().containsKey(rValue.links().primary());
            ((LinksImpl.Builder) builder).add(LinkNatureImpl.IS_ASSIGNED_FROM, rValue.links().primary(), mediated);
        }
        Result result = new Result(builder.build(), LinkedVariablesImpl.EMPTY);
        // maddi#239: 'x = v' to a ref local writes the locations x may alias ('ref int x = ref a[0]'), whose scopes are
        // modified as for a write of them; x stays their alias, its links are not erased
        Set<Variable> refLocations = a.variableTarget() instanceof LocalVariable lv
                                     && lv.passing() == ParameterInfo.Passing.REF && !a.isRefReassignment()
                && currentMethod != null
                ? io.codelaser.maddi.modification.prepwork.ByReference.RefLocals.of(currentMethod.methodBody()).locations(a)
                : Set.of();
        if (refLocations.isEmpty()) result.addErase(a.variableTarget());
        // maddi#248, form 2: 'ref T x = ref y; x = v' with y a plain local writes y: y may now hold v. A may-alias
        // (RefLocals is flow-insensitive), so y keeps what it held as well: added, not erased. A field or an element
        // aliased is modified through its scope, below.
        if (!refLocations.isEmpty() && rValue.links() != null
            && rValue.links().primary() != null) {
            Map<Variable, Links> aliased = new HashMap<>();
            for (Variable location : refLocations) {
                if (location instanceof LocalVariable plain && plain.passing() != ParameterInfo.Passing.REF) {
                    aliased.put(plain, new LinksImpl.Builder(plain)
                            .add(LinkNatureImpl.IS_ASSIGNED_FROM, rValue.links().primary()).build());
                }
            }
            if (!aliased.isEmpty()) result = result.addExtra(aliased);
        }
        // assigning an @IgnoreModifications field does not modify its owner: the disclaimed stratum
        // (road §050) covers the slot as well as the content -- symmetric with the isIgnoreModifications
        // filter MethodModification.go applies to call-through modification. No-op without the annotation.
        // A lazily cached value or view (LazyCacheField, maddi-mod#136) disclaims the slot write only.
        // the target as evaluated: 't.s().r().i = 3' writes 't.s.r.i' once the accessors are inlined, and its scopes
        // are 't.s.r', 't.s', 't'. Read off the target as written, the scope chain stopped at the call and 't' stayed
        // unmodified while the links had it right (TestStaticValues1.method2, found by the dynamic check).
        Variable target = rTarget.getEvaluated() instanceof VariableExpression eve
                          && (eve.variable() instanceof FieldReference
                              && a.variableTarget() instanceof FieldReference written && written.scopeVariable() == null
                              || !NO_EVAL_ASSIGN_DEEP_SCOPE && expressionBelowScope(a.variableTarget()))
                ? eve.variable() : a.variableTarget();
        Set<Variable> scopeVariables = target instanceof FieldReference fr
                                       && LazyCacheField.isMemoSlot(fr.fieldInfo())
                ? Set.of()
                // and an element of one ('cache[i] = info', the array disclaimed): not the field's owner either
                : Util.NO_DISCLAIMED_SCOPES ? Util.scopeVariables(target)
                : Util.modifiedVariableAndScopes(target)
                        .filter(v -> v != target)
                        .collect(Collectors.toUnmodifiableSet());
        // a field of an expression's result ('requireNonNull(tail).next = node'): no scope VARIABLE, but the
        // expression's result is modified, and through its links whatever it stands for (guava LinkedListMultimap)
        if (rTarget.expressionScopePrimary() != null && scopeVariables.isEmpty()
            && !(a.variableTarget() instanceof FieldReference fr2 && LazyCacheField.isMemoSlot(fr2.fieldInfo()))) {
            scopeVariables = Set.of(rTarget.expressionScopePrimary());
        }
        if (!refLocations.isEmpty()) {
            Set<Variable> all = new HashSet<>(scopeVariables);
            for (Variable location : refLocations) all.addAll(writtenScopes(location));
            scopeVariables = all;
        }
        Result merged = result.merge(rValue).merge(rTarget);
        if (rTarget.expressionScopePrimary() != null) {
            sourceMethodComputer.storedInExpression(target, rTarget.expressionScopePrimary(), merged.extra().map());
        }
        // #224: 't.l = x' modifies t in its own field only, as a setter does
        // (MethodModification.slotOnlyReceiver); a scope further out ('this' of 'this.t.l = x') has its field's object
        // modified. Not when a sub-expression modified t already.
        Set<Variable> slotOnly = refLocations.isEmpty()
                                 && a.variableTarget() instanceof FieldReference fr3 && fr3.scopeVariable() != null
                                 && scopeVariables.contains(fr3.scopeVariable())
                                 && !merged.modified().containsKey(fr3.scopeVariable())
                ? Set.of(fr3.scopeVariable()) : Set.of();
        return merged
                .addModified(scopeVariables, own())
                .markSlotOnly(slotOnly)
                .setEvaluated(rValue.getEvaluated() != a.value() || rTarget.getEvaluated() != a.target()
                        ? runtime.newAssignment((VariableExpression) rTarget.getEvaluated(), rValue.getEvaluated()) : a);
    }

    private static final boolean NO_COMPOUND_VALUE = Gate.isSet("NOCOMPOUNDVALUE");

    private static boolean valueWithoutIdentity(ParameterizedType type) {
        return type.arrays() == 0 && type.typeInfo() != null
               && (type.isPrimitiveExcludingVoid() || type.isBoxedExcludingVoid() || type.isJavaLangString());
    }

    private static final boolean NO_EVAL_ASSIGN_DEEP_SCOPE = Gate.isSet("NOEVALASSIGNDEEPSCOPE");

    /*
     a write below an element or a field of an expression's result: 'getLines()[0].slice.start = 3', 'n.next().v.i = 3'.
     The variable's scope chain stops at the call, so 'this.lines' and 'n' stayed unmodified
     */
    private static boolean expressionBelowScope(Variable target) {
        Variable v = target;
        boolean below = false;
        while (true) {
            Variable scope;
            if (v instanceof FieldReference fr && !fr.isStatic()) scope = fr.scopeVariable();
            else if (v instanceof DependentVariable dv) scope = dv.arrayVariable();
            else return false;
            if (scope == null) return below;
            below = true;
            v = scope;
        }
    }

    private Result constructorCall(VariableData variableData, Stage stage, ConstructorCall cc) {
        if (cc.object() != null && !cc.object().isEmpty()) {
            // qualified inner-class creation 'outer.new Inner(...)' (activemq first contact): linking the
            // outer instance into the creation is NYI — evaluate the outer for its own links/modifications,
            // conservatively mark its scope chain modified, and treat the creation as a fresh object (the
            // constructor's summary does not model the outer instance).
            Result outer = visit(cc.object(), variableData, stage);
            LocalVariable lvOuter = IntermediateVariable.newObject(runtime, variableCounter.getAndIncrement(),
                    cc.parameterizedType());
            Result fresh = new Result(new LinksImpl.Builder(lvOuter).build(), LinkedVariablesImpl.EMPTY);
            Variable outerPrimary = outer.links() == null ? null : outer.links().primary();
            Set<Variable> modified = outerPrimary == null ? Set.of() : Set.of(outerPrimary);
            return fresh.merge(outer).addModified(modified, own());
        }

        LocalVariable lv = IntermediateVariable.newObject(runtime, variableCounter.getAndIncrement(),
                cc.parameterizedType());
        Result object = new Result(new LinksImpl.Builder(lv).build(), LinkedVariablesImpl.EMPTY);

        // only translate wrt concrete type
        MethodLinkedVariables mlv0 = calleeSummary(cc.constructor());
        if (mlv0 == null) {
            // No data for an EXTERNAL constructor (unannotated library type, 'new URL(...)'): the sound
            // minimal result is still a FRESH OBJECT — return the new-object intermediate with no links, so
            // the assignment records 'x ← $__oc' and handleReturnVariable substitutes the '← $_v' marker (a
            // fresh unanalyzable return value must not look like a parameter identity, @Identity verdicts).
            // For SOURCE constructors the null means 'not yet analyzed' (recursion prevention) — keep the old
            // EMPTY short-circuit there: fabricating intermediates mid-cycle floods deeply recursive
            // structures (TestParSeqLinkBench 0.9s -> 19s).
            if (cc.constructor().typeInfo().compilationUnit().externalLibrary()) return object;
            return EMPTY; // cannot do anything at the moment, no data
        }
        MethodLinkedVariables mlv = calleeConstants(mlv0.removeSomeValue(), cc);
        MethodLinkedVariables mlvTranslated1;
        if (mlv.virtual()) {
            VirtualFieldComputer.VfTm vfTm = virtualFieldComputer.compute(cc.parameterizedType(), true);
            mlvTranslated1 = vfTm.formalToConcrete() == null ? mlv : mlv.translate(vfTm.formalToConcrete());
        } else {
            mlvTranslated1 = mlv;
        }
        // NOTE translation with respect to parameters happens in LMC.methodCall()
        List<Result> params = cc.parameterExpressions().stream()
                .map(e -> visit(e, variableData, stage))
                .toList();
        if (linkComputerOptions.trackObjectCreations() && !params.isEmpty()) {
            List<Links> links = params.stream().map(ExpressionVisitor::argumentLinks).toList();
            LinkComputer.ListOfLinks list = new LinkComputerImpl.ListOfLinksImpl(links);
            // LAST-WRITE-WINS, not TolerantWrite: ListOfLinks equality is primary-only, so
            // first-arrival retention froze whichever derivation (precise vs incomplete-context
            // fallback) happened to arrive first — run-to-run nondeterministic, and invisible
            // everywhere except the shadow pass's E1 edges (see ListOfLinksImpl). The final write
            // of any run is the settled-state derivation.
            writeArgumentLinks(cc.analysis(), list);
        }
        Set<Variable> extraModified = params.stream().flatMap(p ->
                p.modified().keySet().stream()).collect(Collectors.toUnmodifiableSet());
        Result created = new LinkMethodCall(javaInspector, runtime, linkComputerOptions, virtualFieldComputer,
                variableCounter, currentMethod, variableData, stage)
                .constructorCall(cc, object, params, mlvTranslated1);
        sourceMethodComputer.resultOfCall(created.links());
        sourceMethodComputer.storedByCallee(mlvTranslated1, params);
        created = constructorArgumentsModified(cc, lv, created, params, mlvTranslated1,
                variableData, stage);
        created = carried(created, extraModified, deepOnlyAmong(params, extraModified), params)
                .addVariablesRepresentingConstant(params)
                .addVariablesRepresentingConstant(object);
        return linkInnerClassToOuterInstance(cc, linkToWrappedContent(cc, created));
    }

    /*
     CodeLaser/maddi-mod#331, on by default since 2026-12-28, opt-out NONESTEDARGUMENTS: 'all(named(List.of(a)))': the argument of 'all' is '$__rv1.§es ⊇ $__rv0.§es',
     and '$__rv0.§es ∋ a' is known of the argument of 'named'. An intermediate value is not kept in the links of an argument;
     with it went what it holds, so that 'all' modified no 'a'. With 'n = named(List.of(a)); all(n)' it did. Settable for tests.
     */
    static boolean NESTED_ARGUMENTS = !Gate.isSet("NONESTEDARGUMENTS");
    // links looked at for one argument; past it, what was not found yet stays out, as without the gate
    private static final int NESTED_ARGUMENTS_STEPS = 10_000;

    private record Via(Variable variable, LinkNature nature) {
    }

    /*
     CodeLaser/maddi-mod#347, opt out with NOARGUMENTLOCALS: 'List<F> l = List.of(a); all(new ArrayList<>(l))': the argument has the elements of l, a
     local of the method. A summary does not name it, but these links are read at the call, next to the variable data that say
     what l holds. Its content only. Settable for tests.
     */
    static boolean ARGUMENT_LOCALS = !Gate.isSet("NOARGUMENTLOCALS");

    private static boolean namedAtCall(Variable v) {
        return LinkVariable.acceptForLinkedVariables(v)
               || ARGUMENT_LOCALS && v instanceof FieldReference fr && Util.virtual(fr.fieldInfo()) && !Util.isVirtualModification(fr)
               && fr.scopeVariable() instanceof LocalVariable local && !(local instanceof LinkVariable)
                  && !(local instanceof SharedVariable);
    }

    private static Links argumentLinks(Result r) {
        Links links = r.links();
        if (links.primary() == null) return links;
        Links kept;
        if (ARGUMENT_LOCALS) {
            LinksImpl.Builder named = new LinksImpl.Builder(links.primary());
            for (Link link : links) {
                if (namedAtCall(link.to())) named.add(link.from(), link.linkNature(), link.to(), link.mediated());
            }
            kept = named.build();
        } else {
            kept = links.removeIfTo(v -> !LinkVariable.acceptForLinkedVariables(v));
        }
        if (!NESTED_ARGUMENTS || kept.size() == links.size()) return kept;
        LinksImpl.Builder builder = new LinksImpl.Builder(kept);
        Set<List<Variable>> known = new HashSet<>();
        kept.forEach(l -> known.add(List.of(l.from(), l.to())));
        Map<Variable, Set<Via>> start = new LinkedHashMap<>();
        for (Link link : links) {
            if (!namedAtCall(link.to())) {
                start.computeIfAbsent(link.from(), _ -> new LinkedHashSet<>()).add(new Via(link.to(), link.linkNature()));
            }
        }
        boolean added = false;
        int steps = 0;
        for (Map.Entry<Variable, Set<Via>> entry : start.entrySet()) {
            // an intermediate value is reached along many paths: once per nature
            Set<Via> seen = new HashSet<>(entry.getValue());
            ArrayDeque<Via> todo = new ArrayDeque<>(entry.getValue());
            while (!todo.isEmpty()) {
                Via via = todo.removeFirst();
                Links ofVia = r.extra().map().get(Util.primary(via.variable));
                if (ofVia == null) continue;
                for (Link next : ofVia) {
                    if (++steps > NESTED_ARGUMENTS_STEPS) return added ? builder.build() : kept;
                    LinkNature nature = next.from().equals(via.variable) || sameContent(next.from(), via.variable)
                            ? next.linkNature() : contentOfElement(via.variable, next);
                    if (nature == null) continue;
                    LinkNature combined = via.nature.combine(nature);
                    if (!combined.valid()) continue;
                    if (!namedAtCall(next.to())) {
                        Via further = new Via(next.to(), combined);
                        if (seen.add(further)) todo.addLast(further);
                    } else if (known.add(List.of(entry.getKey(), next.to()))) {
                        builder.add(entry.getKey(), combined, next.to());
                        added = true;
                    }
                }
            }
        }
        return added ? builder.build() : kept;
    }

    // ARGUMENT_LOCALS: 'new ArrayList<>(ls.get(0))' with ls a List<List<F>>: of '$__rv1.§es' it is only known that $__rv1 is an
    // element, '$__rv1 ∈∈ ls.§ess': then $__rv1.§es ≤ ls.§ess
    private static LinkNature contentOfElement(Variable content, Link ofOwner) {
        return ARGUMENT_LOCALS && ofOwner.linkNature() == LinkNatureImpl.IS_ELEMENT_OF
               && content instanceof FieldReference fr && Util.virtual(fr.fieldInfo()) && !Util.isVirtualModification(fr)
               && ofOwner.from().equals(fr.scopeVariable())
               && ofOwner.to() instanceof FieldReference container && Util.virtual(container.fieldInfo())
               && fr.parameterizedType().arrays() == 1 && container.parameterizedType().arrays() == 2
                ? LinkNatureImpl.IS_IN_OBJECT_GRAPH : null;
    }

    // '$__rv1.§es' of a List<F<V>> and of a List<F<?>>: the target type of the outer call decides which
    private static boolean sameContent(Variable v, Variable w) {
        return v instanceof FieldReference a && w instanceof FieldReference b
               && Util.virtual(a.fieldInfo()) && Util.virtual(b.fieldInfo())
               && !Util.isVirtualModification(a) && !Util.isVirtualModification(b)
               && a.scopeVariable() != null && a.scopeVariable().equals(b.scopeVariable())
               && a.scopeVariable() instanceof LocalVariable
               && a.fieldInfo().type().arrays() == b.fieldInfo().type().arrays();
    }

    /*
     CodeLaser/maddi-mod#331, on by default since 2026-12-29, opt-out NOITERATORCONTENT: '() -> it.iterator()', 'it::iterator' and 'new Iterable<E>() { .. }' hold what
     their iterator() gives out: 'x.§ts ⊇ it.§ts', as ContentOfFields.wrapped says of a named class with a field 'it'. Without
     it a modification of the elements, in a loop over the object, does not reach the elements of 'it'. Settable for tests.
     */
    static boolean ITERATOR_CONTENT = !Gate.isSet("NOITERATORCONTENT");

    private static boolean isIterable(ParameterizedType type) {
        TypeInfo typeInfo = type == null || type.arrays() > 0 ? null : type.typeInfo();
        return typeInfo != null && ("java.lang.Iterable".equals(typeInfo.fullyQualifiedName())
                                    || ContentOfFields.isIterable(typeInfo));
    }

    // object: the new object; ofIterator: what its iterator() returns; own: the anonymous class, or null
    private Links withIteratorContent(Links ofObject, ParameterizedType type, Links ofIterator,
                                      java.util.function.Predicate<Variable> external, TypeInfo own) {
        if (!ITERATOR_CONTENT || ofIterator == null || ofIterator.primary() == null || !isIterable(type)) return ofObject;
        Variable object = ofObject.primary();
        Variable contentOfObject = contentOf(object, type);
        if (contentOfObject == null) return ofObject;
        Links.Builder builder = new LinksImpl.Builder(object);
        for (Link link : ofIterator) {
            if (!(link.from() instanceof FieldReference fr) || !Util.virtual(fr.fieldInfo()) || Util.isVirtualModification(fr)
                || !ofIterator.primary().equals(fr.scopeVariable()) || fr.parameterizedType().arrays() != 1) continue;
            LinkNature nature = link.linkNature();
            boolean elements = nature == LinkNatureImpl.CONTAINS_AS_MEMBER;
            if (!elements && nature != LinkNatureImpl.IS_SUBSET_OF && nature != LinkNatureImpl.IS_SUPERSET_OF
                && nature != LinkNatureImpl.SHARES_ELEMENTS && !nature.isAssignedFrom()) continue;
            Variable to = own == null ? link.to() : throughInitializer(link.to(), own);
            if (!external.test(to) || Util.primary(to) instanceof IntermediateVariable
                || Util.primary(to) instanceof MarkerVariable || Util.primary(to) instanceof ObjectCreationVariable
                || Util.isVirtualModification(to)
                || !elements && to.parameterizedType().arrays() != 1) continue;
            builder.add(contentOfObject, elements || nature == LinkNatureImpl.SHARES_ELEMENTS ? nature
                    : LinkNatureImpl.IS_SUPERSET_OF, to);
        }
        Links added = builder.build();
        return added.isEmpty() ? ofObject : ofObject.merge(added);
    }

    // written in the method itself, '() -> l.iterator()' may read a local of ours, which its summary does not name
    private Links withLocalOfOurs(Links ofObject, ParameterizedType type, MethodInfo iterator, VariableData ours) {
        if (!ITERATOR_CONTENT || ours == null || !isIterable(type) || iterator.methodBody() == null
            || iterator.methodBody().size() != 1
            || !(iterator.methodBody().statements().getFirst().expression() instanceof MethodCall mc)
            || !"iterator".equals(mc.methodInfo().name()) || !mc.parameterExpressions().isEmpty()
            || !(mc.object() instanceof VariableExpression ve) || !(ve.variable() instanceof LocalVariable local)
            || !ours.isKnown(local.fullyQualifiedName()) || !isIterable(local.parameterizedType())) return ofObject;
        Variable content = contentOf(ofObject.primary(), type);
        Variable inLocal = contentOf(local, local.parameterizedType());
        if (content == null || inLocal == null) return ofObject;
        return ofObject.merge(new LinksImpl.Builder(ofObject.primary())
                .add(content, LinkNatureImpl.IS_SUPERSET_OF, inLocal).build());
    }

    // 'n.§es' of an Iterable n; of an Iterable<F<V>>, the field is that of Iterable<E>, with the type of the elements filled in
    private Variable contentOf(Variable object, ParameterizedType type) {
        FieldInfo formal = virtualFieldComputer.compute(type.typeInfo().asParameterizedType(), false).virtualFields().hiddenContent();
        if (formal == null || formal.type().arrays() != 1) return null;
        FieldReference content = runtime.newFieldReference(formal, runtime.newVariableExpression(object), formal.type());
        VirtualFieldComputer.VfTm vfTm = virtualFieldComputer.compute(type, true);
        return vfTm.formalToConcrete() == null ? content : vfTm.formalToConcrete().translateVariableRecursively(content);
    }

    // a lambda or method reference that is an Iterable: a new object that holds the objects its content comes from; null when it has none
    private Links iterableObject(ParameterizedType type, Links ofIterator, java.util.function.Predicate<Variable> external,
                                 MethodInfo lambda, VariableData ours) {
        if (!ITERATOR_CONTENT || !isIterable(type)) return null;
        LocalVariable newObject = IntermediateVariable.newObject(runtime, variableCounter.getAndIncrement(), type);
        Links links = withIteratorContent(new LinksImpl.Builder(newObject).build(), type, ofIterator, external, null);
        if (lambda != null) links = withLocalOfOurs(links, type, lambda, ours);
        if (links.isEmpty()) return null;
        Links.Builder builder = new LinksImpl.Builder(newObject);
        links.stream().map(Link::to).map(v -> v instanceof FieldReference fr && Util.virtual(fr.fieldInfo()) ? fr.scopeVariable() : v)
                .filter(Objects::nonNull).distinct()
                .forEach(v -> builder.add(newObject, LinkNatureImpl.CONTAINS_AS_FIELD, v));
        return links.merge(builder.build());
    }

    // 'this.it.§ts' of an anonymous class with 'final Iterable<E> it = i0;': 'i0.§ts'
    private Variable throughInitializer(Variable v, TypeInfo own) {
        if (!(v instanceof FieldReference fr) || fr.scopeVariable() == null) return v;
        if (fr.scopeVariable() instanceof This t && t.typeInfo() == own) {
            return fr.fieldInfo().isFinal() && fr.fieldInfo().initializer() instanceof VariableExpression ve ? ve.variable() : v;
        }
        Variable scope = throughInitializer(fr.scopeVariable(), own);
        return scope == fr.scopeVariable() ? v
                : runtime.newFieldReference(fr.fieldInfo(), runtime.newVariableExpression(scope), fr.parameterizedType());
    }

    // #331, see ContentOfFields.wrapped
    private Result linkToWrappedContent(ConstructorCall cc, Result created) {
        if (!ContentOfFields.wrapped || created.links() == null || created.links().primary() == null) return created;
        TypeInfo typeInfo = cc.constructor().typeInfo();
        FieldInfo formal = virtualFieldComputer.compute(typeInfo.asParameterizedType(), false).virtualFields().hiddenContent();
        Map<FieldInfo, FieldInfo> wrapped = ContentOfFields.wrappedIn(virtualFieldComputer, typeInfo, formal);
        if (wrapped.isEmpty()) return created;
        Variable newObject = created.links().primary();
        Links.Builder builder = new LinksImpl.Builder(newObject);
        FieldReference content = runtime.newFieldReference(formal, runtime.newVariableExpression(newObject), formal.type());
        wrapped.forEach((field, inner) -> {
            FieldReference inObject = runtime.newFieldReference(field, runtime.newVariableExpression(newObject), field.type());
            builder.add(content, LinkNatureImpl.IS_SUPERSET_OF,
                    runtime.newFieldReference(inner, runtime.newVariableExpression(inObject), inner.type()));
            // 'n.it ← it' is known: directly, for what follows links one by one (argumentLinks)
            for (Link link : created.links()) {
                if (link.from().equals(inObject) && link.linkNature().isAssignedFrom()) {
                    builder.add(content, LinkNatureImpl.IS_SUPERSET_OF,
                            runtime.newFieldReference(inner, runtime.newVariableExpression(link.to()), inner.type()));
                }
            }
        });
        Links formalLinks = builder.build();
        VirtualFieldComputer.VfTm vfTm = virtualFieldComputer.compute(cc.parameterizedType(), true);
        Links concrete = vfTm.formalToConcrete() == null ? formalLinks : formalLinks.translate(vfTm.formalToConcrete());
        return created.with(created.links().merge(concrete));
    }

    /*
     What the constructor does to its parameters reaches the arguments of 'new', as a method's does at a call
     (MethodModification.go, its parameter part: no receiver, so neither the receiver's verdict nor the callee's
     propagated modifications, which are the new object's own). Only for a parameter its body modifies (in the
     summary's modified set): the verdict also counts what later methods do through a field the parameter is stored
     in, 'Box(List l) { this.l = l; }' with 'add' modifying l, and the links of the new object carry that already;
     with the verdict 'box.copy() { return new Box(l); }' modified 'this.l' (TestCopyModification). Without it 'new Base(r)' left r unmodified when
     Base(Request r) { r.set("id"); }, outside the reachability pass, which links a creation's arguments itself
     (TestSuperConstructorArgumentModified, jetty HashSessionManager.newSession(request)).
     */

    private Result constructorArgumentsModified(ConstructorCall cc, LocalVariable newObject, Result created,
                                                List<Result> params, MethodLinkedVariables mlv,
                                                VariableData variableData, Stage stage) {
        if (cc.constructor().parameters().isEmpty()) return created;
        MethodCall asCall = runtime.newMethodCallBuilder()
                .setSource(cc.source())
                .setObject(runtime.newVariableExpression(newObject))
                .setMethodInfo(cc.constructor())
                .setParameterExpressions(cc.parameterExpressions())
                .setConcreteReturnType(runtime.voidParameterizedType())
                .build();
        MethodModification.Modified modified = new MethodModification(runtime, variableData, stage, asCall,
                currentMethod, sourceMethodComputer::recordModifiedThroughPassedFunction,
                implementation -> linkComputer.recordSummaryConsumption(currentMethod, implementation),
                sourceMethodComputer::recordReceiverOfHintedBelow)
                .go(null, params, mlv, MethodModification.bodyModifies(mlv));
        if (modified.all().isEmpty()) return created;
        if (Util.NO_VARIABLE_CAUSES) {
            return created.addModified(modified.all(), modified.deepOnly(), cc.constructor());
        }
        Result r = created.addModified(modified.notByVerdict(), modified.deepOnlyAmong(modified.notByVerdict()),
                cc.constructor());
        for (Map.Entry<Variable, Set<MethodInfo>> e : modified.verdictCauses().entrySet()) {
            Set<Variable> one = Set.of(e.getKey());
            Set<Variable> deep = modified.deepOnlyAmong(one);
            for (MethodInfo cause : e.getValue()) r = r.addModified(one, deep, cause);
        }
        return r;
    }

    /*
    CodeLaser/maddi-mod#43, the creation site: an anonymous object (not a lambda-like one) was no object at all, its
    links EMPTY. It is a fresh object, and it holds every variable it captured, in a synthetic final
    field (javac's val$x). Link it so: newObject ≻ captured, as a field assignment in a constructor would. Without it
    the new object read independent of what it captured: guava's 'new ForwardingDeque<T>() { delegate() { return
    delegate; } }' left wrap's parameter @Independent, and fernflower's SFormsFastMapDirect.entryList(), anonymous
    entries over the map's own sets, was independent of the map, so StackVarsProcessor.replaceSingleVar modified its
    'ssau' unseen (the run-time check). The captured variables: the enclosing method's parameters and the locals known
    at this point, read in the anonymous class's code and not declared there. Primitives hold nothing.
     */
    private Result linkAnonymousClassToCaptured(ConstructorCall cc, VariableData variableData) {
        TypeInfo anonymous = cc.anonymousClass();
        LocalVariable newObject = IntermediateVariable.newObject(runtime, variableCounter.getAndIncrement(),
                cc.parameterizedType());
        Set<Variable> declaredInside = new HashSet<>();
        Set<Variable> captured = new LinkedHashSet<>();
        java.util.function.Predicate<Element> collect = e -> {
            if (e instanceof LocalVariableCreation lvc) lvc.localVariableStream().forEach(declaredInside::add);
            if (e instanceof VariableExpression ve) {
                Variable v = ve.variable();
                if (v instanceof ParameterInfo pi && pi.methodInfo() == currentMethod
                    || v instanceof LocalVariable && variableData != null
                       && variableData.isKnown(v.fullyQualifiedName())) {
                    captured.add(v);
                }
            }
            return true;
        };
        // method bodies, and field initializers: fernflower's entry captures in 'private final ... val = ent;'
        anonymous.recursiveSubTypeStream().forEach(t -> {
            t.constructorAndMethodStream().filter(mi -> mi.methodBody() != null)
                    .forEach(mi -> mi.methodBody().visit(collect));
            t.fields().stream().filter(f -> f.initializer() != null && !f.initializer().isEmpty())
                    .forEach(f -> {
                        f.initializer().visit(collect);
                        if (INITIALIZER_CAPTURE) collectEnclosingFields(f.initializer(), t, anonymous, captured);
                    });
        });
        captured.removeAll(declaredInside);
        captured.removeIf(v -> v.parameterizedType() == null || v.parameterizedType().isPrimitiveExcludingVoid());
        LinksImpl.Builder builder = new LinksImpl.Builder(newObject);
        // and its modification component is that of what it captured, as 'hold.d.§m ≡ 0:d.§m' after a field
        // assignment: a method of the anonymous object that modifies the captured object modifies it
        VirtualFields vfAnonymous = virtualFieldComputer.compute(anonymous.asParameterizedType(), false).virtualFields();
        FieldReference objectM = vfAnonymous == null || vfAnonymous.mutable() == null ? null
                : runtime.newFieldReference(vfAnonymous.mutable(), runtime.newVariableExpression(newObject),
                vfAnonymous.mutable().type());
        for (Variable v : captured) {
            builder.add(newObject, LinkNatureImpl.CONTAINS_AS_FIELD, v);
            if (objectM == null) continue;
            VirtualFields vf = virtualFieldComputer.compute(v.parameterizedType(), false).virtualFields();
            if (vf == null || vf.mutable() == null) continue;
            if (CAPTURED_ARRAY_READ && arrayOnlyRead(anonymous, v)) continue;
            FieldReference capturedM = runtime.newFieldReference(vf.mutable(), runtime.newVariableExpression(v),
                    vf.mutable().type());
            builder.add(objectM, LinkNatureImpl.makeIdenticalTo(null), capturedM);
        }
        return new Result(builder.build(), LinkedVariablesImpl.EMPTY);
    }

    /*
     CodeLaser/maddi-mod#285: an iterator over an array, 'new Iterator<Integer>() { int i; next() { return elements[i++]; } }',
     modifies its own counter only, and with the array's '§m' in the new object each 'next()' modified the array. So not when
     the anonymous class does nothing with the array but read its length and its elements, and those are immutable all
     the way down: the user of an iterator over a T[] may modify the elements it returns. On by default
     since 2026-12-27, opt-out NOCAPTUREDARRAYREAD. Settable for tests.
     */
    static boolean CAPTURED_ARRAY_READ = !Gate.isSet("NOCAPTUREDARRAYREAD");

    private static boolean arrayOnlyRead(TypeInfo anonymous, Variable array) {
        if (array.parameterizedType().arrays() == 0) return false;
        ParameterizedType element = array.parameterizedType().copyWithOneFewerArrays();
        if (!element.isPrimitiveExcludingVoid()
            && !new AnalysisHelper().typeImmutable(element).isImmutable()) return false;
        boolean[] otherUse = {false};
        java.util.function.Predicate<Element> uses = new java.util.function.Predicate<>() {
            @Override
            public boolean test(Element e) {
                if (otherUse[0]) return false;
                if (e instanceof Assignment a && a.variableTarget() instanceof DependentVariable dv
                    && array.equals(dv.arrayVariable())) {
                    otherUse[0] = true;
                } else if (e instanceof ArrayLength al && isArray(al.scope())) {
                    return false;
                } else if (e instanceof VariableExpression ve) {
                    if (ve.variable() instanceof DependentVariable dv && isArray(dv.arrayExpression())) {
                        dv.indexExpression().visit(this);
                        return false;
                    }
                    if (isArray(ve)) otherUse[0] = true;
                }
                return !otherUse[0];
            }

            private boolean isArray(Expression e) {
                return e instanceof VariableExpression ve && array.equals(ve.variable());
            }
        };
        anonymous.recursiveSubTypeStream().forEach(t -> {
            t.constructorAndMethodStream().filter(mi -> mi.methodBody() != null)
                    .forEach(mi -> mi.methodBody().visit(uses));
            t.fields().stream().filter(f -> f.initializer() != null && !f.initializer().isEmpty())
                    .forEach(f -> f.initializer().visit(uses));
        });
        return !otherUse[0];
    }

    /*
     CodeLaser/maddi-mod#317: 'new It<String>() { final List<String> els = l; ... }', l a field of the enclosing object.
     The methods of the anonymous class that use 'this.l' itself say so in their summaries; those that go through 'els'
     speak of a field of the anonymous object, and nothing tied that object to 'this.l'. Only when the initializer's value
     is the field: 'it = list.iterator()' does not hold the list, and with the list's '§m' in the new object each 'it.next()'
     would modify it. On unless NOINITIALIZERCAPTURE is set; INITIALIZERCAPTURE=all takes every field that the initializer
     reads, for measurement. Settable for tests.
     */
    static boolean INITIALIZER_CAPTURE = !Gate.isSet("NOINITIALIZERCAPTURE");
    private static final boolean INITIALIZER_CAPTURE_ALL = Gate.isSet("INITIALIZERCAPTURE") && "all".equals(Gate.get("INITIALIZERCAPTURE"));

    private void collectEnclosingFields(Expression initializer, TypeInfo t, TypeInfo anonymous, Set<Variable> captured) {
        if (INITIALIZER_CAPTURE_ALL) {
            initializer.visit(e -> {
                if (e instanceof VariableExpression ve && isEnclosingField(ve.variable(), t, anonymous)) {
                    captured.add(ve.variable());
                }
                return true;
            });
            return;
        }
        switch (initializer) {
            case EnclosedExpression ee -> collectEnclosingFields(ee.inner(), t, anonymous, captured);
            case Cast c -> collectEnclosingFields(c.expression(), t, anonymous, captured);
            case InlineConditional ic -> {
                collectEnclosingFields(ic.ifTrue(), t, anonymous, captured);
                collectEnclosingFields(ic.ifFalse(), t, anonymous, captured);
            }
            case VariableExpression ve when isEnclosingField(ve.variable(), t, anonymous) -> captured.add(ve.variable());
            default -> {
            }
        }
    }

    // 'l', 'holder.l': a field of the object that runs the current method, inherited ones included. A field that the
    // anonymous class inherits itself hides the enclosing object's, unless the latter is written 'R.this.l'
    private boolean isEnclosingField(Variable v, TypeInfo t, TypeInfo anonymous) {
        if (!(v instanceof FieldReference fr) || fr.fieldInfo().isStatic()) return false;
        Variable scope = fr.scopeVariable();
        while (scope instanceof FieldReference up) scope = up.scopeVariable();
        return scope instanceof This th && isSuperOrSame(currentMethod.typeInfo(), th.typeInfo())
               && (th.explicitlyWriteType() != null
                   || !isSuperOrSame(t, th.typeInfo()) && !isSuperOrSame(anonymous, th.typeInfo()));
    }

    private static boolean isSuperOrSame(TypeInfo typeInfo, TypeInfo superType) {
        return typeInfo == superType || typeInfo.superTypesExcludingJavaLangObject().contains(superType);
    }

    // CodeLaser/maddi-mod#43: the anonymous object as an object (a fresh one, holding what it captured); gate for A/B

    /*
    new Inner(...) of a non-static inner class, with the implicit outer instance E.this: the new object holds E.this,
    and those of its methods that modify E.this modify the creating object. Link the two modification components,
    passing exactly those methods: newObject.§m ☷{P} this.§m, P = the methods of Inner whose summaries modify E.this,
    plus every method they override (so a call through the declared type, IntIter.remove, matches Iter.remove).
    This is the shape of the JDK's Iterable.iterator() @Independent(hc = true, except = "remove"), computed instead of
    declared: an iterator's next() moves its own cursor, its remove() removes from the collection (EC work list O4:
    Mutable<P>Collection.removeIf through booleanIterator()). P empty: no link, the object stays independent of
    E.this (the book's ImmutableArray.IteratorImpl, §080). Qualified 'outer.new Inner()' and anonymous classes are
    not covered here.
     */
    private Result linkInnerClassToOuterInstance(ConstructorCall cc, Result created) {
        TypeInfo inner = cc.constructor().typeInfo();
        if (!inner.isInnerClass() || currentMethod.isStatic() || created.links() == null
            || created.links().primary() == null) {
            return created;
        }
        TypeInfo outer = inner.compilationUnitOrEnclosingType().getRight();
        if (currentMethod.typeInfo() != outer) return created;
        Set<MethodInfo> pass = new HashSet<>();
        for (MethodInfo methodInfo : inner.methods()) {
            if (methodInfo.isStatic() || methodInfo.isAbstract()) continue;
            MethodLinkedVariables mlv = linkComputer.recurseMethod(methodInfo);
            if (mlv == null) continue;
            boolean modifiesOuter = mlv.modified().stream()
                    .map(Util::primary)
                    .anyMatch(v -> v instanceof This thisVar && thisVar.typeInfo() == outer);
            if (modifiesOuter) {
                pass.add(methodInfo);
                pass.addAll(methodInfo.overrides());
            }
        }
        if (pass.isEmpty()) return created;
        VirtualFields vfInner = virtualFieldComputer.compute(inner.asParameterizedType(), false).virtualFields();
        VirtualFields vfOuter = virtualFieldComputer.compute(outer.asParameterizedType(), false).virtualFields();
        if (vfInner == null || vfOuter == null || vfInner.mutable() == null || vfOuter.mutable() == null) {
            return created;
        }
        Variable newObject = created.links().primary();
        FieldReference objectM = runtime.newFieldReference(vfInner.mutable(), runtime.newVariableExpression(newObject),
                vfInner.mutable().type());
        FieldReference thisM = runtime.newFieldReference(vfOuter.mutable());
        Links links = new LinksImpl.Builder(created.links())
                .add(objectM, LinkNatureImpl.makeIdenticalTo(pass), thisM)
                .build();
        return created.with(links);
    }

    // last-write-wins for the element-internal call-site argument links; same monitor discipline as
    // TolerantWrite (PropertyValueMapImpl's own methods synchronize on the map)
    static void writeArgumentLinks(PropertyValueMap analysis,
                                           LinkComputer.ListOfLinks list) {
        writeArgumentLinks(analysis, LinkComputerImpl.LINKED_VARIABLES_ARGUMENTS, list);
    }

    /*
     CodeLaser/maddi-mod#285, opt-in gate ARGUMENTLINKSUNRECORDED: whether there is a value already only decides between
     'set' and 'overwrite', it is no input of the computation. Asked through haveAnalyzedValueFor, the link cache (#76)
     recorded it as a read; when the list differed from that of the pass before, the recording had 'read a slot, then
     written another value', and was not kept: the next pass computed the method again whatever its inputs. As for the
     causes, see LinkComputerImpl.CausesSnapshot.
     */
    static boolean ARGUMENT_LINKS_UNRECORDED = Gate.isSet("ARGUMENTLINKSUNRECORDED"); // settable for tests

    static void writeArgumentLinks(PropertyValueMap analysis, io.codelaser.maddi.cst.api.analysis.Property property,
                                   LinkComputer.ListOfLinks list) {
        synchronized (analysis) {
            boolean present = ARGUMENT_LINKS_UNRECORDED && analysis instanceof AnalysisAccessRecorder.Owner owner
                    ? owner.peek(property) != null : analysis.haveAnalyzedValueFor(property);
            if (present) {
                analysis.overwrite(property, list);
            } else {
                analysis.set(property, list);
            }
        }
    }

    // Capture a lambda 'x -> …' as a functional-interface value: wrap its body's summary (links + modified) in a
    // FunctionalInterfaceVariable. doesNotBelongToLambda filters out what is internal to the lambda (its own
    // parameters, the void SAM's return variable, its 'this') so only external captures leak. See manual §7.1.
    private @NotNull Result lambda(VariableData vd, Lambda lambda) {
        MethodLinkedVariables mlv = linkComputer.recurseMethod(lambda.methodInfo());
        ParameterizedType concreteObjectType = lambda.concreteReturnType();
        MethodLinkedVariables mlvTranslated;
        if (mlv.virtual()) {
            VirtualFieldComputer.VfTm vfTm = virtualFieldComputer.compute(concreteObjectType, true);
            mlvTranslated = vfTm.formalToConcrete() == null ? mlv : mlv.translate(vfTm.formalToConcrete());
        } else {
            mlvTranslated = mlv;
        }
        Set<Variable> modifiedInLambda = mlv.modified().stream()
                .filter(v -> doesNotBelongToLambda(v, lambda.methodInfo()))
                .collect(Collectors.toUnmodifiableSet());
        Set<Variable> deepOnlyInLambda = deepOnlyAmong(mlv, modifiedInLambda);

        int i = 0;
        Map<Variable, Links> map = new HashMap<>();
        for (Links paramLinks : mlvTranslated.ofParameters()) {
            map.put(lambda.methodInfo().parameters().get(i), paramLinks);
            ++i;
        }
        // use the filtered modified set (external captures only), not the raw one: the raw set also contains
        // variables internal to the lambda (its parameters, the SAM's own markers such as 'accept'), which must
        // not leak into the caller's modified set when the functional interface is applied (e.g. via forEach).
        // Mirrors anonymousClassAsLambda. See TestStreamForEachSpec.
        Result wrapped = new Result(mlvTranslated.ofReturnValue(), new LinkedVariablesImpl(map))
                .addModified(modifiedInLambda, deepOnlyInLambda, own());

        FunctionalInterfaceVariable fiv = new FunctionalInterfaceVariable(
                runtime,
                variableCounter.getAndIncrement(),
                lambda.concreteFunctionalType(),
                wrapped);
        Links iterable = iterableObject(lambda.concreteFunctionalType(), mlvTranslated.ofReturnValue(),
                v -> doesNotBelongToLambda(v, lambda.methodInfo()), lambda.methodInfo(), vd);
        Links links = iterable != null ? iterable : new LinksImpl.Builder(fiv).build();
        return new Result(links, LinkedVariablesImpl.EMPTY).addModified(modifiedInLambda, deepOnlyInLambda, own());
    }

    /*
     #218 plan (a), CodeLaser/maddi-mod#43: 'Consumer<Box> c = bx -> bx.add("x"); c.accept(b)'. The call of a standard
     SAM takes the SAM's generic contract, which marks the argument b, at its top level: 'a' in 'b.lines' ('b = new
     Box(a)') stayed unmodified. When the receiver is linked to a known lambda (or is one), the lambda's own summary
     says what it modifies in its parameters ('bx.lines'); translated onto the arguments ('b.lines'), it adds that.
     searchAndExpand (LinkAppliedFunctionalInterface) does the same for a custom functional interface. Only what lies
     below a parameter: the parameter itself is the contract's. Gate NOAPPLIEDLAMBDA.
     */
    private static final boolean NO_APPLIED_LAMBDA = Gate.isSet("NOAPPLIEDLAMBDA");
    private static final boolean NO_SAM_CHAIN_MARKS = Gate.isSet("NOSAMCHAINMARKS");

    private Result appliedLambdaParameters(Result r, MethodCall mc, Result object, List<Result> params) {
        if (NO_APPLIED_LAMBDA || params.isEmpty() || !FunctionTypes.isSAMOfStandardFunctionalInterface(mc.methodInfo())) {
            return r;
        }
        FunctionalInterfaceVariable fiv = null;
        if (object.links().primary() instanceof FunctionalInterfaceVariable f) {
            fiv = f;
        } else {
            for (Link l : object.links()) {
                if (l.to() instanceof FunctionalInterfaceVariable f && l.linkNature().isAssignedFrom()) {
                    if (fiv != null && fiv != f) return r; // more than one candidate: the contract only
                    fiv = f;
                }
            }
        }
        if (fiv == null) return r;
        MethodInfo lambdaMethod = null;
        if (fiv.result().links().primary() instanceof ReturnVariable rv) lambdaMethod = rv.methodInfo();
        for (Variable key : fiv.result().extra().map().keySet()) {
            if (key instanceof ParameterInfo pi) lambdaMethod = pi.methodInfo();
        }
        if (lambdaMethod == null || lambdaMethod.parameters().size() != params.size()) return r;
        MethodLinkedVariables mlv = linkComputer.recurseMethod(lambdaMethod);
        if (mlv == null) return r;
        TranslationMap.Builder tmb = runtime.newTranslationMapBuilder();
        for (int i = 0; i < params.size(); i++) {
            Variable arg = params.get(i).links().primary();
            // a constructor temporary ('c.accept(new Box(a))', '$__c0') is allowed: its fields carry the links
            if (arg == null || arg instanceof LinkVariable && !(arg instanceof IntermediateVariable)) return r;
            tmb.put(lambdaMethod.parameters().get(i), arg);
        }
        TranslationMap tm = tmb.build();
        Set<Variable> below = new HashSet<>();
        Set<Variable> deep = new HashSet<>();
        Set<Variable> deepInLambda = deepOnlyAmong(mlv, mlv.modified());
        for (Variable v : mlv.modified()) {
            if (v instanceof ParameterInfo || !(Util.primary(v) instanceof ParameterInfo pi)
                || pi.methodInfo() != lambdaMethod) continue;
            Variable t = tm.translateVariableRecursively(v);
            below.add(t);
            if (deepInLambda.contains(v)) deep.add(t);
        }
        if (below.isEmpty()) return r;
        return r.addModified(below, deep, mc.methodInfo());
    }

    private boolean doesNotBelongToLambda(Variable v, MethodInfo methodInfo) {
        Variable base = Util.primary(v);
        if (base instanceof ParameterInfo pi && pi.methodInfo() == methodInfo) {
            return false;
        }
        // the lambda's own return variable is internal (present even for a void SAM such as Consumer.accept);
        // it must not leak into the caller's modified set. See TestStreamForEachSpec.
        if (base instanceof ReturnVariable rv && rv.methodInfo() == methodInfo) {
            return false;
        }
        if (base instanceof FieldReference fr
            && fr.scopeVariable() instanceof This thisVar
            && thisVar.typeInfo() == methodInfo.typeInfo()) {
            return false;
        }
        if (base instanceof This thisVar && thisVar.typeInfo() == methodInfo.typeInfo()) {
            return false;
        }
        return true;
    }

    private Result anonymousClass(VariableData variableData, Stage stage, ConstructorCall cc) {
        TypeInfo anonymousTypeInfo = cc.anonymousClass();
        MethodInfo sami = anonymousTypeImplementsFunctionalInterface(anonymousTypeInfo);
        // an Iterable is an object with elements, not its iterator
        if (sami != null && !(ITERATOR_CONTENT && isIterable(cc.parameterizedType()))) {
            return anonymousClassAsLambda(cc, sami);
        }
        return anonymousClassAsClass(anonymousTypeInfo, cc, variableData);
    }

    // the modifications its methods make, and a fresh object holding what it captured (linkAnonymousClassToCaptured)
    private Result anonymousClassAsClass(TypeInfo anonymousTypeInfo, ConstructorCall cc, VariableData variableData) {
        Result result = linkAnonymousClassToCaptured(cc, variableData);
        for (MethodInfo methodInfo : anonymousTypeInfo.constructorsAndMethods()) {
            MethodLinkedVariables mlv = linkComputer.recurseMethod(methodInfo);
            Set<Variable> modifiedInMethod = mlv.modified().stream()
                    .filter(v -> doesNotBelongToLambda(v, methodInfo))
                    .collect(Collectors.toUnmodifiableSet());
            // per method, so that a variable one method modifies structurally stays structural
            result.addModified(modifiedInMethod, deepOnlyAmong(mlv, modifiedInMethod), own());
            if (methodInfo.parameters().isEmpty() && "iterator".equals(methodInfo.name())) {
                result = result.with(withIteratorContent(result.links(), cc.parameterizedType(), mlv.ofReturnValue(),
                        v -> doesNotBelongToLambda(v, methodInfo), anonymousTypeInfo));
                result = result.with(withLocalOfOurs(result.links(), cc.parameterizedType(), methodInfo, variableData));
            }
        }
        return result;
    }

    private Result anonymousClassAsLambda(ConstructorCall cc, MethodInfo sami) {
        MethodLinkedVariables mlv = linkComputer.recurseMethod(sami);
        MethodLinkedVariables mlvTranslated;
        if (mlv.virtual()) {
            VirtualFieldComputer.VfTm vfTm = virtualFieldComputer.compute(cc.parameterizedType(), true);
            mlvTranslated = mlv.translate(vfTm.formalToConcrete());
        } else {
            mlvTranslated = mlv;
        }
        Set<Variable> modifiedInLambda = mlv.modified().stream()
                .filter(v -> doesNotBelongToLambda(v, sami))
                .collect(Collectors.toUnmodifiableSet());
        int i = 0;
        Map<Variable, Links> map = new HashMap<>();
        for (Links paramLinks : mlvTranslated.ofParameters()) {
            map.put(sami.parameters().get(i), paramLinks);
            ++i;
        }
        return new Result(mlvTranslated.ofReturnValue(), new LinkedVariablesImpl(map))
                .addModified(modifiedInLambda, deepOnlyAmong(mlv, modifiedInLambda), own());
    }

    private MethodInfo anonymousTypeImplementsFunctionalInterface(TypeInfo typeInfo) {
        if (!typeInfo.parentClass().isJavaLangObject()) return null;
        if (!typeInfo.interfacesImplemented().isEmpty()) {
            if (typeInfo.interfacesImplemented().size() > 1) return null;
            if (!typeInfo.interfacesImplemented().getFirst().isFunctionalInterface()) return null;
        }
        List<MethodInfo> methods = typeInfo.methods();
        if (methods.size() != 1) return null;
        return methods.getFirst();
    }

    /*
     the callee's code reaches its supertypes' fields through their 'this' ('fix() { p.set(2); }' in a subclass of the
     type declaring p: this{Base}.p): the same object, as LinkMethodCall's addThisHierarchyToObjectPrimaryToTmBuilder
     and MethodModification (#126) already take it. Left untranslated, MethodModification translated it itself, and
     dropped the result as unknown in the caller: 's.fix()' did not modify what 's.p' holds (CodeLaser/maddi-mod#150,
     the fixpoint's mkSub).
     */

    private static MethodLinkedVariables withoutCalleeThis(MethodLinkedVariables mlv, MethodInfo callee) {
        Set<TypeInfo> hierarchy = new HashSet<>(callee.typeInfo().superTypesExcludingJavaLangObject());
        hierarchy.add(callee.typeInfo());
        return MethodLinkedVariablesImpl.removeIf(mlv, v -> Util.primary(v) instanceof This t
                                                            && hierarchy.contains(t.typeInfo()));
    }

    private void putSuperThis(MethodCall mc, VariableTranslationMap tm, Variable objectPrimary) {
        for (TypeInfo superType : mc.methodInfo().typeInfo().superTypesExcludingJavaLangObject()) {
            tm.put(runtime.newThis(superType.asParameterizedType()), objectPrimary);
        }
    }

    /*
     As the scope of a field, a call whose result is one variable of the caller evaluates to that variable, as a getter
     evaluates to its field:
     an identity method ('Objects.requireNonNull(tail)' is 'tail'), or a method whose summary says its result is
     assigned from exactly one such variable ('getLazy()', which creates the field when it is null, is 'this.lazy').
     So 'requireNonNull(tail).next = node' stores into 'this.tail.next'. Kept as the call, the target was a field of
     the call's result, which no independence computation reads as the receiver's: the parameter came out independent
     (TestFieldAnalyzerFieldOfCallResult, TestCopyStoredInAnotherObjectsField; found by the dynamic check). The call's
     links and modifications stay as they are. Only as a field's scope, and never to a virtual field: a call evaluated
     everywhere turned 'd.get().append(x)' on an AtomicReference into a call on its hidden content, and the
     modification no longer reached what 'd' held (TestHolderIsNotElement.refFieldDeep).
     */
    private static final boolean NO_EXPRESSION_SCOPE_PART = Gate.isSet("NOEXPRSCOPEPART");

    private static boolean linksField(Links links, Variable primary, FieldInfo fieldInfo) {
        return links.stream().anyMatch(l -> l.from() instanceof FieldReference f && fieldInfo.equals(f.fieldInfo())
                                            && primary.equals(f.scopeVariable()));
    }

    /*
     CodeLaser/maddi-mod#278: 'finishS(t).toString()' left t unmodified. The inner call's argument has an entry of its
     own in the object's extra, 't.done ← $_ce0', what finishS did to it; the filter above took every such entry for
     an argument stored into the chained object (a builder's 'setVariable(1, t)', which links t to the new builder's
     'variables[1]'), and dropped t's modification. An argument is consumed when it links to another variable, or another
     entry links to it ('$__rv2.variables ∋ 0:t', the builder holding it); a link to a constant stores it nowhere.
     Gate NOCONSUMEDLINKED.
     */
    private static final boolean NO_CONSUMED_LINKED = Gate.isSet("NOCONSUMEDLINKED");

    private static Set<Variable> consumedIntoObject(Map<Variable, Links> extra) {
        Set<Variable> keys = extra.keySet().stream().map(Util::primary).filter(Objects::nonNull)
                .collect(Collectors.toUnmodifiableSet());
        if (NO_CONSUMED_LINKED) return keys;
        Set<Variable> consumed = new HashSet<>();
        Set<Variable> reached = new HashSet<>();
        for (Map.Entry<Variable, Links> e : extra.entrySet()) {
            Variable own = Util.primary(e.getKey());
            for (Link l : e.getValue()) {
                Variable to = Util.primary(l.to());
                if (to == null || to.equals(own) || to instanceof MarkerVariable mv && mv.isConstant()) continue;
                if (own != null) consumed.add(own); // it links to another variable: stored into it, or holding it
                reached.add(to);                    // and that variable is reached from it: '$__rv2.variables ∋ 0:t'
            }
        }
        consumed.addAll(reached);
        consumed.retainAll(keys);
        return consumed;
    }

    private Result callResultEvaluated(Result r, MethodCall mc) {
        if (!(r.getEvaluated() == null || r.getEvaluated() == mc)) return r;
        if (mc.methodInfo().isIdentity() && !mc.parameterExpressions().isEmpty()
            && mc.parameterExpressions().getFirst() instanceof VariableExpression arg) {
            return r.setEvaluated(arg);
        }
        Links links = r.links();
        if (links == null || links.primary() == null) return r;
        Variable primary = links.primary();
        // facts about the result's own parts ('pick.array ← 0:e' beside 'pick ← X.EMPTYR', a callee returning EMPTY
        // or 'new Reg(e)'; #246): the result is not just that variable, and the evaluation would drop them
        // (TestAlternativeResultFields.read2)
        if (links.stream().anyMatch(l -> !l.from().equals(primary)
                                                                  && Util.isPartOf(primary, l.from())
                                                                  && !Util.virtual(l.from()))) {
            return r;
        }
        List<Variable> sources = links.stream()
                .filter(l -> l.from().equals(primary) && l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM)
                .map(Link::to)
                .distinct()
                .toList();
        // with object creations tracked (as under reachability), 'getLazy()' is assigned from 'this.lazy' and from
        // 'oc:..', the 'new Props()' its lazy branch stores into that same field: one object, the field's. Such a
        // creation is dropped. Not a creation the callee returns otherwise ('c ? EMPTY : new Reg(e)': the result may be
        // the fresh Reg; TestAlternativeResultFields.read2).
        List<Variable> real = sources.stream().filter(v -> !(Util.primary(v) instanceof ObjectCreationVariable)).toList();
        List<Variable> assigned = real.size() == 1
                                  && real.getFirst() instanceof FieldReference field
                                  && sources.stream().allMatch(v -> v == field
                                                                    || storedInto(mc.methodInfo(), Util.primary(v), field))
                ? real : sources;
        if (assigned.size() != 1) return r;
        Variable to = assigned.getFirst();
        if (Util.primary(to) instanceof IntermediateVariable || to.simpleName().startsWith("$")
            || to instanceof FieldReference toField && toField.fieldInfo().name().startsWith("§")
            || !(to instanceof FieldReference || to instanceof LocalVariable || to instanceof ParameterInfo
                 || to instanceof This)) {
            return r;
        }
        return r.setEvaluated(runtime.newVariableExpression(to));
    }

    // the callee assigns this very creation ('oc:<position>') to the field: 'lazy = new Props()'
    private static boolean storedInto(MethodInfo callee, Variable created, FieldReference field) {
        // (the variable's methodInfo is the constructor; the position, looked up in the callee's own body, is the creation)
        if (!(created instanceof ObjectCreationVariable oc) || callee.methodBody() == null) return false;
        // 'oc:17-48', or as a call site tags it, 'oc:<call>|17-48' (LinkMethodCall)
        String name = oc.simpleName();
        if (!name.startsWith("oc:")) return false;
        String position = name.substring(name.lastIndexOf('|') + 1).replaceFirst("^oc:", "");
        boolean[] found = {false};
        callee.methodBody().visit(e -> {
            if (found[0]) return false;
            if (e instanceof Assignment a && a.variableTarget() instanceof FieldReference target
                && target.fieldInfo().equals(field.fieldInfo())
                && a.value() instanceof ConstructorCall cc && cc.source() != null
                && position.equals(cc.source().compact())) {
                found[0] = true;
            }
            return true;
        });
        return found[0];
    }

    private Result methodCall(VariableData variableData, Stage stage, MethodCall mc) {
        // recursion, translation
        Result object = visit(mc.object(), variableData, stage);
        Variable objectPrimary = object.links().primary();

        Value.FieldValue fv = mc.methodInfo().getSetField();
        if (fv.field() != null) {
            if (!fv.setter() && mc.parameterExpressions().isEmpty() && objectPrimary != null) {
                VariableExpression ve = runtime.newVariableExpression(
                        runtime.newFieldReference(fv.field(),
                                runtime.newVariableExpression(objectPrimary),
                                ApplyGetSetTranslation.fieldType(runtime, fv.field(),
                                        mc.object().parameterizedType(), mc.concreteReturnType())));
                Result getter = variableExpression(ve, variableData, stage);
                // a getter on a call result ('parent.getWrapper().getH()', inlined as '$__rv0.h'): keep what the
                // receiver evaluation knows, its links ('$__rv0 ≺ 0:parent') and its modifications. Dropped, a
                // modification through the field stopped at the result (CodeLaser/maddi-mod#80).
                if (!(mc.object() instanceof VariableExpression)) return getter.merge(object);
                return getter;
            }
        }

        MethodLinkedVariables mlv0 = calleeSummary(mc.methodInfo());
        if (mlv0 == null) return EMPTY; // cannot do anything at the moment, no data
        MethodLinkedVariables mlv = calleeConstants(mlv0.removeSomeValue(), mc);
        // translate conditionally wrt concrete type, evaluated object
        MethodLinkedVariables mlvTranslated2;
        if (FunctionTypes.isSAMOfStandardFunctionalInterface(mc.methodInfo())) {
            mlvTranslated2 = mlv; // no point doing anything
        } else if (objectPrimary != null) {
            This thisVar = runtime.newThis(mc.methodInfo().typeInfo().asParameterizedType());
            // the callee's 'this', of its own type and of each supertype, becomes the object, in ONE pass:
            // LinkMethodCall used to map the hierarchy a second time, and when the object is a field of the
            // caller's own type ('first.self()' in S, the object 'this.first'), it rewrote the caller's 'this'
            // inside it: 'this.first.first' (fernflower's Statement.getBasichead, 2c).
            VariableTranslationMap tm = new VariableTranslationMap(runtime);
            if (!thisVar.equals(objectPrimary)) tm.put(thisVar, objectPrimary);
            LinkMethodCall.addThisHierarchy(runtime, mc.methodInfo(), tm, objectPrimary);
            putSuperThis(mc, tm, objectPrimary);
            MethodLinkedVariables mlvTranslated1 = tm.isEmpty() ? mlv : mlv.translate(tm);
            if (!currentMethod.typeInfo().isEqualToOrInnerClassOf(mc.methodInfo().typeInfo())) {
                ParameterizedType concreteObjectType = objectPrimary.parameterizedType();
                if (mlvTranslated1.virtual()) {
                    VirtualFieldComputer.VfTm vfTm = virtualFieldComputer.compute(concreteObjectType, true);
                    TranslationMap tm2;
                    if (!mc.methodInfo().typeParameters().isEmpty() && vfTm.formalToConcrete() != null) {
                        // when the return type parameter agrees with the input type parameter, also translate that one!
                        // TP#0 in Optional->Map.Entry.XY[], but U (method TP in .map(...)) needs translating too:
                        // map.§u ⊆ 0:mapper must become map.§xys ⊆ ...
                        tm2 = new VirtualFieldTranslationMapForMethodParameters(virtualFieldComputer, javaInspector().runtime())
                                .go(vfTm.formalToConcrete(), mc);
                    } else {
                        tm2 = vfTm.formalToConcrete();
                    }
                    mlvTranslated2 = tm2 == null ? mlvTranslated1 : mlvTranslated1.translate(tm2);
                } else {
                    mlvTranslated2 = mlvTranslated1;
                }
            } else {
                // no transformation needed
                mlvTranslated2 = mlvTranslated1;
            }
        } else {
            // an instance method on an object without a primary (the result of a call whose summary returns nothing,
            // 'newBuilder().context(c)'): what the callee says of its own 'this', or of a supertype's ('super'),
            // concerns that unknown object. Left in, the callee's 'this' and 'super' reached the caller as its own:
            // a builder chain stored into the caller's 'super.context' (langchain4j's fireObservabilityEvent,
            // whose verdict then varied by run).
            if (!mc.methodInfo().isStatic()) mlv = withoutCalleeThis(mlv, mc.methodInfo());
            // static method, without object; but there may be method type parameters involved
            TranslationMap vfTm = new VirtualFieldTranslationMapForMethodParameters(virtualFieldComputer, runtime)
                    .staticCall(mc);
            mlvTranslated2 = mlv.translate(vfTm);
        }

        // NOTE translation with respect to parameters happens in LMC.methodCall()
        List<Result> params = mc.parameterExpressions().stream()
                .map(e -> visit(e, variableData, stage))
                .toList();
        if (linkComputerOptions.trackObjectCreations() && !params.isEmpty()) {
            List<Links> links = params.stream().map(ExpressionVisitor::argumentLinks).toList();
            LinkComputer.ListOfLinks list = new LinkComputerImpl.ListOfLinksImpl(links);
            // LAST-WRITE-WINS, not TolerantWrite: see the constructor-call twin above
            writeArgumentLinks(mc.analysis(), list);
        }

        // handle all matters 'linking'

        Result r = new LinkMethodCall(javaInspector, runtime, linkComputerOptions, virtualFieldComputer, variableCounter,
                currentMethod, variableData, stage)
                .methodCall(mc.methodInfo(), mc.concreteReturnType(), object, params, mlvTranslated2, mc.source());
        sourceMethodComputer.resultOfCall(r.links());
        sourceMethodComputer.storedByCallee(mlvTranslated2, params);
        // the callee's summary says its result is a field of its receiver, or of an object reachable from it
        // ('getWrapper ≺ this.parent' when it walks a parent chain): genuine containment, which the containment
        // filter must keep for the local holding the result, as it does for a pattern binding. Unlike an accessor
        // copy ('o ← 0:r.object', TestCast), the callee itself asserted it. Dropped, 'parent.getWrapper().x = 1'
        // did not reach 'parent' (fernflower ClassNode.getWrapper, CodeLaser/maddi-mod#80)
        if (r.links().primary() != null) {
            for (Link link : r.links().linkSet()) {
                if (link.linkNature() == LinkNatureImpl.IS_FIELD_OF && link.from().equals(r.links().primary())) {
                    sourceMethodComputer.followGraph.graph().markPatternBinding(link.to(), link.from());
                }
            }
        }
        MethodModification.Modified modified = new MethodModification(runtime, variableData, stage, mc, currentMethod,
                sourceMethodComputer::recordModifiedThroughPassedFunction,
                implementation -> linkComputer.recordSummaryConsumption(currentMethod, implementation),
                sourceMethodComputer::recordReceiverOfHintedBelow)
                .go(objectPrimary, params, mlvTranslated2);
        // own-field slot assignments propagate transitively: the callee summary's assigned faces were
        // rehomed this->objectPrimary above, so a face that still sits on a recursively-this scope chain
        // is an own field of THIS method's receiver ('inc()' -> this.i, 'd.incJ()' -> this.d.j). Faces
        // rehomed onto a parameter or local are not own fields and are dropped.
        if (objectPrimary != null && !FunctionTypes.isSAMOfStandardFunctionalInterface(mc.methodInfo())) {
            for (Variable av : mlvTranslated2.assigned()) {
                if (av instanceof FieldReference fr && fr.scopeIsRecursivelyThis()) {
                    sourceMethodComputer.assignedInCallees.add(av);
                }
            }
        }
        Set<Variable> extraModified = params.stream().flatMap(p ->
                p.modified().keySet().stream()).collect(Collectors.toUnmodifiableSet());
        // Carry the object sub-expression's own modifications forward through the chain. Without this, a terminal
        // call drops side effects accumulated earlier in the same expression: 'list.stream().peek(target::add).toList()'
        // would lose peek's modification of target (a bare non-terminal 'peek(...)' keeps it). Propagate only
        // genuine, caller-visible side effects: (1) skip synthetic intermediates ('$_ce', '$_fi'/'$_afi' markers,
        // all LinkVariable); (2) skip any variable that is consumed into the chained object, i.e. one that carries its
        // own outgoing links in the object's graph (an 'extra' primary) — an argument stored into a builder
        // ('setVariable(1,t)') is over-approximated as modified upstream, but that flows into the builder and must not
        // surface as a fresh modification here (see TestStaticValuesRecord builder chains). A pure side-channel
        // capture like peek's target only appears as a link partner, never as an owning primary. See
        // TestStreamForEachSpec.
        // #218 plan (a), #43: 'task(a).run()', task returning a lambda that modifies what it captured ('b.lines', b
        // holding a). The object is a function: what it consumed, it captured, and calling its SAM runs exactly what
        // the inner call's marks describe. 'Runnable r = task(a); r.run()' kept a's mark; the chain dropped it. No
        // builder rule for the SAM of a standard functional interface. Gate NOSAMCHAINMARKS.
        Set<Variable> consumedIntoObject = !NO_SAM_CHAIN_MARKS
                                           && FunctionTypes.isSAMOfStandardFunctionalInterface(mc.methodInfo())
                ? Set.of()
                : consumedIntoObject(object.extra().map());
        Set<Variable> objectModified = object.modified().keySet().stream()
                .filter(v -> !(Util.primary(v) instanceof LinkVariable))
                .filter(v -> {
                    Variable p = Util.primary(v); // 'f()[i]' is its own primary (#197); null is defensive only
                    return p == null || !consumedIntoObject.contains(p);
                })
                .collect(Collectors.toUnmodifiableSet());
        Set<Variable> elementOwners = ownersOfModifiedElement(objectPrimary, object.links(), modified.all(), variableData, stage);
        // CodeLaser/maddi-mod#114: 'm.computeIfAbsent(k, ..).add(e)'. computeIfAbsent modifies its receiver m
        // structurally, but m has links of its own in the object's result, so the filter above, meant for arguments
        // consumed into a builder, drops it; add's modification then reaches m only through its element (∋), deep.
        // The receiver of the inner call is no consumed argument: carry its structural modification forward.
        Set<Variable> innerReceiver = innerReceiverModified(mc, object, objectModified);
        Set<Variable> lazyStageElements = MethodModification.lazyStageModifiedLambdaParameters(mc);
        if (!lazyStageElements.isEmpty()) r = withElementLinks(r, objectPrimary, lazyStageElements);
        // #159: an owner of the modified elements is modified in its hidden content; a scope of it whose declared type
        // holds the elements accessibly ('this' of 'this.lvs' in 'lvs.stream().findFirst().ifPresent(..)'),
        // structurally (MethodModification.structuralHolders)
        Set<Variable> ownerHolders = new HashSet<>();
        List<ParameterizedType> elementTypes = objectPrimary == null || !modified.deepOnly().contains(objectPrimary)
                ? List.of() : MethodModification.handedElementTypes(objectPrimary);
        if (!elementTypes.isEmpty()) {
            Set<Variable> owners = new HashSet<>(elementOwners);
            // a call chain's temporaries ('lvs.stream().findFirst().ifPresent(..)'): '$rv1.§$ ∈ $rv0.§$s', and in the
            // object's extras '$rv0.§$s ⊆ this.lvs.§$s'; the real containers at the end of the element links
            owners.addAll(elementContainers(objectPrimary, object));
            for (Variable owner : owners) {
                ownerHolders.addAll(MethodModification.structuralHolders(owner, elementTypes));
            }
        }
        Set<Variable> elementSources = ELEMENT_FUNCTION_SOURCE && objectPrimary != null
                                       && modified.all().contains(objectPrimary)
                                       && MethodModification.handsElementsToModifyingFunction(mc)
                ? sourcesOfElements(objectPrimary, object, variableData, stage) : Set.of();
        // #224: the receiver modified in its own fields only, when nothing else marked it before (Modified.slotOnly)
        Set<Variable> slotOnly = new HashSet<>();
        for (Variable v : modified.slotOnly()) {
            if (!r.modified().containsKey(v)) slotOnly.add(v);
        }
        if (!Util.NO_VARIABLE_CAUSES) {
            // #224: a mark the callee's verdict decides takes what that verdict rests on (Modified.verdictCauses)
            r.addModified(modified.notByVerdict(), modified.deepOnlyAmong(modified.notByVerdict()), mc.methodInfo());
            for (Map.Entry<Variable, Set<MethodInfo>> e : modified.verdictCauses().entrySet()) {
                Set<Variable> one = Set.of(e.getKey());
                Set<Variable> deep = modified.deepOnlyAmong(one);
                for (MethodInfo cause : e.getValue()) r.addModified(one, deep, cause);
            }
        } else {
            r.addModified(modified.all(), modified.deepOnly(), mc.methodInfo());
        }
        r = carried(r, extraModified, deepOnlyAmong(params, extraModified), params);
        r = appliedLambdaParameters(r, mc, object, params);
        r = carried(r, objectModified, object.deepOnlyAmong(objectModified), List.of(object));
        r = carried(r, innerReceiver, Set.of(), List.of(object));
        // #310: a mark that rests on what a function does deep in the elements has that function as its only cause
        Set<MethodInfo> lazyCauses = MethodModification.deepCauses(MethodModification.lazyStageElementFunctions(mc));
        for (MethodInfo cause : lazyCauses == null ? Set.of(mc.methodInfo()) : lazyCauses) {
            r.addModified(lazyStageElements, lazyStageElements, cause);
        }
        Set<MethodInfo> functionCauses = MethodModification.deepCauses(MethodModification.elementFunctions(mc));
        boolean byFunctionOnly = functionCauses != null && objectPrimary != null
                                 && !modified.notByVerdict().contains(objectPrimary)
                                 && functionCauses.equals(modified.verdictCauses().get(objectPrimary));
        for (MethodInfo cause : byFunctionOnly ? functionCauses : Set.of(mc.methodInfo())) {
            r.addModified(elementOwners, elementOwners, cause);
            r.addModified(elementSources, elementSources, cause);
            r.addModified(ownerHolders, Set.of(), cause);
        }
        return r
                // a mark the callee's own verdict does not decide is the calling method's (Modified.notByVerdict)
                .addModified(modified.notByVerdict(), modified.deepOnlyAmong(modified.notByVerdict()), currentMethod)
                .markSlotOnly(slotOnly.stream().filter(v -> !lazyStageElements.contains(v) && !elementOwners.contains(v)
                        && !ownerHolders.contains(v) && !extraModified.contains(v) && !objectModified.contains(v)
                        && !innerReceiver.contains(v)).collect(Collectors.toUnmodifiableSet()))
                .add(new WriteMethodCall(mc, object.links()))
                .addVariablesRepresentingConstant(params)
                .addVariablesRepresentingConstant(object)
                .addCasts(receiverCasts(object, params));
    }

    /*
     The casts in the receiver and in the arguments of a call are the statement's: '((List<Integer>) o).add(1)' casts
     o, as 'if (o instanceof List l)' does, and 'add((List) o)' too. The call's result was built anew and dropped
     them, so DOWNCAST_PARAMETER was null for the receiver form, and @Modified(downcastTo) never printed for it
     (analyzer TestDowncastTo).
     */

    private static Map<Variable, Set<TypeInfo>> receiverCasts(Result object, List<Result> params) {
        Map<Variable, Set<TypeInfo>> map = new HashMap<>();
        object.casts().forEach((v, set) -> map.computeIfAbsent(v, _ -> new HashSet<>()).addAll(set));
        for (Result p : params) {
            p.casts().forEach((v, set) -> map.computeIfAbsent(v, _ -> new HashSet<>()).addAll(set));
        }
        return map;
    }

    /*
     #159 (MethodModification.structuralHolders): the real variables whose hidden content holds the object's elements,
     following element links ('∈', '⊆', '~' between hidden contents) from the object through the call chain's
     temporaries, whose links the object's extras keep. Bounded.
     */
    private static Set<Variable> elementContainers(Variable objectPrimary, Result object) {
        Set<Variable> out = new HashSet<>();
        if (MethodModification.NO_ELEMENT_FUNCTION_REACH) return out;
        Map<Variable, Links> extra = object.extra().map();
        Deque<Links> todo = new ArrayDeque<>();
        Set<Variable> seen = new HashSet<>();
        if (object.links() != null) todo.add(object.links());
        while (!todo.isEmpty() && seen.size() < 16) {
            for (Link link : todo.poll()) {
                LinkNature ln = link.linkNature();
                if (ln != LinkNatureImpl.IS_ELEMENT_OF && ln != LinkNatureImpl.IS_SUBSET_OF
                    && ln != LinkNatureImpl.SHARES_ELEMENTS) continue;
                if (!Util.virtual(link.to()) || Util.isVirtualModification(link.to())) continue;
                Variable container = Util.firstRealVariable(link.to());
                if (container == null || container.equals(objectPrimary) || !seen.add(container)) continue;
                Links next = extra.get(container);
                if (container instanceof IntermediateVariable || container instanceof ReturnVariable) {
                    if (next != null) todo.add(next);
                } else {
                    out.add(container);
                }
            }
        }
        return out;
    }

    /*
     CodeLaser/maddi-mod#310: 'lists.stream().forEach(l -> l.clear())' marks the stream, whose elements are those of lists
     ('$__rv0.§$s ⊆ lists.§$s'): lists is modified in its hidden content too, deep-only. Of a stream in a local variable the
     links are in the variable data. Known false alarm: 'lists.stream().map(l -> new ArrayList<>(l)).forEach(l -> l.clear())', as
     map's result is linked to lists as if its elements were those of lists. The reachability pass has its own rule and does
     not need this. Settable for tests.
     */
    static boolean ELEMENT_FUNCTION_SOURCE = Gate.isSet("ELEMENTFUNCTIONSOURCE");

    private static Set<Variable> sourcesOfElements(Variable objectPrimary, Result object, VariableData variableData,
                                                   Stage stage) {
        Result from = object;
        if ((object.links() == null || object.links().isEmpty()) && variableData != null
            && variableData.isKnown(objectPrimary.fullyQualifiedName())) {
            VariableInfo vi = variableData.variableInfo(objectPrimary, stage);
            if (vi != null && vi.linkedVariables() != null) from = new Result(vi.linkedVariables(), object.extra());
        }
        return elementContainers(objectPrimary, from).stream().filter(v -> !v.isIgnoreModifications())
                .collect(Collectors.toUnmodifiableSet());
    }

    /*
     #115: the lambda parameters a lazy stream stage hands the receiver's elements to are those elements: 'stream.§$s ∋
     0:h'. Filter's function linking already says so; map's and anyMatch's do not. With the link, the parameter's
     modification reaches the stream's source through the ∋ completion.
     */
    private Result withElementLinks(Result r, Variable objectPrimary, Set<Variable> elements) {
        if (objectPrimary == null) return r;
        VirtualFields vf = virtualFieldComputer.compute(objectPrimary.parameterizedType(), false).virtualFields();
        FieldInfo hiddenContent = vf == null ? null : vf.hiddenContent();
        if (hiddenContent == null) return r;
        Variable hc = runtime.newFieldReference(hiddenContent, runtime.newVariableExpression(objectPrimary),
                hiddenContent.type());
        Links.Builder builder = new LinksImpl.Builder(objectPrimary);
        for (Variable element : elements) builder.add(hc, LinkNatureImpl.CONTAINS_AS_MEMBER, element);
        return r.merge(new Result(LinksImpl.EMPTY, new LinkedVariablesImpl(Map.of(objectPrimary, builder.build()))));
    }

    // the receiver variable of the call that is mc's object, and its scopes, as far as that call modified them structurally
    private static Set<Variable> innerReceiverModified(MethodCall mc, Result object, Set<Variable> alreadyCarried) {
        Expression o = mc.object();
        while (o instanceof EnclosedExpression ee) o = ee.inner();
        if (!(o instanceof MethodCall inner)) return Set.of();
        Expression io = inner.object();
        while (io instanceof EnclosedExpression ee) io = ee.inner();
        if (!(io instanceof VariableExpression ve)) return Set.of();
        return Util.variableAndScopes(ve.variable())
                .filter(v -> object.modified().containsKey(v) && !object.deepOnlyModified().contains(v)
                             && !alreadyCarried.contains(v))
                .collect(Collectors.toUnmodifiableSet());
    }

    /*
     CodeLaser/maddi-mod#127: the empty summary stands for a call back into the recursion only. RECURSIVE_METHOD on the
     current method alone (7c2a827e: a lambda calling its enclosing method) emptied EVERY call in a recursive body,
     library calls included: 'component.push(t)' in a recursive 'visit(t)' linked nothing. A callee that is not itself
     recursive cannot be in the current method's cycle, so it keeps its summary. There is no cycle identity, so a
     recursive callee of another cycle still gets the empty one.
     */
    /*
     #127: inside a recursive method, only callees WITHOUT a source body (library, JDK) keep their summary: those are
     what the issue is about (Deque.push, Map.put, List.getFirst), and they are cheap. Keeping the summaries of source
     callees too (gate RECURSIONSOURCESUMMARIES) pushed Guava from 0 to 18+ and Fernflower from 5 to 12 methods over
     the work ceiling, and made a read-only Fernflower cycle (GenericType.appendCastName...) modifying.
     */
    static final boolean RECURSION_SOURCE_SUMMARIES = System.getenv("RECURSIONSOURCESUMMARIES") != null;

    /*
     #127: an abstract method of the sources has no body either. Its summary is the shallow one, as cheap as a
     library method's, and it carries what its implementations do (their verdicts' union). fernflower's recursive
     collector 'Exprent.getAllExprents(boolean, List)' calls the abstract 'getAllExprents(List)', which every
     subclass implements by adding its subexpressions: with the empty summary the list was independent of the
     expression, and so was what 'getAllExprents(true)' returns.
     */

    /*
     #127, case 1: a recursive walker reads its argument through a source callee with a body
     ('for (obj : stat.getExprentsOrSequentialObjects())' in fernflower's setVersionsToNull). With the empty summary
     what the callee returns is linked to nothing, so the walk's modifications of it do not reach the parameter.
     The bounded summary keeps the callee's return-value links only: no parameter links, no modified set. Those two
     are what made RECURSIONSOURCESUMMARIES costly and turned a read-only fernflower cycle modifying. The callee is
     not recursive itself (that case keeps the empty summary), so computing it cannot re-enter the cycle.
     On since 2026-11-18. Fernflower: contradicted 2a claims 26 -> 23 (cleanUpUnreachableBlocks,
     simplifyStackVarsStatement, lowClosures cleared; four more lose their deep contradiction), verdict run +11%.
     Guava: run +26%, TypeToken.isSubtypeOf over the work ceiling.
     */
    // diagnostics: one line per bounded summary handed out (size, caller, callee, return type, links)
    static final boolean RECURSION_RETURN_DUMP = System.getenv("RECURSIONRETURNDUMP") != null;

    /*
     The bound: a callee handing back more return links than this gets the empty summary, as before. Measured with
     RECURSIONRETURNDUMP (2026-11-18): fernflower's case-1 callees hand back 1 to 6 (getStats 1,
     getExprentsOrSequentialObjects 5, getMinContinueClosure 6); Guava's TreeMultiset.AvlNode helpers 33 to 86
     (rebalance, addLeftChild, addRightChild), and those took four recursive AvlNode methods over the work ceiling.
     */
    static final int RECURSION_RETURN_CAP = Integer.parseInt(Objects.requireNonNullElse(
            System.getenv("RECURSIONRETURNCAP"), "8"));

    /*
     EXPERIMENT (CodeLaser/maddi-mod#158), gate CALLCYCLEEMPTY (presence). The bounded summary rests on "the callee is
     not recursive itself, so computing it cannot re-enter the cycle". RECURSIVE_METHOD marks a method that calls
     itself; a callee that reaches the current method through other methods (mutual recursion) is not marked, and
     its summary does depend on the current method's. The cap then makes that dependence a switch: guava's
     TypeToken.canonicalizeWildcardsInType (calls itself) reads canonicalizeWildcardsInParameterizedType, which
     reaches it again through canonicalizeTypeArg. With 8 return links the callee is read in full and the group's
     summaries grow; grown, it has more than 8, is read as empty, and they shrink again: two states, alternating
     for good, and the analysis certified on whichever it stood on (the uncounted overwrite, LATESTWINSCOUNTS).
     With the gate, a callee in the current method's call cycle is a call back into the recursion: the empty summary.
     */
    static final boolean CALL_CYCLE_EMPTY = System.getenv("CALLCYCLEEMPTY") != null;

    private static MethodLinkedVariables returnLinksOnly(MethodInfo methodInfo, MethodLinkedVariables full) {
        Links ofReturn = full == null ? LinksImpl.EMPTY : full.ofReturnValue();
        int n = 0;
        for (Link ignored : ofReturn) n++;
        if (n > RECURSION_RETURN_CAP) ofReturn = LinksImpl.EMPTY;
        return new MethodLinkedVariablesImpl(ofReturn,
                methodInfo.parameters().stream().map(_ -> LinksImpl.EMPTY).toList(), Set.of());
    }

    private static boolean withoutBody(MethodInfo methodInfo) {
        return methodInfo.typeInfo().compilationUnit().externalLibrary()
               || methodInfo.isAbstract();
    }

    private static boolean recursive(MethodInfo methodInfo) {
        return methodInfo.analysis().getOrDefault(PropertyImpl.RECURSIVE_METHOD, ValueImpl.BoolImpl.FALSE).isTrue();
    }

    /*
     #127: a call from 'current' back into its recursion (as far as RECURSIVE_METHOD can tell). RECURSIVE_METHOD marks
     a method that calls itself, or an enclosing method called from its own lambda or local class (ComputeCallGraph.
     isRecursion), so one recursion lives inside one outermost method. Both methods recursive is not enough: two
     self-recursive methods are two recursions, and an undecided verdict of the callee marked nothing, the caller then
     read it as unmodified, and which of the two was linked first is thread timing in the parallel first pass
     (CodeLaser/maddi-mod#103: fernflower's identifySecondaryFunctions(Statement, VarProcessor) hands varProc to its
     Exprent overload, which modifies it; unmodified in 2 of 6 runs).
     */

    static boolean inRecursion(MethodInfo current, MethodInfo callee) {
        if (callee.equals(current)) return true;
        if (!recursive(current) || !recursive(callee)) return false;
        return outermost(current).equals(outermost(callee));
    }

    private static MethodInfo outermost(MethodInfo methodInfo) {
        MethodInfo m = methodInfo;
        MethodInfo enclosing;
        while ((enclosing = m.typeInfo().enclosingMethod()) != null) m = enclosing;
        return m;
    }

    // CodeLaser/maddi-mod#285, ExportCollapse.OBJECTS_ON_TRIP
    private MethodLinkedVariables calleeSummary(MethodInfo methodInfo) {
        MethodLinkedVariables mlv = recurseIntoLinkComputer(methodInfo);
        return sourceMethodComputer.calleesAtObjectLevel ? ExportCollapse.calleeAtObjectLevel(mlv) : mlv;
    }

    private MethodLinkedVariables recurseIntoLinkComputer(MethodInfo methodInfo) {
        if (methodInfo.equals(currentMethod)) {
            // #127: the call to itself links, in the second round, as the first round's summary says
            MethodLinkedVariables self = linkComputer.selfSummary(methodInfo);
            if (self != null) return self;
        }
        boolean returnLinksOnly = false;
        if (methodInfo.equals(currentMethod)
            || recursive(currentMethod) && (recursive(methodInfo)
                                            || CALL_CYCLE_EMPTY && linkComputer.sameCallCycle(currentMethod, methodInfo)
                                            || !RECURSION_SOURCE_SUMMARIES && !withoutBody(methodInfo)
                                               && !(returnLinksOnly = true))) {
            // direct recursion, lambda to enclosing method
            return new MethodLinkedVariablesImpl(LinksImpl.EMPTY,
                    methodInfo.parameters().stream().map(_ -> LinksImpl.EMPTY).toList(), Set.of());
        }
        // worklist edge discovery: currentMethod's links are being computed FROM methodInfo's summary
        linkComputer.recordSummaryConsumption(currentMethod, methodInfo);
        if (returnLinksOnly) {
            MethodLinkedVariables bounded = returnLinksOnly(methodInfo, summaryOf(methodInfo));
            if (RECURSION_RETURN_DUMP) {
                int n = 0;
                for (Link ignored : bounded.ofReturnValue()) n++;
                System.out.println("RRS " + n + '\t' + currentMethod.fullyQualifiedName() + '\t'
                                   + methodInfo.fullyQualifiedName() + '\t' + methodInfo.returnType().detailedString()
                                   + '\t' + bounded.ofReturnValue());
            }
            return bounded;
        }
        return summaryOf(methodInfo);
    }

    private MethodLinkedVariables summaryOf(MethodInfo methodInfo) {
        RecursionPrevention.How how = recursionPrevention.contains(methodInfo);
        return switch (how) {
            case GET -> methodInfo.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
            case SHALLOW -> linkComputer.doMethodShallowDoNotWrite(methodInfo);
            case LOCK -> {
                if (linkComputer.lockComputeDisabled()
                    && !methodInfo.isAbstract() // abstract -> shallow compute, no nested locks: getOrCreate is safe
                    && !methodInfo.analysis().haveAnalyzedValueFor(METHOD_LINKS)) {
                    // parallel first iteration: computing another element's links while holding its analysis
                    // monitor (getOrCreate) could deadlock across worker threads. recurseMethod computes
                    // WITHOUT the monitor and WRITES the result (the plain doMethod(MethodInfo) does not
                    // write — using it here recomputed whole chains per touch, an exponential cascade in a
                    // large call cycle; and a shallow fallback froze first-impression verdict losses on
                    // graph-missed edges). Two threads may duplicate a computation; the value is
                    // deterministic and the write TolerantWrite-guarded, so the loser's write is a no-op.
                    // Cycles terminate via the same-thread SHALLOW fallback of RecursionPrevention.
                    yield linkComputer.recurseMethod(methodInfo);
                }
                if (methodInfo.typeInfo().enclosingMethod() != null) {
                    // enclosed (lambda/anonymous-class) method: NOT an analysis-order element, so the
                    // doType SLOT never recomputes it — getOrCreate here froze the FIRST on-demand
                    // computation, in whatever context that toucher had. Arrival-order dependent: the
                    // λ-target residue of docs/design/eventual-info-hierarchy.md §"The seed-order round"
                    // (which caller's lambda carries the value-mediated edge varied per run).
                    // Recompute and let canonical retention decide — the slot rule (LinkComputerImpl.
                    // doType) extended to non-order methods; the stored value is yielded, so caller
                    // and store agree when retention keeps a richer existing value.
                    linkComputer.writeSummary(methodInfo, linkComputer.doMethod(methodInfo));
                    yield methodInfo.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
                }
                yield linkComputer.getOrCreateSummary(methodInfo);
            }
        };
    }

}
