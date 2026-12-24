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
package io.codelaser.maddi.run.kotlinmain;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.callgraph.ComputeAnalysisOrder;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.graph.G;
import io.codelaser.maddi.inspection.api.resource.InputConfiguration;
import io.codelaser.maddi.inspection.mixed.MixedProjectInspector;
import io.codelaser.maddi.inspection.resource.InputConfigurationImpl;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.kotlin.api.PlaceholderCensus;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.io.LoadAnalysisResults;

/**
 * A field only READ through a stdlib collection extension -- {@code s.joinToString()}, {@code s.isNotEmpty()},
 * {@code l.firstOrNull()}, {@code s.mapNotNull { .. }}, ... -- must stay unmodified, as the same read in Java does.
 * Uncontracted, each of these extensions MODIFIES its receiver ({@code ShallowMethodAnalyzer}: an unannotated
 * library parameter of a non-immutable type is modified), and the library-call census ranks them first among the
 * calls that hurt: 604 of the 1,739 uncontracted calls with a mutable argument, over detekt/coil/javalin, are in
 * {@code CollectionsKt___CollectionsKt} alone.
 *
 * <p>MEASURED before the contracts: 20 of these 22 read rows said modified. After: 20 unmodified, as Java; the
 * last two, @InlineOnly, once the front end lowered them.
 *
 * <p>Guarded as TestKotlinPredicatesVsJava is: a zero-placeholder census, and a control that does modify.
 */
public class TestKotlinCollectionReadsVsJava {
    private static final Logger LOGGER = LoggerFactory.getLogger(TestKotlinCollectionReadsVsJava.class);

    private static final List<String> ROWS = List.of(
            "JoinToString", "IsNotEmpty", "SingleOrNull", "FirstOrNull", "First", "LastOrNull", "Last",
            "MapNotNull", "Find", "FilterNot", "ToSet", "Count", "CountPredicate", "FlatMap", "OrEmpty", "Plus",
            "Distinct", "SortedBy", "GroupBy", "FirstPredicate", "FilterIsInstance", "Fold", "SeqFilterToList", "SeqAny",
            "SplitArr", "TrimChars", "ArrFirstOrNull", "ArrFind", "SiblingString",
            "SiblingBuilder",
            "FilterNotNull", "Flatten", "IndexOfFirst", "SetPlus", "MapValues",
            "FilterIsInstanceArr", "SeqPlus", "OrEmptyCall", "Decode", "StringBytes",
            "RangeContains", "MatchValues", "KClassName", "FileExt", "DequeFirst", "DelegateRead", "SumInt", "SumLong",
            "JavaClass",
            "MapIndexed", "MaxBy", "ZipArr", "FilterValues", "ToMapPairs", "ArrTakeWhile", "ArrIsEmpty", "CharsString", "SeqFlatMapIterable", "SeqWithIndex", "IndexedVal", "MatchDestructured", "ProgressionFirst", "LazyMode", "FileWrite", "PathWrite", "ToRegexOpt", "SeqBuilder", "MapIndex", "OnEach", "ArrAsList", "ArrBinarySearch", "BytesJoin", "IntsMap", "FirstNotNull", "FindLast", "SumOfSel", "MinOfSel", "ArrOrEmpty", "MinDouble", "MinFloat", "MaxComparable",
            "ToTypedArr", "Unzip", "MapPlusMap", "MapGetValue", "MapAll", "MapMapNotNull", "SetMinus", "ArrDistinct", "ArrPartition", "ArrAssociateWith", "WithIndex", "JoinTo", "FlatMapTo", "StackTrace", "CtxPlus", "CtxGet", "CharRangeIn", "UuidJava",
            // the last census batch (2026-12-23, maddi#268)
            "FilterIndexed", "MapIndexedNotNull", "AssociateBy2", "GroupBy2", "AssociateTo", "FilterTo", "ArrGroupBy", "ArrFilterIndexed", "ArrFindLast", "ArrForEachIndexed", "ArrJoinTo", "MapFilterNot", "MapNone", "MapFlatMapTo", "PutAllArg", "AppendArr", "ArrInputStream", "ArrOrEmptyCall", "MapGetOrElseCall", "SeqFirstNotNull", "ResultFold", "ResultMap", "DurUnit", "UuidBits", "InstantJava", "Base64Dec", "Suppressed", "Control");

    private static final String KOTLIN = """
            package a
            import kotlin.io.path.writeText
            import kotlin.uuid.toJavaUuid
            import kotlin.time.toDuration
            import kotlin.time.toJavaInstant
            class JoinToString(private val s: List<String>) { fun f(): String = s.joinToString() }
            class IsNotEmpty(private val s: Collection<String>) { fun f(): Boolean = s.isNotEmpty() }
            class SingleOrNull(private val s: List<String>) { fun f(): String? = s.singleOrNull() }
            class FirstOrNull(private val s: List<String>) { fun f(): String? = s.firstOrNull() }
            class First(private val s: List<String>) { fun f(): String = s.first() }
            class LastOrNull(private val s: List<String>) { fun f(): String? = s.lastOrNull() }
            class Last(private val s: List<String>) { fun f(): String = s.last() }
            class MapNotNull(private val s: List<String>) { fun f(): List<Int> = s.mapNotNull { it.length } }
            class Find(private val s: List<String>) { fun f(): String? = s.find { it.length == 0 } }
            class FilterNot(private val s: List<String>) { fun f(): List<String> = s.filterNot { it.length == 0 } }
            class ToSet(private val s: List<String>) { fun f(): Set<String> = s.toSet() }
            class Count(private val s: Iterable<String>) { fun f(): Int = s.count() }
            class CountPredicate(private val s: List<String>) { fun f(): Int = s.count { it.length == 0 } }
            class FlatMap(private val s: List<String>) { fun f(): List<Char> = s.flatMap { it.toList() } }
            class OrEmpty(private val s: List<String>?) { fun f(): List<String> = s.orEmpty() }
            class Plus(private val s: List<String>) { fun f(): List<String> = s.plus("x") }
            class Distinct(private val s: List<String>) { fun f(): List<String> = s.distinct() }
            class SortedBy(private val s: List<String>) { fun f(): List<String> = s.sortedBy { it.length } }
            class GroupBy(private val s: List<String>) { fun f(): Map<Int, List<String>> = s.groupBy { it.length } }
            class FirstPredicate(private val s: List<String>) { fun f(): String = s.first { it.length == 0 } }
            class FilterIsInstance(private val s: List<Any>) { fun f(): List<String> = s.filterIsInstance<String>() }
            class Fold(private val s: List<String>) { fun f(): Int = s.fold(0) { acc, x -> acc + x.length } }
            class SeqFilterToList(private val s: Sequence<String>) { fun f(): List<String> = s.filter { it.isEmpty() }.toList() }
            class SeqAny(private val s: Sequence<String>) { fun f(): Boolean = s.any { it.isEmpty() } }
            class SplitArr(private val s: Array<String>) { fun f(x: String): List<String> = x.split(*s) }
            class TrimChars(private val s: CharArray) { fun f(x: String): String = x.trim(*s) }
            class ArrFirstOrNull(private val s: Array<String>) { fun f(): String? = s.firstOrNull() }
            class ArrFind(private val s: Array<String>) { fun f(): String? = s.find { it.isEmpty() } }
            class SiblingString(private val s: String) { fun f(x: String): String = x.removeSurrounding(s) }
            class SiblingBuilder(private val s: StringBuilder) { fun f(x: String): String = x.removeSurrounding(s) }
            class FilterNotNull(private val s: List<String?>) { fun f(): List<String> = s.filterNotNull() }
            class Flatten(private val s: List<List<String>>) { fun f(): List<String> = s.flatten() }
            class IndexOfFirst(private val s: List<String>) { fun f(): Int = s.indexOfFirst { it.isEmpty() } }
            class SetPlus(private val s: Set<String>) { fun f(): Set<String> = s + "x" }
            class MapValues(private val s: Map<String, String>) { fun f(): Map<String, Int> = s.mapValues { it.value.length } }
            class FilterIsInstanceArr(private val s: Array<Any>) { fun f(): List<String> = s.filterIsInstance<String>() }
            class SeqPlus(private val s: Sequence<String>) { fun f(): List<String> = (s + "x").toList() }
            class OrEmptyCall(private val s: List<String>?) { fun g(): List<String>? = s; fun f(): List<String> = g().orEmpty() }
            class Decode(private val s: ByteArray) { fun f(): String = s.decodeToString() }
            class StringBytes(private val s: ByteArray) { fun f(): String = String(s) }
            class RangeContains(private val s: IntRange) { fun f(x: Int): Boolean = x in s }
            class MatchValues(private val s: MatchResult) { fun f(): List<String> = s.groupValues }
            class KClassName(private val s: kotlin.reflect.KClass<*>) { fun f(): String? = s.simpleName }
            class FileExt(private val s: java.io.File) { fun f(): String = s.extension }
            class DequeFirst(private val s: ArrayDeque<String>) { fun f(): String = s.first() }
            class DelegateRead(private val s: kotlin.properties.ReadOnlyProperty<Any?, String>) {
                fun f(p: kotlin.reflect.KProperty<*>): String = s.getValue(this, p)
            }
            class SumInt(private val s: List<Int>) { fun f(): Int = s.sum() }
            class SumLong(private val s: Collection<Long>) { fun f(): Long = s.sum() }
            class JavaClass(private val s: kotlin.reflect.KClass<String>) { fun f(): Class<String> = s.java }
            class MapIndexed(private val s: List<String>) { fun f(): List<String> = s.mapIndexed { i, x -> x + i } }
            class MaxBy(private val s: List<String>) { fun f(): String? = s.maxByOrNull { it.length } }
            class ZipArr(private val s: Array<String>) { fun f(l: List<String>): List<Pair<String, String>> = l.zip(s) }
            class ToTypedArr(private val s: Collection<String>) { fun f(): Array<String> = s.toTypedArray() }
            class Unzip(private val s: List<Pair<String, Int>>) { fun f(): Pair<List<String>, List<Int>> = s.unzip() }
            class MapPlusMap(private val s: Map<String, Int>) { fun f(m: Map<String, Int>): Map<String, Int> = s + m }
            class MapGetValue(private val s: Map<String, Int>) { fun f(): Int = s.getValue("x") }
            class MapAll(private val s: Map<String, Int>) { fun f(): Boolean = s.all { it.value > 0 } }
            class MapMapNotNull(private val s: Map<String, Int>) { fun f(): List<String> = s.mapNotNull { it.key } }
            class SetMinus(private val s: Set<String>) { fun f(): Set<String> = s - "x" }
            class ArrDistinct(private val s: Array<String>) { fun f(): List<String> = s.distinct() }
            class ArrPartition(private val s: Array<String>) { fun f(): Pair<List<String>, List<String>> = s.partition { it.isEmpty() } }
            class ArrAssociateWith(private val s: Array<String>) { fun f(): Map<String, Int> = s.associateWith { it.length } }
            class WithIndex(private val s: List<String>) { fun f(): Int = s.withIndex().count() }
            class JoinTo(private val s: List<String>) { fun f(): String = s.joinTo(StringBuilder()).toString() }
            class FlatMapTo(private val s: List<String>) { fun f(): MutableList<Char> = s.flatMapTo(mutableListOf()) { it.toList() } }
            class StackTrace(private val s: Throwable) { fun f(): String = s.stackTraceToString() }
            class CtxPlus(private val s: kotlin.coroutines.CoroutineContext) { fun f(c: kotlin.coroutines.CoroutineContext): kotlin.coroutines.CoroutineContext = s + c }
            class CtxGet(private val s: kotlin.coroutines.CoroutineContext) { fun f(): kotlin.coroutines.ContinuationInterceptor? = s[kotlin.coroutines.ContinuationInterceptor.Key] }
            class CharRangeIn(private val s: CharRange) { fun f(c: Char): Boolean = c in s }
            @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
            class UuidJava(private val s: kotlin.uuid.Uuid) { fun f(): java.util.UUID = s.toJavaUuid() }
            class FilterValues(private val s: Map<String, String>) { fun f(): Map<String, String> = s.filterValues { it.isEmpty() } }
            class ToMapPairs(private val s: Array<Pair<String, String>>) { fun f(): Map<String, String> = s.toMap() }
            class ArrTakeWhile(private val s: Array<String>) { fun f(): List<String> = s.takeWhile { it.isEmpty() } }
            class ArrIsEmpty(private val s: Array<String>) { fun f(): Boolean = s.isEmpty() }
            class CharsString(private val s: CharArray) { fun f(): String = String(s) }
            class SeqFlatMapIterable(private val s: Sequence<String>) { fun f(): List<String> = s.flatMap { listOf(it) }.toList() }
            class SeqWithIndex(private val s: Sequence<String>) { fun f(): Int = s.withIndex().count() }
            class IndexedVal(private val s: IndexedValue<String>) { fun f(): String = s.value }
            class MatchDestructured(private val s: MatchResult) { fun f(): MatchResult = s.destructured.match }
            class ProgressionFirst(private val s: IntProgression) { fun f(): Int = s.first }
            class LazyMode(private val s: LazyThreadSafetyMode) { fun f(): Lazy<Int> = lazy(s) { 1 } }
            class FileWrite(private val s: java.io.File) { fun f() { s.writeText("x") } }
            class PathWrite(private val s: java.nio.file.Path) { fun f() { s.writeText("x") } }
            class ToRegexOpt(private val s: RegexOption) { fun f(x: String): Regex = x.toRegex(s) }
            class SeqBuilder(private val s: List<String>) { fun f(): Sequence<String> = sequence { yieldAll(s) } }
            class MapIndex(private val s: Map<String, String>) { fun f(k: String): String? = s[k] }
            class OnEach(private val s: List<String>) { fun f(): List<String> = s.onEach { it.length } }
            class ArrAsList(private val s: Array<String>) { fun f(): List<String> = s.asList() }
            class ArrBinarySearch(private val s: IntArray) { fun f(): Int = s.binarySearch(3) }
            class BytesJoin(private val s: ByteArray) { fun f(): String = s.joinToString("") { it.toString() } }
            class IntsMap(private val s: IntArray) { fun f(): List<String> = s.map { it.toString() } }
            class FirstNotNull(private val s: List<String>) { fun f(): Int? = s.firstNotNullOfOrNull { it.toIntOrNull() } }
            class FindLast(private val s: List<String>) { fun f(): String? = s.findLast { it.isEmpty() } }
            class SumOfSel(private val s: List<String>) { fun f(): Int = s.sumOf { it.length } }
            class MinOfSel(private val s: List<String>) { fun f(): Int = s.minOf { it.length } }
            class ArrOrEmpty(private val s: Array<String>?) { fun f(): Array<String> = s.orEmpty() }
            class MinDouble(private val s: List<Double>) { fun f(): Double = s.min() }
            class MinFloat(private val s: List<Float>) { fun f(): Float = s.min() }
            class MaxComparable(private val s: List<String>) { fun f(): String = s.max() }
            class FilterIndexed(private val s: List<String>) { fun f(): List<String> = s.filterIndexed { i, _ -> i > 0 } }
            class MapIndexedNotNull(private val s: List<String>) { fun f(): List<String> = s.mapIndexedNotNull { i, x -> if (i > 0) x else null } }
            class AssociateBy2(private val s: List<String>) { fun f(): Map<Int, String> = s.associateBy({ it.length }, { it }) }
            class GroupBy2(private val s: List<String>) { fun f(): Map<Int, List<String>> = s.groupBy({ it.length }, { it }) }
            class AssociateTo(private val s: List<String>) { fun f(): Map<String, Int> = s.associateTo(HashMap()) { it to it.length } }
            class FilterTo(private val s: List<String>) { fun f(): MutableList<String> = s.filterTo(ArrayList()) { it.isEmpty() } }
            class ArrGroupBy(private val s: Array<String>) { fun f(): Map<Int, List<String>> = s.groupBy { it.length } }
            class ArrFilterIndexed(private val s: Array<String>) { fun f(): List<String> = s.filterIndexed { i, _ -> i > 0 } }
            class ArrFindLast(private val s: Array<String>) { fun f(): String? = s.findLast { it.isEmpty() } }
            class ArrForEachIndexed(private val s: Array<String>) { fun f(b: StringBuilder) { s.forEachIndexed { i, x -> b.append(i).append(x) } } }
            class ArrJoinTo(private val s: Array<String>) { fun f(): String = s.joinTo(StringBuilder()).toString() }
            class MapFilterNot(private val s: Map<String, Int>) { fun f(): Map<String, Int> = s.filterNot { it.value > 0 } }
            class MapNone(private val s: Map<String, Int>) { fun f(): Boolean = s.none { it.value > 0 } }
            class MapFlatMapTo(private val s: Map<String, Int>) { fun f(): MutableList<String> = s.flatMapTo(ArrayList()) { listOf(it.key) } }
            class PutAllArg(private val s: List<Pair<String, Int>>) { fun f(m: MutableMap<String, Int>) { m.putAll(s) } }
            class AppendArr(private val s: Array<String>) { fun f(b: StringBuilder) { b.append(*s) } }
            class ArrInputStream(private val s: ByteArray) { fun f(): Int = s.inputStream().available() }
            class ArrOrEmptyCall(private val s: Array<String>?) { fun g(): Array<String>? = s; fun f(): Array<String> = g().orEmpty() }
            class MapGetOrElseCall(private val s: Map<String, Int>) { fun g(): Map<String, Int> = s; fun f(k: String): Int = g().getOrElse(k) { 0 } }
            class SeqFirstNotNull(private val s: Sequence<String>) { fun f(): Int? = s.firstNotNullOfOrNull { it.toIntOrNull() } }
            class ResultFold(private val s: Result<StringBuilder>) { fun f(): Int = s.fold(onFailure = { 0 }, onSuccess = { it.length }) }
            class ResultMap(private val s: Result<StringBuilder>) { fun f(): Result<Int> = s.map { it.length } }
            class DurUnit(private val s: kotlin.time.DurationUnit) { fun f(): kotlin.time.Duration = 3L.toDuration(s) }
            @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
            class UuidBits(private val s: kotlin.uuid.Uuid) { fun f(): Long = s.toLongs { a, b -> a + b } }
            class InstantJava(private val s: kotlin.time.Instant) { fun f(): java.time.Instant = s.toJavaInstant() }
            @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
            class Base64Dec(private val s: kotlin.io.encoding.Base64) { fun f(x: String): ByteArray = s.decode(x) }
            class Suppressed(private val s: Throwable) { fun f(t: Throwable) { t.addSuppressed(s) } }
            class Control(private val s: MutableList<String>) { fun f() { s.clear() } }
            """;

    private static final String JAVA = """
            package b;
            import java.util.List;
            public final class J {
                private final List<String> s;
                public J(List<String> s) { this.s = s; }
                public String f() { return String.join(", ", s); }
            }
            """;

    @Test
    public void aReadOnlyExtensionLeavesTheFieldUnmodified(@TempDir Path tmp) throws Exception {
        Set<TypeInfo> primaryTypes = analyze(tmp, KOTLIN);
        String verdicts = Stream.concat(Stream.of("b.J"), ROWS.stream().map(r -> "a." + r))
                .map(fqn -> fqn + " " + unmodified(type(primaryTypes, fqn)))
                .collect(Collectors.joining("\n"));
        LOGGER.info("field verdicts:\n{}", verdicts);
        // Negative control, run against the archive BEFORE each row's contract: SeqFilterToList, SeqAny, TrimChars,
        // ArrFirstOrNull, ArrFind, MapValues, FilterIsInstanceArr, Decode, RangeContains, FileExt, DequeFirst and DelegateRead
        // (a DECISION, see KotlinProperties) were false, so they prove their contract. FilterNotNull, Flatten, IndexOfFirst, SetPlus, SeqPlus, OrEmptyCall,
        // MatchValues and KClassName were already true (the jdk preload below makes Iterable/Set parameters
        // unmodified by default): they guard parity, not a contract.
        // The Sibling rows call removeSurrounding, which has NO contract but lives in a part class that has some: the
        // hints compiler used to ship defaults for such a sibling computed without the jdk results (String and
        // CharSequence mutable), so both fields read false. AnalysisHintsCompiler's preloadResults fixed it.
        // SumInt, SumLong and JavaClass were false against the archive before their contracts, WITH the front end already
        // building the stdlib under its JVM names (2026-10-10, #15): before that, no contract could have reached them,
        // because `sum` over an Iterable<Int> and over an Iterable<Long> were one signature and `KClass.java` was `getJava`.
        // The second batch (2026-10-10, #15): MapIndexed, MaxBy, ZipArr, FilterValues, ToMapPairs, ArrTakeWhile,
        // SeqFlatMapIterable, SeqWithIndex, LazyMode and FileWrite were false against the archive before their contracts.
        // ArrIsEmpty, CharsString and ToRegexOpt are front-end lowerings of @InlineOnly calls, already in place for that
        // run, as is MapIndex (`s[k]`, the @InlineOnly Map.get); IndexedVal, MatchDestructured, ProgressionFirst and
        // PathWrite were already true and guard parity.
        // OnEach, ArrAsList and ArrBinarySearch were false before their contracts (2026-10-10). Array.orEmpty() is REIFIED,
        // so ACC_SYNTHETIC like filterIsInstance: no method the hints parser can see, so the front end lowers it
        // (ArrOrEmpty), as it lowers the @InlineOnly loops to contracted chains (FirstNotNull, FindLast, SumOfSel,
        // MinOfSel; InlineOnlyLoopTest). All five were false before the lowering.
        // MinDouble, MinFloat and MaxComparable call the three same-erasure `minOrThrow`/`maxOrThrow` overloads on the
        // field itself (MinOfSel hands minOrThrow a fresh list, so it never needed them). They need the hints parser's
        // full-signature match and the shadow's `$Tag` names (TestAnalysisHintsParserOverloads).
        // ⚠ Every negative control in these notes was measured with the stdlib on the class path ONLY; the setup has since
        // been made the one a build tool hands over (see above), and the rows still agree with Java under it.
        // SeqBuilder needs the right overload too (ResolvedOverloadTest: `yieldAll(list)` bound the draining Iterator one).
        // The census batch of 2026-11-15 (#15; the four Kotlin corpora, uncontracted calls that read a data argument as
        // modified): ToTypedArr through UuidJava. Against the archive before their contracts, all were false except
        // ToTypedArr and JoinTo. ToTypedArr is REIFIED (ACC_SYNTHETIC, no method to contract): the front end lowers it
        // to Collection.toArray(new T[0]), which the jdk archive contracts, so it was true as soon as the lowering
        // was in. JoinTo's receiver, an Iterable, is unmodified by default; it guards parity.
        // isNotEmpty and orEmpty are @InlineOnly: no method for a contract to name. They were the two rows left wrong by
        // the contracts, and the front end's lowering to the call kotlinc inlines (TestInlineOnlyLowering) fixed them.
        assertEquals("""
                b.J true
                a.JoinToString true
                a.IsNotEmpty true
                a.SingleOrNull true
                a.FirstOrNull true
                a.First true
                a.LastOrNull true
                a.Last true
                a.MapNotNull true
                a.Find true
                a.FilterNot true
                a.ToSet true
                a.Count true
                a.CountPredicate true
                a.FlatMap true
                a.OrEmpty true
                a.Plus true
                a.Distinct true
                a.SortedBy true
                a.GroupBy true
                a.FirstPredicate true
                a.FilterIsInstance true
                a.Fold true
                a.SeqFilterToList true
                a.SeqAny true
                a.SplitArr true
                a.TrimChars true
                a.ArrFirstOrNull true
                a.ArrFind true
                a.SiblingString true
                a.SiblingBuilder true
                a.FilterNotNull true
                a.Flatten true
                a.IndexOfFirst true
                a.SetPlus true
                a.MapValues true
                a.FilterIsInstanceArr true
                a.SeqPlus true
                a.OrEmptyCall true
                a.Decode true
                a.StringBytes true
                a.RangeContains true
                a.MatchValues true
                a.KClassName true
                a.FileExt true
                a.DequeFirst true
                a.DelegateRead true
                a.SumInt true
                a.SumLong true
                a.JavaClass true
                a.MapIndexed true
                a.MaxBy true
                a.ZipArr true
                a.FilterValues true
                a.ToMapPairs true
                a.ArrTakeWhile true
                a.ArrIsEmpty true
                a.CharsString true
                a.SeqFlatMapIterable true
                a.SeqWithIndex true
                a.IndexedVal true
                a.MatchDestructured true
                a.ProgressionFirst true
                a.LazyMode true
                a.FileWrite true
                a.PathWrite true
                a.ToRegexOpt true
                a.SeqBuilder true
                a.MapIndex true
                a.OnEach true
                a.ArrAsList true
                a.ArrBinarySearch true
                a.BytesJoin true
                a.IntsMap true
                a.FirstNotNull true
                a.FindLast true
                a.SumOfSel true
                a.MinOfSel true
                a.ArrOrEmpty true
                a.MinDouble true
                a.MinFloat true
                a.MaxComparable true
                a.ToTypedArr true
                a.Unzip true
                a.MapPlusMap true
                a.MapGetValue true
                a.MapAll true
                a.MapMapNotNull true
                a.SetMinus true
                a.ArrDistinct true
                a.ArrPartition true
                a.ArrAssociateWith true
                a.WithIndex true
                a.JoinTo true
                a.FlatMapTo true
                a.StackTrace true
                a.CtxPlus true
                a.CtxGet true
                a.CharRangeIn true
                a.UuidJava true
                a.FilterIndexed true
                a.MapIndexedNotNull true
                a.AssociateBy2 true
                a.GroupBy2 true
                a.AssociateTo true
                a.FilterTo true
                a.ArrGroupBy true
                a.ArrFilterIndexed true
                a.ArrFindLast true
                a.ArrForEachIndexed true
                a.ArrJoinTo true
                a.MapFilterNot true
                a.MapNone true
                a.MapFlatMapTo true
                a.PutAllArg true
                a.AppendArr true
                a.ArrInputStream true
                a.ArrOrEmptyCall true
                a.MapGetOrElseCall true
                a.SeqFirstNotNull true
                a.ResultFold true
                a.ResultMap true
                a.DurUnit true
                a.UuidBits true
                a.InstantJava true
                a.Base64Dec true
                a.Suppressed true
                a.Control false""", verdicts);
    }

    /** the element type of a primitive array, and a literal of it */
    private static final Map<String, String> ELEMENTS = new TreeMap<>(Map.of("Boolean", "true", "Byte", "1.toByte()",
            "Char", "'a'", "Short", "1.toShort()", "Int", "1", "Long", "1L", "Float", "1f", "Double", "1.0"));

    /** name, the return type of f, its body; E is the element type, V a literal of it */
    private static final List<String[]> PRIMITIVE_ARRAY_READS = Stream.of(
            "Map|List<String>|s.map { it.toString() }", "JoinToString|String|s.joinToString()",
            "Filter|List<E>|s.filter { it == V }", "FilterNot|List<E>|s.filterNot { it == V }",
            "FilterIndexed|List<E>|s.filterIndexed { i, _ -> i > 0 }",
            "TakeWhile|List<E>|s.takeWhile { it == V }", "TakeLastWhile|List<E>|s.takeLastWhile { it == V }",
            "Drop|List<E>|s.drop(1)", "DropLast|List<E>|s.dropLast(1)", "Distinct|List<E>|s.distinct()",
            "ToList|List<E>|s.toList()", "ToMutableList|MutableList<E>|s.toMutableList()", "ToSet|Set<E>|s.toSet()",
            "ToHashSet|HashSet<E>|s.toHashSet()", "Partition|Pair<List<E>, List<E>>|s.partition { it == V }",
            "FlatMap|List<String>|s.flatMap { listOf(it.toString()) }",
            "GroupBy|Map<String, List<E>>|s.groupBy { it.toString() }",
            "GroupBy2|Map<String, List<String>>|s.groupBy({ it.toString() }, { it.toString() })",
            "ZipArray|List<Pair<E, String>>|s.zip(arrayOf(\"x\"))", "ZipSame|List<Pair<E, E>>|s.zip(s)",
            "First|E|s.first()", "FirstPredicate|E|s.first { it == V }", "Last|E|s.last()",
            "FirstOrNull|E?|s.firstOrNull()", "Find|E?|s.find { it == V }", "LastOrNull|E?|s.lastOrNull()",
            "FindLast|E?|s.findLast { it == V }", "LastOrNullPredicate|E?|s.lastOrNull { it == V }",
            "SingleOrNull|E?|s.singleOrNull()", "SingleOrNullPredicate|E?|s.singleOrNull { it == V }",
            "GetOrNull|E?|s.getOrNull(1)", "Contains|Boolean|s.contains(V)", "IndexOf|Int|s.indexOf(V)",
            "Any|Boolean|s.any()", "AnyPredicate|Boolean|s.any { it == V }", "All|Boolean|s.all { it == V }",
            "None|Boolean|s.none()", "NonePredicate|Boolean|s.none { it == V }",
            "ForEach|Unit|s.forEach { println(it) }", "ForEachIndexed|Unit|s.forEachIndexed { i, _ -> println(i) }",
            "Reduce|E|s.reduce { x, _ -> x }", "Indices|IntRange|s.indices", "AsSequence|Sequence<E>|s.asSequence()",
            "ToCollection|MutableList<E>|s.toCollection(ArrayList<E>())",
            "JoinTo|String|s.joinTo(StringBuilder()).toString()", "AsList|List<E>|s.asList()",
            "BinarySearch|Int|s.binarySearch(V)", "Plus|EArray|s.plus(V)", "ToTypedArray|Array<E>|s.toTypedArray()",
            "Control|Unit|s.fill(V)").map(r -> r.split("\\|")).toList();

    /** Kotlin has no binarySearch on a BooleanArray, and refuses contains and indexOf on floating-point arrays. */
    private static boolean inKotlin(String element, String read) {
        return switch (element) {
            case "Boolean" -> !"BinarySearch".equals(read);
            case "Float", "Double" -> !"Contains".equals(read) && !"IndexOf".equals(read);
            default -> true;
        };
    }

    /**
     * A primitive array has its own overload of each function on {@code Array<T>}, and each needs its own contract:
     * every function, on every one of the eight. The control writes.
     */
    @Test
    public void everyPrimitiveArrayHasTheContractsOfAnArrayOfObjects(@TempDir Path tmp) throws Exception {
        StringBuilder kotlin = new StringBuilder("package a\n");
        List<String> reads = new ArrayList<>();
        List<String> controls = new ArrayList<>();
        ELEMENTS.forEach((element, literal) -> PRIMITIVE_ARRAY_READS.forEach(r -> {
            if (inKotlin(element, r[0])) {
                String name = element + r[0];
                kotlin.append("class %s(private val s: %sArray) { fun f(): %s { %s%s } }\n".formatted(name, element,
                        r[1].replaceAll("\\bE(?=\\b|Array)", element), "Unit".equals(r[1]) ? "" : "return ",
                        r[2].replaceAll("\\bE\\b", element).replaceAll("\\bV\\b", literal)));
                ("Control".equals(r[0]) ? controls : reads).add(name);
            }
        }));
        Set<TypeInfo> primaryTypes = analyze(tmp, kotlin.toString());
        assertEquals(List.of(), reads.stream().filter(r -> !unmodified(type(primaryTypes, "a." + r))).toList(),
                "these only read the array");
        assertEquals(List.of(), controls.stream().filter(r -> unmodified(type(primaryTypes, "a." + r))).toList(),
                "these write to it");
    }

    /** Parses the Kotlin source with the Java one beside it, and analyzes both; returns the primary types. */
    private static Set<TypeInfo> analyze(Path tmp, String kotlin) throws Exception {
        Path kDir = tmp.resolve("src/main/kotlin");
        Path jDir = tmp.resolve("src/main/java");
        Files.createDirectories(kDir.resolve("a"));
        Files.createDirectories(jDir.resolve("b"));
        Files.writeString(kDir.resolve("a/K.kt"), kotlin);
        Files.writeString(jDir.resolve("b/J.java"), JAVA);
        // the stdlib as a build tool hands it over: a library source set that each source set DEPENDS on, and a class
        // path part (detekt's inputConfiguration.json lists it both ways). On the class path alone, a field read in
        // `sequence { yieldAll(s) }` came out modified (SeqBuilder) where every real configuration has it unmodified.
        Path stdlibJar = Path.of(kotlinStdlibJar());
        SourceSet stdlib = new SourceSetImpl.Builder().setName(stdlibJar.getFileName().toString())
                .setExternalLibrary(true).setLibrary(true).setUri(stdlibJar.toUri()).build();
        SourceSet javaSet = new SourceSetImpl.Builder().setName("java/main")
                .setSourceDirectories(List.of(jDir)).setUri(jDir.toUri()).setDependencies(List.of(stdlib)).build();
        SourceSet kotlinSet = new SourceSetImpl.Builder().setName("kotlin/main")
                .setSourceDirectories(List.of(kDir)).setUri(kDir.toUri())
                .setDependencies(List.of(javaSet, stdlib)).build();
        InputConfiguration config = new InputConfigurationImpl.Builder()
                .addSourceSets(javaSet).addSourceSets(kotlinSet).addClassPathParts(stdlib).build();
        MixedProjectInspector.Result parsed = new MixedProjectInspector().parse(config);
        Runtime runtime = parsed.getRuntime();
        Set<TypeInfo> primaryTypes = Stream.concat(parsed.getKotlinTypes().stream(), parsed.getJavaTypes().stream())
                .map(TypeInfo::primaryType).collect(Collectors.toUnmodifiableSet());
        PlaceholderCensus census = PlaceholderCensus.of(parsed.getKotlinTypes());
        assertEquals(0, census.getTotal(), "unread Kotlin would make this vacuous: " + census.dumpLines());

        new LoadAnalysisResults(runtime, kotlinSet).go(LoadAnalysisResults.ANALYZED_RESULTS);
        PrepAnalyzer prepAnalyzer = new PrepAnalyzer(runtime,
                new PrepAnalyzer.Options.Builder().setFaultTolerant(true).build());
        G<Info> callGraph = prepAnalyzer.doPrimaryTypesReturnGraph(primaryTypes);
        assertEquals(List.of(), prepAnalyzer.exceptions().stream().map(String::valueOf).toList(),
                "prep must isolate nothing");
        List<Info> order = new ComputeAnalysisOrder().go(callGraph);
        new IteratingAnalyzerImpl(parsed.getJavaInspector(), new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(30).setStopWhenCycleDetectedAndNoImprovements(true).setFaultTolerant(true)
                .build()).analyze(order, callGraph);
        return primaryTypes;
    }

    private static boolean unmodified(TypeInfo type) {
        return type.getFieldByName("s", true).analysis()
                .getOrDefault(PropertyImpl.UNMODIFIED_FIELD, ValueImpl.BoolImpl.FALSE).isTrue();
    }

    private static TypeInfo type(Set<TypeInfo> types, String fqn) {
        return types.stream().filter(t -> fqn.equals(t.fullyQualifiedName())).findFirst()
                .orElseThrow(() -> new AssertionError("no type " + fqn));
    }

    private static String kotlinStdlibJar() {
        String cp = System.getProperty("maddi.k2.classpath", "");
        return Stream.of(cp.split(File.pathSeparator))
                .filter(p -> Path.of(p).getFileName().toString().matches("kotlin-stdlib-\\d[^-]*\\.jar"))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "no kotlin-stdlib jar on -Dmaddi.k2.classpath (" + cp + "); this test cannot run"));
    }
}
