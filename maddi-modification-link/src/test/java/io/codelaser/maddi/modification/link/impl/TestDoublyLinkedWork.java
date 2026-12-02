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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/** guava's LinkedListMultimap.addNode, which trips the work ceiling on every linking, also at 30M (2026-12-02). */
@EnabledIfEnvironmentVariable(named = "WORKOPS", matches = ".+", disabledReason = "a reproduction that prints the work per statement; run with WORKOPS=1 (NOFORK=1 for the cheap contrast)")
public class TestDoublyLinkedWork extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.Map;
            import java.util.HashMap;
            import static java.util.Objects.requireNonNull;
            class X<K, V> {
                static final class Node<K, V> {
                    final K key; V value;
                    Node<K, V> next;
                    Node<K, V> previous;
                    Node<K, V> nextSibling;
                    Node<K, V> previousSibling;
                    Node(K key, V value) { this.key = key; this.value = value; }
                }
                private static final class KeyList<K, V> {
                    Node<K, V> head;
                    Node<K, V> tail;
                    int count;
                    KeyList(Node<K, V> firstNode) {
                        this.head = firstNode;
                        this.tail = firstNode;
                        firstNode.previousSibling = null;
                        firstNode.nextSibling = null;
                        this.count = 1;
                    }
                }
                private Node<K, V> head;
                private Node<K, V> tail;
                private Map<K, KeyList<K, V>> keyToKeyList = new HashMap<>();
                private int size;
                private int modCount;

                private Node<K, V> addNode(K key, V value, Node<K, V> nextSibling) {
                    Node<K, V> node = new Node<>(key, value);
                    if (head == null) {
                        head = tail = node;
                        keyToKeyList.put(key, new KeyList<K, V>(node));
                        modCount++;
                    } else if (nextSibling == null) {
                        requireNonNull(tail).next = node;
                        node.previous = tail;
                        tail = node;
                        KeyList<K, V> keyList = keyToKeyList.get(key);
                        if (keyList == null) {
                            keyToKeyList.put(key, keyList = new KeyList<>(node));
                            modCount++;
                        } else {
                            keyList.count++;
                            Node<K, V> keyTail = keyList.tail;
                            keyTail.nextSibling = node;
                            node.previousSibling = keyTail;
                            keyList.tail = node;
                        }
                    } else {
                        KeyList<K, V> keyList = requireNonNull(keyToKeyList.get(key));
                        keyList.count++;
                        node.previous = nextSibling.previous;
                        node.previousSibling = nextSibling.previousSibling;
                        node.next = nextSibling;
                        node.nextSibling = nextSibling;
                        if (nextSibling.previousSibling == null) {
                            keyList.head = node;
                        } else {
                            nextSibling.previousSibling.nextSibling = node;
                        }
                        if (nextSibling.previous == null) {
                            head = node;
                        } else {
                            nextSibling.previous.next = node;
                        }
                        nextSibling.previous = node;
                        nextSibling.previousSibling = node;
                    }
                    size++;
                    return node;
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        LinkComputer tlc = new LinkComputerImpl(javaInspector, LinkComputer.Options.PRODUCTION);
        tlc.doPrimaryType(X);
    }
}
