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
import org.gradle.api.plugins.JavaBasePlugin;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.jvm.tasks.Jar;

/**
 * Checks, as part of {@code check}, that the recipe proof conclusions committed under
 * {@code src/main/resources/META-INF/rewrite/proofs/} still match the recipes they are about. See
 * {@link RecipeProofsValidateTask}.
 */
public class RewriteRecipeProofsPlugin implements Plugin<Project> {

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

        project.getPlugins().withType(JavaPlugin.class, javaPlugin ->
                project.getTasks().named(JavaBasePlugin.CHECK_TASK_NAME).configure(check -> check.dependsOn(recipeProofsValidate)));
    }
}
