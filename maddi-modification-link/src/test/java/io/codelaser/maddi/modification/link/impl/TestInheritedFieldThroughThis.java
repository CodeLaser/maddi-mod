package io.codelaser.maddi.modification.link.impl;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * An inherited field is one variable, read as "token" (its default scope is the this of the type declaring it) and as
 * "this.token" in the subclass. Handler.this joins a group in reply.setHandler(this): its fields must be found there,
 * whichever "this" they came with first. Crashed on the id graph (gate IDPRIMARY) in FollowGraph.
 */
public class TestInheritedFieldThroughThis extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class Token { int n; void touch() { ++n; } }
                static class Context { Token token; Token getToken() { return token; } void setToken(Token t) { this.token = t; } }
                static class Info { Token token; Info(Token t) { this.token = t; } }
                static abstract class Base { protected Context context; public Context getContext() { return context; } Token baseToken() { return context.getToken(); } }
                static abstract class Middle extends Base { protected Token token; void initToken() { if (token == null) { token = getContext().getToken(); } } }
                static class Handler extends Middle {
                    private Info info;
                    void end(boolean b) {
                        initToken();
                        info = new Info(token);
                        Token u = getContext().getToken();
                        Reply reply = new Reply();
                        reply.setHandler(this);
                        Reader reader = new Reader();
                        reader.setReply(reply);
                        info = new Info(baseToken());
                    }
                    void end2() {
                        Reply reply = new Reply();
                        reply.setHandler(this);
                        token = context.getToken();
                        info = new Info(getContext().getToken());
                    }
                }
                static class Reply extends Middle { private Handler handler; void setHandler(Handler h) { this.handler = h; this.context = h.getContext(); this.token = h.token; } }
                static class Reader { private Reply reply; void setReply(Reply r) { this.reply = r; } }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);
    }
}
