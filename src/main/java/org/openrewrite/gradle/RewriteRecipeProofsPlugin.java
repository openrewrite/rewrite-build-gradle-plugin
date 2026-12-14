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

import com.github.jengelman.gradle.plugins.shadow.ShadowJavaPlugin;
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.dsl.DependencyHandler;
import org.gradle.api.artifacts.result.ResolvedArtifactResult;
import org.gradle.api.plugins.JavaBasePlugin;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.jvm.tasks.Jar;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Checks, as part of {@code check}, that the recipe proofs committed under
 * {@code src/main/resources/META-INF/rewrite/proofs/} still match the recipes they are about (see
 * {@link RecipeProofsValidateTask}), and that the released recipe JARs the module reads carry proofs Moderne signed,
 * against Moderne's keys built into the plugin and any others {@code recipeProofs} trusts (see
 * {@link RecipeProofsVerifyReleasesTask}).
 */
public class RewriteRecipeProofsPlugin implements Plugin<Project> {
    static final String ENVELOPES = "recipeProofEnvelopes";

    @Override
    public void apply(Project project) {
        TaskProvider<RecipeProofsValidateTask> recipeProofsValidate = project.getTasks().register("recipeProofsValidate", RecipeProofsValidateTask.class, task -> {
            task.getProofsDirectory().convention(project.getLayout().getProjectDirectory().dir("src/main/resources/META-INF/rewrite/proofs"));
            task.getProjectDirectory().convention(project.getLayout().getProjectDirectory());
            // The JAR that is published, as for the recipe marketplace tasks: its class files are the ones a
            // conclusion's pins were taken from
            if (project.getPlugins().hasPlugin(ShadowJavaPlugin.class)) {
                task.getRecipeJar().convention(project.getTasks().named(ShadowJavaPlugin.SHADOW_JAR_TASK_NAME, ShadowJar.class).flatMap(Jar::getArchiveFile));
            } else {
                task.getRecipeJar().convention(project.getTasks().named(JavaPlugin.JAR_TASK_NAME, Jar.class).flatMap(Jar::getArchiveFile));
            }
        });

        RecipeProofsExtension extension = project.getExtensions().create("recipeProofs", RecipeProofsExtension.class);
        extension.getRequireSignatures().convention(false);
        extension.getTrustModerneKeys().convention(true);
        extension.getAttestations().convention(RecipeProofsExtension.DEFAULT_ATTESTATIONS);
        boolean offline = project.getGradle().getStartParameter().isOffline();

        project.getPlugins().withType(JavaPlugin.class, javaPlugin -> {
            project.getTasks().named(JavaBasePlugin.CHECK_TASK_NAME).configure(check -> check.dependsOn(recipeProofsValidate));

            Configuration runtimeClasspath = project.getConfigurations().getByName(JavaPlugin.RUNTIME_CLASSPATH_CONFIGURATION_NAME);
            Provider<Set<ResolvedArtifactResult>> jars = runtimeClasspath.getIncoming().getArtifacts().getResolvedArtifacts();
            DependencyHandler dependencies = project.getDependencies();
            // The bundle of envelopes beside each released JAR that carries laws, looked for only where a key is trusted,
            // so that a build that checks nothing asks its repositories for nothing
            Provider<Boolean> checks = extension.getTrustModerneKeys().zip(extension.getTrustedKeys(),
                    (moderne, added) -> moderne || !added.isEmpty());
            Configuration envelopes = project.getConfigurations().create(ENVELOPES, c -> {
                c.setCanBeConsumed(false);
                c.setTransitive(false);
                c.getDependencies().addAllLater(project.provider(() -> checks.get() ?
                        bundlesOf(jars.get(), dependencies) : List.of()));
            });
            TaskProvider<RecipeProofsVerifyReleasesTask> verifyReleases = project.getTasks().register("recipeProofsVerifyReleases", RecipeProofsVerifyReleasesTask.class, task -> {
                task.getRecipeJars().set(project.provider(() -> checks.get() ?
                        jars.get() : Set.<ResolvedArtifactResult>of()));
                task.getEnvelopes().set(envelopes.getIncoming().artifactView(view -> view.lenient(true))
                        .getArtifacts().getResolvedArtifacts());
                task.getTrustedKeys().set(extension.getTrustedKeys());
                task.getTrustModerneKeys().set(extension.getTrustModerneKeys());
                task.getAttestations().set(extension.getAttestations());
                task.getOffline().set(offline);
                task.getRequireSignatures().set(extension.getRequireSignatures());
            });
            project.getTasks().named(JavaBasePlugin.CHECK_TASK_NAME).configure(check -> check.dependsOn(verifyReleases));
        });
    }

    /**
     * The bundle of envelopes beside each released JAR that carries laws, by the artifact notation
     * {@code group:artifact:version@jar.intoto.jsonl}.
     */
    private static List<Dependency> bundlesOf(Set<ResolvedArtifactResult> jars, DependencyHandler dependencies) {
        List<Dependency> bundles = new ArrayList<>();
        for (ResolvedArtifactResult jar : jars) {
            if (jar.getId().getComponentIdentifier() instanceof ModuleComponentIdentifier module &&
                ReleaseSignatures.carriesLaws(jar.getFile().toPath())) {
                bundles.add(dependencies.create(module.getGroup() + ":" + module.getModule() + ":" + module.getVersion() +
                                                "@" + ReleaseSignatures.BUNDLE_EXTENSION));
            }
        }
        return bundles;
    }
}
