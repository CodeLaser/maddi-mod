
package io.codelaser.maddi.aapi.parser;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl.IndependentImpl;

/** The bulk puts and gets of {@code ByteBuffer} copy: their argument is independent of the buffer (maddi#275). */
public class TestByteBufferCopies extends CommonTest {

    @DisplayName("the hints: independent; what is modified")
    @Test
    public void hints() {
        List<MethodInfo> bulk = compiledTypesManager().typeIfLoaded(ByteBuffer.class).methods().stream()
                .filter(m -> List.of("put", "get").contains(m.name()) && copied(m) != null).toList();
        assertEquals(10, bulk.size());
        for (MethodInfo m : bulk) {
            boolean put = "put".equals(m.name());
            boolean absolute = m.parameters().getFirst().parameterizedType().isInt();
            ParameterInfo copied = copied(m);
            assertTrue(copied.analysis().getOrDefault(PropertyImpl.INDEPENDENT_PARAMETER, IndependentImpl.DEPENDENT)
                    .isIndependent(), m.fullyQualifiedName());
            // a relative put moves the position of a source buffer
            boolean sourceBufferMoves = !absolute && copied.parameterizedType().arrays() == 0;
            assertEquals(put && !sourceBufferMoves, copied.isUnmodified(), m.fullyQualifiedName());
            assertEquals(put || !absolute, m.isModifying(), m.fullyQualifiedName());
        }
    }

    private static ParameterInfo copied(MethodInfo m) {
        return m.parameters().stream().filter(p -> !p.parameterizedType().isPrimitiveExcludingVoid())
                .findFirst().orElse(null);
    }

    @DisplayName("the JDK: copies, and only the relative methods move a position")
    @Test
    public void jdk() {
        ByteBuffer source = ByteBuffer.wrap(new byte[]{1, 2, 3});
        ByteBuffer target = ByteBuffer.allocate(6);
        target.put(0, source, 0, 3);
        assertEquals(0, source.position());
        assertEquals(0, target.position());
        target.put(source);
        assertEquals(3, source.position());
        assertEquals(3, target.position());
        source.put(0, (byte) 9);
        assertEquals(1, target.get(0));

        byte[] read = new byte[3];
        target.get(0, read);
        assertEquals(3, target.position());
        target.put(0, (byte) 8);
        assertArrayEquals(new byte[]{1, 2, 3}, read);
        target.get(read);
        assertEquals(6, target.position());

        byte[] bytes = {4, 5, 6};
        target.put(0, bytes);
        assertEquals(6, target.position());
        bytes[0] = 7;
        assertEquals(4, target.get(0));
    }
}
