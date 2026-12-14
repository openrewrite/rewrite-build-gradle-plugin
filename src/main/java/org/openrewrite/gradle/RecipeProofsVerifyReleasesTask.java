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

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.artifacts.component.ComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.result.ResolvedArtifactResult;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.SetProperty;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks the signatures of the released recipe JARs a module's build reads: every JAR on its runtime class path whose
 * {@code META-INF/rewrite/proofs/index.json} lists laws, against Moderne's keys built into the plugin
 * ({@link ModerneKeys}) and any others {@link RecipeProofsExtension} trusts ({@link ReleaseSignatures}). A JAR whose
 * index has a {@code format} field carries recipe proofs of an earlier shape: it is skipped, and never fails the build.
 * <p>
 * For each such JAR it checks the current bundle of DSSE envelopes first, which CGP serves from its attestations path
 * ({@link RecipeProofsExtension#getAttestations()}) and signs again whenever Moderne rotates its key. Where CGP serves
 * none, or cannot be reached, it checks the bundle published beside the JAR, the original, as the fallback. Where a
 * build trusts no key at all (Moderne's turned off and none added), the task checks nothing. A bundle that does not verify fails the build. A JAR with laws and no bundle is
 * reported, and fails the build only where signatures are required.
 */
@DisableCachingByDefault(because = "Checks signatures against the keys trusted when it runs")
public abstract class RecipeProofsVerifyReleasesTask extends DefaultTask {

    /**
     * The JARs of the module's runtime class path, each with the component it comes from.
     */
    @Internal
    public abstract SetProperty<ResolvedArtifactResult> getRecipeJars();

    /**
     * The bundles of envelopes found beside the JARs that carry laws.
     */
    @Internal
    public abstract SetProperty<ResolvedArtifactResult> getEnvelopes();

    /**
     * The keys the build trusts besides Moderne's, each as its PEM.
     */
    @Input
    public abstract ListProperty<String> getTrustedKeys();

    /**
     * Whether Moderne's built-in keys are trusted as well.
     */
    @Input
    public abstract Property<Boolean> getTrustModerneKeys();

    /**
     * The base of the current bundles CGP serves.
     */
    @Input
    public abstract Property<URI> getAttestations();

    /**
     * Whether the build runs offline, in which case only the bundles beside the JARs are read.
     */
    @Input
    public abstract Property<Boolean> getOffline();

    @Input
    public abstract Property<Boolean> getRequireSignatures();

    @Override
    public String getDescription() {
        return "Verifies Moderne's signatures on the proofs of the released recipe JARs this module reads";
    }

    @Override
    public String getGroup() {
        return "OpenRewrite";
    }

    @TaskAction
    void verify() throws IOException {
        List<ReleaseSignatures.TrustedKey> keys = new ArrayList<>();
        if (getTrustModerneKeys().get()) {
            for (String pem : ModerneKeys.pems()) {
                keys.add(ReleaseSignatures.TrustedKey.parse(pem));
            }
        }
        for (String configured : getTrustedKeys().get()) {
            keys.add(ReleaseSignatures.TrustedKey.parse(configured));
        }
        if (keys.isEmpty()) {
            getLogger().info("No key is trusted (recipeProofs.trustModerneKeys is false and no trustedKey is named), so " +
                             "the signatures of released recipe JARs are not checked");
            return;
        }
        getLogger().info("Trusting {} key(s): {}", keys.size(),
                keys.stream().map(ReleaseSignatures.TrustedKey::id).toList());
        Map<ComponentIdentifier, ResolvedArtifactResult> beside = new HashMap<>();
        for (ResolvedArtifactResult envelope : getEnvelopes().get()) {
            beside.put(envelope.getId().getComponentIdentifier(), envelope);
        }
        List<String> problems = new ArrayList<>();
        int verified = 0;
        for (ResolvedArtifactResult jar : getRecipeJars().get()) {
            if (!(jar.getId().getComponentIdentifier() instanceof ModuleComponentIdentifier module)) {
                continue;
            }
            String coordinate = module.getGroup() + ":" + module.getModule() + ":" + module.getVersion();
            ReleaseSignatures.Carried carried = ReleaseSignatures.carried(jar.getFile().toPath());
            if (carried == ReleaseSignatures.Carried.EARLIER_PROOFS) {
                getLogger().info("{} carries recipe proofs of an earlier shape (its index.json has a format field), " +
                                 "whose signatures this plugin does not check", coordinate);
                continue;
            }
            if (carried != ReleaseSignatures.Carried.LAWS) {
                continue;
            }
            String name = module.getModule() + "-" + module.getVersion() + "." + ReleaseSignatures.BUNDLE_EXTENSION;
            Path bundle = current(module, name);
            String from = "the current signatures CGP serves";
            if (bundle == null && beside.containsKey(module)) {
                bundle = beside.get(module).getFile().toPath();
                from = "the signatures published beside the JAR";
            }
            if (bundle == null) {
                String missing = coordinate + " carries laws, and no signatures were published for it (" + name + ")";
                if (getRequireSignatures().get()) {
                    problems.add(missing + ".");
                } else {
                    getLogger().warn(missing + "; its proofs are not relied on as Moderne's.");
                }
                continue;
            }
            List<String> wrong = ReleaseSignatures.verify(coordinate, jar.getFile().toPath(), bundle, keys);
            if (wrong.isEmpty()) {
                getLogger().info("{}: {} verify", coordinate, from);
                verified++;
            } else {
                problems.add("The signatures of " + coordinate + " do not verify, as " + from + ":\n  - " +
                             String.join("\n  - ", wrong));
            }
        }
        if (!problems.isEmpty()) {
            throw new GradleException(String.join("\n\n", problems) + "\n\nDo not rely on the proofs these " +
                                      "releases carry, and tell Moderne, which signs recipe releases.");
        }
        getLogger().lifecycle("{} released recipe JAR(s) carry proofs that Moderne signed", verified);
    }

    /**
     * The current bundle of a release, read from the attestations base into the task's temporary directory, or null
     * where there is none or it cannot be read; then the bundle beside the JAR is checked instead.
     */
    private @Nullable Path current(ModuleComponentIdentifier module, String name) throws IOException {
        if (getOffline().get()) {
            return null;
        }
        URI base = getAttestations().get();
        if (!base.toString().endsWith("/")) {
            base = URI.create(base + "/");
        }
        URI uri = base.resolve(module.getGroup().replace('.', '/') + "/" + module.getModule() + "/" + module.getVersion() +
                               "/" + name);
        byte[] body;
        try {
            if ("file".equals(uri.getScheme())) {
                body = Files.readAllBytes(Path.of(uri));
            } else {
                HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                        .followRedirects(HttpClient.Redirect.NORMAL).build();
                HttpResponse<byte[]> response = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30)).GET()
                        .build(), HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() != 200) {
                    if (response.statusCode() != 404) {
                        getLogger().warn("{} answered {}; checking the signatures beside the JAR instead", uri,
                                response.statusCode());
                    }
                    return null;
                }
                body = response.body();
            }
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            getLogger().warn("{} cannot be read ({}); checking the signatures beside the JAR instead", uri, e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
        Path file = getTemporaryDir().toPath().resolve(name);
        Files.write(file, body);
        return file;
    }
}
