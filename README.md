<p align="center">
  <a href="https://docs.openrewrite.org">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://github.com/openrewrite/rewrite/raw/main/doc/logo-oss-dark.svg">
      <source media="(prefers-color-scheme: light)" srcset="https://github.com/openrewrite/rewrite/raw/main/doc/logo-oss-light.svg">
      <img alt="OpenRewrite Logo" src="https://github.com/openrewrite/rewrite/raw/main/doc/logo-oss-light.svg" width='600px'>
    </picture>
  </a>
</p>

<div align="center">
  <h1>rewrite-build-gradle-plugin</h1>
</div>

<div align="center">

<!-- Keep the gap above this line, otherwise they won't render correctly! -->
[![ci](https://codegenomeproject.org/ci/modules/openrewrite/rewrite-build-gradle-plugin/badge.svg)](https://codegenomeproject.org/ci/modules/openrewrite/rewrite-build-gradle-plugin/builds/latest)
[![Latest release](https://img.shields.io/github/v/release/openrewrite/rewrite-build-gradle-plugin?label=latest)](https://github.com/openrewrite/rewrite-build-gradle-plugin/releases/latest)
[![Apache 2.0](https://img.shields.io/github/license/openrewrite/rewrite-build-gradle-plugin.svg)](https://www.apache.org/licenses/LICENSE-2.0)
[![Contributing Guide](https://img.shields.io/badge/Contributing-Guide-informational)](https://github.com/openrewrite/.github/blob/main/CONTRIBUTING.md)
</div>

## What is this?

This project provides a Gradle plugin that provides common build opinions to repositories in the openrewrite GitHub organization.organization's source code.

## Java toolchain

Projects compile and test on a Java 25 toolchain, so building them needs a JDK 25 installed where Gradle can find it;
nothing downloads one. Main sources still compile with `--release 8`. A project whose tests need another JDK sets
`java.toolchain` in its own build script, which takes precedence.

Recipe libraries whose dependencies include an OpenRewrite or Moderne BOM also get `rewrite-java-25` on their test
runtime classpath, so that `JavaParser.fromJavaVersion()` picks the parser matching the JDK the tests run on.

## Code Genome Project artifacts

`org.openrewrite.build.recipe-repositories` (applied by the `recipe-library` and `language-library` plugins) adds
https://artifacts.codegenomeproject.org/maven as a dependency repository for the `org.openrewrite` and `io.moderne`
groups, and excludes those same groups from Maven Central, to avoid downloading older versions. It also asks the Code
Genome Project for [backpatches](#backpatches) of any group.

Set credentials as Gradle properties in `~/.gradle/gradle.properties` — never in a file under source control:

```properties
codegenomeUsername=you@example.com
codegenomePassword=cgp_...
```

`codeGenomeUsername` and `codeGenomeToken`, the names docs.openrewrite.org and the Code Genome Project's own setup
instructions give, work too.

In CI, expose the same values as the `ORG_GRADLE_PROJECT_codegenomeUsername` and `ORG_GRADLE_PROJECT_codegenomePassword`
environment variables. When none of those properties is set, the `CODEGENOME_USERNAME` and `CODEGENOME_TOKEN` environment
variables are used, the ones a recipe repository's `settings.gradle.kts` reads for its plugins.

There is no fallback to Maven Central, which stopped receiving new `org.openrewrite` releases: without credentials,
resolving a dynamic version such as `latest.release` fails with a 401 from the Code Genome Project. This project's own
build resolves `org.openrewrite` artifacts the same way.

### Settings

`recipe-repositories` covers a project's own dependencies. It cannot cover the plugins' dependencies: a plugin's
classpath is resolved from the repositories *settings* declares, before any project exists. Those default to the
Gradle Plugin Portal, which proxies Maven Central, so once recipe and language libraries stopped publishing there,
applying any of these plugins started failing on the `org.openrewrite` artifacts they are built on:

```
> Could not find org.openrewrite:rewrite-core:8.91.4.
    Searched in the following locations:
      - https://plugins.gradle.org/m2/org/openrewrite/rewrite-core/8.91.4/rewrite-core-8.91.4.pom
```

These plugins are published to the Code Genome Project, so declaring it in `pluginManagement` resolves the plugins and
everything they are built on:

```kotlin
pluginManagement {
    repositories {
        maven {
            name = "codegenome"
            url = uri("https://artifacts.codegenomeproject.org/maven")
            credentials {
                username = providers.gradleProperty("codegenomeUsername").get()
                password = providers.gradleProperty("codegenomePassword").get()
            }
            content {
                includeGroupAndSubgroups("org.openrewrite")
                includeGroupAndSubgroups("io.moderne")
                includeVersionByRegex(".*", ".*", ".*-backpatch-.*")
            }
        }
        gradlePluginPortal()
    }
}
```

The last `include` is for the [backpatches](#backpatches) that the plugins' dependencies name.

## Backpatches

The [Moderne Backpatch Alliance](https://backpatch.moderne.io) publishes upstream releases with a security fix ported
onto them, at versions such as `2.6.0.1-backpatch-00001`. With credentials for the alliance's repository,
`recipe-repositories` adds that repository for backpatch versions. It also adds the alliance's Gradle platform,
`io.moderne.backpatch:backpatch-platform`, which only that repository is asked for:

```properties
backpatchUsername=you
backpatchPassword=bpa_...
```

In CI, expose the same values as `ORG_GRADLE_PROJECT_backpatchUsername` and `ORG_GRADLE_PROJECT_backpatchPassword`.
`backpatchUrl` points at another copy of the alliance's repository.

The platform raises each module on a project's main compile and runtime classpaths, transitive ones included, to the
alliance's newest backpatch when that is later than what the build would otherwise select. The module then compiles
against, shades and publishes the backpatches. Tests and the recipe parser classpath keep the versions they ask for,
since the newest backpatch may be on a line a test means to stay off.

The published POM names every module the runtime classpath took at a backpatch. A declared dependency appears at its
backpatch. Any other module is added as a dependency of the module's own. Its scope is `compile` when consumers compile
against it through one of the module's `api` dependencies, and `runtime` otherwise. A `dependencyManagement` entry
would not do: Gradle, Maven 3 and OpenRewrite ignore a dependency's `dependencyManagement` when they pick versions of
what it depends on. The POM never names the platform.

The Code Genome Project serves the backpatches its own artifacts depend on to anyone with a token for it. That is why
`recipe-repositories` asks it for backpatches, with or without credentials for the alliance.

Without the credentials, neither the alliance's repository nor its platform is added.

### npm packages

A project that packs an npm package in a `Tar` task named `npmPack`, as the recipe repositories do, also takes the
alliance's npm backpatches. With the same credentials, `npmBackpatches` reads the alliance's npm index and the package's
`package-lock.json`. An installed production dependency takes a backpatch on its own line: the same major version,
fixing a version at or after the installed one.

When something does, the package bundles it. The task installs the production dependencies in a staging copy with the
backpatches in place, and `npmPack` takes what npm bundles of the direct dependencies that lead to one. The packed
`package.json` lists those in `bundleDependencies` and names a direct dependency at its backpatch. Whoever installs the
package gets the backpatches from the package itself, since the alliance serves them only to its customers.

Our own `@openrewrite` and `@moderne` packages are never bundled: each bundles its own. The task needs `npm` on the
path. A bundled package that reaches a backpatch through another package's range runs with it, but `npm ls` reports it
as invalid, because npm's ranges never match a prerelease.

## Maven Central mirror

Maven Central rate limits by address, so builds that resolve from it directly start failing with HTTP 429 once enough
of them have done so from behind the same address. With credentials for the Code Genome Project (above), whatever these
plugins have a hand in resolves through its Maven cache instead, https://artifacts.codegenomeproject.org/maven-public/,
which fetches each file from Maven Central, the Gradle Plugin Portal and a few other public repositories once.

CI can name a mirror of its own with the `MAVEN_CENTRAL_MIRROR_URL`, `MAVEN_CENTRAL_MIRROR_USERNAME` and
`MAVEN_CENTRAL_MIRROR_PASSWORD` environment variables, which come first, so that a CI's builds read with a credential
of its own. With neither — or with the variables set to secrets that come out empty, as in a fork's pull request — every
repository stays where it was declared. The `artifactoryUsername` and `artifactoryPassword` properties, which sent these
builds to Moderne's Artifactory before, are no longer read.

What gets redirected is any repository pointing at Maven Central (`mavenCentral()`, or `repo.maven.apache.org` and
`repo1.maven.org` spelled out) or at the Gradle Plugin Portal, which answers for anything it does not host itself with
a redirect to Maven Central. Each is repointed where it stands, so it keeps its place in the order and its content
filters, including the Code Genome Project exclusions above. It is also limited to releases, which is all either of
the two ever carries, whatever a mirror CI names may.

The Gradle Plugin Portal goes to the portal's own repository beside `maven-public`,
https://artifacts.codegenomeproject.org/gradle-plugins/, and so does it for a mirror CI names at a `maven-public/` URL.
`maven-public` serves a module's version list from the first repository that lists it, Central's ahead of the
portal's, so a plugin both list would otherwise resolve as Central has it: `org.owasp:dependency-check-gradle` stops
at 10.0.3 on Central and is at 13.0.0 on the portal.

- Every `org.openrewrite.build.*` project plugin does this for the repositories of the project it is applied to,
  whether `recipe-repositories` added them or the build script did.
- `org.openrewrite.build.java-base` (applied by the `recipe-library` and `language-library` plugins) hands every `Test`
  task the three environment variables, so that what tests resolve is mirrored too, along with any build they launch
  that applies these plugins.

Anything resolved before a project exists is out of reach: the classpath the plugins themselves are resolved onto,
which comes from the `pluginManagement` repositories and by default off the plugin portal, and `buildSrc` or included
builds, which are builds of their own. To have the plugin classpath mirrored too, redirect the plugin portal in
`pluginManagement` the way this project's own `settings.gradle.kts` does.

The mirror takes Maven Central's place rather than being tried ahead of it. A stale password fails the build with a
401, and an artifact the mirror cannot serve is reported as not found, instead of either falling back.

## Test retries

`org.openrewrite.build.java-base` (applied by the `recipe-library` and `language-library` plugins) applies Gradle's
[test-retry plugin](https://github.com/gradle/test-retry-gradle-plugin) to every `Test` task. On CI, wherever the `CI`
environment variable is set, as it is on the Code Genome Project, a test that fails runs once more in a new test JVM,
and fails the task only if it fails again. When ten or more of a task's tests fail, none of them runs again: that is a
break, not a flaky test. On a developer's machine nothing runs again, so a flaky test shows itself to whoever is
working on it.

A test that failed and then passed appears twice in the JUnit XML report, as two `testcase`s with the same name, the
failed one first. The retries run once the task's other tests are done, so they come after the rest of their class. A
parameterized test is retried whole: all of its invocations run again, the ones that passed too.

A build can change either number for a task, or turn retries off:

```kotlin
tasks.named<Test>("test") {
    retry {
        maxRetries = 0
    }
}
```

## Unneeded opt-outs of rewrite-test's checks

A test can turn off checks that rewrite-test makes, as in `typeValidationOptions(TypeValidation.none())`. To find the
opt-outs that tests no longer need, set the system property `org.openrewrite.test.failOnUnneededOptOuts` to `all`, or
to the names of the options to look at:

```shell
./gradlew test -Dorg.openrewrite.test.failOnUnneededOptOuts=all
```

`org.openrewrite.build.java-base` hands the property to the test JVMs of every `Test` task, where rewrite-test fails
each test that turns off a check that passes. The property is an input of the task, so tests that passed without it
run again.

## Recipe proof conclusions

A recipe module can ship proof conclusions under `src/main/resources/META-INF/rewrite/proofs/`: one JSON file for
each recipe, and an `index.json` that lists them with the SHA-256 of each file. Each conclusion is pinned to the
recipe's implementation, and `org.openrewrite.build.recipe-library-base` checks the pins in the `recipeProofsValidate`
task, which `check` runs. When a recipe's compiled code or tests no longer match its conclusion, the build fails until
the conclusion is regenerated. There is no mode that only warns.

A conclusion's `recipe.implementation.pluginPin` lists:

- `classes`: each class file of the recipe and its visitors, by its path in the recipe JAR, with the SHA-256 of the
  class as ASM writes it back without its `LineNumberTable`, `LocalVariableTable`, `LocalVariableTypeTable`,
  `SourceFile` and `SourceDebugExtension` attributes. An edit to comments or formatting leaves this digest as it was,
  and any change to the compiled code changes it. `MethodParameters` and every other attribute are kept, and a class
  with an attribute ASM does not know is refused rather than pinned.
- `tests`: each test source of the recipe, by its path in the module, with the SHA-256 of the file after each CR LF
  in it is made a single LF, so that a checkout with `core.autocrlf=true` gives the same digest. A CR that no LF follows
  is kept. The SHA-256 that `index.json` records of each conclusion is compared under the same rule.
- How the pin was made, which has to be how this plugin makes it: `asm` (`org.ow2.asm:asm:9.9.1`), `parsingOptions`
  (`0`, read by `ClassReader` with no options), `writerFlags` (`0`, written by `new ClassWriter(0)`) and
  `removedAttributes` (the five above).

The class files are read from the JAR the build publishes, the shadow JAR where there is one. The digest of a class
depends on the ASM release as well as on the class, so the plugin carries ASM 9.9.1 and loads it apart from the ASM on
the build's classpath. A module without `META-INF/rewrite/proofs/` skips the task.

### Laws with their evidence, and their signatures

Where `index.json` is of format 3, each recipe ships instead the law its edits are instances of, with the recipe's
evidence for it, as one file that rewrite-verification generates: an unsigned in-toto statement `<recipe>.intoto.json`
(predicate type `https://moderne.io/attestation/recipe-law/v2`), whose witnesses carry their tests' source files before
and after the recipe's edit. CGP renders the page a person reads from the signed statement. The statement carries the
same pin at `predicate.evidence.pins.plugin`, which `recipeProofsValidate` checks as above, and the task checks that it
names no blueprint and that each witness has its code. The index lists every statement with its SHA-256; a conclusion of
format 1 or a blueprint left beside them fails the build: a directory holds the files of one format. The statement's
subject names the module with an empty digest. Nothing is signed at a module's own build.

Where `index.json` is of format 2, as rewrite-static-analysis 2.85.3 and 2.86.0 and rewrite-migrate-java 3.86.3 and
3.87.0 carry it, each statement is of `https://moderne.io/attestation/recipe-law/v1` and has a Markdown blueprint
`<recipe>.md` beside it. The statement records the blueprint's SHA-256 at `predicate.blueprint`, so a blueprint edited
by hand fails the build too, and the index lists every blueprint and statement with its SHA-256. The plugin keeps
reading this format. A module moves to format 3 by committing the files rewrite-verification regenerates and deleting
its blueprints; plugin releases before this one do not read format 3, so the module needs this release or a later one.

When a module is released, Moderne fills in each statement's subject with the released JAR and its SHA-256, signs it
in a DSSE envelope (ECDSA on P-256 with SHA-256) and publishes the envelopes beside the JAR as
`<artifact>-<version>.jar.intoto.jsonl`, one line per law of the index. CGP also serves the current bundle of each
release from its attestations path, and signs it again whenever Moderne rotates its key. `recipeProofsVerifyReleases`,
which `check` runs, checks every released JAR on the module's runtime classpath whose index is of format 2 or 3: the
current bundle first, and the bundle beside the JAR, the original, only where CGP serves none or cannot be reached (or
the build is offline). It checks each signature against the keys the build trusts, the subject against the JAR, the
signed statement against the one the JAR carries and its predicate type against the index's format, and, for format 2,
the blueprint inside the JAR against the one the statement records.

Moderne's public keys are built into the plugin (`moderne-recipe-law-keys.pem`; today one key, AWS KMS
`alias/codegenome-recipe-laws-1`, keyid `54a3ba15689bfb9f7225157854df660e81a61e2fdbf2decfc7a912d386b96756`), so the task
checks out of the box. A build may trust further keys beside Moderne's, or turn Moderne's off:

```groovy
recipeProofs {
    trustedKey(file('other.pem'))      // a further PEM public key, trusted beside Moderne's; one call per key
    trustModerneKeys = true            // false trusts only the keys named with trustedKey
    // where the current bundles are, in a Maven repository's layout (this default is the path proposed to CGP)
    attestations = uri('https://artifacts.codegenomeproject.org/attestations/')
    requireSignatures = false          // true fails on a JAR with laws and no signatures
}
```

The keys trusted are Moderne's built-in keys, unless `trustModerneKeys` is false, plus every key named with
`trustedKey`; with none at all, the task checks nothing. Trust is that list and nothing else. Rotating Moderne's key is a
release of this plugin that changes the built-in list. A key that leaked is removed from the list, and whatever it
signed no longer verifies until CGP has signed it again. During a planned rotation Moderne signs with both keys until CGP
has signed every release again, and the plugin release that adds the new key comes before the one that drops the old
key. A signature that does not verify fails the
build. A released JAR with laws and no signatures is reported, and fails the build only where `requireSignatures` is
set. The format is described in rewrite-verification's `docs/conclusion-format.md`.

## Publishing

Recipe and language libraries publish only to the Code Genome Project. `org.openrewrite.build.publish-cgp` (applied by
the `recipe-library` and `language-library` plugins) adds the CGP bucket as a publishing repository, and stays inert
unless `AWS_ACCESS_KEY_ID`/`AWS_SECRET_ACCESS_KEY` are set, so only CI publishes.

This project's own plugins, releases and snapshots alike, are published only to the Code Genome Project. Releases up
to 2.27.4 remain on the Gradle Plugin Portal, but nothing newer is published there.
