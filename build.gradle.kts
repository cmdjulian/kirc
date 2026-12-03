import org.graalvm.buildtools.gradle.dsl.GraalVMExtension
import org.graalvm.buildtools.gradle.dsl.GraalVMReachabilityMetadataRepositoryExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.graalvm.native) apply false
    alias(libs.plugins.kover)
}

val publishedModules = setOf("kirc", "kirc-coroutines", "kirc-reactor", "kirc-testing")

subprojects {
    group = "de.cmdjulian.kirc"

    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        configure<KotlinJvmProjectExtension> {
            jvmToolchain(21)
            compilerOptions {
                jvmTarget = JvmTarget.JVM_21
                javaParameters = true
                freeCompilerArgs.addAll("-Xjsr305=strict")
            }
        }

        dependencies {
            "testImplementation"(platform(rootProject.libs.junit.bom))
            "testImplementation"(rootProject.libs.junit.jupiter)
            "testImplementation"(rootProject.libs.assertj)
            "testRuntimeOnly"(rootProject.libs.junit.platform.launcher)
        }

        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
        }
    }

    pluginManager.withPlugin("org.graalvm.buildtools.native") {
        // kirc must work natively without any reachability metadata, so the shared repository stays off.
        (the<GraalVMExtension>() as ExtensionAware).extensions.configure<GraalVMReachabilityMetadataRepositoryExtension> {
            enabled = false
        }
    }

    if (name in publishedModules) pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        configure<KotlinJvmProjectExtension> {
            explicitApi()
        }

        apply(plugin = "maven-publish")

        configure<JavaPluginExtension> {
            withSourcesJar()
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
                        scm {
                            url = "https://github.com/cmdjulian/kirc"
                        }
                    }
                }
            }
        }

        // JitPack rewrites the group of Gradle module metadata, which breaks transitive resolution between
        // the modules. Without module metadata consumers fall back to the POMs, which JitPack handles correctly.
        if (System.getenv("JITPACK") == "true") {
            tasks.withType<GenerateModuleMetadata>().configureEach { enabled = false }
        }
    }
}

dependencies {
    kover(project(":kirc"))
    kover(project(":kirc-coroutines"))
    kover(project(":kirc-reactor"))
    kover(project(":kirc-testing"))
}
