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
package org.openrewrite.gradle;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.jar.JarEntry;
import java.util.jar.JarInputStream;

/**
 * How the build plugin pins a recipe's class files and test sources, as the statement of a recipe's law records it.
 * <p>
 * The pin of a class file is the SHA-256 of the bytes {@link ProofPinWriter} writes, and those bytes depend on the
 * ASM release as well as on the class: the order of the rebuilt constant pool, and the short or long form of an
 * instruction that loads a constant from it, are ASM's choices. So the plugin makes every pin with ASM 9.9.1, which it
 * carries as {@code asm-9.9.1.jar} beside this class and loads apart from the ASM release on the build's classpath.
 */
final class ProofPin {
    static final String ASM = "org.ow2.asm:asm:9.9.1";
    static final int PARSING_OPTIONS = 0;
    static final int WRITER_FLAGS = 0;
    static final List<String> REMOVED_ATTRIBUTES = List.of("LineNumberTable", "LocalVariableTable",
            "LocalVariableTypeTable", "SourceFile", "SourceDebugExtension");

    private static final String ASM_JAR = "asm-9.9.1.jar";
    // The SHA-256 of asm-9.9.1.jar on Maven Central
    private static final String ASM_JAR_SHA256 = "6f3828a215c920059a5efa2fb55c233d6c54ec5cadca99ce1b1bdd10077c7ddd";
    private static final String WRITER = "org.openrewrite.gradle.ProofPinWriter";

    private ProofPin() {
    }

    /**
     * A new {@link ProofPinWriter}, loaded with the ASM release this plugin carries.
     */
    static UnaryOperator<byte[]> writer() {
        Map<String, byte[]> asmClasses = asmClasses();
        try {
            Class<?> writer = Class.forName(WRITER, true, new IsolatedAsm(asmClasses, ProofPin.class.getClassLoader()));
            @SuppressWarnings("unchecked")
            UnaryOperator<byte[]> instance = (UnaryOperator<byte[]>) writer.getConstructor().newInstance();
            return instance;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot load " + WRITER + " against " + ASM, e);
        }
    }

    /**
     * The SHA-256 of a text file after each CR LF pair in it is made a single LF: the pin of a test source, and the
     * digest {@code index.json} records of a statement. A checkout with {@code core.autocrlf=true}, the default of Git
     * for Windows, gives a file CRLF line endings, and neither digest should depend on how the file was checked out.
     * A CR that no LF follows is kept, as Git keeps it.
     */
    static String textSha256(byte[] source) {
        byte[] normalized = new byte[source.length];
        int length = 0;
        for (int i = 0; i < source.length; i++) {
            if (source[i] != '\r' || i + 1 == source.length || source[i + 1] != '\n') {
                normalized[length++] = source[i];
            }
        }
        return sha256(Arrays.copyOf(normalized, length));
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, byte[]> asmClasses() {
        byte[] jar;
        try (InputStream in = ProofPin.class.getResourceAsStream(ASM_JAR)) {
            if (in == null) {
                throw new IllegalStateException("The plugin carries no " + ASM_JAR);
            }
            jar = in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (!ASM_JAR_SHA256.equals(sha256(jar))) {
            throw new IllegalStateException("The plugin's " + ASM_JAR + " is not " + ASM + " as Maven Central has it");
        }
        Map<String, byte[]> classes = new HashMap<>();
        try (JarInputStream in = new JarInputStream(new ByteArrayInputStream(jar))) {
            for (JarEntry entry = in.getNextJarEntry(); entry != null; entry = in.getNextJarEntry()) {
                String name = entry.getName();
                if (name.endsWith(".class") && !name.endsWith("module-info.class")) {
                    classes.put(name.substring(0, name.length() - ".class".length()).replace('/', '.'), in.readAllBytes());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return classes;
    }

    /**
     * Defines ASM's classes and {@link ProofPinWriter}'s itself, and asks its parent for every other class, so that
     * the writer links to the ASM release this plugin carries and to no other.
     */
    private static final class IsolatedAsm extends ClassLoader {
        private final Map<String, byte[]> asmClasses;

        IsolatedAsm(Map<String, byte[]> asmClasses, ClassLoader parent) {
            super(parent);
            this.asmClasses = asmClasses;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            boolean asm = name.startsWith("org.objectweb.asm.");
            if (!asm && !name.equals(WRITER) && !name.startsWith(WRITER + "$")) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    byte[] bytes = asm ? asmClasses.get(name) : writerClass(name);
                    if (bytes == null) {
                        throw new ClassNotFoundException(name);
                    }
                    loaded = defineClass(name, bytes, 0, bytes.length);
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }

        private byte[] writerClass(String name) throws ClassNotFoundException {
            try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                if (in == null) {
                    throw new ClassNotFoundException(name);
                }
                return in.readAllBytes();
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }
    }
}
