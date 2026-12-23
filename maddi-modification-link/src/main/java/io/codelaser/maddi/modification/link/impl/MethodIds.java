package io.codelaser.maddi.modification.link.impl;

import java.util.Comparator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import io.codelaser.maddi.cst.api.info.InfoOrder;
import io.codelaser.maddi.cst.api.info.MethodInfo;

/*
 CodeLaser/maddi-mod#308: the ids of the methods in the pass sets of LinkNatureImpl, one per method as MethodInfo.equals tells them
 apart: by identity when there is one, else by name, source set and return type. By name alone, the second method of a pair
 was dropped from the set, and equality and intersection took the two for one.
 */
class MethodIds {
    private MethodIds() {
    }

    // not the method itself: the ids live as long as the process, the methods as long as their parse
    private record Key(String name, String sourceSet, String returnType, Object identity) {
        static Key of(MethodInfo mi) {
            Object identity = mi.identity();
            if (identity != null) return new Key(null, null, null, identity);
            var sourceSet = mi.typeInfo().compilationUnit().sourceSet();
            var returnType = mi.returnType();
            return new Key(mi.fullyQualifiedName(), sourceSet == null ? null : sourceSet.name(),
                    returnType == null ? null : returnType.erasedForFQN().fullyQualifiedName(), null);
        }
    }

    private static final ConcurrentHashMap<Key, Integer> IDS = new ConcurrentHashMap<>();
    private static final AtomicInteger NEXT = new AtomicInteger();

    static int id(MethodInfo methodInfo) {
        return IDS.computeIfAbsent(Key.of(methodInfo), _ -> NEXT.getAndIncrement());
    }

    // 0 for one method only, also when an edit has given it another place in its type, which InfoOrder looks at: a sorted
    // set would not find it again
    static final Comparator<MethodInfo> ORDER = (a, b) -> {
        if (a == b) return 0;
        int byName = a.fullyQualifiedName().compareTo(b.fullyQualifiedName());
        if (byName != 0) return byName;
        int idA = id(a);
        int idB = id(b);
        if (idA == idB) return 0;
        int order = InfoOrder.INSTANCE.compare(a, b);
        return order != 0 ? order : Integer.compare(idA, idB);
    };
}
