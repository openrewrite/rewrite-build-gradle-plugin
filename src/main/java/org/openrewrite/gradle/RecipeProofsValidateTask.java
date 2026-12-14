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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Fails the build when a recipe's compiled code or tests no longer match the proof conclusion shipped with it.
 * <p>
 * Each conclusion under {@code META-INF/rewrite/proofs/} pins the recipe it is about. Its
 * {@code recipe.implementation.pluginPin} lists the class files of the recipe and its visitors, each with the SHA-256
 * that {@link ProofPinWriter} gives it, and the recipe's test sources, each with the SHA-256 of the file with its CRLF
 * line endings made LF (see {@link ProofPin#textSha256(byte[])}). The pin also
 * records how it was made: the ASM release, the parsing options of {@code ClassReader}, the flags of
 * {@code ClassWriter} and the attributes removed. This task reads the class files from the recipe JAR the build
 * makes, and the test sources from the project directory, and fails when any of them differs from its pin, or when the
 * pin was made another way than this plugin makes it. An edit to comments or formatting changes no pin, since the
 * attributes that record source lines and names are removed before a class is pinned.
 * <p>
 * {@code index.json} beside the conclusions lists each with its recipe, its file and the file's SHA-256, and must
 * agree with them. That SHA-256 is compared, as the pins of test sources are, with the CRLF line endings of a checkout
 * made LF.
 * <p>
 * The task has no outputs, so it runs at every build of a module with conclusions: hashing a few files takes
 * milliseconds, and the test sources are named only in the conclusions it reads. Without a
 * {@code META-INF/rewrite/proofs/} directory the task is {@code NO-SOURCE}.
 * <p>
 * A directory whose {@code index.json} is of format 3 holds, for each recipe, the law its edits are instances of with
 * the recipe's evidence for it: an unsigned in-toto statement {@code <recipe>.intoto.json}, whose witnesses carry their
 * tests' code (see {@link RecipeLaws}). The task then checks the same pins, which the statement carries at
 * {@code predicate.evidence.pins.plugin}, and that the statement has the shape its format requires. A directory whose
 * index is of format 2, as the first releases with laws carry it, also holds a Markdown blueprint {@code <recipe>.md}
 * beside each statement, and the task checks that each blueprint is the one its statement records, so that a blueprint
 * edited by hand fails the build. Nothing is signed at a module's own build: Moderne signs the statement when the module
 * is released, and {@link RecipeProofsVerifyReleasesTask} checks the signatures of released recipe JARs.
 */
@DisableCachingByDefault(because = "Hashes a few files, and the test sources it reads are named only in the conclusions")
public abstract class RecipeProofsValidateTask extends DefaultTask {
    private static final int FORMAT = 1;
    static final String INDEX = "index.json";
    private static final String INDEXED_PREFIX = "META-INF/rewrite/proofs/";
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    /**
     * The directory of the conclusions and their {@code index.json}.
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
        return "Validates that the recipe proof conclusions under META-INF/rewrite/proofs match the recipes' classes and tests";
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

        Map<String, Conclusion> conclusions;
        if (RecipeLaws.isLawIndex(proofs.resolve(INDEX))) {
            conclusions = readLaws(proofs, projectDirectory, problems);
        } else {
            conclusions = readConclusions(proofs, projectDirectory, problems);
            checkIndex(proofs, projectDirectory, conclusions, problems);
        }
        if (!conclusions.isEmpty()) {
            UnaryOperator<byte[]> writer = ProofPin.writer();
            try (ZipFile jar = new ZipFile(getRecipeJar().get().getAsFile())) {
                for (Conclusion conclusion : conclusions.values()) {
                    checkPins(conclusion, jar, writer, projectDirectory, problems);
                }
            }
        }

        if (!problems.isEmpty()) {
            throw new GradleException(String.join("\n\n", problems) + "\n\nMaintainers at Moderne regenerate " +
                                      "recipe proof conclusions: say on the pull request that this check failed, " +
                                      "and one of them will push the regenerated files to it.");
        }
        getLogger().info("{} recipe proof conclusion(s) match their recipes' classes and tests", conclusions.size());
    }

    /**
     * Each conclusion that parses, by its file name.
     */
    private static Map<String, Conclusion> readConclusions(Path proofs, Path projectDirectory,
                                                           List<String> problems) throws IOException {
        Map<String, Conclusion> conclusions = new TreeMap<>();
        for (Path file : jsonFiles(proofs)) {
            String name = file.getFileName().toString();
            if (INDEX.equals(name)) {
                continue;
            }
            byte[] bytes = Files.readAllBytes(file);
            try {
                conclusions.put(name, Conclusion.parse(file, bytes, JSON.readTree(bytes)));
            } catch (JsonProcessingException e) {
                problems.add(display(projectDirectory, file) + " is not valid JSON: " + jsonError(e));
            } catch (Malformed e) {
                problems.add(display(projectDirectory, file) + " " + e.getMessage() + ".");
            }
        }
        return conclusions;
    }

    /**
     * Each law's pins, by its statement's file name, once the directory, its index of format 2 or 3, each statement and
     * each blueprint of format 2 are found to be what {@link RecipeLaws} requires.
     */
    private static Map<String, Conclusion> readLaws(Path proofs, Path projectDirectory, List<String> problems)
            throws IOException {
        Map<String, Conclusion> laws = new TreeMap<>();
        RecipeLaws read = RecipeLaws.read(proofs);
        String display = display(projectDirectory, proofs.resolve(INDEX));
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
                laws.put(law.statement().getFileName().toString(), Conclusion.ofPin(law.statement(), law.statementSha256(),
                        law.recipe(), law.pin(), RecipeLaws.PIN_PATH));
            } catch (Malformed e) {
                problems.add(file + " " + e.getMessage() + ".");
            }
        }
        return laws;
    }

    private static List<Path> jsonFiles(Path proofs) throws IOException {
        try (Stream<Path> files = Files.list(proofs)) {
            return files.filter(Files::isRegularFile)
                    .filter(file -> file.getFileName().toString().endsWith(".json"))
                    .sorted()
                    .toList();
        }
    }

    private static void checkIndex(Path proofs, Path projectDirectory, Map<String, Conclusion> conclusions,
                                   List<String> problems) throws IOException {
        Path index = proofs.resolve(INDEX);
        String display = display(projectDirectory, index);
        if (!Files.isRegularFile(index)) {
            if (!conclusions.isEmpty()) {
                problems.add(display + " is missing. It lists every conclusion beside it, and must be regenerated " +
                             "with them.");
            }
            return;
        }

        List<IndexEntry> entries;
        try {
            entries = IndexEntry.parse(JSON.readTree(Files.readAllBytes(index)));
        } catch (JsonProcessingException e) {
            problems.add(display + " is not valid JSON: " + jsonError(e));
            return;
        } catch (Malformed e) {
            problems.add(display + " " + e.getMessage() + ".");
            return;
        }

        List<String> mismatches = indexMismatches(entries, proofs, conclusions);
        if (!mismatches.isEmpty()) {
            problems.add(display + " does not match the conclusions beside it:\n  - " +
                         String.join("\n  - ", mismatches) + "\nThe index must be regenerated with the conclusions.");
        }
    }

    private static List<String> indexMismatches(List<IndexEntry> entries, Path proofs,
                                                Map<String, Conclusion> conclusions) {
        List<String> mismatches = new ArrayList<>();
        Set<String> listed = new HashSet<>();
        for (IndexEntry entry : entries) {
            if (!listed.add(entry.name())) {
                mismatches.add("it lists " + entry.file() + " twice");
                continue;
            }
            Conclusion conclusion = conclusions.get(entry.name());
            if (conclusion == null) {
                // A conclusion that does not parse is reported on its own
                if (!Files.isRegularFile(proofs.resolve(entry.name()))) {
                    mismatches.add("it lists " + entry.file() + ", which does not exist");
                }
                continue;
            }
            if (!entry.recipe().equals(conclusion.recipe())) {
                mismatches.add("it lists " + entry.file() + " as the conclusion of " + entry.recipe() + ", but the " +
                               "file is the conclusion of " + conclusion.recipe());
            }
            if (!entry.sha256().equals(conclusion.sha256())) {
                mismatches.add("it records the SHA-256 of " + entry.file() + " as " + entry.sha256() + ", but the " +
                               "file's is " + conclusion.sha256());
            }
        }
        for (String name : conclusions.keySet()) {
            if (!listed.contains(name)) {
                mismatches.add("it does not list " + INDEXED_PREFIX + name);
            }
        }
        return mismatches;
    }

    private static void checkPins(Conclusion conclusion, ZipFile jar, UnaryOperator<byte[]> writer,
                                  Path projectDirectory, List<String> problems) throws IOException {
        String display = display(projectDirectory, conclusion.file());
        if (!conclusion.madeAsThisPluginPins()) {
            problems.add(display + " pins " + conclusion.recipe() + " with " + conclusion.madeWith() + ", but " +
                         "this plugin pins with " + Conclusion.describe(ProofPin.ASM, ProofPin.PARSING_OPTIONS,
                    ProofPin.WRITER_FLAGS, ProofPin.REMOVED_ATTRIBUTES) + ". The " + conclusion.noun() +
                         " must be regenerated.");
            return;
        }

        List<String> changes = new ArrayList<>();
        for (Pinned pinned : conclusion.classes()) {
            String change = classChange(pinned, jar, writer);
            if (change != null) {
                changes.add(change);
            }
        }
        for (Pinned pinned : conclusion.tests()) {
            String change = testChange(pinned, projectDirectory);
            if (change != null) {
                changes.add(change);
            }
        }
        if (!changes.isEmpty()) {
            problems.add("The proof conclusion of " + conclusion.recipe() + " no longer matches the recipe:\n  - " +
                         String.join("\n  - ", changes) + "\nThe " + conclusion.noun() + " in " + display +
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

    private static String jsonError(JsonProcessingException e) {
        return e.getLocation() == null ? e.getOriginalMessage() :
                e.getOriginalMessage() + " (" + e.getLocation().offsetDescription() + ")";
    }

    private static String display(Path projectDirectory, Path file) {
        return file.startsWith(projectDirectory) ? projectDirectory.relativize(file).toString() : file.toString();
    }

    /**
     * A conclusion of format 1, or the statement of a law of format 2 or 3, as far as its pin goes.
     *
     * @param noun what the file is, for the message that says it must be regenerated
     */
    private record Conclusion(Path file, String sha256, String recipe, String noun, String asm, int parsingOptions,
                              int writerFlags, List<String> removedAttributes, List<Pinned> classes,
                              List<Pinned> tests) {

        static Conclusion parse(Path file, byte[] bytes, JsonNode root) throws Malformed {
            Json.format(root, "conclusion");
            String kind = Json.text(root, "", "kind");
            if (!"recipe".equals(kind)) {
                throw new Malformed("is a conclusion of kind \"" + kind + "\", which this plugin cannot check");
            }
            JsonNode recipe = Json.object(root, "", "recipe");
            String name = Json.text(recipe, "recipe", "name");
            JsonNode implementation = Json.object(recipe, "recipe", "implementation");
            JsonNode pin = Json.object(implementation, "recipe.implementation", "pluginPin");
            return pinned(file, ProofPin.textSha256(bytes), name, "conclusion", pin, "recipe.implementation.pluginPin");
        }

        /**
         * The pin of a law's statement, at {@code pinPath} in it.
         */
        static Conclusion ofPin(Path file, String sha256, String recipe, JsonNode pin, String pinPath) throws Malformed {
            if (!pin.isObject()) {
                throw new Malformed("has no object at " + pinPath);
            }
            return pinned(file, sha256, recipe, "statement of the law and its evidence", pin, pinPath);
        }

        private static Conclusion pinned(Path file, String sha256, String name, String noun, JsonNode pin,
                                         String pinPath) throws Malformed {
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

            return new Conclusion(file, sha256, name, noun, Json.text(pin, pinPath, "asm"),
                    Json.integer(pin, pinPath, "parsingOptions"), Json.integer(pin, pinPath, "writerFlags"),
                    removed, classes, tests);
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
     * A conclusion as {@code index.json} lists it, with the name of its file in the proofs directory.
     */
    private record IndexEntry(String recipe, String file, String name, String sha256) {

        static List<IndexEntry> parse(JsonNode root) throws Malformed {
            Json.format(root, "index");
            List<IndexEntry> entries = new ArrayList<>();
            int i = 0;
            for (JsonNode entry : Json.array(root, "", "conclusions")) {
                String path = "conclusions[" + i++ + "]";
                String file = Json.text(entry, path, "file");
                String name = file.startsWith(INDEXED_PREFIX) ? file.substring(INDEXED_PREFIX.length()) : "";
                if (name.isEmpty() || name.contains("/") || !name.endsWith(".json") || INDEX.equals(name)) {
                    throw new Malformed("names " + file + " at " + path + ".file, which is not a conclusion file " +
                                        "in " + INDEXED_PREFIX);
                }
                entries.add(new IndexEntry(Json.text(entry, path, "recipe"), file, name,
                        Json.sha256(entry, path, "sha256")));
            }
            return entries;
        }
    }

    /**
     * Reads the fields of a conclusion or index, refusing what it does not expect.
     */
    private static final class Json {
        static void format(JsonNode root, String what) throws Malformed {
            if (!root.isObject()) {
                throw new Malformed("is not a JSON object");
            }
            JsonNode format = root.get("format");
            if (format == null) {
                throw new Malformed("has no format");
            }
            if (!format.isInt() || format.asInt() != FORMAT) {
                throw new Malformed("has format " + format + ", but this plugin reads only " + what + " files of " +
                                    "format " + FORMAT);
            }
        }

        static JsonNode object(JsonNode parent, String parentPath, String field) throws Malformed {
            JsonNode node = parent.get(field);
            if (node == null || !node.isObject()) {
                throw new Malformed("has no object at " + path(parentPath, field));
            }
            return node;
        }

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
