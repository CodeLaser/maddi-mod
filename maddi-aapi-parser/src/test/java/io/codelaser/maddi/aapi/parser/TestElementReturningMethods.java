
package io.codelaser.maddi.aapi.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl.IndependentImpl;

/**
 * Static JDK methods that return their argument, an element of it, or a copy with its elements, say so (maddi#274):
 * without it, a modification of the result is not a modification of the argument's elements.
 */
public class TestElementReturningMethods extends CommonTest {

    @DisplayName("the source's hidden content is linked to the return value")
    @Test
    public void linkedToReturnValue() {
        assertEquals(Map.of("max", 2, "min", 2), linked(Collections.class, "max", "min"));
        assertEquals(Map.of("copyOf", 2, "copyOfRange", 2), linked(Arrays.class, "copyOf", "copyOfRange"));
    }

    @DisplayName("the argument itself, or its elements, are in the result")
    @Test
    public void hiddenContentShared() {
        assertTrue(parameter(Objects.class, "requireNonNullElse", 1).isIndependentHc()); // the default object
        assertTrue(parameter(Collections.class, "list", 0).isIndependentHc());
    }

    private Value.Independent parameter(Class<?> clazz, String name, int index) {
        return compiledTypesManager().typeIfLoaded(clazz).methods().stream().filter(m -> name.equals(m.name()))
                .findFirst().orElseThrow().parameters().get(index).analysis()
                .getOrDefault(PropertyImpl.INDEPENDENT_PARAMETER, IndependentImpl.INDEPENDENT);
    }

    /** Per name, the number of overloads on a reference type; each must be linked. */
    private Map<String, Integer> linked(Class<?> clazz, String... names) {
        List<MethodInfo> methods = compiledTypesManager().typeIfLoaded(clazz).methods().stream()
                .filter(m -> List.of(names).contains(m.name()) && !m.typeParameters().isEmpty()).toList();
        for (MethodInfo m : methods) {
            assertFalse(m.parameters().getFirst().analysis().getOrDefault(PropertyImpl.INDEPENDENT_PARAMETER, IndependentImpl.INDEPENDENT)
                    .linkToParametersReturnValue().isEmpty(), m.fullyQualifiedName());
        }
        return methods.stream().collect(Collectors.toMap(MethodInfo::name, _ -> 1, Integer::sum));
    }
}
