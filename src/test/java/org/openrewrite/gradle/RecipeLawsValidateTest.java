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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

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
import static org.openrewrite.gradle.RecipeLaws.Format.LAWS;
import static org.openrewrite.gradle.RecipeLaws.Format.LAWS_WITH_BLUEPRINTS;
import static org.openrewrite.gradle.RecipeProofFixtures.MIGRATE_JAVA;
import static org.openrewrite.gradle.RecipeProofFixtures.STATIC_ANALYSIS;

/**
 * Builds recipe modules that carry the real class files of published recipes with the laws rewrite-verification
 * re-issued for them, in both formats that list laws: format 3, for each recipe an unsigned in-toto statement of
 * {@code recipe-law/v2} whose witnesses carry their tests' code, and format 2, which the first releases with laws carry,
 * for each recipe a statement of {@code recipe-law/v1} with a blueprint beside it. The recipes' own tests are not at
 * hand, so each pinned test source is a stand-in whose SHA-256 the statement is given, and the index is written again to
 * match.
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
    @CsvSource({
      MIGRATE_JAVA + ", LAWS",
      STATIC_ANALYSIS + ", LAWS",
      MIGRATE_JAVA + ", LAWS_WITH_BLUEPRINTS",
      STATIC_ANALYSIS + ", LAWS_WITH_BLUEPRINTS"
    })
    void passesWhenThePinsMatch(String fixture, RecipeLaws.Format format) throws Exception {
        recipeModule(fixture, format);

        BuildResult result = validate().build();

        assertThat(outcome(result)).isEqualTo(SUCCESS);
        assertThat(result.getOutput()).contains("recipe proof conclusion(s) match their recipes' classes and tests");
    }

    @Test
    void readsTheLawsOfFormat3WithoutBlueprints() throws Exception {
        recipeModule(STATIC_ANALYSIS, LAWS);

        try (Stream<Path> files = Files.list(proofs)) {
            assertThat(files.map(f -> f.getFileName().toString()).sorted().toList())
              .containsExactly("index.json", STATEMENT);
        }
        assertThat(RecipeProofFixtures.read(proofs.resolve("index.json")).get("format").asInt()).isEqualTo(3);
        assertThat(RecipeProofFixtures.read(proofs.resolve(STATEMENT)).get("predicateType").asText())
          .isEqualTo("https://moderne.io/attestation/recipe-law/v2");
        assertThat(outcome(validate().build())).isEqualTo(SUCCESS);
    }

    @ParameterizedTest
    @EnumSource(RecipeLaws.Format.class)
    void failsWhenAClassChanges(RecipeLaws.Format format) throws Exception {
        recipeModule(STATIC_ANALYSIS, format);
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

    @ParameterizedTest
    @EnumSource(RecipeLaws.Format.class)
    void failsWhenATestChanges(RecipeLaws.Format format) throws Exception {
        recipeModule(STATIC_ANALYSIS, format);
        Files.writeString(projectDir.resolve(RECIPE_TEST), "// edited\n");

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains(RECIPE_TEST + " changed: its SHA-256 was ")
          .contains("Maintainers at Moderne regenerate recipe proof conclusions");
    }

    @Test
    void failsWhenTheBlueprintIsEditedByHand() throws Exception {
        recipeModule(STATIC_ANALYSIS, LAWS_WITH_BLUEPRINTS);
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
        recipeModule(STATIC_ANALYSIS, LAWS_WITH_BLUEPRINTS);
        Path blueprint = proofs.resolve(BLUEPRINT);
        Files.writeString(blueprint, Files.readString(blueprint) + "\n");

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains("src/main/resources/META-INF/rewrite/proofs/index.json does not match the files beside it:")
          .contains("it records the SHA-256 of META-INF/rewrite/proofs/" + BLUEPRINT + " as ")
          .contains("The files must be regenerated together.");
    }

    @Test
    void failsWhenAnIndexOfFormat2ListsNoBlueprint() throws Exception {
        recipeModule(STATIC_ANALYSIS, LAWS_WITH_BLUEPRINTS);
        editIndex(entry -> entry.remove("blueprint"));

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains("laws[0] is not a recipe with its law, statement and blueprint, as an index of format 2 lists one")
          .contains("it does not list META-INF/rewrite/proofs/" + BLUEPRINT);
    }

    @Test
    void failsWhenABlueprintIsLeftBesideALawOfFormat3() throws Exception {
        recipeModule(STATIC_ANALYSIS, LAWS);
        Files.copy(RecipeProofFixtures.laws(STATIC_ANALYSIS).resolve(BLUEPRINT), proofs.resolve(BLUEPRINT));

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains("META-INF/rewrite/proofs/" + BLUEPRINT + " is a blueprint beside an index of format 3, which has none");
    }

    @Test
    void failsWhenAnIndexOfFormat3NamesABlueprint() throws Exception {
        recipeModule(STATIC_ANALYSIS, LAWS);
        editIndex(entry -> entry.putObject("blueprint").put("file", "META-INF/rewrite/proofs/" + BLUEPRINT)
          .put("sha256", "0".repeat(64)));

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains("laws[0] names a blueprint, which an index of format 3 does not have");
    }

    @Test
    void failsWhenAStatementOfFormat3NamesABlueprint() throws Exception {
        recipeModule(STATIC_ANALYSIS, LAWS);
        editStatement(statement -> ((ObjectNode) statement.get("predicate")).putObject("blueprint")
          .put("name", "META-INF/rewrite/proofs/" + BLUEPRINT).put("sha256", "0".repeat(64)));

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains(STATEMENT + " names a blueprint, which a statement of https://moderne.io/attestation/recipe-law/v2 " +
                    "does not have");
    }

    @Test
    void failsWhenAWitnessOfFormat3HasNoCode() throws Exception {
        recipeModule(STATIC_ANALYSIS, LAWS);
        editStatement(statement -> {
            ArrayNode witnesses = (ArrayNode) statement.get("predicate").get("evidence").get("witnesses");
            ((ObjectNode) witnesses.get(0)).remove("before");
            ((ObjectNode) witnesses.get(2)).putArray("after");
        });

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains(STATEMENT + " has no source files at predicate.evidence.witnesses[0].before")
          .contains("has no source files at predicate.evidence.witnesses[2].after")
          .contains("each witness carries its test's code before and after the edit");
    }

    @Test
    void failsWhenAnIndexOfFormat3ListsAStatementOfTheFirstVersion() throws Exception {
        recipeModule(STATIC_ANALYSIS, LAWS);
        ObjectNode first = (ObjectNode) RecipeProofFixtures.read(RecipeProofFixtures.laws(STATIC_ANALYSIS).resolve(STATEMENT));
        first.set("predicate", ((ObjectNode) first.get("predicate")).without("blueprint"));
        first.set("subject", RecipeProofFixtures.read(proofs.resolve(STATEMENT)).get("subject"));
        JSON.writerWithDefaultPrettyPrinter().writeValue(proofs.resolve(STATEMENT).toFile(), first);
        reindex();

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains(STATEMENT + " has the predicate type \"https://moderne.io/attestation/recipe-law/v1\", but an index " +
                    "of format 3 lists statements of https://moderne.io/attestation/recipe-law/v2");
    }

    @ParameterizedTest
    @EnumSource(RecipeLaws.Format.class)
    void ignoresTheCrlfLineEndingsOfACheckout(RecipeLaws.Format format) throws Exception {
        recipeModule(STATIC_ANALYSIS, format);
        try (Stream<Path> files = Files.list(proofs)) {
            for (Path file : files.toList()) {
                Files.writeString(file, Files.readString(file).replace("\n", "\r\n"));
            }
        }

        BuildResult result = validate().build();

        assertThat(outcome(result)).isEqualTo(SUCCESS);
    }

    @ParameterizedTest
    @EnumSource(RecipeLaws.Format.class)
    void failsWhenTheStatementIsBoundToADigest(RecipeLaws.Format format) throws Exception {
        recipeModule(STATIC_ANALYSIS, format);
        editStatement(statement -> ((ObjectNode) statement.get("subject").get(0).get("digest"))
          .put("sha256", "0".repeat(64)));

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains(STATEMENT + " is not unsigned and unbound: its subject must be the module alone, with an empty digest");
    }

    @ParameterizedTest
    @EnumSource(RecipeLaws.Format.class)
    void failsOnAnotherPredicateType(RecipeLaws.Format format) throws Exception {
        recipeModule(STATIC_ANALYSIS, format);
        editStatement(statement -> statement.put("predicateType", "https://example.org/other/v1"));

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains(STATEMENT + " has the predicate type \"https://example.org/other/v1\", but an index of format " +
                    format.number + " lists statements of " + format.predicateType);
    }

    @ParameterizedTest
    @EnumSource(RecipeLaws.Format.class)
    void failsWhenAConclusionOfFormat1IsLeftBeside(RecipeLaws.Format format) throws Exception {
        recipeModule(STATIC_ANALYSIS, format);
        Files.copy(RecipeProofFixtures.proofs(STATIC_ANALYSIS).resolve(RECIPE + ".json"), proofs.resolve(RECIPE + ".json"));

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains("META-INF/rewrite/proofs/" + RECIPE + ".json is a conclusion of format 1 beside an index of format " +
                    format.number);
    }

    @ParameterizedTest
    @EnumSource(RecipeLaws.Format.class)
    void failsWhenTheIndexDoesNotListALaw(RecipeLaws.Format format) throws Exception {
        recipeModule(MIGRATE_JAVA, format);
        Path index = proofs.resolve("index.json");
        ObjectNode root = (ObjectNode) JSON.readTree(index.toFile());
        ((ArrayNode) root.get("laws")).remove(0);
        JSON.writerWithDefaultPrettyPrinter().writeValue(index.toFile(), root);

        BuildResult result = validate().buildAndFail();

        assertThat(result.getOutput())
          .contains("it does not list META-INF/rewrite/proofs/org.openrewrite.java.migrate.guava.NoGuavaStringsIsNullOrEmpty.intoto.json");
        if (format.blueprints()) {
            assertThat(result.getOutput())
              .contains("it does not list META-INF/rewrite/proofs/org.openrewrite.java.migrate.guava.NoGuavaStringsIsNullOrEmpty.md");
        }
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
     * Copies a fixture's laws in a format into the module, with the class files they pin and a stand-in for each pinned
     * test source.
     */
    private void recipeModule(String fixture, RecipeLaws.Format format) throws IOException {
        Path jar = RecipeProofFixtures.jar(fixture);
        Files.createDirectories(proofs);
        try (Stream<Path> files = Files.list(RecipeProofFixtures.laws(fixture, format))) {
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

    private void editIndex(Consumer<ObjectNode> edit) throws IOException {
        Path index = proofs.resolve("index.json");
        ObjectNode root = (ObjectNode) RecipeProofFixtures.read(index);
        edit.accept((ObjectNode) root.get("laws").get(0));
        JSON.writerWithDefaultPrettyPrinter().writeValue(index.toFile(), root);
    }

    /**
     * Records the SHA-256 of each statement and each blueprint the index names, as the writer of the laws does.
     */
    private void reindex() throws IOException {
        Path index = proofs.resolve("index.json");
        JsonNode root = RecipeProofFixtures.read(index);
        for (JsonNode entry : root.get("laws")) {
            for (String kind : new String[]{"statement", "blueprint"}) {
                if (entry.has(kind)) {
                    ObjectNode file = (ObjectNode) entry.get(kind);
                    Path path = proofs.resolve(Path.of(file.get("file").asText()).getFileName().toString());
                    file.put("sha256", ProofPin.textSha256(Files.readAllBytes(path)));
                }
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
