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

package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.constantpool.Utf8Entry;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import io.codelaser.maddi.modification.link.impl.idgraph.IdGraph;

/**
 * The boundary of the link core: the part of the link engine that a Rust implementation would replace. The core
 * computes on integer ids only; see {@code id-graph.md} and {@code core-boundary.txt}.
 * <p>
 * This test reads the bytecode of the module and writes down the boundary as it is: what the core reaches outside
 * itself, which of its members the rest of the engine calls, and where Java code is called back. The result must
 * equal {@code core-boundary.txt}. A change to the boundary is a change to that file, so it shows in review. On a
 * mismatch the actual text is in {@code build/core-boundary.txt}.
 */
public class TestCoreBoundary {
    private static final String PREFIX = "io/codelaser/maddi/modification/";

    /** the core: runs on ids, to become Rust */
    private static boolean isCore(String internalName) {
        String n = outer(internalName);
        return n.startsWith(PREFIX + "link/impl/idgraph/")
               || n.startsWith(PREFIX + "link/impl/graph/")
               || n.equals(PREFIX + "link/impl/vertex/VertexTable")
               || n.equals(PREFIX + "link/impl/vertex/IdPairMap");
    }

    /** the seam: the interfaces Java's side reaches the core through (LinkCore, CoreTable, CoreGraph) */
    private static boolean isSeam(String internalName) {
        return outer(internalName).startsWith(PREFIX + "link/impl/core/");
    }

    /**
     * values both sides hold: the labels and their algebra, and the process environment. They may not reach the
     * CST either, but the rest of the engine may use them freely.
     */
    private static boolean isShared(String internalName) {
        String n = outer(internalName);
        return n.equals(PREFIX + "link/impl/LinkNatureImpl")
               || n.equals(PREFIX + "prepwork/variable/LinkNature")
               || n.equals(PREFIX + "link/impl/Gate");
    }

    /** outside the core, but no crossing: the JDK, logging, annotations */
    private static boolean isPlatform(String internalName) {
        return internalName.startsWith("java/") || internalName.startsWith("org/slf4j/")
               || internalName.startsWith("org/jetbrains/annotations/");
    }

    private static boolean isCallbackType(String internalName) {
        return internalName.startsWith("java/util/function/") || internalName.equals("java/util/Comparator")
               || internalName.equals("java/lang/Runnable") || internalName.equals("java/util/concurrent/Callable");
    }

    private static String outer(String internalName) {
        int dollar = internalName.indexOf('$');
        return dollar < 0 ? internalName : internalName.substring(0, dollar);
    }

    private static String shortName(String internalName) {
        String n = internalName.startsWith(PREFIX) ? internalName.substring(PREFIX.length()) : internalName;
        return n.replace('/', '.');
    }

    private static final Pattern TYPE_IN_DESCRIPTOR = Pattern.compile("L([a-zA-Z0-9_$]+/[a-zA-Z0-9_/$]+)[;<]");

    private static String member(MemberRefEntry ref) {
        String type = ref.type().stringValue();
        String owner = shortName(ref.owner().asInternalName());
        if (type.startsWith("(")) {
            return owner + "." + ref.name().stringValue() + MethodTypeDesc.ofDescriptor(type).displayDescriptor();
        }
        return owner + "." + ref.name().stringValue() + ": " + ClassDesc.ofDescriptor(type).displayName();
    }

    /** every class a class file names: class entries, and the types in descriptors and generic signatures */
    private static Set<String> referencedTypes(ClassModel cm) {
        Set<String> types = new TreeSet<>();
        for (PoolEntry e : cm.constantPool()) {
            if (e instanceof ClassEntry ce) {
                String n = ce.asInternalName();
                if (n.startsWith("[")) {
                    Matcher m = TYPE_IN_DESCRIPTOR.matcher(n);
                    while (m.find()) types.add(m.group(1));
                } else {
                    types.add(n);
                }
            } else if (e instanceof Utf8Entry u) {
                Matcher m = TYPE_IN_DESCRIPTOR.matcher(u.stringValue());
                while (m.find()) types.add(m.group(1));
            }
        }
        return types;
    }

    private static List<MemberRefEntry> memberRefs(ClassModel cm) {
        List<MemberRefEntry> refs = new ArrayList<>();
        for (PoolEntry e : cm.constantPool()) {
            if (e instanceof MemberRefEntry mr) refs.add(mr);
        }
        return refs;
    }

    private static ClassModel parse(Path file) {
        try {
            return ClassFile.of().parse(file);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static ClassModel parseResource(String internalName) throws IOException {
        try (InputStream in = TestCoreBoundary.class.getClassLoader().getResourceAsStream(internalName + ".class")) {
            if (in == null) throw new IOException("not on the class path: " + internalName);
            return ClassFile.of().parse(in.readAllBytes());
        }
    }

    @Test
    public void testBoundary() throws IOException, URISyntaxException {
        Path classes = Path.of(IdGraph.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<ClassModel> module;
        try (Stream<Path> files = Files.walk(classes)) {
            module = files.filter(f -> f.toString().endsWith(".class")).sorted().map(TestCoreBoundary::parse)
                    .toList();
        }
        List<ClassModel> inside = new ArrayList<>();
        List<ClassModel> outside = new ArrayList<>();
        for (ClassModel cm : module) {
            String n = cm.thisClass().asInternalName();
            if (isCore(n) || isShared(n) || isSeam(n)) inside.add(cm);
            else outside.add(cm);
        }
        // LinkNature is prepwork's
        inside.add(parseResource(PREFIX + "prepwork/variable/LinkNature"));

        // 1. what the core and the shared values reach outside themselves
        Map<String, Set<String>> reaches = new TreeMap<>();
        for (ClassModel cm : inside) {
            String from = shortName(outer(cm.thisClass().asInternalName()));
            Set<String> reached = reaches.computeIfAbsent(from, _ -> new TreeSet<>());
            Set<String> ownersWithMember = new TreeSet<>();
            for (MemberRefEntry ref : memberRefs(cm)) {
                String owner = ref.owner().asInternalName();
                if (owner.startsWith("[") || isCore(owner) || isShared(owner) || isSeam(owner) || isPlatform(owner)) {
                    continue;
                }
                reached.add(member(ref));
                ownersWithMember.add(owner);
            }
            for (String type : referencedTypes(cm)) {
                if (isCore(type) || isShared(type) || isSeam(type) || isPlatform(type) || ownersWithMember.contains(type)) {
                    continue;
                }
                reached.add(shortName(type));
            }
        }

        // 2. the members of the core the rest of the engine uses, and 3. where it is called back
        Map<String, Set<String>> surface = new TreeMap<>();
        Map<String, Set<String>> seam = new TreeMap<>();
        Set<String> implemented = new TreeSet<>();
        for (ClassModel cm : outside) {
            String from = shortName(outer(cm.thisClass().asInternalName()));
            for (MemberRefEntry ref : memberRefs(cm)) {
                String owner = ref.owner().asInternalName();
                // a call on a core interface that Java implements is Java calling Java: see "implemented by Java"
                if (!isCore(owner) && !isSeam(owner) || isJavaImplemented(owner, outside)) continue;
                String m = member(ref);
                String type = ref.type().stringValue();
                Matcher matcher = TYPE_IN_DESCRIPTOR.matcher(type.startsWith("(")
                        ? type.substring(0, type.indexOf(')')) : "");
                boolean callback = false;
                while (matcher.find()) {
                    String t = matcher.group(1);
                    if (isCallbackType(t) || (isCore(t) || isSeam(t)) && isJavaImplemented(t, outside)) callback = true;
                }
                (isSeam(owner) ? seam : surface).computeIfAbsent(m + (callback ? "  [callback]" : ""), _ -> new TreeSet<>()).add(from);
            }
            List<String> supers = new ArrayList<>();
            cm.superclass().ifPresent(s -> supers.add(s.asInternalName()));
            cm.interfaces().forEach(i -> supers.add(i.asInternalName()));
            for (String s : supers) {
                if (isCore(s) || isSeam(s)) {
                    implemented.add(shortName(s) + " by " + shortName(cm.thisClass().asInternalName()));
                }
            }
        }

        // 4. the label algebra the core uses: what a Rust core implements on labels (Gate is the environment)
        Map<String, Set<String>> labelApi = new TreeMap<>();
        for (ClassModel cm : inside) {
            String n = cm.thisClass().asInternalName();
            if (!isCore(n)) continue;
            for (MemberRefEntry ref : memberRefs(cm)) {
                String owner = ref.owner().asInternalName();
                if (!isShared(owner) || outer(owner).endsWith("/Gate")) continue;
                labelApi.computeIfAbsent(member(ref), _ -> new TreeSet<>()).add(shortName(outer(n)));
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("""
                # The boundary of the link core, generated from the bytecode by TestCoreBoundary; see id-graph.md.
                #
                # core:   link.impl.idgraph, link.impl.graph, link.impl.vertex.VertexTable and IdPairMap
                # seam:   link.impl.core (LinkCore, CoreTable, CoreGraph): Java's side reaches the core through it
                # shared: LinkNature, LinkNatureImpl, Gate (values both sides hold)
                # Everything else in the module is Java's side.

                ## reaches: what the core, the seam and the shared values use outside themselves (each line is a leak)
                """);
        reaches.forEach((from, reached) -> reached.forEach(r -> sb.append(from).append(" -> ").append(r).append('\n')));
        sb.append("\n## the seam: members of link.impl.core used by Java's side, and who uses them\n");
        seam.forEach((m, froms) -> sb.append(m).append("  <- ").append(String.join(", ", froms)).append('\n'));
        sb.append("\n## calls in: members of the core Java's side uses past the seam (the values both sides hold, gates)\n");
        surface.forEach((m, froms) -> sb.append(m).append("  <- ").append(String.join(", ", froms)).append('\n'));
        sb.append("\n## implemented by Java: core and seam types that Java code implements (the core calls Java)\n");
        implemented.forEach(i -> sb.append(i).append('\n'));
        sb.append("\n## labels: members of the shared values the core uses, and where\n");
        labelApi.forEach((m, froms) -> sb.append(m).append("  <- ").append(String.join(", ", froms)).append('\n'));
        String actual = sb.toString();

        Path expectedFile = Path.of("core-boundary.txt");
        String expected = Files.exists(expectedFile) ? Files.readString(expectedFile) : "";
        if (!expected.equals(actual)) {
            Path out = Path.of("build/core-boundary.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, actual);
        }
        assertEquals(expected, actual, "the boundary changed; the actual text is in build/core-boundary.txt");
    }

    private static boolean isJavaImplemented(String coreType, List<ClassModel> outside) {
        for (ClassModel cm : outside) {
            if (cm.interfaces().stream().anyMatch(i -> i.asInternalName().equals(coreType))) return true;
            if (cm.superclass().map(s -> s.asInternalName().equals(coreType)).orElse(false)) return true;
        }
        return false;
    }
}
