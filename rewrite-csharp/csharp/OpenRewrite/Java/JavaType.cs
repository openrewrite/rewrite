/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
namespace OpenRewrite.Java;

/// <summary>
/// Type attribution for LST elements.
/// Matches the Java-side org.openrewrite.java.tree.JavaType hierarchy.
/// Uses classes (not records) to support mutable fields needed for
/// the shell-cache pattern when handling cyclic type references.
/// </summary>
public abstract class JavaType
{
    /// <summary>
    /// Primitive types (int, string, bool, etc.)
    /// </summary>
    public sealed class Primitive : JavaType
    {
        // Shared instances for referential deduplication across the tree.
        // The RPC layer uses AsRef + identity tracking, so reusing instances
        // avoids sending duplicate type data for every node that shares a type.
        private static readonly Primitive[] Instances = Enum.GetValues<PrimitiveKind>()
            .Select(k => new Primitive(k))
            .ToArray();

        public static Primitive Of(PrimitiveKind kind) => Instances[(int)kind];

        public PrimitiveKind Kind { get; }

        public Primitive(PrimitiveKind kind)
        {
            Kind = kind;
        }

        public string Keyword => Kind switch
        {
            PrimitiveKind.Boolean => "boolean",
            PrimitiveKind.Byte => "byte",
            PrimitiveKind.Char => "char",
            PrimitiveKind.Double => "double",
            PrimitiveKind.Float => "float",
            PrimitiveKind.Int => "int",
            PrimitiveKind.Long => "long",
            PrimitiveKind.Short => "short",
            PrimitiveKind.Void => "void",
            PrimitiveKind.String => "String",
            PrimitiveKind.Null => "null",
            PrimitiveKind.None => "",
            _ => throw new ArgumentException($"Unknown primitive kind: {Kind}")
        };
    }

    /// <summary>
    /// Abstract base for fully-qualified types (Class, Parameterized, Annotation, Unknown).
    /// Matches Java's JavaType.FullyQualified.
    /// </summary>
    public abstract class FullyQualified : JavaType
    {
        public enum FullyQualifiedKind
        {
            Class,
            Enum,
            Interface,
            Annotation,
            Record,
            Value
        }
    }

    /// <summary>
    /// A class, interface, enum, record, or other named type.
    /// Matches Java's JavaType.Class. Mutable fields for shell-cache pattern.
    /// </summary>
    public class Class : FullyQualified
    {
        public long FlagsBitMap { get; set; }
        public FullyQualifiedKind ClassKind { get; set; }
        public string FullyQualifiedName { get; set; } = "";
        public IList<JavaType>? TypeParameters { get; set; }
        public FullyQualified? Supertype { get; set; }
        public FullyQualified? OwningClass { get; set; }
        public IList<FullyQualified>? Annotations { get; set; }
        public IList<FullyQualified>? Interfaces { get; set; }
        public IList<Variable>? Members { get; set; }
        public IList<Method>? Methods { get; set; }

        /// <summary>
        /// Set only when the package declares annotations, such as JSpecify's @NullMarked.
        /// </summary>
        public Package? Package { get; set; }

        public Class() { }

        public Class(long flagsBitMap, FullyQualifiedKind classKind, string fullyQualifiedName,
            IList<JavaType>? typeParameters, FullyQualified? supertype, FullyQualified? owningClass,
            IList<FullyQualified>? annotations, IList<FullyQualified>? interfaces,
            IList<Variable>? members, IList<Method>? methods)
        {
            FlagsBitMap = flagsBitMap;
            ClassKind = classKind;
            FullyQualifiedName = fullyQualifiedName;
            TypeParameters = typeParameters;
            Supertype = supertype;
            OwningClass = owningClass;
            Annotations = annotations;
            Interfaces = interfaces;
            Members = members;
            Methods = methods;
        }

        public Class UnsafeSet(long flags, FullyQualifiedKind kind, string fqn,
            IList<JavaType>? typeParameters, FullyQualified? supertype, FullyQualified? owningClass,
            IList<FullyQualified>? annotations, IList<FullyQualified>? interfaces,
            IList<Variable>? members, IList<Method>? methods)
        {
            FlagsBitMap = flags;
            ClassKind = kind;
            FullyQualifiedName = fqn;
            TypeParameters = typeParameters;
            Supertype = supertype;
            OwningClass = owningClass;
            Annotations = annotations;
            Interfaces = interfaces;
            Members = members;
            Methods = methods;
            return this;
        }
    }

    /// <summary>
    /// A lightweight class type that only carries the fully qualified name, kind, flags,
    /// and owning class. All other fields (type parameters, supertype, annotations,
    /// interfaces, members, methods) are discarded.
    /// Matches Java's JavaType.ShallowClass.
    /// </summary>
    public class ShallowClass : Class
    {
        public ShallowClass() { }

        public ShallowClass(long flagsBitMap, FullyQualifiedKind classKind, string fullyQualifiedName,
            FullyQualified? owningClass)
            : base(flagsBitMap, classKind, fullyQualifiedName, null, null, owningClass, null, null, null, null)
        {
        }

        public static ShallowClass Build(string fullyQualifiedName)
        {
            ShallowClass? owningClass = null;

            int firstClassNameIndex = 0;
            int lastDelimiter = 0;
            char prev = ' ';
            for (int i = 0; i < fullyQualifiedName.Length; i++)
            {
                char c = fullyQualifiedName[i];
                if (firstClassNameIndex == 0 && (prev == '.' || prev == '$') && char.IsUpper(c))
                {
                    firstClassNameIndex = i;
                }
                else if (c == '.' || c == '$')
                {
                    lastDelimiter = i;
                }
                prev = c;
            }

            if (lastDelimiter > firstClassNameIndex)
            {
                owningClass = Build(fullyQualifiedName[..lastDelimiter]);
            }

            return new ShallowClass(1, FullyQualifiedKind.Class, fullyQualifiedName, owningClass);
        }
    }

    /// <summary>
    /// A generic type instantiation (e.g., List&lt;int&gt;).
    /// </summary>
    public class Parameterized : FullyQualified
    {
        public FullyQualified? Type { get; set; }
        public IList<JavaType>? TypeParameters { get; set; }

        public Parameterized() { }

        public Parameterized(FullyQualified? type, IList<JavaType>? typeParameters)
        {
            Type = type;
            TypeParameters = typeParameters;
        }

        public Parameterized UnsafeSet(FullyQualified? type, IList<JavaType>? typeParameters)
        {
            Type = type;
            TypeParameters = typeParameters;
            return this;
        }
    }

    /// <summary>
    /// A type variable used in generics (e.g., T in List&lt;T&gt;).
    /// </summary>
    public class GenericTypeVariable : JavaType
    {
        public enum VarianceKind
        {
            Invariant,
            Covariant,
            Contravariant
        }

        public string Name { get; set; } = "";
        public VarianceKind Variance { get; set; }
        public IList<JavaType>? Bounds { get; set; }

        public GenericTypeVariable() { }

        public GenericTypeVariable(string name, VarianceKind variance, IList<JavaType>? bounds)
        {
            Name = name;
            Variance = variance;
            Bounds = bounds;
        }

        public GenericTypeVariable UnsafeSet(string name, VarianceKind variance, IList<JavaType>? bounds)
        {
            Name = name;
            Variance = variance;
            Bounds = bounds;
            return this;
        }
    }

    /// <summary>
    /// An array type.
    /// </summary>
    public class Array : JavaType
    {
        public JavaType? ElemType { get; set; }
        public IList<FullyQualified>? Annotations { get; set; }

        public Array() { }

        public Array(JavaType? elemType, IList<FullyQualified>? annotations)
        {
            ElemType = elemType;
            Annotations = annotations;
        }

        public Array UnsafeSet(JavaType? elemType, IList<FullyQualified>? annotations)
        {
            ElemType = elemType;
            Annotations = annotations;
            return this;
        }
    }

    /// <summary>
    /// A method type with declaring type, return type, parameter types, etc.
    /// </summary>
    public class Method : JavaType
    {
        public long FlagsBitMap { get; set; }
        public FullyQualified? DeclaringType { get; set; }
        public string Name { get; set; } = "";
        public JavaType? ReturnType { get; set; }
        public IList<string>? ParameterNames { get; set; }
        public IList<JavaType>? ParameterTypes { get; set; }
        public IList<JavaType>? ThrownExceptions { get; set; }
        public IList<FullyQualified>? Annotations { get; set; }
        public IList<string>? DefaultValue { get; set; }
        public IList<string>? DeclaredFormalTypeNames { get; set; }

        public Method() { }

        public Method(FullyQualified? declaringType, string name, long flagsBitMap,
            JavaType? returnType, IList<string>? parameterNames,
            IList<JavaType>? parameterTypes, IList<JavaType>? thrownExceptions,
            IList<FullyQualified>? annotations, IList<string>? defaultValue,
            IList<string>? declaredFormalTypeNames)
        {
            DeclaringType = declaringType;
            Name = name;
            FlagsBitMap = flagsBitMap;
            ReturnType = returnType;
            ParameterNames = parameterNames;
            ParameterTypes = parameterTypes;
            ThrownExceptions = thrownExceptions;
            Annotations = annotations;
            DefaultValue = defaultValue;
            DeclaredFormalTypeNames = declaredFormalTypeNames;
        }

        public Method WithDeclaringType(FullyQualified? declaringType) =>
            ReferenceEquals(declaringType, DeclaringType) ? this : new Method(declaringType, Name, FlagsBitMap, ReturnType, ParameterNames, ParameterTypes, ThrownExceptions, Annotations, DefaultValue, DeclaredFormalTypeNames);

        public Method WithName(string name) =>
            name == Name ? this : new Method(DeclaringType, name, FlagsBitMap, ReturnType, ParameterNames, ParameterTypes, ThrownExceptions, Annotations, DefaultValue, DeclaredFormalTypeNames);

        public Method WithReturnType(JavaType? returnType) =>
            ReferenceEquals(returnType, ReturnType) ? this : new Method(DeclaringType, Name, FlagsBitMap, returnType, ParameterNames, ParameterTypes, ThrownExceptions, Annotations, DefaultValue, DeclaredFormalTypeNames);

        public Method WithParameterNames(IList<string>? parameterNames) =>
            ReferenceEquals(parameterNames, ParameterNames) ? this : new Method(DeclaringType, Name, FlagsBitMap, ReturnType, parameterNames, ParameterTypes, ThrownExceptions, Annotations, DefaultValue, DeclaredFormalTypeNames);

        public Method WithParameterTypes(IList<JavaType>? parameterTypes) =>
            ReferenceEquals(parameterTypes, ParameterTypes) ? this : new Method(DeclaringType, Name, FlagsBitMap, ReturnType, ParameterNames, parameterTypes, ThrownExceptions, Annotations, DefaultValue, DeclaredFormalTypeNames);

        public Method UnsafeSet(string name, long flagsBitMap, FullyQualified? declaringType,
            JavaType? returnType, IList<string>? parameterNames,
            IList<JavaType>? parameterTypes, IList<JavaType>? thrownExceptions,
            IList<FullyQualified>? annotations, IList<string>? defaultValue,
            IList<string>? declaredFormalTypeNames)
        {
            Name = name;
            FlagsBitMap = flagsBitMap;
            DeclaringType = declaringType;
            ReturnType = returnType;
            ParameterNames = parameterNames;
            ParameterTypes = parameterTypes;
            ThrownExceptions = thrownExceptions;
            Annotations = annotations;
            DefaultValue = defaultValue;
            DeclaredFormalTypeNames = declaredFormalTypeNames;
            return this;
        }
    }

    /// <summary>
    /// A field, parameter, local variable, or property type.
    /// </summary>
    public class Variable : JavaType
    {
        public long FlagsBitMap { get; set; }
        public string Name { get; set; } = "";
        public JavaType? Owner { get; set; }
        public JavaType? Type { get; set; }
        public IList<FullyQualified>? Annotations { get; set; }

        public Variable() { }

        public Variable(string name, JavaType? owner, JavaType? type, IList<FullyQualified>? annotations)
        {
            Name = name;
            Owner = owner;
            Type = type;
            Annotations = annotations;
        }

        public Variable WithName(string name) =>
            name == Name ? this : new Variable(name, Owner, Type, Annotations) { FlagsBitMap = FlagsBitMap };

        public Variable WithOwner(JavaType? owner) =>
            ReferenceEquals(owner, Owner) ? this : new Variable(Name, owner, Type, Annotations) { FlagsBitMap = FlagsBitMap };

        public Variable WithType(JavaType? type) =>
            ReferenceEquals(type, Type) ? this : new Variable(Name, Owner, type, Annotations) { FlagsBitMap = FlagsBitMap };

        public Variable UnsafeSet(string name, JavaType? owner, JavaType? type,
            IList<FullyQualified>? annotations)
        {
            Name = name;
            Owner = owner;
            Type = type;
            Annotations = annotations;
            return this;
        }
    }

    /// <summary>
    /// An annotation type reference.
    /// </summary>
    public class Annotation : FullyQualified
    {
        public FullyQualified? AnnotationType { get; set; }
        public IList<ElementValue>? Values { get; set; }

        public Annotation() { }

        public Annotation(FullyQualified? type)
        {
            AnnotationType = type;
        }

        public Annotation(FullyQualified? type, IList<ElementValue>? values)
        {
            AnnotationType = type;
            Values = values;
        }

        public Annotation UnsafeSet(FullyQualified? type, IList<ElementValue>? values)
        {
            AnnotationType = type;
            Values = values;
            return this;
        }

        /// <summary>
        /// An annotation element value (one of <see cref="SingleElementValue"/> or
        /// <see cref="ArrayElementValue"/>).
        /// </summary>
        public abstract class ElementValue
        {
            public JavaType? Element { get; set; }
        }

        public class SingleElementValue : ElementValue
        {
            /// <summary>
            /// String, bool, sbyte, short, int, long, float, double, or char value.
            /// Class literals and enum constants flow through <see cref="ReferenceValue"/>.
            /// </summary>
            public object? ConstantValue { get; set; }

            public JavaType? ReferenceValue { get; set; }

            public SingleElementValue() { }

            public SingleElementValue(JavaType? element, object? constantValue, JavaType? referenceValue)
            {
                Element = element;
                ConstantValue = constantValue;
                ReferenceValue = referenceValue;
            }
        }

        public class ArrayElementValue : ElementValue
        {
            public IList<object?>? ConstantValues { get; set; }
            public IList<JavaType>? ReferenceValues { get; set; }

            public ArrayElementValue() { }

            public ArrayElementValue(JavaType? element, IList<object?>? constantValues, IList<JavaType>? referenceValues)
            {
                Element = element;
                ConstantValues = constantValues;
                ReferenceValues = referenceValues;
            }
        }
    }

    /// <summary>
    /// A package and the annotations its package-info declares.
    /// Matches Java's JavaType.Package.
    /// </summary>
    public class Package : JavaType
    {
        public string FullyQualifiedName { get; set; } = "";
        public IList<FullyQualified>? Annotations { get; set; }

        public Package() { }

        public Package(string fullyQualifiedName, IList<FullyQualified>? annotations)
        {
            FullyQualifiedName = fullyQualifiedName;
            Annotations = annotations;
        }
    }

    /// <summary>
    /// A multi-catch type (e.g., catch (IOException | SQLException e)).
    /// </summary>
    public class MultiCatch : JavaType
    {
        public IList<JavaType>? ThrowableTypes { get; set; }

        public MultiCatch() { }

        public MultiCatch(IList<JavaType>? throwableTypes)
        {
            ThrowableTypes = throwableTypes;
        }
    }

    /// <summary>
    /// An intersection type (e.g., T extends A &amp; B).
    /// </summary>
    public class Intersection : JavaType
    {
        public IList<JavaType>? Bounds { get; set; }

        public Intersection() { }

        public Intersection(IList<JavaType>? bounds)
        {
            Bounds = bounds;
        }
    }

    /// <summary>
    /// Represents an unresolvable type. Singleton via Instance.
    /// </summary>
    public class Unknown : FullyQualified
    {
        public static readonly Unknown Instance = new();

        private Unknown() { }
    }

    public enum PrimitiveKind
    {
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
        Null,
        None
    }
}
