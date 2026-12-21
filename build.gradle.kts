@file:Suppress("UnstableApiUsage")

import nl.javadude.gradle.plugins.license.LicenseExtension
import java.util.*

plugins {
    `java-gradle-plugin`
    `maven-publish`
    id("com.netflix.nebula.release") version "21.0.2"
    id("org.owasp.dependencycheck") version "latest.release"
    id("com.netflix.nebula.maven-resolved-dependencies") version "latest.release"
    id("com.netflix.nebula.maven-apache-license") version "latest.release"
    id("com.github.hierynomus.license") version "0.16.1"
}

group = "org.openrewrite"
description = "Eliminate Tech-Debt. At build time."

configure<nebula.plugin.release.git.base.ReleasePluginExtension> {
    defaultVersionStrategy = nebula.plugin.release.NetflixOssStrategies.SNAPSHOT(project)
}

configure<org.owasp.dependencycheck.gradle.extension.DependencyCheckExtension> {
    analyzers.assemblyEnabled = false
    analyzers.nodeAudit { enabled = false }
    analyzers.nodePackage { enabled = false }
    failBuildOnCVSS = System.getenv("FAIL_BUILD_ON_CVSS")?.toFloatOrNull() ?: 9.0F
    format = System.getenv("DEPENDENCY_CHECK_FORMAT") ?: "HTML"
    nvd.apiKey = System.getenv("NVD_API_KEY")
    analyzers.centralEnabled = System.getenv("CENTRAL_ANALYZER_ENABLED").toBoolean()
    analyzers.ossIndex.username = System.getenv("OSSINDEX_USERNAME")
    analyzers.ossIndex.password = System.getenv("OSSINDEX_PASSWORD")
    suppressionFile = "suppressions.xml"
}

java {
    withSourcesJar()
    withJavadocJar()
}

gradlePlugin {
    plugins {
        create("build-language-library") {
            id = "org.openrewrite.build.language-library"
            displayName = "Rewrite language library"
            description = "Core language module"
            implementationClass = "org.openrewrite.gradle.RewriteLanguageLibraryPlugin"
        }
        create("build-recipe-library-base") {
            id = "org.openrewrite.build.recipe-library-base"
            displayName = "Rewrite recipe library base"
            description =
                "Builds recipe libraries with the minimum of opinions or conventions about any other aspect of the build. " +
                        "Does not configure artifact repositories or publishing. " +
                        "Use org.openrewrite.build.recipe-library if you want to build a recipe library as OSS."
            implementationClass = "org.openrewrite.gradle.RewriteRecipeLibraryBasePlugin"
        }
        create("build-recipe-marketplace") {
            id = "org.openrewrite.build.recipe-marketplace"
            displayName = "Rewrite recipe marketplace"
            description = "Provides tasks for generating and validating recipes.csv for the recipe marketplace"
            implementationClass = "org.openrewrite.gradle.RewriteRecipeMarketplacePlugin"
        }
        create("build-recipe-repositories") {
            id = "org.openrewrite.build.recipe-repositories"
            displayName = "Rewrite recipe repositories"
            description =
                "Configures the repositories that OpenRewrite modules in open source draw dependencies from: " +
                        "the Code Genome Project for org.openrewrite and io.moderne artifacts, Maven Central for the rest. "
            implementationClass = "org.openrewrite.gradle.RewriteDependencyRepositoriesPlugin"
        }
        create("build-recipe-library") {
            id = "org.openrewrite.build.recipe-library"
            displayName = "Rewrite recipe library"
            description =
                "Builds recipe libraries with all the conventions and configuration used in OpenRewrite repositories. " +
                        "Includes conventions around which repositories to draw from and publish to. " +
                        "Use org.openrewrite.build.recipe-library-base if you want to build a private recipe library."
            implementationClass = "org.openrewrite.gradle.RewriteRecipeLibraryPlugin"
        }
        create("build-java-base") {
            id = "org.openrewrite.build.java-base"
            displayName = "Rewrite Java"
            description = "A module that is built with Java but does not publish artifacts"
            implementationClass = "org.openrewrite.gradle.RewriteJavaPlugin"
        }
        create("build-publish") {
            id = "org.openrewrite.build.publish"
            displayName = "Rewrite Maven publishing"
            description = "Configures publishing to Maven repositories"
            implementationClass = "org.openrewrite.gradle.RewritePublishPlugin"
        }
        create("build-publish-cgp") {
            id = "org.openrewrite.build.publish-cgp"
            displayName = "Rewrite Code Genome Project publishing"
            description = "Publishes recipe artifacts to the Code Genome Project"
            implementationClass = "org.openrewrite.gradle.RewriteCgpPublishPlugin"
        }
        create("build-shadow") {
            id = "org.openrewrite.build.shadow"
            displayName = "Rewrite shadow configuration"
            description = "Configures the Gradle Shadow plugin to replace the normal jar task output with " +
                    "the shaded jar without a classifier"
            implementationClass = "org.openrewrite.gradle.RewriteShadowPlugin"
        }
        create("build-metadata") {
            id = "org.openrewrite.build.metadata"
            displayName = "Rewrite metadata configuration"
            description = "Contacts and SCM data"
            implementationClass = "org.openrewrite.gradle.RewriteMetadataPlugin"
        }
        create("build-java8-text-blocks") {
            id = "org.openrewrite.build.java8-text-blocks"
            displayName = "Java 8 text blocks"
            description = "Text blocks compiled to Java 8 bytecode"
            implementationClass = "org.openrewrite.gradle.RewriteJava8TextBlocksPlugin"
        }
        create("build-root") {
            id = "org.openrewrite.build.root"
            displayName = "Rewrite root"
            description = "Configures the root project"
            implementationClass = "org.openrewrite.gradle.RewriteRootProjectPlugin"
        }
        create("moderne-source-available-license") {
            id = "org.openrewrite.build.moderne-source-available-license"
            displayName = "Moderne Source Available License"
            description = "Applies the MSAL to the project"
            implementationClass = "org.openrewrite.gradle.ModerneSourceAvailableLicensePlugin"
        }
        create("moderne-proprietary-license") {
            id = "org.openrewrite.build.moderne-proprietary-license"
            displayName = "Moderne Proprietary License"
            description = "Applies the Moderne Proprietary License to the project"
            implementationClass = "org.openrewrite.gradle.ModerneProprietaryLicensePlugin"
        }
    }
}

val codegenomeUsername = providers.gradleProperty("codegenomeUsername").getOrElse("")
val codegenomePassword = providers.gradleProperty("codegenomePassword").getOrElse("")

repositories {
    mavenLocal()
    maven {
        name = "codegenome"
        url = uri("https://artifacts.codegenomeproject.org/maven")
        if (codegenomeUsername.isNotEmpty() && codegenomePassword.isNotEmpty()) {
            credentials {
                username = codegenomeUsername
                password = codegenomePassword
            }
        }
        content {
            includeGroupAndSubgroups("org.openrewrite")
            includeGroupAndSubgroups("io.moderne")
            // The Backpatch Alliance's backpatches that CGP's own artifacts depend on, which it serves
            includeVersionByRegex(".*", ".*", ".*-backpatch-.*")
        }
    }
    // The plugin portal proxies Maven Central, so it needs the same exclusion to keep these groups on CGP
    gradlePluginPortal {
        (this as MavenArtifactRepository).content {
            excludeGroupAndSubgroups("org.openrewrite")
            excludeGroupAndSubgroups("io.moderne")
        }
    }
    mavenCentral {
        content {
            excludeGroupAndSubgroups("org.openrewrite")
            excludeGroupAndSubgroups("io.moderne")
        }
    }
}

// Mirrors RewriteMavenCentralMirrorPlugin, which this build cannot apply to itself: the mirror CI names, or else CGP's
// Maven cache, read with the CGP credentials above
val ciMirrorUrl = providers.environmentVariable("MAVEN_CENTRAL_MIRROR_URL").getOrElse("")
val ciMirrorUsername = providers.environmentVariable("MAVEN_CENTRAL_MIRROR_USERNAME").getOrElse("")
val ciMirrorPassword = providers.environmentVariable("MAVEN_CENTRAL_MIRROR_PASSWORD").getOrElse("")
val ciNamesMirror = ciMirrorUrl.isNotEmpty() && ciMirrorUsername.isNotEmpty() && ciMirrorPassword.isNotEmpty()
val mirrorUrl = if (ciNamesMirror) ciMirrorUrl else "https://artifacts.codegenomeproject.org/maven-public/"
// The portal's own repository beside maven-public, whose version lists are Central's for a plugin both list
val pluginPortalMirrorUrl = mirrorUrl.replace(Regex("/maven-public/?$"), "/gradle-plugins/")
val mirrorUsername = if (ciNamesMirror) ciMirrorUsername else codegenomeUsername
val mirrorPassword = if (ciNamesMirror) ciMirrorPassword else codegenomePassword
if (mirrorUsername.isNotEmpty() && mirrorPassword.isNotEmpty()) {
    repositories.withType<MavenArtifactRepository>().configureEach {
        // The plugin portal answers for anything it does not host with a redirect to Maven Central
        if (url.host in setOf("repo.maven.apache.org", "repo1.maven.org", "plugins.gradle.org")) {
            setUrl(if (url.host == "plugins.gradle.org") pluginPortalMirrorUrl else mirrorUrl)
            credentials {
                username = mirrorUsername
                password = mirrorPassword
            }
            mavenContent { releasesOnly() }
        }
    }
    // As RewriteJavaPlugin does, which is how the builds these tests launch come to be mirrored too
    tasks.withType<Test>().configureEach {
        environment("MAVEN_CENTRAL_MIRROR_URL", mirrorUrl)
        environment("MAVEN_CENTRAL_MIRROR_USERNAME", mirrorUsername)
        environment("MAVEN_CENTRAL_MIRROR_PASSWORD", mirrorPassword)
    }
}

configurations.all {
    resolutionStrategy {
        cacheChangingModulesFor(0, TimeUnit.SECONDS)
        cacheDynamicVersionsFor(0, TimeUnit.SECONDS)
        if (name.startsWith("test")) {
            eachDependency {
                if (requested.name == "groovy-xml") {
                    useVersion("3.0.9")
                }
            }
        }
    }
}

tasks.named<JavaCompile>("compileJava") {
    options.release.set(17)
}

val rewriteVersion = if (hasProperty("releasing")) "latest.release" else "latest.integration"

dependencies {
    implementation("org.openrewrite:rewrite-java:${rewriteVersion}")
    implementation("org.openrewrite:rewrite-core:${rewriteVersion}")
    implementation("org.openrewrite:rewrite-maven:${rewriteVersion}")

    compileOnly("org.projectlombok:lombok:latest.release")
    annotationProcessor("org.projectlombok:lombok:latest.release")

    implementation("org.apache.ivy:ivy:2.6.0")
    implementation("org.apache.maven:maven-plugin-api:3.9.14")
    implementation("gradle.plugin.com.hierynomus.gradle.plugins:license-gradle-plugin:latest.release")
    implementation("com.github.jk1:gradle-license-report:1.16")
    implementation("org.owasp:dependency-check-gradle:latest.release") {
        exclude(group = "org.apache.lucene", module = "lucene-facet") // 9.12.3 Brings in a vulnerability
    }
    implementation("com.netflix.nebula.contacts:com.netflix.nebula.contacts.gradle.plugin:latest.release")
    implementation("com.netflix.nebula.info:com.netflix.nebula.info.gradle.plugin:latest.release")
    implementation("com.netflix.nebula.release:com.netflix.nebula.release.gradle.plugin:21.0.2")
    implementation("com.netflix.nebula:nebula-publishing-plugin:latest.release")
    implementation("com.netflix.nebula:nebula-project-plugin:latest.release")
    implementation("com.gradleup.shadow:com.gradleup.shadow.gradle.plugin:9.0.0-beta7") // Latest supporting Java 8
    implementation("org.gradle:test-retry-gradle-plugin:latest.release")

    implementation("org.jspecify:jspecify:1.0.0")
    implementation(platform("com.fasterxml.jackson:jackson-bom:2.21.8"))
    implementation("com.fasterxml.jackson.core:jackson-core")
    implementation("com.fasterxml.jackson.core:jackson-databind")
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml")

    testImplementation(platform("org.junit:junit-bom:5.+"))
    testImplementation("org.junit.jupiter:junit-jupiter-api")
    testImplementation("org.junit.jupiter:junit-jupiter-params")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.assertj:assertj-core:latest.release")

    testImplementation(gradleTestKit())

    constraints {
        implementation("com.google.guava:guava:33.8.0-jre") {
            because("CVE-2026-102554, fixed in Guava 33.7.2")
        }
        implementation("commons-codec:commons-codec:1.23.0") {
            because("CVE-2026-119078: dependency-check-core 13.1.0 still brings 1.17.1")
        }
        implementation("org.jsoup:jsoup:1.24.1") {
            because("CVE-2026-75140, fixed in jsoup 1.23.2")
        }
        implementation("com.mycila:license-maven-plugin") {
            version { strictly("4.0") }
            because("license-gradle-plugin 0.16.1 resolves 3.0, whose Document needs Spring's " +
                    "PropertyPlaceholderHelper; 4.0 needs no Spring. 4.6 takes a Charset where 0.16.1 " +
                    "passes a String to Document's constructor, so this is an upper bound too.")
        }
        implementation("com.squareup.moshi:moshi:1.15.2") {
            because("CVE-2023-3635: gradle-dependency-lock-plugin still pins moshi 1.12.0, which brings okio 2.10.0")
        }
        implementation("org.apache.maven:maven-settings:3.9.6") {
            because("CVE-2021-26291")
        }
        implementation("org.apache.maven:maven-core:3.9.6") {
            because("CVE-2021-26291")
        }
        implementation("com.h2database:h2:2.2.224") {
            because("CVE-2022-45868")
        }
        implementation("org.jdom:jdom2:2.0.6.1") {
            because("CVE-2021-33813")
        }
        implementation("org.codehaus.plexus:plexus-xml:4.0.3") {
            because("CVE-2022-4244, CVE-2022-4245")
        }
        implementation("org.codehaus.plexus:plexus-utils:4.0.3") {
            because("CVE-2022-4244, CVE-2022-4245")
        }
        implementation("org.apache.httpcomponents.client5:httpclient5:5.6.4") {
            because("CVE-2026-40542, CVE-2026-64607")
        }
        implementation("com.fasterxml.jackson:jackson-bom:2.22.4") {
            because("CVE-2026-110879: open-vulnerability-clients brings the 2.22 line, which outranks our 2.21 platform")
        }
        implementation("org.apache.httpcomponents.client5:httpclient5-cache:5.6.4") {
            because("CVE-2026-40542, CVE-2026-64607")
        }
        implementation("org.apache.httpcomponents.core5:httpcore5:5.4.3") {
            because("CVE-2026-54399")
        }
        implementation("org.apache.httpcomponents.core5:httpcore5-h2:5.4.3") {
            because("CVE-2026-54399")
        }
        implementation("org.apache.logging.log4j:log4j-api:2.25.5") {
            because("CVE-2026-34477, CVE-2026-34479, CVE-2026-49844")
        }
        implementation("org.apache.logging.log4j:log4j-core:2.25.5") {
            because("CVE-2026-34478, CVE-2026-34479, CVE-2026-34480, CVE-2025-68161, CVE-2026-34477, CVE-2026-49844")
        }
        implementation("org.apache.ant:ant:1.10.18") {
            because("CVE-2026-78254")
        }
        implementation("org.apache.ant:ant-launcher:1.10.18") {
            because("CVE-2026-78254")
        }
        implementation("org.jetbrains.kotlin:kotlin-stdlib:2.4.20") {
            because("CVE-2026-53914")
        }
        implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk7:2.4.20") {
            because("CVE-2026-53914")
        }
        implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk8:2.4.20") {
            because("CVE-2026-53914")
        }
        implementation("org.json:json") {
            version { require("[20260719,)") }
            because("GHSA-ghc9-756g-vrcv, fixed in org.json 20260719")
        }
    }
}

// The ASM release that recipe proof pins are made with. A pin depends on the ASM release, and rewrite brings a later
// one onto the classpath, so the plugin carries this jar whole and loads it apart (see ProofPin)
val proofPinAsm = configurations.create("proofPinAsm") {
    isCanBeConsumed = false
    isTransitive = false
}

// Published recipe JARs whose class files the recipe proof tests read as data, never running anything in them
val recipeProofFixtures = configurations.create("recipeProofFixtures") {
    isCanBeConsumed = false
    isTransitive = false
}

dependencies {
    proofPinAsm("org.ow2.asm:asm:9.9.1")
    compileOnly("org.ow2.asm:asm:9.9.1")

    recipeProofFixtures("org.openrewrite.recipe:rewrite-migrate-java:3.84.0")
    recipeProofFixtures("org.openrewrite.recipe:rewrite-static-analysis:2.84.0")
}

tasks.named<ProcessResources>("processResources") {
    from(proofPinAsm) {
        into("org/openrewrite/gradle")
    }
}

tasks.withType<Test>().configureEach {
    inputs.files(recipeProofFixtures)
        .withPropertyName("recipeProofFixtures")
        .withPathSensitivity(PathSensitivity.NAME_ONLY)
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Dorg.openrewrite.gradle.recipeProofFixtures=${recipeProofFixtures.files.joinToString(File.pathSeparator)}")
    })
}

// Mirrors RewriteCgpPublishPlugin, which this build cannot apply to itself
val awsAccessKeyId = System.getenv("AWS_ACCESS_KEY_ID").orEmpty()
if (awsAccessKeyId.isNotEmpty()) {
    pluginManager.withPlugin("maven-publish") {
        configure<PublishingExtension> {
            repositories {
                maven {
                    name = "cgp"
                    url = uri("s3://codegenome-artifacts.s3.us-west-2.amazonaws.com/maven")
                    credentials(AwsCredentials::class) {
                        accessKey = awsAccessKeyId
                        secretKey = System.getenv("AWS_SECRET_ACCESS_KEY")
                        sessionToken = System.getenv("AWS_SESSION_TOKEN")?.ifEmpty { null }
                    }
                }
            }
        }
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    // RewriteJavaPluginTest asserts against this file, which Gradle would not otherwise treat as a test input
    inputs.file(layout.projectDirectory.file("build.gradle.kts"))
        .withPropertyName("buildScript")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

configure<LicenseExtension> {
    ext.set("year", Calendar.getInstance().get(Calendar.YEAR))
    skipExistingHeaders = true
    header = project.rootProject.file("gradle/licenseHeader.txt")
    mapping(mapOf("kt" to "SLASHSTAR_STYLE", "java" to "SLASHSTAR_STYLE"))
    strictCheck = true
    exclude("**/versions.properties")
    exclude("**/*.txt")
    exclude("**/*.json")
    exclude("**/suppressions.xml")
    exclude("**/moderne-recipe-law-keys.pem")
}
