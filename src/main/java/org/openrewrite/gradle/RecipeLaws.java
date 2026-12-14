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
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * The files of {@code META-INF/rewrite/proofs/}: for each recipe, the law its edits are instances of with the recipe's
 * evidence for it, as rewrite-verification writes them ({@code docs/conclusion-format.md}).
 * <ul>
 *     <li>{@code index.json}: {@code package} ({@code group:artifact}), {@code version} and {@code laws}, each entry
 *     with exactly {@code recipe}, {@code law}, {@code relation}, {@code statement} ({@code file} and {@code sha256})
 *     and {@code status}.</li>
 *     <li>{@code <recipe>.intoto.json} for each entry: an unsigned in-toto statement of the predicate type
 *     {@value #PREDICATE_TYPE}, whose predicate holds the law ({@code theorem}), the recipe's {@code evidence} and its
 *     {@code provenance}. Each witness of the evidence carries its test's source files before and after the recipe's
 *     edit. CGP renders the page a person reads from the signed statement.</li>
 * </ul>
 * The directory holds nothing else. An index with a {@code format} field is of an earlier shape, which this plugin does
 * not read: such files are regenerated, not read beside these.
 * <p>
 * The statement is an in-toto Statement of version 1. In the repository and in the JAR it is unsigned and unbound: its
 * one subject names the module, {@code group:artifact}, with an empty digest. When the module is released, Moderne fills
 * the subject in with the released JAR and its SHA-256, signs the statement in a DSSE envelope and publishes the envelope
 * beside the JAR ({@link ReleaseSignatures}). The statement's predicate records the build plugin's pin at
 * {@value #PIN_PATH}. Every SHA-256 of these files is taken with each CR LF read as LF
 * ({@link ProofPin#textSha256(byte[])}).
 */
final class RecipeLaws {
    static final String STATEMENT_TYPE = "https://in-toto.io/Statement/v1";
    static final String PREDICATE_TYPE = "https://moderne.io/attestation/recipe-law";
    static final String PIN_PATH = "predicate.evidence.pins.plugin";
    static final String INDEX = "index.json";
    static final String STATEMENT = ".intoto.json";
    static final String PREFIX = "META-INF/rewrite/proofs/";

    /**
     * The field by which an index of an earlier shape declared its format.
     */
    private static final String FORMAT = "format";
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> INDEX_MEMBERS = Set.of("package", "version", "laws");
    private static final Set<String> ENTRY_MEMBERS = Set.of("recipe", "law", "relation", "statement", "status");
    private static final Set<String> STATEMENT_FILE_MEMBERS = Set.of("file", "sha256");
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final boolean earlierShape;
    private final List<String> indexProblems;
    private final List<Law> laws;

    private RecipeLaws(boolean earlierShape, List<String> indexProblems, List<Law> laws) {
        this.earlierShape = earlierShape;
        this.indexProblems = indexProblems;
        this.laws = laws;
    }

    /**
     * Whether the index has a {@code format} field, as the recipe proofs of earlier releases do. Nothing else is read
     * then: the whole directory must be regenerated.
     */
    boolean earlierShape() {
        return earlierShape;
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
     * A law the index lists: its recipe, its statement, the plugin's pin it carries, and what is wrong with the
     * statement.
     */
    record Law(String recipe, Path statement, JsonNode pin, List<String> problems) {
    }

    /**
     * Whether an index lists laws: an object with an array at {@code laws} and no {@code format} field.
     */
    static boolean listsLaws(@Nullable JsonNode index) {
        return index != null && index.isObject() && !index.has(FORMAT) && index.path("laws").isArray();
    }

    /**
     * Whether an index has a {@code format} field, as the recipe proofs of earlier releases do.
     */
    static boolean isEarlierShape(@Nullable JsonNode index) {
        return index != null && index.isObject() && index.has(FORMAT);
    }

    /**
     * Reads a directory of laws and its index, which must exist.
     */
    static RecipeLaws read(Path proofs) throws IOException {
        List<String> indexProblems = new ArrayList<>();
        List<Law> laws = new ArrayList<>();
        JsonNode index;
        try {
            index = JSON.readTree(Files.readAllBytes(proofs.resolve(INDEX)));
        } catch (JsonProcessingException e) {
            return new RecipeLaws(false, List.of("it is not valid JSON: " + e.getOriginalMessage()), laws);
        }
        if (index == null || !index.isObject()) {
            return new RecipeLaws(false, List.of("it is not a JSON object"), laws);
        }
        if (isEarlierShape(index)) {
            return new RecipeLaws(true, indexProblems, laws);
        }
        for (String member : unexpected(index, INDEX_MEMBERS)) {
            indexProblems.add("it has " + member + ", which an index does not have: it has exactly package, version " +
                              "and laws");
        }
        String pkg = text(index, "package");
        if (pkg == null || !pkg.matches("[^\\s:]+:[^\\s:]+")) {
            indexProblems.add("it names no package group:artifact");
        }
        if (text(index, "version") == null) {
            indexProblems.add("it names no version");
        }
        JsonNode entries = index.get("laws");
        if (entries == null || !entries.isArray()) {
            indexProblems.add("it has no array at laws");
            return new RecipeLaws(false, indexProblems, laws);
        }
        Set<String> listed = new HashSet<>();
        int i = 0;
        for (JsonNode entry : entries) {
            String where = "laws[" + i++ + "]";
            Law law = entry(proofs, pkg, entry, where, listed, indexProblems);
            if (law != null) {
                laws.add(law);
            }
        }
        unlisted(proofs, listed, indexProblems);
        return new RecipeLaws(false, indexProblems, laws);
    }

    /**
     * An entry of the index, with its statement read, or null where the entry or its statement is not what the index
     * requires; then the index's problems say why.
     */
    private static @Nullable Law entry(Path proofs, @Nullable String pkg, JsonNode entry, String where,
                                       Set<String> listed, List<String> indexProblems) throws IOException {
        if (!entry.isObject()) {
            indexProblems.add(where + " is not an object");
            return null;
        }
        Set<String> extra = unexpected(entry, ENTRY_MEMBERS);
        for (String member : unexpected(entry.path("statement"), STATEMENT_FILE_MEMBERS)) {
            extra.add("statement." + member);
        }
        if (!extra.isEmpty()) {
            indexProblems.add(where + " has " + String.join(", ", extra) + ", which an entry does not have: it has " +
                              "exactly recipe, law, relation, statement (file and sha256) and status");
            return null;
        }
        String recipe = text(entry, "recipe");
        String law = text(entry, "law");
        String statementFile = text(entry.path("statement"), "file");
        String statementSha = text(entry.path("statement"), "sha256");
        if (recipe == null || law == null || !SHA256.matcher(law).matches() || text(entry, "relation") == null ||
            text(entry, "status") == null || statementFile == null || statementSha == null) {
            indexProblems.add(where + " is not a recipe with its law (a SHA-256 in lowercase hexadecimal), relation, " +
                              "statement and status");
            return null;
        }
        if (!statementFile.equals(PREFIX + recipe + STATEMENT)) {
            indexProblems.add(where + " names " + statementFile + ", which is not the statement of " + recipe + " in " +
                              PREFIX);
            return null;
        }
        if (!listed.add(recipe)) {
            indexProblems.add("it lists " + recipe + " twice");
            return null;
        }
        Path statement = proofs.resolve(recipe + STATEMENT);
        if (!Files.isRegularFile(statement)) {
            indexProblems.add("it lists " + statementFile + ", which does not exist");
            return null;
        }
        byte[] statementBytes = Files.readAllBytes(statement);
        String statementNow = ProofPin.textSha256(statementBytes);
        if (!statementSha.equals(statementNow)) {
            indexProblems.add("it records the SHA-256 of " + statementFile + " as " + statementSha +
                              ", but the file's is " + statementNow);
        }
        return law(recipe, law, pkg, statement, statementBytes);
    }

    /**
     * The files of the directory the index does not list, and the files a directory of laws does not have.
     */
    private static void unlisted(Path proofs, Set<String> listed, List<String> indexProblems) throws IOException {
        try (Stream<Path> files = Files.list(proofs)) {
            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                String name = file.getFileName().toString();
                if (name.equals(INDEX)) {
                    continue;
                }
                if (name.endsWith(".md")) {
                    indexProblems.add(PREFIX + name + " is a blueprint, which a law does not have: the page a person " +
                                      "reads is rendered from the signed statement, so the blueprint is deleted");
                } else if (name.endsWith(STATEMENT)) {
                    if (!listed.contains(name.substring(0, name.length() - STATEMENT.length()))) {
                        indexProblems.add("it does not list " + PREFIX + name);
                    }
                } else if (name.endsWith(".json")) {
                    indexProblems.add(PREFIX + name + " is not a statement of a law: beside " + INDEX + " the " +
                                      "directory holds only the statements <recipe>" + STATEMENT + " it lists, and a " +
                                      "law replaces the conclusion it re-issues");
                }
            }
        }
    }

    private static Law law(String recipe, String name, @Nullable String pkg, Path file, byte[] bytes) {
        List<String> problems = new ArrayList<>();
        JsonNode root;
        try {
            root = JSON.readTree(bytes);
        } catch (IOException e) {
            return new Law(recipe, file, JSON.nullNode(),
                    List.of("is not valid JSON: " + (e instanceof JsonProcessingException j ? j.getOriginalMessage() :
                            e.getMessage())));
        }
        if (root == null || !root.isObject()) {
            return new Law(recipe, file, JSON.nullNode(), List.of("is not a JSON object"));
        }
        if (!STATEMENT_TYPE.equals(root.path("_type").asText())) {
            problems.add("is not an in-toto statement of version 1 (its _type is " + root.path("_type") + ")");
        }
        if (!PREDICATE_TYPE.equals(root.path("predicateType").asText())) {
            problems.add("has the predicate type " + root.path("predicateType") + ", but the statement of a law has " +
                         "the predicate type " + PREDICATE_TYPE);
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
        for (String member : List.of("theorem", "evidence", "provenance")) {
            if (!predicate.path(member).isObject()) {
                problems.add("has no object at predicate." + member);
            }
        }
        if (predicate.has("blueprint")) {
            problems.add("names a blueprint, which the statement of a law does not have");
        }
        witnesses(predicate, problems);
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
        return new Law(recipe, file, pin, problems);
    }

    /**
     * Each witness carries its test's source files before and after the recipe's edit, each a list of texts.
     */
    private static void witnesses(JsonNode predicate, List<String> problems) {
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

    /**
     * The members of an object that are not among those expected, in order of their names.
     */
    private static Set<String> unexpected(JsonNode node, Set<String> expected) {
        Set<String> unexpected = new TreeSet<>();
        for (Iterator<String> names = node.fieldNames(); names.hasNext(); ) {
            String name = names.next();
            if (!expected.contains(name)) {
                unexpected.add(name);
            }
        }
        return unexpected;
    }

    private static @Nullable String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }
}
