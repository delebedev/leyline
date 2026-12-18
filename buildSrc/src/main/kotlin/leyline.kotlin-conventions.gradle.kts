import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi

plugins {
    id("org.jetbrains.kotlin.plugin.power-assert")
}

// The forge submodule publishes its jars to a local repo instead of a remote one.
// Content-filtered to the "forge" group so it never gets consulted for anything else.
repositories {
    maven {
        url = uri("${rootProject.projectDir}/forge/.m2-local")
        content {
            includeGroup("forge")
        }
    }
}

// The jars in forge/.m2-local can lag behind the forge checkout (a rebase, a pin
// change, local Forge edits); every compile, and so every test run, checks first.
tasks.named { it == "compileKotlin" }.configureEach {
    dependsOn(":checkUpstream")
}

// Forge declares Guava's Android flavour, whose hash-based maps iterate in insertion order.
// Gradle would pick the JRE flavour for a JVM consumer, where they iterate in hash order, and
// Forge maps keyed by identity-hashed objects would then change order from one game to the next.
// The version is read from Forge's pom, so a Forge update carries it.
val forgeGuava =
    Regex("<artifactId>guava</artifactId>\\s*<version>([^<]+)</version>")
        .find(rootProject.file("forge/forge-core/pom.xml").readText())
        ?.groupValues
        ?.get(1)
        ?: error("forge/forge-core/pom.xml declares no Guava version")
configurations.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("com.google.guava:guava"))
            .using(variant(module("com.google.guava:guava:$forgeGuava")) {
                attributes {
                    attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.ANDROID))
                }
            })
            .because("Forge's Guava flavour: insertion-ordered hash maps")
    }
}

@OptIn(ExperimentalKotlinGradlePluginApi::class)
powerAssert {
    functions =
        listOf(
            "kotlin.assert",
            "kotlin.test.assertTrue",
            "kotlin.test.assertFalse",
            "kotlin.test.assertNull",
            "kotlin.test.assertEquals",
        )
}
