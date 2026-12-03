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
