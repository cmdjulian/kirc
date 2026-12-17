import java.util.zip.ZipFile
import javax.inject.Inject

// The kirc CLI (Skopeo + crane-style registry tool) on kirc and kirc-coroutines (published API only), compiled with
// nativeCompile. Not published as a library; released as native binaries and a fat JAR.
// nativeSmokeTest runs the native binary against the integration registries (integration/registries.sh), smokeTest
// the same script against the JVM build.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.graalvm.native)
    alias(libs.plugins.git.properties)
    application
}

// -Pversion=... (the release builds pass the tag's version) wins over git describe: with two tags on one commit (v2.1.3
// and v2.1.4) describe picks the older one, and the v2.1.4 binaries reported 2.1.3
val explicitVersion: String? = gradle.startParameter.projectProperties["version"]

gitProperties {
    failOnNoGitDirectory = false
    keys = listOf(
        "git.closest.tag.name",
        "git.closest.tag.commit.count",
        "git.commit.id.abbrev",
        "git.build.version",
        "git.dirty",
    )
    val closestTag = explicitVersion ?: providers.exec {
        commandLine("git", "describe", "--tags", "--abbrev=0")
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim()
    val closestTagCount = if (explicitVersion != null) {
        "0"
    } else if (closestTag.isEmpty()) {
        ""
    } else {
        providers.exec {
            commandLine("git", "rev-list", "$closestTag..HEAD", "--count")
            isIgnoreExitValue = true
        }.standardOutput.asText.get().trim()
    }
    customProperty("kirc.git.tag", closestTag)
    customProperty("kirc.git.tag.commit.count", closestTagCount)
}

// With -Pkirc.ci.stable=true (the Build workflow) the per-commit git.properties (commit id and count) stays out of the
// build cache keys of the tasks that take the runtime classpath (tests, nativeCompile), so an unchanged CLI restores
// FROM-CACHE on the next commit; the restored outputs may then report an older commit, which CI does not check. Releases
// never set it, so their binaries always carry their own git.properties.
if (providers.gradleProperty("kirc.ci.stable").map(String::toBoolean).getOrElse(false)) {
    normalization { runtimeClasspath { ignore("git.properties") } }
}

dependencies {
    implementation(project(":kirc"))
    implementation(project(":kirc-kotlin"))
    implementation(project(":kirc-coroutines"))
    implementation(libs.clikt)
    implementation(libs.clikt.markdown)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.commons.compress)
    implementation(libs.aircompressor)
    implementation(libs.mcp.kotlin.sdk.server)
    // the SLF4J provider for kirc's logging (warnings to stderr, see configureLogging in Main.kt)
    runtimeOnly(libs.slf4j.simple)
}

application {
    mainClass = "de.cmdjulian.kirc.cli.MainKt"
    applicationName = "kirc"
    applicationDefaultJvmArgs = listOf(
        "--enable-native-access=ALL-UNNAMED",
        "--sun-misc-unsafe-memory-access=allow",
    )
}

graalvmNative {
    val isQuickBuild = providers.gradleProperty("quickBuild").map(String::toBoolean).orElse(false)
    binaries.named("main") {
        imageName = "kirc"
        mainClass = application.mainClass
        quickBuild = isQuickBuild
        if (!isQuickBuild.get()) {
            buildArgs.add("-O3")
        }
        // The only place -march is set. Local builds tune to this machine; releases pass a portable level per target
        // (-PnativeMarch=haswell). Only features of that level are used, crypto included: x86-64-v3 lacks AES/CLMUL, so
        // TLS runs in software there and costs about 25x the CPU; haswell is x86-64-v3 plus AES and CLMUL.
        buildArgs.add("-march=${providers.gradleProperty("nativeMarch").getOrElse("native")}")
        // Linux: everything but libc is linked statically (--static-nolibc), so the binary needs glibc at run time.
        // -PnativeLibc=musl (CI, linux-amd64 releases) links fully statically against musl instead: no libc dependency, so
        // it also runs on Alpine, distroless and old glibc distributions. It needs a musl toolchain (x86_64-linux-musl-gcc
        // on the PATH; setup-graalvm's native-image-musl) and GraalVM only supports it on amd64.
        if (System.getProperty("os.name").lowercase().contains("linux")) {
            when (val libc = providers.gradleProperty("nativeLibc").getOrElse("glibc")) {
                "glibc" -> buildArgs.add("--static-nolibc")
                "musl" -> buildArgs.addAll("--static", "--libc=musl")
                else -> throw GradleException("nativeLibc must be glibc or musl, not '$libc'")
            }
        }
        // Suppress JDK 25 sun.misc.Unsafe deprecation warnings (from aircompressor zstd) in the shipped native binary
        // so stderr and --json output stay clean for humans and agents.
        buildArgs.add("-Dsun.misc.unsafe.memory.access=allow")
    }
    binaries.all {
        resources.autodetect()
    }
}

// The agent skill of the CLI. Its one real copy is .agents/skills/kirc/SKILL.md at the repository root, where coding
// agents working in this repository find it; docs/SKILL.md is a relative git symlink to it. The build copies that real
// file (never a symlink, so Windows checkouts without core.symlinks build the same) into the resources, where
// `kirc skill` reads it in the JVM and in the native image (resources.autodetect() includes it).
// SkillFilesTest fails when the symlink or the embedded copy drifts from it.
val skillFile = rootProject.layout.projectDirectory.file(".agents/skills/kirc/SKILL.md")
tasks.named<ProcessResources>("processResources") {
    from(skillFile) { into("de/cmdjulian/kirc/cli/skill") }
}

// The MCP Kotlin SDK serializes some protocol types through KClass.serializerOrNull(), a reflective lookup of the
// type's `Companion.serializer()` that native-image cannot see. Instead of a hand-kept list, this task generates the
// reachability metadata from the SDK jars: every `X$Companion` class whose bytecode declares a
// `serializer(): KSerializer` method gets its `Companion` field and that method registered. A new or renamed type in an
// SDK update is picked up by the next build.
@CacheableTask
abstract class McpSerializerMetadata : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sdkJars: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val descriptor = "()Lkotlinx/serialization/KSerializer;".encodeToByteArray()
        val types = sortedSetOf<String>()
        sdkJars.files.filter { it.name.endsWith(".jar") }.forEach { jar ->
            ZipFile(jar).use { zip ->
                zip.entries().asSequence()
                    .filter { it.name.startsWith("io/modelcontextprotocol/") && it.name.endsWith("\$Companion.class") }
                    .filter { entry -> zip.getInputStream(entry).use { it.readBytes() }.containsBytes(descriptor) }
                    .forEach { types += it.name.removeSuffix("\$Companion.class").replace('/', '.') }
            }
        }
        check(types.isNotEmpty()) { "no serializable types found in the MCP SDK jars ${sdkJars.files}" }
        val entries = types.joinToString(",\n") { type ->
            "    {\"type\": \"$type\", \"fields\": [{\"name\": \"Companion\"}]},\n" +
                "    {\"type\": \"$type\$Companion\", \"methods\": [{\"name\": \"serializer\", \"parameterTypes\": []}]}"
        }
        val file = outputDir.file("META-INF/native-image/de.cmdjulian/kirc-cli-mcp/reachability-metadata.json").get().asFile
        file.parentFile.mkdirs()
        file.writeText("{\n  \"reflection\": [\n$entries\n  ]\n}\n")
    }

    private fun ByteArray.containsBytes(needle: ByteArray): Boolean = (0..size - needle.size).any { start -> needle.indices.all { this[start + it] == needle[it] } }
}

val mcpSerializerMetadata = tasks.register<McpSerializerMetadata>("mcpSerializerMetadata") {
    sdkJars.from(
        configurations.runtimeClasspath.map { classpath ->
            classpath.incoming.artifactView {
                componentFilter { it is ModuleComponentIdentifier && it.group == "io.modelcontextprotocol" }
            }.files
        },
    )
    outputDir = layout.buildDirectory.dir("generated/mcp-native-metadata")
}
sourceSets.main { resources.srcDir(mcpSerializerMetadata.flatMap { it.outputDir }) }

val gitDescribe = providers.exec {
    commandLine("git", "describe", "--tags", "--always")
    isIgnoreExitValue = true
}
val projectVersion = version.toString()
val fatJarVersion = gitDescribe.result.zip(gitDescribe.standardOutput.asText) { result, out ->
    val tag = out.trim().removePrefix("v").removePrefix("V")
    when {
        explicitVersion != null -> projectVersion
        result.exitValue == 0 && tag.isNotEmpty() -> tag
        else -> projectVersion
    }
}

// for the fat JAR's zipTree of the runtime classpath without capturing the script (configuration cache)
interface InjectedArchiveOperations {
    @get:Inject
    val archives: ArchiveOperations
}

tasks.register<Jar>("fatJar") {
    group = "build"
    description = "Builds a standalone runnable fat JAR."
    archiveVersion.set(fatJarVersion)
    archiveClassifier = "all"
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes(
            "Main-Class" to application.mainClass.get(),
            "Enable-Native-Access" to "ALL-UNNAMED",
        )
    }
    from(sourceSets.main.get().output)
    val archives = objects.newInstance<InjectedArchiveOperations>().archives
    from(configurations.runtimeClasspath.map { classpath -> classpath.filter { it.name.endsWith("jar") }.map { archives.zipTree(it) } }) {
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    }
}

val fatJarTask = tasks.named<Jar>("fatJar")
tasks.register("executableJar") {
    group = "build"
    description = "Builds a single-file self-executing JVM binary (shell stub + fat JAR) for Linux/macOS."
    dependsOn(fatJarTask)
    val inputJar = fatJarTask.flatMap { it.archiveFile }
    val outFile = layout.buildDirectory.file(fatJarVersion.map { "libs/kirc-$it" })
    inputs.file(inputJar)
    outputs.file(outFile)
    doLast {
        val jarFile = inputJar.get().asFile
        val target = outFile.get().asFile
        target.parentFile.mkdirs()
        val stub = "#!/bin/sh\nexec java --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow -jar \"\$0\" \"\$@\"\n"
        target.outputStream().use { out ->
            out.write(stub.toByteArray(Charsets.UTF_8))
            jarFile.inputStream().use { it.copyTo(out) }
        }
        target.setExecutable(true, false)
    }
}

// MonthlyReleaseWorkflowTest runs the tag selection of this workflow and ReleaseWorkflowTest checks the step order of
// the release workflow, so a change to either must rerun the tests
tasks.named<Test>("test") {
    inputs
        .file(rootProject.layout.projectDirectory.file(".github/workflows/monthly-release.yml"))
        .withPropertyName("monthlyReleaseWorkflow")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .file(rootProject.layout.projectDirectory.file(".github/workflows/release.yml"))
        .withPropertyName("releaseWorkflow")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

val smokeScript = layout.projectDirectory.file("smoke-test.sh").asFile
val registriesScript = rootProject.layout.projectDirectory.file("integration/registries.sh").asFile

fun Exec.smokeTest(binary: Provider<RegularFile>, state: String) {
    group = "verification"
    inputs.file(smokeScript)
    val stateDir = layout.buildDirectory.dir(state)
    // a local copy: the argument provider must not capture the script (configuration cache)
    val registries = registriesScript.absolutePath
    commandLine("bash", smokeScript.absolutePath)
    argumentProviders.add(
        CommandLineArgumentProvider {
            listOf(binary.get().asFile.absolutePath, registries, stateDir.get().asFile.absolutePath)
        },
    )
    outputs.upToDateWhen { false }
}

tasks.register<Exec>("nativeSmokeTest") {
    description = "Runs every command of the native CLI against the integration registries (needs Docker and GraalVM)."
    dependsOn(tasks.named("nativeCompile"))
    smokeTest(layout.buildDirectory.file("native/nativeCompile/kirc"), "smoke-native")
}

tasks.register<Exec>("smokeTest") {
    description = "Runs every command of the CLI on the JVM against the integration registries (needs Docker)."
    dependsOn(tasks.named("installDist"))
    smokeTest(layout.buildDirectory.file("install/kirc/bin/kirc"), "smoke-jvm")
}

// InstallScriptTest runs scripts/install.sh with a stubbed curl and uname; SmokeTestScriptTest checks the containers of
// smoke-test.sh against the Renovate config; ReadmeClaimsTest checks the README's transport claims against the commands
tasks.test {
    // Isolate tests from the developer's local ~/.config / ~/Library/Application Support/kirc/config.json
    environment("KIRC_CONFIG", "{}")
    val installScript = rootProject.layout.projectDirectory.file("scripts/install.sh")
    inputs.file(installScript).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("installScript")
    systemProperty("kirc.installScript", installScript.asFile.relativeTo(projectDir).path)
    val renovateConfig = rootProject.layout.projectDirectory.file(".github/renovate.json")
    inputs.files(smokeScript, renovateConfig).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("smokeTestScriptTest")
    systemProperty("kirc.smokeScript", smokeScript.relativeTo(projectDir).path)
    systemProperty("kirc.renovateConfig", renovateConfig.asFile.relativeTo(projectDir).path)
    val readme = rootProject.layout.projectDirectory.file("README.md")
    inputs.file(readme).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("readme")
    systemProperty("kirc.readme", readme.asFile.relativeTo(projectDir).path)
    // SkillFilesTest: the canonical skill and its symlink (a symlink is an input by its target's content, so the link
    // itself is passed as a path only)
    inputs.file(skillFile).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("skillFile")
    systemProperty("kirc.skillFile", skillFile.asFile.relativeTo(projectDir).path)
    systemProperty("kirc.skillLink", rootProject.file("docs/SKILL.md").relativeTo(projectDir).path)
    // commands read registry blobs through the blob cache (and scans the NVD cache): never the user's ~/.cache
    environment("XDG_CACHE_HOME", layout.buildDirectory.dir("test-cache").get().asFile.absolutePath)
}
