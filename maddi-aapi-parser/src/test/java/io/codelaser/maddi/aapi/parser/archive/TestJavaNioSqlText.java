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

package io.codelaser.maddi.aapi.parser.archive;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.text.MessageFormat;

import org.junit.jupiter.api.Test;

import io.codelaser.maddi.aapi.parser.CommonTest;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;

/**
 * CodeLaser/maddi-mod#56: the read accessors of java.nio's buffers, java.sql.ResultSet's getters and
 * MessageFormat.format's arguments, which counted as modified by default. What moves a buffer's position or a result
 * set's cursor stays modifying.
 */
public class TestJavaNioSqlText extends CommonTest {

    @Test
    public void buffer() {
        TypeInfo buffer = compiledTypesManager().typeIfLoaded(Buffer.class);
        for (String name : new String[]{"capacity", "position", "limit", "remaining", "hasRemaining"}) {
            assertTrue(buffer.findUniqueMethod(name, 0).isNonModifying(), name);
        }
        assertFalse(buffer.findUniqueMethod("flip", 0).isNonModifying());
        assertFalse(buffer.findUniqueMethod("position", 1).isNonModifying());
    }

    @Test
    public void byteBuffer() {
        TypeInfo byteBuffer = compiledTypesManager().typeIfLoaded(ByteBuffer.class);
        MethodInfo absolute = byteBuffer.methodStream()
                .filter(m -> "getInt".equals(m.name()) && m.parameters().size() == 1).findFirst().orElseThrow();
        assertTrue(absolute.isNonModifying());
        MethodInfo relative = byteBuffer.findUniqueMethod("getInt", 0);
        assertFalse(relative.isNonModifying());
        assertTrue(byteBuffer.findUniqueMethod("order", 0).isNonModifying());
    }

    @Test
    public void resultSet() {
        TypeInfo resultSet = compiledTypesManager().typeIfLoaded(ResultSet.class);
        long getStrings = resultSet.methodStream().filter(m -> "getString".equals(m.name()))
                .filter(MethodInfo::isNonModifying).count();
        assertTrue(getStrings == 2, "both getString overloads");
        assertTrue(resultSet.findUniqueMethod("wasNull", 0).isNonModifying());
        assertFalse(resultSet.findUniqueMethod("next", 0).isNonModifying());
    }

    @Test
    public void resultSetMetaData() {
        // read-only, every method: through getMetaData() a modifying default made the result set modified
        TypeInfo meta = compiledTypesManager().typeIfLoaded(ResultSetMetaData.class);
        assertTrue(meta.findUniqueMethod("getColumnCount", 0).isNonModifying());
        assertTrue(meta.findUniqueMethod("getColumnType", 1).isNonModifying());
        assertTrue(meta.findUniqueMethod("getColumnName", 1).isNonModifying());
    }

    @Test
    public void messageFormat() {
        TypeInfo messageFormat = compiledTypesManager().typeIfLoaded(MessageFormat.class);
        MethodInfo format = messageFormat.methodStream()
                .filter(m -> "format".equals(m.name()) && m.isStatic()).findFirst().orElseThrow();
        assertTrue(format.isNonModifying());
        assertTrue(format.parameters().get(1).isUnmodified());
    }
}
