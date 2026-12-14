/*
 * Copyright 2023 the original author or authors.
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

import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.FAILED;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;
import static org.gradle.testkit.runner.TaskOutcome.UP_TO_DATE;

class RewriteRecipeLibraryPluginTest {
    @TempDir
    File projectDir;

    private File settingsFile;
    private File buildFile;

    @BeforeEach
    void setup() {
        settingsFile = new File(projectDir, "settings.gradle");
        buildFile = new File(projectDir, "build.gradle");
    }

    @Test
    void replaceWithNewerDependency() throws Exception {
        writeFile(settingsFile, "rootProject.name = 'my-project'");
        File cp = new File(projectDir, "src/main/resources/META-INF/rewrite/classpath");
        assertThat(cp.mkdirs()).isTrue();
        writeFile(new File(cp, "spring-boot-actuator-2.2.11.RELEASE.jar"), "test");
        writeFile(new File(cp, "spring-web-6.0.4.jar"), "test");

        //language=groovy
        String buildFileContent = """
                plugins {
                    id 'org.openrewrite.build.recipe-library'
                }
                                
                version = '1.0'
                                
                recipeDependencies {
                    parserClasspath 'org.springframework.boot:spring-boot-actuator:2.+'
                }
                """;

        writeFile(buildFile, buildFileContent);

        BuildResult result = GradleRunner.create()
                .withProjectDir(projectDir)
                .withArguments("downloadRecipeDependencies", "--stacktrace", "--warning-mode=fail")
                .withPluginClasspath()
                .withDebug(true)
                .build();

        assertThat(requireNonNull(result.task(":downloadRecipeDependencies")).getOutcome()).isEqualTo(SUCCESS);
        String[] list = cp.list();
        assertThat(list).isNotNull();
        assertThat(list.length).isEqualTo(2);
        boolean foundSpringBootActuator = false;
        boolean foundSpringWeb = false;
        for (String s : list) {
            if (s.startsWith("spring-boot-actuator")) {
                foundSpringBootActuator = true;
            } else if (s.startsWith("spring-web")) {
                foundSpringWeb = true;
            }
        }
        assertThat(foundSpringBootActuator).isTrue();
        assertThat(foundSpringWeb).isTrue();
    }

    @Test
    void parserClasspathDependencies() throws Exception {
        writeFile(settingsFile, "rootProject.name = 'my-project'");
        File cp = new File(projectDir, "src/main/resources/META-INF/rewrite/classpath");
        assertThat(cp.mkdirs()).isTrue();

        //language=groovy
        String buildFileContent = """
                plugins {
                    id 'org.openrewrite.build.recipe-library'
                }
                version = '1.0'
                recipeDependencies {
                    parserClasspath 'com.google.guava:guava:30.1-jre'
                    parserClasspath 'com.google.guava:guava:31.1-jre'
                }
                """;

        writeFile(buildFile, buildFileContent);

        BuildResult result = GradleRunner.create()
                .withProjectDir(projectDir)
                .withArguments("downloadRecipeDependencies", "--stacktrace", "--warning-mode=fail")
                .withPluginClasspath()
                .withDebug(true)
                .build();

        assertThat(requireNonNull(result.task(":downloadRecipeDependencies")).getOutcome()).isEqualTo(SUCCESS);

        assertThat(cp.list()).containsExactlyInAnyOrder("guava-30.1-jre.jar", "guava-31.1-jre.jar");
    }

    @Test
    void addsRewriteJava25ParserToTestsAlignedByRewriteBom() throws Exception {
        assertThat(testRuntimeDependencies("implementation platform('org.openrewrite:rewrite-bom:8.0.0')"))
          .contains("org.openrewrite:rewrite-java-25");
    }

    @Test
    void noRewriteJava25ParserWithoutRewriteBom() throws Exception {
        assertThat(testRuntimeDependencies("implementation 'org.openrewrite:rewrite-yaml:8.0.0'"))
          .doesNotContain("org.openrewrite:rewrite-java-25");
    }

    @Test
    void handsTestsTheToolingPluginAtTheModelsVersion() throws Exception {
        File repository = new File(projectDir, "repository");
        publish(repository, "model", "1.0.0", "1.0.0", "");
        publish(repository, "plugin", "1.0.0", "1.0.0", "model");
        publish(repository, "plugin", "1.1.0", "1.1.0", "model");

        assertThat(toolingPluginClasspath("1.0.0")).containsExactlyInAnyOrder("plugin-1.0.0.jar", "model-1.0.0.jar");
    }

    @Test
    void handsTestsTheToolingPluginSnapshotWhenTheModelIsPinnedToATimestamp() throws Exception {
        File repository = new File(projectDir, "repository");
        publish(repository, "model", "1.0.0-SNAPSHOT", "1.0.0-20261104.000001-1", "");
        publish(repository, "plugin", "1.0.0-SNAPSHOT", "1.0.0-20261104.000002-2", "");

        assertThat(toolingPluginClasspath("1.0.0-20261104.000001-1")).containsExactly("plugin-1.0.0-20261104.000002-2.jar");
    }

    @Test
    void buildScriptSetsTheToolchain() throws Exception {
        writeFile(settingsFile, "rootProject.name = 'my-project'");
        //language=groovy
        writeFile(buildFile, """
                plugins {
                    id 'org.openrewrite.build.recipe-library-base'
                }
                java {
                    toolchain {
                        languageVersion = JavaLanguageVersion.of(17)
                    }
                }
                tasks.register('printToolchain') {
                    def languageVersion = java.toolchain.languageVersion
                    doLast {
                        println "TOOLCHAIN=${languageVersion.get()}"
                    }
                }
                """);

        assertThat(GradleRunner.create()
                .withProjectDir(projectDir)
                .withArguments("printToolchain", "--stacktrace")
                .withPluginClasspath()
                .build()
                .getOutput())
          .contains("TOOLCHAIN=17");
    }

    private List<String> toolingPluginClasspath(String modelVersion) throws IOException {
        writeFile(settingsFile, "rootProject.name = 'my-project'");
        //language=groovy
        writeFile(buildFile, """
                plugins {
                    id 'org.openrewrite.build.recipe-library-base'
                }
                repositories {
                    maven { url = file('repository') }
                }
                dependencies {
                    testImplementation 'org.openrewrite.gradle.tooling:model:%s'
                }
                tasks.register('printToolingPluginClasspath') {
                    doLast {
                        def property = '-Dorg.openrewrite.gradle.local.use-embedded-classpath='
                        def manifest = tasks.test.allJvmArgs.find { it.startsWith(property) }.substring(property.length())
                        new File(manifest).eachLine { println "TOOLING_PLUGIN_CLASSPATH=${new File(it).name}" }
                    }
                }
                """.formatted(modelVersion));

        return GradleRunner.create()
                .withProjectDir(projectDir)
                .withArguments("printToolingPluginClasspath", "--stacktrace")
                .withPluginClasspath()
                .build()
                .getOutput()
                .lines()
                .filter(line -> line.startsWith("TOOLING_PLUGIN_CLASSPATH="))
                .map(line -> line.substring("TOOLING_PLUGIN_CLASSPATH=".length()))
                .toList();
    }

    private static void publish(File repository, String artifactId, String version, String fileVersion,
                                String dependsOn) throws IOException {
        File artifact = new File(repository, "org/openrewrite/gradle/tooling/" + artifactId);
        File directory = new File(artifact, version);
        assertThat(directory.mkdirs()).isTrue();
        String versions = Arrays.stream(requireNonNull(artifact.listFiles(File::isDirectory)))
          .map(published -> "<version>" + published.getName() + "</version>")
          .collect(joining());
        Files.writeString(new File(artifact, "maven-metadata.xml").toPath(), """
                <metadata>
                  <groupId>org.openrewrite.gradle.tooling</groupId><artifactId>%s</artifactId>
                  <versioning><versions>%s</versions></versioning>
                </metadata>""".formatted(artifactId, versions));
        if (!version.equals(fileVersion)) {
            String[] timestampAndBuild = fileVersion.substring(version.length() - "SNAPSHOT".length()).split("-");
            Files.writeString(new File(directory, "maven-metadata.xml").toPath(), """
                    <metadata>
                      <groupId>org.openrewrite.gradle.tooling</groupId><artifactId>%s</artifactId><version>%s</version>
                      <versioning>
                        <snapshot><timestamp>%s</timestamp><buildNumber>%s</buildNumber></snapshot>
                        <snapshotVersions>
                          <snapshotVersion><extension>jar</extension><value>%s</value></snapshotVersion>
                          <snapshotVersion><extension>pom</extension><value>%s</value></snapshotVersion>
                        </snapshotVersions>
                      </versioning>
                    </metadata>""".formatted(artifactId, version, timestampAndBuild[0], timestampAndBuild[1],
                    fileVersion, fileVersion));
        }
        String dependencies = dependsOn.isEmpty() ? "" : """
                <dependencies><dependency>
                  <groupId>org.openrewrite.gradle.tooling</groupId><artifactId>%s</artifactId><version>%s</version>
                </dependency></dependencies>""".formatted(dependsOn, version);
        Files.writeString(new File(directory, artifactId + "-" + fileVersion + ".pom").toPath(), """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>org.openrewrite.gradle.tooling</groupId><artifactId>%s</artifactId><version>%s</version>
                  %s
                </project>""".formatted(artifactId, version, dependencies));
        Files.write(new File(directory, artifactId + "-" + fileVersion + ".jar").toPath(), new byte[0]);
    }

    private String testRuntimeDependencies(String dependency) throws IOException {
        writeFile(settingsFile, "rootProject.name = 'my-project'");
        //language=groovy
        writeFile(buildFile, """
                plugins {
                    id 'org.openrewrite.build.recipe-library-base'
                }
                dependencies {
                    %s
                }
                tasks.register('printTestRuntimeDependencies') {
                    def dependencies = configurations.testRuntimeClasspath.incoming.dependencies
                    doLast {
                        dependencies.each { println "TEST_RUNTIME=${it.group}:${it.name}" }
                    }
                }
                """.formatted(dependency));

        return GradleRunner.create()
                .withProjectDir(projectDir)
                .withArguments("printTestRuntimeDependencies", "--stacktrace")
                .withPluginClasspath()
                .build()
                .getOutput();
    }

    @Test
    void licenseCheckSkipsProofConclusionsButNotJavaSources() throws Exception {
        writeFile(settingsFile, "rootProject.name = 'my-project'");
        //language=groovy
        writeFile(buildFile, """
                plugins {
                    id 'org.openrewrite.build.recipe-library'
                }
                version = '1.0'
                """);
        File gradleDir = new File(projectDir, "gradle");
        assertThat(gradleDir.mkdirs()).isTrue();
        writeFile(new File(gradleDir, "licenseHeader.txt"), "Copyright the original author or authors.");
        // Real statements of laws and their index, which as JSON cannot hold a header
        File proofs = new File(projectDir, "src/main/resources/META-INF/rewrite/proofs");
        assertThat(proofs.mkdirs()).isTrue();
        File[] fixtures = requireNonNull(RecipeProofFixtures.laws(RecipeProofFixtures.STATIC_ANALYSIS).toFile().listFiles());
        for (File fixture : fixtures) {
            Files.copy(fixture.toPath(), new File(proofs, fixture.getName()).toPath());
        }

        BuildResult result = GradleRunner.create()
                .withProjectDir(projectDir)
                .withArguments("licenseMain", "--stacktrace")
                .withPluginClasspath()
                .withDebug(true)
                .build();

        assertThat(requireNonNull(result.task(":licenseMain")).getOutcome()).isIn(SUCCESS, UP_TO_DATE);

        File source = new File(projectDir, "src/main/java/org/example/NoHeader.java");
        assertThat(source.getParentFile().mkdirs()).isTrue();
        writeFile(source, """
                package org.example;

                class NoHeader {
                }
                """);

        result = GradleRunner.create()
                .withProjectDir(projectDir)
                .withArguments("licenseMain", "--stacktrace")
                .withPluginClasspath()
                .withDebug(true)
                .buildAndFail();

        assertThat(requireNonNull(result.task(":licenseMain")).getOutcome()).isEqualTo(FAILED);
        assertThat(result.getOutput())
                .contains("Missing header in: ")
                .contains("NoHeader.java")
                .doesNotContain(".json");
    }

    private void writeFile(File destination, String content) throws IOException {
        Files.write(destination.toPath(), content.getBytes());
    }
}
