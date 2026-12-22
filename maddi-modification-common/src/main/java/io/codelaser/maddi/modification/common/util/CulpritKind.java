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

package io.codelaser.maddi.modification.common.util;

/**
 * Which rule a reason is, for a program that acts on it (CodeLaser/maddi-mod#202). The text beside it is for a person,
 * and its wording may change; the names here are stable: a culprit step carries {@link #name()} as its
 * {@code Value.Culprit.Step.kind()}, and an ownership reason carries the constant itself. Renaming or removing one is a
 * breaking change; new kinds may be added.
 * <p>
 * Each constant documents the elements the reason names, in order ({@code Value.Culprit.Step.elements()},
 * {@code OwnershipPass.Reason.elements()}); an element in brackets may be missing.
 */
public enum CulpritKind {

    // ---- why a type is not @Immutable (IMMUTABLE_CULPRIT), level by level ----

    /** MUTABLE, rule 0: a field is assigned after construction. Elements: the field, [the method assigning it]. */
    FIELD_ASSIGNED_AFTER_CONSTRUCTION,
    /** MUTABLE: a method is a setter. Elements: the method. */
    SETTER,
    /** MUTABLE: a supertype is {@code @Mutable}. Elements: the type, the supertype. */
    MUTABLE_SUPERTYPE,
    /** FINAL_FIELDS: a supertype is below {@code @Immutable(hc=true)}. Elements: the type, the supertype. */
    CAPPING_SUPERTYPE,
    /**
     * FINAL_FIELDS: a supertype has no immutability verdict, counted as at most @FinalFields. Elements: the type, the
     * supertype.
     */
    UNDECIDED_SUPERTYPE,
    /** FINAL_FIELDS, rule 1: a field is modified. Elements: the field, [the method that modifies it]. */
    MODIFIED_FIELD,
    /** FINAL_FIELDS, rule 2: a field is not private and its type is not immutable. Elements: the field. */
    NON_PRIVATE_MUTABLE_FIELD,
    /**
     * FINAL_FIELDS, rule 3 (and DEPENDENT_CULPRIT): a field is exposed to, or shared with, the outside world. Elements:
     * the field, [the method exposing it].
     */
    DEPENDENT_FIELD,
    /**
     * FINAL_FIELDS, rule 3 (and DEPENDENT_CULPRIT): a field is not private, so the outside world modifies its object
     * directly. Elements: the field.
     */
    NON_PRIVATE_DEPENDENT_FIELD,
    /** FINAL_FIELDS, rule 3: a non-private method is @Dependent. Elements: the method. */
    DEPENDENT_METHOD,
    /** FINAL_FIELDS: an abstract method is @Modified. Elements: the method, [the implementation that modifies]. */
    MODIFYING_ABSTRACT_METHOD,
    /** IMMUTABLE_HC: a field is of a type parameter, so its objects are hidden content. Elements: the field. */
    TYPE_PARAMETER_FIELD,
    /** IMMUTABLE_HC: a field holds a type that is not deeply immutable. Elements: the field. */
    FIELD_NOT_DEEPLY_IMMUTABLE,
    /** IMMUTABLE_HC: the type can be extended. Elements: the type. */
    EXTENSIBLE,

    // ---- why a method has @ExternalEffects (EXTERNAL_EFFECTS_CULPRIT_METHOD) ----

    /**
     * A statement, or for an abstract method an implementation, brings in an effect outside the heap. Elements: the
     * method, the method called, or the implementation.
     */
    EXTERNAL_EFFECT,

    // ---- why a type is not @Container (CONTAINER_CULPRIT) ----

    /**
     * A parameter of a non-private constructor or method is modified. Elements: the parameter, the method, [the
     * implementation that modifies it, for an abstract method].
     */
    MODIFIED_PARAMETER,

    // ---- why a field is not @Owned (OwnershipPass, OWNERSHIP_CULPRIT) ----

    /** Rule 1: the field is not private (nor, in a closed world, private in effect). Elements: the field. */
    NOT_PRIVATE,
    /** Rule 2: a method of the field's primary type is degraded. Elements: the field, the degraded method. */
    DEGRADED,
    /** Rule 3: the initializer does not create the object. Elements: the field. */
    INITIALIZER_NOT_CREATED,
    /**
     * Rule 3: a method assigns a parameter that not every caller hands over, or that it keeps elsewhere too. Elements:
     * the field, the method, the parameter.
     */
    ASSIGNED_FROM_PARAMETER,
    /** Rule 3: a method assigns a value it does not create. Elements: the field, the method. */
    ASSIGNED_NOT_CREATED,
    /**
     * Rule 3: a method assigns a view of a local that is not handed over to the view. Elements: the field, the
     * method.
     */
    ASSIGNED_VIEW,
    /**
     * Rule 3: a method assigns a local that it also hands to a body that may keep it. Elements: the field, the
     * method.
     */
    ASSIGNED_KEPT_LOCAL,
    /** Rule 3: the field is assigned the result of a method that is not fresh. Elements: the field, that method. */
    ASSIGNED_RESULT_NOT_FRESH,
    /**
     * Rule 4: a method returns the field's object, and not every caller only uses it. Elements: the field, the
     * method.
     */
    RETURNED,
    /** Rule 4: a link from the field to something it does not own. Elements: the field. */
    LINKED,
    /** Rule 4: the field's modification face is shared with something outside. Elements: the field. */
    CONTENT_SHARED,
    /** Rule 4: a link from the field reached through another instance ('other.f'). Elements: the field. */
    LINKED_THROUGH_OTHER_INSTANCE,
    /**
     * Rule 5: a body keeps the field's object where no link shows: returned, stored, captured, or passed to a callee
     * that may keep it. Elements: the field, the method.
     */
    KEPT_IN_BODY
}
