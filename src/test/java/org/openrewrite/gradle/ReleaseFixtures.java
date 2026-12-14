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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;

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
import java.util.Base64;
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
     * A recipe JAR as a release ships it: the laws of a fixture under {@code META-INF/rewrite/proofs/}, and a class.
     */
    static Path recipeJar(Path file, String fixture) throws IOException {
        return recipeJar(file, fixture, null);
    }

    /**
     * A recipe JAR as a release before the laws took their present shape shipped it: a fixture's files, with an index
     * that has the {@code format} field those releases carried.
     */
    static Path earlierRecipeJar(Path file, String fixture, int format) throws IOException {
        return recipeJar(file, fixture, index -> {
            ObjectNode earlier = JSON.createObjectNode().put("format", format);
            earlier.setAll(index.deepCopy());
            index.removeAll().setAll(earlier);
        });
    }

    private static Path recipeJar(Path file, String fixture, @Nullable Consumer<ObjectNode> editIndex) throws IOException {
        Files.createDirectories(file.getParent());
        try (OutputStream out = Files.newOutputStream(file); ZipOutputStream zip = new ZipOutputStream(out);
             Stream<Path> laws = Files.list(RecipeProofFixtures.laws(fixture))) {
            for (Path law : laws.sorted().toList()) {
                zip.putNextEntry(new ZipEntry(RecipeLaws.PREFIX + law.getFileName()));
                if (editIndex != null && law.getFileName().toString().equals(RecipeLaws.INDEX)) {
                    ObjectNode index = (ObjectNode) RecipeProofFixtures.read(law);
                    editIndex.accept(index);
                    zip.write(JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(index));
                } else {
                    zip.write(Files.readAllBytes(law));
                }
                zip.closeEntry();
            }
            zip.putNextEntry(new ZipEntry("org/example/Recipe.class"));
            zip.write(new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
            zip.closeEntry();
        }
        return file;
    }

    /**
     * The bundle the release publishes beside a JAR: each statement with its subject filled in with the JAR, signed by
     * each key, one envelope a line. {@code edit} may change a statement after its subject is filled in.
     */
    static String bundle(String fixture, String coordinate, Path jar, Consumer<ObjectNode> edit, TestKey... keys)
            throws IOException {
        String sha256 = ProofPin.sha256(Files.readAllBytes(jar));
        StringBuilder lines = new StringBuilder();
        for (ObjectNode statement : RecipeProofFixtures.statements(fixture)) {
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
