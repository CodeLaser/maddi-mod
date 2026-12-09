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

package io.codelaser.maddi.modification.analyzer.method;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;

/**
 * From timefold-solver's TravelTimeMatrixEnricher, as the jfocus standardizer rewrites it (2026-12-08).
 * <p>
 * enrich(solverModel) returns solverModel: enrichSingleMatrix returns its parameter on its only return. jfocus moves
 * the try/catch of enrichSingleMatrix into a body method; the locals travel in a TryData (a copy of jfocus's
 * Try.TryData is part of the input). On that code the return value of enrichSingleMatrix gets two links:
 * <pre>
 *     enrichSingleMatrix ← 0:solverModel                  the return value is the parameter
 *     enrichSingleMatrix ∩ this.mapEnrichmentContext       may share content with that field (OBJECT_GRAPH_OVERLAPS)
 * </pre>
 * The second comes from the TryData: solverModel and the service's result both sit in it (set(1, solverModel),
 * td.get(2)), and a value read from the result is stored in mapEnrichmentContext (setResolvedMapLocation).
 * TypeModIndyAnalyzerImpl.doIdentityAnalysis accepts @Identity only when every link from the return value points to
 * the parameter, so the ∩ link makes enrichSingleMatrix, and then enrich, not @Identity. On the code as written (no
 * TryData) both are @Identity.
 * <p>
 * Why it matters: the dedup engine analyses the rewritten code, its copies for unifyPrep and unifyCheck are analysed
 * as written; 'x = enricher.enrich(m)' is read as 'x = m' on one side and as a call result on the other, the
 * standardized forms differ, and the near-clone check refuses.
 * <p>
 * The fix: only the value links of the return value (≡, ←) must point to the parameter; a "may share content" (∩)
 * link, or any other, describes the returned object and does not contradict "returns the parameter". The rule's
 * other condition, every return statement yields the parameter, still rejects a method returning something else on
 * some path (TypeModIndyAnalyzerImpl.isValueLink, gate NOIDENTITYVALUELINKS; TestIdentityValueLinks).
 */
public class TestIdentityThroughTryData extends CommonTest {

    // shared by both inputs: the domain types, and a copy of jfocus's Try (io.codelaser.jfocus.transform.support)
    private static final String COMMON = """
                public interface DistanceMatrix { long get(int from, int to); }
                public static class Location {
                    private DistanceMatrix travelTimeMatrix;
                    private DistanceMatrix distanceMatrix;
                    public void setTravelTimeMatrix(DistanceMatrix m) { this.travelTimeMatrix = m; }
                    public void setDistanceMatrix(DistanceMatrix m) { this.distanceMatrix = m; }
                }
                public interface LocationsAwareSolverModel<S> {
                    List<Location> getLocations();
                    Optional<String> getLocationSetName();
                    void setLocationsNotInMap(List<Location> locations);
                }
                public record TravelTimeAndDistance(DistanceMatrix travelTime, DistanceMatrix distance) { }
                public record TravelTimeAndDistanceWithMetadata(TravelTimeAndDistance travelTimeAndDistance,
                        List<Integer> locationsNotInMapIdx, String resolvedMapLocation) { }
                public interface MapService {
                    TravelTimeAndDistanceWithMetadata getTravelTimeAndDistance(List<Location> locations, String options);
                }
                public interface MapServiceOptionsSupplier {
                    String getOptions(Optional<String> locationSetName);
                }
                public static class MapEnrichmentContext {
                    private String resolvedMapLocation;
                    public void setResolvedMapLocation(String location) { this.resolvedMapLocation = location; }
                    public String getResolvedMapLocation() { return this.resolvedMapLocation; }
                }
                public static class TimefoldRuntimeException extends RuntimeException {
                    public TimefoldRuntimeException(String message, Throwable cause) { super(message, cause); }
                }

                public static class Try {
                    public static TryData run(TryData td) {
                        try {
                            return td.throwingFunction().apply(td);
                        } catch (Throwable e) {
                            return td.withException(e);
                        }
                    }
                    @FunctionalInterface
                    public interface ThrowingFunction {
                        TryData apply(@Independent(hc = true) @Modified TryData o) throws Throwable;
                    }
                    public interface TryData {
                        @NotModified Throwable exception();
                        @GetSet("variables") @NotModified Object get(int i);
                        @GetSet @NotModified ThrowingFunction throwingFunction();
                        @NotModified @Independent TryData with(int i, Object o);
                        @NotModified @Independent TryData withException(Throwable t);
                    }
                    public static class TryDataImpl implements TryData {
                        private final Throwable exception;
                        private final ThrowingFunction throwingFunction;
                        private final Object[] variables;
                        public TryDataImpl(ThrowingFunction throwingFunction, Object[] variables, Throwable exception) {
                            this.exception = exception;
                            this.throwingFunction = throwingFunction;
                            this.variables = variables;
                        }
                        @Override public Throwable exception() { return exception; }
                        @Override public Object get(int i) { return variables[i]; }
                        @Override public ThrowingFunction throwingFunction() { return throwingFunction; }
                        @Override
                        public TryData with(int pos, Object value) {
                            Object[] newVariables = variables.clone();
                            newVariables[pos] = value;
                            return new TryDataImpl(throwingFunction, newVariables, exception);
                        }
                        @Override
                        public TryData withException(Throwable exception) {
                            return new TryDataImpl(throwingFunction, variables, exception);
                        }
                        public static class Builder {
                            private final Object[] variables = new Object[20];
                            private ThrowingFunction bodyThrowingFunction;
                            public Builder body(ThrowingFunction throwingFunction) {
                                this.bodyThrowingFunction = throwingFunction;
                                return this;
                            }
                            public TryDataImpl build() { return new TryDataImpl(bodyThrowingFunction, variables, null); }
                            public Builder set(int pos, Object value) {
                                variables[pos] = value;
                                return this;
                            }
                        }
                    }
                }
            """;

    private static final String HEADER = """
            package a.b;
            import java.util.Collections;
            import java.util.List;
            import java.util.Optional;
            import io.codelaser.maddi.annotation.Independent;
            import io.codelaser.maddi.annotation.Modified;
            import io.codelaser.maddi.annotation.NotModified;
            import io.codelaser.maddi.annotation.method.GetSet;
            public class E {
            """;

    // TravelTimeMatrixEnricher as written in timefold-solver (its other branch, enrichAllTimeframes, left out)
    @Language("java")
    private static final String AS_WRITTEN = HEADER + COMMON + """
                public static class TravelTimeMatrixEnricher {
                    private final MapService mapService;
                    private final MapServiceOptionsSupplier optionsSupplier;
                    private final MapEnrichmentContext mapEnrichmentContext;
                    public TravelTimeMatrixEnricher(MapService mapService, MapServiceOptionsSupplier optionsSupplier,
                                                    MapEnrichmentContext mapEnrichmentContext) {
                        this.mapService = mapService;
                        this.optionsSupplier = optionsSupplier;
                        this.mapEnrichmentContext = mapEnrichmentContext;
                    }
                    public LocationsAwareSolverModel<?> enrich(LocationsAwareSolverModel<?> solverModel) {
                        return enrichSingleMatrix(solverModel);
                    }
                    private LocationsAwareSolverModel<?> enrichSingleMatrix(LocationsAwareSolverModel<?> solverModel) {
                        List<Location> locations = solverModel.getLocations();
                        TravelTimeAndDistanceWithMetadata travelTimeAndDistance;
                        try {
                            travelTimeAndDistance = mapService.getTravelTimeAndDistance(locations,
                                    optionsSupplier.getOptions(solverModel.getLocationSetName()));
                        } catch (TimefoldRuntimeException e) {
                            throw e;
                        } catch (Exception e) {
                            throw new TimefoldRuntimeException("map service", e);
                        }
                        locations.forEach(location -> {
                            location.setTravelTimeMatrix(travelTimeAndDistance.travelTimeAndDistance().travelTime());
                            location.setDistanceMatrix(travelTimeAndDistance.travelTimeAndDistance().distance());
                        });
                        solverModel.setLocationsNotInMap(convertIdxToLocations(travelTimeAndDistance.locationsNotInMapIdx(), locations));
                        mapEnrichmentContext.setResolvedMapLocation(travelTimeAndDistance.resolvedMapLocation());
                        return solverModel;
                    }
                    private List<Location> convertIdxToLocations(List<Integer> idx, List<Location> locations) {
                        if (idx == null) return Collections.emptyList();
                        return idx.stream().filter(i -> i != null && i < locations.size()).map(locations::get).toList();
                    }
                }
            }
            """;

    // the same class as jfocus rewrites its try/catch (printed from the timefold-solver run)
    @Language("java")
    private static final String REWRITTEN = HEADER + COMMON + """
                public static class TravelTimeMatrixEnricher {
                    private final MapService mapService;
                    private final MapServiceOptionsSupplier optionsSupplier;
                    private final MapEnrichmentContext mapEnrichmentContext;
                    public TravelTimeMatrixEnricher(MapService mapService, MapServiceOptionsSupplier optionsSupplier,
                                                    MapEnrichmentContext mapEnrichmentContext) {
                        this.mapService = mapService;
                        this.optionsSupplier = optionsSupplier;
                        this.mapEnrichmentContext = mapEnrichmentContext;
                    }
                    public LocationsAwareSolverModel<?> enrich(LocationsAwareSolverModel<?> solverModel) {
                        return enrichSingleMatrix(solverModel);
                    }
                    private Try.TryData enrichSingleMatrixBody(Try.TryData td) {
                        List<Location> locations = (List<Location>) td.get(0);
                        LocationsAwareSolverModel<?> solverModel = (LocationsAwareSolverModel<?>) td.get(1);
                        TravelTimeAndDistanceWithMetadata travelTimeAndDistance = null;
                        travelTimeAndDistance = this.mapService.getTravelTimeAndDistance(locations,
                                this.optionsSupplier.getOptions(solverModel.getLocationSetName()));
                        return td.with(2, travelTimeAndDistance);
                    }
                    private LocationsAwareSolverModel<?> enrichSingleMatrix(LocationsAwareSolverModel<?> solverModel) {
                        List<Location> locations = solverModel.getLocations();
                        TravelTimeAndDistanceWithMetadata travelTimeAndDistance;
                        Try.TryData tdIn = new Try.TryDataImpl.Builder().set(0, locations).set(1, solverModel)
                                .body(this::enrichSingleMatrixBody).build();
                        Try.TryData td = Try.run(tdIn);
                        travelTimeAndDistance = (TravelTimeAndDistanceWithMetadata) td.get(2);
                        if (td.exception() instanceof TimefoldRuntimeException e) {
                            throw e;
                        } else {
                            if (td.exception() instanceof Exception e0) {
                                throw new TimefoldRuntimeException("map service", e0);
                            } else {
                                if (td.exception() instanceof Error e1) {
                                    throw e1;
                                }
                            }
                        }
                        locations.forEach(location -> {
                            location.setTravelTimeMatrix(travelTimeAndDistance.travelTimeAndDistance().travelTime());
                            location.setDistanceMatrix(travelTimeAndDistance.travelTimeAndDistance().distance());
                        });
                        solverModel.setLocationsNotInMap(convertIdxToLocations(travelTimeAndDistance.locationsNotInMapIdx(), locations));
                        this.mapEnrichmentContext.setResolvedMapLocation(travelTimeAndDistance.resolvedMapLocation());
                        return solverModel;
                    }
                    private List<Location> convertIdxToLocations(List<Integer> idx, List<Location> locations) {
                        if (idx == null) return Collections.emptyList();
                        return idx.stream().filter(i -> i != null && i < locations.size()).map(locations::get).toList();
                    }
                }
            }
            """;

    private TypeInfo enricher(String input) {
        TypeInfo E = javaInspector.parse("a.b.E", input);
        List<Info> ao = prepWork(E);
        analyzer.go(ao);
        return E.findSubType("TravelTimeMatrixEnricher");
    }

    private static String returnLinks(MethodInfo m) {
        MethodLinkedVariablesImpl mlv = m.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
        return mlv == null ? "no links" : mlv.ofReturnValue().toString();
    }

    @DisplayName("as written: enrichSingleMatrix and enrich are @Identity")
    @Test
    public void asWritten() {
        TypeInfo enricher = enricher(AS_WRITTEN);
        MethodInfo single = enricher.findUniqueMethod("enrichSingleMatrix", 1);
        assertTrue(single.isIdentity(), "enrichSingleMatrix as written; return value links: " + returnLinks(single));
        assertTrue(enricher.findUniqueMethod("enrich", 1).isIdentity(), "enrich as written");
    }

    @DisplayName("rewritten with a TryData: enrichSingleMatrix and enrich stay @Identity")
    @Test
    public void rewrittenWithTryData() {
        TypeInfo enricher = enricher(REWRITTEN);
        MethodInfo single = enricher.findUniqueMethod("enrichSingleMatrix", 1);
        assertTrue(single.isIdentity(), "enrichSingleMatrix rewritten; return value links: " + returnLinks(single));
        assertTrue(enricher.findUniqueMethod("enrich", 1).isIdentity(), "enrich rewritten");
    }
}
