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
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The files of {@code META-INF/rewrite/proofs/} for each recipe's law, the law its edits are instances of with the
 * recipe's evidence for it, in either of the two formats rewrite-verification has written
 * ({@code docs/conclusion-format.md}):
 * <ul>
 *     <li>{@link Format#LAWS}, an {@code index.json} of format 3: for each recipe an unsigned in-toto statement
 *     {@code <recipe>.intoto.json} of the predicate type {@value #PREDICATE_TYPE}, whose witnesses carry their tests'
 *     source files before and after the recipe's edit. CGP renders the page a person reads from the signed statement.</li>
 *     <li>{@link Format#LAWS_WITH_BLUEPRINTS}, an {@code index.json} of format 2: for each recipe a statement of the
 *     predicate type {@value #PREDICATE_TYPE_1} and a Markdown blueprint {@code <recipe>.md} beside it, whose SHA-256 the
 *     statement records. rewrite-static-analysis 2.85.3 and 2.86.0 and rewrite-migrate-java 3.86.3 and 3.87.0 were
 *     released in it.</li>
 * </ul>
 * <p>
 * The statement is an in-toto Statement of version 1. In the repository and in the JAR it is unsigned and unbound: its
 * one subject names the module, {@code group:artifact}, with an empty digest. When the module is released, Moderne fills
 * the subject in with the released JAR and its SHA-256, signs the statement in a DSSE envelope and publishes the envelope
 * beside the JAR ({@link ReleaseSignatures}). The statement's predicate records the build plugin's pin
 * ({@code predicate.evidence.pins.plugin}, as {@code recipe.implementation.pluginPin} was in format 1). Every SHA-256 of
 * these files is taken with each CR LF read as LF ({@link ProofPin#textSha256(byte[])}).
 */
final class RecipeLaws {
    static final String STATEMENT_TYPE = "https://in-toto.io/Statement/v1";
    static final String PREDICATE_TYPE = "https://moderne.io/attestation/recipe-law/v2";
    static final String PREDICATE_TYPE_1 = "https://moderne.io/attestation/recipe-law/v1";
    static final String PIN_PATH = "predicate.evidence.pins.plugin";
    static final String STATEMENT = ".intoto.json";
    static final String BLUEPRINT = ".md";
    static final String PREFIX = "META-INF/rewrite/proofs/";

    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    /**
     * A format of {@code index.json} that lists laws, with the predicate type of the statements it lists.
     */
    enum Format {
        /**
         * Format 2: each statement of {@code recipe-law/v1} with its blueprint beside it.
         */
        LAWS_WITH_BLUEPRINTS(2, PREDICATE_TYPE_1),
        /**
         * Format 3: each statement of {@code recipe-law/v2} alone, its witnesses with their tests' code.
         */
        LAWS(3, PREDICATE_TYPE);

        final int number;
        final String predicateType;

        Format(int number, String predicateType) {
            this.number = number;
            this.predicateType = predicateType;
        }

        boolean blueprints() {
            return this == LAWS_WITH_BLUEPRINTS;
        }

        /**
         * The format an index declares, or null where it declares none of these.
         */
        static @Nullable Format of(@Nullable JsonNode index) {
            if (index == null || !index.path("format").isInt()) {
                return null;
            }
            for (Format format : values()) {
                if (format.number == index.path("format").asInt()) {
                    return format;
                }
            }
            return null;
        }
    }

    private final List<String> indexProblems;
    private final List<Law> laws;

    private RecipeLaws(List<String> indexProblems, List<Law> laws) {
        this.indexProblems = indexProblems;
        this.laws = laws;
    }

    /**
     * What is wrong with the index and the files it lists, as a whole.
     */
    List<String> indexProblems() {
        return indexProblems;
    }

    /**
     * Each law the index lists whose statement exists, with what is wrong with it.
     */
    List<Law> laws() {
        return laws;
    }

    /**
     * A law the index lists: its recipe, its statement and the statement's SHA-256, the plugin's pin it carries, and what
     * is wrong with the statement or its blueprint.
     */
    record Law(String recipe, Path statement, String statementSha256, JsonNode pin, List<String> problems) {
    }

    /**
     * Whether a directory's {@code index.json} lists laws, in format 2 or 3.
     */
    static boolean isLawIndex(Path index) {
        if (!Files.isRegularFile(index)) {
            return false;
        }
        try {
            return Format.of(JSON.readTree(Files.readAllBytes(index))) != null;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Reads a directory whose index lists laws.
     */
    static RecipeLaws read(Path proofs) throws IOException {
        List<String> indexProblems = new ArrayList<>();
        List<Law> laws = new ArrayList<>();
        JsonNode index;
        try {
            index = JSON.readTree(Files.readAllBytes(proofs.resolve(RecipeProofsValidateTask.INDEX)));
        } catch (JsonProcessingException e) {
            return new RecipeLaws(List.of("it is not valid JSON: " + e.getOriginalMessage()), laws);
        }
        Format format = Format.of(index);
        if (format == null) {
            return new RecipeLaws(List.of("it is of no format that lists laws"), laws);
        }
        String pkg = index.path("package").isTextual() ? index.get("package").asText() : null;
        if (pkg == null || !pkg.matches("[^\\s:]+:[^\\s:]+")) {
            indexProblems.add("it names no package group:artifact");
        }
        JsonNode entries = index.get("laws");
        if (entries == null || !entries.isArray()) {
            return new RecipeLaws(List.of("it has no array at laws"), laws);
        }
        Set<String> listed = new HashSet<>();
        int i = 0;
        for (JsonNode entry : entries) {
            String where = "laws[" + i++ + "]";
            Law law = entry(proofs, format, pkg, entry, where, listed, indexProblems);
            if (law != null) {
                laws.add(law);
            }
        }
        unlisted(proofs, format, listed, indexProblems);
        return new RecipeLaws(indexProblems, laws);
    }

    /**
     * An entry of the index, with its statement read, or null where the entry or its files are not what the format
     * requires; then the index's problems say why.
     */
    private static @Nullable Law entry(Path proofs, Format format, @Nullable String pkg, JsonNode entry, String where,
                                       Set<String> listed, List<String> indexProblems) throws IOException {
        String recipe = text(entry, "recipe");
        String law = text(entry, "law");
        String statementFile = text(entry.path("statement"), "file");
        String statementSha = text(entry.path("statement"), "sha256");
        String blueprintFile = text(entry.path("blueprint"), "file");
        String blueprintSha = text(entry.path("blueprint"), "sha256");
        if (recipe == null || law == null || statementFile == null || statementSha == null ||
            !SHA256.matcher(law).matches()) {
            indexProblems.add(where + " is not a recipe with its law and statement");
            return null;
        }
        if (format.blueprints() && (blueprintFile == null || blueprintSha == null)) {
            indexProblems.add(where + " is not a recipe with its law, statement and blueprint, as an index of format " +
                              format.number + " lists one");
            return null;
        }
        if (!format.blueprints() && entry.has("blueprint")) {
            indexProblems.add(where + " names a blueprint, which an index of format " + format.number + " does not have");
            return null;
        }
        if (!statementFile.equals(PREFIX + recipe + STATEMENT) ||
            format.blueprints() && !PREFIX.concat(recipe).concat(BLUEPRINT).equals(blueprintFile)) {
            indexProblems.add(where + " names " + statementFile + (format.blueprints() ? " and " + blueprintFile : "") +
                              ", which are not the files of " + recipe + " in " + PREFIX);
            return null;
        }
        if (!listed.add(recipe)) {
            indexProblems.add("it lists " + recipe + " twice");
            return null;
        }
        Path statement = proofs.resolve(recipe + STATEMENT);
        Path blueprint = format.blueprints() ? proofs.resolve(recipe + BLUEPRINT) : null;
        if (!Files.isRegularFile(statement) || blueprint != null && !Files.isRegularFile(blueprint)) {
            indexProblems.add("it lists " + (Files.isRegularFile(statement) ? blueprintFile : statementFile) +
                              ", which does not exist");
            return null;
        }
        byte[] statementBytes = Files.readAllBytes(statement);
        String statementNow = ProofPin.textSha256(statementBytes);
        if (!statementSha.equals(statementNow)) {
            indexProblems.add("it records the SHA-256 of " + statementFile + " as " + statementSha +
                              ", but the file's is " + statementNow);
        }
        String blueprintNow = null;
        if (blueprint != null) {
            blueprintNow = ProofPin.textSha256(Files.readAllBytes(blueprint));
            if (!blueprintSha.equals(blueprintNow)) {
                indexProblems.add("it records the SHA-256 of " + blueprintFile + " as " + blueprintSha +
                                  ", but the file's is " + blueprintNow);
            }
        }
        return law(recipe, law, pkg, format, statement, statementBytes, blueprintFile, blueprintNow);
    }

    /**
     * The files of the directory the index does not list, and the files the format does not have.
     */
    private static void unlisted(Path proofs, Format format, Set<String> listed, List<String> indexProblems)
            throws IOException {
        try (Stream<Path> files = Files.list(proofs)) {
            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                String name = file.getFileName().toString();
                if (name.equals(RecipeProofsValidateTask.INDEX)) {
                    continue;
                }
                if (name.endsWith(BLUEPRINT) && !format.blueprints()) {
                    indexProblems.add(PREFIX + name + " is a blueprint beside an index of format " + format.number +
                                      ", which has none: the page a person reads is rendered from the signed statement, " +
                                      "and the blueprint is deleted when its law moves to format " + format.number);
                    continue;
                }
                String recipe = name.endsWith(STATEMENT) ? name.substring(0, name.length() - STATEMENT.length()) :
                        name.endsWith(BLUEPRINT) ? name.substring(0, name.length() - BLUEPRINT.length()) : null;
                if (recipe != null && !listed.contains(recipe)) {
                    indexProblems.add("it does not list " + PREFIX + name);
                } else if (recipe == null && name.endsWith(".json")) {
                    indexProblems.add(PREFIX + name + " is a conclusion of format 1 beside an index of format " +
                                      format.number + ": a directory holds the files of one format, and the law that " +
                                      "re-issues it replaces it");
                }
            }
        }
    }

    private static Law law(String recipe, String name, @Nullable String pkg, Format format, Path file, byte[] bytes,
                           @Nullable String blueprintFile, @Nullable String blueprintSha) {
        List<String> problems = new ArrayList<>();
        String sha256 = ProofPin.textSha256(bytes);
        JsonNode root;
        try {
            root = JSON.readTree(bytes);
        } catch (IOException e) {
            return new Law(recipe, file, sha256, JSON.nullNode(),
                    List.of("is not valid JSON: " + (e instanceof JsonProcessingException j ? j.getOriginalMessage() :
                            e.getMessage())));
        }
        if (root == null || !root.isObject()) {
            return new Law(recipe, file, sha256, JSON.nullNode(), List.of("is not a JSON object"));
        }
        if (!STATEMENT_TYPE.equals(root.path("_type").asText())) {
            problems.add("is not an in-toto statement of version 1 (its _type is " + root.path("_type") + ")");
        }
        if (!format.predicateType.equals(root.path("predicateType").asText())) {
            problems.add("has the predicate type " + root.path("predicateType") + ", but an index of format " +
                         format.number + " lists statements of " + format.predicateType);
        }
        JsonNode subject = root.path("subject");
        if (!subject.isArray() || subject.size() != 1 || subject.get(0).size() != 2 ||
            !subject.get(0).path("digest").isObject() || !subject.get(0).path("digest").isEmpty() ||
            !subject.get(0).path("name").isTextual()) {
            problems.add("is not unsigned and unbound: its subject must be the module alone, with an empty digest, " +
                         "which the release fills in");
        } else if (pkg != null && !pkg.equals(subject.get(0).get("name").asText())) {
            problems.add("is about " + subject.get(0).get("name").asText() + ", but the index about " + pkg);
        }
        JsonNode predicate = root.path("predicate");
        if (format.blueprints()) {
            blueprint(predicate, blueprintFile, blueprintSha, problems);
        } else {
            witnesses(predicate, problems);
        }
        if (!recipe.equals(predicate.path("evidence").path("recipe").asText())) {
            problems.add("is the evidence of " + predicate.path("evidence").path("recipe") + ", not of " + recipe);
        }
        if (!name.equals(predicate.path("theorem").path("term").asText())) {
            problems.add("is of the law " + predicate.path("theorem").path("term") + ", but the index names " + name);
        }
        JsonNode pin = predicate.path("evidence").path("pins").path("plugin");
        if (!pin.isObject()) {
            problems.add("has no object at " + PIN_PATH);
        }
        return new Law(recipe, file, sha256, pin, problems);
    }

    /**
     * Format 2: the statement records the blueprint beside it, by its path and its SHA-256.
     */
    private static void blueprint(JsonNode predicate, @Nullable String blueprintFile, @Nullable String blueprintSha,
                                  List<String> problems) {
        JsonNode blueprint = predicate.path("blueprint");
        if (blueprintFile == null || !blueprintFile.equals(blueprint.path("name").asText())) {
            problems.add("records the blueprint " + blueprint.path("name") + ", not " + blueprintFile);
        } else if (blueprintSha == null || !blueprintSha.equals(blueprint.path("sha256").asText())) {
            problems.add("records the SHA-256 of its blueprint as " + blueprint.path("sha256").asText() + ", but " +
                         blueprintFile + " has " + blueprintSha + ": the blueprint was edited, or not written with " +
                         "its statement");
        }
    }

    /**
     * Format 3: the statement names no blueprint, and each witness carries its test's source files before and after the
     * recipe's edit, each a list of texts.
     */
    private static void witnesses(JsonNode predicate, List<String> problems) {
        if (predicate.has("blueprint")) {
            problems.add("names a blueprint, which a statement of " + PREDICATE_TYPE + " does not have");
        }
        JsonNode witnesses = predicate.path("evidence").path("witnesses");
        if (!witnesses.isArray() || witnesses.isEmpty()) {
            problems.add("has no witnesses at predicate.evidence.witnesses");
            return;
        }
        int i = 0;
        for (JsonNode witness : witnesses) {
            for (String side : new String[]{"before", "after"}) {
                if (!isSourceList(witness.path(side))) {
                    problems.add("has no source files at predicate.evidence.witnesses[" + i + "]." + side +
                                 ": each witness carries its test's code before and after the edit, as a list of texts");
                }
            }
            i++;
        }
    }

    private static boolean isSourceList(JsonNode sources) {
        if (!sources.isArray() || sources.isEmpty()) {
            return false;
        }
        for (JsonNode source : sources) {
            if (!source.isTextual()) {
                return false;
            }
        }
        return true;
    }

    private static @Nullable String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }
}
