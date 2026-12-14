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
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Real recipe laws with their evidence, in {@code src/test/resources/recipe-laws/}, and the published recipe JARs
 * whose class files they pin.
 * <p>
 * Each fixture holds the {@code META-INF/rewrite/proofs/} of one recipe module as rewrite-verification writes it: the
 * index and, for each recipe, the unsigned in-toto statement of its law with the recipe's evidence. The pins of the
 * class files are the ones recorded when the evidence was made, and the pins of the test sources are the SHA-256 of each
 * test at the commit the JAR was built from. The tests read the law names, recipes and pins from these files, so the
 * fixtures can be replaced by statements rewrite-verification writes again. The JARs themselves are resolved by this
 * build and read here as data; nothing in them is run.
 */
final class RecipeProofFixtures {
    static final String MIGRATE_JAVA = "rewrite-migrate-java-3.84.0";
    static final String STATIC_ANALYSIS = "rewrite-static-analysis-2.84.0";

    private static final ObjectMapper JSON = new ObjectMapper();

    private RecipeProofFixtures() {
    }

    /**
     * A fixture's {@code META-INF/rewrite/proofs/} directory.
     */
    static Path laws(String fixture) {
        URL index = RecipeProofFixtures.class.getClassLoader()
                .getResource("recipe-laws/" + fixture + "/META-INF/rewrite/proofs/index.json");
        try {
            return Path.of(Objects.requireNonNull(index, fixture).toURI()).getParent();
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The statements of a fixture, in the order its index lists them.
     */
    static List<ObjectNode> statements(String fixture) {
        Path laws = laws(fixture);
        List<ObjectNode> statements = new ArrayList<>();
        for (JsonNode entry : read(laws.resolve("index.json")).get("laws")) {
            String file = entry.get("statement").get("file").asText();
            statements.add((ObjectNode) read(laws.resolve(file.substring(file.lastIndexOf('/') + 1))));
        }
        return statements;
    }

    /**
     * The recipe each statement of a fixture is about, in the order its index lists them.
     */
    static List<String> recipes(String fixture) {
        return statements(fixture).stream()
                .map(statement -> statement.get("predicate").get("evidence").get("recipe").asText())
                .toList();
    }

    /**
     * The published JAR a fixture's statements pin.
     */
    static Path jar(String fixture) {
        String fixtures = Objects.requireNonNull(System.getProperty("org.openrewrite.gradle.recipeProofFixtures"),
                "the build names the fixture JARs in org.openrewrite.gradle.recipeProofFixtures");
        return Arrays.stream(fixtures.split(File.pathSeparator))
                .map(Path::of)
                .filter(jar -> jar.getFileName().toString().equals(fixture + ".jar"))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("No " + fixture + ".jar among " + fixtures));
    }

    static byte[] classFile(Path jar, String path) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = Objects.requireNonNull(zip.getEntry(path), path);
            try (InputStream in = zip.getInputStream(entry)) {
                return in.readAllBytes();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static JsonNode read(Path json) {
        try {
            return JSON.readTree(Files.readAllBytes(json));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
