import com.adarshr.gradle.testlogger.TestLoggerExtension
import com.adarshr.gradle.testlogger.theme.ThemeType
import dev.detekt.gradle.extensions.DetektExtension
import kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension
import org.graalvm.buildtools.gradle.dsl.GraalVMExtension
import org.graalvm.buildtools.gradle.dsl.GraalVMReachabilityMetadataRepositoryExtension
import org.graalvm.buildtools.gradle.tasks.BuildNativeImageTask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import java.net.URI

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.graalvm.native) apply false
    alias(libs.plugins.kover)
    alias(libs.plugins.sonarqube)
    alias(libs.plugins.owasp.dependencycheck)
    alias(libs.plugins.test.logger.gradle) apply false
    alias(libs.plugins.detekt) apply false
}

val publishedModules = setOf("kirc", "kirc-kotlin", "kirc-coroutines", "kirc-reactor", "kirc-testing")

// Modules whose main code must run in a native image without reachability metadata (docs/v2-plan.md, "GraalVM").
val nativeModules = setOf("kirc", "kirc-kotlin", "kirc-coroutines", "kirc-reactor")
// the facades whose tests run a second time under BlockHound (blockingTest, see blockingGuard)
val blockingGuardModules = setOf("kirc-coroutines", "kirc-reactor")

// JitPack serves the modules as com.github.cmdjulian.kirc:<module>; publishing them with that group on JitPack keeps the
// dependencies between the modules' POMs resolvable there.
val jitpack = System.getenv("JITPACK") == "true"

// ktlint (code style and rules: .editorconfig) runs as its CLI: ktlintCheck reports violations, ktlintFormat fixes what
// it can. The Gradle plugins (org.jlleitschuh.gradle.ktlint 14.2, Spotless 8.12) only support ktlint 1.x, whose parser
// (Kotlin 2.2 PSI) fails on the Kotlin 2.5 destructuring syntax used here; ktlint 2.0 (alpha) parses it.
// Derive version from the latest git tag (e.g. v2.0.0-RC4 -> 2.0.0-RC4, or 2.0.0-RC4-16-g<sha> when ahead)
// unless explicitly overridden with -Pversion=...
// -Pkirc.ci.stable=true (the Build workflow) pins the version to 0.0.0-ci instead: the version is compiled into kirc
// (KircVersion), so a per-commit `git describe` value would change the build cache key of every task downstream of it and
// no commit could reuse the previous commit's outputs. Releases never set it.
val explicitVersion = gradle.startParameter.projectProperties["version"]
val stableCiInputs = providers.gradleProperty("kirc.ci.stable").map(String::toBoolean).getOrElse(false)
val resolvedVersion = explicitVersion ?: if (stableCiInputs) {
    "0.0.0-ci"
} else {
    providers.exec {
        commandLine("git", "describe", "--tags", "--match", "v*")
        isIgnoreExitValue = true
    }.standardOutput.asText.map { it.trim().removePrefix("v").removePrefix("V") }.getOrElse("").ifEmpty { version.toString() }
}

allprojects {
    version = resolvedVersion
    val ktlint = configurations.create("ktlint") {
        isCanBeConsumed = false
        attributes {
            attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
            attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
            attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
            attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
        }
    }
    dependencies { ktlint(rootProject.libs.ktlint.cli) }
    // every project's Gradle Kotlin scripts and the Kotlin sources of all its source sets (main, test, resourceTest,
    // ...); build/ (generated sources) is outside src/ and so left out. The root project has no sources of its own.
    val patterns = listOf("*.gradle.kts") + if (this == rootProject) emptyList() else listOf("src/**/*.kt", "src/**/*.kts")
    val sources = fileTree(projectDir) { include(patterns) }
    fun registerKtlint(name: String, format: Boolean) = tasks.register<JavaExec>(name) {
        group = if (format) "formatting" else "verification"
        description = if (format) "Fixes the ktlint violations it can in the Kotlin sources." else "Checks the Kotlin sources with ktlint."
        classpath = ktlint
        mainClass = "io.github.ktlint.core.Main"
        workingDir = projectDir
        onlyIf("it has Kotlin sources") { !sources.isEmpty }
        inputs.files(sources).withPathSensitivity(PathSensitivity.RELATIVE)
        inputs.files(rootProject.file(".editorconfig")).withPathSensitivity(PathSensitivity.RELATIVE)
        val report = layout.buildDirectory.file("reports/ktlint/$name.txt")
        if (!format) outputs.file(report)
        argumentProviders.add(
            CommandLineArgumentProvider {
                listOfNotNull(
                    "--relative",
                    "--reporter=plain",
                    "--reporter=plain,output=${report.get().asFile.absolutePath}".takeUnless { format },
                    "-F".takeIf { format },
                ) + patterns
            },
        )
    }
    registerKtlint("ktlintCheck", format = false)
    registerKtlint("ktlintFormat", format = true)
}

subprojects {
    group = if (jitpack) "com.github.cmdjulian.kirc" else "de.cmdjulian.kirc"

    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        apply(plugin = "com.adarshr.test-logger")
        if (project.name != "detekt-rules") {
            apply(plugin = "dev.detekt")
            configure<DetektExtension> {
                buildUponDefaultConfig = true
                parallel = true
                config.setFrom(rootProject.files("config/detekt/detekt.yml"))
                val baselineFile = project.file("detekt-baseline.xml")
                if (baselineFile.exists()) {
                    baseline.set(baselineFile)
                }
            }
            // check runs the type-resolved analysis of every source set (detektMain, detektTest, detektResourceTest, ...):
            // the plain `detekt` task skips the rules that need types (unused code, !!, orEmpty, ...)
            val sourceSets = the<SourceSetContainer>()
            tasks.named("check") { dependsOn(sourceSets.names.map { "detekt" + it.replaceFirstChar(Char::uppercase) }) }
        }
        configure<TestLoggerExtension> {
            theme = ThemeType.MOCHA
            showSummary = true
            showStandardStreams = false
            showFailedStandardStreams = true
        }

        configure<KotlinJvmProjectExtension> {
            jvmToolchain(25)
            compilerOptions {
                jvmTarget = JvmTarget.JVM_25
                javaParameters = true
                allWarningsAsErrors = true
                freeCompilerArgs.addAll("-Xjsr305=strict")
            }
        }

        dependencies {
            if (project.name != "detekt-rules") {
                "detektPlugins"(project(":detekt-rules"))
            }
            "testImplementation"(platform(rootProject.libs.junit.bom))
            "testImplementation"(rootProject.libs.junit.jupiter)
            "testImplementation"(rootProject.libs.kotest.assertions.core)
            "testRuntimeOnly"(rootProject.libs.junit.platform.launcher)
            // a provider for kirc's SLF4J logging, so the tests do not print the "no SLF4J providers" notice
            "testRuntimeOnly"(rootProject.libs.slf4j.simple)
        }

        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
            jvmArgs(
                "--enable-native-access=ALL-UNNAMED",
                "--sun-misc-unsafe-memory-access=allow",
            )
            // A temporary directory of its own per test task: tests check that no spool file (kirc-archive-*) is left,
            // which other test JVMs (agentTest next to test, parallel tasks, other builds) would create in a shared one.
            val tmpDir = testTmpDir(name)
            systemProperty("java.io.tmpdir", tmpDir.absolutePath)
            doFirst { tmpDir.mkdirs() }
        }
    }

    pluginManager.withPlugin("org.graalvm.buildtools.native") {
        // kirc must work natively without any reachability metadata, so the shared repository stays off.
        (the<GraalVMExtension>() as ExtensionAware).extensions.configure<GraalVMReachabilityMetadataRepositoryExtension> {
            enabled = false
        }
        // Native test binaries use quick-build mode (-Ob, no -O2) for faster local and CI feedback.
        the<GraalVMExtension>().binaries.matching { it.name != "main" }.configureEach {
            quickBuild = true
        }
        // graalvm-buildtools does not mark BuildNativeImageTask or NativeRunTask as @CacheableTask; opt them in so
        // unchanged modules (and unchanged commits on CI) restore native binaries and test results from the build cache.
        tasks.withType<BuildNativeImageTask>().configureEach {
            outputs.cacheIf { true }
        }
        // Native test binaries get a temporary directory of their own too (see the Test tasks above). Files.createTempFile
        // reads java.io.tmpdir once, at image build time in a native image, so it is set at build and at run time.
        the<GraalVMExtension>().binaries.matching { it.name != "main" }.configureEach {
            val task = "native" + name.replaceFirstChar(Char::uppercase)
            val tmpDir = testTmpDir(task)
            buildArgs.add("-Djava.io.tmpdir=${tmpDir.absolutePath}")
            runtimeArgs.add("-Djava.io.tmpdir=${tmpDir.absolutePath}")
            tasks.matching { it.name == task || it.name == "${task}Compile" }.configureEach { doFirst { tmpDir.mkdirs() } }
        }
        tasks.matching { it.name == "nativeTest" }.configureEach {
            outputs.dir(layout.buildDirectory.dir("test-results/test-native"))
            outputs.cacheIf { true }
        }
    }

    if (name in nativeModules) {
        pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
            reflectionGuard()
        }
    }

    if (name in blockingGuardModules) {
        pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
            blockingGuard()
        }
    }

    if (name in publishedModules) {
        pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
            configure<KotlinJvmProjectExtension> {
                explicitApi()
                @OptIn(ExperimentalAbiValidation::class)
                abiValidation()
                coreLibrariesVersion = "2.4.21"
                compilerOptions {
                    apiVersion = KotlinVersion.KOTLIN_2_4
                }
                target.compilations.named("main") {
                    compileTaskProvider.configure {
                        compilerOptions {
                            languageVersion = KotlinVersion.KOTLIN_2_4
                        }
                    }
                }
            }

            val kdocCheck = tasks.register("kdocCheck") {
                group = "verification"
                description = "Fails if a public declaration of the main sources has no KDoc."
                val sources = layout.projectDirectory.dir("src/main/kotlin")
                val root = rootDir
                inputs.dir(sources)
                doLast {
                    val missing = sources.asFile.walk().filter { it.isFile && it.name.endsWith(".kt") }.sorted()
                        .flatMap { file -> BuildChecks.undocumentedDeclarations(file.readLines()).map { "${file.relativeTo(root)}:$it" } }.toList()
                    if (missing.isNotEmpty()) throw GradleException("public declarations without KDoc:\n" + missing.joinToString("\n") { "  $it" })
                }
            }
            tasks.named("check") { dependsOn(kdocCheck) }
            kdocCheck.configure { dependsOn(":buildChecksTest") }

            apply(plugin = "maven-publish")

            configure<JavaPluginExtension> {
                withSourcesJar()
                withJavadocJar()
            }

            configure<PublishingExtension> {
                repositories {
                    maven {
                        name = "GitHubPackages"
                        url = uri("https://maven.pkg.github.com/cmdjulian/kirc")
                        credentials {
                            username = System.getenv("GITHUB_ACTOR")
                            password = System.getenv("GITHUB_TOKEN")
                        }
                    }
                    maven {
                        name = "staging"
                        url = uri(rootProject.layout.buildDirectory.dir("staging-deploy"))
                    }
                }
                publications {
                    create<MavenPublication>("maven") {
                        from(components["java"])
                        pom {
                            name = project.name
                            description = "Kotlin OCI / Docker container image registry client"
                            url = "https://github.com/cmdjulian/kirc"
                            licenses {
                                license {
                                    name = "MIT License"
                                    url = "https://opensource.org/licenses/MIT"
                                }
                            }
                            developers {
                                developer {
                                    id = "cmdjulian"
                                    name = "Julian"
                                    email = "info@cmdjulian.de"
                                }
                            }
                            scm {
                                url = "https://github.com/cmdjulian/kirc"
                                connection = "scm:git:https://github.com/cmdjulian/kirc.git"
                                developerConnection = "scm:git:ssh://git@github.com/cmdjulian/kirc.git"
                            }
                        }
                    }
                }
            }

            // the POM is final on Maven Central once released: its SCM URLs must be usable (scm:git:<URL with a host>)
            val generatePom = tasks.named<GenerateMavenPom>("generatePomFileForMavenPublication")
            val pomCheck = tasks.register("pomCheck") {
                group = "verification"
                description = "Fails if the SCM URLs of the published POM are malformed."
                dependsOn(generatePom)
                val pom = generatePom.map { it.destination }
                inputs.file(pom)
                doLast {
                    val errors = BuildChecks.scmUrlErrors(pom.get().readText())
                    if (errors.isNotEmpty()) throw GradleException("malformed SCM URLs in ${pom.get()}:\n" + errors.joinToString("\n") { "  $it" })
                }
            }
            tasks.named("check") { dependsOn(pomCheck) }

            // JitPack rewrites the group of Gradle module metadata, which breaks transitive resolution between
            // the modules. Without module metadata consumers fall back to the POMs, which JitPack handles correctly.
            if (jitpack) {
                tasks.withType<GenerateModuleMetadata>().configureEach { enabled = false }
            }
        }
    }
}

dependencies {
    kover(project(":kirc"))
    kover(project(":kirc-kotlin"))
    kover(project(":kirc-coroutines"))
    kover(project(":kirc-reactor"))
    kover(project(":kirc-testing"))
}

// SonarQube Cloud (CI: `./gradlew sonar` in the JVM job, after build, koverXmlReport and resourceTest; SONAR_TOKEN from
// the environment, a short-lived token from sonarqube-auth-action). Coverage is the aggregated Kover report of the
// published modules (JaCoCo XML format); the quality gate wait makes the task, and so the JVM job, fail when the gate
// fails. The benchmarks and the CLI (kirc-cli) are not analysed.
sonar {
    properties {
        property("sonar.host.url", "https://sonarcloud.io")
        property("sonar.organization", "cmdjulian")
        property("sonar.projectKey", "cmdjulian_kirc")
        property("sonar.sourceEncoding", "UTF-8")
        property("sonar.qualitygate.wait", true)
        // generated sources (kirc's version constant)
        property("sonar.exclusions", "build/**")
    }
}

// the aggregated report only on the modules with sources: on the root module (build scripts, workflows) no file of it
// can match, and the scanner warns that no coverage was imported
val koverReport = layout.buildDirectory.file("reports/kover/report.xml").get().asFile.absolutePath
subprojects {
    sonar { properties { property("sonar.coverage.jacoco.xmlReportPaths", koverReport) } }
}

project(":kirc") {
    // the resource test is test code too, with its own JUnit results
    sonar {
        properties {
            property("sonar.tests", listOf("src/test/kotlin", "src/test/java", "src/resourceTest/kotlin").filter { file(it).isDirectory })
            property("sonar.junit.reportPaths", listOf("build/test-results/test", "build/test-results/resourceTest"))
        }
    }
}

listOf(":benchmarks", ":detekt-rules", ":kirc-cli").forEach { path -> project(path) { sonar { isSkipProject = true } } }

// Everything CI checks, in one run: ktlint, build (unit, integration and Docker parity tests, kdocCheck), the resource
// tests, the sample CLI's smoke tests, and on a GraalVM JDK 21 the native tests and the reflection guard. Needs Docker
// (the registries are started and stopped by the test tasks) and a GraalVM the toolchain can find (see reflectionGuard).
// `./gradlew verifyAll --continue` reports every failure; -Pkirc.resource.divisor=4 shrinks the resource tests like CI.
val verifyAllTasks = setOf(
    "ktlintCheck",
    "build",
    "resourceTest",
    "smokeTest",
    "nativeTest",
    "reflectionGuard",
    "nativeSmokeTest",
    "nativeResourceTest",
)
tasks.register("verifyAll") {
    group = "verification"
    description = "Runs every check CI runs: ktlint, build with all tests, resource, smoke, native tests and the reflection guard."
    dependsOn(allprojects.map { p -> p.tasks.matching { it.name in verifyAllTasks } })
}

// unit tests of BuildChecks, the helpers of kdocCheck and reflectionGuard (which depend on it): a guard that misreads the
// metadata or the sources would pass silently
tasks.register("buildChecksTest") {
    group = "verification"
    description = "Checks the helpers of kdocCheck and reflectionGuard against sample inputs."
    doLast { BuildChecks.selfTest() }
}

/**
 * The temporary directory (`java.io.tmpdir`) of the test task [task] of this project: `kirc-test-<checkout>/<project>/<task>`
 * in a short system one, so no other test JVM (another task, another build or checkout) shares it. Not in the build
 * directory: the tests create Unix domain sockets in JUnit temp directories, whose paths may not exceed 104 bytes on
 * macOS (108 on Linux). macOS' own `java.io.tmpdir` (`/var/folders/xx/<32 characters>/T`) is already ~50 bytes long,
 * so there `/tmp` is used when it exists.
 */
fun Project.testTmpDir(task: String): File {
    val checkout = Integer.toHexString(rootDir.absolutePath.hashCode())
    val shortTmp = File("/tmp").takeIf { it.isDirectory && it.canWrite() }
    val base = shortTmp ?: File(System.getProperty("java.io.tmpdir"))
    return File(base, "kirc-test-$checkout/$name/$task")
}

/**
 * Blocking guard: `blockingTest` runs the facade module's tests a second time with BlockHound installed (JVM only, a
 * Java agent; the listener is kirc's `blockingTest` source set). The test thread counts as a thread that must not block,
 * like the worker threads of `Dispatchers.Default` (kotlinx-coroutines-debug's integration) and Reactor's non-blocking
 * schedulers, and the run fails when kirc's main code blocks one of them, for example a `close()` or a cleanup on cancel
 * that waits on the caller's thread instead of a virtual thread. Blocking calls of the tests themselves are ignored.
 */
fun Project.blockingGuard() {
    val test = tasks.named<Test>("test")
    val kircProject = project(":kirc")
    // kirc's blockingTest source set, by path: this runs before the facade's build script has evaluated kirc
    val kircBuild = kircProject.layout.buildDirectory
    val listener = files(kircBuild.dir("classes/kotlin/blockingTest"), kircBuild.dir("resources/blockingTest"))
        .builtBy(":kirc:blockingTestClasses")
    val blockingRuntime = configurations.create("blockingTestRuntime") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }
    dependencies {
        blockingRuntime.name(rootProject.libs.blockhound)
        blockingRuntime.name(rootProject.libs.kotlinx.coroutines.debug)
    }
    // the test classes of this module and of kirc (the facades' tests use kirc's test helpers), and the listener
    val testClassDirs = listOf(project, kircProject).flatMap { p ->
        listOf("kotlin", "java").map { p.layout.buildDirectory.dir("classes/$it/test").get().asFile }
    } + kircBuild.dir("classes/kotlin/blockingTest").get().asFile
    val blockingTest = tasks.register<Test>("blockingTest") {
        group = "verification"
        description = "Runs the tests with BlockHound: fails if kirc blocks a thread that must not block (see blockingGuard)."
        testClassesDirs = test.get().testClassesDirs
        classpath = test.get().classpath + listener + blockingRuntime
        // not the temporary directory of test, which runs next to it: blockingTest has its own (see subprojects)
        systemProperties(test.get().systemProperties.filterKeys { it != "java.io.tmpdir" })
        systemProperty("kirc.blockhound", "true")
        systemProperty("kirc.blockhound.testClassDirs", testClassDirs.joinToString(File.pathSeparator) { it.absolutePath })
        // BlockHound instruments JDK classes through a dynamically loaded agent (ByteBuddy)
        jvmArgs("-XX:+AllowRedefinitionToAddDeleteMethods", "-XX:+EnableDynamicAgentLoading")
        shouldRunAfter(test)
    }
    // coverage comes from test; the instrumented classes would not change it
    pluginManager.withPlugin("org.jetbrains.kotlinx.kover") {
        configure<KoverProjectExtension> {
            currentProject { instrumentation { disabledForTestTasks.add("blockingTest") } }
        }
    }
    tasks.named("check") { dependsOn(blockingTest) }
}

/**
 * Reflection guard: `agentTest` runs the module's tests (without the Docker parity tests) on a GraalVM JDK under the
 * native-image tracing agent, `reflectionGuard` fails if the recorded reachability metadata (reflection, JNI, proxies,
 * serialization, ...) names any class of `de.cmdjulian.kirc` other than the test classes. Accesses made by the tests
 * themselves (JUnit, AssertJ, kotest, the test classes, e.g. the facade parity tests' `java.lang.reflect`) are left out
 * with a caller filter, so what remains is what kirc's main code (or a library on its behalf) would need metadata for.
 * `kotlin-reflect` (a dependency of kotest only) is not on the classpath of `agentTest`: kotest's data class check
 * would make it parse the annotations of every compared kirc class. Except in kirc-coroutines, whose tests are `suspend`
 * functions, which JUnit calls through kotlin-reflect: there, callers in `kotlin.reflect` and the JDK's annotation
 * parser (`sun.reflect.annotation`/`.generics`, resolving e.g. the serializer class of `@Serializable(with = …)`) are
 * filtered too.
 * Needs a GraalVM JDK 21 the toolchain can find (GRAALVM_HOME/JAVA_HOME of a GraalVM, or SDKMAN); CI runs it in the
 * native job.
 */
fun Project.reflectionGuard() {
    val agentOutput = layout.buildDirectory.dir("reflection-guard/agent")
    val callerFilter = layout.buildDirectory.file("reflection-guard/caller-filter.json")
    // the test classes of this module and of kirc (the facades' tests use kirc's test helpers)
    val testClassDirs = listOf(project, project(":kirc")).distinct().flatMap { p ->
        listOf("kotlin", "java").map { p.layout.buildDirectory.dir("classes/$it/test").get().asFile }
    }
    fun testClassNames(): Set<String> = testClassDirs.filter { it.isDirectory }.flatMap { dir ->
        dir.walk().filter { it.isFile && it.name.endsWith(".class") }
            .map { it.relativeTo(dir).path.removeSuffix(".class").replace(File.separatorChar, '.') }.toList()
    }.toSet()

    val toolchains = extensions.getByType<JavaToolchainService>()
    val test = tasks.named<Test>("test")
    val agentTest = tasks.register<Test>("agentTest") {
        group = "verification"
        description = "Runs the tests under the GraalVM native-image tracing agent (see reflectionGuard)."
        testClassesDirs = test.get().testClassesDirs
        // without kotlin-reflect, which only kotest brings in: kotest uses it to detect data classes (and falls back
        // without it), which parses the annotations of the compared classes and records them all. kirc does not use
        // it, and applications without it are what the guard is about. kirc-coroutines keeps it: JUnit runs `suspend`
        // test functions through kotlin-reflect (the caller filter below leaves those accesses out)
        val keepKotlinReflect = project.name == "kirc-coroutines"
        classpath = test.get().classpath.filter { keepKotlinReflect || !it.name.startsWith("kotlin-reflect-") }
        // not the temporary directory of test, which runs next to it: agentTest has its own (see subprojects)
        systemProperties(test.get().systemProperties.filterKeys { it != "java.io.tmpdir" })
        useJUnitPlatform { excludeTags("docker-parity") }
        // kotlinx.coroutines recovers stack traces of exceptions (copying them reflectively) when assertions are on,
        // as in tests; applications and native images run without -ea, so the guard records what they would do
        systemProperty("kotlinx.coroutines.stacktrace.recovery", "false")
        javaLauncher = toolchains.launcherFor {
            languageVersion = JavaLanguageVersion.of(25)
            nativeImageCapable = true
        }
        // Gradle keys the launcher by its major version only: without this, a GraalVM update restores the old result
        inputs.property("graalvmRuntimeVersion", javaLauncher.map { it.metadata.javaRuntimeVersion })
        outputs.dir(agentOutput)
        outputs.cacheIf { true }
        jvmArgumentProviders.add(
            CommandLineArgumentProvider {
                listOf(
                    "-agentlib:native-image-agent=config-output-dir=${agentOutput.get().asFile.absolutePath}," +
                        "caller-filter-file=${callerFilter.get().asFile.absolutePath}",
                )
            },
        )
        doFirst {
            agentOutput.get().asFile.deleteRecursively()
            // last matching rule wins: everything, except calls from the tests and their frameworks (kotlin-reflect and
            // the JDK annotation parsing it drives: kirc does not use them, see agentTest's classpath)
            val excluded = listOf("org.junit.**", "org.opentest4j.**", "org.assertj.**", "io.kotest.**", "org.gradle.**", "worker.org.gradle.**") +
                listOf("kotlin.reflect.**", "sun.reflect.annotation.**", "sun.reflect.generics.**") + testClassNames()
            val rules = listOf("""{"includeClasses":"**"}""") + excluded.map { """{"excludeClasses":"$it"}""" }
            callerFilter.get().asFile.apply { parentFile.mkdirs() }.writeText("{\"rules\":[\n" + rules.joinToString(",\n") + "\n]}\n")
        }
    }

    // coverage comes from test; without this, kover would make koverXmlReport run agentTest (and need a GraalVM) too
    pluginManager.withPlugin("org.jetbrains.kotlinx.kover") {
        configure<KoverProjectExtension> {
            currentProject { instrumentation { disabledForTestTasks.add("agentTest") } }
        }
    }

    tasks.register("reflectionGuard") {
        group = "verification"
        description = "Fails if the tests under the tracing agent record reachability metadata for kirc's main code."
        dependsOn(agentTest, ":buildChecksTest")
        inputs.dir(agentOutput)
        doLast {
            val files = agentOutput.get().asFile.walk().filter { it.isFile && it.name.endsWith(".json") }.toList()
            check(files.isNotEmpty()) { "the tracing agent wrote no metadata to ${agentOutput.get()}" }
            val testClasses = testClassNames()
            val found = files.flatMap { file ->
                BuildChecks.recordedClasses(groovy.json.JsonSlurper().parse(file))
                    .filter { (name, _) -> name.startsWith("de.cmdjulian.kirc") && name.substringBefore("$$") !in testClasses }
                    // JUnit's @EnumSource reads constants with Class.getEnumConstants, which native images support for
                    // every enum: the agent records it as a call of values() on the enum.
                    // JDK 25 / Kotlin 2.5 SwitchBootstraps.typeSwitch ($$TypeSwitch/) and bare array types (Foo[])
                    // without reflective members are also handled natively.
                    .filterNot { (name, entry) ->
                        val enumValuesOnly = listOf(mapOf("name" to "values", "parameterTypes" to emptyList<Any>()))
                        name.contains("\$\$TypeSwitch/") ||
                            (name.endsWith("[]") && entry.keys == setOf("type")) ||
                            (
                                (entry.keys == setOf("type", "methods") || entry.keys == setOf("name", "methods")) &&
                                    entry["methods"] == enumValuesOnly
                                )
                    }
                    .map { (name, _) -> "${file.name}: $name" }
            }.distinct()
            if (found.isNotEmpty()) {
                throw GradleException(
                    "kirc's main code needs reachability metadata (it must work natively without any):\n" +
                        found.joinToString("\n") { "  $it" } + "\nsee ${agentOutput.get()}",
                )
            }
            logger.lifecycle("reflection guard: no reachability metadata for kirc in ${files.size} files of ${agentOutput.get()}")
        }
    }
}

// Helpers of the kdocCheck and reflectionGuard task actions. In an object rather than top-level functions of this script:
// a task action calling a script function captures the script, which the configuration cache cannot store.
object BuildChecks {
    /**
     * The classes the tracing agent's metadata [json] names (`name`/`type` of entries, the interfaces of a dynamic proxy)
     * with their entries; parameter types, conditions and resources are not classes the metadata is for. A proxy is
     * `{"type": {"proxy": [...]}}` in GraalVM 23+'s reachability-metadata.json and `{"interfaces": [...]}` in the older
     * proxy-config.json.
     */
    fun recordedClasses(json: Any?): List<Pair<String, Map<*, *>>> = when (json) {
        is List<*> -> json.flatMap { recordedClasses(it) }

        is Map<*, *> -> json.flatMap { (key, value) ->
            when {
                key in setOf("parameterTypes", "condition", "resources", "bundles", "globs", "lambda") -> emptyList()
                (key == "name" || key == "type") && value is String -> listOf(value to json)
                (key == "proxy" || key == "interfaces") && value is List<*> -> value.filterIsInstance<String>().map { it to json }
                else -> recordedClasses(value)
            }
        }

        else -> emptyList()
    }

    /**
     * The malformed `connection`/`developerConnection` URLs of a POM: each must be `scm:git:` followed by a URL with a
     * host (`ssh://git@host/path`, `https://host/path`) or an scp-style `user@host:path`.
     */
    fun scmUrlErrors(pom: String): List<String> = Regex("""<(connection|developerConnection)>([^<]*)</\1>""").findAll(pom).mapNotNull { match ->
        val (element, value) = match.destructured
        val location = value.trim().removePrefix("scm:git:")
        val valid = when {
            !value.trim().startsWith("scm:git:") -> false
            "://" in location -> runCatching { URI(location).host != null }.getOrDefault(false)
            else -> Regex("""^[\w.-]+@[\w.-]+:[^/].*$""").matches(location)
        }
        if (valid) null else "$element: $value"
    }.toList()

    /** Fails with the differences if [recordedClasses] misreads the sample metadata of the tracing agent. */
    fun selfTest() {
        fun names(json: String) = recordedClasses(groovy.json.JsonSlurper().parseText(json)).map { it.first }
        val failures = mutableListOf<String>()
        fun expect(case: String, actual: List<String>, expected: List<String>) {
            if (actual != expected) failures += "$case: expected $expected, got $actual"
        }
        // GraalVM 23+ (reachability-metadata.json): a dynamic proxy is a `type` object listing its interfaces
        expect(
            "reachability-metadata.json",
            names(
                """
                {"reflection": [
                  {"type": "de.cmdjulian.kirc.A", "allDeclaredFields": true},
                  {"type": {"proxy": ["de.cmdjulian.kirc.Iface", "java.io.Closeable"]}},
                  {"condition": {"typeReached": "de.cmdjulian.kirc.C"}, "type": "de.cmdjulian.kirc.B"}
                ], "resources": [{"glob": "de/cmdjulian/kirc/r.txt"}]}
                """,
            ),
            listOf("de.cmdjulian.kirc.A", "de.cmdjulian.kirc.Iface", "java.io.Closeable", "de.cmdjulian.kirc.B"),
        )
        // older agents: proxy-config.json and reflect-config.json
        expect("proxy-config.json", names("""[{"interfaces": ["de.cmdjulian.kirc.Old"]}]"""), listOf("de.cmdjulian.kirc.Old"))
        expect("reflect-config.json", names("""[{"name": "de.cmdjulian.kirc.R", "allDeclaredFields": true}]"""), listOf("de.cmdjulian.kirc.R"))
        if (failures.isNotEmpty()) throw GradleException("BuildChecks.recordedClasses:\n" + failures.joinToString("\n") { "  $it" })
    }

    /**
     * The public declarations of a Kotlin file without KDoc, as `line: declaration`. A declaration is documented by a KDoc
     * right above it (annotations in between are fine); a property also by `@property` in the KDoc of its class, and
     * constructor properties are left to that. Companion objects and overrides need none.
     */
    fun undocumentedDeclarations(lines: List<String>): List<String> {
        val declaration = Regex("""^\s*(?:@[\w.:]+(?:\([^)]*\))?\s+)*public\s""")
        val property = Regex("""public\s+(?:const\s+)?(?:val|var)\s+(\w+)""")
        fun kdocAbove(index: Int): String? {
            var j = index - 1
            while (j >= 0 && lines[j].trim().startsWith("@")) j--
            if (j < 0 || !lines[j].trim().endsWith("*/")) return null
            var k = j
            while (k >= 0 && "/**" !in lines[k]) k--
            return if (k < 0) null else lines.subList(k, j + 1).joinToString("\n")
        }
        fun insideParameterList(index: Int): Boolean {
            var depth = 0
            for (j in index - 1 downTo 0) {
                val line = lines[j]
                depth += line.count { it == ')' } - line.count { it == '(' }
                if (depth < 0) return true
                if (line.trim().endsWith("{") || line.trim() == "}") return false
            }
            return false
        }
        return lines.indices.filter { i -> declaration.containsMatchIn(lines[i]) }.mapNotNull { i ->
            val text = lines[i].trim()
            val name = property.find(text)?.groupValues?.get(1)
            when {
                "public companion object" in text -> null

                kdocAbove(i) != null -> null

                name != null && insideParameterList(i) -> null

                name != null -> {
                    // the KDoc of the enclosing class may document it with @property
                    val indent = lines[i].indexOfFirst { !it.isWhitespace() }
                    val owner = (i - 1 downTo 0).firstOrNull { j ->
                        lines[j].isNotBlank() && lines[j].indexOfFirst { !it.isWhitespace() } < indent &&
                            Regex("""\b(class|object|interface)\b""").containsMatchIn(lines[j])
                    }
                    val documented = owner?.let(::kdocAbove)?.let { Regex("""@property\s+$name\b""").containsMatchIn(it) } == true
                    if (documented) null else "${i + 1}: $text"
                }

                else -> "${i + 1}: $text"
            }
        }
    }
}
