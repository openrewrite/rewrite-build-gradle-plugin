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

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Moderne's public keys for recipe laws, built into the plugin as the resource {@value #RESOURCE}: the keys
 * {@link RecipeProofsVerifyReleasesTask} trusts unless a build sets {@code recipeProofs.trustModerneKeys = false}.
 * Rotation is a release of this plugin that changes the resource.
 */
final class ModerneKeys {
    static final String RESOURCE = "moderne-recipe-law-keys.pem";

    private static final Pattern PEM = Pattern.compile(
            "-----BEGIN PUBLIC KEY-----[A-Za-z0-9+/=\\s]+-----END PUBLIC KEY-----");

    private ModerneKeys() {
    }

    /**
     * Each built-in key as its PEM, in the resource's order.
     */
    static List<String> pems() {
        String text;
        try (InputStream in = ModerneKeys.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("the plugin has no resource " + RESOURCE);
            }
            text = new String(in.readAllBytes(), StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<String> pems = new ArrayList<>();
        Matcher m = PEM.matcher(text);
        while (m.find()) {
            pems.add(m.group() + "\n");
        }
        return pems;
    }
}
