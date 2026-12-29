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

package io.codelaser.maddi.aapi.parser;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;

/** Queries of the JDK that counted as modifying for want of a hint: the ones Guava calls. */
public class TestJdkQueries extends CommonTest {

    private Stream<MethodInfo> methods(String type, String name) throws ClassNotFoundException {
        TypeInfo typeInfo = compiledTypesManager().typeIfLoaded(Class.forName(type));
        assertNotNull(typeInfo, type);
        List<MethodInfo> methods = typeInfo.methods().stream().filter(m -> name.equals(m.name())).toList();
        assertFalse(methods.isEmpty(), type + "." + name);
        return methods.stream();
    }

    @DisplayName("reads only")
    @ParameterizedTest
    @ValueSource(strings = {
            "java.util.EnumMap:clone", "java.util.EnumSet:clone", "java.util.BitSet:clone",
            "java.util.Spliterator:characteristics,estimateSize", "java.util.ListIterator:nextIndex,previousIndex",
            "java.util.Properties:propertyNames",
            "java.util.concurrent.BlockingQueue:remainingCapacity",
            "java.util.concurrent.LinkedBlockingQueue:remainingCapacity",
            "java.util.concurrent.LinkedBlockingDeque:remainingCapacity",
            "java.util.stream.Collector:supplier,accumulator,combiner,finisher,characteristics",
            "java.util.stream.BaseStream:isParallel",
            "java.nio.ByteBuffer:array", "java.nio.CharBuffer:array", "java.util.jar.JarFile:entries",
            "java.util.jar.Manifest:getMainAttributes", "java.security.MessageDigest:clone",
            "java.util.concurrent.CountDownLatch:getCount", "java.util.concurrent.CyclicBarrier:getParties",
            "java.util.concurrent.atomic.AtomicLongArray:get,length", "java.util.concurrent.atomic.LongAdder:sum",
            "java.util.concurrent.locks.ReentrantLock:getHoldCount,getQueueLength,hasQueuedThread,hasQueuedThreads,"
            + "isHeldByCurrentThread,isLocked",
            "java.util.concurrent.locks.ReentrantReadWriteLock:getReadHoldCount,isWriteLockedByCurrentThread",
            "java.nio.channels.FileChannel:size", "java.nio.channels.SeekableByteChannel:size",
            "java.nio.charset.CharsetDecoder:maxCharsPerByte",
            "java.nio.charset.CoderResult:isError,isOverflow,isUnderflow",
            "java.nio.file.FileSystem:getPath,getRootDirectories,supportedFileAttributeViews,"
            + "getUserPrincipalLookupService",
            "java.nio.file.attribute.BasicFileAttributes:isDirectory,isSymbolicLink,size",
            "java.nio.file.attribute.PosixFileAttributes:permissions", "java.nio.file.attribute.FileTime:toMillis",
            "javax.crypto.Mac:clone,getAlgorithm,getMacLength,getProvider",
            "java.nio.charset.CharsetDecoder:replacement,malformedInputAction,unmappableCharacterAction,"
            + "isAutoDetecting,isCharsetDetected,detectedCharset",
            "java.nio.charset.CharsetEncoder:charset,replacement,isLegalReplacement,maxBytesPerChar",
            "java.nio.file.FileSystem:provider", "java.util.jar.Manifest:write",
            "java.util.concurrent.locks.ReentrantLock:getWaitQueueLength,hasWaiters",
            "java.util.concurrent.locks.ReadWriteLock:readLock,writeLock",
            "java.util.concurrent.locks.ReentrantReadWriteLock:getWaitQueueLength,hasWaiters,readLock,writeLock",
            "java.util.concurrent.locks.AbstractQueuedSynchronizer:getQueuedThreads,getExclusiveQueuedThreads,"
            + "getSharedQueuedThreads,getFirstQueuedThread,getWaitingThreads,getWaitQueueLength,hasContended,"
            + "hasQueuedPredecessors,hasWaiters,isQueued,owns"})
    public void queries(String line) throws ClassNotFoundException {
        String[] parts = line.split(":");
        for (String name : parts[1].split(",")) {
            methods(parts[0], name).filter(m -> !m.isSynthetic())
                    .forEach(m -> assertFalse(m.isModifying(), m.fullyQualifiedName()));
        }
    }

    @DisplayName("their neighbours still modify")
    @ParameterizedTest
    @ValueSource(strings = {
            "java.util.ListIterator:next,previous,add", "java.util.concurrent.CountDownLatch:countDown",
            "java.util.concurrent.CyclicBarrier:reset", "java.util.concurrent.atomic.AtomicLongArray:set,addAndGet",
            "java.util.concurrent.atomic.LongAdder:add,sumThenReset",
            "java.util.concurrent.locks.ReentrantLock:lock,unlock", "java.util.jar.Manifest:read,clear",
            "java.nio.channels.FileChannel:write,truncate", "java.nio.file.FileSystem:close",
            "java.nio.charset.CharsetDecoder:reset,onMalformedInput", "java.nio.charset.CharsetEncoder:reset,canEncode",
            "java.util.concurrent.locks.ReentrantLock:newCondition", "java.nio.channels.FileChannel:map",
            "javax.crypto.Mac:update,reset,init,doFinal"})
    public void modifying(String line) throws ClassNotFoundException {
        String[] parts = line.split(":");
        for (String name : parts[1].split(",")) {
            methods(parts[0], name).forEach(m -> assertTrue(m.isModifying(), m.fullyQualifiedName()));
        }
    }

    @DisplayName("position() reads, position(long) moves")
    @Test
    public void position() throws ClassNotFoundException {
        for (String type : List.of("java.nio.channels.FileChannel", "java.nio.channels.SeekableByteChannel")) {
            methods(type, "position").forEach(m ->
                    assertEquals(!m.parameters().isEmpty(), m.isModifying(), m.fullyQualifiedName()));
        }
    }
}
