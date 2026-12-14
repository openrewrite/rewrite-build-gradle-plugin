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

import com.fasterxml.jackson.databind.JsonNode;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.IgnoreEmptyDirectories;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.SkipWhenEmpty;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Fails the build when a recipe's compiled code or tests no longer match the law shipped with it.
 * <p>
 * {@code META-INF/rewrite/proofs/} holds, for each recipe, the law its edits are instances of with the recipe's evidence
 * for it: an unsigned in-toto statement {@code <recipe>.intoto.json}, listed with its SHA-256 by {@code index.json} (see
 * {@link RecipeLaws}). The task checks that the index and the statements have that shape, and that the directory holds
 * nothing else.
 * <p>
 * Each statement pins the recipe it is about at {@code predicate.evidence.pins.plugin}. The pin lists the class files
 * of the recipe and its visitors, each with the SHA-256 that {@link ProofPinWriter} gives it, and the recipe's test
 * sources, each with the SHA-256 of the file with its CRLF line endings made LF (see
 * {@link ProofPin#textSha256(byte[])}). The pin also records how it was made: the ASM release, the parsing options of
 * {@code ClassReader}, the flags of {@code ClassWriter} and the attributes removed. This task reads the class files from
 * the recipe JAR the build makes, and the test sources from the project directory, and fails when any of them differs
 * from its pin, or when the pin was made another way than this plugin makes it. An edit to comments or formatting
 * changes no pin, since the attributes that record source lines and names are removed before a class is pinned.
 * <p>
 * An {@code index.json} with a {@code format} field is of an earlier shape of recipe proofs. The task reads nothing more
 * of it, and fails: the files must be regenerated.
 * <p>
 * The task has no outputs, so it runs at every build of a module with laws: hashing a few files takes milliseconds, and
 * the test sources are named only in the statements it reads. Without a {@code META-INF/rewrite/proofs/} directory the
 * task is {@code NO-SOURCE}. Nothing is signed at a module's own build: Moderne signs the statements when the module is
 * released, and {@link RecipeProofsVerifyReleasesTask} checks the signatures of released recipe JARs.
 */
@DisableCachingByDefault(because = "Hashes a few files, and the test sources it reads are named only in the statements")
public abstract class RecipeProofsValidateTask extends DefaultTask {
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    /**
     * The directory of the statements and their {@code index.json}.
     * Defaults to src/main/resources/META-INF/rewrite/proofs
     * <br/>
     * A missing or empty directory makes the task {@code NO-SOURCE} through {@link SkipWhenEmpty}.
     */
    @InputFiles
    @SkipWhenEmpty
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract DirectoryProperty getProofsDirectory();

    /**
     * The recipe JAR the build makes, whose class files are compared with the pins.
     */
    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getRecipeJar();

    /**
     * The directory that the paths of pinned test sources are relative to.
     */
    @Internal
    public abstract DirectoryProperty getProjectDirectory();

    @Override
    public String getDescription() {
        return "Validates that the recipe laws under META-INF/rewrite/proofs match the recipes' classes and tests";
    }

    @Override
    public String getGroup() {
        return "OpenRewrite";
    }

    @TaskAction
    void validate() throws IOException {
        Path proofs = getProofsDirectory().get().getAsFile().toPath();
        Path projectDirectory = getProjectDirectory().get().getAsFile().toPath();
        List<String> problems = new ArrayList<>();

        List<Pin> pins = readLaws(proofs, projectDirectory, problems);
        if (!pins.isEmpty()) {
            UnaryOperator<byte[]> writer = ProofPin.writer();
            try (ZipFile jar = new ZipFile(getRecipeJar().get().getAsFile())) {
                for (Pin pin : pins) {
                    checkPins(pin, jar, writer, projectDirectory, problems);
                }
            }
        }

        if (!problems.isEmpty()) {
            throw new GradleException(String.join("\n\n", problems) + "\n\nMaintainers at Moderne regenerate " +
                                      "recipe proof conclusions: say on the pull request that this check failed, " +
                                      "and one of them will push the regenerated files to it.");
        }
        getLogger().info("{} recipe law(s) match their recipes' classes and tests", pins.size());
    }

    /**
     * Each law's pin, in the order of its statement's file name, once the directory, its index and each statement are
     * found to be what {@link RecipeLaws} requires.
     */
    private static List<Pin> readLaws(Path proofs, Path projectDirectory, List<String> problems) throws IOException {
        List<Pin> pins = new ArrayList<>();
        Path index = proofs.resolve(RecipeLaws.INDEX);
        String display = display(projectDirectory, index);
        if (!Files.isRegularFile(index)) {
            problems.add(display + " is missing. It lists every statement beside it, and must be regenerated with them.");
            return pins;
        }
        RecipeLaws read = RecipeLaws.read(proofs);
        if (read.earlierShape()) {
            problems.add(display + " has a format field, as the recipe proofs of earlier releases do. This plugin " +
                         "reads only recipe laws: an index.json without a format that lists, for each recipe, an " +
                         "in-toto statement <recipe>" + RecipeLaws.STATEMENT + " of the predicate type " +
                         RecipeLaws.PREDICATE_TYPE + ". The files in " + display(projectDirectory, proofs) +
                         " must be regenerated.");
            return pins;
        }
        if (!read.indexProblems().isEmpty()) {
            problems.add(display + " does not match the files beside it:\n  - " +
                         String.join("\n  - ", read.indexProblems()) + "\nThe files must be regenerated together.");
        }
        for (RecipeLaws.Law law : read.laws()) {
            String file = display(projectDirectory, law.statement());
            if (!law.problems().isEmpty()) {
                problems.add(file + " " + String.join("; ", law.problems()) + ".");
                continue;
            }
            try {
                pins.add(Pin.parse(law.statement(), law.recipe(), law.pin()));
            } catch (Malformed e) {
                problems.add(file + " " + e.getMessage() + ".");
            }
        }
        pins.sort(Comparator.comparing(pin -> pin.file().getFileName().toString()));
        return pins;
    }

    private static void checkPins(Pin pin, ZipFile jar, UnaryOperator<byte[]> writer, Path projectDirectory,
                                  List<String> problems) throws IOException {
        String display = display(projectDirectory, pin.file());
        if (!pin.madeAsThisPluginPins()) {
            problems.add(display + " pins " + pin.recipe() + " with " + pin.madeWith() + ", but this plugin pins " +
                         "with " + Pin.describe(ProofPin.ASM, ProofPin.PARSING_OPTIONS, ProofPin.WRITER_FLAGS,
                    ProofPin.REMOVED_ATTRIBUTES) + ". The statement of the law and its evidence must be regenerated.");
            return;
        }

        List<String> changes = new ArrayList<>();
        for (Pinned pinned : pin.classes()) {
            String change = classChange(pinned, jar, writer);
            if (change != null) {
                changes.add(change);
            }
        }
        for (Pinned pinned : pin.tests()) {
            String change = testChange(pinned, projectDirectory);
            if (change != null) {
                changes.add(change);
            }
        }
        if (!changes.isEmpty()) {
            problems.add("The proof conclusion of " + pin.recipe() + " no longer matches the recipe:\n  - " +
                         String.join("\n  - ", changes) + "\nThe statement of the law and its evidence in " + display +
                         " must be regenerated.");
        }
    }

    private static @Nullable String classChange(Pinned pinned, ZipFile jar, UnaryOperator<byte[]> writer) throws IOException {
        ZipEntry entry = jar.getEntry(pinned.path());
        if (entry == null || entry.isDirectory()) {
            return pinned.path() + " is not in the recipe JAR";
        }
        byte[] classFile;
        try (InputStream in = jar.getInputStream(entry)) {
            classFile = in.readAllBytes();
        }
        String pin;
        try {
            pin = ProofPin.sha256(writer.apply(classFile));
        } catch (RuntimeException e) {
            return pinned.path() + " cannot be pinned with " + ProofPin.ASM + ": " + e.getMessage();
        }
        return pin.equals(pinned.sha256()) ? null :
                pinned.path() + " changed: its pin was " + pinned.sha256() + " and is now " + pin;
    }

    private static @Nullable String testChange(Pinned pinned, Path projectDirectory) throws IOException {
        Path file = projectDirectory.resolve(pinned.path());
        if (!Files.isRegularFile(file)) {
            return pinned.path() + " does not exist";
        }
        String sha256 = ProofPin.textSha256(Files.readAllBytes(file));
        return sha256.equals(pinned.sha256()) ? null :
                pinned.path() + " changed: its SHA-256 was " + pinned.sha256() + " and is now " + sha256;
    }

    private static String display(Path projectDirectory, Path file) {
        return file.startsWith(projectDirectory) ? projectDirectory.relativize(file).toString() : file.toString();
    }

    /**
     * The plugin's pin a law's statement carries at {@value RecipeLaws#PIN_PATH}.
     */
    private record Pin(Path file, String recipe, String asm, int parsingOptions, int writerFlags,
                       List<String> removedAttributes, List<Pinned> classes, List<Pinned> tests) {

        static Pin parse(Path file, String recipe, JsonNode pin) throws Malformed {
            String pinPath = RecipeLaws.PIN_PATH;
            if (!pin.isObject()) {
                throw new Malformed("has no object at " + pinPath);
            }
            for (String field : List.of("asm", "parsingOptions", "writerFlags", "removedAttributes")) {
                if (pin.get(field) == null) {
                    throw new Malformed("does not record how its pin was made: " + pinPath + " has no " + field);
                }
            }
            List<String> removed = new ArrayList<>();
            int i = 0;
            for (JsonNode attribute : Json.array(pin, pinPath, "removedAttributes")) {
                if (!attribute.isTextual()) {
                    throw new Malformed("has something other than an attribute name at " + pinPath +
                                        ".removedAttributes[" + i + "]");
                }
                removed.add(attribute.asText());
                i++;
            }

            List<Pinned> classes = Pinned.list(pin, pinPath, "classes", "class");
            for (Pinned pinned : classes) {
                if (!pinned.path().endsWith(".class")) {
                    throw new Malformed("pins " + pinned.path() + ", which is not a class file");
                }
            }
            List<Pinned> tests = Pinned.list(pin, pinPath, "tests", "path");
            for (Pinned pinned : tests) {
                if (!isRelative(pinned.path())) {
                    throw new Malformed("pins the test source " + pinned.path() + ", which is not a normalized " +
                                        "path relative to the project directory");
                }
            }

            return new Pin(file, recipe, Json.text(pin, pinPath, "asm"), Json.integer(pin, pinPath, "parsingOptions"),
                    Json.integer(pin, pinPath, "writerFlags"), removed, classes, tests);
        }

        private static boolean isRelative(String path) {
            try {
                Path test = Path.of(path);
                return !test.isAbsolute() && test.normalize().equals(test) && !test.startsWith("..") &&
                       !path.isEmpty();
            } catch (InvalidPathException e) {
                return false;
            }
        }

        boolean madeAsThisPluginPins() {
            return ProofPin.ASM.equals(asm) &&
                   parsingOptions == ProofPin.PARSING_OPTIONS &&
                   writerFlags == ProofPin.WRITER_FLAGS &&
                   removedAttributes.size() == ProofPin.REMOVED_ATTRIBUTES.size() &&
                   Set.copyOf(removedAttributes).equals(Set.copyOf(ProofPin.REMOVED_ATTRIBUTES));
        }

        String madeWith() {
            return describe(asm, parsingOptions, writerFlags, removedAttributes);
        }

        static String describe(String asm, int parsingOptions, int writerFlags, List<String> removedAttributes) {
            return asm + ", ClassReader parsing options " + parsingOptions + " and ClassWriter flags " +
                   writerFlags + ", removing " + (removedAttributes.isEmpty() ? "no attributes" :
                    String.join(", ", removedAttributes));
        }
    }

    /**
     * A pinned class file, by its path in the recipe JAR, or a pinned test source, by its path in the project.
     */
    private record Pinned(String path, String sha256) {

        static List<Pinned> list(JsonNode pin, String pinPath, String field, String pathField) throws Malformed {
            List<Pinned> pinned = new ArrayList<>();
            Set<String> paths = new HashSet<>();
            int i = 0;
            for (JsonNode entry : Json.array(pin, pinPath, field)) {
                String entryPath = pinPath + "." + field + "[" + i++ + "]";
                String path = Json.text(entry, entryPath, pathField);
                if (!paths.add(path)) {
                    throw new Malformed("pins " + path + " twice");
                }
                pinned.add(new Pinned(path, Json.sha256(entry, entryPath, "sha256")));
            }
            if (pinned.isEmpty()) {
                throw new Malformed("pins no " + ("classes".equals(field) ? "class" : "test source") + " at " +
                                    pinPath + "." + field);
            }
            return pinned;
        }
    }

    /**
     * Reads the fields of a pin, refusing what it does not expect.
     */
    private static final class Json {
        static JsonNode array(JsonNode parent, String parentPath, String field) throws Malformed {
            JsonNode node = parent.get(field);
            if (node == null || !node.isArray()) {
                throw new Malformed("has no array at " + path(parentPath, field));
            }
            return node;
        }

        static String text(JsonNode parent, String parentPath, String field) throws Malformed {
            JsonNode node = parent.get(field);
            if (node == null || !node.isTextual()) {
                throw new Malformed("has no text at " + path(parentPath, field));
            }
            return node.asText();
        }

        static int integer(JsonNode parent, String parentPath, String field) throws Malformed {
            JsonNode node = parent.get(field);
            if (node == null || !node.isInt()) {
                throw new Malformed("has no integer at " + path(parentPath, field));
            }
            return node.asInt();
        }

        static String sha256(JsonNode parent, String parentPath, String field) throws Malformed {
            String sha256 = text(parent, parentPath, field);
            if (!SHA256.matcher(sha256).matches()) {
                throw new Malformed("has " + sha256 + " at " + path(parentPath, field) + ", which is not a " +
                                    "SHA-256 in lowercase hexadecimal");
            }
            return sha256;
        }

        private static String path(String parentPath, String field) {
            return parentPath.isEmpty() ? field : parentPath + "." + field;
        }
    }

    private static final class Malformed extends Exception {
        Malformed(String message) {
            super(message);
        }
    }
}
