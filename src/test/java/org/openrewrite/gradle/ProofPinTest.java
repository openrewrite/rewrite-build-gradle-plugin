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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.gradle.RecipeProofFixtures.MIGRATE_JAVA;
import static org.openrewrite.gradle.RecipeProofFixtures.STATIC_ANALYSIS;

class ProofPinTest {

    @ParameterizedTest
    @ValueSource(strings = {MIGRATE_JAVA, STATIC_ANALYSIS})
    void pinsEachClassAsItsStatementRecords(String fixture) throws Exception {
        Path jar = RecipeProofFixtures.jar(fixture);
        UnaryOperator<byte[]> writer = ProofPin.writer();
        for (JsonNode statement : RecipeProofFixtures.statements(fixture)) {
            JsonNode pins = statement.get("predicate").get("evidence").get("pins");
            // The JAR is the one the pins were taken from
            assertThat(ProofPin.sha256(Files.readAllBytes(jar))).isEqualTo(pins.get("jar").get("sha256").asText());
            for (JsonNode pinned : pins.get("plugin").get("classes")) {
                String path = pinned.get("class").asText();
                byte[] classFile = RecipeProofFixtures.classFile(jar, path);
                assertThat(ProofPin.sha256(writer.apply(classFile))).as(path).isEqualTo(pinned.get("sha256").asText());
                // The digest of the class file as it is, which a statement may record beside its pin
                if (pinned.has("plainSha256")) {
                    assertThat(ProofPin.sha256(classFile)).as(path).isEqualTo(pinned.get("plainSha256").asText());
                }
            }
        }
    }

    @Test
    void ignoresAChangedLineNumberButNotAChangedLiteral() throws Exception {
        UnaryOperator<byte[]> writer = ProofPin.writer();
        byte[] classFile = RecipeProofFixtures.classFile(RecipeProofFixtures.jar(STATIC_ANALYSIS),
          "org/openrewrite/staticanalysis/EqualsAvoidsNull.class");
        String pin = ProofPin.sha256(writer.apply(classFile));

        byte[] lineMoved = ClassFileBytes.withOneLineNumberChanged(classFile);
        assertThat(differingBytes(classFile, lineMoved)).isEqualTo(1);
        assertThat(ProofPin.sha256(writer.apply(lineMoved))).isEqualTo(pin);

        byte[] literalChanged = ClassFileBytes.withOneStringLiteralChanged(classFile);
        assertThat(differingBytes(classFile, literalChanged)).isEqualTo(1);
        assertThat(ProofPin.sha256(writer.apply(literalChanged))).isNotEqualTo(pin);
    }

    @Test
    void refusesAnAttributeAsmDoesNotKnow() {
        byte[] classFile = ClassFileBytes.withClassAttribute(
          RecipeProofFixtures.classFile(RecipeProofFixtures.jar(STATIC_ANALYSIS),
            "org/openrewrite/staticanalysis/EqualsAvoidsNull$1.class"),
          "NotAnAsmAttribute", new byte[]{1, 2, 3});

        assertThatThrownBy(() -> ProofPin.writer().apply(classFile))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("it has a NotAnAsmAttribute attribute, which ASM does not know");
    }

    @Test
    void writesWithTheAsmReleaseThePluginCarries() throws Exception {
        ClassLoader isolated = ProofPin.writer().getClass().getClassLoader();
        Class<?> classReader = Class.forName("org.objectweb.asm.ClassReader", false, isolated);

        // Not the ASM release on this test's classpath, which rewrite brings
        assertThat(classReader.getClassLoader()).isSameAs(isolated);
        assertThat(classReader).isNotSameAs(Class.forName("org.objectweb.asm.ClassReader"));
    }

    @Test
    void hashesTextWithItsLineEndingsMadeLf() {
        String lf = ProofPin.sha256("class ATest {\n}\n".getBytes(StandardCharsets.UTF_8));

        assertThat(ProofPin.textSha256("class ATest {\n}\n".getBytes(StandardCharsets.UTF_8))).isEqualTo(lf);
        assertThat(ProofPin.textSha256("class ATest {\r\n}\r\n".getBytes(StandardCharsets.UTF_8))).isEqualTo(lf);
        // A CR that no LF follows is kept, as Git keeps it
        assertThat(ProofPin.textSha256("class ATest {\r}\n".getBytes(StandardCharsets.UTF_8))).isNotEqualTo(lf);
        assertThat(ProofPin.textSha256("class BTest {\r\n}\r\n".getBytes(StandardCharsets.UTF_8))).isNotEqualTo(lf);
    }

    private static int differingBytes(byte[] a, byte[] b) {
        assertThat(b).hasSameSizeAs(a);
        int differing = 0;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) {
                differing++;
            }
        }
        return differing;
    }
}
