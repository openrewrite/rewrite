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
package org.openrewrite.maven.internal;

import org.jspecify.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URL;
import java.util.Collections;
import java.util.Enumeration;

/**
 * Loads Maven Resolver, Maven's model builder and rewrite-maven's code that uses them apart from the rest of
 * rewrite-maven. The Maven jars are bundled as resources under {@link #BUNDLE} rather than as classes, because a host
 * may have its own versions: Maven exports its resolver and model classes to every plugin, ahead of the plugin's own
 * jars, and drops them from plugin dependencies. Any other class comes from the parent, so rewrite's types are shared.
 */
public class MavenResolverClassLoader extends ClassLoader {
    static final String BUNDLE = "META-INF/rewrite/maven-resolver/";

    // rewrite-maven's own code that uses Maven types, defined here from the parent's class files
    private static final String RESOLVER_PACKAGE = "org.openrewrite.maven.internal.resolution.";
    private static final String IMPLEMENTATION = RESOLVER_PACKAGE + "DefaultMavenResolution";

    // Never taken from the parent, where a host's versions would mix with the bundled ones
    private static final String[] MAVEN_PACKAGES = {"org.eclipse.aether.", "org.apache.maven.", "org.codehaus.plexus."};

    private static volatile @Nullable MavenResolution resolution;

    static {
        registerAsParallelCapable();
    }

    public MavenResolverClassLoader(ClassLoader parent) {
        super(parent);
    }

    static MavenResolution resolution() {
        MavenResolution r = resolution;
        if (r == null) {
            synchronized (MavenResolverClassLoader.class) {
                r = resolution;
                if (r == null) {
                    r = load(MavenResolverClassLoader.class.getClassLoader());
                    resolution = r;
                }
            }
        }
        return r;
    }

    /**
     * A {@link MavenResolution} whose Maven classes come from the bundle in {@code parent}'s resources.
     */
    public static MavenResolution load(ClassLoader parent) {
        try {
            return (MavenResolution) new MavenResolverClassLoader(parent).loadClass(IMPLEMENTATION)
                    .getConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Unable to load Maven resolution", e);
        }
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (name.startsWith("java.")) {
            return getParent().loadClass(name);
        }
        synchronized (getClassLoadingLock(name)) {
            Class<?> c = findLoadedClass(name);
            if (c == null) {
                URL classFile = name.startsWith(RESOLVER_PACKAGE) ?
                        getParent().getResource(classFile(name)) :
                        getParent().getResource(BUNDLE + classFile(name));
                if (classFile != null) {
                    c = define(name, classFile);
                } else if (isMaven(name) || name.startsWith(RESOLVER_PACKAGE)) {
                    throw new ClassNotFoundException(name);
                } else {
                    return getParent().loadClass(name);
                }
            }
            if (resolve) {
                resolveClass(c);
            }
            return c;
        }
    }

    @Override
    public @Nullable URL getResource(String name) {
        URL bundled = getParent().getResource(BUNDLE + name);
        return bundled != null ? bundled : getParent().getResource(name);
    }

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        URL bundled = getParent().getResource(BUNDLE + name);
        return bundled != null ? Collections.enumeration(Collections.singletonList(bundled)) : getParent().getResources(name);
    }

    private Class<?> define(String name, URL classFile) {
        byte[] bytes = read(classFile);
        int lastDot = name.lastIndexOf('.');
        if (lastDot > 0) {
            String packageName = name.substring(0, lastDot);
            //noinspection deprecation
            if (getPackage(packageName) == null) {
                try {
                    definePackage(packageName, null, null, null, null, null, null, null);
                } catch (IllegalArgumentException ignored) {
                    // defined concurrently
                }
            }
        }
        return defineClass(name, bytes, 0, bytes.length);
    }

    private static boolean isMaven(String name) {
        for (String mavenPackage : MAVEN_PACKAGES) {
            if (name.startsWith(mavenPackage)) {
                return true;
            }
        }
        return false;
    }

    private static String classFile(String name) {
        return name.replace('.', '/') + ".class";
    }

    private static byte[] read(URL url) {
        try (InputStream in = url.openStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
