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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.gradle.RecipeProofFixtures.MIGRATE_JAVA;

/**
 * The signatures of a released recipe JAR that carries laws, made with test keys as Moderne's release makes them with its
 * own.
 */
class ReleaseSignaturesTest {
    private static final String COORDINATE = "org.openrewrite.recipe:rewrite-migrate-java:3.87.0";
    private static final ReleaseFixtures.TestKey MODERNE = new ReleaseFixtures.TestKey();
    private static final ReleaseFixtures.TestKey OTHER = new ReleaseFixtures.TestKey();
    private static final List<String> RECIPES = RecipeProofFixtures.recipes(MIGRATE_JAVA);

    @TempDir
    Path dir;

    private Path jar;

    @BeforeEach
    void release() throws IOException {
        jar = ReleaseFixtures.recipeJar(dir.resolve("rewrite-migrate-java-3.87.0.jar"), MIGRATE_JAVA);
    }

    @Test
    void verifiesTheSignaturesOfARelease() throws IOException {
        assertThat(verify(bundle(s -> {
        }, MODERNE), trusted(MODERNE))).isEmpty();
        assertThat(ReleaseSignatures.carried(jar)).isEqualTo(ReleaseSignatures.Carried.LAWS);
        assertThat(ReleaseSignatures.carriesLaws(jar)).isTrue();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            assertThat(zip.stream().map(ZipEntry::getName).filter(n -> n.endsWith(".md"))).isEmpty();
        }
    }

    @Test
    void refusesASignatureByAKeyThatIsNotTrusted() throws IOException {
        assertThat(verify(bundle(s -> {
        }, OTHER), trusted(MODERNE)))
          .containsExactlyElementsOf(eachEnvelope(" has no signature that verifies under a trusted key"));
    }

    @Test
    void refusesAnEnvelopeWithNoSignature() throws IOException {
        assertThat(verify(bundle(s -> {
        }), trusted(MODERNE))).hasSize(RECIPES.size())
          .allSatisfy(p -> assertThat(p).contains("has no signature that verifies"));
    }

    @Test
    void refusesASignatureOverAnotherJar() throws IOException {
        Path bundle = bundle(s -> {
        }, MODERNE);
        // The JAR is replaced after the release signed it
        Files.write(jar, Files.readAllBytes(jar), StandardOpenOption.APPEND);

        assertThat(verify(bundle, trusted(MODERNE))).hasSize(RECIPES.size())
          .allSatisfy(p -> assertThat(p).contains("not " + COORDINATE + " with the SHA-256 "));
    }

    @Test
    void refusesASignatureForAnotherCoordinate() throws IOException {
        Path bundle = bundle(s -> ((ObjectNode) s.get("subject").get(0)).put("name", "org.example:other:1.0.0"), MODERNE);

        assertThat(verify(bundle, trusted(MODERNE))).hasSize(RECIPES.size())
          .allSatisfy(p -> assertThat(p).contains("org.example:other:1.0.0"));
    }

    @Test
    void refusesASignedStatementThatIsNotTheOneTheJarCarries() throws IOException {
        Path bundle = bundle(s -> ((ObjectNode) s.get("predicate").get("theorem")).put("term", "0".repeat(64)), MODERNE);

        assertThat(verify(bundle, trusted(MODERNE)))
          .contains("envelope 1 signs another statement than the JAR carries for " + RECIPES.getFirst());
    }

    @Test
    void refusesAStatementSignedWithoutItsWitnessesCode() throws IOException {
        Path bundle = bundle(s -> ((ObjectNode) s.get("predicate").get("evidence").get("witnesses").get(0))
          .putArray("before"), MODERNE);

        assertThat(verify(bundle, trusted(MODERNE))).containsExactlyElementsOf(IntStream.range(0, RECIPES.size())
          .mapToObj(i -> "envelope " + (i + 1) + " signs another statement than the JAR carries for " + RECIPES.get(i))
          .toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://moderne.io/attestation/recipe-law/v2", "https://moderne.io/attestation/recipe-law/v1"})
    void refusesAReleaseWhoseStatementsAreOfAVersionedPredicateType(String predicateType) throws IOException {
        // A JAR whose index lists laws, and whose statements are of another predicate type, signed as it carries them
        Path versioned = dir.resolve("versioned/rewrite-migrate-java-3.87.0.jar");
        Files.createDirectories(versioned.getParent());
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(versioned));
             Stream<Path> laws = Files.list(RecipeProofFixtures.laws(MIGRATE_JAVA))) {
            for (Path law : laws.sorted().toList()) {
                zip.putNextEntry(new ZipEntry(RecipeLaws.PREFIX + law.getFileName()));
                zip.write(Files.readString(law).replace("\"" + RecipeLaws.PREDICATE_TYPE + "\"", "\"" + predicateType + "\"")
                  .getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        Path bundle = versioned.resolveSibling(versioned.getFileName() + ".intoto.jsonl");
        Files.writeString(bundle, ReleaseFixtures.bundle(MIGRATE_JAVA, COORDINATE, versioned,
          s -> s.put("predicateType", predicateType), MODERNE));

        assertThat(ReleaseSignatures.carried(versioned)).isEqualTo(ReleaseSignatures.Carried.LAWS);
        assertThat(ReleaseSignatures.verify(COORDINATE, versioned, bundle, trusted(MODERNE)))
          .containsExactlyElementsOf(eachEnvelope(" signs a statement of the predicate type \"" + predicateType +
                                                  "\", not https://moderne.io/attestation/recipe-law"));
    }

    @Test
    void refusesABundleWithAnotherNumberOfEnvelopes() throws IOException {
        Path bundle = bundle(s -> {
        }, MODERNE);
        Files.writeString(bundle, Files.readString(bundle) + Files.readAllLines(bundle).getFirst() + "\n");

        assertThat(verify(bundle, trusted(MODERNE)))
          .containsExactly("the bundle has " + (RECIPES.size() + 1) + " envelope(s), and the JAR's index lists " +
                           RECIPES.size() + " law(s)");
    }

    @Test
    void refusesAPayloadOfAnotherType() throws IOException {
        Path bundle = bundle(s -> {
        }, MODERNE);
        Files.writeString(bundle, Files.readString(bundle).replace(ReleaseSignatures.PAYLOAD_TYPE, "text/plain"));

        assertThat(verify(bundle, trusted(MODERNE))).hasSize(RECIPES.size())
          .allSatisfy(p -> assertThat(p).contains("has the payload type \"text/plain\""));
    }

    @Test
    void aReleaseSignedWithBothKeysDuringARotationVerifiesUnderEither() throws IOException {
        Path bundle = bundle(s -> {
        }, OTHER, MODERNE);

        assertThat(verify(bundle, trusted(OTHER))).isEmpty();
        assertThat(verify(bundle, trusted(MODERNE))).isEmpty();
    }

    @Test
    void aKeyRemovedFromTheListNoLongerVerifiesWhatItSigned() throws IOException {
        // The old key leaked and was removed; only the bundle CGP signed again with the new key verifies
        Path original = bundle(s -> {
        }, OTHER);
        assertThat(verify(original, trusted(MODERNE))).hasSize(RECIPES.size());
        assertThat(verify(bundle(s -> {
        }, MODERNE), trusted(MODERNE))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void aJarWhoseIndexHasAFormatCarriesEarlierProofsAndNoLaws(int format) throws IOException {
        Path earlier = ReleaseFixtures.earlierRecipeJar(dir.resolve("earlier/rewrite-migrate-java-3.87.0.jar"),
          MIGRATE_JAVA, format);

        assertThat(ReleaseSignatures.carried(earlier)).isEqualTo(ReleaseSignatures.Carried.EARLIER_PROOFS);
        assertThat(ReleaseSignatures.carriesLaws(earlier)).isFalse();
    }

    @Test
    void aJarWithoutAnIndexCarriesNothing() throws IOException {
        Path plain = dir.resolve("plain/recipes-1.0.0.jar");
        Files.createDirectories(plain.getParent());
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(plain))) {
            zip.putNextEntry(new ZipEntry("org/example/Recipe.class"));
            zip.write(new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
            zip.closeEntry();
        }

        assertThat(ReleaseSignatures.carried(plain)).isEqualTo(ReleaseSignatures.Carried.NOTHING);
    }

    @Test
    void identifiesAKeyByTheSha256OfItsSubjectPublicKeyInfo() {
        ReleaseSignatures.TrustedKey key = ReleaseSignatures.TrustedKey.parse(MODERNE.pem());

        assertThat(key.id()).isEqualTo(MODERNE.id()).hasSize(64);
        assertThatThrownBy(() -> ReleaseSignatures.TrustedKey.parse("-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----"))
          .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void encodesTheMessageAsDssePreAuthentication() {
        assertThat(new String(ReleaseSignatures.pae("application/vnd.in-toto+json", "{}".getBytes(StandardCharsets.UTF_8)),
          StandardCharsets.UTF_8)).isEqualTo("DSSEv1 28 application/vnd.in-toto+json 2 {}");
    }

    private List<String> verify(Path bundle, List<ReleaseSignatures.TrustedKey> keys) throws IOException {
        return ReleaseSignatures.verify(COORDINATE, jar, bundle, keys);
    }

    private Path bundle(Consumer<ObjectNode> edit, ReleaseFixtures.TestKey... keys) throws IOException {
        Path bundle = dir.resolve("rewrite-migrate-java-3.87.0.jar.intoto.jsonl");
        Files.writeString(bundle, ReleaseFixtures.bundle(MIGRATE_JAVA, COORDINATE, jar, edit, keys));
        return bundle;
    }

    /**
     * The same problem with each envelope of the bundle, one per law.
     */
    private static List<String> eachEnvelope(String problem) {
        return IntStream.rangeClosed(1, RECIPES.size()).mapToObj(i -> "envelope " + i + problem).toList();
    }

    private static List<ReleaseSignatures.TrustedKey> trusted(ReleaseFixtures.TestKey key) {
        return List.of(ReleaseSignatures.TrustedKey.parse(key.pem()));
    }
}
