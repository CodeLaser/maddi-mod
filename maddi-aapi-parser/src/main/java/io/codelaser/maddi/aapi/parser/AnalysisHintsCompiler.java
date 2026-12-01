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

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.analysis.Message;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.inspection.api.integration.JavaInspectorFactory;
import io.codelaser.maddi.modification.common.defaults.InheritedModification;
import io.codelaser.maddi.modification.common.defaults.ShallowAnalyzer;
import io.codelaser.maddi.modification.prepwork.io.LoadAnalysisResults;
import io.codelaser.maddi.modification.prepwork.io.WriteAnalysisResults;
import io.codelaser.maddi.util.Trie;

/*
From analysis hints to machine-readable analysis results in json format.
Process:
    - AnalysisHintsParser (here)
    - ShallowAnalyzer (in modification-common)
    - WriteAnalysisResults (in modification-prepwork)
    - AnalysisHintsWriter (here, to update the hints file), uses AnalysisHintsComposer
 */
public class AnalysisHintsCompiler {
    private static final Logger LOGGER = LoggerFactory.getLogger(AnalysisHintsCompiler.class);

    private final CompilerVisitor compilerVisitor;
    private final JavaInspectorFactory javaInspectorFactory;

    public AnalysisHintsCompiler(JavaInspectorFactory javaInspectorFactory) {
        this(javaInspectorFactory, null);
    }

    public AnalysisHintsCompiler(JavaInspectorFactory javaInspectorFactory, CompilerVisitor compilerVisitor) {
        this(javaInspectorFactory, compilerVisitor, List.of());
    }

    /**
     * @param preloadResults analysis-result directories loaded into the runtime BEFORE the defaults run, so that a
     *                       library's defaults see the types it depends on as the analyzer will see them.
     *                       <p>
     *                       ⛔ The compiler writes a defaults entry for EVERY member of a shadowed type, contracted or
     *                       not, stamped {@code defaultsAnalyzer}, and the runtime never recomputes a stamped member.
     *                       Computed without the JDK results, String and CharSequence count as MUTABLE: an uncontracted
     *                       sibling such as {@code StringsKt__StringsKt.removeSurrounding(String, CharSequence)} then
     *                       shipped with its CharSequence parameter MODIFIED, where the runtime default says unmodified
     *                       -- and detekt's two {@code private const val} String constants read through it turned
     *                       modified the moment the part class got its first contract.
     */
    public AnalysisHintsCompiler(JavaInspectorFactory javaInspectorFactory, CompilerVisitor compilerVisitor,
                                 List<String> preloadResults) {
        this.compilerVisitor = compilerVisitor;
        this.javaInspectorFactory = javaInspectorFactory;
        this.preloadResults = List.copyOf(preloadResults);
    }

    private final List<String> preloadResults;
    private List<String> droppedHints = List.of();

    /** CodeLaser/maddi#216: the hint lines the last {@link #go} could not transfer (AnalysisHintsParser.droppedHints). */
    public List<String> droppedHints() {
        return droppedHints;
    }

    public List<Message> go(AnalysisHints analysisHints) throws IOException {
        LOGGER.info("Compiling analysis hints {}", analysisHints);
        if (compilerVisitor != null) compilerVisitor.setContext(analysisHints);

        AnalysisHintsParser analysisHintsParser = new AnalysisHintsParser(javaInspectorFactory);
        JavaInspector javaInspector = analysisHintsParser.go(analysisHints);
        droppedHints = analysisHintsParser.droppedHints();
        if (compilerVisitor != null) {
            compilerVisitor.afterAnnotatedApiParsing(javaInspector);
        }
        Runtime runtime = javaInspector.runtime();
        if (!preloadResults.isEmpty()) {
            TypeInfo string = runtime.stringTypeInfo();
            int loaded = new LoadAnalysisResults(runtime, string.compilationUnit().sourceSet()).go(preloadResults);
            LOGGER.info("Preloaded {} primary types from {} before computing the defaults", loaded, preloadResults);
        }

        ShallowAnalyzer shallowAnalyzer = new ShallowAnalyzer(runtime, analysisHintsParser,
                true, compilerVisitor == null ? null : compilerVisitor.debugVisitor());
        ShallowAnalyzer.Result rs = shallowAnalyzer.go(analysisHintsParser.types());

        Set<Element> hasAnnotations = analysisHintsParser.infos();
        LOGGER.info("Parsed and analyzed {} types; {} info objects", analysisHintsParser.types().size(),
                hasAnnotations.size());
        hasAnnotations.forEach(ha -> {
            if (ha instanceof Info i && !i.analysis().haveAnalyzedValueFor(PropertyImpl.ANNOTATED_API)) {
                i.analysis().set(PropertyImpl.ANNOTATED_API, ValueImpl.BoolImpl.TRUE);
            }
        });

        // CodeLaser/maddi-mod#178: the inherited methods a hint says modify a receiver of the hinted type
        analysisHintsParser.inheritedModifying().forEach((typeInfo, methods) -> {
            ValueImpl.SetOfMethodInfoImpl set = new ValueImpl.SetOfMethodInfoImpl();
            methods.forEach(set::add);
            typeInfo.analysis().set(InheritedModification.INHERITED_MODIFYING, set);
        });

        Set<TypeInfo> writeOut = new HashSet<>(analysisHintsParser.types());
        if (compilerVisitor != null) compilerVisitor.writeAnalysis(writeOut);
        // The shallow analyzer decides every parameter, but stores a FALSE it reached by default (no annotation: a
        // mutable type in a non-container) only when annotated, so `@Modified` and silence ended up alike: absent,
        // which readers take for "undecided" (maddi#64). State it, and have the writer write it.
        rs.dataMap().forEach((element, data) -> {
            if (element instanceof ParameterInfo pi && writeOut.contains(pi.methodInfo().typeInfo())
                && data.originMap().containsKey(PropertyImpl.UNMODIFIED_PARAMETER)
                && !pi.analysis().haveAnalyzedValueFor(PropertyImpl.UNMODIFIED_PARAMETER)) {
                pi.analysis().set(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.FALSE);
            }
            // the same for a method that modifies its receiver
            if (element instanceof MethodInfo mi && writeOut.contains(mi.typeInfo())
                && data.originMap().containsKey(PropertyImpl.NON_MODIFYING_METHOD)
                && !mi.analysis().haveAnalyzedValueFor(PropertyImpl.NON_MODIFYING_METHOD)) {
                mi.analysis().set(PropertyImpl.NON_MODIFYING_METHOD, ValueImpl.BoolImpl.FALSE);
            }
        });
        // a hint states every parameter and method: an unmodified / non-modifying FALSE is written, not left out
        // as "undecided" (maddi#64)
        WriteAnalysisResults wa = new WriteAnalysisResults(runtime, writeOut::contains)
                .setExplicitFalse(Set.of(PropertyImpl.UNMODIFIED_PARAMETER, PropertyImpl.NON_MODIFYING_METHOD));
        Trie<TypeInfo> trie = new Trie<>();
        for (TypeInfo ti : analysisHintsParser.types()) {
            if (ti.isPrimaryType()) {
                trie.add(ti.packageName().split("\\."), ti);
            }
        }
        File subDirOutFile = analysisHints.analysisResultsDir().toFile();
        wa.write(subDirOutFile.getAbsolutePath(), trie);

        if (analysisHints.updatedHintsPath() != null) {
            AnalysisHintsWriter analysisHintsWriter = new AnalysisHintsWriter(javaInspector,
                    analysisHintsParser::data, i -> rs.dataMap().get(i));
            Files.createDirectories(analysisHints.updatedHintsPath());
            analysisHintsWriter.write(analysisHints.updatedHintsPath().toAbsolutePath().toString(),
                    trie, "io.codelaser.maddi");
        }
        return rs.messages();
    }
}
