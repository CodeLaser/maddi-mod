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

package io.codelaser.maddi.modification.link.vf;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;

/**
 * A census of names that stand for more than one thing: distinct field objects with one fully qualified name, and the
 * field references that are equal by name although their fields differ. A diagnostic, no behaviour change.
 * <p>
 * Gate {@code VFNAMECHECK=<file>}: during an analysis ({@link CanonicalVirtuals#beginAnalysis()}), every virtual
 * field and container {@link CanonicalVirtuals} gives out, and every field reference in a link graph (its scope chain
 * included; observed in the graph, not at construction: a static hook on the CST's FieldReferenceImpl made the
 * eventual analysis of the CST lose 191 types, 2026-12-03), is recorded by name; when
 * the last analysis ends, the names with more than one object are classified by what differs between the objects
 * (origin, owner, owner object, type, type object) and appended to the file, with a length histogram of the
 * reference names.
 */
public final class VirtualNameCensus {
    static final String OUT = System.getenv("VFNAMECHECK");
    public static final boolean ON = OUT != null && !OUT.isBlank();
    private static final int MAX_PER_NAME = 8;
    private static final int[] BUCKETS = {32, 64, 128, 256, 512, 1024, 4096, 16384};

    private static final String[] FIELD_ATTRIBUTES = {"origin", "owner", "ownerObject", "type", "typeObject",
            "static", "typeParameter", "typeHash"};
    private static final String[] CONTAINER_ATTRIBUTES = {"origin", "enclosing", "enclosingObject", "fields"};

    // a name's distinct objects (identity), each with its attributes; at most MAX_PER_NAME kept, all counted
    private static final class Entry {
        final IdentityHashMap<Object, String[]> objects = new IdentityHashMap<>();
        long uses;
        int distinct;
    }

    private static final Map<Object, Entry> DEFINITIONS = new ConcurrentHashMap<>();
    private static final Map<Object, Entry> REFERENCES = new ConcurrentHashMap<>();
    private static final LongAdder[] LENGTH_USES = newAdders();

    // a field reference's name within the method being linked (null outside one): only there can two references meet
    private record InMethod(MethodInfo method, String name) {
        @Override
        public String toString() {
            return name + "   in " + (method == null ? "-" : method.fullyQualifiedName());
        }
    }

    private VirtualNameCensus() {
    }

    private static LongAdder[] newAdders() {
        LongAdder[] a = new LongAdder[BUCKETS.length + 1];
        for (int i = 0; i < a.length; i++) a[i] = new LongAdder();
        return a;
    }

    private static int bucket(int length) {
        for (int i = 0; i < BUCKETS.length; i++) if (length < BUCKETS[i]) return i;
        return BUCKETS.length;
    }

    static void begin() {
        // nothing to install: references are recorded where the link engine holds them (references(..))
    }

    /** the variables of a link graph just built: every field reference among them and in their scope chains */
    public static void references(java.util.Collection<? extends Variable> variables) {
        for (Variable v : variables) reference(v, 0);
        if (CanonicalVirtuals.IDENT) views(variables);
    }

    /*
     VFIDENT: what the active equality does on one scope. MERGED: distinct field objects (distinct definitions) that
     compare equal: every one must be one position seen twice, or equality confounds two things. SPLIT: two
     hidden-content fields of one owner on one scope that compare different: one position seen two ways, kept apart
     (a link between them can be lost). Keyed by the names and types involved; a sample method each.
     */
    private static final Map<String, long[]> MERGED_VIEWS = new ConcurrentHashMap<>();
    private static final Map<String, long[]> SPLIT_VIEWS = new ConcurrentHashMap<>();
    private static final Map<String, String> VIEW_SAMPLES = new ConcurrentHashMap<>();

    private static void views(java.util.Collection<? extends Variable> variables) {
        java.util.Set<FieldReference> refs = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Variable v : variables) collect(v, refs, 0);
        // scope -> identity -> the field objects with it; scope+owner -> hidden-content identities
        Map<Variable, Map<Object, java.util.Set<FieldInfo>>> byIdentity = new java.util.HashMap<>();
        Map<List<Object>, Map<Object, FieldInfo>> hidden = new java.util.HashMap<>();
        for (FieldReference fr : refs) {
            FieldInfo fi = fr.fieldInfo();
            Object identity = fi.identity();
            if (identity == null || fr.scopeVariable() == null) continue;
            byIdentity.computeIfAbsent(fr.scopeVariable(), _ -> new java.util.HashMap<>())
                    .computeIfAbsent(identity, _ -> java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()))
                    .add(fi);
            if ("hc".equals(kind(fi))) {
                hidden.computeIfAbsent(List.of(fr.scopeVariable(), fi.owner()), _ -> new java.util.HashMap<>())
                        .putIfAbsent(identity, fi);
            }
        }
        MethodInfo method = LinkComputerImpl.currentMethod();
        for (Map<Object, java.util.Set<FieldInfo>> m : byIdentity.values()) {
            for (java.util.Set<FieldInfo> fields : m.values()) {
                if (fields.size() > 1) view(MERGED_VIEWS, " = ", fields, method);
            }
        }
        for (Map<Object, FieldInfo> m : hidden.values()) {
            if (m.size() > 1) view(SPLIT_VIEWS, " | ", m.values(), method);
        }
    }

    private static void collect(Variable v, java.util.Set<FieldReference> refs, int depth) {
        if (depth > 64) return;
        if (v instanceof FieldReference fr) {
            if (fr.fieldInfo().name().startsWith(VirtualFieldComputer.VF_CHAR)) refs.add(fr);
            if (fr.scopeVariable() != null) collect(fr.scopeVariable(), refs, depth + 1);
        } else if (v instanceof io.codelaser.maddi.cst.api.variable.DependentVariable dv) {
            if (dv.arrayVariable() != null) collect(dv.arrayVariable(), refs, depth + 1);
        }
    }

    // the kind of position a virtual field stands for, as far as the objects tell
    static String kind(FieldInfo fi) {
        if (fi.owner().isSynthetic()) return "component";
        TypeInfo t = fi.type().typeInfo();
        if (t != null && "java.util.concurrent.atomic.AtomicBoolean".equals(t.fullyQualifiedName())) return "m";
        return "hc";
    }

    private static void view(Map<String, long[]> map, String separator, java.util.Collection<FieldInfo> fields,
                             MethodInfo method) {
        String key = fields.stream().map(f -> f.owner().fullyQualifiedName() + "." + f.name() + ":"
                                              + f.type().detailedString())
                .sorted().reduce((a, b) -> a + separator + b).orElse("");
        map.computeIfAbsent(key, _ -> new long[1])[0]++;
        if (method != null) VIEW_SAMPLES.putIfAbsent(key, method.fullyQualifiedName());
    }

    private static void viewSection(List<String> lines, String title, Map<String, long[]> map) {
        long total = map.values().stream().mapToLong(c -> c[0]).sum();
        lines.add(title + ": " + map.size() + " kinds, " + total + " occurrences");
        map.entrySet().stream()
                .sorted(Map.Entry.<String, long[]>comparingByValue((a, b) -> Long.compare(b[0], a[0]))
                        .thenComparing(Map.Entry.comparingByKey()))
                .limit(60)
                .forEach(e -> lines.add("  " + e.getValue()[0] + "\t" + e.getKey() + "\n      in "
                                        + VIEW_SAMPLES.getOrDefault(e.getKey(), "-")));
    }

    private static void reference(Variable v, int depth) {
        if (depth > 64) return;
        if (v instanceof FieldReference fr) {
            reference(fr);
            if (fr.scopeVariable() != null) reference(fr.scopeVariable(), depth + 1);
        } else if (v instanceof io.codelaser.maddi.cst.api.variable.DependentVariable dv) {
            if (dv.arrayVariable() != null) reference(dv.arrayVariable(), depth + 1);
        }
    }

    private static String id(Object o) {
        return Integer.toHexString(System.identityHashCode(o));
    }

    static String[] fieldAttributes(String origin, FieldInfo fi) {
        TypeInfo ti = fi.type().typeInfo();
        var tp = fi.type().typeParameter();
        String typeParameter = tp == null ? "-"
                : (tp.getOwner().isLeft() ? tp.getOwner().getLeft().fullyQualifiedName()
                   : tp.getOwner().getRight().fullyQualifiedName()) + ":" + tp.getIndex() + "@" + id(tp);
        return new String[]{origin, fi.owner().fullyQualifiedName(), id(fi.owner()), fi.type().detailedString(),
                ti == null ? "-" : id(ti), "" + fi.isStatic(), typeParameter, Integer.toHexString(fi.type().hashCode())};
    }

    private static void record(Map<Object, Entry> map, Object name, Object o, String[] attributes) {
        Entry e = map.computeIfAbsent(name, _ -> new Entry());
        synchronized (e) {
            e.uses++;
            if (!e.objects.containsKey(o)) {
                e.distinct++;
                if (e.objects.size() < MAX_PER_NAME) e.objects.put(o, attributes);
            }
        }
    }

    // stage 3: definitions made, and those the looser equality rules put with an earlier one
    private static final java.util.concurrent.atomic.LongAdder IDENTITIES = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder MERGED = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.Map<String, Integer> MERGED_NAMES = new java.util.concurrent.ConcurrentHashMap<>();

    /** a definition made by {@link CanonicalVirtuals}: merged, whether equality puts it with one made before */
    static void identity(boolean merged, Object made) {
        IDENTITIES.increment();
        if (merged) {
            MERGED.increment();
            String name = made instanceof FieldInfo fi ? fi.fullyQualifiedName()
                    : made instanceof TypeInfo ti ? "container " + ti.fullyQualifiedName() : String.valueOf(made);
            MERGED_NAMES.merge(name, 1, Integer::sum);
        }
    }

    /** a virtual field (or a re-owned field) given out by {@link CanonicalVirtuals} */
    static void field(char origin, FieldInfo made) {
        record(DEFINITIONS, made.fullyQualifiedName(), made, fieldAttributes("" + origin, made));
    }

    /** a container given out by {@link CanonicalVirtuals} */
    static void container(char origin, TypeInfo made) {
        TypeInfo enclosing = made.compilationUnitOrEnclosingType().isRight() ? made.enclosingType() : null;
        String fields = made.fields().stream().map(f -> f.name() + ":" + f.type().detailedString() + "@" + id(f))
                .reduce((a, b) -> a + "," + b).orElse("");
        record(DEFINITIONS, "container " + made.fullyQualifiedName(), made, new String[]{"" + origin,
                enclosing == null ? "-" : enclosing.fullyQualifiedName(), enclosing == null ? "-" : id(enclosing),
                fields});
    }

    private static void reference(FieldReference fr) {
        String name = fr.fullyQualifiedName();
        LENGTH_USES[bucket(name.length())].increment();
        FieldInfo fi = fr.fieldInfo();
        InMethod key = new InMethod(LinkComputerImpl.currentMethod(), name);
        Entry e = REFERENCES.get(key);
        if (e != null) {
            synchronized (e) {
                if (e.objects.containsKey(fi)) {
                    e.uses++;
                    return;
                }
            }
        }
        record(REFERENCES, key, fi, fieldAttributes("ref", fi));
    }

    /** the last analysis ended: append the report and forget */
    static synchronized void report() {
        if (!ON) return;
        List<String> lines = new ArrayList<>();
        lines.add("=== VFNAMECHECK " + java.time.Instant.now());
        section(lines, "definitions", DEFINITIONS);
        section(lines, "references", REFERENCES);
        lines.add("identities: " + IDENTITIES.sum() + " definitions made, " + MERGED.sum()
                  + " equal under the looser rules to one made before, " + MERGED_NAMES.size() + " names");
        MERGED_NAMES.entrySet().stream().sorted(java.util.Map.Entry.<String, Integer>comparingByValue().reversed()
                .thenComparing(java.util.Map.Entry.comparingByKey())).limit(20)
                .forEach(e -> lines.add("  " + e.getValue() + "\t" + e.getKey()));
        viewSection(lines, "merged views (equal, distinct definitions, one scope)", MERGED_VIEWS);
        viewSection(lines, "split views (hidden content of one owner, one scope, unequal)", SPLIT_VIEWS);
        MERGED_VIEWS.clear();
        SPLIT_VIEWS.clear();
        VIEW_SAMPLES.clear();
        IDENTITIES.reset();
        MERGED.reset();
        MERGED_NAMES.clear();
        long[] distinctByLength = new long[BUCKETS.length + 1];
        long totalLength = 0;
        int longest = 0;
        java.util.Set<String> distinctNames = new java.util.HashSet<>();
        for (Object k : REFERENCES.keySet()) distinctNames.add(((InMethod) k).name());
        for (String name : distinctNames) {
            distinctByLength[bucket(name.length())]++;
            totalLength += name.length();
            longest = Math.max(longest, name.length());
        }
        lines.add("reference name length (constructions / distinct names), mean distinct "
                  + (distinctNames.isEmpty() ? 0 : totalLength / distinctNames.size()) + ", longest " + longest);
        for (int i = 0; i <= BUCKETS.length; i++) {
            String label = i < BUCKETS.length ? "<" + BUCKETS[i] : ">=" + BUCKETS[BUCKETS.length - 1];
            lines.add("  " + label + "\t" + LENGTH_USES[i].sum() + "\t" + distinctByLength[i]);
        }
        DEFINITIONS.clear();
        REFERENCES.clear();
        for (LongAdder a : LENGTH_USES) a.reset();
        try {
            Files.write(Path.of(OUT), lines, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void section(List<String> lines, String title, Map<Object, Entry> map) {
        // class (which attributes differ) -> [names, uses, sample lines]
        Map<String, long[]> counts = new TreeMap<>();
        Map<String, List<String>> samples = new TreeMap<>();
        int shared = 0;
        for (Map.Entry<Object, Entry> me : map.entrySet()) {
            Entry e = me.getValue();
            if (e.distinct < 2) continue;
            shared++;
            List<String[]> objects = new ArrayList<>(e.objects.values());
            String[] first = objects.getFirst();
            String[] names = first.length == CONTAINER_ATTRIBUTES.length && me.getKey().toString().startsWith("container ")
                    ? CONTAINER_ATTRIBUTES : FIELD_ATTRIBUTES;
            java.util.TreeSet<String> differ = new java.util.TreeSet<>();
            for (String[] other : objects.subList(1, objects.size())) {
                for (int i = 0; i < first.length; i++) if (!first[i].equals(other[i])) differ.add(names[i]);
            }
            String cls = differ.isEmpty() ? "(nothing printed differs)" : String.join("+", differ);
            long[] c = counts.computeIfAbsent(cls, _ -> new long[2]);
            c[0]++;
            c[1] += e.uses;
            List<String> s = samples.computeIfAbsent(cls, _ -> new ArrayList<>());
            if (s.size() < 6) {
                StringBuilder sb = new StringBuilder("    " + me.getKey() + "  (" + e.distinct + " objects, "
                                                     + e.uses + " uses)");
                for (String[] o : objects) sb.append("\n      ").append(String.join(" | ", o));
                s.add(sb.toString());
            }
        }
        lines.add(title + ": " + map.size() + " names, " + shared + " with more than one object");
        for (Map.Entry<String, long[]> c : counts.entrySet()) {
            lines.add("  " + c.getKey() + "\t" + c.getValue()[0] + " names\t" + c.getValue()[1] + " uses");
            lines.addAll(samples.get(c.getKey()));
        }
    }
}
