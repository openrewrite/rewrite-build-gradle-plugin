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
import java.time.LocalDate;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.gradle.RecipeProofFixtures.MIGRATE_JAVA;

/**
 * The signatures of a released recipe JAR whose laws are in the format whose index is of format 2, made with test keys
 * as Moderne's release makes them with its own.
 */
class ReleaseSignaturesTest {
    private static final String COORDINATE = "org.openrewrite.recipe:rewrite-migrate-java:3.87.0";
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 14);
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
          .containsExactly("envelope 1 has no signature that verifies under a key trusted on 2026-12-14",
            "envelope 2 has no signature that verifies under a key trusted on 2026-12-14");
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
    void trustsAKeyThroughItsLastDayAndNotAfter() throws IOException {
        Path bundle = bundle(s -> {
        }, MODERNE);
        String withLastDay = "Trusted-Through: 2026-12-14\n" + MODERNE.pem();

        assertThat(verify(bundle, List.of(ReleaseSignatures.TrustedKey.parse(withLastDay)))).isEmpty();
        assertThat(ReleaseSignatures.verify(COORDINATE, jar, bundle,
          List.of(ReleaseSignatures.TrustedKey.parse(withLastDay)), TODAY.plusDays(1))).hasSize(2);
    }

    @Test
    void acceptsAReleaseSignedWithBothKeysDuringARotation() throws IOException {
        // The old key's last day has passed; the release was signed with the old key and the new one
        Path bundle = bundle(s -> {
        }, OTHER, MODERNE);
        List<ReleaseSignatures.TrustedKey> keys = List.of(
          ReleaseSignatures.TrustedKey.parse("Trusted-Through: 2026-11-30\n" + OTHER.pem()),
          ReleaseSignatures.TrustedKey.parse(MODERNE.pem()));

        assertThat(verify(bundle, keys)).isEmpty();
        assertThat(verify(bundle(s -> {
        }, OTHER), keys)).hasSize(2);
    }

    @Test
    void identifiesAKeyByTheSha256OfItsSubjectPublicKeyInfo() {
        ReleaseSignatures.TrustedKey key = ReleaseSignatures.TrustedKey.parse(MODERNE.pem());

        assertThat(key.id()).isEqualTo(MODERNE.id()).hasSize(64);
        assertThat(key.lastDay()).isNull();
        assertThatThrownBy(() -> ReleaseSignatures.TrustedKey.parse("-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----"))
          .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void encodesTheMessageAsDssePreAuthentication() {
        assertThat(new String(ReleaseSignatures.pae("application/vnd.in-toto+json", "{}".getBytes(StandardCharsets.UTF_8)),
          StandardCharsets.UTF_8)).isEqualTo("DSSEv1 28 application/vnd.in-toto+json 2 {}");
    }

    private List<String> verify(Path bundle, List<ReleaseSignatures.TrustedKey> keys) throws IOException {
        return ReleaseSignatures.verify(COORDINATE, jar, bundle, keys, TODAY);
    }

    private Path bundle(Consumer<ObjectNode> edit, ReleaseFixtures.TestKey... keys) throws IOException {
        Path bundle = dir.resolve("rewrite-migrate-java-3.87.0.jar.intoto.jsonl");
        Files.writeString(bundle, ReleaseFixtures.bundle(MIGRATE_JAVA, COORDINATE, jar, edit, keys));
        return bundle;
    }

    private static List<ReleaseSignatures.TrustedKey> trusted(ReleaseFixtures.TestKey key) {
        return List.of(ReleaseSignatures.TrustedKey.parse(key.pem()));
    }
}
