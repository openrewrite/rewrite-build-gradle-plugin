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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.gradle.RecipeProofFixtures.MIGRATE_JAVA;

/**
 * The signatures of a released recipe JAR whose laws are in the format whose index is of format 2, as the first releases
 * with laws carry them, or of format 3, made with test keys as Moderne's release makes them with its own.
 */
class ReleaseSignaturesTest {
    private static final String COORDINATE = "org.openrewrite.recipe:rewrite-migrate-java:3.87.0";
    private static final ReleaseFixtures.TestKey MODERNE = new ReleaseFixtures.TestKey();
    private static final ReleaseFixtures.TestKey OTHER = new ReleaseFixtures.TestKey();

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
        assertThat(ReleaseSignatures.carriesLaws(jar)).isTrue();
    }

    @Test
    void refusesASignatureByAKeyThatIsNotTrusted() throws IOException {
        assertThat(verify(bundle(s -> {
        }, OTHER), trusted(MODERNE)))
          .containsExactly("envelope 1 has no signature that verifies under a trusted key",
            "envelope 2 has no signature that verifies under a trusted key");
    }

    @Test
    void refusesAnEnvelopeWithNoSignature() throws IOException {
        assertThat(verify(bundle(s -> {
        }), trusted(MODERNE))).hasSize(2)
          .allSatisfy(p -> assertThat(p).contains("has no signature that verifies"));
    }

    @Test
    void refusesASignatureOverAnotherJar() throws IOException {
        Path bundle = bundle(s -> {
        }, MODERNE);
        // The JAR is replaced after the release signed it
        Files.write(jar, Files.readAllBytes(jar), java.nio.file.StandardOpenOption.APPEND);

        assertThat(verify(bundle, trusted(MODERNE))).hasSize(2)
          .allSatisfy(p -> assertThat(p).contains("not " + COORDINATE + " with the SHA-256 "));
    }

    @Test
    void refusesASignatureForAnotherCoordinate() throws IOException {
        Path bundle = bundle(s -> ((ObjectNode) s.get("subject").get(0)).put("name", "org.example:other:1.0.0"), MODERNE);

        assertThat(verify(bundle, trusted(MODERNE))).hasSize(2)
          .allSatisfy(p -> assertThat(p).contains("org.example:other:1.0.0"));
    }

    @Test
    void refusesASignedStatementThatIsNotTheOneTheJarCarries() throws IOException {
        Path bundle = bundle(s -> ((ObjectNode) s.get("predicate").get("theorem")).put("term", "0".repeat(64)), MODERNE);

        assertThat(verify(bundle, trusted(MODERNE)))
          .contains("envelope 1 signs another statement than the JAR carries for " +
                    "org.openrewrite.java.migrate.guava.NoGuavaStringsIsNullOrEmpty");
    }

    @Test
    void refusesAJarWhoseBlueprintIsNotTheOneSigned() throws IOException {
        Path bundle = bundle(s -> ((ObjectNode) s.get("predicate").get("blueprint")).put("sha256", "1".repeat(64)), MODERNE);

        assertThat(verify(bundle, trusted(MODERNE)))
          .anySatisfy(p -> assertThat(p).startsWith("envelope 1 records another blueprint than the JAR carries"));
    }

    @Test
    void refusesABundleWithAnotherNumberOfEnvelopes() throws IOException {
        Path bundle = bundle(s -> {
        }, MODERNE);
        Files.writeString(bundle, Files.readAllLines(bundle).get(0) + "\n");

        assertThat(verify(bundle, trusted(MODERNE)))
          .containsExactly("the bundle has 1 envelope(s), and the JAR's index lists 2 law(s)");
    }

    @Test
    void refusesAPayloadOfAnotherType() throws IOException {
        Path bundle = bundle(s -> {
        }, MODERNE);
        Files.writeString(bundle, Files.readString(bundle).replace(ReleaseSignatures.PAYLOAD_TYPE, "text/plain"));

        assertThat(verify(bundle, trusted(MODERNE))).hasSize(2)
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
        assertThat(verify(original, trusted(MODERNE))).hasSize(2);
        assertThat(verify(bundle(s -> {
        }, MODERNE), trusted(MODERNE))).isEmpty();
    }

    @Test
    void verifiesTheSignaturesOfAReleaseOfFormat3() throws IOException {
        Path third = ReleaseFixtures.recipeJar(dir.resolve("third/rewrite-migrate-java-3.88.0.jar"), MIGRATE_JAVA,
          RecipeLaws.Format.LAWS);
        assertThat(ReleaseSignatures.carriesLaws(third)).isTrue();
        try (ZipFile zip = new ZipFile(third.toFile())) {
            assertThat(zip.stream().map(ZipEntry::getName).filter(n -> n.endsWith(".md"))).isEmpty();
        }

        assertThat(ReleaseSignatures.verify(COORDINATE, third, bundle(third, RecipeLaws.Format.LAWS, s -> {
        }, MODERNE), trusted(MODERNE))).isEmpty();
        assertThat(ReleaseSignatures.verify(COORDINATE, third, bundle(third, RecipeLaws.Format.LAWS, s -> {
        }, OTHER), trusted(MODERNE))).hasSize(2)
          .allSatisfy(p -> assertThat(p).contains("has no signature that verifies"));
        // the release signed statements whose first witness has no code before the edit
        assertThat(ReleaseSignatures.verify(COORDINATE, third, bundle(third, RecipeLaws.Format.LAWS,
          s -> ((ObjectNode) s.get("predicate").get("evidence").get("witnesses").get(0)).putArray("before"), MODERNE),
          trusted(MODERNE)))
          .containsExactly("envelope 1 signs another statement than the JAR carries for " +
                           "org.openrewrite.java.migrate.guava.NoGuavaStringsIsNullOrEmpty",
            "envelope 2 signs another statement than the JAR carries for " +
            "org.openrewrite.java.migrate.util.ListFirstAndLast");
    }

    @Test
    void refusesAReleaseOfFormat3WhoseStatementsAreOfTheFirstVersion() throws IOException {
        // A JAR whose index is of format 3 and whose statements are those of format 2, signed as it carries them
        Path mixed = dir.resolve("mixed/rewrite-migrate-java-3.88.0.jar");
        Files.createDirectories(mixed.getParent());
        Path third = RecipeProofFixtures.laws(MIGRATE_JAVA, RecipeLaws.Format.LAWS);
        Path first = RecipeProofFixtures.laws(MIGRATE_JAVA, RecipeLaws.Format.LAWS_WITH_BLUEPRINTS);
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(mixed))) {
            for (String name : List.of("index.json", "org.openrewrite.java.migrate.guava.NoGuavaStringsIsNullOrEmpty.intoto.json",
              "org.openrewrite.java.migrate.util.ListFirstAndLast.intoto.json")) {
                zip.putNextEntry(new ZipEntry(RecipeLaws.PREFIX + name));
                zip.write(Files.readAllBytes((name.equals("index.json") ? third : first).resolve(name)));
                zip.closeEntry();
            }
        }
        Path bundle = dir.resolve("mixed/rewrite-migrate-java-3.88.0.jar.intoto.jsonl");
        Files.writeString(bundle, ReleaseFixtures.bundle(MIGRATE_JAVA, RecipeLaws.Format.LAWS_WITH_BLUEPRINTS, COORDINATE,
          mixed, s -> {
          }, MODERNE));

        assertThat(ReleaseSignatures.verify(COORDINATE, mixed, bundle, trusted(MODERNE))).hasSize(2)
          .allSatisfy(p -> assertThat(p).contains("signs another statement than the JAR carries"));
    }

    @Test
    void aReleaseOfFormat2StillVerifiesWithItsBlueprints() throws IOException {
        assertThat(RecipeProofFixtures.read(RecipeProofFixtures.laws(MIGRATE_JAVA).resolve("index.json")).get("format").asInt())
          .isEqualTo(2);
        assertThat(ReleaseFixtures.statements(MIGRATE_JAVA, RecipeLaws.Format.LAWS_WITH_BLUEPRINTS))
          .allSatisfy(s -> assertThat(s.get("predicateType").asText()).isEqualTo("https://moderne.io/attestation/recipe-law/v1"));
        assertThat(verify(bundle(s -> {
        }, MODERNE), trusted(MODERNE))).isEmpty();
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

    private Path bundle(Path jar, RecipeLaws.Format format, Consumer<ObjectNode> edit, ReleaseFixtures.TestKey... keys)
            throws IOException {
        Path bundle = jar.resolveSibling(jar.getFileName() + ".intoto.jsonl");
        Files.writeString(bundle, ReleaseFixtures.bundle(MIGRATE_JAVA, format, COORDINATE, jar, edit, keys));
        return bundle;
    }

    private static List<ReleaseSignatures.TrustedKey> trusted(ReleaseFixtures.TestKey key) {
        return List.of(ReleaseSignatures.TrustedKey.parse(key.pem()));
    }
}
