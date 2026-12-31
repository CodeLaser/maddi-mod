package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#26, the road-to-immutability's useAddNewLine: a callee modifies the content of the container it
 * is handed; what this method put into the container is modified.
 * <p>
 * A callee that knows the content as a type parameter only does not modify it: vavr's Vector.append(element) hands
 * List.of(element) to an appendAll(Iterable<? extends T>) that counts with 'foldLeft(0, (acc, ignored) -> acc + 1)',
 * and some function of that type modifies its argument (useCountAll; 'countAll=modified' and 'count=modified' are
 * overcautious for that reason; not with STOREDTOFUNCTION, CodeLaser/maddi-mod#349).
 * <p>
 * addNewLine, and with it useAddNewLine and useOne, is the book's own example: a function handed to the visit method of
 * an interface in the sources modifies the content of the container it visits (TestFunctionToSourceMethod).
 */
public class TestContentModificationToMembers extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.HashMap;
            import java.util.List;
            import java.util.Map;
            import java.util.function.Consumer;
            class X {
                interface NonEmptyList<T> { void visit(Consumer<T> c); void setFirst(T t); T getFirst(); }
                static class One<T> implements NonEmptyList<T> {
                    private T t;
                    @Override public void visit(Consumer<T> c) { c.accept(t); }
                    @Override public void setFirst(T t) { this.t = t; }
                    @Override public T getFirst() { return t; }
                }
                static void addNewLine(NonEmptyList<StringBuilder> list) { list.visit(sb -> sb.append("\\n")); }
                static void addNewLineFirst(NonEmptyList<StringBuilder> list) { list.getFirst().append("\\n"); }
                static void addToAll(List<StringBuilder> list) { for (StringBuilder sb : list) sb.append("\\n"); }
                static void addToAllLambda(List<StringBuilder> list) { list.forEach(sb -> sb.append("\\n")); }
                static void clear(List<StringBuilder> list) { list.clear(); }
                static int length(List<StringBuilder> list) { int n = 0; for (StringBuilder sb : list) n += sb.length(); return n; }
                static void addToValues(Map<String, StringBuilder> map) { map.values().forEach(sb -> sb.append("\\n")); }
                static String useAddNewLine(StringBuilder in) { NonEmptyList<StringBuilder> list = new One<>(); list.setFirst(in); addNewLine(list); return list.getFirst().toString(); }
                static void useOne(StringBuilder in) { One<StringBuilder> list = new One<>(); list.setFirst(in); addNewLine(list); }
                static void useFirst(StringBuilder in) { NonEmptyList<StringBuilder> list = new One<>(); list.setFirst(in); addNewLineFirst(list); }
                static void useAll(StringBuilder in) { List<StringBuilder> l = new ArrayList<>(); l.add(in); addToAll(l); }
                static void useAllLambda(StringBuilder in) { List<StringBuilder> l = new ArrayList<>(); l.add(in); addToAllLambda(l); }
                static void useOf(StringBuilder in) { addToAll(List.of(in)); }
                static void useValues(StringBuilder in) { Map<String, StringBuilder> m = new HashMap<>(); m.put("a", in); addToValues(m); }
                static void useClear(StringBuilder in) { List<StringBuilder> l = new ArrayList<>(); l.add(in); clear(l); }
                static int useLength(StringBuilder in) { List<StringBuilder> l = new ArrayList<>(); l.add(in); return length(l); }
                static void replace(NonEmptyList<StringBuilder> list) { list.setFirst(new StringBuilder("?")); }
                static void useReplace(StringBuilder in) { NonEmptyList<StringBuilder> list = new One<>(); list.setFirst(in); replace(list); }
                static void useRemove(StringBuilder in) { Map<String, StringBuilder> m = new HashMap<>(); m.put("a", in); remove(m); }
                static void remove(Map<String, StringBuilder> map) { map.remove("a"); }
                static void useOfLength(StringBuilder in) { length(List.of(in)); }
                static void useCopy(StringBuilder in) { addToAll(List.of(new StringBuilder(in))); }
                static void useSecond(StringBuilder in) { StringBuilder other = new StringBuilder(); addToAll(List.of(other, in)); }
                static void useOneFirst(StringBuilder in) { One<StringBuilder> list = new One<>(); list.setFirst(in); addNewLineFirst(list); }
                static class Vec<T> {
                    private Object[] array = new Object[0];
                    Vec<T> append(T element) { return appendAll(List.of(element)); }
                    Vec<T> appendAll(Iterable<? extends T> in) { return fill(in.iterator()); }
                    private Vec<T> fill(java.util.Iterator<? extends T> it) {
                        Vec<T> v = new Vec<>(); int i = 0; v.array = new Object[4];
                        while (it.hasNext() && i < 4) v.array[i++] = it.next();
                        return v;
                    }
                }
                interface Fold<A> { int apply(int acc, A a); }
                static abstract class Tr<T> {
                    abstract T at(int i);
                    int foldLeft(Fold<? super T> f) { int r = 0; for (int i = 0; i < 3; i++) r = f.apply(r, at(i)); return r; }
                    int length() { return foldLeft((acc, ignored) -> acc + 1); }
                }
                static class Single<T> extends Tr<T> {
                    private T t;
                    void put(T t) { this.t = t; }
                    @Override T at(int i) { return t; }
                }
                static class Appender implements Fold<StringBuilder> { @Override public int apply(int acc, StringBuilder a) { a.append(acc); return acc; } }
                static <T> int count(Tr<? extends T> tr) { return tr.length(); }
                static <T> int countAll(Iterable<? extends T> in) { Single<T> s = new Single<>(); for (T t : in) s.put(t); return s.length(); }
                static <T> int useCountAll(T in) { return countAll(List.of(in)); }
                static <T> int useCount(T in) { Single<T> s = new Single<>(); s.put(in); return count(s); }
                static class Line { int n; }
                static <L extends Line> void number(Iterable<L> in) { int i = 0; for (L l : in) l.n = i++; }
                static void useAppend(StringBuilder in) { new Vec<StringBuilder>().appendAll(List.of(in)); }
                static void useNumber(Line in) { number(List.of(in)); }
                static void useOther(StringBuilder in) { List<StringBuilder> l = new ArrayList<>(); List<StringBuilder> k = new ArrayList<>(); l.add(in); addToAll(k); }
            }
            """;

    @DisplayName("what was put into a container whose content a callee modifies")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        X.methods().forEach(m -> sb.append(m.name()).append('=')
                .append(m.parameters().getFirst().isUnmodified() ? "unmodified" : "modified").append('\n'));
        assertEquals("""
                addNewLine=modified
                addNewLineFirst=modified
                addToAll=modified
                addToAllLambda=modified
                clear=modified
                length=unmodified
                addToValues=modified
                useAddNewLine=modified
                useOne=modified
                useFirst=modified
                useAll=modified
                useAllLambda=modified
                useOf=modified
                useValues=modified
                useClear=unmodified
                useLength=unmodified
                replace=modified
                useReplace=unmodified
                useRemove=unmodified
                remove=modified
                useOfLength=unmodified
                useCopy=unmodified
                useSecond=modified
                useOneFirst=modified
                count=%1$s
                countAll=%1$s
                useCountAll=unmodified
                useCount=unmodified
                number=modified
                useAppend=unmodified
                useNumber=modified
                useOther=unmodified
                """.formatted(Gate.isSet("NOSTOREDTOFUNCTION") ? "modified" : "unmodified"), sb.toString());
        assertEquals(true, X.findSubType("Vec").findUniqueMethod("append", 1).parameters().getFirst().isUnmodified());
    }
}
