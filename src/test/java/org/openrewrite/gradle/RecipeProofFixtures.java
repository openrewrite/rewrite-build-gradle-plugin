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
 * Real recipe proof conclusions, in {@code src/test/resources/recipe-proofs/}, and the published recipe JARs they
 * were made from.
 * <p>
 * Each fixture holds the conclusions of one recipe JAR as it would carry them, cut to the recipe and its pins: the
 * pins of the class files are the ones recorded when the conclusions were made, and the pins of the test sources are
 * the SHA-256 of each test at the commit the JAR was built from. The JARs themselves are resolved by this build and
 * read here as data; nothing in them is run.
 */
final class RecipeProofFixtures {
    static final String MIGRATE_JAVA = "rewrite-migrate-java-3.84.0";
    static final String STATIC_ANALYSIS = "rewrite-static-analysis-2.84.0";

    private static final ObjectMapper JSON = new ObjectMapper();

    private RecipeProofFixtures() {
    }

    static Path proofs(String fixture) {
        return directory("recipe-proofs/", fixture);
    }

    /**
     * The same recipes' laws with their evidence, in the format whose index is of format 2, as rewrite-verification
     * re-issued them on 14 December 2026 from the conclusions of format 1 (their pins are the same), and as
     * rewrite-static-analysis 2.85.3 and rewrite-migrate-java 3.86.3 released them: each statement of
     * {@code recipe-law/v1} with its blueprint.
     */
    static Path laws(String fixture) {
        return laws(fixture, RecipeLaws.Format.LAWS_WITH_BLUEPRINTS);
    }

    /**
     * The same laws in a format: format 2 ({@link #laws(String)}), or format 3, each statement of {@code recipe-law/v2}
     * alone with its witnesses' code, as rewrite-verification wrote them again later on 14 December 2026.
     */
    static Path laws(String fixture, RecipeLaws.Format format) {
        return directory(format.blueprints() ? "recipe-laws/" : "recipe-laws-format-3/", fixture);
    }

    private static Path directory(String root, String fixture) {
        URL index = RecipeProofFixtures.class.getClassLoader()
                .getResource(root + fixture + "/META-INF/rewrite/proofs/index.json");
        try {
            return Path.of(Objects.requireNonNull(index, fixture).toURI()).getParent();
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The conclusions of a fixture, in the order its index lists them.
     */
    static List<JsonNode> conclusions(String fixture) {
        Path proofs = proofs(fixture);
        List<JsonNode> conclusions = new ArrayList<>();
        for (JsonNode entry : read(proofs.resolve("index.json")).get("conclusions")) {
            String file = entry.get("file").asText();
            conclusions.add(read(proofs.resolve(file.substring(file.lastIndexOf('/') + 1))));
        }
        return conclusions;
    }

    /**
     * The published JAR a fixture's conclusions were made from.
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
