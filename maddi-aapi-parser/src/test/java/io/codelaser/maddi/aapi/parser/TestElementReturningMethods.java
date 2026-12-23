
package io.codelaser.maddi.aapi.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl.IndependentImpl;

/**
 * Static JDK methods that return an element of their argument, or an array of its elements, say so (maddi#274):
 * without it, a modification of the result is not a modification of the argument's elements.
 */
public class TestElementReturningMethods extends CommonTest {

    @DisplayName("the source's hidden content is linked to the return value")
    @Test
    public void linkedToReturnValue() {
        assertEquals(Map.of("max", 2, "min", 2), linked(Collections.class, "max", "min"));
        assertEquals(Map.of("copyOf", 2, "copyOfRange", 2), linked(Arrays.class, "copyOf", "copyOfRange"));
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
