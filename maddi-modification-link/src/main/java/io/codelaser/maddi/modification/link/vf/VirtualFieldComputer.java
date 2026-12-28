package io.codelaser.maddi.modification.link.vf;

import static io.codelaser.maddi.modification.link.vf.VirtualFields.NONE;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.info.TypeParameter;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.type.NamedType;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.cst.impl.info.TypeNatureEnum;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.inspection.api.parser.GenericsHelper;
import io.codelaser.maddi.inspection.impl.parser.GenericsHelperImpl;
import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.modification.common.FunctionTypes;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.VirtualFieldTranslationMap;

/*
Given an interface, or a class in the JDK for which we do not want to parse the sources (shallow analysis),
construct virtual fields (actually make them, but don't attach them to the type) that can be used for type- and
modification linking.

See vf/virtual-fields.md (next to this file) for the concept, naming scheme, the formal->concrete translation map,
worked examples, and a list of known inconsistencies.

Rules:

Functional interface in java.util.function: no fields, by definition
Comparable<X>: no fields , by computation (hidden content, but never retrieved)

Modifiable types: a field called $m of type AtomicBoolean (could have been any type, but AtomicBoolean is modifiable
and a boolean seems the right value: if I've been modified, then you're modified.)

Types with type parameters, representing the hidden content:
- we make a distinction between types with one type parameter, and types with multiple type parameters
- we must determine if the parameters ever occur in a "multiple" situation (Optional<X> does not, List<X> does).
  We'll use arrays to indicate the level of "multiplicity", as in List<List<X>> is level 2, corresponding to X[][]
- types like Comparable have multiplicity 0, they never return hidden content.

One type parameter, called E: single: E e, multiple one: E[] es, multiple two: E[][] ess, etc.
Multiple type parameters: create a synthetic container type with ONE field per type parameter, and wrap it. E.g.
for type parameters X and Y, make
    §XY{§x: X, §y: Y}; single: §XY §xy; multiple one: §XY[] §xys, multiple two: §XY[][] §xyss, etc.
For three type parameters A,B,C: §ABC{§a, §b, §c}, field §abc / §abcs / ...

NOTE (see virtual-fields.md, inconsistency #1): an earlier design envisaged a container holding every pairwise (and
higher) COMBINATION of the type parameters, e.g. for T,S,V: TSV(T t, S s, V v, TS ts, SV sv, TV tv), with slicing
expressed as tsvs[-1].ts and the index -1 indicating "slicing". This is NOT implemented; the container is flat (one
field per parameter). The combination/slicing scheme is kept here only as a record of intent.
 */
public class VirtualFieldComputer {
    private final ParameterizedType atomicBooleanPt;
    private final Runtime runtime;
    private final GenericsHelper genericsHelper;
    private final Set<TypeInfo> multi2;
    private final ParameterizedType iteratorType;
    private final ParameterizedType iterableType;
    private final ParameterizedType mapType;

    public static final String VF_CHAR = "§";
    public static final String VF_CONCRETE = "$";

    public VirtualFieldComputer(JavaInspector javaInspector) {
        this.runtime = javaInspector.runtime();
        TypeInfo atomicBoolean = javaInspector.compiledTypesManager().type(AtomicBoolean.class);
        this.atomicBooleanPt = atomicBoolean.asParameterizedType();
        ParameterizedType iterable = javaInspector.compiledTypesManager().type(Iterable.class).asParameterizedType();
        ParameterizedType iterator = javaInspector.compiledTypesManager().type(Iterator.class).asParameterizedType();
        this.genericsHelper = new GenericsHelperImpl(runtime);
        multi2 = Set.of(iterable.typeInfo(), iterator.typeInfo());
        this.iteratorType = iterator;
        this.iterableType = iterable;
        this.mapType = javaInspector.compiledTypesManager().type(java.util.Map.class).asParameterizedType();
    }

    // ----- computation of "temporary" virtual fields

    /*
     The base of a type parameter's hidden-content field: its name in lower case ('E' -> '§e', '§es'). A type
     parameter 'M' gave '§m', the name of the modification field newMField puts on the same type: one variable
     'x.§m' for both, a modification face for one instance and hidden content for the other, while every map and set
     keyed by variables holds whichever came first (CodeLaser/maddi-mod#176). 'm' becomes "m'": the quote cannot
     occur in a type parameter's name. Gate NOTPMNAME: the name of before.
     */
    private static final boolean NO_TP_M_NAME = System.getenv("NOTPMNAME") != null;

    public static String hiddenContentBaseName(String typeParameterName) {
        String lower = typeParameterName.toLowerCase();
        return !NO_TP_M_NAME && "m".equals(lower) ? "m'" : lower;
    }

    public FieldInfo newMField(TypeInfo typeInfo) {
        return newField("m", atomicBooleanPt, typeInfo);
    }

    public VirtualFields compute(TypeInfo typeInfo) {
        return compute(typeInfo.asParameterizedType(), false).virtualFields;
    }

    public record VfTm(VirtualFields virtualFields, VirtualFieldTranslationMap formalToConcrete) {
    }

    private static final VfTm NONE_NONE = new VfTm(NONE, null);

    public VfTm compute(ParameterizedType pt, boolean addTranslation) {
        int arrays = pt.arrays();
        if (pt.isTypeParameter()) {
            return typeParameter(pt, arrays);
        }
        TypeInfo typeInfo = pt.typeInfo();
        // an array of an element type that is neither a type parameter nor a type (typeInfo null) has no methods to
        // count multiplicity from: none, as for the element itself (hibernate-orm's
        // MappingModelCreationHelper.buildPluralAttributeMapping crashed on it)
        if (typeInfo == null) return NONE_NONE;
        if (arrays == 0 && (typeInfo.isPrimitiveExcludingVoid()
                            || typeInfo.isVoid()
                            || Util.isContainerType(typeInfo)
                            || FunctionTypes.isStandardFunctionalInterface(typeInfo))) {
            return NONE_NONE;
        }
        if (pt.parameters().isEmpty() && arrays == 0) {
            return typeInfoWithoutTypeParametersAndArrays(pt, typeInfo);
        }

        int extraMultiplicity = arrays + maxMultiplicityFromMethods(typeInfo) - 1;
        if (extraMultiplicity < 0) return NONE_NONE;

        // we'll need to recursively extend the current vf; they'll be the basis of our hc
        List<VfTm> parameterVfs = pt.parameters().stream()
                .map(param -> compute(param, addTranslation))
                .toList();
        FieldInfo hiddenContent;
        VirtualFieldTranslationMap fieldTm = addTranslation
                ? new VirtualFieldTranslationMapImpl(this, runtime) : null;
        if (parameterVfs.isEmpty()) {
            String baseName = "$";
            hiddenContent = newField(baseName + "s".repeat(arrays), pt, typeInfo);
        } else {
            VfTm first = parameterVfs.getFirst();
            assert !pt.parameters().isEmpty();
            if (pt.parameters().size() == 1) {
                hiddenContent = singleTypeParameter(pt, first, extraMultiplicity, typeInfo, fieldTm);
            } else {
                hiddenContent = multipleTypeParameters(pt, parameterVfs, typeInfo, extraMultiplicity, fieldTm);
            }
        }
        FieldInfo mutable = makeMutable(arrays, parameterVfs, typeInfo);
        return new VfTm(new VirtualFields(mutable, hiddenContent), addTranslation ? fieldTm : null);
    }

    private FieldInfo multipleTypeParameters(ParameterizedType pt,
                                             List<VfTm> parameterVfs,
                                             TypeInfo typeInfo,
                                             int extraMultiplicity,
                                             VirtualFieldTranslationMap fieldTm) {
        FieldInfo hiddenContent;
        List<FieldInfo> hiddenContentComponents = new ArrayList<>(pt.parameters().size());
        StringBuilder baseName = new StringBuilder();
        StringBuilder typeName = new StringBuilder();
        int j = 0;
        for (ParameterizedType param : pt.parameters()) {
            VfTm vfTm = parameterVfs.get(j);
            FieldInfo hc = vfTm == null ? null : vfTm.virtualFields.hiddenContent();
            if (hc != null && hc.type().typeParameter() != null) {
                hiddenContentComponents.add(hc);
                baseName.append(hc.simpleName());
                typeName.append(hc.type().typeParameter().simpleName())
                        .append("S".repeat(hc.type().arrays()));
            } else {
                FieldInfo fi = newField("$" + "s".repeat(param.arrays()), param, typeInfo);
                hiddenContentComponents.add(fi);
                baseName.append(fi.simpleName());
                typeName.append("$").append("S".repeat(param.arrays()));
            }
            ++j;
        }
        TypeInfo containerType = makeContainerType(typeInfo, typeName.toString(), hiddenContentComponents);
        // raw, as a translation makes it: a container's type parameters (D1) are not arguments of its type
        ParameterizedType baseType = runtime.newParameterizedType(containerType, 0);
        hiddenContent = newField(baseName + "s".repeat(extraMultiplicity),
                baseType.copyWithArrays(extraMultiplicity), typeInfo);

        if (fieldTm != null) {
            for (FieldInfo formalHiddenContent : hiddenContentHierarchy(typeInfo)) {
                TypeInfo formalContainerType = formalHiddenContent.type().typeInfo();
                // e.g. a single-type-parameter container: no §-container type; and jenkins's Run<?, ?>.RunExecution,
                // whose parameters are its outer class's (maddi b8a227d6b): RunExecution declares none, its formal
                // hidden content is RunExecution itself, whose fields are no container's components
                if (formalContainerType == null || !Util.isContainerType(formalContainerType)) continue;
                int i = 0;
                for (FieldInfo field : formalContainerType.fields()) {
                    // the hierarchy filter compares type-parameter SETS, so a supertype repeating a type
                    // parameter has a container of larger arity than ours; the first occurrences map
                    // correctly by index, the unmappable extras are skipped
                    if (i >= containerType.fields().size()) break;
                    // a component of a concrete type (§$) has no type parameter to translate
                    if (field.type().typeParameter() != null) {
                        ParameterizedType outType = containerType.fields().get(i).type();
                        int arrayDiff = outType.arrays() - field.type().arrays();
                        fieldTm.put(field.type().typeParameter(), outType.copyWithArrays(arrayDiff));
                    }
                    ++i;
                }
            }
            if (!NO_INHERIT_MULTIPLICITY) subsetSupertypes(typeInfo, containerType, fieldTm);
        }
        return hiddenContent;
    }

    /*
     'class VBStyleCollection<E, K> extends ArrayList<E>' (fernflower): the supertype holds one of our type parameters,
     so hiddenContentHierarchy's same-set filter leaves it out, and nothing translated ArrayList's E: a call to an
     inherited method (iterator(), get(i)) linked to nothing, and modifying the elements of a for-each over such a field
     did not modify it (CodeLaser/maddi-mod#113). Map the supertype's type parameter, through its whole hierarchy, onto
     our container's component for that parameter.
     */
    private void subsetSupertypes(TypeInfo typeInfo, TypeInfo containerType, VirtualFieldTranslationMap fieldTm) {
        List<TypeParameter> ours = typeInfo.typeParameters();
        Stream<ParameterizedType> supers = Stream.concat(
                Stream.ofNullable(typeInfo.parentClass() == null || typeInfo.parentClass().isJavaLangObject()
                        ? null : typeInfo.parentClass()),
                typeInfo.interfacesImplemented().stream());
        supers.forEach(superPt -> {
            if (superPt.typeInfo() == null || superPt.parameters().size() != 1 || !isContainer(superPt)) return;
            TypeParameter argument = superPt.parameters().getFirst().typeParameter();
            if (argument == null || superPt.parameters().getFirst().arrays() > 0) return;
            int index = ours.indexOf(argument);
            if (index < 0 || index >= containerType.fields().size()) return;
            ParameterizedType component = containerType.fields().get(index).type();
            for (FieldInfo formal : hiddenContentHierarchy(superPt.typeInfo())) {
                if (formal != null && formal.type().typeParameter() != null) {
                    fieldTm.put(formal.type().typeParameter(), component);
                }
            }
        });
    }

    private @Nullable FieldInfo singleTypeParameter(ParameterizedType pt,
                                                    VfTm first,
                                                    int extraMultiplicity,
                                                    TypeInfo typeInfo,
                                                    VirtualFieldTranslationMap fieldTm) {
        FieldInfo hiddenContent;
        if (first == null) {
            hiddenContent = null;
        } else {
            FieldInfo hc = first.virtualFields.hiddenContent();
            if (hc != null) {
                hiddenContent = newField(hc.name() + "s".repeat(extraMultiplicity),
                        hc.type().copyWithArrays(hc.type().arrays() + extraMultiplicity), typeInfo, formal(typeInfo));
            } else {
                // The type argument has no hidden content of its own. When it is a CONCRETE, deeply @Immutable type
                // (e.g. String, Long) it is still the reachable content of this container, so carry it as a
                // concrete-element ("$") field, mirroring the array path (String[] -> §$s), keeping
                // List<String>/Stream<String> consistent with String[]. See memory immutable-hidden-content.
                // For any other null-hidden-content element (a wildcard, or a type deliberately given no hidden
                // content) keep null, the previous behaviour.
                ParameterizedType element = pt.parameters().getFirst();
                TypeInfo elementTi = element.typeInfo();
                boolean concreteImmutable = elementTi != null && element.arrays() == 0
                        && immutableTypeClass(elementTi).isImmutable();
                hiddenContent = concreteImmutable
                        ? newField("$" + "s".repeat(extraMultiplicity),
                        element.copyWithArrays(element.arrays() + extraMultiplicity), typeInfo, formal(typeInfo))
                        : null;
            }
        }
        if (fieldTm != null) {
            ParameterizedType p0 = pt.parameters().getFirst();
            ParameterizedType replaceBy = hiddenContent != null
                    ? hiddenContent.type()
                    : p0.copyWithArrays(p0.arrays() + extraMultiplicity);
            for (FieldInfo formalHiddenContent : hiddenContentHierarchy(typeInfo)) {
                if (formalHiddenContent != null && formalHiddenContent.type().typeParameter() != null) {
                    int arrayDiff = Math.abs(formalHiddenContent.type().arrays() - replaceBy.arrays());
                    fieldTm.put(formalHiddenContent.type().typeParameter(), replaceBy.copyWithArrays(arrayDiff));
                }
            }
        }
        return hiddenContent;
    }

    // only the class of the type's immutability is used here: read by class (AnalysisHelper.immutableClass)
    private static Value.Immutable immutableTypeClass(TypeInfo typeInfo) {
        if (AnalysisHelper.NO_IMMUTABLE_CLASS) {
            return typeInfo.analysis().getOrDefault(PropertyImpl.IMMUTABLE_TYPE, ValueImpl.ImmutableImpl.MUTABLE);
        }
        return AnalysisHelper.immutableClass(typeInfo.analysis().getOrNullAs(PropertyImpl.IMMUTABLE_TYPE,
                ValueImpl.ImmutableImpl.class, AnalysisHelper.IMMUTABLE_CLASS_VIEW));
    }

    private @Nullable FieldInfo makeMutable(int arrays, List<VfTm> parameterVfs, TypeInfo typeInfo) {
        if (arrays > 0 || parameterVfs.stream().anyMatch(vf -> vf != null && vf.virtualFields.mutable() != null)) {
            return newMField(typeInfo);
        }
        Value.Immutable immutable = immutableTypeClass(typeInfo);
        return immutable.isMutable() ? newMField(typeInfo) : null;
    }

    private @NotNull VfTm typeInfoWithoutTypeParametersAndArrays(ParameterizedType pt, TypeInfo typeInfo) {
        if (utilityClass(typeInfo)) {
            return NONE_NONE;
        }
        // normal class without type parameters
        Value.Immutable immutable = immutableTypeClass(typeInfo);
        FieldInfo mutable = immutable.isMutable() ? newMField(typeInfo) : null;
        // A deeply @Immutable type (hc=false) has NO hidden content: nothing inside can change or be reached
        // abstractly (e.g. Long, String, Integer). @Immutable(hc=true) (an immutable container, e.g. Object) and
        // mutable/unanalyzed types keep hidden content, named with the standardized "$" (from branch optimize).
        FieldInfo hiddenContent = immutable.isImmutable() ? null : newField("$", pt, typeInfo);
        if (mutable == null && hiddenContent == null) return NONE_NONE;
        VirtualFields vf = new VirtualFields(mutable, hiddenContent);
        return new VfTm(vf, null);
    }

    private @NotNull VfTm typeParameter(ParameterizedType pt, int arrays) {
        VirtualFields vf;
        NamedType namedType = pt.typeParameter();
        TypeInfo typeInfo = pt.typeParameter().typeInfo();
        String baseName = hiddenContentBaseName(namedType.simpleName());

        if (arrays > 0) {
            // there'll be multiple "mutable" fields on "typeInfo", so we append the type parameter name
            FieldInfo mutable = newField("m" + namedType.simpleName(), atomicBooleanPt, typeInfo);
            String hcName = baseName + "s".repeat(arrays);
            vf = new VirtualFields(mutable, newField(hcName, pt, typeInfo));
        } else {
            // this one is always temporary; it is there as the basis of the recursion
            vf = new VirtualFields(null, newField(baseName, pt, typeInfo));
        }
        return new VfTm(vf, null);
    }

    private boolean utilityClass(TypeInfo typeInfo) {
        // TODO use own code for this, but for now:
        return typeInfo.methodStream().allMatch(MethodInfo::isStatic)
               && typeInfo.constructors().stream().allMatch(c -> c.parameters().isEmpty())
               && typeInfo.fields().stream().allMatch(FieldInfo::isStatic);
    }

    public TypeInfo makeContainerType(TypeInfo typeInfo, String typeName, List<FieldInfo> hiddenContentComponents) {
        // one container per definition (CanonicalVirtuals)
        return CanonicalVirtuals.container(runtime, typeInfo, typeName, hiddenContentComponents,
                () -> makeContainerTypeNew(typeInfo, typeName, hiddenContentComponents));
    }

    private TypeInfo makeContainerTypeNew(TypeInfo typeInfo, String typeName, List<FieldInfo> hiddenContentComponents) {
        return makeComputedContainer(runtime, typeInfo, typeName, hiddenContentComponents);
    }

    /** marks the second and later of equally named components of one container (D2): no identifier holds it */
    public static final String VF_REPEAT = "~";

    /**
     * Names for a container's components, one per component and all different (D2): the second and later of
     * equal names get {@link #VF_REPEAT} and their count, before the array 's'es ('§$', '§$~2', '§$~2s'). Two
     * components named alike were one field to a name lookup and one variable to a name's equality.
     */
    public static List<String> uniqueComponentNames(List<FieldInfo> components, Function<FieldInfo, String> name) {
        Map<String, Integer> seen = new HashMap<>();
        List<String> result = new ArrayList<>(components.size());
        for (FieldInfo fi : components) {
            String n = name.apply(fi);
            int count = seen.merge(n, 1, Integer::sum);
            if (count == 1) {
                result.add(n);
            } else {
                int arrays = fi.type().arrays();
                int cut = n.length() - arrays;
                result.add(n.substring(0, cut) + VF_REPEAT + count + n.substring(cut));
            }
        }
        return result;
    }

    /** a component's name without its repeat mark: '§$~2s' is '§$s' */
    public static String baseComponentName(String name) {
        int i = name.indexOf(VF_REPEAT);
        if (i < 0) return name;
        int j = i + 1;
        while (j < name.length() && Character.isDigit(name.charAt(j))) ++j;
        return name.substring(0, i) + name.substring(j);
    }

    /** the name a computed container gives its field for a component: by the type parameter, else '$' */
    public static String computedComponentName(FieldInfo fi) {
        TypeParameter tp = fi.type().typeParameter();
        return VF_CHAR + (tp == null ? "$" : hiddenContentBaseName(tp.simpleName())) + "s".repeat(fi.type().arrays());
    }

    /**
     * A container with fields of its own, one per component, named by {@link #computedComponentName}: the container a
     * computation makes. A translation whose components carry those names makes this one too, so that one
     * object serves both.
     */
    public static TypeInfo makeComputedContainer(Runtime runtime, TypeInfo typeInfo, String typeName,
                                                 List<FieldInfo> hiddenContentComponents) {
        TypeInfo newType = runtime.newTypeInfo(typeInfo, "§" + typeName);
        newType.builder()
                .setTypeNature(TypeNatureEnum.CLASS)
                .setSynthetic(true)
                .setParentClass(runtime.objectParameterizedType())
                .setAccess(runtime.accessPublic());
        List<String> names = uniqueComponentNames(hiddenContentComponents, VirtualFieldComputer::computedComponentName);
        int index = 0;
        for (FieldInfo fi : hiddenContentComponents) {
            TypeParameter tp = fi.type().typeParameter();
            int arrays = fi.type().arrays();
            FieldInfo fieldInfo = newContainerComponent(runtime, names.get(index++),
                    tp == null ? fi.type().copyWithArrays(arrays)
                            : runtime.newParameterizedType(tp, arrays, null), newType);
            newType.builder().addField(fieldInfo);
            // D1: a container carries its components' type parameters, whoever makes it (a translated or decoded one
            // always did); #181's hiddenContentOfTypeParameters reads them
            if (tp != null) newType.builder().addOrSetTypeParameter(tp);
        }
        newType.builder().commit();
        return newType;
    }

    // called from destreaming, where the § is already present in the name
    public static TypeInfo makeContainer(Runtime runtime, TypeInfo enclosingType, String name, List<FieldInfo> newFields) {
        TypeInfo newType = runtime.newTypeInfo(enclosingType, name.startsWith("§") ? name : "§" + name);
        // D1: fields of its own, owned by the container, as a computed one has: an adopted field is named by its outer
        // owner, and may belong to another container as well (the header first: a field's access asks)
        newType.builder().setTypeNature(TypeNatureEnum.CLASS).setSynthetic(true)
                .setParentClass(runtime.objectParameterizedType()).setAccess(runtime.accessPublic());
        List<String> names = uniqueComponentNames(newFields, fi -> baseComponentName(fi.name()));
        List<FieldInfo> fields = new ArrayList<>(newFields.size());
        for (int i = 0; i < newFields.size(); i++) {
            fields.add(newContainerComponent(runtime, names.get(i), newFields.get(i).type(), newType));
        }
        completeContainer(runtime, newType, fields);
        return newType;
    }

    /** a field of a container, as a computation makes it: final, public, an empty initializer */
    public static FieldInfo newContainerComponent(Runtime runtime, String name, ParameterizedType type,
                                                  TypeInfo container) {
        FieldInfo fieldInfo = runtime.newFieldInfo(name, false, type, container);
        fieldInfo.builder().addFieldModifier(runtime.fieldModifierFinal())
                .addFieldModifier(runtime.fieldModifierPublic())
                .setInitializer(runtime.newEmptyExpression())
                .computeAccess().commit();
        return fieldInfo;
    }

    /**
     * The second half of {@link #makeContainer}, for a reader that needs the container before its fields: their owner
     * is the container, and their types may name it (the link codec's decoder).
     */
    public static void completeContainer(Runtime runtime, TypeInfo newType, List<FieldInfo> newFields) {
        TypeInfo.Builder builder = newType.builder();
        builder.setSynthetic(true)
                .setTypeNature(TypeNatureEnum.CLASS)
                .setParentClass(runtime.objectParameterizedType())
                .setAccess(runtime.accessPublic());
        newFields.forEach(builder::addField);
        newFields.forEach(fi -> {
            if (fi.type().typeParameter() != null) builder.addOrSetTypeParameter(fi.type().typeParameter());
        });
        builder.commit();
    }

    // package for testing
    int maxMultiplicityFromMethods(TypeInfo typeInfo) {
        return computeMaxMultiplicityFromMethods(typeInfo);
    }

    /*
     A supertype is a container when it is an Iterable or a Map. Only such a supertype hands its hidden content to a
     subtype whose own methods say nothing (#113): timefold's 'Phase<Solution_>', its selectors and AssertJ's asserts
     inherited hidden content from any generic supertype, and the run took 7x as long.
     */
    private boolean isContainer(ParameterizedType superPt) {
        return runtime.isAssignableFrom(iterableType, superPt) || runtime.isAssignableFrom(mapType, superPt);
    }

    private boolean holdsOneOf(ParameterizedType superPt, List<TypeParameter> ours) {
        return superPt.parameters().stream().anyMatch(p -> p.typeParameter() != null && p.arrays() == 0
                                                           && ours.contains(p.typeParameter()));
    }

    private int computeMaxMultiplicityFromMethods(TypeInfo typeInfo) {
        // base for many computations
        if (multi2.contains(typeInfo)) return 2;
        // an Iterator subtype yields many elements too, whatever its own methods return: ListIterator's next() and
        // previous() return one E, which read multiplicity 1, a single §e, so that a modifying call on the iterator
        // reached the list's elements (CodeLaser/maddi-mod#66). Not so for an Iterable subtype: a single-valued one
        // (vavr's Option, Value) stays at what its methods say, like Optional.
        if (runtime.isAssignableFrom(iteratorType, typeInfo.asParameterizedType())) return 2;
        int multiplicity = 0;
        for (MethodInfo methodInfo : typeInfo.constructorsAndMethods()) {
            ParameterizedType returnType = methodInfo.returnType();
            int m = computeMultiplicity(returnType, true);
            multiplicity = Math.max(multiplicity, m);
        }
        if (multiplicity == 0 && !NO_INHERIT_MULTIPLICITY && !typeInfo.typeParameters().isEmpty()) {
            // its own methods say nothing: 'class MyList<E> extends ArrayList<E> { }' (fernflower's VBStyleCollection
            // adds a few, none returning E). It holds what its supertypes hold; without this it had no hidden content,
            // and a for-each over it linked its loop variable to nothing (CodeLaser/maddi-mod#113). A type whose own
            // methods do say (vavr's Option: one T) keeps its own count. Gate NOINHERITMULTIPLICITY
            Stream<ParameterizedType> supers = Stream.concat(
                    Stream.ofNullable(typeInfo.parentClass() == null || typeInfo.parentClass().isJavaLangObject()
                            ? null : typeInfo.parentClass()),
                    typeInfo.interfacesImplemented().stream());
            // only a container supertype that holds one of our own type parameters ('extends ArrayList<E>')
            List<TypeParameter> ours = typeInfo.typeParameters();
            List<TypeParameter> set = SETTER_IN_SUBTYPE ? setByOwnMethods(typeInfo, ours) : List.of();
            multiplicity = supers.filter(pt -> pt.typeInfo() != null
                                               && (isContainer(pt) && holdsOneOf(pt, ours) || holdsOneOf(pt, set)))
                    .map(ParameterizedType::typeInfo)
                    .mapToInt(this::maxMultiplicityFromMethods).max().orElse(0);
        }
        return multiplicity;
    }

    /*
     CodeLaser/maddi-mod#26, on by default since 2026-12-28, opt-out NOSETTERINSUBTYPE: 'interface P<T> { T first(); } interface M<T> extends P<T> { void set(T t); }'.
     M's own methods return no T, and P is no container, so M had no hidden content and what 'm.set(x)' puts in was lost. A type
     with a setter for one of its type parameters holds what the supertype with that parameter holds. Only a setter: a method that
     returns nothing and takes the bare type parameter (one that returns the object, 'M<T> with(T t)', says enough itself).
     timefold's 'Phase<Solution_>', the reason for isContainer (#113), takes a 'SolverScope<Solution_>'. Settable for tests.
     */
    static boolean SETTER_IN_SUBTYPE = !io.codelaser.maddi.modification.link.impl.Gate.isSet("NOSETTERINSUBTYPE");

    private static List<TypeParameter> setByOwnMethods(TypeInfo typeInfo, List<TypeParameter> ours) {
        return typeInfo.methodStream()
                .filter(m -> !m.isStatic() && m.isVoid())
                .flatMap(m -> m.parameters().stream())
                .map(pi -> pi.parameterizedType())
                .filter(pt -> pt.arrays() == 0 && pt.typeParameter() != null && ours.contains(pt.typeParameter()))
                .map(ParameterizedType::typeParameter)
                .distinct().toList();
    }

    private static final boolean NO_INHERIT_MULTIPLICITY =
            io.codelaser.maddi.modification.link.impl.Gate.isSet("NOINHERITMULTIPLICITY");

    private int computeMultiplicity(ParameterizedType parameterizedType, boolean ignoreMethodParameters) {
        int arrays = parameterizedType.arrays();
        if (arrays > 0) {
            int withoutArrays = computeMultiplicity(parameterizedType.copyWithoutArrays(), ignoreMethodParameters);
            return withoutArrays == 0 ? 0 : withoutArrays + arrays;
        }
        if (parameterizedType.typeParameter() != null) {
            return parameterizedType.typeParameter().isMethodTypeParameter() && ignoreMethodParameters ? 0 : 1;
        }
        ParameterizedType wrapped = wrapped(parameterizedType);
        // extra check '!wrapped.equals(parameterizedType)' to avoid infinite recursion
        if (wrapped != null && !wrapped.equals(parameterizedType)) {
            int m = computeMultiplicity(wrapped, ignoreMethodParameters);
            return m == 0 ? 0 : m + 1;
        }
        return hasTypeParametersTestVirtualFields(parameterizedType, new HashSet<>()) ? 1 : 0;
    }

    private boolean hasTypeParametersTestVirtualFields(ParameterizedType pt, Set<ParameterizedType> visited) {
        if (pt.isTypeParameter()) return true;
        TypeInfo typeInfo = pt.typeInfo();
        if (typeInfo == null) return false;
        if (!typeInfo.typeParameters().isEmpty()) return true;
        for (FieldInfo fieldInfo : typeInfo.fields()) {
            if (visited.add(fieldInfo.type()) && hasTypeParametersTestVirtualFields(fieldInfo.type(), visited))
                return true;
        }
        return false;
    }


    public static Set<TypeParameter> collectTypeParametersFromVirtualField(ParameterizedType virtualFieldPt) {
        return collectTypeParametersFromVirtualField(virtualFieldPt, new HashSet<>());
    }

    private static Set<TypeParameter> collectTypeParametersFromVirtualField(ParameterizedType pt,
                                                                            Set<ParameterizedType> visited) {
        if (pt.isTypeParameter()) return Set.of(pt.typeParameter());
        TypeInfo typeInfo = pt.typeInfo();
        if (typeInfo == null) return Set.of();
        Set<TypeParameter> collect = new HashSet<>();
        for (FieldInfo fieldInfo : typeInfo.fields()) {
            if (visited.add(fieldInfo.type())) {
                Set<TypeParameter> recursive = collectTypeParametersFromVirtualField(fieldInfo.type(), visited);
                collect.addAll(recursive);
            }
        }
        return collect;
    }

    private ParameterizedType wrapped(ParameterizedType parameterizedType) {
        if (parameterizedType.isPrimitiveStringClass() || parameterizedType.isVoid()) {
            return null; // saves some more complex tests, frequent!
        }
        TypeInfo typeInfo = parameterizedType.typeInfo();
        if (typeInfo != null) {
            for (TypeInfo m2 : multi2) {
                if (typeInfo.equals(m2.typeInfo()) && parameterizedType.parameters().size() == 1) {
                    return parameterizedType.parameters().getFirst();
                }
                ParameterizedType m2Pt = m2.asParameterizedType();
                if (runtime.isAssignableFrom(m2Pt, parameterizedType)) {
                    var map = genericsHelper.mapInTermsOfParametersOfSuperType(typeInfo, m2Pt);
                    return map.entrySet().stream().findFirst().orElseThrow().getValue();
                }
            }
        }
        return null;
    }


    private boolean sameSetOfTypeParameters(List<TypeParameter> typeParameters, ParameterizedType pt) {
        return pt.extractTypeParameters().equals(typeParameters.stream().collect(Collectors.toUnmodifiableSet()));
    }

    private List<FieldInfo> hiddenContentHierarchy(TypeInfo typeInfo) {
        Stream<ParameterizedType> parentStream = Stream.ofNullable(
                typeInfo.parentClass() == null || typeInfo.parentClass().isJavaLangObject() ? null : typeInfo.parentClass());
        Stream<ParameterizedType> superStream = Stream.concat(parentStream, typeInfo.interfacesImplemented().stream());
        List<FieldInfo> fromHigher = superStream
                .filter(pt -> sameSetOfTypeParameters(typeInfo.typeParameters(), pt))
                .map(ParameterizedType::typeInfo)
                .filter(Objects::nonNull)
                .distinct()
                .flatMap(ti -> hiddenContentHierarchy(ti).stream())
                .toList();

        VfTm vfTmFormal = compute(typeInfo.asParameterizedType(), false);
        FieldInfo formalHiddenContent = vfTmFormal.virtualFields.hiddenContent();
        return Stream.concat(Stream.ofNullable(formalHiddenContent), fromHigher.stream()).toList();
    }

    public FieldInfo newField(String name, ParameterizedType type, TypeInfo owner) {
        // one virtual field per owner, name and type (CanonicalVirtuals)
        String cleanName = VF_CHAR + name.replace(VF_CHAR, "");
        return CanonicalVirtuals.field(runtime, owner, cleanName, type, () -> newFieldKeepName(runtime, cleanName, type, owner));
    }

    // the content of a formal type parameter of its owner: the elements of an Iterable<T> are Iterable's E's
    private FieldInfo newField(String name, ParameterizedType type, TypeInfo owner, TypeParameter formal) {
        String cleanName = VF_CHAR + name.replace(VF_CHAR, "");
        return CanonicalVirtuals.field(runtime, owner, cleanName, type, formal,
                () -> newFieldKeepName(runtime, cleanName, type, owner));
    }

    // the one type parameter of a type whose content a single-parameter hidden content is; none for another type
    private static TypeParameter formal(TypeInfo typeInfo) {
        List<TypeParameter> tps = typeInfo.typeParameters();
        return tps.size() == 1 ? tps.getFirst() : null;
    }

    public static FieldInfo newField(Runtime runtime, String name, ParameterizedType type, TypeInfo owner) {
        String cleanName = VF_CHAR + name.replace(VF_CHAR, "");
        return newFieldKeepName(runtime, cleanName, type, owner);
    }

    /**
     * A virtual field made by a translation: as a computed one is (an empty initializer, committed), as one object
     * serves both (CanonicalVirtuals).
     */
    public static FieldInfo newTranslatedField(Runtime runtime, String name, ParameterizedType type, TypeInfo owner) {
        return newFieldKeepName(runtime, name, type, owner);
    }

    public static FieldInfo newFieldKeepName(Runtime runtime, String name, ParameterizedType type, TypeInfo owner) {
        FieldInfo fi = runtime.newFieldInfo(name, false, type, owner);
        fi.builder().setInitializer(runtime.newEmptyExpression()).commit();
        return fi;
    }

    public record M2(Variable m1, Variable m2) {
    }

    public M2 addModificationFieldEquivalence(Variable from, Variable to) {
        if (!modificationEquivalence(from.parameterizedType(), to.parameterizedType())) return null;
        FieldInfo f1 = newMField(VariableTranslationMap.owner(runtime, from.parameterizedType()));
        FieldReference m1 = runtime.newFieldReference(f1, runtime.newVariableExpression(from), f1.type());
        FieldInfo f2 = newMField(VariableTranslationMap.owner(runtime, to.parameterizedType()));
        FieldReference m2 = runtime.newFieldReference(f2, runtime.newVariableExpression(to), f2.type());
        return new M2(m1, m2);
    }

    /** whether values of these two types, linked as one object, carry a '§m' equivalence */
    public boolean modificationEquivalence(ParameterizedType fromType, ParameterizedType toType) {
        if (Util.needsVirtual(fromType) && Util.needsVirtual(toType)) {
            // FIXME what when one needs virtual, and the other does not? is technically possible;
            Value.Immutable immutableTo = new AnalysisHelper().typeImmutableClass(toType);
            // semantics decision taken (was a long-standing copy-paste bug reading 'to' twice): the pair
            // denotes ONE runtime object (assignment/cast), so a §m pair exists when EITHER static type is
            // mutable — 'set ← 0:r.object' (to-side Object = immutable-HC) still carries set.§m≡0:r.object.§m.
            // Affected pins re-baselined (the old engine emitted these only modification-coupled, at the
            // modifying statement; eager emission is finer, verdict-neutral).
            Value.Immutable immutableFrom = new AnalysisHelper().typeImmutableClass(fromType);
            // NO_VALUE = undecided for this type (camel first contact, TopicLoadBalancer.State): the
            // conservative direction for modification tracking is MUTABLE — emit the §m pair, later
            // refinement absorbs it. min() asserts on NO_VALUE, so short-circuit before it.
            boolean worstMutable = immutableFrom == ValueImpl.ImmutableImpl.NO_VALUE
                                   || immutableTo == ValueImpl.ImmutableImpl.NO_VALUE
                                   || immutableFrom.min(immutableTo).isMutable();
            return worstMutable;
        }
        return false;
    }
}
