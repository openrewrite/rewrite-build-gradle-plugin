/*
 * Copyright 2025 the original author or authors.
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

import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.*;

class RecipeMarketplaceCsvValidateTaskTest {
    @TempDir
    File projectDir;

    private File settingsFile;
    private File buildFile;
    private File csvFile;

    @BeforeEach
    void setup() {
        settingsFile = new File(projectDir, "settings.gradle");
        buildFile = new File(projectDir, "build.gradle");
        csvFile = new File(projectDir, "src/main/resources/META-INF/rewrite/recipes.csv");
    }

    @Test
    void runsBothContentAndCompletenessValidations() throws Exception {
        createSimpleRecipeProject();
        createValidCsv();

        BuildResult result = GradleRunner.create()
          .withProjectDir(projectDir)
          .withArguments("recipeCsvValidate", "--info", "--stacktrace")
          .withPluginClasspath()
          .withDebug(true)
          .build();

        assertThat(requireNonNull(result.task(":jar")).getOutcome()).isEqualTo(SUCCESS);
        assertThat(requireNonNull(result.task(":recipeCsvValidateContent")).getOutcome()).isEqualTo(SUCCESS);
        assertThat(requireNonNull(result.task(":recipeCsvValidateCompleteness")).getOutcome()).isEqualTo(SUCCESS);
        assertThat(requireNonNull(result.task(":recipeCsvValidate")).getOutcome()).isEqualTo(SUCCESS);
        assertThat(result.getOutput())
          .contains("Recipe marketplace CSV content validation passed")
          .contains("Recipe marketplace CSV completeness validation passed");
    }

    @Test
    void failsWhenContentValidationFails() throws Exception {
        createSimpleRecipeProject();
        csvFile.getParentFile().mkdirs();
        // Invalid: display name doesn't start with uppercase
        Files.writeString(csvFile.toPath(),
          """
            ecosystem,packageName,name,displayName,description
            maven,org.example:test-recipe-project,org.example.TestRecipe,test recipe,A test recipe.
            """);

        BuildResult result = GradleRunner.create()
          .withProjectDir(projectDir)
          .withArguments("recipeCsvValidate", "--info", "--stacktrace")
          .withPluginClasspath()
          .withDebug(true)
          .buildAndFail();

        assertThat(requireNonNull(result.task(":recipeCsvValidateContent")).getOutcome()).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains("content error(s):")
          .contains("Display name must be sentence cased");
    }

    @Test
    void failsWhenCompletenessValidationFails() throws Exception {
        createSimpleRecipeProject();
        csvFile.getParentFile().mkdirs();
        // Valid content but incomplete: phantom recipe
        Files.writeString(csvFile.toPath(),
          """
            ecosystem,packageName,name,displayName,description
            maven,org.example:test-recipe-project,org.example.TestRecipe,Test recipe,A test recipe.
            maven,org.example:test-recipe-project,org.example.PhantomRecipe,Phantom recipe,Does not exist.
            """);

        BuildResult result = GradleRunner.create()
          .withProjectDir(projectDir)
          .withArguments("recipeCsvValidate", "--info", "--stacktrace")
          .withPluginClasspath()
          .withDebug(true)
          .buildAndFail();

        // When build fails, intermediate tasks might not be in the result
        // Check the output for validation messages instead
        assertThat(result.getOutput())
          .contains("Recipe listed in CSV must exist in the environment")
          .contains("org.example.PhantomRecipe");

        // The recipeCsvValidate task should have failed
        var validateTask = result.task(":recipeCsvValidate");
        if (validateTask != null) {
            assertThat(validateTask.getOutcome()).isEqualTo(FAILED);
        }
    }

    @Test
    void skipsBothValidationsWhenCsvDoesNotExist() throws Exception {
        createSimpleRecipeProject();

        BuildResult result = GradleRunner.create()
          .withProjectDir(projectDir)
          .withArguments("recipeCsvValidate", "--info", "--stacktrace")
          .withPluginClasspath()
          .withDebug(true)
          .build();

        assertThat(result.taskPaths(NO_SOURCE)).contains(":recipeCsvValidateContent", ":recipeCsvValidateCompleteness");
    }

    @Test
    void passesQuietlyAndRevalidatesOnlyWhenCsvChanges() throws Exception {
        createSimpleRecipeProject();
        createValidCsv();
        GradleRunner runner = GradleRunner.create()
          .withProjectDir(projectDir)
          .withArguments("recipeCsvValidate")
          .withPluginClasspath()
          .withDebug(true);

        BuildResult first = runner.build();
        assertThat(first.taskPaths(SUCCESS)).contains(":recipeCsvValidateContent", ":recipeCsvValidateCompleteness");
        assertThat(first.getOutput()).doesNotContain("validation passed");

        assertThat(runner.build().taskPaths(UP_TO_DATE)).contains(":recipeCsvValidateContent", ":recipeCsvValidateCompleteness");

        Files.writeString(csvFile.toPath(),
          """
            ecosystem,packageName,name,displayName,description
            maven,org.example:test-recipe-project,org.example.TestRecipe,Test recipe,An edited test recipe.
            """);
        assertThat(runner.build().taskPaths(SUCCESS)).contains(":recipeCsvValidateContent", ":recipeCsvValidateCompleteness");
    }

    @Test
    void validatesCsvGeneratedInSameBuild() throws Exception {
        createSimpleRecipeProject();

        BuildResult result = GradleRunner.create()
          .withProjectDir(projectDir)
          .withArguments("recipeCsvGenerate", "recipeCsvValidate")
          .withPluginClasspath()
          .withDebug(true)
          .build();

        assertThat(result.taskPaths(SUCCESS)).contains(":recipeCsvValidateContent", ":recipeCsvValidateCompleteness");
    }

    @Test
    void restoresPassedValidationFromBuildCache() throws Exception {
        createSimpleRecipeProject();
        createValidCsv();
        Files.writeString(settingsFile.toPath(), """
          rootProject.name = 'test-recipe-project'
          buildCache {
              local {
                  directory = new File(rootDir, 'build-cache')
              }
          }
          """);
        GradleRunner runner = GradleRunner.create()
          .withProjectDir(projectDir)
          .withPluginClasspath()
          .withDebug(true);

        assertThat(runner.withArguments("recipeCsvValidate", "--build-cache").build().taskPaths(SUCCESS))
          .contains(":recipeCsvValidateContent", ":recipeCsvValidateCompleteness");
        assertThat(runner.withArguments("clean", "recipeCsvValidate", "--build-cache").build().taskPaths(FROM_CACHE))
          .contains(":recipeCsvValidateContent", ":recipeCsvValidateCompleteness");
    }

    @Test
    void canBeUsedInCheckTask() throws Exception {
        createGradleBuildFiles("""
          plugins {
              id 'java'
              id 'org.openrewrite.build.recipe-library-base'
              id 'org.openrewrite.build.publish'
          }

          group = 'org.example'
          version = '1.0.0'

          repositories {
              mavenCentral()
          }

          dependencies {
              // Plugin provides rewrite dependencies
          }

          // Add CSV validation to check task
          check.dependsOn recipeCsvValidate
          """);

        createRecipeClass();
        createValidCsv();

        BuildResult result = GradleRunner.create()
          .withProjectDir(projectDir)
          .withArguments("check", "--info", "--stacktrace")
          .withPluginClasspath()
          .withDebug(true)
          .build();

        assertThat(requireNonNull(result.task(":check")).getOutcome()).isEqualTo(SUCCESS);
        assertThat(requireNonNull(result.task(":recipeCsvValidate")).getOutcome()).isEqualTo(SUCCESS);
    }

    private void createSimpleRecipeProject() throws IOException {
        createGradleBuildFiles("""
          plugins {
              id 'java'
              id 'org.openrewrite.build.recipe-library-base'
              id 'org.openrewrite.build.publish'
          }

          group = 'org.example'
          version = '1.0.0'

          repositories {
              mavenCentral()
          }

          dependencies {
              // Plugin provides rewrite dependencies
          }
          """);

        createRecipeClass();
    }

    private void createRecipeClass() throws IOException {
        // Use declarative YAML recipe for simpler testing
        File rewriteDir = new File(projectDir, "src/main/resources/META-INF/rewrite");
        rewriteDir.mkdirs();

        @Language("yaml")
        String rewriteYml = """
          ---
          type: specs.openrewrite.org/v1beta/recipe
          name: org.example.TestRecipe
          displayName: Test recipe
          description: A test recipe.
          recipeList:
            - org.openrewrite.text.ChangeText:
                toText: "Hello"
          """;

        Files.writeString(new File(rewriteDir, "rewrite.yml").toPath(), rewriteYml);
    }

    private void createValidCsv() throws IOException {
        csvFile.getParentFile().mkdirs();
        Files.writeString(csvFile.toPath(),
          """
            ecosystem,packageName,name,displayName,description
            maven,org.example:test-recipe-project,org.example.TestRecipe,Test recipe,A test recipe.
            """);
    }

    private void createGradleBuildFiles(@Language("gradle") String buildFileContent) throws IOException {
        Files.writeString(settingsFile.toPath(), "rootProject.name = 'test-recipe-project'");
        Files.writeString(buildFile.toPath(), buildFileContent);
    }
}
