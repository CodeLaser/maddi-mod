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

import org.intellij.lang.annotations.Language;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;

/**
 * A subclass setter that delegates to its supertype's ('return (B) super.context(c);') has a summary in terms of its
 * 'super'. At a call it is the object's: 'super' must not reach the caller, also when the object has no primary
 * (a call result that links to nothing, such as an independent factory's). In langchain4j's
 * AbstractGuardrailExecutor.fireObservabilityEvent, a first visit before the factory's summary had its return link
 * left 'super.invocationContext', 'super.§p', ... in the caller's summary, and the parameter's verdict varied with
 * timing (NOORPHANTHIS). This input gives the shapes; the early-visit state itself is not reproduced here.
 */
public class TestSuperSetterChain extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            import io.codelaser.maddi.annotation.Independent;
            public class X {
                static class Context { List<String> list; }
                interface Event {
                    Context context();
                    abstract class Builder<T extends Event> {
                        private Context context;
                        public Context context() { return context; }
                        public Builder<T> context(Context context) { this.context = context; return this; }
                        public abstract T build();
                    }
                }
                interface Executed<P> extends Event {
                    P request();
                    abstract class EventBuilder<P, T extends Executed<P>> extends Builder<T> {
                        private P request;
                        public EventBuilder<P, T> request(P request) { this.request = request; return this; }
                        @Override
                        public EventBuilder<P, T> context(Context context) {
                            return (EventBuilder<P, T>) super.context(context);
                        }
                    }
                }
                interface Registrar { void fireEvent(Event e); }
                static abstract class Executor<P, E extends Executed<P>> {
                    abstract Executed.EventBuilder<P, E> newBuilder();
                    @Independent abstract Executed.EventBuilder<P, E> freshBuilder();
                    abstract Registrar registrar();
                    void fire(Context context, P request) {
                        registrar().fireEvent(newBuilder().context(context).request(request).build());
                    }
                    void fireFresh(Context context, P request) {
                        registrar().fireEvent(freshBuilder().context(context).request(request).build());
                    }
                    Executed.EventBuilder<P, E> make(Context context) { return newBuilder().context(context); }
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        prepWork(X);
        LinkComputer lc = new LinkComputerImpl(javaInspector);
        lc.doPrimaryType(X);
        TypeInfo executed = X.findSubType("Executed");
        TypeInfo eventBuilder = executed.findSubType("EventBuilder");
        TypeInfo executor = X.findSubType("Executor");

        // the setter's own summary speaks of its 'super'
        assertEquals("[0:context*→super*.context] --> context.context←super*.context,context.context→super*.context,"
                     + "context.context←0:context*,context←super*",
                lc.doMethod(eventBuilder.findUniqueMethod("context", 1)).toString());

        // its callers never do
        assertEquals("[-, -] --> -", lc.doMethod(executor.findUniqueMethod("fire", 2)).toString());
        assertEquals("[-, -] --> -", lc.doMethod(executor.findUniqueMethod("fireFresh", 2)).toString());
        String make = lc.doMethod(executor.findUniqueMethod("make", 1)).toString();
        assertTrue(make.contains("make.context←0:context*") && !make.contains("super"), make);
    }
}
