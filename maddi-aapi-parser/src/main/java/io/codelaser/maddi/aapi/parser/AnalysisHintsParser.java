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

package io.codelaser.maddi.aapi.parser;

import java.io.IOException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.analysis.api.AnalysisHintsShadows;
import io.codelaser.maddi.cst.api.element.*;
import io.codelaser.maddi.cst.api.expression.AnnotationExpression;
import io.codelaser.maddi.cst.api.info.*;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.type.Wildcard;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.inspection.api.integration.JavaInspectorFactory;
import io.codelaser.maddi.inspection.api.parser.ParseResult;
import io.codelaser.maddi.inspection.api.resource.CompiledTypesManager;
import io.codelaser.maddi.modification.common.defaults.AnnotationProvider;
import io.codelaser.maddi.modification.prepwork.io.LoadAnalysisResults;

/*
Read the analysis hints of a library/JDK.
 */
public class AnalysisHintsParser implements AnnotationProvider {
    private static final Logger LOGGER = LoggerFactory.getLogger(AnalysisHintsParser.class);

    public record Data(List<AnnotationExpression> annotations,
                       List<Comment> comments,
                       boolean explainAnnotationInComment,
                       Integer frequency,
                       Integer overrideHasFrequency) {
    }

    private final List<TypeInfo> typesParsed = new ArrayList<>();
    private final Map<Element, Data> infoMap = new LinkedHashMap<>();
    // the hint declaration (in the X$ shadow) of a target method or constructor
    private final Map<MethodInfo, MethodInfo> declarations = new HashMap<>();
    private final JavaInspectorFactory javaInspectorFactory;
    private int warnings;
    private int annotatedTypes;
    private int annotations;

    public AnalysisHintsParser(JavaInspectorFactory javaInspectorFactory) {
        this.javaInspectorFactory = javaInspectorFactory;
    }

    public JavaInspector go(AnalysisHints analysisHints) throws IOException {
        // construct a java inspector
        SourceSet sourceSet = analysisHints.toSourceSet(javaInspectorFactory.dependencies());
        JavaInspector javaInspector = javaInspectorFactory.withSources(sourceSet);

        // parse the analysis hint files
        JavaInspector.ParseOptions options = new JavaInspector.ParseOptions.Builder()
                .setIgnoreModule(true)
                .build();
        ParseResult parseResult = javaInspector.parse(options).parseResult();

        // load the analysis results on all (relevant/loaded) library and JDK types
        int loaded = new LoadAnalysisResults(javaInspector.runtime(), javaInspector.mainSources())
                .go(analysisHints.preloadAnalysisResultsDirs());
        LOGGER.info("Loaded {} analysis results file(s)", loaded);

        // then process the hint files
        parseResult.primaryTypes().forEach(pt -> process(javaInspector.compiledTypesManager(), pt));
        LOGGER.info("Finished parsing, annotated {} types, counted {} annotations, issued {} warning(s)",
                annotatedTypes, annotations, warnings);
        return javaInspector;
    }

    /**
     * The library package a hints class stands for, or {@code null} when {@code typeInfo} is not a hints class.
     * <p>
     * This is the <em>only</em> definition of "is this an analysis-hints source": a class declaring
     * {@code public static final String PACKAGE_NAME = "<a package>"}. Everything that needs to recognise hints —
     * including the guards in the runners that refuse to analyse them as ordinary code — goes through here or
     * through {@link #isAnalysisHintsShadow}.
     */
    public static String analysisHintsPackage(TypeInfo typeInfo) {
        return AnalysisHintsShadows.analysisHintsPackage(typeInfo);
    }

    /**
     * Is {@code typeInfo} a hints SHADOW — an {@code X$} stand-in for the library type {@code X}?
     * <p>
     * Both halves are needed, and the second half is the one that was missing. {@code $} is a legal Java identifier
     * and real libraries use it as a type name ({@code io.vavr.$}), so a name test alone misreads ordinary code as
     * hints: on vavr it aborted the entire analysis through the guards in {@code RunAnalyzer}. A shadow is always
     * NESTED inside a hints class — see the structure documented on {@link AnalysisHintsComposer} and enforced by
     * {@link #inspect} — so the enclosing type's {@code PACKAGE_NAME} is what tells the two apart.
     */
    public static boolean isAnalysisHintsShadow(TypeInfo typeInfo) {
        return AnalysisHintsShadows.isAnalysisHintsShadow(typeInfo);
    }

    private void process(CompiledTypesManager compiledTypesManager, TypeInfo typeInfo) {
        typesParsed.add(typeInfo);
        String apiPackage = analysisHintsPackage(typeInfo);
        if (apiPackage == null) {
            LOGGER.info(typeInfo.getFieldByName("PACKAGE_NAME", false) == null
                            ? "Ignoring class {}, has no PACKAGE_NAME field"
                            : "Ignoring class {}, PACKAGE_NAME field has not been assigned a String literal",
                    typeInfo);
            return;
        }
        LOGGER.debug("Starting AAPI inspection of {}, in API package {}", typeInfo, apiPackage);
        typeInfo.subTypes().forEach(st -> inspect(compiledTypesManager, apiPackage, st));
    }

    private void inspect(CompiledTypesManager compiledTypesManager, String apiPackage, TypeInfo typeInfo) {
        if (typeInfo.simpleName().endsWith("$")) {
            String simpleNameWithoutDollar = typeInfo.simpleName().substring(0, typeInfo.simpleName().length() - 1);
            String fqn = apiPackage + "." + simpleNameWithoutDollar;
            TypeInfo targetType = compiledTypesManager.type(fqn, typeInfo.compilationUnit().sourceSet());
            // a STUB (no source set, InfoByFqn's GAP #163 rule) is not a loaded type either. JDK 27's javac recovers
            // an unresolvable name where 26 left none, so off its class path kotlin.Pair now comes back as a stub
            if (targetType != null && targetType.compilationUnit().sourceSet() != null) {
                assert targetType.compilationUnit().sourceSet().externalLibrary();
                annotatedTypes++;
                transferAnnotations(typeInfo, targetType);
            } else {
                dropped("Ignoring type '{}', cannot load it.", fqn);
            }
        } else {
            dropped("Ignoring type '{}', name does not end in $.", typeInfo);
        }
    }

    private static final Pattern EXPLAIN_PATTERN = Pattern.compile("^(\\s*@|<no annotations>)");
    private static final Pattern FREQ_PATTERN = Pattern.compile("^\\s*frequency (\\d+)");
    private static final Pattern FREQ_OVERRIDE_PATTERN = Pattern.compile("^\\s*override.+frequency (\\d+)");

    private Data makeData(Element info) {
        boolean explainAnnotationInComment = false;
        Integer freq = null;
        Integer overrideHasFreq = null;
        List<Comment> commentsToKeep = new ArrayList<>(info.comments().size());
        for (Comment comment : info.comments()) {
            boolean keep;
            String commentString = acceptComment(comment, info);
            if (commentString != null) {
                Matcher m0 = EXPLAIN_PATTERN.matcher(commentString);
                if (m0.find()) {
                    explainAnnotationInComment = true;
                    keep = false;
                } else {
                    Matcher m1 = FREQ_PATTERN.matcher(commentString);
                    if (m1.find()) {
                        freq = Integer.parseInt(m1.group(1));
                        keep = false;
                    } else {
                        Matcher m2 = FREQ_OVERRIDE_PATTERN.matcher(commentString);
                        if (m2.find()) {
                            overrideHasFreq = Integer.parseInt(m2.group(1));
                            keep = false;
                        } else {
                            keep = commentString.startsWith(" ");
                        }
                    }
                }
            } else {
                keep = true;
            }
            if (keep) commentsToKeep.add(comment);
        }
        return new Data(info.annotations(), commentsToKeep, explainAnnotationInComment, freq, overrideHasFreq);
    }

    private static String acceptComment(Comment comment, Element owner) {
        if (owner instanceof ParameterInfo && comment instanceof MultiLineComment mlc) return mlc.comment();
        if (comment instanceof SingleLineComment slc) return slc.comment();
        return null;
    }

    private void transferAnnotations(TypeInfo sourceType, TypeInfo targetType) {
        Data typeData = makeData(sourceType);
        for (TypeParameter typeParameter : sourceType.typeParameters()) {
            TypeParameter targetTypeParameter = targetType.typeParameters().get(typeParameter.getIndex());
            infoMap.put(targetTypeParameter, makeData(typeParameter));
        }
        annotations += sourceType.annotations().size();
        infoMap.put(targetType, typeData);

        for (TypeInfo subType : sourceType.subTypes()) {
            TypeInfo targetSubType = targetType.findSubType(subType.simpleName(), false);
            if (targetSubType != null) {
                transferAnnotations(subType, targetSubType);
            } else {
                dropped("Ignoring subtype '{}', cannot find it in the target type '{}'",
                        subType.simpleName(), targetType);
            }
        }
        // TODO: for now, we don't accept/recognize annotations on method, constructor type parameters
        for (MethodInfo sourceMethod : sourceType.methods()) {
            if (!sourceMethod.isSynthetic() && !isCompanion(sourceMethod.name())) {
                MethodInfo targetMethod = findTargetMethod(targetType, sourceMethod);
                if (targetMethod != null) {
                    annotations += sourceMethod.annotations().size();
                    Data methodData = makeData(sourceMethod);
                    infoMap.put(targetMethod, methodData);
                    declarations.put(targetMethod, sourceMethod);
                    doParameters(sourceMethod, targetMethod);
                } else {
                    inheritedMethod(targetType, sourceMethod);
                }
            }
        }
        for (MethodInfo sourceMethod : sourceType.constructors()) {
            if (!sourceMethod.isSynthetic()) {
                MethodInfo targetMethod = findTargetConstructor(targetType, sourceMethod);
                if (targetMethod != null) {
                    annotations += sourceMethod.annotations().size();
                    Data methodData = makeData(sourceMethod);
                    infoMap.put(targetMethod, methodData);
                    declarations.put(targetMethod, sourceMethod);
                    doParameters(sourceMethod, targetMethod);
                } else {
                    dropped("Ignoring constructor '{}', not found in target type '{}'", sourceMethod, targetType);
                }
            }
        }
        for (FieldInfo sourceField : sourceType.fields()) {
            FieldInfo targetField = findTargetField(targetType, sourceField);
            if (targetField != null) {
                annotations += sourceField.annotations().size();
                Data fieldData = makeData(sourceField);
                infoMap.put(targetField, fieldData);
            } else {
                dropped("Ignoring field '{}', not found in target type '{}'", sourceField, targetType);
            }
        }
    }

    private void doParameters(MethodInfo sourceMethod, MethodInfo targetMethod) {
        int i = 0;
        for (ParameterInfo sourceParameter : sourceMethod.parameters()) {
            ParameterInfo targetParameter = targetMethod.parameters().get(i);
            annotations += sourceParameter.annotations().size();
            Data paramData = makeData(sourceParameter);
            infoMap.put(targetParameter, paramData);
            i++;
        }
    }

    private MethodInfo findTargetConstructor(TypeInfo targetType, MethodInfo sourceMethod) {
        int n = sourceMethod.parameters().size();
        List<MethodInfo> candidates = new ArrayList<>();
        for (MethodInfo candidate : targetType.constructors()) {
            if (candidate.parameters().size() == n && sameParameterTypes(candidate, sourceMethod)) {
                candidates.add(candidate);
            }
        }
        return choose(candidates, sourceMethod, false, targetType);
    }

    /*
    A target method is found by name, number of parameters, and the ERASED parameter types. Two kinds of overload
    share all three: Kotlin's @JvmName-renamed functions that differ only by a type argument and the return type
    (`double minOrThrow(Iterable<Double>)`, `float minOrThrow(Iterable<Float>)`, `<T extends Comparable<? super T>>
    T minOrThrow(Iterable<? extends T>)`), and bridge-like pairs in class files. Java cannot declare such overloads
    in one shadow (a name clash), so a shadow method may carry a TAG: `minOrThrow$Double` stands for `minOrThrow`.
    A tagged method, or one whose erasure matches more than one target, is matched on its full signature: the type
    arguments of each parameter and the return type. When that does not single out one target, the contract is not
    transferred and a warning says so -- before 2026-10, the first erasure match took it, and which one that was
    depended on the class file's member order.
    */
    private MethodInfo findTargetMethod(TypeInfo targetType, MethodInfo sourceMethod) {
        int n = sourceMethod.parameters().size();
        String sourceMethodName = sourceMethod.name();
        int dollar = sourceMethodName.indexOf('$');
        boolean tagged = dollar > 0;
        String targetName = tagged ? sourceMethodName.substring(0, dollar) : sourceMethodName;
        List<MethodInfo> candidates = new ArrayList<>();
        for (MethodInfo candidate : targetType.methods()) {
            if (candidate.parameters().size() == n
                && candidate.name().equals(targetName)
                && sameParameterTypes(candidate, sourceMethod)) {
                candidates.add(candidate);
            }
        }
        // cannot find the method: we'll NOT be looking at a supertype, since we cannot add a copy
        return choose(candidates, sourceMethod, tagged, targetType);
    }

    /*
    CodeLaser/maddi-mod#178: a method the target type does not declare, but inherits. A library type cannot take an
    extra method, so such a hint can only say that the inherited method modifies a receiver of the target type (a
    one-shot DirectoryStream's forEach, a vavr Iterator's count): @Modified, and nothing else, on the method, none on
    its parameters. That is kept on the target type (InheritedModification.INHERITED_MODIFYING); every other hint for
    an inherited method is dropped, and reported as such.
    */
    private static final String MODIFIED = "io.codelaser.maddi.annotation.Modified";

    private final Map<TypeInfo, List<MethodInfo>> inheritedModifying = new LinkedHashMap<>();

    private void inheritedMethod(TypeInfo targetType, MethodInfo sourceMethod) {
        MethodInfo inherited = findInheritedMethod(targetType, sourceMethod);
        if (inherited == null) {
            dropped("Ignoring method '{}', not found in target type '{}'", sourceMethod, targetType);
            return;
        }
        boolean onlyModified = sourceMethod.annotations().size() == 1
                               && MODIFIED.equals(sourceMethod.annotations().getFirst().typeInfo().fullyQualifiedName())
                               && sourceMethod.annotations().getFirst().keyValuePairs().isEmpty()
                               && sourceMethod.parameters().stream().allMatch(pi -> pi.annotations().isEmpty());
        if (!onlyModified) {
            dropped("Ignoring method '{}': '{}' only inherits it from '{}', and a hint for an inherited method can only"
                    + " be a plain @Modified on the method", sourceMethod, targetType, inherited.typeInfo());
            return;
        }
        annotations++;
        inheritedModifying.computeIfAbsent(targetType, _ -> new ArrayList<>()).add(inherited);
    }

    /*
    The method the target type inherits, matched as findTargetMethod matches a declared one, among its supertypes'.
    Several supertypes can declare it (an override on the way down): the one no other candidate overrides is the
    method a call on the target type resolves to.
    */
    private MethodInfo findInheritedMethod(TypeInfo targetType, MethodInfo sourceMethod) {
        List<MethodInfo> candidates = new ArrayList<>();
        for (TypeInfo superType : targetType.superTypesExcludingJavaLangObject()) {
            MethodInfo candidate = findTargetMethod(superType, sourceMethod);
            if (candidate != null && !candidate.isStatic()) candidates.add(candidate);
        }
        List<MethodInfo> lowest = candidates.stream()
                .filter(c -> candidates.stream().noneMatch(o -> o != c && o.overrides().contains(c)))
                .toList();
        return lowest.size() == 1 ? lowest.getFirst() : null;
    }

    /** The inherited methods the hints say modify a receiver of the target type (CodeLaser/maddi-mod#178). */
    public Map<TypeInfo, List<MethodInfo>> inheritedModifying() {
        return inheritedModifying;
    }

    /*
    e2immu's companion methods (`equals$Value`, `size$Invariant`, `add$Modification$Size`, ...) describe their main
    method and stand for no target method; they are still skipped (the example hints in this module's tests keep
    two). Any other tag is a disambiguation, see findTargetMethod.
    */
    private static final Set<String> COMPANION_KINDS = Set.of("Value", "Invariant", "Modification", "Precondition",
            "Postcondition", "Transfer", "Erase", "Clear", "Size");

    private static boolean isCompanion(String methodName) {
        int dollar = methodName.indexOf('$');
        if (dollar <= 0 || dollar == methodName.length() - 1) return false;
        String tag = methodName.substring(dollar + 1);
        int next = tag.indexOf('$');
        return COMPANION_KINDS.contains(next < 0 ? tag : tag.substring(0, next));
    }

    private MethodInfo choose(List<MethodInfo> candidates, MethodInfo sourceMethod, boolean tagged,
                              TypeInfo targetType) {
        if (candidates.isEmpty()) return null;
        if (candidates.size() == 1 && !tagged) return candidates.getFirst();
        List<MethodInfo> exact = candidates.stream().filter(c -> sameSignature(c, sourceMethod)).toList();
        if (exact.size() == 1) return exact.getFirst();
        // the warning is counted by the caller, which sees null
        LOGGER.warn("Method '{}' matches {} of the {} overload(s) in '{}' with the same erasure on its full signature;"
                    + " write the shadow's type arguments and return type as the class file has them",
                sourceMethod, exact.size(), candidates.size(), targetType);
        return null;
    }

    private boolean sameSignature(MethodInfo candidate, MethodInfo sourceMethod) {
        if (!candidate.isConstructor()
            && !sameFullType(candidate.returnType(), sourceMethod.returnType())) return false;
        Iterator<ParameterInfo> it = candidate.parameters().iterator();
        return sourceMethod.parameters().stream()
                .allMatch(pi -> sameFullType(pi.parameterizedType(), it.next().parameterizedType()));
    }

    // sameType, recursively over type arguments and wildcards. Two type parameters match whatever their owner and
    // name, when their bounds erase to the same types: Guava's ImmutableSortedSet declares both
    // `<E extends Comparable<? super E>> of(E)` and a deprecated `<E> of(E)`, and Eclipse Collections'
    // MutableStack both `<R extends Collection<T>> pop(int, R)` and `<R extends MutableStack<T>> pop(int, R)`.
    private boolean sameFullType(ParameterizedType pt1, ParameterizedType pt2) {
        if (pt1.arrays() != pt2.arrays()) return false;
        if (pt1.typeInfo() != pt2.typeInfo()) return false;
        if ((pt1.typeParameter() == null) != (pt2.typeParameter() == null)) return false;
        if (pt1.typeParameter() != null && !sameErasedBounds(pt1.typeParameter(), pt2.typeParameter())) return false;
        if (!sameWildcard(pt1.wildcard(), pt2.wildcard())) return false;
        if (pt1.parameters().size() != pt2.parameters().size()) return false;
        for (int i = 0; i < pt1.parameters().size(); i++) {
            if (!sameFullType(pt1.parameters().get(i), pt2.parameters().get(i))) return false;
        }
        return true;
    }

    private static boolean sameErasedBounds(TypeParameter tp1, TypeParameter tp2) {
        List<TypeInfo> b1 = tp1.typeBounds().stream().map(ParameterizedType::bestTypeInfo).toList();
        List<TypeInfo> b2 = tp2.typeBounds().stream().map(ParameterizedType::bestTypeInfo).toList();
        return b1.equals(b2);
    }

    private static boolean sameWildcard(Wildcard w1,
                                        Wildcard w2) {
        if (w1 == null || w2 == null) return w1 == w2;
        return w1.isUnbound() == w2.isUnbound() && w1.isExtends() == w2.isExtends() && w1.isSuper() == w2.isSuper();
    }

    private FieldInfo findTargetField(TypeInfo targetType, FieldInfo sourceField) {
        return targetType.getFieldByName(sourceField.name(), false);
    }

    private boolean sameParameterTypes(MethodInfo candidate, MethodInfo sourceMethod) {
        Iterator<ParameterInfo> it = candidate.parameters().iterator();
        for (ParameterInfo pi : sourceMethod.parameters()) {
            assert it.hasNext();
            ParameterInfo pi2 = it.next();
            if (!sameType(pi.parameterizedType(), pi2.parameterizedType())) return false;
        }
        return true;
    }

    private boolean sameType(ParameterizedType pt1, ParameterizedType pt2) {
        if (pt1.arrays() != pt2.arrays()) return false;
        if (pt1.typeInfo() != null) return pt1.typeInfo() == pt2.typeInfo();
        return (pt1.typeParameter() == null) == (pt2.typeParameter() == null);
    }

    @Override
    public List<AnnotationExpression> annotations(Element element) {
        Data data = infoMap.get(element);
        if (data != null) return data.annotations;
        return List.of();
    }

    public int getWarnings() {
        return warnings;
    }

    /*
     CodeLaser/maddi#216: a hint that matches nothing in its target (a method the type only inherits, a member a newer
     release removed) is not transferred. Logged one by one before, and nothing read the count, so the task exited 0 and
     a dropped hint looked like an applied one. Kept here so that the compiler can report them together.
     */
    private final List<String> droppedHints = new java.util.ArrayList<>();

    private void dropped(String format, Object... args) {
        String message = org.slf4j.helpers.MessageFormatter.arrayFormat(format, args).getMessage();
        LOGGER.warn(message);
        droppedHints.add(message);
        ++warnings;
    }

    /** The hint lines this parse could not transfer, one message each, in the order met. */
    public List<String> droppedHints() {
        return List.copyOf(droppedHints);
    }

    public List<TypeInfo> types() {
        return infoMap.keySet().stream().filter(i -> i instanceof TypeInfo).map(t -> (TypeInfo) t).toList();
    }

    public Set<Element> infos() {
        return infoMap.keySet();
    }

    public List<TypeInfo> typesParsed() {
        return typesParsed;
    }

    /** The declaration in the hints of a method or constructor, null when the hints do not declare it. */
    public MethodInfo declaration(MethodInfo target) {
        return declarations.get(target);
    }

    public Data data(Element info) {
        return infoMap.get(info);
    }
}
