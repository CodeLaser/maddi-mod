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

package io.codelaser.maddi.modification.link.impl.idgraph;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import io.codelaser.maddi.modification.link.impl.vertex.VertexTable.Kind;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;

/** {@code ExpandSlice} on ids: complete a container's slices into whole-container facts. */
record IdExpandSlice(IdGraph graph) {

    private record F2(int kv, int k, int kvType) {
    }

    /*
    (1) if entry.§kv.§k ∈ map.§vks[-2] and entry.§kv.§v ∈ map.§vks[-1] then entry ∈ map.§vks
    (2) if $__c0.§xy.§x → entry.§xy.§x, $__c0.§xy.§y → entry.§xy.§y then $__c0.§xy ~ entry.§xy
    (3) if 0:map.§$$s[-1]~this.map.§$$s[-2] and 0:map.§$$s[-2]~this.map.§$$s[-1]] then 0:map.§$$s ~ this.map.§$$s
     */
    List<IdEdge> completeSliceInformation() {
        VertexTable t = graph.table();
        Map<IdEdge, List<List<F2>>> map = new LinkedHashMap<>(); // PORT: order (HashMap over Edges of Variables in the original)
        for (int variable : graph.variables()) {
            int frKv = t.kind(variable) == Kind.FIELD ? t.parent(variable) : VertexTable.NONE;
            if (t.kind(variable) == Kind.FIELD && t.virtual(variable)
                && frKv != VertexTable.NONE && t.kind(frKv) == Kind.FIELD && t.virtual(frKv)) {
                for (Map.Entry<Integer, LinkNature> entry2 : graph.closure(variable)) {
                    int key = entry2.getKey();
                    // (1)
                    if (LinkNatureImpl.IS_ELEMENT_OF.equals(entry2.getValue())
                        && t.kind(key) == Kind.ELEMENT
                        && negative(t, key) >= 0
                        && t.parent(key) != VertexTable.NONE && t.kind(t.parent(key)) == Kind.FIELD
                        && t.virtual(t.parent(key))
                        && t.parent(frKv) != VertexTable.NONE) {
                        IdEdge pc = new IdEdge(t.parent(frKv), LinkNatureImpl.IS_ELEMENT_OF, t.parent(key));
                        List<List<F2>> lists = map.computeIfAbsent(pc, _ -> new ArrayList<>());
                        if (lists.isEmpty()) lists.add(new ArrayList<>());
                        lists.getFirst().add(new F2(t.fieldOf(frKv), t.fieldOf(variable), t.type(frKv)));
                    }
                    // (2)
                    int fr2kv = t.kind(key) == Kind.FIELD ? t.parent(key) : VertexTable.NONE;
                    if (entry2.getValue().isIdenticalToOrAssignedFromTo()
                        && t.kind(key) == Kind.FIELD && t.virtual(key)
                        && fr2kv != VertexTable.NONE && t.kind(fr2kv) == Kind.FIELD && t.virtual(fr2kv)) {
                        if (t.compare(frKv, fr2kv) < 0) {
                            IdEdge pc = new IdEdge(frKv, LinkNatureImpl.SHARES_ELEMENTS, fr2kv);
                            List<List<F2>> lists = map.computeIfAbsent(pc, _ -> new ArrayList<>());
                            if (lists.isEmpty()) {
                                lists.add(new ArrayList<>());
                                lists.add(new ArrayList<>());
                            }
                            lists.getFirst().add(new F2(t.fieldOf(frKv), t.fieldOf(variable), t.type(frKv)));
                            lists.getLast().add(new F2(t.fieldOf(fr2kv), t.fieldOf(key), t.type(fr2kv)));
                        }
                    }
                }
            }
            int index;
            if (t.kind(variable) == Kind.ELEMENT && (index = negative(t, variable)) >= 0) {
                for (Map.Entry<Integer, LinkNature> entry2 : graph.closure(variable)) {
                    int dv = entry2.getKey();
                    int index1;
                    // (3)
                    if ((LinkNatureImpl.SHARES_ELEMENTS.equals(entry2.getValue())
                         || entry2.getValue().isIdenticalToOrAssignedFromTo())
                        && t.kind(dv) == Kind.ELEMENT
                        && (index1 = negative(t, dv)) >= 0) {
                        int kv = t.parent(variable);
                        int vks = t.parent(dv);
                        if (kv == VertexTable.NONE || t.kind(kv) != Kind.FIELD
                            || vks == VertexTable.NONE || t.kind(vks) != Kind.FIELD) continue;
                        List<Integer> kvFields = t.containerFieldsOfType(t.type(kv));
                        List<Integer> vksFields = t.containerFieldsOfType(t.type(vks));
                        if (kvFields == null || vksFields == null
                            || kvFields.size() <= index || vksFields.size() <= index1) continue;
                        IdEdge pc = new IdEdge(kv, LinkNatureImpl.SHARES_ELEMENTS, vks);
                        List<List<F2>> lists = map.computeIfAbsent(pc, _ -> new ArrayList<>());
                        if (lists.isEmpty()) {
                            lists.add(new ArrayList<>());
                            lists.add(new ArrayList<>());
                        }
                        lists.getFirst().add(new F2(t.fieldOf(kv), kvFields.get(index), t.type(kv)));
                        lists.getLast().add(new F2(t.fieldOf(vks), vksFields.get(index1), t.type(vks)));
                    }
                }
            }
        }
        String tv = Gate.get("TRACEVAR");
        if (tv != null) {
            for (var e : map.entrySet()) {
                if (!t.printed(e.getKey().from()).contains(tv) && !t.printed(e.getKey().to()).contains(tv)) continue;
                StringBuilder sb = new StringBuilder("CTRACE slice " + t.printed(e.getKey().from()) + " "
                                                     + e.getKey().linkNature() + " " + t.printed(e.getKey().to()));
                for (List<F2> fields : e.getValue()) {
                    sb.append(" | ").append(completeWhy(t, fields)).append(" ");
                    for (F2 f2 : fields) sb.append(t.fieldFqn(f2.kv)).append('/').append(t.fieldFqn(f2.k)).append(' ');
                }
                System.out.println(sb + "   in " + IdGraph.methodName());
            }
        }
        return map.entrySet().stream()
                .filter(e -> e.getValue().stream().allMatch(fields -> complete(t, fields)))
                .map(Map.Entry::getKey).toList();
    }

    // TRACEVAR: why complete() says what it says
    private static String completeWhy(VertexTable t, List<F2> fields) {
        int kv = fields.getFirst().kv;
        if (fields.stream().skip(1).anyMatch(f2 -> f2.kv != kv)) return "kv-differ";
        int kvType = fields.getFirst().kvType;
        int kvTypeInfo = kvType == VertexTable.NONE ? VertexTable.NONE : t.typeInfoOfType(kvType);
        if (kvTypeInfo == VertexTable.NONE || !t.isContainerTypeInfo(kvTypeInfo)) return "no-container(" + kvTypeInfo + ")";
        List<Integer> containerFields = t.containerFieldsOfType(kvType);
        if (containerFields == null) return "no-fields-sent(" + t.typeInfoFqn(kvTypeInfo) + ")";
        Set<Integer> subs = Set.copyOf(t.containerFieldTypesOfType(kvType));
        Set<Integer> concrete = fields.stream().map(f2 -> t.fieldType(f2.k)).collect(Collectors.toUnmodifiableSet());
        if (complete(t, fields)) return "complete";
        return "types(" + subs + " vs " + concrete + ", " + containerFields.size() + "/" + fields.size() + ") components "
               + containerFields.stream().map(t::fieldKey).toList() + " vs "
               + fields.stream().map(f2 -> t.fieldKey(f2.k)).toList()
               + " kvType " + kvTypeInfo + ":" + t.typeInfoFqn(kvTypeInfo) + " subs " + subs.stream()
                       .map(x -> x + "=" + t.typeInfoFqn(t.typeInfoOfType(x))).toList()
               + " concreteOwners " + fields.stream().map(f2 -> t.fieldOwner(f2.k) + ":" + t.typeInfoFqn(t.fieldOwner(f2.k))).toList();
    }

    private static boolean complete(VertexTable t, List<F2> fields) {
        assert !fields.isEmpty();
        int kv = fields.getFirst().kv;
        if (fields.stream().skip(1).anyMatch(f2 -> f2.kv != kv)) return false;
        // the kv as the object at hand has it (the original: kv.type().typeInfo().fields() of the vertex's field instance)
        int kvType = fields.getFirst().kvType;
        int kvTypeInfo = kvType == VertexTable.NONE ? VertexTable.NONE : t.typeInfoOfType(kvType);
        if (kvTypeInfo != VertexTable.NONE && t.isContainerTypeInfo(kvTypeInfo)) {
            List<Integer> containerFields = t.containerFieldsOfType(kvType);
            if (containerFields == null) return false; // PORT: the builder did not send the container's fields
            // the container's components themselves, each once; else by type, as before (ExpandSlice.complete)
            Set<Integer> components = Set.copyOf(containerFields);
            Set<Integer> concreteFields = fields.stream().map(f2 -> f2.k).collect(Collectors.toUnmodifiableSet());
            if (components.size() == fields.size() && components.equals(concreteFields)) return true;
            Set<Integer> subs = Set.copyOf(t.containerFieldTypesOfType(kvType));
            Set<Integer> concrete = fields.stream().map(f2 -> t.fieldType(f2.k)).collect(Collectors.toUnmodifiableSet());
            return containerFields.size() == fields.size() && subs.equals(concrete);
        }
        return false;
    }

    // a slice's negative index as a 0-based position (-1 -> 0, -2 -> 1); -1 when the index is no int constant
    private static int negative(VertexTable t, int element) {
        Long c = t.indexConstantOrNull(element);
        return c == null ? -1 : -(int) (long) c - 1;
    }
}
