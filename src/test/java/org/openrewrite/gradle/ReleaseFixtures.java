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

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Released recipe JARs and the signatures a release publishes beside them, as {@code docs/conclusion-format.md} of
 * rewrite-verification describes them, made with a test key in place of Moderne's: what CGP's release build does with
 * its AWS KMS key, done here with a key pair generated for the test.
 */
final class ReleaseFixtures {
    static final ObjectMapper JSON = new ObjectMapper();

    private ReleaseFixtures() {
    }

    /**
     * A key pair on P-256 that stands in for one of Moderne's signing keys.
     */
    static final class TestKey {
        final KeyPair pair;

        TestKey() {
            try {
                KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
                generator.initialize(new ECGenParameterSpec("secp256r1"));
                pair = generator.generateKeyPair();
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        String pem() {
            return "-----BEGIN PUBLIC KEY-----\n" +
                   Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(pair.getPublic().getEncoded()) +
                   "\n-----END PUBLIC KEY-----\n";
        }

        String id() {
            return ProofPin.sha256(pair.getPublic().getEncoded());
        }

        /**
         * A DSSE signature over the pre-authentication encoding, ASN.1 DER, as AWS KMS returns one for ECDSA_SHA_256.
         */
        ObjectNode sign(byte[] payload) {
            try {
                Signature signer = Signature.getInstance("SHA256withECDSA");
                signer.initSign(pair.getPrivate());
                signer.update(ReleaseSignatures.pae(ReleaseSignatures.PAYLOAD_TYPE, payload));
                return JSON.createObjectNode().put("keyid", id())
                  .put("sig", Base64.getEncoder().encodeToString(signer.sign()));
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /**
     * A recipe JAR as a release ships it: the laws of a fixture under {@code META-INF/rewrite/proofs/}, in format 2, and
     * a class.
     */
    static Path recipeJar(Path file, String fixture) throws IOException {
        return recipeJar(file, fixture, RecipeLaws.Format.LAWS_WITH_BLUEPRINTS);
    }

    /**
     * A recipe JAR as a release ships it: the laws of a fixture under {@code META-INF/rewrite/proofs/}, in a format, and
     * a class.
     */
    static Path recipeJar(Path file, String fixture, RecipeLaws.Format format) throws IOException {
        Files.createDirectories(file.getParent());
        try (OutputStream out = Files.newOutputStream(file); ZipOutputStream zip = new ZipOutputStream(out);
             Stream<Path> laws = Files.list(RecipeProofFixtures.laws(fixture, format))) {
            for (Path law : laws.sorted().toList()) {
                zip.putNextEntry(new ZipEntry(RecipeLaws.PREFIX + law.getFileName()));
                zip.write(Files.readAllBytes(law));
                zip.closeEntry();
            }
            zip.putNextEntry(new ZipEntry("org/example/Recipe.class"));
            zip.write(new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
            zip.closeEntry();
        }
        return file;
    }

    /**
     * The statements a fixture's JAR carries in a format, in the order of its index.
     */
    static List<ObjectNode> statements(String fixture, RecipeLaws.Format format) {
        List<ObjectNode> statements = new ArrayList<>();
        Path laws = RecipeProofFixtures.laws(fixture, format);
        for (JsonNode entry : RecipeProofFixtures.read(laws.resolve("index.json")).get("laws")) {
            String file = entry.get("statement").get("file").asText();
            statements.add((ObjectNode) RecipeProofFixtures.read(laws.resolve(file.substring(file.lastIndexOf('/') + 1))));
        }
        return statements;
    }

    /**
     * The bundle the release publishes beside a JAR of format 2: each statement with its subject filled in with the JAR,
     * signed by each key, one envelope a line. {@code edit} may change a statement after its subject is filled in.
     */
    static String bundle(String fixture, String coordinate, Path jar, Consumer<ObjectNode> edit, TestKey... keys)
            throws IOException {
        return bundle(fixture, RecipeLaws.Format.LAWS_WITH_BLUEPRINTS, coordinate, jar, edit, keys);
    }

    /**
     * The bundle the release publishes beside a JAR of a format.
     */
    static String bundle(String fixture, RecipeLaws.Format format, String coordinate, Path jar, Consumer<ObjectNode> edit,
                         TestKey... keys) throws IOException {
        String sha256 = ProofPin.sha256(Files.readAllBytes(jar));
        StringBuilder lines = new StringBuilder();
        for (ObjectNode statement : statements(fixture, format)) {
            ArrayNode subject = statement.putArray("subject");
            subject.addObject().put("name", coordinate).putObject("digest").put("sha256", sha256);
            edit.accept(statement);
            byte[] payload = JSON.writeValueAsBytes(statement);
            ObjectNode envelope = JSON.createObjectNode().put("payloadType", ReleaseSignatures.PAYLOAD_TYPE)
              .put("payload", Base64.getEncoder().encodeToString(payload));
            ArrayNode signatures = envelope.putArray("signatures");
            for (TestKey key : keys) {
                signatures.add(key.sign(payload));
            }
            lines.append(JSON.writeValueAsString(envelope)).append('\n');
        }
        return lines.toString();
    }
}
