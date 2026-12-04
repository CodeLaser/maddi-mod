package io.codelaser.maddi.modification.analyzer.nullability;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

/**
 * CodeLaser/maddi-mod#88: a whole object's null reaches values that are linked only to its contents. guava's
 * MinMaxPriorityQueue.removeAndGet: 'removeAt' may return a null MoveDesc; 'value' is not that return, it shares an
 * element of 'queue' with the MoveDesc's fields; MoveDesc's 'r' receives 'changes.replaced' only where 'changes' is
 * not null.
 */
public class TestWholeObjectNull extends NullabilityFixtures {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import static java.util.Objects.requireNonNull;
            class Q<E> {
              static class MoveDesc<E> { final E toTrickle; final E replaced; MoveDesc(E t, E r) { toTrickle = t; replaced = r; } }
              private Object[] queue;
              private int size;
              E elementData(int index) { return (E) requireNonNull(queue[index]); }
              boolean isEmpty() { return size == 0; }
              public E poll() { return isEmpty() ? null : removeAndGet(0); }
              public E removeLast() { return removeAndGet(size - 1); }
              private E removeAndGet(int index) {
                E value = elementData(index);
                removeAt(index);
                return value;
              }
              private MoveDesc<E> removeAt(int index) {
                size--;
                if (size == index) { queue[size] = null; return null; }
                E actualLastElement = elementData(size);
                E toTrickle = elementData(size);
                queue[size] = null;
                MoveDesc<E> changes = fillHole(index, toTrickle);
                if (index > 3) {
                  if (changes == null) return new MoveDesc<>(actualLastElement, toTrickle);
                  else return new MoveDesc<>(actualLastElement, changes.replaced);
                }
                return changes;
              }
              private MoveDesc<E> fillHole(int index, E toTrickle) {
                if (index == 0) return null;
                queue[index] = toTrickle;
                return new MoveDesc<>(toTrickle, toTrickle);
              }
            }
            """;

    @Test
    public void test() {
        Report report = run("a.b.Q", INPUT);
        String verdicts = verdicts(report);
        // a type variable no null reaches prints as 'E!', the instantiation's own state
        assertEquals("E!", verdict(verdicts, "<init>(1:r)"), verdicts + "\n" + explain(report));
        assertEquals("E!", verdict(verdicts, "replaced"), verdicts);
        assertEquals("MoveDesc<E!>?", verdict(verdicts, "removeAt()"), verdicts);
        assertEquals("MoveDesc<E!>?", verdict(verdicts, "fillHole()"), verdicts);
        assertEquals("E!", verdict(verdicts, "removeAndGet()"), verdicts);
        assertEquals("E?", verdict(verdicts, "poll()"), verdicts);
    }

    // guava's own shape: the array's elements are nullable (guava declares '@Nullable Object[]'; here created with
    // null elements), and fillHole passes 'elementData(index)', a read through requireNonNull, as an argument
    @Language("java")
    private static final String ANNOTATED = """
            package a.b;
            import static java.util.Objects.requireNonNull;
            class Q<E> {
              static final class MoveDesc<E> { final E toTrickle; final E replaced; MoveDesc(E t, E r) { toTrickle = t; replaced = r; } }
              private Object[] queue = new Object[8];
              E elementData(int index) { return (E) requireNonNull(queue[index]); }
              MoveDesc<E> fillHole(int index, E toTrickle) {
                return index > 0 ? new MoveDesc<E>(toTrickle, elementData(index)) : null;
              }
            }
            """;

    @Test
    public void annotated() {
        Report report = run("a.b.Q", ANNOTATED);
        String verdicts = verdicts(report);
        assertEquals("E!", verdict(verdicts, "elementData()"), verdicts);
        assertEquals("E!", verdict(verdicts, "<init>(1:r)"), verdicts + "\n" + explain(report));
    }

    @Language("java")
    private static final String CONTROLS = """
            package a.b;
            class C<E> {
              private Object[] data = new Object[4];
              void clear(int i) { data[i] = null; }
              E get(int i) { return (E) data[i]; }
              static <T> T[] cleared(T[] a) { a[0] = null; return a; }
            }
            """;

    // the array's own elements keep the null, and so does every read of them and the array returned
    @Test
    public void controls() {
        String verdicts = verdicts(run("a.b.C", CONTROLS));
        assertEquals("Object?[]", verdict(verdicts, "data"), verdicts);
        assertEquals("E?", verdict(verdicts, "get()"), verdicts);
        assertEquals("T?[]", verdict(verdicts, "cleared()"), verdicts);
    }

    // guava Invokable.invoke: 'invokeInternal(receiver, checkNotNull(args))'. The call returns non-null, but it is the
    // same array: its elements still carry the nulls of an array created without them (NullPointerTester's
    // 'new Object[n]' with one position left empty)
    @Language("java")
    private static final String NON_NULL_CALL_CONTENT = """
            package a.b;
            abstract class I {
              static <T> T check(T t) { if (t == null) throw new NullPointerException(); return t; }
              final Object invoke(Object... args) { return invokeInternal(check(args)); }
              abstract Object invokeInternal(Object[] args);
              static final class M extends I {
                Object invokeInternal(Object[] args) { return args.length; }
              }
              static Object test(I i, int n) {
                Object[] params = new Object[n];
                return i.invoke(params);
              }
            }
            """;

    @Test
    public void nonNullCallKeepsContent() {
        Report report = run("a.b.I", NON_NULL_CALL_CONTENT);
        String verdicts = verdicts(report);
        assertEquals("Object?[]", verdict(verdicts, "invokeInternal(0:args)"), verdicts + "\n" + explain(report));
    }

    private static String verdict(String verdicts, String name) {
        return verdicts.lines().filter(l -> l.startsWith(name + ": ")).findFirst().orElseThrow()
                .substring(name.length() + 2);
    }
}
