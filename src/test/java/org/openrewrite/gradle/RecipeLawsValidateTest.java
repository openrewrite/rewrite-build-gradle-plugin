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
import java.util.stream.Stream;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.FAILED;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;
import static org.openrewrite.gradle.RecipeProofFixtures.MIGRATE_JAVA;
import static org.openrewrite.gradle.RecipeProofFixtures.STATIC_ANALYSIS;

/**
 * Builds recipe modules that carry the real class files of published recipes with the laws rewrite-verification
 * re-issued for them, in the format whose index is of format 2: for each recipe a blueprint and an unsigned in-toto
 * statement. The recipes' own tests are not at hand, so each pinned test source is a stand-in whose SHA-256 the statement
 * is given, and the index is written again to match.
 */
class RecipeLawsValidateTest {
    private static final String RECIPE = "org.openrewrite.staticanalysis.EqualsAvoidsNull";
    private static final String STATEMENT = RECIPE + ".intoto.json";
    private static final String BLUEPRINT = RECIPE + ".md";
    private static final String RECIPE_CLASS = "org/openrewrite/staticanalysis/EqualsAvoidsNull.class";
    private static final String RECIPE_TEST = "src/test/java/org/openrewrite/staticanalysis/EqualsAvoidsNullTest.java";
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path projectDir;

    private Path proofs;

    @BeforeEach
    void setup() throws IOException {
        proofs = projectDir.resolve("src/main/resources/META-INF/rewrite/proofs");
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

          jar {
              from('recipe-classes')
          }
          """;
        Files.writeString(projectDir.resolve("build.gradle"), buildFile);
    }

    @ParameterizedTest
    @ValueSource(strings = {MIGRATE_JAVA, STATIC_ANALYSIS})
    void passesWhenThePinsAndTheBlueprintsMatch(String fixture) throws Exception {
        recipeModule(fixture);

        BuildResult result = validate().build();

        assertThat(outcome(result)).isEqualTo(SUCCESS);
        assertThat(result.getOutput()).contains("recipe proof conclusion(s) match their recipes' classes and tests");
    }

    @Test
    void failsWhenAClassChanges() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        Path classFile = projectDir.resolve("recipe-classes").resolve(RECIPE_CLASS);
        Files.write(classFile, ClassFileBytes.withOneStringLiteralChanged(Files.readAllBytes(classFile)));

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains("The proof conclusion of " + RECIPE + " no longer matches the recipe:")
          .contains(RECIPE_CLASS + " changed: its pin was 3a6d913313cba32eda5b91afa7ff61fcda021777f2a1c654f58e220de7e045c1 and is now ")
          .contains("The statement of the law and its evidence in src/main/resources/META-INF/rewrite/proofs/" + STATEMENT +
                    " must be regenerated.")
          .contains("Maintainers at Moderne regenerate recipe proof conclusions");
    }

    @Test
    void failsWhenATestChanges() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        Files.writeString(projectDir.resolve(RECIPE_TEST), "// edited\n");

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains(RECIPE_TEST + " changed: its SHA-256 was ")
          .contains("Maintainers at Moderne regenerate recipe proof conclusions");
    }

    @Test
    void failsWhenTheBlueprintIsEditedByHand() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        Path blueprint = proofs.resolve(BLUEPRINT);
        Files.writeString(blueprint, Files.readString(blueprint).replace("Fact 1.", "Fact one."));
        reindex();

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains("src/main/resources/META-INF/rewrite/proofs/" + STATEMENT + " records the SHA-256 of its blueprint as ")
          .contains("the blueprint was edited, or not written with its statement")
          .contains("Maintainers at Moderne regenerate recipe proof conclusions");
    }

    @Test
    void failsWhenTheIndexDoesNotMatchTheBlueprint() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        Path blueprint = proofs.resolve(BLUEPRINT);
        Files.writeString(blueprint, Files.readString(blueprint) + "\n");

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains("src/main/resources/META-INF/rewrite/proofs/index.json does not match the files beside it:")
          .contains("it records the SHA-256 of META-INF/rewrite/proofs/" + BLUEPRINT + " as ")
          .contains("The files must be regenerated together.");
    }

    @Test
    void ignoresTheCrlfLineEndingsOfACheckout() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        try (Stream<Path> files = Files.list(proofs)) {
            for (Path file : files.toList()) {
                Files.writeString(file, Files.readString(file).replace("\n", "\r\n"));
            }
        }

        BuildResult result = validate().build();

        assertThat(outcome(result)).isEqualTo(SUCCESS);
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
    void failsOnAnotherPredicateType() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        editStatement(statement -> statement.put("predicateType", "https://example.org/other/v1"));

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains(STATEMENT + " has the predicate type \"https://example.org/other/v1\", but this plugin reads " +
                    "https://moderne.io/attestation/recipe-law/v1");
    }

    @Test
    void failsWhenAConclusionOfFormat1IsLeftBeside() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        Files.copy(RecipeProofFixtures.proofs(STATIC_ANALYSIS).resolve(RECIPE + ".json"), proofs.resolve(RECIPE + ".json"));

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains("META-INF/rewrite/proofs/" + RECIPE + ".json is a conclusion of format 1 beside an index of format 2");
    }

    @Test
    void failsWhenTheIndexDoesNotListALaw() throws Exception {
        recipeModule(MIGRATE_JAVA);
        Path index = proofs.resolve("index.json");
        ObjectNode root = (ObjectNode) JSON.readTree(index.toFile());
        ((ArrayNode) root.get("laws")).remove(0);
        JSON.writerWithDefaultPrettyPrinter().writeValue(index.toFile(), root);

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains("it does not list META-INF/rewrite/proofs/org.openrewrite.java.migrate.guava.NoGuavaStringsIsNullOrEmpty.md")
          .contains("it does not list META-INF/rewrite/proofs/org.openrewrite.java.migrate.guava.NoGuavaStringsIsNullOrEmpty.intoto.json");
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
                byte[] standIn = ("// Stands in for " + path + "\n").getBytes(StandardCharsets.UTF_8);
                write(projectDir.resolve(path), standIn);
                ((ObjectNode) pinned).put("sha256", ProofPin.sha256(standIn));
            }
            JSON.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), statement);
        }
        reindex();
    }

    private void editStatement(Consumer<ObjectNode> edit) throws IOException {
        Path file = proofs.resolve(STATEMENT);
        ObjectNode statement = (ObjectNode) RecipeProofFixtures.read(file);
        edit.accept(statement);
        JSON.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), statement);
        reindex();
    }

    /**
     * Records the SHA-256 of each statement and blueprint in the index, as the writer of the laws does.
     */
    private void reindex() throws IOException {
        Path index = proofs.resolve("index.json");
        JsonNode root = RecipeProofFixtures.read(index);
        for (JsonNode entry : root.get("laws")) {
            for (String kind : new String[]{"statement", "blueprint"}) {
                ObjectNode file = (ObjectNode) entry.get(kind);
                Path path = proofs.resolve(Path.of(file.get("file").asText()).getFileName().toString());
                file.put("sha256", ProofPin.textSha256(Files.readAllBytes(path)));
            }
        }
        JSON.writerWithDefaultPrettyPrinter().writeValue(index.toFile(), root);
    }

    private static ObjectNode pin(JsonNode statement) {
        return (ObjectNode) statement.get("predicate").get("evidence").get("pins").get("plugin");
    }

    private static void write(Path file, byte[] bytes) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
    }
}
