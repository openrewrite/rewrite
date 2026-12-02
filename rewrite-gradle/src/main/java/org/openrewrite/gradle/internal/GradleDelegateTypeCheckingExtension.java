/*
 * Copyright 2026 the original author or authors.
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
package org.openrewrite.gradle.internal;

import groovy.lang.Closure;
import groovy.lang.DelegatesTo;
import org.codehaus.groovy.ast.AnnotationNode;
import org.codehaus.groovy.ast.ClassHelper;
import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.ast.GenericsType;
import org.codehaus.groovy.ast.MethodNode;
import org.codehaus.groovy.ast.Parameter;
import org.codehaus.groovy.ast.expr.*;
import org.codehaus.groovy.ast.tools.GenericsUtils;
import org.codehaus.groovy.control.ClassNodeResolver;
import org.codehaus.groovy.control.CompilationUnit;
import org.codehaus.groovy.transform.stc.ExtensionMethodNode;
import org.codehaus.groovy.transform.stc.StaticTypeCheckingSupport;
import org.codehaus.groovy.transform.stc.StaticTypeCheckingVisitor;
import org.codehaus.groovy.transform.stc.StaticTypesMarker;
import org.codehaus.groovy.transform.stc.TypeCheckingContext;
import org.codehaus.groovy.transform.stc.TypeCheckingExtension;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;

/// Makes a closure passed where Gradle expects an `Action<T>` delegate to the `T`, as Gradle does when it
/// runs the closure.
public class GradleDelegateTypeCheckingExtension extends TypeCheckingExtension {
    /// The type checker keeps a closure's delegate in a `DelegationMetadata`, which is package-private.
    private static final @Nullable Constructor<?> DELEGATION_METADATA = delegationMetadata("constructor");
    private static final @Nullable Method DELEGATION_METADATA_TYPE = delegationMetadata("getType");

    private static final String ACTION = "org.gradle.api.Action";
    private static final String TASK_CONTAINER = "org.gradle.api.tasks.TaskContainer";
    private static final String NAMED_DOMAIN_OBJECT_CONTAINER = "org.gradle.api.NamedDomainObjectContainer";
    private static final ClassNode DELEGATES_TO = ClassHelper.make(DelegatesTo.class);

    public GradleDelegateTypeCheckingExtension(StaticTypeCheckingVisitor typeCheckingVisitor) {
        super(typeCheckingVisitor);
    }

    @Override
    public boolean beforeMethodCall(MethodCall call) {
        if (!(call instanceof MethodCallExpression) || !((MethodCallExpression) call).isImplicitThis() ||
            !(call.getArguments() instanceof ArgumentListExpression)) {
            return false;
        }
        MethodCallExpression methodCall = (MethodCallExpression) call;
        List<Expression> arguments = ((ArgumentListExpression) call.getArguments()).getExpressions();
        if ("task".equals(methodCall.getMethodAsString())) {
            delegateTaskDefinition(arguments);
            return false;
        }
        return arguments.size() == 1 && arguments.get(0) instanceof ClosureExpression &&
               configuresMemberOfDelegate(methodCall.getMethodAsString(), (ClosureExpression) arguments.get(0));
    }

    /// In `task copyDocs(type: Copy) { }` the closure configures a task of the given type, or a plain `Task` without
    /// one. Gradle rewrites this form when it compiles a script, so to Groovy it is a call to an unknown method
    /// `copyDocs`.
    private void delegateTaskDefinition(List<Expression> taskArguments) {
        if (taskArguments.size() != 1 || !(taskArguments.get(0) instanceof MethodCallExpression)) {
            return;
        }
        MethodCallExpression definition = (MethodCallExpression) taskArguments.get(0);
        if (!definition.isImplicitThis() || !(definition.getArguments() instanceof ArgumentListExpression)) {
            return;
        }
        ClassNode type = null;
        for (Expression argument : ((ArgumentListExpression) definition.getArguments()).getExpressions()) {
            if (argument instanceof MapExpression) {
                for (MapEntryExpression option : ((MapExpression) argument).getMapEntryExpressions()) {
                    if ("type".equals(option.getKeyExpression().getText()) &&
                        option.getValueExpression() instanceof ClassExpression) {
                        type = option.getValueExpression().getType();
                    }
                }
            } else if (argument instanceof ClosureExpression) {
                delegateTo((ClosureExpression) argument, type == null ? scriptTaskType() : type);
            }
        }
    }

    /// Gradle runs `name { }` against the closure's delegate before any enclosing scope. Where the delegate has no
    /// method `name`, the closure configures its property `name` when that is a container, as `suites` in
    /// `testing { suites { } }`, or else its element `name` when it is a container itself, as `test` in
    /// `suites { test { } }`. That holds even where an enclosing scope declares a method of that name, as the base
    /// script does `test { }`. An element of the task container is typed as the core plugin task of that name, as
    /// `tasks.test { }` is. No method declares the call, so it stays untyped, but the closure delegates to what it
    /// configures.
    private boolean configuresMemberOfDelegate(String name, ClosureExpression closure) {
        ClassNode delegate = enclosingDelegate();
        if (delegate == null || declaresMethod(delegate, name)) {
            return false;
        }
        ClassNode configured = containerProperty(delegate, name);
        if (configured == null && supertype(delegate, TASK_CONTAINER) != null) {
            configured = coreTaskType(name);
        }
        if (configured == null) {
            configured = namedElementType(delegate);
        }
        if (configured == null || DELEGATION_METADATA == null) {
            return false;
        }
        delegateTo(closure, configured);
        closure.visit(typeCheckingVisitor);
        closure.removeNodeMetaData(StaticTypesMarker.DELEGATION_METADATA);
        return true;
    }

    private boolean declaresMethod(ClassNode type, String name) {
        for (MethodNode method : type.getAllDeclaredMethods()) {
            if (name.equals(method.getName())) {
                return true;
            }
        }
        ClassLoader loader = typeCheckingVisitor.getTypeCheckingContext().getSource().getClassLoader();
        return !StaticTypeCheckingSupport.findDGMMethodsByNameAndArguments(loader, type, name,
                new ClassNode[]{ClassHelper.CLOSURE_TYPE}).isEmpty();
    }

    private static @Nullable ClassNode containerProperty(ClassNode type, String name) {
        String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        for (MethodNode method : type.getAllDeclaredMethods()) {
            if (getter.equals(method.getName()) && method.getParameters().length == 0 && !method.isStatic() &&
                supertype(method.getReturnType(), NAMED_DOMAIN_OBJECT_CONTAINER) != null) {
                return method.getReturnType();
            }
        }
        return null;
    }

    /// The type of the elements of a container, which `name { }` configures. Every suite of the `testing` extension is
    /// a `JvmTestSuite`, as the JVM Test Suite plugin registers no other type, though the container declares its
    /// elements as `TestSuite`.
    private @Nullable ClassNode namedElementType(ClassNode container) {
        ClassNode declaration = supertype(container, NAMED_DOMAIN_OBJECT_CONTAINER);
        ClassNode parameterized = declaration == null ? null : GenericsUtils.findParameterizedType(declaration, container);
        GenericsType[] generics = parameterized == null ? null : parameterized.getGenericsTypes();
        ClassNode element = generics == null || generics.length != 1 ? null : typeArgument(generics[0]);
        if (element != null && "org.gradle.testing.base.TestSuite".equals(element.getName())) {
            ClassNode jvmTestSuite = classpathType("org.gradle.api.plugins.jvm.JvmTestSuite");
            if (jvmTestSuite != null && supertype(jvmTestSuite, element.getName()) != null) {
                return jvmTestSuite;
            }
        }
        return element;
    }

    /// A type argument, or the bound of a wildcard, as `JvmTestSuiteTarget` in the
    /// `ExtensiblePolymorphicDomainObjectContainer<? extends JvmTestSuiteTarget>` of a suite's `targets`.
    private static @Nullable ClassNode typeArgument(GenericsType argument) {
        if (argument.isWildcard()) {
            ClassNode[] upperBounds = argument.getUpperBounds();
            return upperBounds != null && upperBounds.length == 1 && !upperBounds[0].isGenericsPlaceHolder() ?
                    upperBounds[0] : null;
        }
        return argument.getType().isGenericsPlaceHolder() ? null : argument.getType();
    }

    /// `tasks.test { }` configures the task named `test`, which no method declares. The closure delegates to the
    /// task's type when it is one of the core plugin tasks the base script declares a block for.
    ///
    /// In a block configuring a container, Gradle treats `maven(MavenPublication) { }` as creating an element of the
    /// given type. No method declares the name, so the call stays untyped, but the closure delegates to the element.
    @Override
    public List<MethodNode> handleMissingMethod(ClassNode receiver, String name, @Nullable ArgumentListExpression argumentList,
                                                ClassNode @Nullable [] argumentTypes, @Nullable MethodCall call) {
        if (!(call instanceof MethodCallExpression) || argumentList == null) {
            return Collections.emptyList();
        }
        List<Expression> arguments = argumentList.getExpressions();
        if (!((MethodCallExpression) call).isImplicitThis()) {
            if (arguments.size() == 1 && arguments.get(0) instanceof ClosureExpression &&
                supertype(receiver, TASK_CONTAINER) != null) {
                delegateTo((ClosureExpression) arguments.get(0), coreTaskType(name));
            }
            return Collections.emptyList();
        }
        ClassNode container = arguments.isEmpty() ? null : enclosingDelegate();
        if (container == null) {
            return Collections.emptyList();
        }
        if (supertype(container, "org.gradle.api.artifacts.dsl.DependencyHandler") != null) {
            return everyEnclosingClosureHasADelegate() ? configurationMethod(container, name, arguments) : Collections.emptyList();
        }
        if (arguments.size() == 2 && arguments.get(0) instanceof ClassExpression &&
            arguments.get(1) instanceof ClosureExpression &&
            supertype(container, "org.gradle.api.PolymorphicDomainObjectContainer") != null) {
            delegateTo((ClosureExpression) arguments.get(1), arguments.get(0).getType());
        }
        return Collections.emptyList();
    }

    /// Gradle adds `optional 'g:a:v'` in a `dependencies` block to the configuration named
    /// `optional`. The method has the shape of the base script's `implementation`, so that a configuration
    /// the base script does not name is a dependency declaration all the same.
    private static List<MethodNode> configurationMethod(ClassNode dependencyHandler, String name, List<Expression> arguments) {
        boolean configured = arguments.get(arguments.size() - 1) instanceof ClosureExpression;
        for (MethodNode implementation : dependencyHandler.getMethods("implementation")) {
            Parameter[] parameters = implementation.getParameters();
            boolean takesClosure = parameters.length == 2 && "groovy.lang.Closure".equals(parameters[1].getType().getName());
            if (takesClosure == configured) {
                MethodNode method = new MethodNode(name, implementation.getModifiers(), implementation.getReturnType(),
                        parameters, implementation.getExceptions(), null);
                method.setDeclaringClass(implementation.getDeclaringClass());
                return Collections.singletonList(method);
            }
        }
        return Collections.emptyList();
    }

    /// Inside a block of a plugin the classpath lacks, such as `dependencyManagement { dependencies { } }`, the
    /// type checker resolves `dependencies` on the script, though Gradle resolves it on the plugin's extension.
    private boolean everyEnclosingClosureHasADelegate() {
        for (TypeCheckingContext.EnclosingClosure closure : typeCheckingVisitor.getTypeCheckingContext().getEnclosingClosureStack()) {
            if (closure.getClosureExpression().getNodeMetaData(StaticTypesMarker.DELEGATION_METADATA) == null) {
                return false;
            }
        }
        return true;
    }

    private @Nullable ClassNode enclosingDelegate() {
        TypeCheckingContext.EnclosingClosure closure = typeCheckingVisitor.getTypeCheckingContext().getEnclosingClosure();
        Object delegation = closure == null ? null :
                closure.getClosureExpression().getNodeMetaData(StaticTypesMarker.DELEGATION_METADATA);
        if (delegation == null || DELEGATION_METADATA_TYPE == null) {
            return null;
        }
        try {
            return (ClassNode) DELEGATION_METADATA_TYPE.invoke(delegation);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static @Nullable ClassNode supertype(ClassNode type, String name) {
        if (name.equals(type.getName())) {
            return type.redirect();
        }
        for (ClassNode supertype : type.getInterfaces()) {
            ClassNode found = supertype(supertype, name);
            if (found != null) {
                return found;
            }
        }
        return type.getSuperClass() == null ? null : supertype(type.getSuperClass(), name);
    }

    @Override
    public void onMethodSelection(Expression expression, MethodNode target) {
        if (!(expression instanceof MethodCallExpression) || target instanceof ExtensionMethodNode ||
            !(((MethodCallExpression) expression).getArguments() instanceof ArgumentListExpression)) {
            return;
        }
        MethodCallExpression call = (MethodCallExpression) expression;
        List<Expression> arguments = ((ArgumentListExpression) call.getArguments()).getExpressions();
        Parameter[] parameters = target.getParameters();
        for (int i = 0; i < arguments.size() && i < parameters.length; i++) {
            ClassNode action = arguments.get(i) instanceof ClosureExpression ? actionType(target, i) : null;
            if (action != null) {
                ClassNode delegate = actionTarget(call, target, arguments, action);
                if (delegate != null) {
                    delegateTo((ClosureExpression) arguments.get(i), delegate);
                }
            }
        }
        Expression last = arguments.isEmpty() ? null : arguments.get(arguments.size() - 1);
        if (last instanceof ClosureExpression) {
            ClassNode task = arguments.size() == 2 ? coreTaskLookedUpBy(call) :
                    arguments.size() == 1 && "configure".equals(target.getName()) &&
                    call.getObjectExpression() instanceof MethodCallExpression ?
                            coreTaskLookedUpBy((MethodCallExpression) call.getObjectExpression()) : null;
            delegateTo((ClosureExpression) last, task);
        }
    }

    /// The core plugin task that `tasks.named('test')` or `tasks.getByName('test')` looks up, whether the
    /// closure configuring it is passed to the lookup or to the `configure` of what the lookup returns.
    private @Nullable ClassNode coreTaskLookedUpBy(MethodCallExpression lookup) {
        if (lookup.isImplicitThis() || !(lookup.getArguments() instanceof ArgumentListExpression) ||
            !("named".equals(lookup.getMethodAsString()) || "getByName".equals(lookup.getMethodAsString()))) {
            return null;
        }
        List<Expression> arguments = ((ArgumentListExpression) lookup.getArguments()).getExpressions();
        if (arguments.isEmpty() || !(arguments.get(0) instanceof ConstantExpression) ||
            supertype(getType(lookup.getObjectExpression()), TASK_CONTAINER) == null) {
            return null;
        }
        return coreTaskType(arguments.get(0).getText());
    }

    /// The type of a task a core plugin adds, as `Test` for `test`, taken from the base script's block for
    /// that task so that the two agree.
    private @Nullable ClassNode coreTaskType(String name) {
        for (ClassNode type = typeCheckingVisitor.getTypeCheckingContext().getEnclosingClassNode();
             type != null; type = type.getSuperClass()) {
            for (MethodNode block : type.getDeclaredMethods(name)) {
                Parameter[] parameters = block.getParameters();
                if (parameters.length != 1) {
                    continue;
                }
                for (AnnotationNode delegatesTo : parameters[0].getAnnotations(DELEGATES_TO)) {
                    Expression typeName = delegatesTo.getMember("type");
                    ClassNode task = typeName instanceof ConstantExpression ? typeNamed(typeName.getText(), block) : null;
                    if (task != null && supertype(task, "org.gradle.api.Task") != null) {
                        return task;
                    }
                }
            }
        }
        return null;
    }

    private @Nullable ClassNode classpathType(String name) {
        CompilationUnit compilationUnit = typeCheckingVisitor.getTypeCheckingContext().getCompilationUnit();
        ClassNodeResolver.LookupResult found = compilationUnit.getClassNodeResolver().resolveName(name, compilationUnit);
        return found == null ? null : found.getClassNode();
    }

    private @Nullable ClassNode typeNamed(String name, MethodNode declaration) {
        TypeCheckingContext context = typeCheckingVisitor.getTypeCheckingContext();
        try {
            ClassNode[] types = GenericsUtils.parseClassNodesFromString(name, context.getSource(),
                    context.getCompilationUnit(), declaration, declaration);
            return types.length == 1 ? types[0] : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /// The `Action` type of a parameter. For a `Closure` parameter it comes from the overload that takes an
    /// `Action` in its place, since Gradle runs the closure with the same delegate.
    private static @Nullable ClassNode actionType(MethodNode target, int index) {
        ClassNode type = target.getParameters()[index].getType();
        if (ACTION.equals(type.getName())) {
            return type;
        }
        if (!"groovy.lang.Closure".equals(type.getName()) ||
            !target.getParameters()[index].getAnnotations(DELEGATES_TO).isEmpty()) {
            return null;
        }
        for (MethodNode overload : target.getDeclaringClass().getAllDeclaredMethods()) {
            Parameter[] parameters = overload.getParameters();
            if (overload.getName().equals(target.getName()) && parameters.length == target.getParameters().length &&
                ACTION.equals(parameters[index].getType().getName())) {
                return parameters[index].getType();
            }
        }
        return null;
    }

    private @Nullable ClassNode actionTarget(MethodCallExpression call, MethodNode target,
                                             List<Expression> arguments, ClassNode action) {
        GenericsType[] generics = action.getGenericsTypes();
        if (generics == null || generics.length != 1) {
            return null;
        }
        // Gradle declares most of these parameters as Action<? super T>. An Action<?>, as FileContentMerger.whenMerged
        // takes, names no type for the closure to delegate to.
        ClassNode type = generics[0].getLowerBound() != null ? generics[0].getLowerBound() :
                generics[0].isWildcard() ? null : generics[0].getType();
        if (type == null) {
            return null;
        }
        if (!type.isGenericsPlaceHolder()) {
            return type;
        }
        String placeholder = type.getUnresolvedName();
        ClassNode bound = classArgumentFor(placeholder, target, arguments);
        if (bound == null) {
            bound = receiverTypeArgumentFor(placeholder, call, target);
        }
        return bound == null || bound.isGenericsPlaceHolder() ? null : bound;
    }

    /// The class passed for a method type variable, as `Copy` in `register('copyDocs', Copy) { }`.
    private @Nullable ClassNode classArgumentFor(String placeholder, MethodNode target, List<Expression> arguments) {
        Parameter[] parameters = target.getParameters();
        for (int i = 0; i < arguments.size() && i < parameters.length; i++) {
            GenericsType[] generics = parameters[i].getType().getGenericsTypes();
            if ("java.lang.Class".equals(parameters[i].getType().getName()) && generics != null &&
                generics.length == 1 && placeholder.equals(generics[0].getName())) {
                Expression argument = arguments.get(i);
                if (argument instanceof ClassExpression) {
                    return argument.getType();
                }
                GenericsType[] argumentGenerics = getType(argument).getGenericsTypes();
                return argumentGenerics == null || argumentGenerics.length != 1 ? null : argumentGenerics[0].getType();
            }
        }
        return null;
    }

    /// The receiver's type argument for a type variable of the method's class, as `Copy` in
    /// `tasks.withType(Copy).configureEach { }`. Without an explicit receiver it is the enclosing closure's delegate,
    /// as the suite's targets in `targets { all { } }`.
    private @Nullable ClassNode receiverTypeArgumentFor(String placeholder, MethodCallExpression call, MethodNode target) {
        ClassNode receiver = call.isImplicitThis() ? enclosingDelegate() : getType(call.getObjectExpression());
        ClassNode declaringClass = target.getDeclaringClass();
        GenericsType[] declared = declaringClass.redirect().getGenericsTypes();
        if (receiver == null || declared == null) {
            return null;
        }
        ClassNode parameterized = GenericsUtils.findParameterizedType(declaringClass, receiver);
        GenericsType[] actual = parameterized == null ? null : parameterized.getGenericsTypes();
        if (actual == null || actual.length != declared.length) {
            return null;
        }
        for (int i = 0; i < declared.length; i++) {
            if (placeholder.equals(declared[i].getName())) {
                return typeArgument(actual[i]);
            }
        }
        return null;
    }

    /// `Task` as the base script's `task(String)` returns it, already resolved against the classpath.
    private @Nullable ClassNode scriptTaskType() {
        for (MethodNode task : typeCheckingVisitor.getTypeCheckingContext().getEnclosingClassNode().getMethods("task")) {
            if (task.getParameters().length == 1 && "java.lang.String".equals(task.getParameters()[0].getType().getName())) {
                return task.getReturnType();
            }
        }
        return null;
    }

    private static void delegateTo(ClosureExpression closure, @Nullable ClassNode delegate) {
        if (delegate != null && DELEGATION_METADATA != null) {
            try {
                closure.putNodeMetaData(StaticTypesMarker.DELEGATION_METADATA,
                        DELEGATION_METADATA.newInstance(delegate, Closure.DELEGATE_FIRST));
            } catch (ReflectiveOperationException ignored) {
                // the closure keeps the type checker's default delegate
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends AccessibleObject> @Nullable T delegationMetadata(String member) {
        try {
            Class<?> type = Class.forName("org.codehaus.groovy.transform.stc.DelegationMetadata");
            AccessibleObject accessible = "constructor".equals(member) ?
                    type.getDeclaredConstructor(ClassNode.class, int.class) : type.getDeclaredMethod(member);
            accessible.setAccessible(true);
            return (T) accessible;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }
}
