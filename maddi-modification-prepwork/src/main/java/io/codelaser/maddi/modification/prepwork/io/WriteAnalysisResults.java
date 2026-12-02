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

package io.codelaser.maddi.modification.prepwork.io;

import java.io.File;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.analysis.Codec;
import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.*;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.io.CodecImpl;
import io.codelaser.maddi.modification.common.defaults.InheritedModification;
import io.codelaser.maddi.modification.prepwork.MethodAnalyzer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.util.Trie;

public class WriteAnalysisResults {
    private static final Logger LOGGER = LoggerFactory.getLogger(WriteAnalysisResults.class);

    /**
     * The format marker (CodeLaser/maddi-mod#3): the first element of every results file names the format and its
     * version, so that a file written by another release is refused with a message that says so, instead of a
     * ClassCastException from the positional reader. Bump the version when the shape of the elements changes
     * (their keys, their order, the encoding of a value); {@link LoadAnalysisResults} reads exactly this version,
     * and still accepts a file without a marker (written before the marker existed) as version 0.
     * <p>
     * Version 2 adds the anonymous, local and lambda types of a type's members as its sub-elements, tagged "A"
     * (their simple name and their place in the codec's {@code CodecImpl.localTypes}). Version 1 is the same without
     * them, so the reader reads both ({@link #MIN_READABLE_VERSION}).
     */
    public static final String FORMAT_NAME = "maddi-analysis-results";
    public static final int FORMAT_VERSION = 2;
    public static final int MIN_READABLE_VERSION = 1;

    /** The marker as written: the first element of the file's array. */
    public static String formatMarker() {
        return "{\"format\": \"" + FORMAT_NAME + "\", \"version\": " + FORMAT_VERSION + "}";
    }

    private final Runtime runtime;
    private final Predicate<TypeInfo> typePredicate;
    // which analysis properties to serialise; the analysisFingerprint (docs/design/analysis-rewiring.md) passes a predicate
    // that keeps only the analyzer output. Default true = write everything, the production behaviour.
    private final Predicate<Property> propertyPredicate;

    /**
     * Per-run bookkeeping that must NEVER reach a file, whatever {@link #propertyPredicate} says.
     * {@code PrepAnalyzer.PREPPED} records that prepwork has run over a type <em>in this process</em>; restoring
     * it onto a freshly parsed universe would make prepwork skip types whose statements hold no
     * {@code VariableData}, which is the very failure the marker exists to prevent.
     * {@code MethodAnalyzer.VARIABLES_OF_ENCLOSING_METHOD}, on an anonymous or lambda type, is prepwork's view of
     * the enclosing method's variables for this run: it holds a {@code VariableData} and has no encoding. It reaches
     * the writer since format version 2 writes local types. {@code InheritedModification.HINTED_BELOW} is the loader's
     * mark, set again from the types' {@code inheritedModifying} each time they are loaded.
     */
    private static final Predicate<Property> NEVER_SERIALISED = p -> p != PrepAnalyzer.PREPPED
                                                                     && p != MethodAnalyzer.VARIABLES_OF_ENCLOSING_METHOD
                                                                     && p != InheritedModification.HINTED_BELOW;

    public WriteAnalysisResults(Runtime runtime) {
        this(runtime, ti -> true);
    }

    public WriteAnalysisResults(Runtime runtime, Predicate<TypeInfo> typePredicate) {
        this(runtime, typePredicate, p -> true);
    }

    public WriteAnalysisResults(Runtime runtime, Predicate<TypeInfo> typePredicate, Predicate<Property> propertyPredicate) {
        this.runtime = runtime;
        this.typePredicate = typePredicate;
        this.propertyPredicate = propertyPredicate;
    }

    /*
     The properties whose FALSE is written out rather than left out as the default (CodeLaser/maddi#64). Left out,
     "decided FALSE" and "not decided" read back alike, as absent. A hint compile decides every parameter it writes
     (the shallow analyzer always returns a value, annotated or not: not only the ANNOTATED_API elements), and a
     reader that asks getOrNull (the shadow pass's seeds, the guard analyzer, PassedFunction) took the absent value
     for "undecided". Only the hints compiler sets this; source and checkpoint results are written as before. The
     reader already decodes 0, so files of either kind load with either reader.
     */
    private Set<Property> explicitFalse = Set.of();

    public WriteAnalysisResults setExplicitFalse(Set<Property> properties) {
        this.explicitFalse = Objects.requireNonNull(properties);
        return this;
    }

    private boolean writeFalseExplicitly(Info info, PropertyValueMap.PropertyValue pv) {
        return !explicitFalse.isEmpty()
               && explicitFalse.contains(pv.property())
               && pv.value() instanceof Value.Bool b && b.isFalse();
    }

    public void write(String destinationDirectory, Trie<TypeInfo> typeTrie) throws IOException {
        write(destinationDirectory, typeTrie, sourceSet -> "");
    }

    public void write(String destinationDirectory, Trie<TypeInfo> typeTrie, Function<SourceSet, String> subDirectory) throws IOException {
        File directory = new File(destinationDirectory);
        if (directory.mkdirs()) {
            LOGGER.info("Created directory {}", directory.getAbsolutePath());
        }
        Codec codec = new PrepWorkCodec(runtime, null).codec(); // we don't have to decode
        write(directory, typeTrie, codec, subDirectory);
    }

    public void write(File directory, Trie<TypeInfo> typeTrie, Codec codec) throws IOException {
        write(directory, typeTrie, codec, sourceSet -> "");
    }

    /**
     * Total order on the types of one package. The FQN alone is not total: {@code TypeInfoImpl.equals}
     * distinguishes on source set as well, so a package split across jars can hold two distinct types with the
     * same name. The source set is nullable here (the subdirectory function below is handed it as-is), hence the
     * null-safe name.
     */
    private static final Comparator<TypeInfo> BY_FQN_THEN_SOURCE_SET = Comparator
            .comparing(TypeInfo::fullyQualifiedName)
            .thenComparing(ti -> {
                SourceSet sourceSet = ti.compilationUnit().sourceSet();
                return sourceSet == null ? "" : sourceSet.name();
            });

    /**
     * A package's types are written in fully-qualified-name order. Callers typically build the trie from a
     * {@code Set<TypeInfo>} (e.g. {@code Summary.types()}, a {@code HashSet}), so the trie's own order is the
     * hash order: reproducible, but arbitrary. Adding, removing or renaming a single type then re-buckets the
     * whole set and rewrites the file top to bottom, turning a one-property change into an unreadable diff --
     * a real cost for the analyzed-package JSON that is committed and reviewed. Sorting also pins which source
     * set names the subdirectory for a package split across several (see the NOTE below); that pick was
     * previously whichever type the hash order happened to put first.
     * <p>
     * The list handed to the visitor is the trie's own, so it is copied rather than sorted in place.
     * <p>
     * NOTE: if packages are split across different source sets (jars) then all types of one package will end up
     * in one of the source sets.
     */
    public void write(File destinationDirectory, Trie<TypeInfo> typeTrie, Codec codec, Function<SourceSet, String> subDirectory) throws IOException {
        try {
            typeTrie.visitThrowing(new String[]{}, (parts, list) -> {
                if (!list.isEmpty()) {
                    List<TypeInfo> sorted = list.stream().sorted(BY_FQN_THEN_SOURCE_SET).toList();
                    String dir = subDirectory.apply(sorted.getFirst().compilationUnit().sourceSet());
                    write(destinationDirectory, codec, parts, sorted, dir);
                }
            });
        } catch (RuntimeException re) {
            if (re.getCause() instanceof IOException ioe) {
                throw ioe;
            }
            throw re;
        }
    }

    /*
     Write one .json file, containing a single package's worth of types' analyzed data.
     */
    private void write(File directory, Codec codec, String[] packageParts, List<TypeInfo> list, String subDirectory) throws IOException {
        File subDir = subDirectory.isBlank() ? directory : new File(directory, subDirectory);
        if (subDir.mkdirs()) {
            LOGGER.info("Created {}", subDir);
        }
        String compressedPackages = Arrays.stream(packageParts).map(WriteAnalysisResults::capitalize)
                .collect(Collectors.joining());
        File outputFile = new File(subDir, (compressedPackages.isEmpty() ? UNNAMED_PACKAGE : compressedPackages)
                                           + ".json");
        LOGGER.info("Writing {} type(s) to {}", list.size(), outputFile.getAbsolutePath());
        // Written to a sibling and MOVED into place, never streamed into the target directly.
        //
        // These directories are read while they are written. The aapi archive under
        // maddi-aapi-archive/src/main/resources/.../analyzedPackageFiles is regenerated by
        // TestAnalysisHintsCompiler and read, by relative path, by every module that preloads it
        // (LoadAnalysisResults, --preload-analysis-results-dirs). Opening the target for writing
        // truncates it for the whole duration of the write -- hundreds of milliseconds for
        // JavaLang.json -- and a reader that lands in that window does not see a missing file, it
        // sees half of one: `org.parsers.json.ParseException ... Found string "\"a" of type
        // INVALID` at whatever byte the writer had reached. That is a torn read, not a bad archive,
        // and it costs a run to work out which. Measured on the 2026-09-18 battery at 12 concurrent
        // buckets: all 27 jdk/*.json rewritten at 09:26:58, TestSupplierSpec failed reading them at
        // 09:28:36, and the same class passes alone. A rename is atomic, so a concurrent reader gets
        // either the whole old file or the whole new one.
        //
        // The temp suffix is deliberately NOT .json: both the readers and CompileAnalysisHints.isJson
        // glob *.json, so a half-written file that matched would be picked up in its own right.
        Path target = outputFile.toPath();
        Path tmp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".tmp");
        try {
            try (OutputStreamWriter osw = new OutputStreamWriter(Files.newOutputStream(tmp),
                    StandardCharsets.UTF_8)) {
                osw.write("[\n");
                osw.write(formatMarker());
                AtomicBoolean first = new AtomicBoolean(false); // the marker is the first element
                for (TypeInfo typeInfo : list) {
                    if (typePredicate.test(typeInfo)) {
                        writePrimary(osw, codec, first, typeInfo);
                    }
                }
                osw.write("\n]\n");
            }
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                // same filesystem in every known layout, so this is a belt-and-braces path
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }


    // A value that cannot be encoded (codec gap, e.g. a link variable owned by an anonymous type) is
    // SKIPPED with a warning instead of aborting the whole write: readers treat a missing property like
    // any not-streamed one. Rides the existing null-skip pathway of the three property streams.
    private int skippedValues;

    /* told of every value that could not be encoded, with the reason (the codec audit, CODECAUDIT) */
    private BiConsumer<String, Throwable> encodeFailureListener;

    public WriteAnalysisResults setEncodeFailureListener(BiConsumer<String, Throwable> listener) {
        this.encodeFailureListener = listener;
        return this;
    }

    private Codec.EncodedPropertyValue encodeOrSkip(Codec codec, Codec.Context context,
                                                    PropertyValueMap.PropertyValue pv) {
        Object state = codec.encodingState();
        try {
            return codec.encode(context, pv.property(), pv.value());
        } catch (RuntimeException | AssertionError | StackOverflowError e) {
            // what the failed value registered goes with it: a later value must not refer back to it
            codec.restoreEncodingState(state);
            ++skippedValues;
            if (encodeFailureListener != null) encodeFailureListener.accept(pv.property().key(), e);
            // the element and the value too: the primary type alone left a refused value (maddi-mod's "$__sv"
            // leaks on hibernate-core) without a reproducer
            Object element = context.isEmpty() ? null : context.peek(0);
            String value = String.valueOf(pv.value());
            LOGGER.warn("Skipping unencodable value for property {} ({}) of {}: {}; value {}", pv.property().key(),
                    pv.value().getClass().getSimpleName(), element, e.toString(),
                    value.length() > 2000 ? value.substring(0, 2000) + "..." : value);
            return null;
        }
    }

    /** number of property values skipped because they could not be encoded */
    public int skippedValues() {
        return skippedValues;
    }

    private Codec.EncodedValue write(Codec codec, Codec.Context context, Info info, int index) {
        Stream<Codec.EncodedPropertyValue> stream = info.analysis().propertyValueStream()
                // not streaming default values, except a FALSE that must stay distinguishable from "not decided"
                .filter(pv -> !pv.value().isDefault() || writeFalseExplicitly(info, pv))
                .filter(pv -> NEVER_SERIALISED.test(pv.property()) && propertyPredicate.test(pv.property()))
                .map(pv -> writeFalseExplicitly(info, pv)
                        ? new Codec.EncodedPropertyValue(pv.property().key(), codec.encodeInt(context, 0))
                        : encodeOrSkip(codec, context, pv))
                .filter(Objects::nonNull); // some properties will (temporarily) not be streamed
        return codec.encode(context, info, "" + index, stream, null);
    }

    private Codec.EncodedValue writeMethod(Codec codec, Codec.Context context, MethodInfo methodInfo, int index) {
        List<Codec.EncodedValue> subs = new ArrayList<>(methodInfo.parameters().size());
        int p = 0;
        for (ParameterInfo parameterInfo : methodInfo.parameters()) {
            context.push(parameterInfo);
            subs.add(write(codec, context, parameterInfo, p));
            context.pop();
            p++;
        }
        Stream<Codec.EncodedPropertyValue> stream = methodInfo.analysis().propertyValueStream()
                .filter(pv -> !pv.value().isDefault() || writeFalseExplicitly(methodInfo, pv))
                .filter(pv -> NEVER_SERIALISED.test(pv.property()) && propertyPredicate.test(pv.property()))
                .map(pv -> writeFalseExplicitly(methodInfo, pv)
                        ? new Codec.EncodedPropertyValue(pv.property().key(), codec.encodeInt(context, 0))
                        : encodeOrSkip(codec, context, pv))
                .filter(Objects::nonNull); // some properties will (temporarily) not be streamed
        return codec.encode(context, methodInfo, "" + index, stream, subs);
    }

    private Codec.EncodedValue writeType(Codec codec, Codec.Context context, TypeInfo typeInfo, int index) {
        return writeType(codec, context, typeInfo, index, true);
    }

    /*
     withLocalTypes: the anonymous, local and lambda types declared in this type's members (format version 2). They
     are not among subTypes(), and an analysis that is loaded instead of computed needs their methods' and
     parameters' values too (a lambda's isModified() parameters, its method's links). CodecImpl.localTypes lists
     them flat, those nested in another local type included, so a local type's own entry does not list them again.
     */
    private Codec.EncodedValue writeType(Codec codec, Codec.Context context, TypeInfo typeInfo, int index,
                                         boolean withLocalTypes) {
        List<Codec.EncodedValue> subs = new ArrayList<>();

        int sc = 0;
        for (TypeInfo subType : typeInfo.subTypes()) {
            if (typePredicate.test(subType)) {
                context.push(subType);
                Codec.EncodedValue sub = writeType(codec, context, subType, sc);
                context.pop();
                subs.add(sub);
            }
            sc++;
        }
        if (withLocalTypes) {
            int lc = 0;
            for (TypeInfo localType : CodecImpl.localTypes(typeInfo)) {
                if (typePredicate.test(localType)) {
                    context.push(localType);
                    Codec.EncodedValue sub = writeType(codec, context, localType, lc, false);
                    context.pop();
                    subs.add(sub);
                }
                lc++;
            }
        }

        int fc = 0;
        List<FieldInfo> fieldsSorted = typeInfo.fields().stream()
                .sorted(Comparator.comparing(FieldInfo::name)).toList();
        for (FieldInfo fieldInfo : fieldsSorted) {
            context.push(fieldInfo);
            subs.add(write(codec, context, fieldInfo, fc));
            context.pop();
            fc++;
        }
        int cc = 0;
        List<MethodInfo> constructorsSorted = typeInfo.constructors().stream()
                .sorted(Comparator.comparing(MethodInfo::fullyQualifiedName)).toList();
        for (MethodInfo methodInfo : constructorsSorted) {
            context.push(methodInfo);
            subs.add(writeMethod(codec, context, methodInfo, cc));
            context.pop();
            cc++;
        }
        int mc = 0;
        List<MethodInfo> methodsSorted = typeInfo.methods().stream()
                .sorted(Comparator.comparing(MethodInfo::fullyQualifiedName)).toList();
        for (MethodInfo methodInfo : methodsSorted) {
            context.push(methodInfo);
            subs.add(writeMethod(codec, context, methodInfo, mc));
            context.pop();
            mc++;
        }
        Stream<Codec.EncodedPropertyValue> stream = typeInfo.analysis().propertyValueStream()
                .filter(pv -> !pv.value().isDefault())
                .filter(pv -> NEVER_SERIALISED.test(pv.property()) && propertyPredicate.test(pv.property()))
                .map(pv -> encodeOrSkip(codec, context, pv))
                .filter(Objects::nonNull); // some properties will (temporarily) not be streamed
        return codec.encode(context, typeInfo, "" + index, stream, subs);
    }

    /**
     * Encode a single primary type's analysis to a {@link Codec.EncodedValue}, honouring the type and property
     * predicates. Shared by the file writer ({@link #writePrimary}) and the analysisFingerprint (which serialises
     * this and hashes it); see {@code docs/design/analysis-rewiring.md}.
     */
    public Codec.EncodedValue encodePrimaryType(Codec codec, Codec.Context context, TypeInfo primaryType) {
        context.push(primaryType);
        Codec.EncodedValue ev = writeType(codec, context, primaryType, 0);
        context.pop();
        return ev;
    }

    private void writePrimary(OutputStreamWriter osw,
                              Codec codec,
                              AtomicBoolean first,
                              TypeInfo primaryType) throws IOException {
        Codec.Context context = new CodecImpl.ContextImpl();
        Codec.EncodedValue ev = encodePrimaryType(codec, context, primaryType);

        if (ev != null) {
            if (first.get()) first.set(false);
            else osw.write(",\n");
            ((CodecImpl.E) ev).write(osw, 0, true);
        } // else: no data, no need to write
    }

    /**
     * The file name of the unnamed package's results. Callers key the trie either by fully qualified name,
     * where no part is ever empty, or by package name, where the unnamed package produces a single empty part
     * ({@code "".split("\\.")} yields one empty string) and therefore an empty compressed name. Without this
     * the file would be called {@code .json}: legal, but hidden on unix and missed by a shell {@code *.json},
     * which is a poor thing to hand someone debugging a cache. No collision is possible, because
     * {@link #capitalize} makes every real package's name start with an upper-case letter.
     */
    private static final String UNNAMED_PACKAGE = "_unnamed_package";

    private static String capitalize(String s) {
        // an empty part reaches here from the unnamed package; charAt(0) would throw
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
