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
package org.openrewrite.config;

import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.DeserializationConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyName;
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Option;
import org.openrewrite.Recipe;
import org.openrewrite.Validated;
import org.openrewrite.internal.ObjectMappers;
import org.openrewrite.internal.RecipeLoader;
import org.openrewrite.rpc.RpcRecipe;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Parameter;
import java.util.*;

import static java.util.Collections.emptySet;
import static org.openrewrite.Validated.invalid;

/**
 * How a declarative recipe's options reach a recipe it names, and how their names are checked.
 */
final class RecipeOptions {
    private RecipeOptions() {
    }

    /**
     * Configure a recipe that was found by name with the options a declarative recipe gives it.
     *
     * @param found   the recipe as a resource loader lists it, with no options applied
     * @param options the options to apply
     * @return a recipe with the options applied, or {@code found} itself when there are none to apply or it is a
     * declarative recipe, which takes none (option name validation then reports each one)
     * @throws IllegalArgumentException when the recipe was prepared by a resource loader that does not
     *                                  apply options itself, such as one of a remote peer
     */
    static @Nullable Recipe configure(@Nullable Recipe found, Map<String, Object> options) {
        if (found == null || options.isEmpty() || found instanceof DeclarativeRecipe) {
            return found;
        }
        if (found instanceof RpcRecipe) {
            throw new IllegalArgumentException("Recipe " + found.getName() +
                                               " was found, but the resource loader that holds it cannot apply options to it");
        }
        return new RecipeLoader(found.getClass().getClassLoader()).load(found.getClass(), options);
    }

    /**
     * @return an invalid result for each option that the recipe does not take, or {@link Validated#none()}
     * when all are known or the recipe accepts any option
     */
    static Validated<Object> validateNames(String recipeName, Recipe recipe, Map<String, Object> options,
                                           @Nullable ObjectMapper mapper) {
        Set<String> optionNames = emptySet();
        Set<String> ignoredNames = emptySet();
        if (recipe instanceof RpcRecipe) {
            // A remote peer describes the options it takes. One that describes none may simply not
            // say, so its options are checked by the peer alone.
            List<OptionDescriptor> described = recipe.getDescriptor().getOptions();
            if (described.isEmpty()) {
                return Validated.none();
            }
            optionNames = new LinkedHashSet<>();
            for (OptionDescriptor option : described) {
                optionNames.add(option.getName());
            }
        } else if (!(recipe instanceof DeclarativeRecipe)) {
            try {
                ObjectMapper m = mapper == null ? ObjectMappers.propertyBasedMapper(recipe.getClass().getClassLoader()) : mapper;
                DeserializationConfig config = m.getDeserializationConfig();
                BeanDescription description = config.introspect(m.constructType(recipe.getClass()));
                if (config.getDefaultPropertyIgnorals(recipe.getClass(), description.getClassInfo()).getIgnoreUnknown() ||
                    description.findAnySetterAccessor() != null) {
                    return Validated.none();
                }
                optionNames = optionNames(recipe.getClass(), description);
                ignoredNames = description.getIgnoredPropertyNames();
            } catch (RuntimeException | LinkageError e) {
                // Introspection resolves member signatures that construction never touched, so failing
                // here must not invalidate a recipe that loaded fine
                return Validated.none();
            }
        }
        Validated<Object> validated = Validated.none();
        for (Map.Entry<String, Object> option : options.entrySet()) {
            if (!optionNames.contains(option.getKey()) && !ignoredNames.contains(option.getKey())) {
                validated = validated.and(invalid(
                        recipeName + "." + option.getKey(),
                        option.getValue(),
                        optionNames.isEmpty() ?
                                "is not an option of this recipe, which takes no options" :
                                "is not an option of this recipe; valid options are: " + String.join(", ", optionNames)));
            }
        }
        return validated;
    }

    private static Set<String> optionNames(Class<?> recipeClass, BeanDescription description) {
        Set<String> names = new LinkedHashSet<>();
        for (Constructor<?> constructor : recipeClass.getConstructors()) {
            for (Parameter parameter : constructor.getParameters()) {
                if (parameter.isNamePresent()) {
                    names.add(parameter.getName());
                }
            }
        }
        for (Class<?> c = recipeClass; c != null && c != Recipe.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (field.isAnnotationPresent(Option.class)) {
                    names.add(field.getName());
                }
            }
        }
        for (BeanPropertyDefinition property : description.findProperties()) {
            if (property.couldDeserialize() && property.getPrimaryMember().getDeclaringClass() != Recipe.class) {
                names.add(property.getName());
                for (PropertyName alias : property.findAliases()) {
                    names.add(alias.getSimpleName());
                }
            }
        }
        return names;
    }
}
