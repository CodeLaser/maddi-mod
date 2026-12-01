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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.prepwork.io.LoadAnalysisResults;

/**
 * CodeLaser/maddi-mod#56: the side-loaded server-side hints (libs/servlet, libs/spring, libs/protobuf, libs/netty),
 * preloaded as a consumer would ({@code --preload-analysis-results-dirs}). A request only read through its getters, the
 * bind arguments of a JdbcTemplate query, the bytes a protobuf Parser parses and a ChannelHandlerContext asked for its
 * channel are not modified; a response whose status is set, and a stream a Parser reads, are.
 */
public class TestServerSideHints extends CommonTest {

    private static final String BASE = "../../maddi/maddi-aapi-archive/src/main/resources/io/codelaser/maddi/"
                                       + "aapi/archive/analyzedPackageFiles/libs/";

    @Override
    protected List<SourceSet> extraClassPathParts() {
        return List.of(SourceSetImpl.sourceSetOf(jakarta.servlet.ServletRequest.class),
                SourceSetImpl.sourceSetOf(org.springframework.jdbc.core.JdbcTemplate.class),
                SourceSetImpl.sourceSetOf(org.springframework.dao.DataAccessException.class),
                SourceSetImpl.sourceSetOf(org.springframework.beans.factory.InitializingBean.class),
                SourceSetImpl.sourceSetOf(org.springframework.core.env.Environment.class),
                SourceSetImpl.sourceSetOf(org.apache.commons.logging.Log.class), // spring-jcl: JdbcAccessor.logger
                SourceSetImpl.sourceSetOf(com.google.protobuf.Parser.class),
                SourceSetImpl.sourceSetOf(io.netty.channel.ChannelHandlerContext.class),
                SourceSetImpl.sourceSetOf(io.netty.util.concurrent.EventExecutor.class),
                SourceSetImpl.sourceSetOf(io.netty.buffer.ByteBufAllocator.class));
    }

    @BeforeEach
    public void preload() throws IOException {
        for (String lib : List.of("servlet", "spring", "protobuf", "netty")) {
            int loaded = new LoadAnalysisResults(runtime, runtime.stringTypeInfo().compilationUnit().sourceSet())
                    .go(List.of(BASE + lib));
            assertTrue(loaded > 0, "no results loaded from libs/" + lib);
        }
    }

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import com.google.protobuf.Message;
            import com.google.protobuf.Parser;
            import io.netty.channel.Channel;
            import io.netty.channel.ChannelHandlerContext;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            import org.springframework.jdbc.core.JdbcTemplate;
            import java.io.InputStream;
            import java.util.List;
            class X {
                String id(HttpServletRequest request, String name) {
                    String v = request.getParameter(name);
                    return v == null ? request.getHeader("X-Id") + request.getRequestURI() : v;
                }
                void fail(HttpServletResponse response, int status) { response.setStatus(status); }
                List<String> names(JdbcTemplate jdbc, Object[] args) {
                    return jdbc.queryForList("select name from t where a = ? and b = ?", String.class, args);
                }
                Message bytes(Parser<Message> parser, byte[] data) throws Exception { return parser.parseFrom(data); }
                Message stream(Parser<Message> parser, InputStream in) throws Exception { return parser.parseFrom(in); }
                Channel channel(ChannelHandlerContext ctx, String unused) { return ctx.channel(); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(true)
                .build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String m : List.of("id", "fail", "names", "bytes", "stream", "channel")) {
            var params = X.findUniqueMethod(m, 2).parameters();
            sb.append(m).append('=').append(params.get(0).isUnmodified() ? "U" : "M")
                    .append(params.get(1).isUnmodified() ? "U" : "M").append(' ');
        }
        assertEquals("id=UU fail=MU names=UU bytes=UU stream=UM channel=UU ", sb.toString());
    }
}
