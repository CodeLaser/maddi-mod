package io.codelaser.maddi.modification.link.impl.large;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.modification.link.impl.TestGraphGrowthWithinMethod;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/*
 A distillation of the shape that takes langchain4j's JsonSchemaElementJsonUtils.toMap and fromMap over the
 work ceiling (notes section 38): a sealed family of schema nodes with builders, written to and read back from
 a JSON tree held as Map<String, Object>. toMap dispatches on the node type into helpers that call it back for
 the children; fromMap reads the map by key, casts the values to maps and lists, recurses in lambdas, and feeds
 builders. The names are ours; the statements follow the original.
 */
public class TestSchemaMapRoundTripBench extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                interface Elem { String description(); }
                static class Str implements Elem {
                    private final String description;
                    Str(SB b) { this.description = b.description; }
                    public String description() { return description; }
                    static SB builder() { return new SB(); }
                    static class SB { String description; SB description(String d) { this.description = d; return this; } Str build() { return new Str(this); } }
                }
                static class Num implements Elem {
                    private final String description;
                    Num(NB b) { this.description = b.description; }
                    public String description() { return description; }
                    static NB builder() { return new NB(); }
                    static class NB { String description; NB description(String d) { this.description = d; return this; } Num build() { return new Num(this); } }
                }
                static class Int implements Elem {
                    private final String description;
                    Int(IB b) { this.description = b.description; }
                    public String description() { return description; }
                    static IB builder() { return new IB(); }
                    static class IB { String description; IB description(String d) { this.description = d; return this; } Int build() { return new Int(this); } }
                }
                static class Bool implements Elem {
                    private final String description;
                    Bool(BB b) { this.description = b.description; }
                    public String description() { return description; }
                    static BB builder() { return new BB(); }
                    static class BB { String description; BB description(String d) { this.description = d; return this; } Bool build() { return new Bool(this); } }
                }
                static class Nul implements Elem {
                    public String description() { return null; }
                }
                static class En implements Elem {
                    private final String description; private final List<String> values;
                    En(EB b) { this.description = b.description; this.values = new ArrayList<>(b.values); }
                    public String description() { return description; }
                    List<String> values() { return values; }
                    static EB builder() { return new EB(); }
                    static class EB { String description; List<String> values;
                        EB description(String d) { this.description = d; return this; }
                        EB values(List<String> v) { this.values = v; return this; }
                        En build() { return new En(this); } }
                }
                static class Ref implements Elem {
                    private final String reference;
                    Ref(String r) { this.reference = r; }
                    public String description() { return null; }
                    String reference() { return reference; }
                }
                static class Raw implements Elem {
                    private final String schema;
                    Raw(String s) { this.schema = s; }
                    public String description() { return null; }
                    String schema() { return schema; }
                    static Raw from(String s) { return new Raw(s); }
                }
                static class Arr implements Elem {
                    private final String description; private final Elem items;
                    Arr(AB b) { this.description = b.description; this.items = b.items; }
                    public String description() { return description; }
                    Elem items() { return items; }
                    static AB builder() { return new AB(); }
                    static class AB { String description; Elem items;
                        AB description(String d) { this.description = d; return this; }
                        AB items(Elem e) { this.items = e; return this; }
                        Arr build() { return new Arr(this); } }
                }
                static class AnyOf implements Elem {
                    private final String description; private final List<Elem> anyOf;
                    AnyOf(YB b) { this.description = b.description; this.anyOf = new ArrayList<>(b.anyOf); }
                    public String description() { return description; }
                    List<Elem> anyOf() { return anyOf; }
                    static YB builder() { return new YB(); }
                    static class YB { String description; List<Elem> anyOf;
                        YB description(String d) { this.description = d; return this; }
                        YB anyOf(List<Elem> l) { this.anyOf = l; return this; }
                        AnyOf build() { return new AnyOf(this); } }
                }
                static class Obj implements Elem {
                    private final String description;
                    private final Map<String, Elem> properties;
                    private final List<String> required;
                    private final Boolean additional;
                    private final Map<String, Elem> definitions;
                    Obj(OB b) {
                        this.description = b.description;
                        this.properties = new LinkedHashMap<>(b.properties);
                        this.required = b.required == null ? null : new ArrayList<>(b.required);
                        this.additional = b.additional;
                        this.definitions = b.definitions == null ? null : new LinkedHashMap<>(b.definitions);
                    }
                    public String description() { return description; }
                    Map<String, Elem> properties() { return properties; }
                    List<String> required() { return required; }
                    Boolean additional() { return additional; }
                    Map<String, Elem> definitions() { return definitions; }
                    static OB builder() { return new OB(); }
                    static class OB {
                        String description;
                        final Map<String, Elem> properties = new LinkedHashMap<>();
                        List<String> required; Boolean additional; Map<String, Elem> definitions;
                        OB description(String d) { this.description = d; return this; }
                        OB addProperties(Map<String, Elem> p) { this.properties.putAll(p); return this; }
                        OB required(List<String> r) { this.required = r; return this; }
                        OB additional(Boolean a) { this.additional = a; return this; }
                        OB definitions(Map<String, Elem> d) { this.definitions = d; return this; }
                        Obj build() { return new Obj(this); }
                    }
                }

                private static final Set<String> STRING_KEYS = Set.of("type", "description");
                private static final Set<String> OBJECT_KEYS = Set.of("type", "description", "properties", "required", "additionalProperties", "$defs");
                private static final Set<String> ARRAY_KEYS = Set.of("type", "description", "items");
                private static final Set<String> ENUM_KEYS = Set.of("type", "description", "enum");
                private static final Set<String> ANYOF_KEYS = Set.of("anyOf", "description");
                private static final Set<String> REF_KEYS = Set.of("$ref");

                static String toJson(Object o) { return String.valueOf(o); }
                static <T> T fromJson(String s, Class<T> c) { return null; }

                public static Map<String, Object> toMap(Elem element) {
                    Objects.requireNonNull(element);
                    if (element instanceof Obj obj) return objToMap(obj);
                    if (element instanceof Arr arr) return arrToMap(arr);
                    if (element instanceof AnyOf anyOf) return anyOfToMap(anyOf);
                    if (element instanceof En en) {
                        Map<String, Object> map = typed("string", en.description());
                        map.put("enum", new ArrayList<>(en.values()));
                        return map;
                    }
                    if (element instanceof Str s) return typed("string", s.description());
                    if (element instanceof Int i) return typed("integer", i.description());
                    if (element instanceof Num n) return typed("number", n.description());
                    if (element instanceof Bool b) return typed("boolean", b.description());
                    if (element instanceof Nul) return typed("null", null);
                    if (element instanceof Ref ref) {
                        Map<String, Object> map = new LinkedHashMap<>();
                        if (ref.reference() != null) {
                            map.put("$ref", "#/$defs/" + ref.reference());
                        }
                        return map;
                    }
                    if (element instanceof Raw raw) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> map = fromJson(raw.schema(), Map.class);
                        return map;
                    }
                    throw new IllegalArgumentException("Unknown type: " + element.getClass());
                }

                private static Map<String, Object> typed(String type, String description) {
                    Map<String, Object> map = new LinkedHashMap<>();
                    map.put("type", type);
                    if (description != null) {
                        map.put("description", description);
                    }
                    return map;
                }

                private static Map<String, Object> objToMap(Obj obj) {
                    Map<String, Object> map = new LinkedHashMap<>();
                    map.put("type", "object");
                    if (obj.description() != null) {
                        map.put("description", obj.description());
                    }
                    if (obj.properties() != null && !obj.properties().isEmpty()) {
                        Map<String, Object> properties = new LinkedHashMap<>();
                        obj.properties().forEach((name, schema) -> properties.put(name, toMap(schema)));
                        map.put("properties", properties);
                    }
                    if (obj.required() != null && !obj.required().isEmpty()) {
                        map.put("required", new ArrayList<>(obj.required()));
                    }
                    if (obj.additional() != null) {
                        map.put("additionalProperties", obj.additional());
                    }
                    if (obj.definitions() != null && !obj.definitions().isEmpty()) {
                        Map<String, Object> defs = new LinkedHashMap<>();
                        obj.definitions().forEach((name, schema) -> defs.put(name, toMap(schema)));
                        map.put("$defs", defs);
                    }
                    return map;
                }

                private static Map<String, Object> arrToMap(Arr arr) {
                    Map<String, Object> map = new LinkedHashMap<>();
                    map.put("type", "array");
                    if (arr.description() != null) {
                        map.put("description", arr.description());
                    }
                    if (arr.items() != null) {
                        map.put("items", toMap(arr.items()));
                    }
                    return map;
                }

                private static Map<String, Object> anyOfToMap(AnyOf anyOf) {
                    Map<String, Object> map = new LinkedHashMap<>();
                    if (anyOf.description() != null) {
                        map.put("description", anyOf.description());
                    }
                    List<Map<String, Object>> schemas = new ArrayList<>(anyOf.anyOf().size());
                    anyOf.anyOf().forEach(s -> schemas.add(toMap(s)));
                    map.put("anyOf", schemas);
                    return map;
                }

                @SuppressWarnings("unchecked")
                public static Elem fromMap(Map<String, Object> map) {
                    Objects.requireNonNull(map);
                    if (map.containsKey("$ref")) {
                        Object refObj = map.get("$ref");
                        if (!(refObj instanceof String ref)) {
                            throw new IllegalArgumentException("must be a string, but was: " + className(refObj));
                        }
                        if (!ref.startsWith("#/$defs/") || !isRepresentable(map, REF_KEYS)) {
                            return rawFallback(map);
                        }
                        String reference = ref.substring("#/$defs/".length());
                        return new Ref(reference);
                    }
                    if (map.containsKey("anyOf")) {
                        Object anyOfObj = map.get("anyOf");
                        if (!(anyOfObj instanceof List)) {
                            throw new IllegalArgumentException("must be a list, but was: " + className(anyOfObj));
                        }
                        if (!isRepresentable(map, ANYOF_KEYS)) {
                            return rawFallback(map);
                        }
                        List<?> anyOfList = (List<?>) anyOfObj;
                        List<Elem> anyOf = new ArrayList<>(anyOfList.size());
                        for (Object element : anyOfList) {
                            if (!(element instanceof Map)) {
                                throw new IllegalArgumentException("must be objects, but found: " + className(element));
                            }
                            anyOf.add(fromMap((Map<String, Object>) element));
                        }
                        return AnyOf.builder().description(optionalString(map, "description")).anyOf(anyOf).build();
                    }
                    if (map.containsKey("enum")) {
                        Object enumObj = map.get("enum");
                        if (!(enumObj instanceof List<?> enumList)) {
                            throw new IllegalArgumentException("must be a list, but was: " + className(enumObj));
                        }
                        Object enumTypeObj = map.get("type");
                        if (!isRepresentable(map, ENUM_KEYS) || !allStrings(enumList)
                                || (enumTypeObj != null && !"string".equals(enumTypeObj))) {
                            return rawFallback(map);
                        }
                        List<String> enumValues = requireStringList("enum", enumList);
                        return En.builder().description(optionalString(map, "description")).values(enumValues).build();
                    }
                    Object typeObj = map.get("type");
                    if (!(typeObj instanceof String type)) {
                        return rawFallback(map);
                    }
                    return switch (type) {
                        case "string" -> isRepresentable(map, STRING_KEYS)
                                ? Str.builder().description(optionalString(map, "description")).build()
                                : rawFallback(map);
                        case "number" -> isRepresentable(map, STRING_KEYS)
                                ? Num.builder().description(optionalString(map, "description")).build()
                                : rawFallback(map);
                        case "integer" -> isRepresentable(map, STRING_KEYS)
                                ? Int.builder().description(optionalString(map, "description")).build()
                                : rawFallback(map);
                        case "boolean" -> isRepresentable(map, STRING_KEYS)
                                ? Bool.builder().description(optionalString(map, "description")).build()
                                : rawFallback(map);
                        case "null" -> isRepresentable(map, REF_KEYS) ? new Nul() : rawFallback(map);
                        case "object" -> {
                            if (!isRepresentable(map, OBJECT_KEYS)) {
                                yield rawFallback(map);
                            }
                            Object additionalProps = map.get("additionalProperties");
                            if (additionalProps != null && !(additionalProps instanceof Boolean)) {
                                yield rawFallback(map);
                            }
                            Obj.OB builder = Obj.builder().description(optionalString(map, "description"));
                            Object propertiesObj = map.get("properties");
                            if (propertiesObj instanceof Map) {
                                Map<String, Object> properties = (Map<String, Object>) propertiesObj;
                                Map<String, Elem> schemaProperties = new LinkedHashMap<>();
                                properties.forEach((name, propValue) -> {
                                    if (!(propValue instanceof Map)) {
                                        throw new IllegalArgumentException("Property " + name + " must be an object, but was: " + className(propValue));
                                    }
                                    schemaProperties.put(name, fromMap((Map<String, Object>) propValue));
                                });
                                builder.addProperties(schemaProperties);
                            } else if (propertiesObj != null) {
                                throw new IllegalArgumentException("must be an object, but was: " + className(propertiesObj));
                            }
                            Object requiredObj = map.get("required");
                            if (requiredObj instanceof List) {
                                builder.required(requireStringList("required", (List<?>) requiredObj));
                            } else if (requiredObj != null) {
                                throw new IllegalArgumentException("must be a list, but was: " + className(requiredObj));
                            }
                            if (additionalProps instanceof Boolean) {
                                builder.additional((Boolean) additionalProps);
                            }
                            Object defsObj = map.get("$defs");
                            if (defsObj instanceof Map) {
                                Map<String, Object> defs = (Map<String, Object>) defsObj;
                                Map<String, Elem> definitions = new LinkedHashMap<>();
                                defs.forEach((name, defValue) -> {
                                    if (!(defValue instanceof Map)) {
                                        throw new IllegalArgumentException("Definition " + name + " must be an object, but was: " + className(defValue));
                                    }
                                    definitions.put(name, fromMap((Map<String, Object>) defValue));
                                });
                                builder.definitions(definitions);
                            } else if (defsObj != null) {
                                throw new IllegalArgumentException("must be an object, but was: " + className(defsObj));
                            }
                            yield builder.build();
                        }
                        case "array" -> {
                            if (!isRepresentable(map, ARRAY_KEYS)) {
                                yield rawFallback(map);
                            }
                            Arr.AB builder = Arr.builder().description(optionalString(map, "description"));
                            Object itemsObj = map.get("items");
                            if (itemsObj instanceof Map) {
                                builder.items(fromMap((Map<String, Object>) itemsObj));
                            } else if (itemsObj != null) {
                                throw new IllegalArgumentException("must be an object, but was: " + className(itemsObj));
                            }
                            yield builder.build();
                        }
                        default -> rawFallback(map);
                    };
                }

                private static boolean isRepresentable(Map<String, Object> map, Set<String> allowedKeys) {
                    return allowedKeys.containsAll(map.keySet()) && !hasNullValue(map);
                }
                private static boolean hasNullValue(Map<String, Object> map) {
                    for (Object value : map.values()) {
                        if (value == null) return true;
                    }
                    return false;
                }
                private static Raw rawFallback(Map<String, Object> map) { return Raw.from(toJson(map)); }
                private static boolean allStrings(List<?> list) { return list.stream().allMatch(String.class::isInstance); }
                private static String optionalString(Map<String, Object> map, String field) {
                    Object value = map.get(field);
                    if (value == null) {
                        return null;
                    }
                    if (!(value instanceof String)) {
                        throw new IllegalArgumentException(field + " must be a string, but was: " + className(value));
                    }
                    return (String) value;
                }
                private static String className(Object obj) { return obj == null ? "null" : obj.getClass().getSimpleName(); }
                private static List<String> requireStringList(String fieldName, List<?> list) {
                    List<String> result = new ArrayList<>(list.size());
                    for (Object element : list) {
                        if (!(element instanceof String)) {
                            throw new IllegalArgumentException(fieldName + " elements must be strings, but found: " + className(element));
                        }
                        result.add((String) element);
                    }
                    return result;
                }

                // a caller, as ToolSpecificationJsonUtils.fromJson: reads a map, converts a part, checks the kind
                @SuppressWarnings("unchecked")
                public static Obj parameters(String json) {
                    Map<String, Object> map = fromJson(json, Map.class);
                    Object parametersObj = map.get("parameters");
                    if (parametersObj instanceof Map) {
                        Map<String, Object> parametersMap = (Map<String, Object>) parametersObj;
                        Elem element = fromMap(parametersMap);
                        if (element instanceof Obj objectSchema) {
                            return objectSchema;
                        }
                        throw new IllegalArgumentException("must be an object schema, but was: " + element.getClass().getSimpleName());
                    }
                    return null;
                }
                public static Elem roundTrip(Elem e) { return fromMap(toMap(e)); }
            }
            """;

    @DisplayName("sizes and work of the schema-to-map round trip")
    @Test
    public void bench() {
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(x);
        LinkComputerImpl tlc = new LinkComputerImpl(javaInspector);
        tlc.recordWork();
        tlc.doPrimaryType(x);
        System.out.print(TestGraphGrowthWithinMethod.growth(x, tlc));
        // today, link-only: toMap 76 vertices, 1,650 pairs, 150K to 460K work; fromMap 100, 1,170 to 1,360, 280K to 340K
        tlc.workOf().forEach((method, w) -> {
            org.junit.jupiter.api.Assertions.assertFalse(w.tripped(), method);
            org.junit.jupiter.api.Assertions.assertTrue(w.work() < 2_000_000, method + " work " + w.work());
        });
    }
}
