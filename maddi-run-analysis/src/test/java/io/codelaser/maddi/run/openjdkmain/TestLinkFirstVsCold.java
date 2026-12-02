package io.codelaser.maddi.run.openjdkmain;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import io.codelaser.maddi.analysis.api.PrepOutcome;
import io.codelaser.maddi.analysis.api.PrepRequest;
import io.codelaser.maddi.callgraph.ComputeAnalysisOrder;
import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.inspection.api.parser.Summary;
import io.codelaser.maddi.inspection.openjdk.JavaInspectorImpl;
import io.codelaser.maddi.inspection.resource.InputConfigurationImpl;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.modification.prepwork.ClearDerived;
import io.codelaser.maddi.modification.prepwork.io.AnalysisFingerprint;
import io.codelaser.maddi.run.analysis.AnalysisEngineImpl;
import io.codelaser.maddi.run.config.ShippedAnalysisResults;
import io.codelaser.maddi.run.config.util.JsonStreaming;
import io.codelaser.maddi.util.corpus.Corpora;

/*
 CodeLaser/maddi-mod#171, a measuring instrument: the analysis of a corpus subset, cold or after the link computer has
 run over it and ClearDerived has cleared it (with the library callees' METHOD_LINKS removed), as the issue's set-ups 1
 and 2. One set-up per JVM run, so that no library object is shared; the verdicts of the order's elements go to
 LFC_OUT, to be diffed. LFC_CORPUS (e.g. mifos), LFC_PKGS (comma-separated prefixes), LFC_MODE (cold|linked),
 LFC_OUT (file), LFC_ITER (default 60); for the linked set-up LFC_OPTS=analyzer (the analyzer's link options rather
 than PRODUCTION), LFC_CLEARWRITTEN (LinkComputer.clearWritten after the clear), LFC_CLEAROUTSIDE (clear the source
 callees outside the order, found by a body walk). Without LFC_CORPUS: skipped.
 Mifos, org.mifos.accounts.loan.business (1,579 elements), 2026-12-02: PRODUCTION 360 of 2,717 lines differ from cold;
 analyzer options 1; PRODUCTION with LFC_CLEAROUTSIDE 26; analyzer options with LFC_CLEAROUTSIDE 0.
 */
@Tag("slow")
public class TestLinkFirstVsCold {

    @BeforeAll
    public static void beforeAll() {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).setLevel(Level.INFO);
    }

    @Test
    public void test() throws IOException {
        String corpus = System.getenv("LFC_CORPUS");
        Assumptions.assumeTrue(corpus != null, "LFC_CORPUS not set");
        boolean linkFirst = "linked".equals(System.getenv("LFC_MODE"));
        Corpora.oss(corpus).requireConfig();
        InputConfigurationImpl inputConfiguration = JsonStreaming.objectMapper()
                .readValue(Corpora.oss(corpus).config().toFile(), InputConfigurationImpl.class);
        JavaInspector javaInspector = new JavaInspectorImpl(true, false);
        javaInspector.setJdkInternals(true);
        javaInspector.initialize(inputConfiguration);
        javaInspector.preload("java.base::java.util");
        Summary summary = javaInspector.parse(new JavaInspector.ParseOptions.Builder()
                .setDetailedSources(true).setFailFast(false).setParallel(true).setIgnoreModule(true).build());
        AnalysisEngineImpl engine = new AnalysisEngineImpl();
        engine.resultsLoader(javaInspector.runtime(), javaInspector.mainSources())
                .load(ShippedAnalysisResults.available(Main.class));
        var parseResult = summary.parseResult();
        PrepOutcome prep = engine.prep(new PrepRequest(javaInspector.runtime(), Set.copyOf(parseResult.primaryTypes()),
                parseResult.sourceSetToModuleInfoMap().values(), _ -> false, true, true));
        List<Info> full = new ComputeAnalysisOrder().go(prep.callGraph().graph(), true);
        String[] prefixes = System.getenv("LFC_PKGS").split(",");
        List<Info> order = full.stream().filter(i -> {
            for (String prefix : prefixes) if (i.fullyQualifiedName().startsWith(prefix)) return true;
            return false;
        }).toList();
        Set<MethodInfo> callees = libraryCallees(order);
        Set<MethodInfo> outsideCallees = outsideSourceCallees(order);
        System.out.println("LFC order " + order.size() + " of " + full.size() + ", library callees " + callees.size()
                           + ", shallow-analysed before: " + callees.stream().filter(LinkFirstShallow::done).count());
        if (linkFirst) {
            // LFC_OPTS=analyzer: the analyzer's own link options instead of PRODUCTION
            LinkComputer.Options options = "analyzer".equals(System.getenv("LFC_OPTS"))
                    ? new IteratingAnalyzerImpl.ConfigurationBuilder().build().linkComputerOptions()
                    : LinkComputer.Options.PRODUCTION;
            LinkComputer lc = new LinkComputerImpl(javaInspector, options);
            for (Info info : order) {
                if (info instanceof MethodInfo mi) {
                    try {
                        mi.analysis().getOrCreate(METHOD_LINKS, () -> lc.doMethod(mi));
                    } catch (RuntimeException e) {
                        System.out.println("LFC link failed " + mi + ": " + e);
                    }
                }
            }
            order.forEach(ClearDerived::element);
            // LFC_CLEARWRITTEN: what the link computer wrote outside the order goes too (#171's fix)
            if (System.getenv("LFC_CLEARWRITTEN") != null) {
                System.out.println("LFC clearWritten: " + lc.clearWritten() + " method(s)");
            }
            callees.forEach(mi -> mi.analysis().removeIf(p -> p == METHOD_LINKS));
            long leftover = outsideCallees.stream().filter(mi -> mi.analysis().haveAnalyzedValueFor(METHOD_LINKS)).count();
            System.out.println("LFC source callees outside the order: " + outsideCallees.size() + ", with METHOD_LINKS: "
                               + leftover);
            // LFC_CLEAROUTSIDE: also clear what the linking left on source methods outside the order
            if (System.getenv("LFC_CLEAROUTSIDE") != null) {
                outsideCallees.forEach(ClearDerived::element);
                outsideCallees.forEach(mi -> mi.analysis().removeIf(p -> p == METHOD_LINKS));
            }
            System.out.println("LFC after linking, shallow-analysed: "
                               + callees.stream().filter(LinkFirstShallow::done).count());
        }
        IteratingAnalyzerImpl analyzer = new IteratingAnalyzerImpl(javaInspector,
                new IteratingAnalyzerImpl.ConfigurationBuilder()
                        .setMaxIterations(Integer.parseInt(System.getenv().getOrDefault("LFC_ITER", "60")))
                        .setFaultTolerant(true)
                        .build());
        analyzer.analyze(order, prep.callGraph().graph());
        List<String> lines = new ArrayList<>();
        for (Info info : order) {
            lines.add(dump(info.fullyQualifiedName(), info.analysis()));
            if (info instanceof MethodInfo mi) {
                mi.parameters().forEach(pi -> lines.add(dump(pi.fullyQualifiedName(), pi.analysis())));
            }
        }
        lines.sort(null);
        Path out = Path.of(System.getenv("LFC_OUT"));
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.write(out, lines);
        System.out.println("LFC wrote " + lines.size() + " lines to " + out.toAbsolutePath()
                           + "; certified=" + analyzer.certifiedWithoutFrozenValues());
    }

    private static String dump(String name, PropertyValueMap map) {
        return name + " " + map.propertyValueStream()
                .filter(pv -> AnalysisFingerprint.ANALYZER_OUTPUT_ONLY.test(pv.property()))
                .map(pv -> pv.property().key() + "=" + pv.value())
                .collect(Collectors.toCollection(TreeSet::new));
    }

    // source methods outside the order that the order's bodies call, transitively through other such methods
    private static Set<MethodInfo> outsideSourceCallees(List<Info> order) {
        Set<Info> inOrder = new java.util.HashSet<>(order);
        Set<MethodInfo> result = new LinkedHashSet<>();
        java.util.ArrayDeque<Element> todo = new java.util.ArrayDeque<>();
        for (Info info : order) {
            Element body = info instanceof MethodInfo mi ? mi.methodBody()
                    : info instanceof FieldInfo fi ? fi.initializer() : null;
            if (body != null) todo.add(body);
        }
        while (!todo.isEmpty()) {
            todo.poll().visit(e -> {
                MethodInfo callee = e instanceof MethodCall mc ? mc.methodInfo()
                        : e instanceof ConstructorCall cc ? cc.constructor() : null;
                if (callee != null && !callee.typeInfo().compilationUnit().externalLibrary()
                    && !inOrder.contains(callee) && result.add(callee) && callee.methodBody() != null) {
                    todo.add(callee.methodBody());
                }
                return true;
            });
        }
        return result;
    }

    private static Set<MethodInfo> libraryCallees(List<Info> order) {
        Set<MethodInfo> result = new LinkedHashSet<>();
        for (Info info : order) {
            Element body = info instanceof MethodInfo mi ? mi.methodBody()
                    : info instanceof FieldInfo fi ? fi.initializer() : null;
            if (body == null) continue;
            body.visit(e -> {
                MethodInfo callee = e instanceof MethodCall mc ? mc.methodInfo()
                        : e instanceof ConstructorCall cc ? cc.constructor() : null;
                if (callee != null && callee.typeInfo().compilationUnit().externalLibrary()) result.add(callee);
                return true;
            });
        }
        return result;
    }

    private static final class LinkFirstShallow {
        static boolean done(MethodInfo mi) {
            return mi.analysis().haveAnalyzedValueFor(io.codelaser.maddi.cst.impl.analysis.PropertyImpl.DEFAULTS_ANALYZER);
        }
    }
}
