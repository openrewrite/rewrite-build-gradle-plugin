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
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.gradle.testkit.runner.TaskOutcome;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.FAILED;
import static org.gradle.testkit.runner.TaskOutcome.NO_SOURCE;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;
import static org.openrewrite.gradle.RecipeProofFixtures.MIGRATE_JAVA;
import static org.openrewrite.gradle.RecipeProofFixtures.STATIC_ANALYSIS;

/**
 * Builds recipe modules that carry the real class files of published recipes with the laws rewrite-verification
 * issued for them: for each recipe an unsigned in-toto statement of {@code https://moderne.io/attestation/recipe-law}
 * whose witnesses carry their tests' code, listed by an index without a format. The recipes' own tests are not at hand,
 * so each pinned test source is a stand-in whose SHA-256 the statement is given, and the index is written again to
 * match.
 */
class RecipeLawsValidateTest {
    private static final String RECIPE = "org.openrewrite.staticanalysis.EqualsAvoidsNull";
    private static final String STATEMENT = RECIPE + ".intoto.json";
    private static final String PROOFS = "src/main/resources/META-INF/rewrite/proofs/";
    private static final String RECIPE_CLASS = "org/openrewrite/staticanalysis/EqualsAvoidsNull.class";
    private static final String VISITOR_CLASS = "org/openrewrite/staticanalysis/EqualsAvoidsNull$1.class";
    private static final String RECIPE_TEST = "src/test/java/org/openrewrite/staticanalysis/EqualsAvoidsNullTest.java";
    private static final String REGENERATE = "Maintainers at Moderne regenerate recipe proof conclusions: say on the " +
                                             "pull request that this check failed, and one of them will push the " +
                                             "regenerated files to it.";
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path projectDir;

    private Path proofs;

    @BeforeEach
    void setup() throws IOException {
        proofs = projectDir.resolve(PROOFS);
        Files.writeString(projectDir.resolve("settings.gradle"), "rootProject.name = 'recipes'");
        @Language("gradle")
        String buildFile = """
          plugins {
              id 'java'
              id 'org.openrewrite.build.recipe-library-base'
          }

          group = 'org.example'
          version = '1.0.0'

          repositories {
              mavenCentral()
          }

          // The class files of the recipes, taken from their published JAR, go into the JAR as compileJava would
          // put them there
          jar {
              from('recipe-classes')
          }
          """;
        Files.writeString(projectDir.resolve("build.gradle"), buildFile);
    }

    @ParameterizedTest
    @ValueSource(strings = {MIGRATE_JAVA, STATIC_ANALYSIS})
    void passesWhenThePinsMatch(String fixture) throws Exception {
        recipeModule(fixture);

        BuildResult result = validate().build();

        assertThat(outcome(result)).isEqualTo(SUCCESS);
        assertThat(result.getOutput()).contains(RecipeProofFixtures.statements(fixture).size() +
                                                " recipe law(s) match their recipes' classes and tests");
    }

    @Test
    void readsAStatementForEachRecipeAndAnIndexWithoutAFormat() throws Exception {
        recipeModule(STATIC_ANALYSIS);

        try (Stream<Path> files = Files.list(proofs)) {
            assertThat(files.map(f -> f.getFileName().toString()).sorted().toList())
              .containsExactly("index.json", STATEMENT);
        }
        JsonNode index = RecipeProofFixtures.read(RecipeProofFixtures.laws(STATIC_ANALYSIS).resolve("index.json"));
        assertThat(index.fieldNames()).toIterable().containsExactlyInAnyOrder("package", "version", "laws");
        for (JsonNode entry : index.get("laws")) {
            assertThat(entry.fieldNames()).toIterable()
              .containsExactlyInAnyOrder("recipe", "law", "relation", "statement", "status");
        }
        assertThat(RecipeProofFixtures.statements(STATIC_ANALYSIS)).allSatisfy(statement ->
          assertThat(statement.get("predicateType").asText()).isEqualTo("https://moderne.io/attestation/recipe-law"));
        assertThat(outcome(validate().build())).isEqualTo(SUCCESS);
    }

    @Test
    void failsWhenAClassChanges() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        changeClass(RECIPE_CLASS, ClassFileBytes::withOneStringLiteralChanged);

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains("The proof conclusion of " + RECIPE + " no longer matches the recipe:")
          .contains(RECIPE_CLASS + " changed: its pin was 3a6d913313cba32eda5b91afa7ff61fcda021777f2a1c654f58e220de7e045c1 and is now ")
          .contains("The statement of the law and its evidence in " + PROOFS + STATEMENT + " must be regenerated.")
          .contains(REGENERATE)
          .doesNotContain(VISITOR_CLASS + " changed")
          .doesNotContain(RECIPE_TEST + " changed");
    }

    @Test
    void failsWhenATestChanges() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        Path test = projectDir.resolve(RECIPE_TEST);
        byte[] source = Files.readAllBytes(test);
        source[source.length - 2] ^= 0x01;
        Files.write(test, source);

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains("The proof conclusion of " + RECIPE + " no longer matches the recipe:")
          .contains(RECIPE_TEST + " changed: its SHA-256 was ")
          .contains("The statement of the law and its evidence in " + PROOFS + STATEMENT + " must be regenerated.")
          .contains(REGENERATE)
          .doesNotContain(".class changed");
    }

    @Test
    void ignoresTheCrlfLineEndingsOfACheckout() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        // As a checkout with core.autocrlf=true writes the files that are text
        crlf(projectDir.resolve(RECIPE_TEST));
        try (Stream<Path> files = Files.list(proofs)) {
            for (Path file : files.toList()) {
                crlf(file);
            }
        }

        BuildResult result = validate().build();

        assertThat(outcome(result)).isEqualTo(SUCCESS);
    }

    @Test
    void failsWhenATestWithCrlfLineEndingsChanges() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        Path test = projectDir.resolve(RECIPE_TEST);
        Files.writeString(test, Files.readString(test).replace("\n", "\r\n").replace("as committed", "as Committed"));

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains(RECIPE_TEST + " changed: its SHA-256 was ")
          .contains("The statement of the law and its evidence in " + PROOFS + STATEMENT + " must be regenerated.");
    }

    @Test
    void ignoresAChangedLineNumber() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        changeClass(RECIPE_CLASS, ClassFileBytes::withOneLineNumberChanged);

        BuildResult result = validate().build();

        assertThat(outcome(result)).isEqualTo(SUCCESS);
    }

    @Test
    void refusesAClassWithAnAttributeAsmDoesNotKnow() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        changeClass(VISITOR_CLASS, classFile -> ClassFileBytes.withClassAttribute(classFile, "NotAnAsmAttribute", new byte[]{1, 2, 3}));

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains(VISITOR_CLASS + " cannot be pinned with org.ow2.asm:asm:9.9.1: it has a NotAnAsmAttribute attribute, which ASM does not know");
    }

    @Test
    void skipsAModuleWithoutProofs() throws Exception {
        BuildResult result = validate().build();

        assertThat(outcome(result)).isEqualTo(NO_SOURCE);
    }

    @Test
    void runsAsPartOfCheck() throws Exception {
        recipeModule(STATIC_ANALYSIS);

        BuildResult result = GradleRunner.create()
          .withProjectDir(projectDir.toFile())
          .withArguments("check", "--dry-run")
          .withPluginClasspath()
          .withDebug(true)
          .build();

        assertThat(result.getOutput()).contains(":recipeProofsValidate SKIPPED");
    }

    @Test
    void failsWhenThePinWasMadeWithAnotherAsmRelease() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        editStatement(statement -> pin(statement).put("asm", "org.ow2.asm:asm:9.10.0"));

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains("pins " + RECIPE + " with org.ow2.asm:asm:9.10.0, ClassReader parsing options 0 and ClassWriter flags 0")
          .contains("but this plugin pins with org.ow2.asm:asm:9.9.1, ClassReader parsing options 0 and ClassWriter flags 0, " +
                    "removing LineNumberTable, LocalVariableTable, LocalVariableTypeTable, SourceFile, SourceDebugExtension. " +
                    "The statement of the law and its evidence must be regenerated.");
    }

    @Test
    void failsWhenThePinDoesNotRecordHowItWasMade() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        editStatement(statement -> pin(statement).remove("parsingOptions"));

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains(STATEMENT + " does not record how its pin was made: predicate.evidence.pins.plugin has no parsingOptions.");
    }

    @Test
    void failsOnAStatementThatIsNotJson() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        Files.writeString(proofs.resolve(STATEMENT), "{\"_type\": ");
        reindex();

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput()).contains(PROOFS + STATEMENT + " is not valid JSON: ");
    }

    @Test
    void failsWhenTheIndexDoesNotMatchTheStatements() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        // The statement written again in other whitespace, without its index
        Files.writeString(proofs.resolve(STATEMENT), JSON.writeValueAsString(JSON.readTree(proofs.resolve(STATEMENT).toFile())));

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains(PROOFS + "index.json does not match the files beside it:")
          .contains("it records the SHA-256 of META-INF/rewrite/proofs/" + STATEMENT + " as ")
          .contains("The files must be regenerated together.")
          .contains(REGENERATE);
    }

    @Test
    void failsWhenTheIndexIsMissing() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        Files.delete(proofs.resolve("index.json"));

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains(PROOFS + "index.json is missing. It lists every statement beside it, and must be regenerated with them.");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void failsOnAnIndexWithAFormatAsEarlierRecipeProofsHave(int format) throws Exception {
        recipeModule(STATIC_ANALYSIS);
        Path index = proofs.resolve("index.json");
        ObjectNode earlier = JSON.createObjectNode().put("format", format);
        earlier.setAll((ObjectNode) RecipeProofFixtures.read(index));
        JSON.writerWithDefaultPrettyPrinter().writeValue(index.toFile(), earlier);

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains(PROOFS + "index.json has a format field, as the recipe proofs of earlier releases do. This plugin " +
                    "reads only recipe laws: an index.json without a format that lists, for each recipe, an in-toto " +
                    "statement <recipe>.intoto.json of the predicate type https://moderne.io/attestation/recipe-law. " +
                    "The files in " + PROOFS.substring(0, PROOFS.length() - 1) + " must be regenerated.")
          .contains(REGENERATE)
          .doesNotContain("does not match the files beside it");
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "https://moderne.io/attestation/recipe-law/v2",
      "https://moderne.io/attestation/recipe-law/v1",
      "https://example.org/other/v1"
    })
    void failsOnAnotherPredicateType(String predicateType) throws Exception {
        recipeModule(STATIC_ANALYSIS);
        editStatement(statement -> statement.put("predicateType", predicateType));

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains(STATEMENT + " has the predicate type \"" + predicateType + "\", but the statement of a law has the " +
                    "predicate type https://moderne.io/attestation/recipe-law.");
    }

    @Test
    void failsWhenTheStatementIsBoundToADigest() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        editStatement(statement -> ((ObjectNode) statement.get("subject").get(0).get("digest"))
          .put("sha256", "0".repeat(64)));

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains(STATEMENT + " is not unsigned and unbound: its subject must be the module alone, with an empty digest");
    }

    @Test
    void failsWhenAStatementNamesABlueprint() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        editStatement(statement -> ((ObjectNode) statement.get("predicate")).putObject("blueprint")
          .put("name", "META-INF/rewrite/proofs/" + RECIPE + ".md").put("sha256", "0".repeat(64)));

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains(STATEMENT + " names a blueprint, which the statement of a law does not have");
    }

    @Test
    void failsWhenAnIndexEntryNamesABlueprint() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        editIndexEntry(entry -> entry.putObject("blueprint").put("file", "META-INF/rewrite/proofs/" + RECIPE + ".md")
          .put("sha256", "0".repeat(64)));

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains("laws[0] has blueprint, which an entry does not have: it has exactly recipe, law, relation, " +
                    "statement (file and sha256) and status");
    }

    @Test
    void failsWhenABlueprintIsLeftBeside() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        Files.writeString(proofs.resolve(RECIPE + ".md"), "# The law of EqualsAvoidsNull\n");

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains("META-INF/rewrite/proofs/" + RECIPE + ".md is a blueprint, which a law does not have");
    }

    @Test
    void failsWhenAWitnessHasNoCode() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        int last = RecipeProofFixtures.statements(STATIC_ANALYSIS).getFirst()
          .get("predicate").get("evidence").get("witnesses").size() - 1;
        editStatement(statement -> {
            ArrayNode witnesses = (ArrayNode) statement.get("predicate").get("evidence").get("witnesses");
            ((ObjectNode) witnesses.get(0)).remove("before");
            ((ObjectNode) witnesses.get(last)).putArray("after");
        });

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains(STATEMENT + " has no source files at predicate.evidence.witnesses[0].before")
          .contains("has no source files at predicate.evidence.witnesses[" + last + "].after")
          .contains("each witness carries its test's code before and after the edit");
    }

    @Test
    void failsWhenAConclusionIsLeftBeside() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        Files.writeString(proofs.resolve(RECIPE + ".json"), "{\"format\": 1, \"kind\": \"recipe\"}\n");

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains("META-INF/rewrite/proofs/" + RECIPE + ".json is not a statement of a law");
    }

    @Test
    void failsWhenTheIndexDoesNotListALaw() throws Exception {
        recipeModule(MIGRATE_JAVA);
        Path index = proofs.resolve("index.json");
        ObjectNode root = (ObjectNode) JSON.readTree(index.toFile());
        JsonNode removed = ((ArrayNode) root.get("laws")).remove(0);
        JSON.writerWithDefaultPrettyPrinter().writeValue(index.toFile(), root);

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput()).contains("it does not list " + removed.get("statement").get("file").asText());
    }

    private GradleRunner validate() {
        return GradleRunner.create()
          .withProjectDir(projectDir.toFile())
          .withArguments("recipeProofsValidate", "--info", "--stacktrace")
          .withPluginClasspath()
          .withDebug(true);
    }

    private static TaskOutcome outcome(BuildResult result) {
        return requireNonNull(result.task(":recipeProofsValidate")).getOutcome();
    }

    /**
     * Copies a fixture's laws into the module, with the class files they pin and a stand-in for each pinned test source.
     */
    private void recipeModule(String fixture) throws IOException {
        Path jar = RecipeProofFixtures.jar(fixture);
        Files.createDirectories(proofs);
        try (Stream<Path> files = Files.list(RecipeProofFixtures.laws(fixture))) {
            for (Path file : files.toList()) {
                Files.copy(file, proofs.resolve(file.getFileName().toString()));
            }
        }
        for (JsonNode entry : RecipeProofFixtures.read(proofs.resolve("index.json")).get("laws")) {
            Path file = proofs.resolve(Path.of(entry.get("statement").get("file").asText()).getFileName().toString());
            ObjectNode statement = (ObjectNode) RecipeProofFixtures.read(file);
            for (JsonNode pinned : pin(statement).get("classes")) {
                String path = pinned.get("class").asText();
                write(projectDir.resolve("recipe-classes").resolve(path), RecipeProofFixtures.classFile(jar, path));
            }
            for (JsonNode pinned : pin(statement).get("tests")) {
                String path = pinned.get("path").asText();
                byte[] standIn = ("// Stands in for " + path + "\n// as committed, with LF line endings\n")
                  .getBytes(StandardCharsets.UTF_8);
                write(projectDir.resolve(path), standIn);
                ((ObjectNode) pinned).put("sha256", ProofPin.sha256(standIn));
            }
            JSON.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), statement);
        }
        reindex();
    }

    private void changeClass(String path, UnaryOperator<byte[]> change) throws IOException {
        Path classFile = projectDir.resolve("recipe-classes").resolve(path);
        Files.write(classFile, change.apply(Files.readAllBytes(classFile)));
    }

    private void editStatement(Consumer<ObjectNode> edit) throws IOException {
        Path file = proofs.resolve(STATEMENT);
        ObjectNode statement = (ObjectNode) RecipeProofFixtures.read(file);
        edit.accept(statement);
        JSON.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), statement);
        reindex();
    }

    private void editIndexEntry(Consumer<ObjectNode> edit) throws IOException {
        Path index = proofs.resolve("index.json");
        ObjectNode root = (ObjectNode) RecipeProofFixtures.read(index);
        edit.accept((ObjectNode) root.get("laws").get(0));
        JSON.writerWithDefaultPrettyPrinter().writeValue(index.toFile(), root);
    }

    /**
     * Records the SHA-256 of each statement the index names, as the writer of the laws does.
     */
    private void reindex() throws IOException {
        Path index = proofs.resolve("index.json");
        JsonNode root = RecipeProofFixtures.read(index);
        for (JsonNode entry : root.get("laws")) {
            ObjectNode file = (ObjectNode) entry.get("statement");
            Path path = proofs.resolve(Path.of(file.get("file").asText()).getFileName().toString());
            file.put("sha256", ProofPin.textSha256(Files.readAllBytes(path)));
        }
        JSON.writerWithDefaultPrettyPrinter().writeValue(index.toFile(), root);
    }

    private static ObjectNode pin(JsonNode statement) {
        return (ObjectNode) statement.get("predicate").get("evidence").get("pins").get("plugin");
    }

    private static void crlf(Path file) throws IOException {
        Files.writeString(file, Files.readString(file).replace("\n", "\r\n"));
    }

    private static void write(Path file, byte[] bytes) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
    }
}
