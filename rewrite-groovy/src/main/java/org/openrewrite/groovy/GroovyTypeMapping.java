/*
 * Copyright 2021 the original author or authors.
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
package org.openrewrite.groovy;

import org.codehaus.groovy.GroovyBugError;
import org.codehaus.groovy.ast.*;
import org.codehaus.groovy.transform.stc.ExtensionMethodNode;
import org.jspecify.annotations.Nullable;
import org.openrewrite.java.JavaTypeMapping;
import org.openrewrite.java.internal.JavaReflectionTypeMapping;
import org.openrewrite.java.internal.JavaTypeFactory;
import org.openrewrite.java.tree.Flag;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;

import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.openrewrite.java.tree.JavaType.GenericTypeVariable.Variance.*;

class GroovyTypeMapping implements JavaTypeMapping<ASTNode> {
    private final GroovyAstTypeSignatureBuilder signatureBuilder = new GroovyAstTypeSignatureBuilder();

    private final JavaTypeFactory typeFactory;
    private final JavaReflectionTypeMapping reflectionTypeMapping;

    // The path of the input being mapped, which declares every class the compiler read from source, since each
    // input is compiled on its own
    private final @Nullable Path source;

    GroovyTypeMapping(JavaTypeFactory typeFactory) {
        this(typeFactory, null);
    }

    GroovyTypeMapping(JavaTypeFactory typeFactory, @Nullable Path source) {
        this.typeFactory = typeFactory;
        this.reflectionTypeMapping = new JavaReflectionTypeMapping(typeFactory);
        this.source = source;
    }

    @Override
    public JavaType type(@Nullable ASTNode type) {
        if (type == null) {
            return JavaType.Class.Unknown.getInstance();
        }

        String signature = signatureBuilder.signature(type);

        try {
            if (type instanceof ClassNode) {
                ClassNode clazz = (ClassNode) type;
                if (clazz.isArray()) {
                    return arrayType(clazz, signature);
                } else if (ClassHelper.isPrimitiveType(clazz)) {
                    //noinspection ConstantConditions
                    return JavaType.Primitive.fromKeyword(clazz.getName());
                } else if (isTypeVariable(clazz)) {
                    return genericType(clazz.getGenericsTypes()[0], signature);
                } else if (clazz.isUsingGenerics() && clazz.getGenericsTypes() != null) {
                    return parameterizedType(clazz, signature);
                }
                return classType((ClassNode) type, signature);
            } else if (type instanceof GenericsType) {
                return genericType((GenericsType) type, signature);
            } else if (type instanceof MethodNode) {
                //noinspection ConstantConditions
                return methodType((MethodNode) type);
            } else if (type instanceof FieldNode) {
                //noinspection ConstantConditions
                return variableType((FieldNode) type);
            }
        } catch (NoClassDefFoundError e) {
            // Linkage failure during ClassNode.getTypeClass() — give up rather
            // than synthesize a Class from the JVM's implementation-defined
            // NCDFE message (often a slash-form internal name, not an FQN).
            return JavaType.Unknown.getInstance();
        }

        throw new UnsupportedOperationException("Unknown type " + type.getClass().getName());
    }

    private JavaType.FullyQualified classType(ClassNode node, String signature) {
        try {
            JavaType type = reflectionTypeMapping.type(node.getTypeClass());
            return (JavaType.FullyQualified) (type instanceof JavaType.Parameterized ? ((JavaType.Parameterized) type).getType() : type);
        } catch (GroovyBugError | NoClassDefFoundError ignored1) {
            // A primary class node is one the compiler read from the input's source
            return typeFactory.computeClass(node.getName(), Flag.Public.getBitMask(),
                    JavaType.Class.Kind.Class, node.isPrimaryClassNode() ? source : null, stub -> {
                JavaType.FullyQualified supertype = TypeUtils.asFullyQualified(type(node.getSuperClass()));
                JavaType.FullyQualified owner = TypeUtils.asFullyQualified(type(node.getOuterClass()));

                List<JavaType.Variable> fields = null;
                if (!node.getFields().isEmpty()) {
                    fields = new ArrayList<>(node.getFields().size());
                    for (FieldNode field : node.getFields()) {
                        if (!field.isSynthetic()) {
                            fields.add(variableType(field));
                        }
                    }
                }

                List<JavaType.Method> methods = null;
                if (!node.getMethods().isEmpty()) {
                    methods = new ArrayList<>(node.getMethods().size());
                    for (MethodNode method : node.getMethods()) {
                        if (!method.isSynthetic()) {
                            methods.add(methodType(method));
                        }
                    }
                }

                List<JavaType.FullyQualified> interfaces = null;
                if (node.getInterfaces().length > 0) {
                    interfaces = new ArrayList<>(node.getInterfaces().length);
                    for (ClassNode iParam : node.getInterfaces()) {
                        JavaType.FullyQualified javaType = TypeUtils.asFullyQualified(type(iParam));
                        if (javaType != null) {
                            interfaces.add(javaType);
                        }
                    }
                }

                List<JavaType.FullyQualified> annotations = getAnnotations(node);

                stub.unsafeSet(null, supertype, owner, annotations, interfaces, fields, methods);
            });
        }
    }

    private JavaType parameterizedType(ClassNode type, String signature) {
        return typeFactory.computeParameterized(signature, pt -> {
            JavaType.FullyQualified clazz = classType(type, type.getPlainNodeReference().getName());

            List<JavaType> typeParameters = emptyList();
            if (type.getGenericsTypes() != null && type.getGenericsTypes().length > 0) {
                typeParameters = new ArrayList<>(type.getGenericsTypes().length);
                for (GenericsType g : type.getGenericsTypes()) {
                    typeParameters.add(type(g));
                }
            }

            pt.unsafeSet(clazz, typeParameters);
        });
    }

    private JavaType.Array arrayType(ClassNode array, String signature) {
        return typeFactory.arrayFor(signature, () -> {
            JavaType.Array arr = new JavaType.Array(null, null, null);
            arr.unsafeSet(type(array.getComponentType()), null);
            return arr;
        });
    }

    private JavaType genericType(GenericsType g, String signature) {
        if (!g.isPlaceholder() && !g.isWildcard()) {
            // this is a type name used in a parameterized type
            return type(g.getType());
        }

        return typeFactory.computeGenericTypeVariable(signature, g.getName(), INVARIANT, gtv -> {
            JavaType.GenericTypeVariable.Variance variance = INVARIANT;
            List<JavaType> bounds = null;

            if (g.getUpperBounds() != null) {
                for (ClassNode bound : g.getUpperBounds()) {
                    JavaType mappedBound = type(bound);
                    if (!TypeUtils.isObject(mappedBound)) {
                        if (bounds == null) {
                            bounds = new ArrayList<>(g.getUpperBounds().length);
                        }
                        bounds.add(mappedBound);
                        variance = COVARIANT;
                    }
                }
            } else if (g.getLowerBound() != null) {
                JavaType mappedBound = type(g.getLowerBound());
                if (!TypeUtils.isObject(mappedBound)) {
                    bounds = singletonList(mappedBound);
                    variance = CONTRAVARIANT;
                }
            }

            gtv.unsafeSet(gtv.getName(), variance, bounds);
        });
    }

    /**
     * A use of a type variable, which the compiler resolves to its bound and marks with the variable it stands for.
     */
    static boolean isTypeVariable(ClassNode clazz) {
        return clazz.isGenericsPlaceHolder() && clazz.getGenericsTypes() != null && clazz.getGenericsTypes().length == 1;
    }

    public JavaType.@Nullable Method methodType(@Nullable MethodNode node) {
        if (node == null) {
            return null;
        }

        String signature = signatureBuilder.methodSignature(node);
        String[] paramNames = null;
        if (node.getParameters().length > 0) {
            paramNames = new String[node.getParameters().length];
            for (int i = 0; i < node.getParameters().length; i++) {
                paramNames[i] = node.getParameters()[i].getName();
            }
        }

        String[] finalParamNames = paramNames;
        return typeFactory.methodFor(signature,
                () -> new JavaType.Method(
                    null, node.getModifiers(), null,
                    node instanceof ConstructorNode ? "<constructor>" : node.getName(),
                    null, finalParamNames, null, null, null, null, null),
                method -> {
            List<JavaType> parameterTypes = null;
            if (node.getParameters().length > 0) {
                parameterTypes = new ArrayList<>(node.getParameters().length);
                for (org.codehaus.groovy.ast.Parameter parameter : node.getParameters()) {
                    parameterTypes.add(type(parameter.getOriginType()));
                }
            }

            List<JavaType> thrownExceptions = null;
            if (node.getExceptions() != null) {
                for (ClassNode e : node.getExceptions()) {
                    thrownExceptions = new ArrayList<>(node.getExceptions().length);
                    JavaType.FullyQualified qualified = TypeUtils.asFullyQualified(type(e));
                    thrownExceptions.add(qualified);
                }
            }

            List<JavaType.FullyQualified> annotations = getAnnotations(node);

            JavaType.FullyQualified declaringType = TypeUtils.asFullyQualified(type(node.getDeclaringClass()));
            if ((declaringType == null || declaringType instanceof JavaType.Unknown) && node instanceof ExtensionMethodNode) {
                // An array receiver cannot be a declaring type, so the class declaring the extension method is used
                declaringType = TypeUtils.asFullyQualified(type(((ExtensionMethodNode) node).getExtensionMethodNode().getDeclaringClass()));
            }
            method.unsafeSet(declaringType,
                    // Groovy gives constructors of classes it compiles from source a void return type
                    node instanceof ConstructorNode ? declaringType : type(node.getReturnType()),
                    parameterTypes,
                    thrownExceptions,
                    annotations
            );
        });
    }

    public JavaType.@Nullable Variable variableType(@Nullable FieldNode node) {
        if (node == null) {
            return null;
        }

        String signature = signatureBuilder.variableSignature(node);
        return typeFactory.variableFor(signature, () -> {
            JavaType.Variable variable = new JavaType.Variable(
                    null, node.getModifiers(), node.getName(), null, null, null);
            List<JavaType.FullyQualified> annotations = getAnnotations(node);
            variable.unsafeSet(type(node.getOwner()), type(node.getType()), annotations);
            return variable;
        });
    }

    /**
     * A property that Groovy reads or writes through a getter or setter. Its name needs a variable like a field's,
     * because an identifier with a type but no variable reads as a type name. A same-named private field is a
     * different variable, so the signature differs from the field's.
     */
    public JavaType.@Nullable Variable variableType(String name, MethodNode accessor) {
        JavaType.Method accessorType = methodType(accessor);
        if (accessorType == null || accessorType.getDeclaringType() instanceof JavaType.Unknown) {
            return null;
        }
        JavaType.FullyQualified owner = accessorType.getDeclaringType();
        JavaType type = accessorType.getParameterTypes().isEmpty() ?
                accessorType.getReturnType() : accessorType.getParameterTypes().get(0);
        String signature = signatureBuilder.propertySignature(owner, name);
        // An extension method is declared static whether it extends instances or the class
        boolean isStatic = accessor instanceof ExtensionMethodNode ?
                ((ExtensionMethodNode) accessor).isStaticExtension() : accessor.isStatic();
        long flags = (accessor.getModifiers() & (Modifier.PUBLIC | Modifier.PROTECTED | Modifier.PRIVATE)) |
                (isStatic ? Modifier.STATIC : 0);
        return typeFactory.variableFor(signature, () -> {
            JavaType.Variable variable = new JavaType.Variable(null, flags, name, null, null, null);
            variable.unsafeSet(owner, type, (List<JavaType.FullyQualified>) null);
            return variable;
        });
    }

    /**
     * A key read as a property of a map. Its owner is the map's class, as a field's is its declaring class,
     * but it is never a field of that class.
     */
    public JavaType.@Nullable Variable mapKeyVariableType(String name, ClassNode map, ClassNode valueType) {
        JavaType.FullyQualified owner = TypeUtils.asFullyQualified(type(isTypeVariable(map) ? map.redirect() : map));
        JavaType type = type(valueType);
        if (owner == null || type == null) {
            return null;
        }
        JavaType.FullyQualified ownerClass = owner instanceof JavaType.Parameterized ? ((JavaType.Parameterized) owner).getType() : owner;
        String signature = signatureBuilder.mapKeySignature(ownerClass, name, valueType);
        return typeFactory.variableFor(signature, () -> {
            JavaType.Variable variable = new JavaType.Variable(null, Modifier.PUBLIC, name, null, null, null);
            variable.unsafeSet(ownerClass, type, (List<JavaType.FullyQualified>) null);
            return variable;
        });
    }

    /**
     * With an undefined owner
     */
    public JavaType.@Nullable Variable variableType(String name, @Nullable ASTNode type) {
        return variableType(name, type(type));
    }

    public JavaType.@Nullable Variable variableType(String name, @Nullable JavaType type) {
        if (type == null) {
            return null;
        }

        String signature = signatureBuilder.variableSignature(name);
        return typeFactory.variableFor(signature, () -> {
            JavaType.Variable variable = new JavaType.Variable(
                    null, 0, name, null, null, null);
            variable.unsafeSet(JavaType.Unknown.getInstance(), type, (List<JavaType.FullyQualified>) null);
            return variable;
        });
    }

    /**
     * A local variable or parameter, owned by the method that declares it.
     */
    public JavaType.@Nullable Variable variableType(String name, ClassNode type, @Nullable MethodNode owner, int position) {
        JavaType variableType = type(type);
        if (variableType == null) {
            return null;
        }

        String signature = signatureBuilder.variableSignature(owner, name, type, position);
        return typeFactory.variableFor(signature, () -> {
            JavaType.Variable variable = new JavaType.Variable(
                    null, 0, name, null, null, null);
            variable.unsafeSet(owner == null ? JavaType.Unknown.getInstance() : methodType(owner), variableType,
                    (List<JavaType.FullyQualified>) null);
            return variable;
        });
    }

    private @Nullable List<JavaType.FullyQualified> getAnnotations(AnnotatedNode node) {
        List<JavaType.FullyQualified> annotations = null;
        for (AnnotationNode a : node.getAnnotations()) {
            annotations = new ArrayList<>(node.getAnnotations().size());
            JavaType.FullyQualified fullyQualified = (JavaType.FullyQualified) type(a.getClassNode());
            annotations.add(fullyQualified);
        }
        return annotations;
    }
}
