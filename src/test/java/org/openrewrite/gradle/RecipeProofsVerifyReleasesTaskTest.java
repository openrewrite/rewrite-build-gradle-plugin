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

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.gradle.testkit.runner.TaskOutcome;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.FAILED;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;
import static org.openrewrite.gradle.RecipeProofFixtures.STATIC_ANALYSIS;

/**
 * Builds a module that reads a released recipe JAR from a Maven repository, with the signatures its release published
 * beside it, and checks them against keys the build trusts. The key is a test key, as no real one is built in yet.
 */
class RecipeProofsVerifyReleasesTaskTest {
    private static final String COORDINATE = "org.example.recipe:recipes-lib:1.2.0";
    private static final ReleaseFixtures.TestKey MODERNE = new ReleaseFixtures.TestKey();
    private static final ReleaseFixtures.TestKey OTHER = new ReleaseFixtures.TestKey();

    @TempDir
    Path projectDir;

    private Path release;

    @BeforeEach
    void setup() throws IOException {
        release = projectDir.resolve("repo/org/example/recipe/recipes-lib/1.2.0");
        ReleaseFixtures.recipeJar(release.resolve("recipes-lib-1.2.0.jar"), STATIC_ANALYSIS);
        Files.writeString(release.resolve("recipes-lib-1.2.0.pom"), """
          <project xmlns="http://maven.apache.org/POM/4.0.0">
            <modelVersion>4.0.0</modelVersion>
            <groupId>org.example.recipe</groupId>
            <artifactId>recipes-lib</artifactId>
            <version>1.2.0</version>
          </project>
          """);
        Files.writeString(projectDir.resolve("moderne.pem"), MODERNE.pem());
        Files.writeString(projectDir.resolve("settings.gradle"), "rootProject.name = 'consumer'");
    }

    @Test
    void verifiesTheSignaturesPublishedBesideARelease() throws Exception {
        publishSignatures(s -> {
        }, MODERNE);
        buildFile("trustedKey(file('moderne.pem'))");

        BuildResult result = verify().build();

        assertThat(outcome(result)).isEqualTo(SUCCESS);
        assertThat(result.getOutput()).contains("1 released recipe JAR(s) carry proofs that Moderne signed");
    }

    @Test
    void verifiesWithTheConfigurationCache() throws Exception {
        publishSignatures(s -> {
        }, MODERNE);
        buildFile("trustedKey(file('moderne.pem'))");

        BuildResult result = GradleRunner.create()
          .withProjectDir(projectDir.toFile())
          .withArguments("recipeProofsVerifyReleases", "--configuration-cache", "--stacktrace")
          .withPluginClasspath()
          .build();

        assertThat(outcome(result)).isEqualTo(SUCCESS);
        assertThat(result.getOutput()).contains("1 released recipe JAR(s) carry proofs that Moderne signed")
          .contains("Configuration cache entry stored")
          .doesNotContain("configuration cache problem");
    }

    @Test
    void failsWhenTheSignaturesDoNotVerify() throws Exception {
        publishSignatures(s -> {
        }, OTHER);
        buildFile("trustedKey(file('moderne.pem'))");

        BuildResult result = verify().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains("The signatures of " + COORDINATE + " do not verify:")
          .contains("envelope 1 has no signature that verifies under a key trusted on ")
          .contains("Do not rely on the proofs these releases carry, and tell Moderne");
    }

    @Test
    void failsWhenTheReleaseSignedAnotherStatement() throws Exception {
        publishSignatures(s -> ((ObjectNode) s.get("predicate").get("evidence")).put("recipe", "org.example.Other"), MODERNE);
        buildFile("trustedKey(file('moderne.pem'))");

        BuildResult result = verify().buildAndFail();

        assertThat(result.getOutput()).contains("envelope 1 signs another statement than the JAR carries");
    }

    @Test
    void failsWhenTheTrustedKeyIsPastItsLastDay() throws Exception {
        publishSignatures(s -> {
        }, MODERNE);
        buildFile("trustedKey(file('moderne.pem'), '2026-01-31')");

        BuildResult result = verify().buildAndFail();

        assertThat(result.getOutput()).contains("has no signature that verifies under a key trusted on ");
    }

    @Test
    void reportsAReleaseWithLawsAndNoSignatures() throws Exception {
        buildFile("trustedKey(file('moderne.pem'))");

        BuildResult result = verify().build();

        assertThat(outcome(result)).isEqualTo(SUCCESS);
        assertThat(result.getOutput())
          .contains(COORDINATE + " carries laws, and no signatures were published beside it (recipes-lib-1.2.0.jar.intoto.jsonl)");
    }

    @Test
    void failsOnAReleaseWithoutSignaturesWhereTheyAreRequired() throws Exception {
        buildFile("trustedKey(file('moderne.pem'))\n    requireSignatures = true");

        BuildResult result = verify().buildAndFail();

        assertThat(result.getOutput())
          .contains(COORDINATE + " carries laws, and no signatures were published beside it");
    }

    @Test
    void checksNothingWithoutATrustedKey() throws Exception {
        publishSignatures(s -> {
        }, OTHER);
        buildFile("");

        BuildResult result = verify().build();

        assertThat(outcome(result)).isEqualTo(SUCCESS);
        assertThat(result.getOutput()).contains("No Moderne public key is configured");
    }

    @Test
    void runsAsPartOfCheck() throws Exception {
        buildFile("");

        BuildResult result = GradleRunner.create()
          .withProjectDir(projectDir.toFile())
          .withArguments("check", "--dry-run")
          .withPluginClasspath()
          .build();

        assertThat(result.getOutput()).contains(":recipeProofsVerifyReleases SKIPPED");
    }

    private void buildFile(String recipeProofs) throws IOException {
        @Language("gradle")
        String buildFile = """
          plugins {
              id 'java'
              id 'org.openrewrite.build.recipe-library-base'
          }

          repositories {
              maven { url = uri('repo') }
              mavenCentral()
          }

          dependencies {
              implementation '%s'
          }

          recipeProofs {
              %s
          }
          """.formatted(COORDINATE, recipeProofs);
        Files.writeString(projectDir.resolve("build.gradle"), buildFile);
    }

    private void publishSignatures(Consumer<ObjectNode> edit, ReleaseFixtures.TestKey... keys) throws IOException {
        Path jar = release.resolve("recipes-lib-1.2.0.jar");
        Files.writeString(release.resolve("recipes-lib-1.2.0.jar.intoto.jsonl"),
          ReleaseFixtures.bundle(STATIC_ANALYSIS, COORDINATE, jar, edit, keys));
    }

    private GradleRunner verify() {
        return GradleRunner.create()
          .withProjectDir(projectDir.toFile())
          .withArguments("recipeProofsVerifyReleases", "--info", "--stacktrace")
          .withPluginClasspath()
          .withDebug(true);
    }

    private static TaskOutcome outcome(BuildResult result) {
        return requireNonNull(result.task(":recipeProofsVerifyReleases")).getOutcome();
    }
}
