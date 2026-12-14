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
package io.codelaser.maddi.modification.analyzer.modification;



import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

public class TestObjectFieldModifiedThroughDowncast extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.concurrent.ExecutionException;
            public class X {
              static final class Failure {
                final Throwable exception;
                int uses;
                Failure(Throwable e) { exception = e; }
                ExecutionException newEx() { uses++; return new ExecutionException(exception); }
              }
              static final class Counter { int n; void inc() { n++; } }
              static class Fut {
                volatile Object valueField;
                Object other;
                Counter counter;
                static Object done(Object obj) throws ExecutionException {
                  if (obj instanceof Failure) { throw ((Failure) obj).newEx(); }
                  return obj;
                }
                static void bump(Object obj) { ((Counter) obj).inc(); }
                Object get() throws ExecutionException {
                  Object local = valueField;
                  if (local != null) { return done(local); }
                  return null;
                }
                Object get2() throws ExecutionException { return done(valueField); }
                void bumpOther() { bump(other); }
                void bumpCounter() { bump(counter); }
                void set(Object v) { valueField = v; }
              }
            }
            """;

    /*
     Bart's ruling (a), 2026-12-13, the engine's half (WriteLinksAndModification.objectField; the reachability pass,
     off here, has TestObjectFieldDowncast): a field declared Object is not modified by what a callee does to the
     object after a downcast. 'done' modifies its Object parameter through '(Failure) obj'; the field handed to it,
     directly (get2) or through a local (get), stays unmodified, and so does the parameter stored into it (set). A
     field declared with the type that is modified (counter) is modified. Guava's AbstractFutureState.valueField in
     blockingGet(). Gate NOOBJECTFIELDCUT.
     'uses++': since maddi 3c9caf357's JDK hints, 'new ExecutionException(cause)' does not modify the cause, so
     newEx() needs a modification of its own for 'done' to modify its parameter through the downcast (in guava
     itself, Failure.newExecutionException() is no longer modifying).
     */
    @Test
    public void test() {
        run(false, System.getenv("NOOBJECTFIELDCUT") == null);
    }

    /*
     The reachability pass's half: ShadowModificationPass.downcastCut, the Object-to-Object step included (gates
     NODOWNCASTCUT, NOOBJECTSOURCECUT). The pass keeps the engine's verdict on a field it does not reach, so the
     engine's cut counts too (NOOBJECTFIELDCUT). The field seed (NOOBJECTFIELDSEED) is no longer needed here: the
     engine's summary does not carry 'this.valueField' any more, so nothing seeds it.
     */
    @Test
    public void reachability() {
        run(true, System.getenv("NODOWNCASTCUT") == null && System.getenv("NOOBJECTSOURCECUT") == null
                  && System.getenv("NOOBJECTFIELDCUT") == null);
    }

    private void run(boolean reachability, boolean cut) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(reachability).build()).analyze(ao);
        TypeInfo fut = X.findSubType("Fut");
        // the callees do modify their parameter, through the downcast
        assertFalse(fut.findUniqueMethod("done", 1).parameters().getFirst().isUnmodified());
        assertFalse(fut.findUniqueMethod("bump", 1).parameters().getFirst().isUnmodified());
        assertEquals(cut, fut.getFieldByName("valueField", true).isUnmodified());
        assertEquals(cut, fut.getFieldByName("other", true).isUnmodified());
        assertFalse(fut.getFieldByName("counter", true).isUnmodified());
        assertEquals(cut, fut.findUniqueMethod("set", 1).parameters().getFirst().isUnmodified());
    }
}
