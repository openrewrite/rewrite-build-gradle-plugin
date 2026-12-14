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

import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.ProviderFactory;

import javax.inject.Inject;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDate;

/**
 * The keys a build trusts to have signed the proofs of the released recipe JARs it reads, as
 * {@link RecipeProofsVerifyReleasesTask} checks them:
 * <pre>
 * recipeProofs {
 *     trustedKey(file("moderne-2026.pem"))                 // a PEM public key, ECDSA on P-256
 *     trustedKey(file("moderne-2025.pem"), "2027-01-31")   // trusted through this day, during a rotation
 *     requireSignatures = false
 * }
 * </pre>
 * No key is built in yet, so without one the task checks nothing. During a rotation Moderne signs each release with both
 * keys, and builds trust the old key until its last day.
 */
public abstract class RecipeProofsExtension {

    @Inject
    protected abstract ProviderFactory getProviders();

    /**
     * Each trusted key as its PEM, preceded by a line {@code Trusted-Through: yyyy-mm-dd} where it has a last day.
     */
    public abstract ListProperty<String> getTrustedKeys();

    /**
     * Whether a released JAR that carries laws must have its signatures published beside it. Defaults to false: such a
     * JAR without them is reported and passes.
     */
    public abstract Property<Boolean> getRequireSignatures();

    /**
     * Trusts the public key in a PEM file with no last day.
     */
    public void trustedKey(File pem) {
        getTrustedKeys().add(getProviders().provider(() -> read(pem)));
    }

    /**
     * Trusts the public key in a PEM file through a last day, {@code yyyy-mm-dd} in UTC.
     */
    public void trustedKey(File pem, String lastDay) {
        LocalDate day = LocalDate.parse(lastDay);
        getTrustedKeys().add(getProviders().provider(() -> "Trusted-Through: " + day + "\n" + read(pem)));
    }

    private static String read(File pem) {
        try {
            return Files.readString(pem.toPath(), StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
