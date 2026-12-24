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

package io.codelaser.maddi.modification.analyzer.eventual;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;

/**
 * After the mark, a link that says only 'something of this instance is in there' ({@code print.§$s ∩
 * this.statements.§es}) is judged by the instance's side: when that commits, what is shared does. The shape of
 * {@code IfElseStatementImpl.print}: the elements print themselves into a mutable builder. Gate NOWHOLECONTENT; this
 * small version commits with the gate as well, the witness for the rule is TestEventualRatchet (Element, Statement).
 * And before the mark nothing changes: an argument stored inside a new object in a field, as in langchain4j's
 * {@code DefaultRetrievalAugmentorBuilder.contentRetriever}, stays dependent.
 */
public class TestEventualUnknownContent extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            import io.codelaser.maddi.annotation.eventual.Mark;
            import io.codelaser.maddi.support.SetOnce;
            import java.util.ArrayList;
            import java.util.Arrays;
            import java.util.Collection;
            import java.util.Collections;
            import java.util.List;

            public class B {
              interface Piece { String write(); }
              interface Out {
                Out add(Piece... pieces);
                Out add(Out... outs);
                List<Piece> list();
              }
              static class OutImpl implements Out {
                private final List<Piece> list = new ArrayList<>();
                @Override public Out add(Piece... pieces) { Collections.addAll(list, pieces); return this; }
                @Override public Out add(Out... outs) {
                  Arrays.stream(outs).flatMap(o -> o.list().stream()).forEach(list::add);
                  return this;
                }
                @Override public List<Piece> list() { return list; }
              }
              interface Printable { Out print(); }
              static class Leaf implements Piece, Printable {
                private final SetOnce<String> t = new SetOnce<>();
                @Mark("t") void commit(String s) { t.set(s); }
                @Override public String write() { return t.get(); }
                @Override public Out print() { return new OutImpl().add(this); }
              }
              interface Node {
                @Mark("t") void commit(String s);
                Out print();
              }
              static class Block implements Node {
                private final Leaf first = new Leaf();
                private final List<Leaf> leaves;
                Block(List<Leaf> in) { this.leaves = List.copyOf(in); }
                @Override public void commit(String s) { first.commit(s); }
                @Override public Out print() {
                  Out out = new OutImpl().add(first.print());
                  for (Printable n : leaves) out.add(n.print());
                  return out;
                }
              }

              interface Retriever { void retrieve(String s); }
              static class R implements Retriever {
                private int i;
                @Override public void retrieve(String s) { ++i; }
              }
              interface Router { Collection<Retriever> route(String query); }
              static class DefaultRouter implements Router {
                private final Collection<Retriever> retrievers;
                DefaultRouter(Retriever... in) { this(Arrays.asList(in)); }
                DefaultRouter(Collection<Retriever> in) { this.retrievers = Collections.unmodifiableCollection(ensureNotEmpty(in, "in")); }
                @Override public Collection<Retriever> route(String query) { return retrievers; }
              }
              static <T> T ensureNotNull(T t, String name) {
                if (t == null) throw new IllegalArgumentException(name);
                return t;
              }
              static <T extends Collection<?>> T ensureNotEmpty(T t, String name) {
                if (t == null || t.isEmpty()) throw new IllegalArgumentException(name);
                return t;
              }
              static class Builder {
                private Router router;
                Builder retriever(Retriever retriever) { this.router = new DefaultRouter(ensureNotNull(retriever, "r")); return this; }
                Router router() { return router; }
              }
            }
            """;

    @DisplayName("content of the instance that commits may be anywhere; stored content stays dependent before the mark")
    @Test
    public void test() {
        TypeInfo B = javaInspector.parse("B", INPUT);
        List<Info> ao = prepWork(B);
        analyzer.go(ao);
        Value.EventuallyImmutable node = B.findSubType("Node").analysis().getOrDefault(
                PropertyImpl.EVENTUALLY_IMMUTABLE_TYPE, ValueImpl.EventuallyImmutableImpl.NOT_EVENTUAL);
        assertTrue(B.findSubType("Builder").findUniqueMethod("retriever", 1).parameters().getFirst().analysis()
                .getOrDefault(PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.DEPENDENT).isDependent(),
                "the router in the field holds the retriever");
        assertTrue(node.isEventual() && node.immutableAfterMark().isAtLeastImmutableHC(), "is " + node);
    }
}
