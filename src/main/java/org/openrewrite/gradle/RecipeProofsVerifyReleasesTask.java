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

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks the signatures of the released recipe JARs a module's build reads: every JAR on its runtime class path whose
 * {@code META-INF/rewrite/proofs/index.json} is of format 2, with the bundle of DSSE envelopes Moderne publishes beside
 * it ({@code <artifact>-<version>.jar.intoto.jsonl}), against the keys {@link RecipeProofsExtension} trusts
 * ({@link ReleaseSignatures}).
 * <p>
 * Without a trusted key the task checks nothing. A bundle that does not verify fails the build. A JAR with laws and no
 * bundle is reported, and fails the build only where signatures are required.
 */
@DisableCachingByDefault(because = "Checks signatures against the keys trusted on the day it runs")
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
     * The trusted keys, each as {@link RecipeProofsExtension#getTrustedKeys()} gives it.
     */
    @Input
    public abstract ListProperty<String> getTrustedKeys();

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
        if (getTrustedKeys().get().isEmpty()) {
            getLogger().info("No Moderne public key is configured (recipeProofs.trustedKey), so the signatures of " +
                             "released recipe JARs are not checked");
            return;
        }
        List<ReleaseSignatures.TrustedKey> keys = new ArrayList<>();
        for (String configured : getTrustedKeys().get()) {
            keys.add(ReleaseSignatures.TrustedKey.parse(configured));
        }
        Map<ComponentIdentifier, ResolvedArtifactResult> bundles = new HashMap<>();
        for (ResolvedArtifactResult envelope : getEnvelopes().get()) {
            bundles.put(envelope.getId().getComponentIdentifier(), envelope);
        }
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        List<String> problems = new ArrayList<>();
        int verified = 0;
        for (ResolvedArtifactResult jar : getRecipeJars().get()) {
            if (!(jar.getId().getComponentIdentifier() instanceof ModuleComponentIdentifier module) ||
                !ReleaseSignatures.carriesLaws(jar.getFile().toPath())) {
                continue;
            }
            String coordinate = module.getGroup() + ":" + module.getModule() + ":" + module.getVersion();
            ResolvedArtifactResult bundle = bundles.get(module);
            if (bundle == null) {
                String missing = coordinate + " carries laws, and no signatures were published beside it (" +
                                 module.getModule() + "-" + module.getVersion() + "." +
                                 ReleaseSignatures.BUNDLE_EXTENSION + ")";
                if (getRequireSignatures().get()) {
                    problems.add(missing + ".");
                } else {
                    getLogger().warn(missing + "; its proofs are not relied on as Moderne's.");
                }
                continue;
            }
            List<String> wrong = ReleaseSignatures.verify(coordinate, jar.getFile().toPath(), bundle.getFile().toPath(),
                    keys, today);
            if (wrong.isEmpty()) {
                verified++;
            } else {
                problems.add("The signatures of " + coordinate + " do not verify:\n  - " + String.join("\n  - ", wrong));
            }
        }
        if (!problems.isEmpty()) {
            throw new GradleException(String.join("\n\n", problems) + "\n\nDo not rely on the proofs these " +
                                      "releases carry, and tell Moderne, which signs recipe releases.");
        }
        getLogger().lifecycle("{} released recipe JAR(s) carry proofs that Moderne signed", verified);
    }
}
