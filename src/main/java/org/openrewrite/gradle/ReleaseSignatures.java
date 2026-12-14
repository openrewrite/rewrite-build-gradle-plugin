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

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Verifies the signatures Moderne publishes for a released recipe JAR whose {@code META-INF/rewrite/proofs/index.json}
 * lists laws, in format 3 or in format 2 ({@link RecipeLaws.Format}).
 * <p>
 * At release, Moderne fills in the subject of each unsigned statement the JAR carries with the released JAR's coordinate
 * and SHA-256, signs it in a DSSE envelope and publishes the envelopes as one file, {@code
 * <artifact>-<version>.jar.intoto.jsonl}: one envelope per line, one line per entry of the JAR's index, in its order. The
 * file is published beside the JAR, and CGP serves the current one, signed again whenever Moderne rotates its key, from
 * its attestations path. A line verifies when its payload type is in-toto's, one of its signatures verifies under a
 * trusted key (ECDSA on P-256 with SHA-256, over the DSSE pre-authentication encoding of the payload), its one subject
 * is the released JAR, by coordinate and SHA-256, and its statement is the one the JAR carries at that position, except
 * for the subject, of the predicate type its index's format lists. In a JAR of format 2 the blueprint inside the JAR must
 * also be the one the statement records; a JAR of format 3 has no blueprint.
 */
final class ReleaseSignatures {
    static final String PAYLOAD_TYPE = "application/vnd.in-toto+json";
    static final String BUNDLE_EXTENSION = "jar.intoto.jsonl";

    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    private ReleaseSignatures() {
    }

    /**
     * A public key Moderne signs with. Trust is the list of keys and nothing else: a key that leaked is removed from the
     * list outright, and a signature by it no longer verifies, whatever it signed and whenever. During a planned rotation
     * Moderne signs with the old and the new key until CGP has signed every release again with the new one.
     *
     * @param pem the key as a PEM {@code PUBLIC KEY}, an X.509 SubjectPublicKeyInfo
     */
    record TrustedKey(String pem) implements Serializable {

        /**
         * A key as the build configures it, refused unless it is an EC public key in PEM.
         */
        static TrustedKey parse(String configured) {
            TrustedKey key = new TrustedKey(configured.strip());
            key.publicKey();
            return key;
        }

        PublicKey publicKey() {
            String body = pem.replace("-----BEGIN PUBLIC KEY-----", "").replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s", "");
            try {
                return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(body)));
            } catch (GeneralSecurityException | IllegalArgumentException e) {
                throw new IllegalArgumentException("not an EC public key in PEM: " + e.getMessage(), e);
            }
        }

        /**
         * The key's identifier: the SHA-256 of its DER SubjectPublicKeyInfo, in lowercase hexadecimal.
         */
        String id() {
            return sha256(publicKey().getEncoded());
        }
    }

    /**
     * What is wrong with the signatures of a released JAR, its coordinate {@code group:artifact:version}, given a bundle
     * of envelopes published for it. Empty when every line verifies.
     */
    static List<String> verify(String coordinate, Path jar, Path bundle, List<TrustedKey> keys) throws IOException {
        List<String> problems = new ArrayList<>();
        List<JsonNode> statements = new ArrayList<>();
        List<byte[]> blueprints = new ArrayList<>();
        RecipeLaws.Format format;
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            JsonNode index = JSON.readTree(read(zip, RecipeLaws.PREFIX + RecipeProofsValidateTask.INDEX));
            format = RecipeLaws.Format.of(index);
            if (format == null) {
                problems.add("the JAR's index lists no laws in a format this plugin reads");
                return problems;
            }
            for (JsonNode entry : index.path("laws")) {
                statements.add(JSON.readTree(read(zip, entry.path("statement").path("file").asText())));
                if (format.blueprints()) {
                    blueprints.add(read(zip, entry.path("blueprint").path("file").asText()));
                }
            }
        }
        String jarSha256 = sha256(Files.readAllBytes(jar));
        List<String> lines = Files.readAllLines(bundle, StandardCharsets.UTF_8).stream().filter(l -> !l.isBlank()).toList();
        if (lines.size() != statements.size()) {
            problems.add("the bundle has " + lines.size() + " envelope(s), and the JAR's index lists " + statements.size() +
                         " law(s)");
            return problems;
        }
        for (int i = 0; i < lines.size(); i++) {
            String where = "envelope " + (i + 1);
            JsonNode envelope;
            try {
                envelope = JSON.readTree(lines.get(i));
            } catch (IOException e) {
                problems.add(where + " is not JSON");
                continue;
            }
            if (!PAYLOAD_TYPE.equals(envelope.path("payloadType").asText())) {
                problems.add(where + " has the payload type " + envelope.path("payloadType") + ", not " + PAYLOAD_TYPE);
                continue;
            }
            byte[] payload;
            try {
                payload = decode(envelope.path("payload").asText());
            } catch (IllegalArgumentException e) {
                problems.add(where + " has a payload that is not base64");
                continue;
            }
            if (!signed(envelope, payload, keys)) {
                problems.add(where + " has no signature that verifies under a trusted key");
                continue;
            }
            JsonNode signed = JSON.readTree(payload);
            JsonNode carried = statements.get(i);
            JsonNode subject = signed.path("subject");
            if (!subject.isArray() || subject.size() != 1 || !coordinate.equals(subject.get(0).path("name").asText()) ||
                !jarSha256.equals(subject.get(0).path("digest").path("sha256").asText())) {
                problems.add(where + " is about " + subject + ", not " + coordinate + " with the SHA-256 " + jarSha256);
            }
            if (!carried.path("_type").equals(signed.path("_type")) ||
                !carried.path("predicateType").equals(signed.path("predicateType")) ||
                !carried.path("predicate").equals(signed.path("predicate")) ||
                !format.predicateType.equals(signed.path("predicateType").asText())) {
                problems.add(where + " signs another statement than the JAR carries for " +
                             carried.path("predicate").path("evidence").path("recipe").asText());
            }
            if (format.blueprints()) {
                String blueprint = ProofPin.textSha256(blueprints.get(i));
                if (!blueprint.equals(signed.path("predicate").path("blueprint").path("sha256").asText())) {
                    problems.add(where + " records another blueprint than the JAR carries (its SHA-256 is " + blueprint + ")");
                }
            }
        }
        return problems;
    }

    /**
     * Whether one of an envelope's signatures verifies under a trusted key. A signature's keyid is a hint and decides
     * nothing; a key is trusted only for being configured.
     */
    private static boolean signed(JsonNode envelope, byte[] payload, List<TrustedKey> keys) {
        byte[] message = pae(PAYLOAD_TYPE, payload);
        for (JsonNode signature : envelope.path("signatures")) {
            byte[] sig;
            try {
                sig = decode(signature.path("sig").asText());
            } catch (IllegalArgumentException e) {
                continue;
            }
            for (TrustedKey key : keys) {
                if (verifies(key.publicKey(), message, sig)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean verifies(PublicKey key, byte[] message, byte[] sig) {
        try {
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(key);
            verifier.update(message);
            return verifier.verify(sig);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    /**
     * DSSE's pre-authentication encoding: {@code "DSSEv1" SP LEN(type) SP type SP LEN(body) SP body}, with each length
     * in bytes in ASCII decimal.
     */
    static byte[] pae(String type, byte[] body) {
        byte[] t = type.getBytes(StandardCharsets.UTF_8);
        byte[] head = ("DSSEv1 " + t.length + " " + type + " " + body.length + " ").getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[head.length + body.length];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(body, 0, out, head.length, body.length);
        return out;
    }

    /**
     * Whether a JAR carries laws, in an index of format 2 or 3.
     */
    static boolean carriesLaws(Path jar) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry(RecipeLaws.PREFIX + RecipeProofsValidateTask.INDEX);
            if (entry == null) {
                return false;
            }
            try (InputStream in = zip.getInputStream(entry)) {
                return RecipeLaws.Format.of(JSON.readTree(in)) != null;
            }
        } catch (IOException e) {
            return false;
        }
    }

    private static byte[] read(ZipFile zip, String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) {
            throw new IOException("the JAR has no " + name);
        }
        try (InputStream in = zip.getInputStream(entry)) {
            return in.readAllBytes();
        }
    }

    /**
     * Base64, standard or URL-safe, as DSSE allows either.
     */
    private static byte[] decode(String text) {
        return text.indexOf('-') >= 0 || text.indexOf('_') >= 0 ? Base64.getUrlDecoder().decode(text) :
                Base64.getDecoder().decode(text);
    }

    static String sha256(byte[] bytes) {
        return ProofPin.sha256(bytes);
    }
}
