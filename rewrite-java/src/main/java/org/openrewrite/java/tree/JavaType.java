/*
 * Copyright 2020 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.java.tree;

import com.fasterxml.jackson.annotation.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Value;
import lombok.With;
import lombok.experimental.FieldDefaults;
import lombok.experimental.NonFinal;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Incubating;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.TypeNameMatcher;
import org.openrewrite.java.internal.DefaultJavaTypeSignatureBuilder;

import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;

import static java.util.Collections.*;
import static org.openrewrite.internal.ListUtils.arrayOrNullIfEmpty;
import static org.openrewrite.internal.ListUtils.nullIfEmpty;
import static org.openrewrite.java.tree.TypeUtils.unknownIfNull;

@SuppressWarnings("unused")
@JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator.class, property = "@ref")
@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, property = "@c", include = JsonTypeInfo.As.PROPERTY)
public interface JavaType {

    FullyQualified[] EMPTY_FULLY_QUALIFIED_ARRAY = new FullyQualified[0];
    Variable[] EMPTY_VARIABLE_ARRAY = new Variable[0];
    Method[] EMPTY_METHOD_ARRAY = new Method[0];
    String[] EMPTY_STRING_ARRAY = new String[0];
    JavaType[] EMPTY_JAVA_TYPE_ARRAY = new JavaType[0];
    Annotation.ElementValue[] EMPTY_ANNOTATION_VALUE_ARRAY = new Annotation.ElementValue[0];

    // TODO: To be removed with OpenRewrite 9
    default @Nullable Integer getManagedReference() {
        return null;
    }

    default JavaType withManagedReference(Integer id) {
        return this;
    }

    default JavaType unsafeSetManagedReference(Integer id) {
        return this;
    }

    /**
     * Return a JavaType for the specified string.
     * The string is expected to be either a primitive type like "int" or a fully-qualified-class name like "java.lang.String"
     */
    static JavaType buildType(String typeName) {
        Primitive primitive = Primitive.fromKeyword(typeName);
        if (primitive != null) {
            return primitive;
        }
        return ShallowClass.build(typeName);
    }

    // Still called by the AWS SDK's own `software.amazon.awssdk:v2-migration` recipes, which are compiled against it.
    @Deprecated
    default boolean isAssignableFrom(Pattern pattern) {
        if (this instanceof FullyQualified) {
            FullyQualified fq = (FullyQualified) this;
            if (pattern.matcher(fq.getFullyQualifiedName()).matches()) {
                return true;
            }
            if (fq.getSupertype() != null && fq.getSupertype().isAssignableFrom(pattern)) {
                return true;
            }
            for (FullyQualified anInterface : fq.getInterfaces()) {
                if (anInterface.isAssignableFrom(pattern)) {
                    return true;
                }
            }
            return false;
        } else if (this instanceof GenericTypeVariable) {
            GenericTypeVariable generic = (GenericTypeVariable) this;
            for (JavaType bound : generic.getBounds()) {
                if (bound.isAssignableFrom(pattern)) {
                    return true;
                }
            }
        }
        return false;
    }

    default boolean isAssignableFrom(TypeNameMatcher matcher) {
        if (this instanceof FullyQualified) {
            FullyQualified fq = (FullyQualified) this;
            if (matcher.matches(fq.getFullyQualifiedName())) {
                return true;
            }
            if (fq.getSupertype() != null && fq.getSupertype().isAssignableFrom(matcher)) {
                return true;
            }
            for (FullyQualified anInterface : fq.getInterfaces()) {
                if (anInterface.isAssignableFrom(matcher)) {
                    return true;
                }
            }
            return false;
        } else if (this instanceof GenericTypeVariable) {
            GenericTypeVariable generic = (GenericTypeVariable) this;
            for (JavaType bound : generic.getBounds()) {
                if (bound.isAssignableFrom(matcher)) {
                    return true;
                }
            }
        }
        return false;
    }

    class MultiCatch implements JavaType {
        public MultiCatch(@Nullable List<JavaType> throwableTypes) {
            this.throwableTypes = arrayOrNullIfEmpty(throwableTypes, EMPTY_JAVA_TYPE_ARRAY);
        }

        MultiCatch(JavaType @Nullable [] throwableTypes) {
            this.throwableTypes = nullIfEmpty(throwableTypes);
        }

        @JsonCreator
        MultiCatch() {
        }

        private JavaType @Nullable [] throwableTypes;

        public List<JavaType> getThrowableTypes() {
            if (throwableTypes == null) {
                return emptyList();
            }
            return Arrays.asList(throwableTypes);
        }

        public MultiCatch withThrowableTypes(@Nullable List<JavaType> throwableTypes) {
            JavaType[] throwableTypesArray = arrayOrNullIfEmpty(throwableTypes, EMPTY_JAVA_TYPE_ARRAY);
            if (Arrays.equals(throwableTypesArray, this.throwableTypes)) {
                return this;
            }
            return new MultiCatch(throwableTypesArray);
        }

        public MultiCatch unsafeSet(@Nullable List<JavaType> throwableTypes) {
            this.throwableTypes = arrayOrNullIfEmpty(throwableTypes, EMPTY_JAVA_TYPE_ARRAY);
            return this;
        }

        public MultiCatch unsafeSet(JavaType[] throwableTypes) {
            this.throwableTypes = ListUtils.nullIfEmpty(throwableTypes);
            return this;
        }

        @Override
        public String toString() {
            return new DefaultJavaTypeSignatureBuilder().signature(this);
        }
    }

    class Intersection implements JavaType {
        public Intersection(@Nullable List<JavaType> bounds) {
            this.bounds = arrayOrNullIfEmpty(bounds, EMPTY_JAVA_TYPE_ARRAY);
        }

        Intersection(JavaType @Nullable [] throwableTypes) {
            this.bounds = nullIfEmpty(throwableTypes);
        }

        @JsonCreator
        Intersection() {
        }

        private JavaType @Nullable [] bounds;

        public List<JavaType> getBounds() {
            if (bounds == null) {
                return emptyList();
            }
            return Arrays.asList(bounds);
        }

        public Intersection withBounds(@Nullable List<JavaType> bounds) {
            JavaType[] boundsArray = arrayOrNullIfEmpty(bounds, EMPTY_JAVA_TYPE_ARRAY);
            if (Arrays.equals(boundsArray, this.bounds)) {
                return this;
            }
            return new Intersection(boundsArray);
        }

        public Intersection unsafeSet(@Nullable List<JavaType> bounds) {
            this.bounds = arrayOrNullIfEmpty(bounds, EMPTY_JAVA_TYPE_ARRAY);
            return this;
        }

        public Intersection unsafeSet(JavaType[] bounds) {
            this.bounds = ListUtils.nullIfEmpty(bounds);
            return this;
        }

        @Override
        public String toString() {
            return new DefaultJavaTypeSignatureBuilder().signature(this);
        }
    }

    abstract class FullyQualified implements JavaType {
        public abstract String getFullyQualifiedName();

        public abstract FullyQualified withFullyQualifiedName(String fullyQualifiedName);

        public abstract List<FullyQualified> getAnnotations();

        public abstract boolean hasFlags(Flag... test);

        public abstract Set<Flag> getFlags();

        public abstract List<FullyQualified> getInterfaces();

        public abstract Kind getKind();

        public abstract List<Variable> getMembers();

        public abstract List<Method> getMethods();

        public abstract List<JavaType> getTypeParameters();

        public Iterator<Method> getVisibleMethods() {
            return getVisibleMethods(getPackageName());
        }

        private Iterator<Method> getVisibleMethods(String packageName) {
            return new FullyQualifiedIterator<>(
                    this,
                    packageName,
                    Method::getFlagsBitMap,
                    FullyQualified::getMethods,
                    fq -> fq.getVisibleMethods(packageName)
            );
        }

        public Iterator<Variable> getVisibleMembers() {
            return getVisibleMembers(getPackageName());
        }

        private Iterator<Variable> getVisibleMembers(String packageName) {
            return new FullyQualifiedIterator<>(
                    this,
                    packageName,
                    Variable::getFlagsBitMap,
                    FullyQualified::getMembers,
                    fq -> fq.getVisibleMembers(packageName)
            );
        }

        private static class FullyQualifiedIterator<E> implements Iterator<E> {
            private final FullyQualified fq;
            private final String visibleFromPackage;
            private final Function<E, Long> flags;
            private final Function<FullyQualified, Iterator<E>> recursive;

            private FullyQualified rec;

            @SuppressWarnings("NotNullFieldNotInitialized")
            private E peek;

            private Iterator<E> current;

            @Nullable
            private Iterator<E> supertype;

            @Nullable
            private Iterator<FullyQualified> interfaces;

            @Nullable
            private Iterator<E> interfaceE;

            private FullyQualifiedIterator(FullyQualified fq,
                                           String visibleFromPackage,
                                           Function<E, Long> flags,
                                           Function<FullyQualified, List<E>> base,
                                           Function<FullyQualified, Iterator<E>> recursive) {
                this.fq = fq;
                this.rec = fq;
                this.visibleFromPackage = visibleFromPackage;
                this.flags = flags;
                this.recursive = recursive;
                this.current = base.apply(fq).iterator();
            }

            @Override
            public boolean hasNext() {
                if (current.hasNext()) {
                    peek = current.next();

                    long peekFlags = flags.apply(peek);
                    if (((Flag.Public.getBitMask() | Flag.Protected.getBitMask()) & peekFlags) != 0) {
                        return true;
                    } else if ((Flag.Private.getBitMask() & peekFlags) == 0 && rec.getPackageName().equals(visibleFromPackage)) {
                        // package private in the same package
                        return true;
                    }

                    return true;
                } else {
                    if (supertype == null) {
                        supertype = fq.getSupertype() == null ? emptyIterator() : recursive.apply(fq.getSupertype());
                        current = supertype;
                        rec = fq.getSupertype();
                        return hasNext();
                    } else if (interfaces == null) {
                        interfaces = fq.getInterfaces().iterator();
                        return hasNext();
                    } else if (interfaces.hasNext()) {
                        rec = interfaces.next();
                        current = recursive.apply(rec);
                        return hasNext();
                    }
                }
                return false;
            }

            @Override
            public E next() {
                return peek;
            }
        }

        public abstract @Nullable FullyQualified getOwningClass();

        public abstract @Nullable FullyQualified getSupertype();

        /**
         * @return The class name without package qualification, as source writes it. If an inner class, outer/inner
         * classes are separated by '.'. A .NET generic type's arity is left out, so the class name of
         * {@code System.Collections.Generic.List`1} is {@code List}.
         */
        public String getClassName() {
            return TypeUtils.toFullyQualifiedName(TypeUtils.withoutArity(getRawClassName()));
        }

        /**
         * @return The class name without package qualification, with '$' between outer and inner classes and a .NET
         * generic type's arity, as in {@code List`1}.
         */
        public String getRawClassName() {
            String fqn = getFullyQualifiedName();
            return fqn.substring(fqn.lastIndexOf('.') + 1);
        }

        public String getPackageName() {
            String fqn = getFullyQualifiedName();
            int endPackage = fqn.lastIndexOf('.');
            return endPackage < 0 ? "" : fqn.substring(0, endPackage);
        }

        public boolean isAssignableTo(String fullyQualifiedName) {
            return TypeUtils.fullyQualifiedNamesAreEqual(getFullyQualifiedName(), fullyQualifiedName) ||
                   getInterfaces().stream().anyMatch(anInterface -> anInterface.isAssignableTo(fullyQualifiedName)) ||
                   (getSupertype() != null && getSupertype().isAssignableTo(fullyQualifiedName));
        }

        public boolean isAssignableFrom(@Nullable JavaType type) {
            if (type instanceof FullyQualified) {
                FullyQualified clazz = (FullyQualified) type;
                return TypeUtils.fullyQualifiedNamesAreEqual(getFullyQualifiedName(), clazz.getFullyQualifiedName()) ||
                       isAssignableFrom(clazz.getSupertype()) ||
                       clazz.getInterfaces().stream().anyMatch(this::isAssignableFrom);
            } else if (type instanceof GenericTypeVariable) {
                GenericTypeVariable generic = (GenericTypeVariable) type;
                for (JavaType bound : generic.getBounds()) {
                    if (isAssignableFrom(bound)) {
                        return true;
                    }
                }
            }
            return false;
        }

        public enum Kind {
            Class,
            Enum,
            Interface,
            Annotation,
            Record,
            Value
        }
    }

    @Getter
    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    class Class extends FullyQualified {
        @With
        @Nullable
        @NonFinal
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        Integer managedReference;

        @With(AccessLevel.NONE)
        @NonFinal
        long flagsBitMap;

        @With
        @NonFinal
        String fullyQualifiedName;

        @With
        @NonFinal
        Kind kind;

        @NonFinal
        JavaType @Nullable [] typeParameters;

        @With
        @Nullable
        @NonFinal
        FullyQualified supertype;

        @With
        @Nullable
        @NonFinal
        FullyQualified owningClass;

        @NonFinal
        FullyQualified @Nullable [] annotations;

        public Class(@Nullable Integer managedReference, long flagsBitMap, String fullyQualifiedName,
                     Kind kind, @Nullable List<JavaType> typeParameters, @Nullable FullyQualified supertype, @Nullable FullyQualified owningClass,
                     @Nullable List<FullyQualified> annotations, @Nullable List<FullyQualified> interfaces,
                     @Nullable List<Variable> members, @Nullable List<Method> methods) {
            this(
                    managedReference,
                    flagsBitMap,
                    fullyQualifiedName,
                    kind,
                    arrayOrNullIfEmpty(typeParameters, EMPTY_JAVA_TYPE_ARRAY),
                    supertype,
                    owningClass,
                    arrayOrNullIfEmpty(annotations, EMPTY_FULLY_QUALIFIED_ARRAY),
                    arrayOrNullIfEmpty(interfaces, EMPTY_FULLY_QUALIFIED_ARRAY),
                    arrayOrNullIfEmpty(members, EMPTY_VARIABLE_ARRAY),
                    arrayOrNullIfEmpty(methods, EMPTY_METHOD_ARRAY)
            );
        }

        Class(@Nullable Integer managedReference, long flagsBitMap, String fullyQualifiedName,
              Kind kind, JavaType @Nullable [] typeParameters, @Nullable FullyQualified supertype, @Nullable FullyQualified owningClass,
              FullyQualified @Nullable [] annotations, FullyQualified @Nullable [] interfaces,
              Variable @Nullable [] members, Method @Nullable [] methods) {
            this.managedReference = managedReference;
            this.flagsBitMap = flagsBitMap & Flag.VALID_CLASS_FLAGS;
            this.fullyQualifiedName = fullyQualifiedName;
            this.kind = kind;
            //noinspection DuplicatedCode
            this.typeParameters = nullIfEmpty(typeParameters);
            this.supertype = supertype;
            this.owningClass = owningClass;
            this.annotations = nullIfEmpty(annotations);
            this.interfaces = nullIfEmpty(interfaces);
            this.members = nullIfEmpty(members);
            this.methods = nullIfEmpty(methods);
        }

        @JsonCreator
        Class() {
        }

        @Override
        public List<FullyQualified> getAnnotations() {
            return annotations == null ? emptyList() : Arrays.asList(annotations);
        }

        public Class withAnnotations(@Nullable List<FullyQualified> annotations) {
            FullyQualified[] annotationsArray = arrayOrNullIfEmpty(annotations, EMPTY_FULLY_QUALIFIED_ARRAY);
            if (Arrays.equals(annotationsArray, this.annotations)) {
                return this;
            }
            return new Class(this.managedReference, this.flagsBitMap, this.fullyQualifiedName, this.kind, this.typeParameters,
                    this.supertype, this.owningClass, annotationsArray, this.interfaces, this.members, this.methods);
        }


        @NonFinal
        FullyQualified @Nullable [] interfaces;

        @Override
        public List<FullyQualified> getInterfaces() {
            return interfaces == null ? emptyList() : Arrays.asList(interfaces);
        }

        public Class withInterfaces(@Nullable List<FullyQualified> interfaces) {
            FullyQualified[] interfacesArray = arrayOrNullIfEmpty(interfaces, EMPTY_FULLY_QUALIFIED_ARRAY);
            if (Arrays.equals(interfacesArray, this.interfaces)) {
                return this;
            }
            return new Class(this.managedReference, this.flagsBitMap, this.fullyQualifiedName, this.kind, this.typeParameters,
                    this.supertype, this.owningClass, this.annotations, interfacesArray, this.members, this.methods);
        }


        @NonFinal
        Variable @Nullable [] members;

        @Override
        public List<Variable> getMembers() {
            return members == null ? emptyList() : Arrays.asList(members);
        }

        public Class withMembers(@Nullable List<Variable> members) {
            Variable[] membersArray = arrayOrNullIfEmpty(members, EMPTY_VARIABLE_ARRAY);
            if (Arrays.equals(membersArray, this.members)) {
                return this;
            }
            return new Class(this.managedReference, this.flagsBitMap, this.fullyQualifiedName, this.kind, this.typeParameters,
                    this.supertype, this.owningClass, this.annotations, this.interfaces, membersArray, this.methods);
        }


        @NonFinal
        Method @Nullable [] methods;

        @Override
        public List<Method> getMethods() {
            return methods == null ? emptyList() : Arrays.asList(methods);
        }

        public Class withMethods(@Nullable List<Method> methods) {
            Method[] methodsArray = arrayOrNullIfEmpty(methods, EMPTY_METHOD_ARRAY);
            if (Arrays.equals(methodsArray, this.methods)) {
                return this;
            }
            return new Class(this.managedReference, this.flagsBitMap, this.fullyQualifiedName, this.kind, this.typeParameters,
                    this.supertype, this.owningClass, this.annotations, this.interfaces, this.members, methodsArray);
        }

        @Override
        public boolean hasFlags(Flag... test) {
            return Flag.hasFlags(flagsBitMap, test);
        }

        @Override
        public Set<Flag> getFlags() {
            return Flag.bitMapToFlags(flagsBitMap);
        }

        public JavaType withFlags(Set<Flag> flags) {
            long flagsBitMap = Flag.flagsToBitMap(flags);
            if (flagsBitMap == this.flagsBitMap) {
                return this;
            }
            return new Class(this.managedReference, flagsBitMap, this.fullyQualifiedName, this.kind, this.typeParameters,
                    this.supertype, this.owningClass, this.annotations, this.interfaces, this.members, this.methods);
        }

        @Override
        public List<JavaType> getTypeParameters() {
            return typeParameters == null ? emptyList() : Arrays.asList(typeParameters);
        }

        public Class withTypeParameters(@Nullable List<JavaType> typeParameters) {
            JavaType[] typeParametersArray = arrayOrNullIfEmpty(typeParameters, EMPTY_JAVA_TYPE_ARRAY);
            if (Arrays.equals(typeParametersArray, this.typeParameters)) {
                return this;
            }
            return new Class(this.managedReference, this.flagsBitMap, this.fullyQualifiedName, this.kind, typeParametersArray,
                    this.supertype, this.owningClass, this.annotations, this.interfaces, this.members, methods);
        }

        public boolean isParameterized() {
            return typeParameters != null && typeParameters.length > 0;
        }

        @Override
        public Class unsafeSetManagedReference(Integer id) {
            this.managedReference = id;
            return this;
        }

        public Class unsafeSet(@Nullable List<JavaType> typeParameters, @Nullable FullyQualified supertype, @Nullable FullyQualified owningClass,
                               @Nullable List<FullyQualified> annotations, @Nullable List<FullyQualified> interfaces,
                               @Nullable List<Variable> members, @Nullable List<Method> methods) {
            //noinspection DuplicatedCode
            this.typeParameters = arrayOrNullIfEmpty(typeParameters, EMPTY_JAVA_TYPE_ARRAY);
            this.supertype = supertype;
            this.owningClass = owningClass;
            this.annotations = arrayOrNullIfEmpty(annotations, EMPTY_FULLY_QUALIFIED_ARRAY);
            this.interfaces = arrayOrNullIfEmpty(interfaces, EMPTY_FULLY_QUALIFIED_ARRAY);
            this.members = arrayOrNullIfEmpty(members, EMPTY_VARIABLE_ARRAY);
            this.methods = arrayOrNullIfEmpty(methods, EMPTY_METHOD_ARRAY);
            return this;
        }

        public Class unsafeSet(JavaType @Nullable [] typeParameters, @Nullable FullyQualified supertype, @Nullable FullyQualified owningClass,
                               FullyQualified @Nullable [] annotations, FullyQualified @Nullable [] interfaces,
                               Variable @Nullable [] members, Method @Nullable [] methods) {
            //noinspection DuplicatedCode
            this.typeParameters = ListUtils.nullIfEmpty(typeParameters);
            this.supertype = supertype;
            this.owningClass = owningClass;
            this.annotations = ListUtils.nullIfEmpty(annotations);
            this.interfaces = ListUtils.nullIfEmpty(interfaces);
            this.members = ListUtils.nullIfEmpty(members);
            this.methods = ListUtils.nullIfEmpty(methods);
            return this;
        }

        public Class unsafeSet(long flags, Kind kind, String fullyQualifiedName, @Nullable List<JavaType> typeParameters,
                               @Nullable FullyQualified supertype, @Nullable FullyQualified owningClass,
                               @Nullable List<FullyQualified> annotations, @Nullable List<FullyQualified> interfaces,
                               @Nullable List<Variable> members, @Nullable List<Method> methods) {
            //noinspection DuplicatedCode
            this.kind = kind;
            this.flagsBitMap = flags;
            this.fullyQualifiedName = fullyQualifiedName;
            this.typeParameters = arrayOrNullIfEmpty(typeParameters, EMPTY_JAVA_TYPE_ARRAY);
            this.supertype = supertype;
            this.owningClass = owningClass;
            this.annotations = arrayOrNullIfEmpty(annotations, EMPTY_FULLY_QUALIFIED_ARRAY);
            this.interfaces = arrayOrNullIfEmpty(interfaces, EMPTY_FULLY_QUALIFIED_ARRAY);
            this.members = arrayOrNullIfEmpty(members, EMPTY_VARIABLE_ARRAY);
            this.methods = arrayOrNullIfEmpty(methods, EMPTY_METHOD_ARRAY);
            return this;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Class)) return false;
            Class aClass = (Class) o;
            return TypeUtils.fullyQualifiedNamesAreEqual(fullyQualifiedName, aClass.fullyQualifiedName) &&
                   getTypeParameters().equals(aClass.getTypeParameters());
        }

        @Override
        public String toString() {
            return new DefaultJavaTypeSignatureBuilder().signature(this);
        }
    }

    class ShallowClass extends Class {
        public ShallowClass(@Nullable Integer managedReference, long flagsBitMap, String fullyQualifiedName, Kind kind,
                            @Nullable List<JavaType> typeParameters, @Nullable FullyQualified supertype, @Nullable FullyQualified owningClass,
                            @Nullable List<FullyQualified> annotations, @Nullable List<FullyQualified> interfaces, @Nullable List<Variable> members, @Nullable List<Method> methods) {
            super(managedReference, flagsBitMap, fullyQualifiedName, kind, (List<JavaType>) null, null, owningClass, null, null, null, null);
        }

        @JsonCreator
        ShallowClass() {
        }

        /**
         * Build a class type only from the class' fully qualified name.
         *
         * @param fullyQualifiedName The fully qualified name of the class to build
         * @return Any class found in the type cache
         */
        public static ShallowClass build(String fullyQualifiedName) {
            ShallowClass owningClass = null;

            int firstClassNameIndex = 0;
            int lastDelimiter = 0;
            char prev = ' ';
            for (int i = 0; i < fullyQualifiedName.length(); i++) {
                char c = fullyQualifiedName.charAt(i);

                if (firstClassNameIndex == 0 && (prev == '.' || prev == '$') && Character.isUpperCase(c)) {
                    firstClassNameIndex = i;
                } else if (c == '.' || c == '$') {
                    lastDelimiter = i;
                }
                prev = c;
            }

            // The first uppercase-led segment marks where the class-name chain starts; a
            // name without one (e.g. Python's `builtins.list`) is package-qualified, not nested.
            if (firstClassNameIndex > 0 && lastDelimiter > firstClassNameIndex) {
                owningClass = build(fullyQualifiedName.substring(0, lastDelimiter));
            }

            return new ShallowClass(null, 1, fullyQualifiedName, Kind.Class, emptyList(), null, owningClass,
                    emptyList(), emptyList(), emptyList(), emptyList());
        }
    }

    @FieldDefaults(level = AccessLevel.PRIVATE)
    class Annotation extends FullyQualified {
        @Getter
        @With
        FullyQualified type;

        ElementValue @Nullable [] values;

        public Annotation(FullyQualified type, List<ElementValue> values) {
            this(type, arrayOrNullIfEmpty(values, EMPTY_ANNOTATION_VALUE_ARRAY));
        }

        @JsonCreator
        Annotation(FullyQualified type, ElementValue @Nullable [] values) {
            this.type = type;
            this.values = nullIfEmpty(values);
        }

        public List<ElementValue> getValues() {
            return values == null ? emptyList() : Arrays.asList(values);
        }

        public Annotation withValues(@Nullable List<ElementValue> values) {
            ElementValue[] valuesArray = arrayOrNullIfEmpty(values, EMPTY_ANNOTATION_VALUE_ARRAY);
            if (Arrays.equals(valuesArray, this.values)) {
                return this;
            }
            return new Annotation(type, valuesArray);
        }

        @Override
        public String getFullyQualifiedName() {
            return type.getFullyQualifiedName();
        }

        @Override
        public FullyQualified withFullyQualifiedName(String fullyQualifiedName) {
            return withType(type.withFullyQualifiedName(fullyQualifiedName));
        }

        @Override
        public List<FullyQualified> getAnnotations() {
            return type.getAnnotations();
        }

        @Override
        public boolean hasFlags(Flag... test) {
            return type.hasFlags(test);
        }

        @Override
        public Set<Flag> getFlags() {
            return type.getFlags();
        }

        @Override
        public List<FullyQualified> getInterfaces() {
            return type.getInterfaces();
        }

        @Override
        public Kind getKind() {
            return type.getKind();
        }

        @Override
        public List<Variable> getMembers() {
            return type.getMembers();
        }

        @Override
        public List<Method> getMethods() {
            return type.getMethods();
        }

        @Override
        public List<JavaType> getTypeParameters() {
            return type.getTypeParameters();
        }

        @Override
        public @Nullable FullyQualified getOwningClass() {
            return type.getOwningClass();
        }

        @Override
        public @Nullable FullyQualified getSupertype() {
            return type.getSupertype();
        }

        @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, property = "@c", include = JsonTypeInfo.As.PROPERTY)
        public interface ElementValue {
            JavaType getElement();

            /**
             * Null when the element's value is itself null, which the Java language forbids but
             * peers such as C# permit ({@code [Foo(null)]}).
             */
            @Nullable
            Object getValue();
        }

        @Value
        public static class SingleElementValue implements ElementValue {
            JavaType element;

            @Nullable
            Object constantValue;

            @Nullable
            JavaType referenceValue;

            public static SingleElementValue from(JavaType element, Object value) {
                if (value instanceof JavaType) {
                    return new SingleElementValue(element, null, (JavaType) value);
                } else {
                    return new SingleElementValue(element, value, null);
                }
            }

            @Override
            public @Nullable Object getValue() {
                return constantValue != null ? constantValue : referenceValue;
            }
        }

        @Value
        public static class ArrayElementValue implements ElementValue {
            JavaType element;
            Object @Nullable [] constantValues;
            JavaType @Nullable [] referenceValues;

            public static ArrayElementValue from(JavaType element, Object[] values) {
                if (values.length > 0 && Arrays.stream(values).allMatch(JavaType.class::isInstance)) {
                    return new ArrayElementValue(element, null, Arrays.copyOf(values, values.length, JavaType[].class));
                } else {
                    // A type among constants is an element that can't be resolved. It is stored as null, since a
                    // type can't be deserialized from `constantValues`.
                    Object[] constantValues = Arrays.stream(values).map(v -> v instanceof JavaType ? null : v).toArray();
                    return new ArrayElementValue(element, constantValues, null);
                }
            }

            @Override
            public Object getValue() {
                return getValues();
            }

            public List<?> getValues() {
                // Neither array is set when the argument was a null array literal, which C#
                // allows (`[Foo(null)]`) and sends over RPC.
                Object[] values = constantValues != null ? constantValues : referenceValues;
                return values == null ? emptyList() : Arrays.asList(values);
            }
        }

        public JavaType.Annotation unsafeSet(FullyQualified type, ElementValue @Nullable [] values) {
            this.type = type;
            this.values = values;
            return this;
        }

        @Override
        public String toString() {
            return new DefaultJavaTypeSignatureBuilder().signature(this);
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    class Parameterized extends FullyQualified {
        @Getter
        @With
        @Nullable
        @NonFinal
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        Integer managedReference;

        @With
        @NonFinal
        FullyQualified type;

        @NonFinal
        JavaType @Nullable [] typeParameters;

        public Parameterized(@Nullable Integer managedReference, @Nullable FullyQualified type,
                             @Nullable List<JavaType> typeParameters) {
            this(
                    managedReference,
                    type,
                    arrayOrNullIfEmpty(typeParameters, EMPTY_JAVA_TYPE_ARRAY)
            );
        }

        Parameterized(@Nullable Integer managedReference, @Nullable FullyQualified type,
                      JavaType @Nullable [] typeParameters) {
            this.managedReference = managedReference;
            this.type = unknownIfNull(type);
            this.typeParameters = nullIfEmpty(typeParameters);
        }

        @JsonCreator
        Parameterized() {
        }

        public FullyQualified getType() {
            return type;
        }

        @Override
        public List<JavaType> getTypeParameters() {
            return typeParameters == null ? emptyList() : Arrays.asList(typeParameters);
        }

        public Parameterized withTypeParameters(@Nullable List<JavaType> typeParameters) {
            JavaType[] typeParametersArray = arrayOrNullIfEmpty(typeParameters, EMPTY_JAVA_TYPE_ARRAY);
            if (Arrays.equals(typeParametersArray, this.typeParameters)) {
                return this;
            }
            return new Parameterized(managedReference, type, typeParametersArray);
        }

        @Override
        public Parameterized unsafeSetManagedReference(Integer id) {
            this.managedReference = id;
            return this;
        }

        public Parameterized unsafeSet(@Nullable FullyQualified type, @Nullable List<JavaType> typeParameters) {
            assert type != this;
            this.type = unknownIfNull(type);
            this.typeParameters = arrayOrNullIfEmpty(typeParameters, EMPTY_JAVA_TYPE_ARRAY);
            return this;
        }

        public Parameterized unsafeSet(@Nullable FullyQualified type, JavaType @Nullable [] typeParameters) {
            assert type != this;
            this.type = unknownIfNull(type);
            this.typeParameters = ListUtils.nullIfEmpty(typeParameters);
            return this;
        }

        @Override
        public String getFullyQualifiedName() {
            return type.getFullyQualifiedName();
        }

        @Override
        public FullyQualified withFullyQualifiedName(String fullyQualifiedName) {
            FullyQualified qualified = type.withFullyQualifiedName(fullyQualifiedName);
            if (type == qualified) {
                return this;
            }

            return new Parameterized(managedReference, qualified, typeParameters);
        }

        @Override
        public List<FullyQualified> getAnnotations() {
            return type.getAnnotations();
        }

        @Override
        public boolean hasFlags(Flag... test) {
            return type.hasFlags(test);
        }

        @Override
        public Set<Flag> getFlags() {
            return type.getFlags();
        }

        @Override
        public List<FullyQualified> getInterfaces() {
            return type.getInterfaces();
        }

        @Override
        public Kind getKind() {
            return type.getKind();
        }

        @Override
        public List<Variable> getMembers() {
            return type.getMembers();
        }

        @Override
        public List<Method> getMethods() {
            return type.getMethods();
        }

        @Override
        public @Nullable FullyQualified getOwningClass() {
            return type.getOwningClass();
        }

        @Override
        public @Nullable FullyQualified getSupertype() {
            return type.getSupertype();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Parameterized)) return false;
            Parameterized that = (Parameterized) o;
            return Objects.equals(getType(), that.getType()) && getTypeParameters().equals(that.getTypeParameters());
        }

        @Override
        public String toString() {
            return new DefaultJavaTypeSignatureBuilder().signature(this);
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    class GenericTypeVariable implements JavaType {
        @With
        @Getter
        @Nullable
        @NonFinal
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        Integer managedReference;

        @With
        @NonFinal
        @Getter
        String name;

        @With
        @NonFinal
        @Getter
        Variance variance;

        @NonFinal
        JavaType @Nullable [] bounds;

        public GenericTypeVariable(@Nullable Integer managedReference, String name, Variance variance, @Nullable List<JavaType> bounds) {
            this(
                    managedReference,
                    name,
                    variance,
                    arrayOrNullIfEmpty(bounds, EMPTY_JAVA_TYPE_ARRAY)
            );
        }

        GenericTypeVariable(@Nullable Integer managedReference, String name, Variance variance, JavaType @Nullable [] bounds) {
            this.managedReference = managedReference;
            this.name = name;
            this.variance = variance;
            this.bounds = nullIfEmpty(bounds);
        }

        @JsonCreator
        GenericTypeVariable() {
        }

        public List<JavaType> getBounds() {
            return bounds == null ? emptyList() : Arrays.asList(bounds);
        }

        public GenericTypeVariable withBounds(@Nullable List<JavaType> bounds) {
            JavaType[] boundsArray = arrayOrNullIfEmpty(bounds, EMPTY_JAVA_TYPE_ARRAY);
            if (Arrays.equals(boundsArray, this.bounds)) {
                return this;
            }
            return new GenericTypeVariable(managedReference, name, variance, boundsArray);
        }

        @Override
        public GenericTypeVariable unsafeSetManagedReference(@Nullable Integer id) {
            this.managedReference = id;
            return this;
        }

        public GenericTypeVariable unsafeSet(String name, Variance variance, @Nullable List<JavaType> bounds) {
            this.name = name;
            this.variance = variance;
            this.bounds = arrayOrNullIfEmpty(bounds, EMPTY_JAVA_TYPE_ARRAY);
            return this;
        }

        public GenericTypeVariable unsafeSet(String name, Variance variance, JavaType @Nullable [] bounds) {
            this.name = name;
            this.variance = variance;
            this.bounds = ListUtils.nullIfEmpty(bounds);
            return this;
        }

        // Bound containers call equals without a context, so carry active pairs through those calls.
        // Each top-level comparison releases its thread-local state, including on failure.
        private static final ThreadLocal<TypeUtils.ComparisonContext> EQUALITY_CONTEXT = new ThreadLocal<>();

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof GenericTypeVariable)) return false;
            GenericTypeVariable that = (GenericTypeVariable) o;
            if (!name.equals(that.name) || variance != that.variance) {
                return false;
            }
            List<JavaType> bounds = getBounds(), thatBounds = that.getBounds();
            if (bounds.isEmpty() || thatBounds.isEmpty()) {
                return variance == Variance.INVARIANT && bounds.isEmpty() && thatBounds.isEmpty();
            }
            TypeUtils.ComparisonContext parent = EQUALITY_CONTEXT.get();
            TypeUtils.ComparisonContext context = parent == null ? TypeUtils.ComparisonContext.BOUND : parent;
            if (context.isComparing(this, that)) {
                return true;
            }
            EQUALITY_CONTEXT.set(context.enterComparison(this, that));
            try {
                return bounds.equals(thatBounds);
            } finally {
                if (parent == null) {
                    EQUALITY_CONTEXT.remove();
                } else {
                    EQUALITY_CONTEXT.set(parent);
                }
            }
        }

        @Override
        public int hashCode() {
            // Bounds may be cyclic. Equal variables always have the same name and variance.
            return 31 * name.hashCode() + variance.hashCode();
        }

        @Override
        public String toString() {
            return new DefaultJavaTypeSignatureBuilder().signature(this);
        }

        public enum Variance {
            INVARIANT,
            COVARIANT,
            CONTRAVARIANT
        }
    }

    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @With
    class Array implements JavaType {
        @Getter
        @Nullable
        @NonFinal
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        Integer managedReference;

        @NonFinal
        JavaType elemType;


        @NonFinal
        FullyQualified @Nullable [] annotations;

        public Array(@Nullable Integer managedReference, @Nullable JavaType elemType, FullyQualified @Nullable [] annotations) {
            this.managedReference = managedReference;
            this.elemType = unknownIfNull(elemType);
            this.annotations = ListUtils.nullIfEmpty(annotations);
        }

        @JsonCreator
        Array() {
        }

        public JavaType getElemType() {
            return elemType;
        }

        public List<FullyQualified> getAnnotations() {
            return annotations == null ? emptyList() : Arrays.asList(annotations);
        }

        public Array withAnnotations(@Nullable List<FullyQualified> annotations) {
            FullyQualified[] annotationsArray = arrayOrNullIfEmpty(annotations, EMPTY_FULLY_QUALIFIED_ARRAY);
            if (Arrays.equals(annotationsArray, this.annotations)) {
                return this;
            }
            return new Array(this.managedReference, this.elemType, annotationsArray);
        }

        @Override
        public Array unsafeSetManagedReference(Integer id) {
            this.managedReference = id;
            return this;
        }

        public Array unsafeSet(JavaType elemType, FullyQualified @Nullable [] annotations) {
            this.elemType = unknownIfNull(elemType);
            this.annotations = ListUtils.nullIfEmpty(annotations);
            return this;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Array)) return false;
            Array array = (Array) o;
            return Objects.equals(getElemType(), array.getElemType());
        }

        @Override
        public String toString() {
            return new DefaultJavaTypeSignatureBuilder().signature(this);
        }
    }

    enum Primitive implements JavaType {
        Boolean,
        Byte,
        Char,
        Double,
        Float,
        Int,
        Long,
        Short,
        Void,
        String,
        None,
        Null;

        public static @Nullable Primitive fromKeyword(String keyword) {
            switch (keyword) {
                case "boolean":
                    return Boolean;
                case "byte":
                    return Byte;
                case "char":
                    return Char;
                case "double":
                    return Double;
                case "float":
                    return Float;
                case "int":
                    return Int;
                case "long":
                    return Long;
                case "short":
                    return Short;
                case "void":
                    return Void;
                case "String":
                    return String;
                case "null":
                    return Null;
                case "":
                    return None;
            }
            return null;
        }

        public static @Nullable Primitive fromClassName(String className) {
            switch (className) {
                case "java.lang.Boolean":
                    return Boolean;
                case "java.lang.Byte":
                    return Byte;
                case "java.lang.Character":
                    return Char;
                case "java.lang.Double":
                    return Double;
                case "java.lang.Float":
                    return Float;
                case "java.lang.Integer":
                    return Int;
                case "java.lang.Long":
                    return Long;
                case "java.lang.Short":
                    return Short;
                case "java.lang.Void":
                    return Void;
                case "java.lang.String":
                    return String;
            }
            return null;
        }

        public String getKeyword() {
            switch (this) {
                case Boolean:
                    return "boolean";
                case Byte:
                    return "byte";
                case Char:
                    return "char";
                case Double:
                    return "double";
                case Float:
                    return "float";
                case Int:
                    return "int";
                case Long:
                    return "long";
                case Short:
                    return "short";
                case Void:
                    return "void";
                case String:
                    return "String";
                case Null:
                    return "null";
                case None:
                default:
                    return "";
            }
        }

        public String getClassName() {
            switch (this) {
                case Boolean:
                    return "java.lang.Boolean";
                case Byte:
                    return "java.lang.Byte";
                case Char:
                    return "java.lang.Character";
                case Double:
                    return "java.lang.Double";
                case Float:
                    return "java.lang.Float";
                case Int:
                    return "java.lang.Integer";
                case Long:
                    return "java.lang.Long";
                case Short:
                    return "java.lang.Short";
                case Void:
                    return "java.lang.Void";
                case String:
                    return "java.lang.String";
                case Null:
                    return "null";
                case None:
                default:
                    return "";
            }
        }

        @Override
        public String toString() {
            return getKeyword();
        }

        public boolean isNumeric() {
            return this == Double || this == Int || this == Float || this == Long || this == Short;
        }
    }

    @Getter
    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    class Method implements JavaType {
        // C#-specific: marks extension methods (bit 20, not used by Java Flag enum)
        private static final long EXTENSION_METHOD_FLAG = 1L << 20;
        private static final long VALID_METHOD_FLAGS = Flag.VALID_FLAGS | EXTENSION_METHOD_FLAG;

        // Synthetic parameter names (arg0, arg1, ...) produced when bytecode lacks debug/parameter info.
        // Sharing canonical arrays and unmodifiable list views avoids retaining duplicate String[]/String instances.
        private static final String[] STANDARD_PARAMETER_NAMES = {
                "arg0", "arg1", "arg2", "arg3", "arg4", "arg5", "arg6", "arg7",
                "arg8", "arg9", "arg10", "arg11", "arg12", "arg13", "arg14", "arg15"
        };
        private static final String[][] STANDARD_PARAMETER_NAME_ARRAYS = new String[STANDARD_PARAMETER_NAMES.length + 1][];
        @SuppressWarnings("unchecked")
        private static final List<String>[] STANDARD_PARAMETER_NAME_LISTS = new List[STANDARD_PARAMETER_NAMES.length + 1];

        static {
            STANDARD_PARAMETER_NAME_ARRAYS[0] = EMPTY_STRING_ARRAY;
            STANDARD_PARAMETER_NAME_LISTS[0] = emptyList();
            for (int i = 1; i <= STANDARD_PARAMETER_NAMES.length; i++) {
                String[] names = Arrays.copyOf(STANDARD_PARAMETER_NAMES, i);
                STANDARD_PARAMETER_NAME_ARRAYS[i] = names;
                STANDARD_PARAMETER_NAME_LISTS[i] = i == 1 ?
                        singletonList(names[0]) :
                        unmodifiableList(Arrays.asList(names));
            }
        }

        @With
        @Nullable
        @NonFinal
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        Integer managedReference;

        @With(AccessLevel.PRIVATE)
        @NonFinal
        long flagsBitMap;

        @With
        @NonFinal
        FullyQualified declaringType;

        @With
        @NonFinal
        String name;

        @With
        @NonFinal
        JavaType returnType;

        @NonFinal
        String @Nullable [] parameterNames;

        @NonFinal
        JavaType @Nullable [] parameterTypes;

        @NonFinal
        JavaType @Nullable [] thrownExceptions;

        @NonFinal
        FullyQualified @Nullable [] annotations;

        @Incubating(since = "7.34.0")
        @Nullable
        @NonFinal
        List<String> defaultValue;

        /**
         * The names of the generic type variables declared by this method. These names
         * will occur as the name in a {@link GenericTypeVariable} parameter,
         * return type, or thrown exception declaration elsewhere in the method definition. We
         * keep track of the names of those variables that were defined by this method in order
         * to be able to distinguish them from generic type variables, potentially of the same
         * name, defined on a containing class. Some examples:
         * <br><br>
         * <pre>
         * {@code
         * interface Test<T> {
         *   <U> U m1();   // [U] used as return type
         *   <U> void m2(U); // [U] used as parameter
         *   <U extends FileNotFoundException> void m3() throws U; // [U]
         *
         *   T m4(T);      // ∅ since T refers to the class definition of T
         *   <T> T m3(T);  // [T] since it shadows the class definition of T
         *   <U> U m4(T);  // [U] but not T because T refers to the class
         * }
         * }
         * </pre>
         */
        @With
        @NonFinal
        String @Nullable [] declaredFormalTypeNames;

        public Method(@Nullable Integer managedReference, long flagsBitMap, @Nullable FullyQualified declaringType, String name,
                      @Nullable JavaType returnType, @Nullable List<String> parameterNames,
                      @Nullable List<JavaType> parameterTypes, @Nullable List<JavaType> thrownExceptions,
                      @Nullable List<FullyQualified> annotations, @Nullable List<String> defaultValue,
                      @Nullable List<String> declaredFormalTypeNames) {
            this(
                    managedReference,
                    flagsBitMap,
                    declaringType,
                    name,
                    returnType,
                    canonicalizeParameterNames(parameterNames),
                    arrayOrNullIfEmpty(parameterTypes, EMPTY_JAVA_TYPE_ARRAY),
                    arrayOrNullIfEmpty(thrownExceptions, EMPTY_FULLY_QUALIFIED_ARRAY),
                    arrayOrNullIfEmpty(annotations, EMPTY_FULLY_QUALIFIED_ARRAY),
                    defaultValue,
                    arrayOrNullIfEmpty(declaredFormalTypeNames, EMPTY_STRING_ARRAY)
            );
        }

        public Method(@Nullable Integer managedReference, long flagsBitMap, @Nullable FullyQualified declaringType, String name,
                      @Nullable JavaType returnType, String @Nullable [] parameterNames,
                      JavaType @Nullable [] parameterTypes, JavaType @Nullable [] thrownExceptions,
                      FullyQualified @Nullable [] annotations, @Nullable List<String> defaultValue,
                      String @Nullable [] declaredFormalTypeNames) {
            this.managedReference = managedReference;
            this.flagsBitMap = flagsBitMap & VALID_METHOD_FLAGS;
            this.declaringType = unknownIfNull(declaringType);
            this.name = name;
            this.returnType = unknownIfNull(returnType);
            this.parameterNames = canonicalizeParameterNames(parameterNames);
            this.parameterTypes = nullIfEmpty(parameterTypes);
            this.thrownExceptions = nullIfEmpty(thrownExceptions);
            this.annotations = nullIfEmpty(annotations);
            this.defaultValue = nullIfEmpty(defaultValue);
            this.declaredFormalTypeNames = nullIfEmpty(declaredFormalTypeNames);
        }

        @JsonCreator
        Method() {
        }

        @JsonSetter("parameterNames")
        private void setParameterNames(String @Nullable [] parameterNames) {
            this.parameterNames = canonicalizeParameterNames(parameterNames);
        }

        @Override
        public Method unsafeSetManagedReference(Integer id) {
            this.managedReference = id;
            return this;
        }

        public Method unsafeSet(@Nullable FullyQualified declaringType,
                                @Nullable JavaType returnType,
                                @Nullable List<JavaType> parameterTypes,
                                @Nullable List<JavaType> thrownExceptions,
                                @Nullable List<FullyQualified> annotations) {
            this.declaringType = unknownIfNull(declaringType);
            this.returnType = unknownIfNull(returnType);
            this.parameterTypes = arrayOrNullIfEmpty(parameterTypes, EMPTY_JAVA_TYPE_ARRAY);
            this.thrownExceptions = arrayOrNullIfEmpty(thrownExceptions, EMPTY_JAVA_TYPE_ARRAY);
            this.annotations = arrayOrNullIfEmpty(annotations, EMPTY_FULLY_QUALIFIED_ARRAY);
            return this;
        }

        public Method unsafeSet(@Nullable FullyQualified declaringType,
                                @Nullable JavaType returnType,
                                JavaType @Nullable [] parameterTypes,
                                JavaType @Nullable [] thrownExceptions,
                                FullyQualified @Nullable [] annotations) {
            this.declaringType = unknownIfNull(declaringType);
            this.returnType = unknownIfNull(returnType);
            this.parameterTypes = ListUtils.nullIfEmpty(parameterTypes);
            this.thrownExceptions = ListUtils.nullIfEmpty(thrownExceptions);
            this.annotations = ListUtils.nullIfEmpty(annotations);
            this.declaredFormalTypeNames = ListUtils.nullIfEmpty(declaredFormalTypeNames);
            return this;
        }

        public Method unsafeSet(String name, long flagsBitMap,
                                @Nullable FullyQualified declaringType,
                                @Nullable JavaType returnType,
                                String @Nullable [] parameterNames,
                                JavaType @Nullable [] parameterTypes,
                                JavaType @Nullable [] thrownExceptions,
                                FullyQualified @Nullable [] annotations,
                                @Nullable List<String> defaultValue,
                                String @Nullable [] declaredFormalTypeNames) {
            this.name = name;
            this.flagsBitMap = flagsBitMap;
            this.declaringType = unknownIfNull(declaringType);
            this.returnType = unknownIfNull(returnType);
            this.parameterNames = canonicalizeParameterNames(parameterNames);
            this.parameterTypes = ListUtils.nullIfEmpty(parameterTypes);
            this.thrownExceptions = ListUtils.nullIfEmpty(thrownExceptions);
            this.annotations = ListUtils.nullIfEmpty(annotations);
            this.defaultValue = defaultValue;
            this.declaredFormalTypeNames = ListUtils.nullIfEmpty(declaredFormalTypeNames);
            return this;
        }

        public boolean isConstructor() {
            return "<constructor>".equals(name) || "<init>".equals(name);
        }

        public @Nullable String getConstructorName() {
            if (!isConstructor()) {
                return null;
            }
            // Use declaring type — the return type may be the declaring class (compiler convention)
            // or void (bytecode convention for <init>)
            String className = declaringType.getClassName();
            int beginIndex = className.lastIndexOf(".");
            return beginIndex == -1 ? className : className.substring(beginIndex + 1);
        }

        public FullyQualified getDeclaringType() {
            return declaringType;
        }

        public JavaType.@Nullable Method getOverride() {
            if (declaringType instanceof JavaType.Unknown) {
                return null;
            }

            Stack<FullyQualified> interfaces = new Stack<>();
            interfaces.addAll(declaringType.getInterfaces());
            FullyQualified supertype = declaringType.getSupertype();
            while (supertype != null) {
                interfaces.add(supertype);
                supertype = supertype.getSupertype();
            }

            while (!interfaces.isEmpty()) {
                FullyQualified declaring = interfaces.pop();
                interfaces.addAll(declaring.getInterfaces());

                nextMethod:
                for (Method method : declaring.getMethods()) {
                    if (method.getName().equals(name)) {
                        List<JavaType> params = method.getParameterTypes();
                        if (getParameterTypes().size() != method.getParameterTypes().size()) {
                            continue;
                        }
                        for (int i = 0; i < params.size(); i++) {
                            JavaType param = params.get(i);
                            JavaType subtypeParam = getParameterTypes().get(i);
                            if (!TypeUtils.isOfType(subtypeParam, param)) {
                                if (param instanceof GenericTypeVariable) {
                                    GenericTypeVariable genericParam = (GenericTypeVariable) param;
                                    if (genericParam.getBounds().isEmpty()) {
                                        continue;
                                    }
                                    for (JavaType bound : genericParam.getBounds()) {
                                        if (!TypeUtils.isAssignableTo(bound, subtypeParam)) {
                                            continue nextMethod;
                                        }
                                    }
                                } else {
                                    continue nextMethod;
                                }
                            }
                        }
                        return method;
                    }
                }
            }
            return null;
        }

        public boolean isOverride() {
            return getOverride() != null;
        }

        public boolean isInheritedFrom(String fullyQualifiedTypeName) {
            if (declaringType instanceof JavaType.Unknown) {
                return false;
            }

            Stack<FullyQualified> interfaces = new Stack<>();
            interfaces.addAll(declaringType.getInterfaces());

            while (!interfaces.isEmpty()) {
                FullyQualified declaring = interfaces.pop();
                interfaces.addAll(declaring.getInterfaces());

                if (declaring.getFullyQualifiedName().equals(fullyQualifiedTypeName)) {
                    continue;
                }

                nextMethod:
                for (Method method : declaring.getMethods()) {
                    if (method.getName().equals(name)) {
                        List<JavaType> params = method.getParameterTypes();
                        if (getParameterTypes().size() != method.getParameterTypes().size()) {
                            continue;
                        }
                        for (int i = 0; i < params.size(); i++) {
                            if (!TypeUtils.isOfType(getParameterTypes().get(i), params.get(i))) {
                                continue nextMethod;
                            }
                        }
                        return true;
                    }
                }
            }
            return false;
        }

        public List<String> getParameterNames() {
            if (parameterNames == null) {
                return emptyList();
            }
            int len = parameterNames.length;
            if (len <= STANDARD_PARAMETER_NAMES.length && parameterNames == STANDARD_PARAMETER_NAME_ARRAYS[len]) {
                return STANDARD_PARAMETER_NAME_LISTS[len];
            }
            return Arrays.asList(parameterNames);
        }

        public List<String> getDeclaredFormalTypeNames() {
            return declaredFormalTypeNames == null ? emptyList() : Arrays.asList(declaredFormalTypeNames);
        }

        public Method withParameterNames(@Nullable List<String> parameterNames) {
            String[] parameterNamesArray = canonicalizeParameterNames(parameterNames);
            if (Arrays.equals(parameterNamesArray, this.parameterNames)) {
                return this;
            }
            return new Method(this.managedReference, this.flagsBitMap, this.declaringType, this.name, this.returnType,
                    parameterNamesArray, this.parameterTypes, this.thrownExceptions, this.annotations, this.defaultValue,
                    this.declaredFormalTypeNames);
        }

        private static String @Nullable [] canonicalizeParameterNames(@Nullable List<String> parameterNames) {
            if (parameterNames == null || parameterNames.isEmpty()) {
                return null;
            }
            int len = parameterNames.size();
            if (len <= STANDARD_PARAMETER_NAMES.length) {
                if (parameterNames == STANDARD_PARAMETER_NAME_LISTS[len]) {
                    return STANDARD_PARAMETER_NAME_ARRAYS[len];
                }
                String[] standard = STANDARD_PARAMETER_NAME_ARRAYS[len];
                int i = 0;
                boolean matchesStandard = true;
                for (String name : parameterNames) {
                    if (!standard[i++].equals(name)) {
                        matchesStandard = false;
                        break;
                    }
                }
                if (matchesStandard) {
                    return standard;
                }
            }
            String[] result = new String[len];
            int i = 0;
            for (String name : parameterNames) {
                result[i++] = canonicalStandardParameterName(name);
            }
            return result;
        }

        private static String @Nullable [] canonicalizeParameterNames(String @Nullable [] parameterNames) {
            if (parameterNames == null || parameterNames.length == 0) {
                return null;
            }
            int len = parameterNames.length;
            String[] standard = len <= STANDARD_PARAMETER_NAMES.length ? STANDARD_PARAMETER_NAME_ARRAYS[len] : null;
            if (parameterNames == standard) {
                return standard;
            }
            boolean matchesStandard = standard != null;
            String[] result = parameterNames;
            for (int i = 0; i < len; i++) {
                String name = parameterNames[i];
                if (matchesStandard) {
                    if (standard[i].equals(name)) {
                        continue;
                    }
                    matchesStandard = false;
                    for (int j = 0; j < i; j++) {
                        if (parameterNames[j] != standard[j]) {
                            if (result == parameterNames) {
                                result = parameterNames.clone();
                            }
                            result[j] = standard[j];
                        }
                    }
                }
                String canonical = canonicalStandardParameterName(name);
                if (canonical != name) {
                    if (result == parameterNames) {
                        result = parameterNames.clone();
                    }
                    result[i] = canonical;
                }
            }
            return matchesStandard ? standard : result;
        }

        private static @Nullable String canonicalStandardParameterName(@Nullable String name) {
            if (name == null) {
                return null;
            }
            int len = name.length();
            if (len < 4 || len > 5 || name.charAt(0) != 'a' || name.charAt(1) != 'r' || name.charAt(2) != 'g') {
                return name;
            }
            char c3 = name.charAt(3);
            if (len == 4) {
                if (c3 >= '0' && c3 <= '9') {
                    return STANDARD_PARAMETER_NAMES[c3 - '0'];
                }
            } else {
                char c4 = name.charAt(4);
                if (c3 >= '1' && c3 <= '9' && c4 >= '0' && c4 <= '9') {
                    int idx = (c3 - '0') * 10 + (c4 - '0');
                    if (idx < STANDARD_PARAMETER_NAMES.length) {
                        return STANDARD_PARAMETER_NAMES[idx];
                    }
                }
            }
            return name;
        }

        public List<JavaType> getParameterTypes() {
            return parameterTypes == null ? emptyList() : Arrays.asList(parameterTypes);
        }

        public Method withParameterTypes(@Nullable List<JavaType> parameterTypes) {
            JavaType[] parameterTypesArray = arrayOrNullIfEmpty(parameterTypes, EMPTY_JAVA_TYPE_ARRAY);
            if (Arrays.equals(parameterTypesArray, this.parameterTypes)) {
                return this;
            }
            return new Method(this.managedReference, this.flagsBitMap, this.declaringType, this.name, this.returnType,
                    this.parameterNames, parameterTypesArray, this.thrownExceptions, this.annotations, this.defaultValue,
                    this.declaredFormalTypeNames);
        }

        public List<JavaType> getThrownExceptions() {
            return thrownExceptions == null ? emptyList() : Arrays.asList(thrownExceptions);
        }

        public Method withThrownExceptions(@Nullable List<JavaType> thrownExceptions) {
            JavaType[] thrownExceptionsArray = arrayOrNullIfEmpty(thrownExceptions, EMPTY_JAVA_TYPE_ARRAY);
            if (Arrays.equals(thrownExceptionsArray, this.thrownExceptions)) {
                return this;
            }
            return new Method(this.managedReference, this.flagsBitMap, this.declaringType, this.name, this.returnType,
                    this.parameterNames, this.parameterTypes, thrownExceptionsArray, this.annotations, this.defaultValue,
                    this.declaredFormalTypeNames);
        }

        public List<FullyQualified> getAnnotations() {
            return annotations == null ? emptyList() : Arrays.asList(annotations);
        }

        public Method withAnnotations(@Nullable List<FullyQualified> annotations) {
            FullyQualified[] annotationsArray = arrayOrNullIfEmpty(annotations, EMPTY_FULLY_QUALIFIED_ARRAY);
            if (Arrays.equals(annotationsArray, this.annotations)) {
                return this;
            }
            return new Method(this.managedReference, this.flagsBitMap, this.declaringType, this.name, this.returnType,
                    this.parameterNames, this.parameterTypes, this.thrownExceptions, annotationsArray, this.defaultValue,
                    this.declaredFormalTypeNames);
        }

        public boolean hasFlags(Flag... test) {
            return Flag.hasFlags(flagsBitMap, test);
        }

        public Set<Flag> getFlags() {
            return Flag.bitMapToFlags(flagsBitMap);
        }

        public Method withFlags(Set<Flag> flags) {
            // the mark of a C# extension method isn't one of the flags
            return withFlagsBitMap(Flag.flagsToBitMap(flags) | flagsBitMap & EXTENSION_METHOD_FLAG);
        }

        /**
         * @return {@code true} if this method is a C# extension method.
         */
        public boolean isExtensionMethod() {
            return (flagsBitMap & EXTENSION_METHOD_FLAG) != 0;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Method)) return false;
            Method method = (Method) o;
            return Objects.equals(name, method.name) &&
                   Objects.equals(getDeclaringType(), method.getDeclaringType()) &&
                   Objects.equals(getReturnType(), method.getReturnType()) &&
                   getParameterTypes().equals(method.getParameterTypes());
        }

        @Override
        public String toString() {
            return new DefaultJavaTypeSignatureBuilder().methodSignature(this);
        }
    }

    @Getter
    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    class Variable implements JavaType {
        @With
        @Nullable
        @NonFinal
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        Integer managedReference;

        @With(AccessLevel.PRIVATE)
        @NonFinal
        long flagsBitMap;

        @With
        @NonFinal
        String name;

        @With
        @NonFinal
        @Nullable
        JavaType owner;

        @With
        @NonFinal
        JavaType type;

        @NonFinal
        FullyQualified @Nullable [] annotations;

        public Variable(@Nullable Integer managedReference, long flagsBitMap, String name, @Nullable JavaType owner,
                        @Nullable JavaType type, @Nullable List<FullyQualified> annotations) {
            this(
                    managedReference,
                    flagsBitMap,
                    name,
                    owner,
                    type,
                    arrayOrNullIfEmpty(annotations, EMPTY_FULLY_QUALIFIED_ARRAY)
            );
        }

        Variable(@Nullable Integer managedReference, long flagsBitMap, String name, @Nullable JavaType owner,
                 @Nullable JavaType type, FullyQualified @Nullable [] annotations) {
            this.managedReference = managedReference;
            this.flagsBitMap = flagsBitMap & Flag.VALID_FLAGS;
            this.name = name;
            this.owner = owner;
            this.type = unknownIfNull(type);
            this.annotations = nullIfEmpty(annotations);
        }

        @JsonCreator
        Variable() {
        }

        public @Nullable JavaType getOwner() {
            return owner;
        }

        public List<FullyQualified> getAnnotations() {
            return annotations == null ? emptyList() : Arrays.asList(annotations);
        }

        public Variable withAnnotations(@Nullable List<FullyQualified> annotations) {
            FullyQualified[] annotationsArray = arrayOrNullIfEmpty(annotations, EMPTY_FULLY_QUALIFIED_ARRAY);
            if (Arrays.equals(annotationsArray, this.annotations)) {
                return this;
            }
            return new Variable(this.managedReference, this.flagsBitMap, this.name, this.owner, this.type, annotationsArray);
        }

        public boolean hasFlags(Flag... test) {
            return Flag.hasFlags(flagsBitMap, test);
        }

        public Set<Flag> getFlags() {
            return Flag.bitMapToFlags(flagsBitMap);
        }

        public Variable withFlags(Set<Flag> flags) {
            return withFlagsBitMap(Flag.flagsToBitMap(flags));
        }

        @Override
        public Variable unsafeSetManagedReference(Integer id) {
            this.managedReference = id;
            return this;
        }

        public Variable unsafeSet(String name, long flagsBitMap, JavaType owner, @Nullable JavaType type,
                                  FullyQualified @Nullable [] annotations) {
            this.name = name;
            this.flagsBitMap = flagsBitMap;
            this.owner = owner;
            this.type = unknownIfNull(type);
            this.annotations = annotations;
            return this;
        }

        public Variable unsafeSet(JavaType owner, @Nullable JavaType type,
                                  @Nullable List<FullyQualified> annotations) {
            this.owner = owner;
            this.type = unknownIfNull(type);
            this.annotations = arrayOrNullIfEmpty(annotations, EMPTY_FULLY_QUALIFIED_ARRAY);
            return this;
        }

        public Variable unsafeSet(JavaType owner, @Nullable JavaType type,
                                  FullyQualified @Nullable [] annotations) {
            this.owner = owner;
            this.type = unknownIfNull(type);
            this.annotations = ListUtils.nullIfEmpty(annotations);
            return this;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Variable)) return false;
            Variable variable = (Variable) o;
            return Objects.equals(name, variable.name) && Objects.equals(getOwner(), variable.getOwner());
        }

        @Override
        public String toString() {
            return new DefaultJavaTypeSignatureBuilder().variableSignature(this);
        }
    }

    final class Unknown extends FullyQualified {
        private static final Unknown INSTANCE = new Unknown();

        private Unknown() {
        }

        @JsonCreator
        public static Unknown getInstance() {
            return INSTANCE;
        }

        @Override
        public String getFullyQualifiedName() {
            return "<unknown>";
        }

        @Override
        public FullyQualified withFullyQualifiedName(String fullyQualifiedName) {
            return this;
        }

        @Override
        public List<FullyQualified> getAnnotations() {
            return emptyList();
        }

        @Override
        public boolean hasFlags(Flag... test) {
            return false;
        }

        @Override
        public Set<Flag> getFlags() {
            return emptySet();
        }

        @Override
        public List<FullyQualified> getInterfaces() {
            return emptyList();
        }

        @Override
        public Kind getKind() {
            return Kind.Class;
        }

        @Override
        public List<Variable> getMembers() {
            return emptyList();
        }

        @Override
        public List<Method> getMethods() {
            return emptyList();
        }

        @Override
        public @Nullable FullyQualified getOwningClass() {
            return null;
        }

        @Override
        public @Nullable FullyQualified getSupertype() {
            return null;
        }

        @Override
        public List<JavaType> getTypeParameters() {
            return emptyList();
        }

        @Override
        public String toString() {
            return "Unknown";
        }

        @SuppressWarnings("deprecation")
        @Override
        public boolean isAssignableFrom(Pattern pattern) {
            return false;
        }

        @Override
        public boolean isAssignableFrom(org.openrewrite.java.TypeNameMatcher matcher) {
            return false;
        }

        @Override
        public boolean isAssignableFrom(@Nullable JavaType type) {
            return false;
        }

        @Override
        public boolean isAssignableTo(String fullyQualifiedName) {
            return false;
        }
    }
}
