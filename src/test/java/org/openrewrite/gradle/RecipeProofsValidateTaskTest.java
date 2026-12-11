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
import java.util.List;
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
 * Builds recipe modules whose JARs carry the real class files of published recipes, with their real conclusions. The
 * recipes' own tests are not at hand, so each pinned test source is a stand-in whose SHA-256 the conclusion is given.
 */
class RecipeProofsValidateTaskTest {
    private static final String CONCLUSION = "org.openrewrite.staticanalysis.EqualsAvoidsNull.json";
    private static final String RECIPE_CLASS = "org/openrewrite/staticanalysis/EqualsAvoidsNull.class";
    private static final String VISITOR_CLASS = "org/openrewrite/staticanalysis/EqualsAvoidsNull$1.class";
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
        assertThat(result.getOutput()).contains("recipe proof conclusion(s) match their recipes' classes and tests");
    }

    @Test
    void failsWhenAClassChanges() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        changeClass(RECIPE_CLASS, ClassFileBytes::withOneStringLiteralChanged);

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains("The proof conclusion of org.openrewrite.staticanalysis.EqualsAvoidsNull no longer matches the recipe:")
          .contains(RECIPE_CLASS + " changed: its pin was 3a6d913313cba32eda5b91afa7ff61fcda021777f2a1c654f58e220de7e045c1 and is now ")
          .contains("The conclusion in src/main/resources/META-INF/rewrite/proofs/" + CONCLUSION + " must be regenerated.")
          .contains("Maintainers at Moderne regenerate recipe proof conclusions")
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
          .contains("The proof conclusion of org.openrewrite.staticanalysis.EqualsAvoidsNull no longer matches the recipe:")
          .contains(RECIPE_TEST + " changed: its SHA-256 was ")
          .contains("The conclusion in src/main/resources/META-INF/rewrite/proofs/" + CONCLUSION + " must be regenerated.")
          .doesNotContain(".class changed");
    }

    @Test
    void ignoresTheCrlfLineEndingsOfACheckout() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        // As a checkout with core.autocrlf=true writes the files that are text
        for (Path file : List.of(projectDir.resolve(RECIPE_TEST), proofs.resolve(CONCLUSION), proofs.resolve("index.json"))) {
            Files.writeString(file, Files.readString(file).replace("\n", "\r\n"));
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
          .contains("The conclusion in src/main/resources/META-INF/rewrite/proofs/" + CONCLUSION + " must be regenerated.");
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
    void failsOnAConclusionThatIsNotJson() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        Files.writeString(proofs.resolve(CONCLUSION), "{\"format\": 1,");
        reindex();

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains("src/main/resources/META-INF/rewrite/proofs/" + CONCLUSION + " is not valid JSON: ");
    }

    @Test
    void failsOnAnUnknownFormat() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        editConclusion(conclusion -> conclusion.put("format", 2));

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains("src/main/resources/META-INF/rewrite/proofs/" + CONCLUSION + " has format 2, but this plugin reads only conclusion files of format 1.");
    }

    @Test
    void failsWhenThePinWasMadeWithAnotherAsmRelease() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        editConclusion(conclusion -> pin(conclusion).put("asm", "org.ow2.asm:asm:9.10.0"));

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains("pins org.openrewrite.staticanalysis.EqualsAvoidsNull with org.ow2.asm:asm:9.10.0, ClassReader parsing options 0 and ClassWriter flags 0")
          .contains("but this plugin pins with org.ow2.asm:asm:9.9.1, ClassReader parsing options 0 and ClassWriter flags 0, " +
                    "removing LineNumberTable, LocalVariableTable, LocalVariableTypeTable, SourceFile, SourceDebugExtension. " +
                    "The conclusion must be regenerated.");
    }

    @Test
    void failsWhenThePinDoesNotRecordHowItWasMade() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        editConclusion(conclusion -> pin(conclusion).remove("parsingOptions"));

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains(CONCLUSION + " does not record how its pin was made: recipe.implementation.pluginPin has no parsingOptions.");
    }

    @Test
    void failsWhenTheIndexDoesNotMatchTheConclusions() throws Exception {
        recipeModule(STATIC_ANALYSIS);
        // The conclusion written again in other whitespace, without its index
        Files.writeString(proofs.resolve(CONCLUSION), JSON.writeValueAsString(JSON.readTree(proofs.resolve(CONCLUSION).toFile())));

        BuildResult result = validate().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains("src/main/resources/META-INF/rewrite/proofs/index.json does not match the conclusions beside it:")
          .contains("it records the SHA-256 of META-INF/rewrite/proofs/" + CONCLUSION + " as ")
          .contains("The index must be regenerated with the conclusions.");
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
     * Copies a fixture's conclusions into the module, with the class files they pin and a stand-in for each pinned
     * test source.
     */
    private void recipeModule(String fixture) throws IOException {
        Path jar = RecipeProofFixtures.jar(fixture);
        Files.createDirectories(proofs);
        try (Stream<Path> files = Files.list(RecipeProofFixtures.proofs(fixture))) {
            for (Path file : files.toList()) {
                Files.copy(file, proofs.resolve(file.getFileName().toString()));
            }
        }
        for (JsonNode entry : RecipeProofFixtures.read(proofs.resolve("index.json")).get("conclusions")) {
            Path file = proofs.resolve(Path.of(entry.get("file").asText()).getFileName().toString());
            ObjectNode conclusion = (ObjectNode) RecipeProofFixtures.read(file);
            for (JsonNode pinned : pin(conclusion).get("classes")) {
                String path = pinned.get("class").asText();
                write(projectDir.resolve("recipe-classes").resolve(path), RecipeProofFixtures.classFile(jar, path));
            }
            for (JsonNode pinned : pin(conclusion).get("tests")) {
                String path = pinned.get("path").asText();
                byte[] standIn = ("// Stands in for " + path + "\n// as committed, with LF line endings\n")
                  .getBytes(StandardCharsets.UTF_8);
                write(projectDir.resolve(path), standIn);
                ((ObjectNode) pinned).put("sha256", ProofPin.sha256(standIn));
            }
            JSON.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), conclusion);
        }
        reindex();
    }

    private void changeClass(String path, UnaryOperator<byte[]> change) throws IOException {
        Path classFile = projectDir.resolve("recipe-classes").resolve(path);
        Files.write(classFile, change.apply(Files.readAllBytes(classFile)));
    }

    private void editConclusion(Consumer<ObjectNode> edit) throws IOException {
        Path file = proofs.resolve(CONCLUSION);
        ObjectNode conclusion = (ObjectNode) RecipeProofFixtures.read(file);
        edit.accept(conclusion);
        JSON.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), conclusion);
        reindex();
    }

    /**
     * Records the SHA-256 of each conclusion in the index, as the writer of the conclusions does.
     */
    private void reindex() throws IOException {
        Path index = proofs.resolve("index.json");
        JsonNode root = RecipeProofFixtures.read(index);
        for (JsonNode entry : root.get("conclusions")) {
            Path file = proofs.resolve(Path.of(entry.get("file").asText()).getFileName().toString());
            ((ObjectNode) entry).put("sha256", ProofPin.sha256(Files.readAllBytes(file)));
        }
        JSON.writerWithDefaultPrettyPrinter().writeValue(index.toFile(), root);
    }

    private static ObjectNode pin(JsonNode conclusion) {
        return (ObjectNode) conclusion.get("recipe").get("implementation").get("pluginPin");
    }

    private static void write(Path file, byte[] bytes) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
    }
}
