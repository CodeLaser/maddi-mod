/*
 * maddi: a modification analyzer for duplication detection and immutability.
 * Copyright 2020-2026, CodeLaser BV, https://github.com/CodeLaser/maddi
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.codelaser.maddi.modification.analyzer.shadow;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.expression.BinaryOperator;
import io.codelaser.maddi.cst.api.expression.Cast;
import io.codelaser.maddi.cst.api.expression.ConstantExpression;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.EnclosedExpression;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.InlineConditional;
import io.codelaser.maddi.cst.api.expression.InstanceOf;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.MethodReference;
import io.codelaser.maddi.cst.api.expression.TypeExpression;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.ExplicitConstructorInvocation;
import io.codelaser.maddi.cst.api.statement.ExpressionAsStatement;
import io.codelaser.maddi.cst.api.statement.ForEachStatement;
import io.codelaser.maddi.cst.api.statement.LocalTypeDeclaration;
import io.codelaser.maddi.cst.api.statement.LocalVariableCreation;
import io.codelaser.maddi.cst.api.statement.ReturnStatement;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;

/**
 * {@code iterator().next()}, where {@code iterator()} makes a new iterator and {@code next()} only moves that iterator's
 * position: nothing is modified but an object that the call itself made (CodeLaser/maddi-mod#332).
 * <p>
 * Answers, reading the source: which methods and parameters must be modifying for a call to modify anything else? The
 * call's object is followed to where it is made, through calls, locals, parameters, and the fields of other new objects;
 * the called method's body is then read with what is known of that object. The object is new only when nobody else can
 * hold it: every other use of a variable on the way than calling a method on it, returning it, or putting it in a new
 * object, is a doubt. In doubt the called method itself is among the answers: its modification counts, as it does
 * without this rule.
 */
final class NewResult {

    interface Pass {
        boolean inOrder(MethodInfo method);

        /** all known implementations of, and overrides in the analysis order of, the method; null: not all have a body here */
        Set<MethodInfo> dispatch(MethodInfo method);

        Set<MethodInfo> overriding(MethodInfo method);

        /** the type of the receiver, or an override, says more about the call than the called method does */
        boolean decidedElsewhere(MethodInfo callee, Expression receiver, MethodInfo in);

        boolean cannotBeModified(ParameterizedType type);

        boolean followsReturnLink(Link link, MethodInfo outer);

        void modifiesObjectIn(MethodInfo called, FieldInfo staticField);
    }

    /** an element of the source, by identity */
    private record At(Element element) {
        @Override
        public boolean equals(Object o) {
            return o instanceof At(Element e) && e == element;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(element);
        }
    }

    /** the object made by the constructor call, evaluated in the frame: in one of the frames, when paths are merged */
    private static final class Made {
        final At by;
        final Joined<Frame> in = new Joined<>();
        final int depth;

        Made(At by, int depth) {
            this.by = by;
            this.depth = depth;
        }

        ConstructorCall call() {
            return (ConstructorCall) by.element;
        }

        TypeInfo type() {
            return call().anonymousClass() != null ? call().anonymousClass() : call().constructor().typeInfo();
        }
    }

    /**
     * The execution of a method: called from where, in which frames, on which new object; null for what is not known.
     * Up to EXACT_DEPTH there is one frame for every call path. Beyond it, all paths to the same call share a frame, and
     * all objects made by the same constructor call are one: each question is asked about all of them. That can only
     * find more to be modified, and it makes the number of frames finite: guava's iterator() implementations lead back
     * to each other through asList().iterator() and listIterator(int).
     */
    private static final class Frame {
        final MethodInfo method;
        final At site;
        final Joined<Frame> callers = new Joined<>();
        final Made self;
        final int depth;

        Frame(MethodInfo method, At site, Made self, int depth) {
            this.method = method;
            this.site = site;
            this.self = self;
            this.depth = depth;
        }
    }

    /** a set that tells those who read it about what is added later */
    private static final class Joined<T> {
        private final Set<T> members = new LinkedHashSet<>();
        private final List<Consumer<T>> readers = new ArrayList<>();

        void add(T t) {
            if (members.add(t)) List.copyOf(readers).forEach(r -> r.accept(t));
        }

        void forEach(Consumer<T> reader) {
            readers.add(reader);
            List.copyOf(members).forEach(reader);
        }
    }

    private record FrameKey(MethodInfo method, At site, Frame caller, Made self) {
    }

    private record MadeKey(At by, Frame in) {
    }

    private Frame frame(MethodInfo method, At site, Frame caller, Made self) {
        int depth = 1 + Math.max(caller == null ? 0 : caller.depth, self == null ? 0 : self.depth);
        boolean merge = depth > EXACT_DEPTH;
        Frame frame = frames.computeIfAbsent(new FrameKey(method, site, merge ? null : caller, self),
                _ -> new Frame(method, site, self, merge ? EXACT_DEPTH + 1 : depth));
        if (caller != null) frame.callers.add(caller);
        return frame;
    }

    private Made made(ConstructorCall by, Frame in) {
        boolean merge = in.depth > EXACT_DEPTH;
        At at = new At(by);
        Made made = mades.computeIfAbsent(new MadeKey(at, merge ? null : in), _ -> new Made(at, in.depth));
        made.in.add(in);
        return made;
    }

    private record Question(At expression, Frame frame, MethodInfo called) {
    }

    private static final int EXACT_DEPTH = System.getenv("NEWRESULTDEPTH") == null ? 6
            : Integer.parseInt(System.getenv("NEWRESULTDEPTH"));
    private static final int MAX_QUESTIONS = 20_000;

    private final Pass pass;

    NewResult(Pass pass) {
        this.pass = pass;
    }

    private static final class Doubt extends RuntimeException {
        Doubt() {
            super(null, null, false, false);
        }
    }

    // the state of one answer
    private MethodInfo asked;
    // NEWRESULTDEBUG: print every reason to doubt, instead of stopping at the first
    private static final boolean DEBUG = Gate.isSet("NEWRESULTDEBUG");
    private boolean doubted;
    private String question;
    private String at;
    private Set<Object> causes;
    private Map<FieldInfo, Set<MethodInfo>> statics;
    private TypeInfo asker;
    private Set<Question> seen;
    private Map<FrameKey, Frame> frames;
    private Map<MadeKey, Made> mades;
    private Deque<Runnable> todo;

    /**
     * @param in     the method in which the call is made
     * @param object the object of the call
     * @return the nodes that must be modified for the call to modify something that is not new; null when the called
     * method itself is one of them
     */
    Set<Object> causes(MethodInfo in, Expression object, MethodInfo called) {
        Expression e = strip(object);
        if (!(e instanceof MethodCall || e instanceof ConstructorCall
              || e instanceof VariableExpression ve && ve.variable() instanceof LocalVariable)) return null;
        asker = in.typeInfo();
        if (DEBUG) question = in.fullyQualifiedName();
        return answer(called, () -> resolve(e, frame(in, null, null, null), called, null));
    }

    /** the same for a method of an anonymous class, whenever it is called on the object made here */
    Set<Object> causesOfAnonymous(MethodInfo in, ConstructorCall creation, MethodInfo own) {
        asker = in.typeInfo();
        if (DEBUG) question = in.fullyQualifiedName();
        return answer(own, () -> resolve(creation, frame(in, null, null, null), own, null));
    }

    private Set<Object> answer(MethodInfo called, Runnable ask) {
        asked = called;
        doubted = false;
        statics = new LinkedHashMap<>();
        at = "";
        causes = new LinkedHashSet<>();
        seen = new HashSet<>();
        frames = new HashMap<>();
        mades = new HashMap<>();
        todo = new ArrayDeque<>();
        try {
            ask.run();
            while (!todo.isEmpty()) todo.removeFirst().run();
            if (doubted) return null;
            if (DEBUG) System.out.println("NEWRESULTANSWER " + question + " | " + asked + " | causes " + causes + " | constants " + statics);
            statics.forEach((field, methods) -> methods.forEach(m -> pass.modifiesObjectIn(m, field)));
            return causes;
        } catch (Doubt doubt) {
            return null;
        }
    }

    private void doubt(MethodInfo called) {
        if (DEBUG) System.out.println("NEWRESULTDOUBT " + question + " | " + asked + " | " + called + " | "
                                      + StackWalker.getInstance().walk(f -> f.skip(1).limit(1)
                .map(x -> x.getMethodName() + ":" + x.getLineNumber()).toList()) + " | " + at);
        if (called == asked) {
            if (!DEBUG) throw new Doubt();
            doubted = true;
        }
        causes.add(called);
    }

    /** 'called' is called on the object that the expression stands for; 'via' is the call that it is an argument of */
    private void resolve(Expression expression, Frame frame, MethodInfo called, Element via) {
        Expression e = strip(expression);
        if (!seen.add(new Question(new At(e), frame, called))) return;
        if (seen.size() > MAX_QUESTIONS) {
            if (DEBUG) System.out.println("NEWRESULTDOUBT " + question + " | " + asked + " | " + called
                                          + " | [limit questions] | " + at);
            throw new Doubt();
        }
        todo.addLast(() -> resolveNow(e, frame, called, via));
    }

    private void resolveNow(Expression e, Frame frame, MethodInfo called, Element via) {
        if (DEBUG) at = (frame.method == null ? "" : frame.method.fullyQualifiedName()) + " : " + e;
        switch (e) {
            case ConstantExpression<?> _ -> {
            }
            case InlineConditional c -> {
                resolve(c.ifTrue(), frame, called, via);
                resolve(c.ifFalse(), frame, called, via);
            }
            case VariableExpression ve -> variable(ve.variable(), frame, called, via);
            case MethodCall mc -> result(mc, frame, called);
            case ConstructorCall cc when cc.anonymousClass() != null
                                         || cc.constructor() != null && cc.arrayInitializer() == null ->
                    onNew(made(cc, frame), called);
            default -> doubt(called);
        }
    }

    // ------------------------------------------------------------------------------------------------ variables

    private void variable(Variable variable, Frame frame, MethodInfo called, Element via) {
        switch (variable) {
            case This t when frame.self != null && inHierarchy(frame.self.type(), t.typeInfo()) -> onNew(frame.self, called);
            case ParameterInfo pi -> outwards(frame, f -> f.method == pi.methodInfo(), 0, f -> {
                Expression argument = f == null || f.site == null ? null : argument(f.site.element, pi);
                if (argument == null || !heldHereOnly(f.method, pi, via, f.self)) doubt(called);
                else f.callers.forEach(caller -> resolve(argument, caller, called, f.site.element));
            });
            case LocalVariable lv -> outwards(frame, f -> f.method != null && values(f.method, lv) != null, 0, f -> {
                List<Expression> values = f == null ? List.of() : values(f.method, lv);
                if (values.isEmpty() || !heldHereOnly(f.method, lv, via, f.self)) doubt(called);
                else for (Expression value : values) resolve(value, f, called, null);
            });
            case FieldReference fr when frame.self != null && ownField(fr, frame.self) ->
                    givenTo(fr.fieldInfo(), frame.self, called);
            // one object for all, of another class: not a part of the caller's object (guava's Iterators.ArrayItr.EMPTY)
            case FieldReference fr when fr.fieldInfo().isStatic() && fr.fieldInfo().isFinal()
                                        && fr.fieldInfo().owner().primaryType() != asker.primaryType() ->
                    statics.computeIfAbsent(fr.fieldInfo(), _ -> new LinkedHashSet<>()).add(runsOn(fr.fieldInfo(), called));
            default -> doubt(called);
        }
    }

    /** the constant's object is known from 'X INSTANCE = new X()', 'F DEFAULT = q -> null': so is the method that runs */
    private static MethodInfo runsOn(FieldInfo constant, MethodInfo called) {
        MethodInfo runs = constant.initializer() == null ? null : switch (strip(constant.initializer())) {
            case Lambda lambda when called.isAbstract() -> lambda.methodInfo();
            case ConstructorCall cc when cc.anonymousClass() != null -> methodOf(cc.anonymousClass(), called);
            case ConstructorCall cc when cc.constructor() != null && cc.arrayInitializer() == null ->
                    methodOf(cc.constructor().typeInfo(), called);
            default -> null;
        };
        return runs == null ? called : runs;
    }

    private static final int MAX_NESTING = 10;

    /** the frame itself, or the one that made its object, an anonymous class, or the one that made that; null: none */
    private void outwards(Frame frame, Predicate<Frame> test, int steps, Consumer<Frame> found) {
        if (test.test(frame)) found.accept(frame);
        else if (frame.self == null || steps == MAX_NESTING) found.accept(null);
        else frame.self.in.forEach(in -> outwards(in, test, steps + 1, found));
    }

    private static boolean ownField(FieldReference fr, Made self) {
        return !fr.fieldInfo().isStatic() && fr.scopeVariable() instanceof This t
               && inHierarchy(self.type(), t.typeInfo()) && inHierarchy(self.type(), fr.fieldInfo().owner());
    }

    private static Expression argument(Element site, ParameterInfo pi) {
        List<Expression> arguments = switch (site) {
            case MethodCall mc -> mc.parameterExpressions();
            case ConstructorCall cc -> cc.parameterExpressions();
            case ExplicitConstructorInvocation eci -> eci.parameterExpressions();
            default -> List.of();
        };
        return pi.isVarArgs() || pi.index() >= arguments.size() ? null : arguments.get(pi.index());
    }

    private final Map<MethodInfo, Map<String, List<Expression>>> valuesOfLocals = new IdentityHashMap<>();

    /** what the local is given in this method; null when it is not a plain local of the method */
    private List<Expression> values(MethodInfo method, LocalVariable local) {
        if (method.methodBody() == null) return null;
        return valuesOfLocals.computeIfAbsent(method, NewResult::valuesOfLocals).get(local.fullyQualifiedName());
    }

    List<Expression> givenTo(MethodInfo method, LocalVariable local) {
        List<Expression> values = values(method, local);
        return values == null ? List.of() : values;
    }

    private static Map<String, List<Expression>> valuesOfLocals(MethodInfo method) {
        Map<String, List<Expression>> map = new HashMap<>();
        Set<String> not = new HashSet<>();
        method.methodBody().visit((Element e) -> {
            switch (e) {
                case ForEachStatement fe -> fe.initializer().localVariableStream()
                        .forEach(lv -> not.add(lv.fullyQualifiedName()));
                case LocalVariableCreation lvc -> lvc.localVariableStream().forEach(lv -> {
                    // two of the same name: which one is meant is not looked at
                    if (map.put(lv.fullyQualifiedName(), new ArrayList<>()) != null) not.add(lv.fullyQualifiedName());
                    if (lv.assignmentExpression() != null && !lv.assignmentExpression().isEmpty()) {
                        map.get(lv.fullyQualifiedName()).add(lv.assignmentExpression());
                    }
                });
                default -> {
                }
            }
            return true;
        });
        method.methodBody().visit((Element e) -> {
            if (e instanceof Assignment a && a.variableTarget() instanceof LocalVariable lv) {
                List<Expression> values = map.get(lv.fullyQualifiedName());
                if (values != null) values.add(a.value());
            }
            return true;
        });
        not.forEach(name -> map.put(name, List.of()));
        return map;
    }

    /**
     * What the local or parameter holds is not handed to anything that may keep it. Putting it in a field of the new
     * object 'self' is all right: the uses of that field are looked at as well.
     */
    private boolean heldHereOnly(MethodInfo method, Variable variable, Element via, Made self) {
        if (method.methodBody() == null) return false;
        Set<Variable> aliases = aliases(method, variable);
        return usesAreHarmless(List.of(method.methodBody()), aliases::contains, via, self, true);
    }

    /** the variable, and the locals that it is assigned to: 'UnmodifiableIterator<T> result = (..) iterator;' */
    private Set<Variable> aliases(MethodInfo method, Variable variable) {
        Set<Variable> all = new HashSet<>(Set.of(variable));
        boolean[] more = {true};
        BiConsumer<LocalVariable, Expression> given = (lv, value) -> {
            List<Expression> values = values(method, lv);
            // empty: not a plain local
            if (value != null && values != null && !values.isEmpty() && standsFor(value, all)) more[0] |= all.add(lv);
        };
        while (more[0]) {
            more[0] = false;
            method.methodBody().visit((Element e) -> {
                if (e instanceof LocalVariableCreation lvc) {
                    lvc.localVariableStream().forEach(lv -> given.accept(lv, lv.assignmentExpression()));
                } else if (e instanceof Assignment a && a.variableTarget() instanceof LocalVariable lv) {
                    given.accept(lv, a.value());
                }
                return true;
            });
        }
        return all;
    }

    private static boolean standsFor(Expression value, Set<Variable> variables) {
        Expression e = strip(value);
        return e instanceof InlineConditional c && (standsFor(c.ifTrue(), variables) || standsFor(c.ifFalse(), variables))
               || e instanceof VariableExpression ve && variables.contains(ve.variable());
    }

    private boolean usesAreHarmless(List<? extends Element> code, Predicate<Variable> is, Element via, Made self,
                                    boolean mayReturn) {
        Set<Element> harmless = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean[] escapes = {false};
        Consumer<Expression> mark = x -> {
            if (x != null) harmless.add(strip(x));
        };
        visitAll(code, e -> {
            if (escapes[0]) return false;
            switch (e) {
                case LocalTypeDeclaration _ -> escapes[0] = true;
                case ReturnStatement rs when mayReturn -> markValue(rs.expression(), mark);
                case MethodCall mc -> {
                    mark.accept(mc.object());
                    arguments(mc, mc.methodInfo(), mc.parameterExpressions(), via, mark);
                }
                case ConstructorCall cc -> arguments(cc, null, cc.parameterExpressions(), via, mark);
                case ExplicitConstructorInvocation eci -> arguments(eci, null, eci.parameterExpressions(), via, mark);
                case ExpressionAsStatement s when s.expression() instanceof MethodCall mc -> discarded.add(new At(mc));
                case InstanceOf io when io.patternVariable() == null -> mark.accept(io.expression());
                case BinaryOperator op -> {
                    mark.accept(op.lhs());
                    mark.accept(op.rhs());
                }
                case Assignment a -> {
                    mark.accept(a.target());
                    if (self != null && a.variableTarget() instanceof FieldReference fr && ownField(fr, self)
                        || a.variableTarget() instanceof LocalVariable lv && is.test(lv)) {
                        markValue(a.value(), mark);
                    }
                }
                case LocalVariableCreation lvc -> lvc.localVariableStream().filter(is)
                        .forEach(lv -> markValue(lv.assignmentExpression(), mark));
                case VariableExpression ve -> {
                    if (is.test(ve.variable())) {
                        if (!harmless.contains(ve)) escapes[0] = true;
                    } else if (ve.variable() instanceof FieldReference fr) {
                        mark.accept(fr.scope());
                    }
                }
                default -> {
                }
            }
            return !escapes[0];
        });
        return !escapes[0];
    }

    private final Set<At> discarded = new HashSet<>();

    private static void markValue(Expression value, Consumer<Expression> mark) {
        if (value == null) return;
        Expression e = strip(value);
        if (e instanceof InlineConditional c) {
            markValue(c.ifTrue(), mark);
            markValue(c.ifFalse(), mark);
        } else {
            mark.accept(e);
        }
    }

    // on the way to the object asked about, or 'checkNotNull(iterator);'
    private void arguments(Element call, MethodInfo callee, List<Expression> arguments, Element via,
                           Consumer<Expression> mark) {
        if (call == via) {
            arguments.forEach(a -> markValue(a, mark));
        } else if (callee != null && discarded.contains(new At(call))) {
            MethodLinkedVariables links = links(callee);
            if (links == null) return;
            for (int i = 0; i < arguments.size() && i < links.ofParameters().size(); i++) {
                if (links.ofParameters().get(i).isEmpty()) mark.accept(arguments.get(i));
            }
        }
    }

    /** as Element.visit, and into anonymous classes */
    private static void visitAll(List<? extends Element> code, Predicate<Element> visitor) {
        for (Element element : code) {
            element.visit(e -> {
                if (!visitor.test(e)) return false;
                if (e instanceof ConstructorCall cc && cc.anonymousClass() != null) {
                    visitAll(code(cc.anonymousClass()), visitor);
                }
                return true;
            });
        }
    }

    /** an anonymous class that mentions no object but its own, and what it captures */
    private static boolean withoutOuterObject(TypeInfo anonymous) {
        boolean[] mentions = {false};
        visitAll(code(anonymous), e -> {
            if (e instanceof LocalTypeDeclaration
                || e instanceof ConstructorCall cc && cc.anonymousClass() == null && cc.constructor() != null
                   && cc.constructor().typeInfo().isInnerClass()
                || e instanceof VariableExpression ve && ve.variable().variableStreamDescend()
                        .anyMatch(v -> v instanceof This t && !inHierarchy(anonymous, t.typeInfo()))) mentions[0] = true;
            return !mentions[0];
        });
        return !mentions[0];
    }

    private static List<Element> code(TypeInfo type) {
        List<Element> all = new ArrayList<>();
        type.constructorAndMethodStream().forEach(m -> {
            if (m.methodBody() != null) all.add(m.methodBody());
        });
        type.fields().forEach(f -> {
            if (f.initializer() != null) all.add(f.initializer());
        });
        return all;
    }

    // ------------------------------------------------------------------------------------------------ calls

    /** the object is the result of a call */
    private void result(MethodCall mc, Frame frame, MethodInfo called) {
        MethodInfo maker = mc.methodInfo();
        if (!pass.inOrder(maker)) {
            // of a library method the links tell: 'iterator.§m ☷(remove) this.§m'
            MethodLinkedVariables links = links(maker);
            if (links == null) {
                doubt(called);
                return;
            }
            for (Link link : links.ofReturnValue()) {
                // 'get ∈ this.§es': the result is not new, it is an element
                if (!pass.followsReturnLink(link, called)) {
                    if (link.from().equals(links.ofReturnValue().primary())) doubt(called);
                    continue;
                }
                switch (Util.firstRealVariable(link.to())) {
                    case This _ -> resolve(mc.object(), frame, called, null);
                    case ParameterInfo pi when argument(mc, pi) != null ->
                            resolve(argument(mc, pi), frame, called, mc);
                    case null, default -> doubt(called);
                }
            }
            return;
        }
        Expression object = strip(mc.object());
        boolean onThis = object instanceof VariableExpression ve && ve.variable() instanceof This;
        boolean asWritten = maker.isStatic() || object instanceof VariableExpression ve
                                                && ve.variable() instanceof This t && t.writeSuper();
        Set<MethodInfo> makers = asWritten ? Set.of(maker) : pass.dispatch(maker);
        if (makers == null || makers.isEmpty()) {
            doubt(called);
            return;
        }
        for (MethodInfo m : makers) {
            if (m.methodBody() == null || m.methodBody().isEmpty()) {
                doubt(called);
                return;
            }
            // without parameters the caller does not matter; so 'iterator() { return asList().iterator(); }', which leads
            // back to iterator(), asks a question that was asked before
            boolean alone = m.parameters().isEmpty();
            Frame inside = frame(m, alone ? null : new At(mc), alone ? null : frame, onThis ? frame.self : null);
            m.methodBody().visit((Element e) -> {
                if (e instanceof Lambda || e instanceof LocalTypeDeclaration) return false;
                if (e instanceof ReturnStatement rs) resolve(rs.expression(), inside, called, null);
                return true;
            });
        }
    }

    /** 'called' is called on a new object: what does it modify beyond that object? */
    private void onNew(Made made, MethodInfo called) {
        MethodInfo method = methodOf(made.type(), called);
        if (method == null) {
            doubt(called);
            return;
        }
        Set<MethodInfo> code = ReachesField.onSameObject(method, m -> overriding(made.type(), m), NewResult::withoutOuterObject, ReachesField::isOuter);
        if (code == null || constructors(made, null) == null) {
            doubt(called);
            return;
        }
        for (MethodInfo m : code) {
            if (m.isAbstract()) continue; // the method that runs is among the code
            if (m.methodBody() == null || !pass.inOrder(m)) {
                if (m.isModifying()) doubt(called);
            } else {
                modifiedBy(m, frame(m, null, null, made), called);
            }
        }
    }

    // the class of a new object is known, so is the method that runs
    private Set<MethodInfo> overriding(TypeInfo type, MethodInfo called) {
        MethodInfo runs = methodOf(type, called);
        return runs == null ? pass.overriding(called) : Set.of(runs);
    }

    private static MethodInfo methodOf(TypeInfo type, MethodInfo called) {
        for (TypeInfo t = type; t != null; t = t.parentClass() == null ? null : t.parentClass().typeInfo()) {
            for (MethodInfo m : t.methods()) {
                if ((m == called || m.overrides().contains(called)) && !m.isAbstract()) return m;
            }
        }
        return null;
    }

    private void modifiedBy(MethodInfo method, Frame frame, MethodInfo called) {
        method.methodBody().visit((Element e) -> {
            switch (e) {
                case Assignment a -> {
                    Variable target = a.variableTarget();
                    if (!(target instanceof LocalVariable || target instanceof ParameterInfo
                          || target instanceof FieldReference fr && ownField(fr, frame.self))) doubt(called);
                }
                case MethodCall mc -> {
                    MethodInfo callee = mc.methodInfo();
                    causes.addAll(callee.parameters());
                    if (pass.decidedElsewhere(callee, mc.object(), method)) doubt(called);
                    if (callee.isStatic()) causes.add(callee);
                    else if (!(strip(mc.object()) instanceof VariableExpression ve && ve.variable() instanceof This t
                               && !ReachesField.isOuter(method, t)) // that one is among the code: onSameObject
                             && !callee.isIgnoreModification() && !callee.isFinalizer()
                             && (pass.inOrder(callee) || callee.isModifying())
                             && !pass.cannotBeModified(mc.object().parameterizedType())) {
                        resolve(mc.object(), frame, callee, null);
                    }
                }
                case ConstructorCall cc when cc.constructor() != null -> causes.addAll(cc.constructor().parameters());
                case MethodReference mr -> {
                    causes.add(mr.methodInfo());
                    causes.addAll(mr.methodInfo().parameters());
                }
                default -> {
                }
            }
            return true;
        });
    }

    // ------------------------------------------------------------------------------------------------ new objects

    private static boolean inHierarchy(TypeInfo type, TypeInfo ancestor) {
        for (TypeInfo t = type; t != null; t = t.parentClass() == null ? null : t.parentClass().typeInfo()) {
            if (t == ancestor) return true;
        }
        return false;
    }

    /** the constructors that run, with their frames; null when the object may be handed on during its construction */
    private Map<MethodInfo, Frame> constructors(Made made, Frame in) {
        Map<MethodInfo, Frame> all = new LinkedHashMap<>();
        MethodInfo constructor = made.call().constructor();
        Element site = made.call();
        Frame caller = in;
        TypeInfo at = made.type();
        while (true) {
            if (constructor == null || constructor.typeInfo() != at) {
                // an anonymous class has none of its own; an implicit super()
                if (at.isJavaLangObject()) return all;
                if (!all.isEmpty() || at != made.type() || made.call().anonymousClass() == null) {
                    constructor = null;
                }
            }
            for (FieldInfo f : at.fields()) {
                if (!f.isStatic() && f.initializer() != null && handsOnThis(f.initializer())) return null;
            }
            MethodInfo runs = constructor != null && constructor.typeInfo() == at ? constructor : null;
            TypeInfo parent = at.parentClass() == null ? null : at.parentClass().typeInfo();
            if (runs == null) {
                if (at == made.type() && made.call().anonymousClass() != null) {
                    if (parent == null || parent.isJavaLangObject()) return all;
                    at = parent; // the constructor, if known, is the parent's
                    if (constructor == null) constructor = withoutParameters(at);
                    if (constructor == null && !at.constructors().isEmpty()) return null;
                    if (constructor == null) at = at.parentClass() == null ? null : at.parentClass().typeInfo();
                    if (at == null || at.isJavaLangObject()) return all;
                    continue;
                }
                runs = withoutParameters(at);
                if (runs == null) {
                    if (!at.constructors().isEmpty()) return null;
                    if (parent == null || parent.isJavaLangObject()) return all;
                    at = parent;
                    continue;
                }
            }
            if (runs.methodBody() == null) return runs.parameters().isEmpty() ? all : null; // a library type
            if (all.containsKey(runs) || ReachesField.onSameObject(runs, m -> overriding(made.type(), m), NewResult::withoutOuterObject, ReachesField::isOuter) == null) return null;
            Frame frame = in == null ? null : frame(runs, new At(site), caller, made);
            all.put(runs, frame);
            ExplicitConstructorInvocation[] next = {null};
            runs.methodBody().visit((Element e) -> {
                if (e instanceof ExplicitConstructorInvocation eci) next[0] = eci;
                return true;
            });
            if (next[0] != null) {
                constructor = next[0].methodInfo();
                site = next[0];
                caller = frame;
                at = constructor.typeInfo();
                if (at.isJavaLangObject()) return all;
            } else {
                if (parent == null || parent.isJavaLangObject()) return all;
                constructor = null;
                at = parent;
            }
        }
    }

    private static MethodInfo withoutParameters(TypeInfo type) {
        return type.constructors().stream().filter(c -> c.parameters().isEmpty()).findFirst().orElse(null);
    }

    private static boolean handsOnThis(Expression initializer) {
        Set<Element> harmless = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean[] handsOn = {false};
        initializer.visit((Element e) -> {
            if (e instanceof MethodCall mc) harmless.add(strip(mc.object()));
            if (e instanceof VariableExpression ve) {
                if (ve.variable() instanceof This && !harmless.contains(ve)) handsOn[0] = true;
                if (ve.variable() instanceof FieldReference fr && fr.scope() != null) harmless.add(strip(fr.scope()));
            }
            return !handsOn[0];
        });
        return handsOn[0];
    }

    private record Given(MethodInfo in, Expression value) {
    }

    // null: the field's object may come from, or go to, somewhere else
    private final Map<FieldInfo, List<Given>> givenToField = new HashMap<>();

    /** 'called' is called on what the field of the new object is given */
    private void givenTo(FieldInfo field, Made made, MethodInfo called) {
        if (!givenToField.containsKey(field)) givenToField.put(field, givenTo(field));
        List<Given> given = givenToField.get(field);
        // not known, or others may hold it
        if (given == null || constructors(made, null) == null) {
            doubt(called);
            return;
        }
        made.in.forEach(in -> {
            Map<MethodInfo, Frame> constructors = constructors(made, in);
            for (Given g : given) {
                Frame frame = g.in != null && g.in.isConstructor() ? constructors.get(g.in) : frame(g.in, null, null, made);
                if (frame != null) resolve(g.value, frame, called, null);
            }
        });
    }

    private List<Given> givenTo(FieldInfo field) {
        TypeInfo owner = field.owner();
        boolean anonymous = owner.simpleName().startsWith("$");
        if (!field.isFinal() && !field.access().isPrivate() && !anonymous) return null;
        if (!pass.inOrder(owner.constructorAndMethodStream().findFirst().orElse(null))) return null;
        List<Given> given = new ArrayList<>();
        if (field.initializer() != null && !field.initializer().isEmpty()) given.add(new Given(null, field.initializer()));
        boolean[] elsewhere = {false};
        Set<TypeInfo> types = new LinkedHashSet<>();
        types.add(owner);
        owner.primaryType().recursiveSubTypeStream().forEach(types::add);
        Function<Assignment, Boolean> toField = a ->
                a.variableTarget() instanceof FieldReference fr && fr.fieldInfo() == field;
        for (TypeInfo type : types) {
            type.constructorAndMethodStream().filter(m -> m.methodBody() != null).forEach(m ->
                    m.methodBody().visit((Element e) -> {
                        if (e instanceof Assignment a && toField.apply(a)) {
                            if (type == owner && ((FieldReference) a.variableTarget()).scopeVariable() instanceof This) {
                                given.add(new Given(m, a.value()));
                            } else {
                                elsewhere[0] = true;
                            }
                        }
                        return true;
                    }));
        }
        if (elsewhere[0]) return null;
        List<Element> code = new ArrayList<>();
        types.forEach(t -> code.addAll(code(t)));
        // not private: a subclass elsewhere sees it
        if (!field.access().isPrivate() && !anonymous && !owner.isFinal() && !owner.access().isPrivate()) return null;
        return usesAreHarmless(code, v -> v instanceof FieldReference fr && fr.fieldInfo() == field, null, null, false)
                ? given : null;
    }

    private static MethodLinkedVariables links(MethodInfo method) {
        return method.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class);
    }

    private static Expression strip(Expression expression) {
        Expression e = expression;
        while (true) {
            if (e instanceof EnclosedExpression enclosed) e = enclosed.expression();
            else if (e instanceof Cast cast) e = cast.expression();
            else return e;
        }
    }
}
