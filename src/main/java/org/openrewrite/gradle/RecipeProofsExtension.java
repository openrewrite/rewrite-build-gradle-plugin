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
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The keys a build trusts to have signed the proofs of the released recipe JARs it reads, and where the current
 * signatures are served, as {@link RecipeProofsVerifyReleasesTask} checks them. Moderne's public keys are built into
 * the plugin ({@link ModerneKeys}), so nothing needs configuring:
 * <pre>
 * recipeProofs {
 *     trustedKey(file("other.pem"))       // trusts a further PEM public key, ECDSA on P-256, beside Moderne's
 *     trustModerneKeys = true             // false trusts only the keys named with trustedKey
 *     attestations = uri("https://artifacts.codegenomeproject.org/attestations/")
 *     requireSignatures = false
 * }
 * </pre>
 * The keys trusted are Moderne's built-in keys, unless {@link #getTrustModerneKeys()} is false, plus every key named
 * with {@link #trustedKey(File)}. Without any, the task checks nothing. Trust is that list alone: a key that leaked is
 * removed from it, by a release of this plugin for Moderne's keys, and during a planned rotation Moderne signs with the
 * old and the new key until CGP has signed every release again with the new one.
 */
public abstract class RecipeProofsExtension {
    /**
     * Where CGP serves the current bundle of signatures of each release, in a Maven repository's layout. The path is
     * still to be fixed with CGP; this default is the one proposed.
     */
    public static final URI DEFAULT_ATTESTATIONS = URI.create("https://artifacts.codegenomeproject.org/attestations/");

    @Inject
    protected abstract ProviderFactory getProviders();

    /**
     * The keys a build trusts besides Moderne's, each as its PEM. Moderne's built-in keys are not in this list: they are
     * added when the task runs, unless {@link #getTrustModerneKeys()} is false, so that adding a key here can never
     * replace them.
     */
    public abstract ListProperty<String> getTrustedKeys();

    /**
     * Whether Moderne's public keys built into the plugin are trusted. Defaults to true.
     */
    public abstract Property<Boolean> getTrustModerneKeys();

    /**
     * The base of the current bundles: {@code <base><group path>/<artifact>/<version>/<artifact>-<version>.jar.intoto.jsonl}.
     * Checked before the bundle beside the JAR, which is the original and the fallback.
     */
    public abstract Property<URI> getAttestations();

    /**
     * Whether a released JAR that carries laws must have its signatures published. Defaults to false: such a JAR without
     * them is reported and passes.
     */
    public abstract Property<Boolean> getRequireSignatures();

    /**
     * Trusts the public key in a PEM file, beside Moderne's.
     */
    public void trustedKey(File pem) {
        getTrustedKeys().add(getProviders().provider(() -> {
            try {
                return Files.readString(pem.toPath(), StandardCharsets.US_ASCII);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }));
    }
}
