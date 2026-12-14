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
 * The files of {@code META-INF/rewrite/proofs/} in the format whose {@code index.json} is of format 2: for each recipe,
 * the law its edits are instances of with the recipe's evidence for it, as a Markdown blueprint {@code <recipe>.md}
 * that a person reads and an unsigned in-toto statement {@code <recipe>.intoto.json} that a program reads.
 * <p>
 * The statement is an in-toto Statement of version 1 with the predicate type {@link #PREDICATE_TYPE}. In the
 * repository and in the JAR it is unsigned and unbound: its one subject names the module, {@code group:artifact}, with
 * an empty digest. When the module is released, Moderne fills the subject in with the released JAR and its SHA-256,
 * signs the statement in a DSSE envelope and publishes the envelope beside the JAR ({@link ReleaseSignatures}). The
 * statement's predicate records the blueprint's SHA-256 ({@code predicate.blueprint}) and the build plugin's pin
 * ({@code predicate.evidence.pins.plugin}, as {@code recipe.implementation.pluginPin} was in format 1). Every SHA-256 of
 * these files is taken with each CR LF read as LF ({@link ProofPin#textSha256(byte[])}).
 */
final class RecipeLaws {
    static final int FORMAT = 2;
    static final String STATEMENT_TYPE = "https://in-toto.io/Statement/v1";
    static final String PREDICATE_TYPE = "https://moderne.io/attestation/recipe-law/v1";
    static final String PIN_PATH = "predicate.evidence.pins.plugin";
    static final String STATEMENT = ".intoto.json";
    static final String BLUEPRINT = ".md";
    static final String PREFIX = "META-INF/rewrite/proofs/";

    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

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
     * Whether a directory's {@code index.json} is of format 2.
     */
    static boolean isLawIndex(Path index) {
        if (!Files.isRegularFile(index)) {
            return false;
        }
        try {
            JsonNode root = JSON.readTree(Files.readAllBytes(index));
            return root != null && root.path("format").isInt() && root.path("format").asInt() == FORMAT;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Reads a directory whose index is of format 2.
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
            String recipe = text(entry, "recipe");
            String law = text(entry, "law");
            String statementFile = text(entry.path("statement"), "file");
            String blueprintFile = text(entry.path("blueprint"), "file");
            String statementSha = text(entry.path("statement"), "sha256");
            String blueprintSha = text(entry.path("blueprint"), "sha256");
            if (recipe == null || law == null || statementFile == null || blueprintFile == null || statementSha == null ||
                blueprintSha == null || !SHA256.matcher(law).matches()) {
                indexProblems.add(where + " is not a recipe with its law, statement and blueprint");
                continue;
            }
            if (!statementFile.equals(PREFIX + recipe + STATEMENT) || !blueprintFile.equals(PREFIX + recipe + BLUEPRINT)) {
                indexProblems.add(where + " names " + statementFile + " and " + blueprintFile + ", which are not the " +
                                  "statement and blueprint of " + recipe + " in " + PREFIX);
                continue;
            }
            if (!listed.add(recipe)) {
                indexProblems.add("it lists " + recipe + " twice");
                continue;
            }
            Path statement = proofs.resolve(recipe + STATEMENT);
            Path blueprint = proofs.resolve(recipe + BLUEPRINT);
            if (!Files.isRegularFile(statement) || !Files.isRegularFile(blueprint)) {
                indexProblems.add("it lists " + (Files.isRegularFile(statement) ? blueprintFile : statementFile) +
                                  ", which does not exist");
                continue;
            }
            byte[] statementBytes = Files.readAllBytes(statement);
            byte[] blueprintBytes = Files.readAllBytes(blueprint);
            String statementNow = ProofPin.textSha256(statementBytes);
            String blueprintNow = ProofPin.textSha256(blueprintBytes);
            if (!statementSha.equals(statementNow)) {
                indexProblems.add("it records the SHA-256 of " + statementFile + " as " + statementSha +
                                  ", but the file's is " + statementNow);
            }
            if (!blueprintSha.equals(blueprintNow)) {
                indexProblems.add("it records the SHA-256 of " + blueprintFile + " as " + blueprintSha +
                                  ", but the file's is " + blueprintNow);
            }
            laws.add(law(recipe, law, pkg, statement, statementBytes, blueprintFile, blueprintNow));
        }
        try (Stream<Path> files = Files.list(proofs)) {
            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                String name = file.getFileName().toString();
                if (name.equals(RecipeProofsValidateTask.INDEX)) {
                    continue;
                }
                String recipe = name.endsWith(STATEMENT) ? name.substring(0, name.length() - STATEMENT.length()) :
                        name.endsWith(BLUEPRINT) ? name.substring(0, name.length() - BLUEPRINT.length()) : null;
                if (recipe != null && !listed.contains(recipe)) {
                    indexProblems.add("it does not list " + PREFIX + name);
                } else if (recipe == null && name.endsWith(".json")) {
                    indexProblems.add(PREFIX + name + " is a conclusion of format 1 beside an index of format 2: a " +
                                      "directory holds the files of one format, and the law that re-issues it replaces it");
                }
            }
        }
        return new RecipeLaws(indexProblems, laws);
    }

    private static Law law(String recipe, String name, @Nullable String pkg, Path file, byte[] bytes,
                           String blueprintFile, String blueprintSha) {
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
        if (!PREDICATE_TYPE.equals(root.path("predicateType").asText())) {
            problems.add("has the predicate type " + root.path("predicateType") + ", but this plugin reads " +
                         PREDICATE_TYPE);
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
        JsonNode blueprint = predicate.path("blueprint");
        if (!blueprintFile.equals(blueprint.path("name").asText())) {
            problems.add("records the blueprint " + blueprint.path("name") + ", not " + blueprintFile);
        } else if (!blueprintSha.equals(blueprint.path("sha256").asText())) {
            problems.add("records the SHA-256 of its blueprint as " + blueprint.path("sha256").asText() + ", but " +
                         blueprintFile + " has " + blueprintSha + ": the blueprint was edited, or not written with " +
                         "its statement");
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

    private static @Nullable String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }
}
