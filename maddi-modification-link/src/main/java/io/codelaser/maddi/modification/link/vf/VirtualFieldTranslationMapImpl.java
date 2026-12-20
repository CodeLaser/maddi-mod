package io.codelaser.maddi.modification.link.vf;

import static io.codelaser.maddi.modification.link.vf.VirtualFieldComputer.VF_CHAR;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.info.TypeParameter;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.type.Wildcard;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;
import io.codelaser.maddi.modification.prepwork.variable.VirtualFieldTranslationMap;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;

// uses VariableTranslationMap.translateVariableRecursively()
public class VirtualFieldTranslationMapImpl implements VirtualFieldTranslationMap {

    private final Runtime runtime;
    private final VirtualFieldComputer virtualFieldComputer;
    private final Map<TypeParameter, ParameterizedType> map = new HashMap<>();

    public VirtualFieldTranslationMapImpl(VirtualFieldComputer virtualFieldComputer, Runtime runtime) {
        this.runtime = runtime;
        this.virtualFieldComputer = virtualFieldComputer;
    }

    @Override
    public void put(TypeParameter in, ParameterizedType out) {
        assert in != null;
        assert out != null;
        this.map.put(in, out);
    }

    @Override
    public Stream<Link> upgrade(Link link, Link tLink, FieldReference fr) {
        // upgrade: orElseGet==this.§t ==> orElseGet==this.§xs ==> orElseGet.§xs⊆this.§xs
        Variable ttFrom = runtime.newFieldReference(fr.fieldInfo(),
                runtime.newVariableExpression(tLink.from()),
                fr.fieldInfo().type());
        FieldInfo mFieldFrom = virtualFieldComputer.newMField(VariableTranslationMap.owner(runtime, ttFrom));
        assert !(tLink.from() instanceof FieldReference fr2 && Util.virtual(fr2))
                : "Ensure that §m is never appended to a virtual field itself";
        Variable mFrom = runtime.newFieldReference(mFieldFrom, runtime.newVariableExpression(tLink.from()),
                mFieldFrom.type());
        FieldInfo mFieldTo = virtualFieldComputer.newMField(VariableTranslationMap.owner(runtime, ttFrom));
        Variable toPrimary = Util.primary(tLink.to());
        assert !(toPrimary instanceof FieldReference fr2 && Util.virtual(fr2))
                : "Ensure that §m is never appended to a virtual field itself";
        Variable mTo = runtime.newFieldReference(mFieldTo, runtime.newVariableExpression(toPrimary),
                mFieldTo.type());
        Link mLink = new LinksImpl.LinkImpl(mFrom, LinkNatureImpl.IS_ASSIGNED_FROM, mTo);
        Stream<Link> mStream = Stream.of(mLink); // FIXME conditional on mutable
        LinksImpl.LinkImpl newLink = new LinksImpl.LinkImpl(ttFrom, LinkNatureImpl.IS_SUBSET_OF, tLink.to());
        return Stream.concat(mStream, Stream.of(newLink));
    }

    @Override
    public Variable translateVariable(Variable variable) {
        ParameterizedType pt = variable.parameterizedType();
        if (pt.typeParameter() != null) {
            ParameterizedType out = map.get(pt.typeParameter());
            if (out != null) {
                C c = newTypeNewName(out, pt.arrays(), pt.wildcard());
                return switch (variable) {
                    case ReturnVariable rv when pt.arrays() == 0 && c.newType.arrays() == 0 ->
                            rv.withParameterizedType(c.newType);
                    case ParameterInfo pi when pt.arrays() == 0 -> pi.with(c.newName, c.newType);
                    case FieldReference fr -> handleFieldReference(fr, c.newName, c.newType);
                    default -> variable; // no change
                };
            }
        } else if (variable instanceof FieldReference fr) {
            if (fr.fieldInfo().type().typeInfo() == null) {
                return variable; // e.g. a bare type parameter: does not follow the 'container' scheme
            }
            StringBuilder sbOld = new StringBuilder();
            StringBuilder sbNew = new StringBuilder();
            List<FieldInfo> fields = fr.fieldInfo().type().typeInfo().fields();
            List<FieldInfo> newFields = new ArrayList<>(fields.size());
            boolean change = false;
            TypeInfo owner = owner(fr.scope().parameterizedType());
            for (FieldInfo fieldInfo : fields) {
                TypeParameter tp = fieldInfo.type().typeParameter();
                if (tp != null) {
                    ParameterizedType out = map.get(tp);
                    if (out != null) {
                        C c = newTypeNewName(out, fieldInfo.type().arrays(), fieldInfo.type().wildcard());
                        change = true;
                        FieldInfo newField = CanonicalVirtuals.translatedField(runtime, owner, VF_CHAR + c.newName, c.newType,
                                fieldInfo, () -> VirtualFieldComputer.newTranslatedField(runtime, VF_CHAR + c.newName, c.newType, owner));
                        newFields.add(newField);
                        sbNew.append(newField.simpleName());
                    } else {
                        newFields.add(fieldInfo);
                        sbNew.append(VirtualFieldComputer.baseComponentName(fieldInfo.simpleName()));
                    }
                    // a container's name is made of its components' names without their repeat marks (D2)
                    sbOld.append(VirtualFieldComputer.baseComponentName(fieldInfo.simpleName()));
                } else {
                    return variable;// does not follow the 'container' scheme
                }
            }
            String old = VF_CHAR + sbOld.toString().replace(VF_CHAR, "");
            String oldName = old + "s".repeat(fr.parameterizedType().arrays());
            if (change && fr.fieldInfo().name().equals(oldName)) {
                // ok we can make a new contain, with the new name, and the translated fields
                String cleanNew = sbNew.toString().replace(VF_CHAR, "");
                String typeName = cleanNew.toUpperCase();
                TypeInfo container = CanonicalVirtuals.translatedContainer(runtime, fr.fieldInfo().owner(), typeName, newFields,
                        () -> VirtualFieldComputer.makeContainer(runtime, fr.fieldInfo().owner(), typeName, newFields),
                        () -> VirtualFieldComputer.makeComputedContainer(runtime, fr.fieldInfo().owner(), typeName,
                                newFields));
                ParameterizedType containerPt = runtime.newParameterizedType(container, fr.parameterizedType().arrays());
                String newName = cleanNew + "s".repeat(fr.parameterizedType().arrays());
                FieldInfo newField = CanonicalVirtuals.translatedField(runtime, owner, VF_CHAR + newName, containerPt,
                        fr.fieldInfo(), () -> VirtualFieldComputer.newTranslatedField(runtime, VF_CHAR + newName, containerPt, owner));
                return runtime.newFieldReference(newField, fr.scope(), newField.type());
            }
        }
        return variable; // no change
    }

    private C newTypeNewName(ParameterizedType out, int arrays, Wildcard wildcard) {
        int newArrays = arrays + out.arrays();
        String newName;
        ParameterizedType newType;
        if (out.typeParameter() != null) {
            TypeParameter newTp = out.typeParameter();
            newName = VirtualFieldComputer.hiddenContentBaseName(newTp.simpleName()) + "s".repeat(newArrays);
            newType = runtime.newParameterizedType(newTp, newArrays, wildcard);
        } else if (out.typeInfo() != null && Util.isContainerType(out.typeInfo())) {
            newName = VirtualFieldComputer.hiddenContentBaseName(out.typeInfo().simpleName()) + "s".repeat(newArrays);
            newType = out.typeInfo().asSimpleParameterizedType().copyWithArrays(newArrays);
        } else {
            // concrete type
            newName = VirtualFieldComputer.VF_CONCRETE + "s".repeat(newArrays);
            newType = out.copyWithArrays(newArrays);
        }
        return new C(newName, newType);
    }

    private record C(String newName, ParameterizedType newType) {
    }


    /*
     #200 (opt-out NOCOMPONENTBYINDEX): a component of a translated container is the container's own component at the same index,
     named by the container's layout. Map.Entry<String, String>: 'e.§kv.§v' became 'e.§<$$>.§$', a variable other than
     'e.§<$$>.§$' from '§k' (position identity) but with its name, and the vertex table keys vertices by name: K's and
     V's content were one vertex. The container calls them '§$' and '§$~2'.
     */
    // default since 12-20; opt-out NOCOMPONENTBYINDEX
    private static final boolean COMPONENT_BY_INDEX =
            !io.codelaser.maddi.modification.link.impl.Gate.isSet("NOCOMPONENTBYINDEX");

    // default since 12-21, opt-out NOCOMPONENTKEEP. On Guava ArrayTable.<init> gains 'rowKeys.§ts ≥ columnKeyToIndex
    // .singleKey' and '≥ rowKeyToIndex.singleValue': links that were there before through the twins (8 from rowKeys
    // into columnKeyToIndex, 19 to RegularImmutableMap.EMPTY), the shared empty constants joining all the tables' maps
    private static final boolean COMPONENT_KEEP = !io.codelaser.maddi.modification.link.impl.Gate.isSet("NOCOMPONENTKEEP");

    private static boolean keepsComponent(FieldReference fr, Expression tScope) {
        TypeInfo oldContainer = fr.fieldInfo().owner();
        if (oldContainer == null || !Util.isContainerType(oldContainer) || !oldContainer.fields().contains(fr.fieldInfo())) {
            return false;
        }
        TypeInfo newContainer = tScope.parameterizedType().typeInfo();
        return newContainer == null || newContainer == oldContainer || !Util.isContainerType(newContainer);
    }

    private FieldInfo componentByIndex(FieldReference fr, Expression tScope, ParameterizedType newType) {
        TypeInfo oldContainer = fr.fieldInfo().owner();
        TypeInfo newContainer = tScope.parameterizedType().typeInfo();
        if (oldContainer == null || newContainer == null || newContainer == oldContainer
            || !Util.isContainerType(oldContainer) || !Util.isContainerType(newContainer)) {
            return null;
        }
        List<FieldInfo> oldFields = oldContainer.fields();
        List<FieldInfo> newFields = newContainer.fields();
        int index = oldFields.indexOf(fr.fieldInfo());
        if (index < 0 || oldFields.size() != newFields.size()) return null;
        FieldInfo component = newFields.get(index);
        // #258: containers of one identity are one layout; a position is a position whatever type the translation gives
        // it ('Map.§E$.§e' onto 'SingletonImmutableList.§E$', both [§e:E, §$:Integer]: E -> R made a twin '§r')
        if (COMPONENT_KEEP && oldContainer.identity() != null && oldContainer.identity().equals(newContainer.identity())) {
            return component;
        }
        return component.type().equals(newType) ? component : null;
    }

    private FieldReference handleFieldReference(FieldReference fr, String newName, ParameterizedType newType) {
        if (COMPONENT_BY_INDEX) {
            Expression tScope = fr.scope().translate(this);
            FieldInfo component = componentByIndex(fr, tScope, newType);
            if (component != null) {
                return runtime.newFieldReference(component, tScope, COMPONENT_KEEP ? newType : component.type());
            }
            // #258 (opt-out NOCOMPONENTKEEP): a component of a container that stays that container (or is not
            // retyped to another one) stays that component, with the translated type. The fallback below made a
            // field named after the new type beside the components: 'SingletonImmutableList.§E$' = [§e:E, §$:Integer]
            // got a third field '§r' for 'E -> R', a second variable for position 0.
            if (COMPONENT_KEEP && keepsComponent(fr, tScope)) {
                return runtime.newFieldReference(fr.fieldInfo(), tScope, newType);
            }
        }
        TypeInfo owner = owner(fr.scope().parameterizedType());
        String cleanName = newName.replace(VF_CHAR, "");
        FieldInfo newFieldInfo = CanonicalVirtuals.translatedField(runtime, owner, VF_CHAR + cleanName, newType,
                fr.fieldInfo(), () -> VirtualFieldComputer.newTranslatedField(runtime, VF_CHAR + cleanName, newType, owner));
        Expression tScope = fr.scope().translate(this);
        if (COMPONENT_TRAP) componentTrap(fr, tScope, newFieldInfo, newType);
        if (TWIN_TRAP && Util.isContainerType(owner) && !owner.fields().contains(newFieldInfo)) twinTrap(fr, tScope, owner, newFieldInfo);
        return runtime.newFieldReference(newFieldInfo, tScope, newType);
    }

    // TWINTRAP (#258, diagnostic): the fallback made a field on a container beside its components
    private static final boolean TWIN_TRAP = io.codelaser.maddi.modification.link.impl.Gate.isSet("TWINTRAP");

    private static void twinTrap(FieldReference fr, Expression tScope, TypeInfo owner, FieldInfo made) {
        String key = "TWIN " + owner.fullyQualifiedName() + "." + made.name() + " from " + fr.fieldInfo().owner().fullyQualifiedName()
                     + "." + fr.fieldInfo().name();
        if (!TRAPPED.add(key)) return;
        StringBuilder sb = new StringBuilder("TWINTRAP " + key + " | owner fields "
                + owner.fields().stream().map(f -> f.name() + ":" + f.type()).toList() + " identity " + owner.identity()
                + " | old field owner fields " + fr.fieldInfo().owner().fields().stream().map(f -> f.name() + ":" + f.type()).toList()
                + " identity " + fr.fieldInfo().owner().identity() + " | old " + fr + " : " + fr.scope().parameterizedType()
                + " | new scope " + tScope + " : " + tScope.parameterizedType() + " | translation " + MAP_DUMP.apply(fr));
        StackTraceElement[] st = new Throwable().getStackTrace();
        for (int i = 2; i < Math.min(st.length, 14); i++) sb.append("\n    at ").append(st[i]);
        System.out.println(sb);
    }

    private static final java.util.function.Function<FieldReference, String> MAP_DUMP = fr -> "";

    // COMPONENTTRAP (#258, diagnostic): a field named by its type, made on a translated scope that is a container
    private static final boolean COMPONENT_TRAP = io.codelaser.maddi.modification.link.impl.Gate.isSet("COMPONENTTRAP");
    private static final java.util.Set<String> TRAPPED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void componentTrap(FieldReference fr, Expression tScope, FieldInfo newField, ParameterizedType newType) {
        TypeInfo newContainer = tScope.parameterizedType().typeInfo();
        if (newContainer == null || !Util.isContainerType(newContainer) || newContainer.fields().contains(newField)) return;
        String key = fr.fieldInfo().owner() + "." + fr.fieldInfo().name() + " -> " + newContainer + "." + newField.name();
        if (!TRAPPED.add(key)) return;
        StringBuilder sb = new StringBuilder("COMPONENTTRAP " + key + " | old " + fr + " : "
                + fr.scope().parameterizedType().detailedString() + " | new scope " + tScope + " : "
                + tScope.parameterizedType().detailedString() + " | newType " + newType.detailedString()
                + " | container fields " + newContainer.fields().stream().map(f -> f.name() + ":" + f.type().detailedString()).toList());
        StackTraceElement[] st = new Throwable().getStackTrace();
        for (int i = 2; i < Math.min(st.length, 14); i++) sb.append("\n    at ").append(st[i]);
        System.out.println(sb);
    }

    @Override
    public Variable translateVariableRecursively(Variable variable) {
        return VariableTranslationMap.translateVariableRecursively(runtime, this, variable);
    }

    @Override
    public boolean isEmpty() {
        return map.isEmpty();
    }

    @Override
    public String toString() {
        return map.entrySet().stream()
                .map(e -> e.getKey().toStringWithTypeBounds()
                          + " --> " + nice(e.getValue()))
                .sorted()
                .collect(Collectors.joining("\n"));
    }

    private static String nice(ParameterizedType pt) {
        if (pt.typeParameter() != null) {
            String dim = pt.arrays() == 0 ? "" : " dim " + pt.arrays();
            return pt.typeParameter().toStringWithTypeBounds() + dim;
        }
        return pt.detailedString();
    }

    private TypeInfo owner(ParameterizedType pt) {
        if (pt.typeParameter() != null) {
            return pt.typeParameter().typeInfo();
        }
        if (pt.typeInfo() != null) {
            return pt.typeInfo();
        }
        return runtime.objectTypeInfo();
    }
}
