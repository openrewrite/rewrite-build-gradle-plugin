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
import com.sun.net.httpserver.HttpServer;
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
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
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
    void failsWhenAReleaseSignedAStatementOfAVersionedPredicateType() throws Exception {
        publishSignatures(s -> s.put("predicateType", "https://moderne.io/attestation/recipe-law/v2"), MODERNE);
        buildFile("trustedKey(file('moderne.pem'))");

        BuildResult result = verify().buildAndFail();

        assertThat(outcome(result)).isEqualTo(FAILED);
        assertThat(result.getOutput())
          .contains("envelope 1 signs another statement than the JAR carries")
          .contains("envelope 1 signs a statement of the predicate type \"https://moderne.io/attestation/recipe-law/v2\", " +
                    "not https://moderne.io/attestation/recipe-law");
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    void skipsAReleaseWhoseIndexHasAFormat(int format) throws Exception {
        // A release made before the laws took their present shape, with signatures that would not verify beside it and
        // at CGP: they are not read, and a build that requires signatures does not fail for want of them either
        ReleaseFixtures.earlierRecipeJar(release.resolve("recipes-lib-1.2.0.jar"), STATIC_ANALYSIS, format);
        publishSignatures(s -> {
        }, OTHER);
        serveCurrentSignatures(s -> {
        }, OTHER);
        buildFile("trustedKey(file('moderne.pem'))\n    requireSignatures = true");

        BuildResult result = verify().build();

        assertThat(outcome(result)).isEqualTo(SUCCESS);
        assertThat(result.getOutput())
          .contains(COORDINATE + " carries recipe proofs of an earlier shape (its index.json has a format field), " +
                    "whose signatures this plugin does not check")
          .contains("0 released recipe JAR(s) carry proofs that Moderne signed")
          .doesNotContain("do not verify")
          .doesNotContain("no signatures were published");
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
          .contains("The signatures of " + COORDINATE + " do not verify, as the signatures published beside the JAR:")
          .contains("envelope 1 has no signature that verifies under a trusted key")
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
    void checksTheCurrentSignaturesCgpServesFirst() throws Exception {
        // The release was signed with a key since removed; CGP signed it again with the trusted one
        publishSignatures(s -> {
        }, OTHER);
        serveCurrentSignatures(s -> {
        }, MODERNE);
        buildFile("trustedKey(file('moderne.pem'))");

        BuildResult result = verify().build();

        assertThat(outcome(result)).isEqualTo(SUCCESS);
        assertThat(result.getOutput()).contains(COORDINATE + ": the current signatures CGP serves verify")
          .contains("1 released recipe JAR(s) carry proofs that Moderne signed");
    }

    @Test
    void currentSignaturesThatDoNotVerifyFailEvenWhereTheOriginalOnesWould() throws Exception {
        publishSignatures(s -> {
        }, MODERNE);
        serveCurrentSignatures(s -> {
        }, OTHER);
        buildFile("trustedKey(file('moderne.pem'))");

        BuildResult result = verify().buildAndFail();

        assertThat(result.getOutput())
          .contains("The signatures of " + COORDINATE + " do not verify, as the current signatures CGP serves:");
    }

    @Test
    void fallsBackToTheSignaturesBesideTheJarWhereCgpServesNone() throws Exception {
        publishSignatures(s -> {
        }, MODERNE);
        buildFile("trustedKey(file('moderne.pem'))");

        BuildResult result = verify().build();

        assertThat(result.getOutput()).contains(COORDINATE + ": the signatures published beside the JAR verify");
    }

    @Test
    void fetchesTheCurrentSignaturesOverHttpAndFallsBackOnA404() throws Exception {
        publishSignatures(s -> {
        }, OTHER);
        serveCurrentSignatures(s -> {
        }, MODERNE);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        List<String> asked = new CopyOnWriteArrayList<>();
        server.createContext("/", exchange -> {
            asked.add(exchange.getRequestURI().getPath());
            Path file = projectDir.resolve("attestations").resolve(exchange.getRequestURI().getPath().substring("/cgp/".length()));
            byte[] body = Files.exists(file) ? Files.readAllBytes(file) : new byte[0];
            exchange.sendResponseHeaders(Files.exists(file) ? 200 : 404, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        try {
            // no trailing slash on the base: the path is still appended under it
            buildFile("trustedKey(file('moderne.pem'))\n    attestations = uri('http://127.0.0.1:" +
                      server.getAddress().getPort() + "/cgp')");

            BuildResult served = verify().build();

            assertThat(served.getOutput()).contains(COORDINATE + ": the current signatures CGP serves verify");
            assertThat(asked).containsExactly("/cgp/org/example/recipe/recipes-lib/1.2.0/recipes-lib-1.2.0.jar.intoto.jsonl");

            // CGP serves none: the original beside the JAR, signed with a key no longer trusted, fails
            Files.delete(projectDir.resolve("attestations/org/example/recipe/recipes-lib/1.2.0/recipes-lib-1.2.0.jar.intoto.jsonl"));
            BuildResult missing = verify().buildAndFail();

            assertThat(missing.getOutput())
              .contains("do not verify, as the signatures published beside the JAR:")
              .doesNotContain("answered 404");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fallsBackToTheSignaturesBesideTheJarWhereCgpCannotBeReached() throws Exception {
        publishSignatures(s -> {
        }, MODERNE);
        int closed;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closed = socket.getLocalPort();
        }
        buildFile("trustedKey(file('moderne.pem'))\n    attestations = uri('http://127.0.0.1:" + closed + "/')");

        BuildResult result = verify().build();

        assertThat(result.getOutput())
          .contains("cannot be read")
          .contains("checking the signatures beside the JAR instead")
          .contains(COORDINATE + ": the signatures published beside the JAR verify");
    }

    @Test
    void anOfflineBuildReadsOnlyTheSignaturesBesideTheJar() throws Exception {
        publishSignatures(s -> {
        }, MODERNE);
        serveCurrentSignatures(s -> {
        }, OTHER);
        buildFile("trustedKey(file('moderne.pem'))");

        BuildResult result = verify().withArguments("recipeProofsVerifyReleases", "--info", "--offline").build();

        assertThat(result.getOutput()).contains(COORDINATE + ": the signatures published beside the JAR verify");
    }

    @Test
    void aKeyRemovedFromTheListFailsAReleaseCgpHasNotSignedAgain() throws Exception {
        publishSignatures(s -> {
        }, OTHER);
        buildFile("trustedKey(file('moderne.pem'))");

        BuildResult result = verify().buildAndFail();

        assertThat(result.getOutput())
          .contains("do not verify, as the signatures published beside the JAR:")
          .contains("has no signature that verifies under a trusted key");
    }

    @Test
    void reportsAReleaseWithLawsAndNoSignatures() throws Exception {
        buildFile("trustedKey(file('moderne.pem'))");

        BuildResult result = verify().build();

        assertThat(outcome(result)).isEqualTo(SUCCESS);
        assertThat(result.getOutput())
          .contains(COORDINATE + " carries laws, and no signatures were published for it (recipes-lib-1.2.0.jar.intoto.jsonl)");
    }

    @Test
    void failsOnAReleaseWithoutSignaturesWhereTheyAreRequired() throws Exception {
        buildFile("trustedKey(file('moderne.pem'))\n    requireSignatures = true");

        BuildResult result = verify().buildAndFail();

        assertThat(result.getOutput())
          .contains(COORDINATE + " carries laws, and no signatures were published for it");
    }

    @Test
    void trustsModernesBuiltInKeyOutOfTheBox() throws Exception {
        // Nothing configured: Moderne's key built into the plugin is trusted, and the test key that signed this is not
        publishSignatures(s -> {
        }, MODERNE);
        buildFile("");

        BuildResult result = verify().buildAndFail();

        assertThat(result.getOutput())
          .contains("Trusting 1 key(s): [" + ModerneKeysTest.RECIPE_LAWS_1 + "]")
          .contains("has no signature that verifies under a trusted key");
    }

    @Test
    void aKeyTheBuildAddsIsTrustedBesideModernes() throws Exception {
        // ListProperty.add would drop a convention: Moderne's key must survive a trustedKey call
        publishSignatures(s -> {
        }, MODERNE);
        buildFile("trustedKey(file('moderne.pem'))\n    trustedKeys.add(file('other.pem').text)");
        Files.writeString(projectDir.resolve("other.pem"), OTHER.pem());

        BuildResult result = verify().build();

        assertThat(result.getOutput())
          .contains("Trusting 3 key(s): [" + ModerneKeysTest.RECIPE_LAWS_1 + ", " + MODERNE.id() + ", " + OTHER.id() + "]")
          .contains(COORDINATE + ": the signatures published beside the JAR verify");
    }

    @Test
    void trustsOnlyTheKeysTheBuildNamesWhenModernesAreTurnedOff() throws Exception {
        publishSignatures(s -> {
        }, MODERNE);
        buildFile("trustModerneKeys = false\n    trustedKey(file('moderne.pem'))");

        BuildResult result = verify().build();

        assertThat(result.getOutput())
          .contains("Trusting 1 key(s): [" + MODERNE.id() + "]")
          .doesNotContain(ModerneKeysTest.RECIPE_LAWS_1);
    }

    @Test
    void checksNothingWhenNoKeyIsTrusted() throws Exception {
        publishSignatures(s -> {
        }, OTHER);
        buildFile("trustModerneKeys = false");

        BuildResult result = verify().build();

        assertThat(outcome(result)).isEqualTo(SUCCESS);
        assertThat(result.getOutput()).contains("No key is trusted (recipeProofs.trustModerneKeys is false");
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
              // the current signatures CGP would serve, from a directory of the test in its layout
              attestations = uri('attestations/')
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

    private void serveCurrentSignatures(Consumer<ObjectNode> edit, ReleaseFixtures.TestKey... keys) throws IOException {
        Path jar = release.resolve("recipes-lib-1.2.0.jar");
        Path current = projectDir.resolve("attestations/org/example/recipe/recipes-lib/1.2.0/recipes-lib-1.2.0.jar.intoto.jsonl");
        Files.createDirectories(current.getParent());
        Files.writeString(current, ReleaseFixtures.bundle(STATIC_ANALYSIS, COORDINATE, jar, edit, keys));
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
