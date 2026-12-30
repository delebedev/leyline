import leyline.build.GeneratePromptCatalog
import leyline.build.configureTestDefaults
import org.gradle.api.tasks.JavaExec

plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
    alias(libs.plugins.kotlin.serialization)
    id("leyline.test-conventions")
    id("leyline.kotlin-conventions")
}

repositories {
    mavenCentral()
}

val generatePromptCatalog =
    tasks.register<GeneratePromptCatalog>("generatePromptCatalog") {
        catalog.set(layout.projectDirectory.file("prompts.json"))
        output.set(layout.buildDirectory.dir("generated/prompt-catalog"))
    }
kotlin.sourceSets.main { kotlin.srcDir(generatePromptCatalog) }

// Test-support code (headless match harness, simclient tooling) that must not
// ship in the engine jar but needs main's classes and dependencies to compile.
// Consumed by engine tests and the simclient JavaExec task below.
val harness =
    sourceSets.create("harness") {
        compileClasspath += sourceSets.main.get().output + configurations["compileClasspath"]
        runtimeClasspath += sourceSets.main.get().output + configurations["runtimeClasspath"]
    }

// The annotation pages' Fields tables and their known-gaps list, read by the stream checks.
// Any docs directory bundled here must stay out of the docs-only filter in .github/workflows/ci.yml.
val protocolCheckResources =
    tasks.register<Sync>("protocolCheckResources") {
        into(layout.buildDirectory.dir("generated/protocol-check"))
        from(rootProject.file("docs/protocol/annotations")) {
            include("*.md")
            into("protocol/annotations")
        }
        from(rootProject.file("data/simclient/known-annotation-detail-keys.txt")) { into("protocol") }
    }
harness.resources.srcDir(protocolCheckResources)

// Harness needs to see main's `internal` declarations (e.g. ActionMapper helpers),
// same as the built-in test <-> main friend relationship.
kotlin.target.compilations
    .getByName("harness")
    .associateWith(kotlin.target.compilations.getByName("main"))

// Kotest project config, tags, and the helpers that specs in more than one engine test
// source set use: assertion helpers, the Board/Session test bases and the acceptance runner.
// Kotest stays out of harness, so the harness JavaExec tools do not carry it.
val testSupport = sourceSets.create("testSupport")

// Spec source sets of the lanes that run outside the gate. Each lane compiles and
// instantiates only its own specs, not every spec under src/test.
val forgeCatalogTest = sourceSets.create("forgeCatalogTest")
val simClientTest = sourceSets.create("simClientTest")
simClientTest.resources.srcDir("src/test/resources")
val acceptanceTest = sourceSets.create("acceptanceTest")
acceptanceTest.resources.srcDir("src/test/resources")

val testSourceSets = listOf(sourceSets.test.get(), forgeCatalogTest, simClientTest, acceptanceTest)

// `detektTest` is the test lint entry point (`just lint`, the gate, the pre-push hook),
// so it also covers the specs and support code outside src/test.
tasks.named("detektTest") {
    dependsOn("detektTestSupport", "detektForgeCatalogTest", "detektSimClientTest", "detektAcceptanceTest")
}

// Test source sets also need harness's `internal` declarations (e.g. MatchFlowHarness.drainSink),
// same reason as the harness <-> main associate above.
(listOf(testSupport) + testSourceSets).forEach { set ->
    val compilation = kotlin.target.compilations.getByName(set.name)
    compilation.associateWith(kotlin.target.compilations.getByName("harness"))
    if (set != testSupport) compilation.associateWith(kotlin.target.compilations.getByName("testSupport"))
}

dependencies {
    implementation(platform(libs.netty.bom))
    implementation(project(":domain"))
    implementation(project(":gre-proto"))
    implementation(libs.kotlin.stdlib)
    implementation(libs.serialization.json)
    implementation(libs.protobuf.java.util)
    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)
    implementation(libs.sqlite.jdbc)
    implementation(libs.logback.classic)
    implementation(libs.snakeyaml)
    api(libs.forge.core)
    api(libs.forge.game)
    api(libs.forge.ai)
    api(libs.forge.gui)

    "testSupportImplementation"(libs.kotest.runner)
    "testSupportImplementation"(libs.kotest.assertions)
    testImplementation(libs.archunit)
    testImplementation(libs.kotlin.reflect)
    testImplementation(harness.output)
}

tasks.named<Test>("test") {
    systemProperty("leyline.content.root", rootProject.projectDir.absolutePath)
}

// Default fork count scales with the machine: ~1 fork per 4 cores, capped at 4.
// The CI ARM runners (8 cores) thrash at 4 forks — timing-sensitive specs miss
// their deadlines — so they land on 2; big dev machines get the full 4.
// Override with -PintegrationForks=N.
val integrationForks =
    (project.findProperty("integrationForks") as String?)?.toIntOrNull()
        ?: Runtime
            .getRuntime()
            .availableProcessors()
            .div(4)
            .coerceIn(1, 4)

fun registerEngineTest(
    name: String,
    specs: SourceSet = sourceSets.test.get(),
    configure: Test.() -> Unit,
) = tasks.register<Test>(name) {
    configureTestDefaults()
    systemProperty("leyline.content.root", rootProject.projectDir.absolutePath)
    testClassesDirs = specs.output.classesDirs
    classpath = specs.runtimeClasspath
    configure()
}

registerEngineTest("testUnit") {
    systemProperty("kotest.tags", "UnitTag")
    systemProperty("kotest.framework.parallelism", "8")
}

registerEngineTest("testBoard") {
    systemProperty("kotest.tags", "BoardTag")
    systemProperty("kotest.framework.parallelism", "8")
}

val testGate =
    registerEngineTest("testGate") {
        systemProperty("kotest.tags", "UnitTag | BoardTag")
        // Default 1: measured on the ARM CI runners, parallelism=4 made this step
        // 37-66% slower (283-345s at 1 vs 444/535s at 4) — no in-JVM parallel
        // headroom under job co-tenancy. Override with -PkotestParallelism for
        // local experiments.
        systemProperty("kotest.framework.parallelism", (project.findProperty("kotestParallelism") as String? ?: "1"))
    }

val testIntegration =
    registerEngineTest("testIntegration") {
        systemProperty("kotest.tags", "IntegrationTag")
        maxParallelForks = integrationForks
    }

val testIntegrationStrict =
    registerEngineTest("testIntegrationStrict") {
        (project.findProperty("jfrFile") as String?)?.let { jvmArgs("-XX:StartFlightRecording=filename=$it,settings=profile") }
        systemProperty("kotest.tags", "IntegrationTag")
        maxParallelForks = integrationForks
        outputs.cacheIf { false }
        outputs.upToDateWhen { false }
    }

// Contract and scenario files that tests read live outside the test classpath.
listOf(tasks.named<Test>("test"), testIntegration, testIntegrationStrict).forEach { task ->
    task.configure {
        inputs.dir(rootProject.layout.projectDirectory.dir("data/puzzles"))
        inputs.dir(rootProject.layout.projectDirectory.dir("conformance/contracts"))
    }
}

registerEngineTest("testForgeCatalog", forgeCatalogTest) {
    systemProperty("kotest.tags", "ForgeCatalogTag")
    environment("LEYLINE_CARD_DB", rootProject.projectDir.absolutePath)
    classpath = classpath.filter { !it.name.contains("sqlite-jdbc") }
    maxParallelForks = 1
    inputs.dir(rootProject.layout.projectDirectory.dir("forge/forge-gui/res/cardsfolder"))
    inputs.dir(rootProject.layout.projectDirectory.dir("forge/forge-gui/res/tokenscripts"))
}

registerEngineTest("testAcceptance", acceptanceTest) {
    systemProperty("kotest.tags", "AcceptanceTag")
    (project.findProperty("acceptanceSuites") as String?)?.let { systemProperty("acceptance.suites", it) }
    (project.findProperty("acceptanceScenarios") as String?)?.let { systemProperty("acceptance.scenarios", it) }
    (project.findProperty("acceptanceScry") as String?)?.let { systemProperty("acceptance.scry", it) }
    (project.findProperty("acceptanceContracts") as String?)?.let { systemProperty("acceptance.contracts", it) }
    maxParallelForks = 1
    inputs.dir(rootProject.layout.projectDirectory.dir("data/puzzles"))
    inputs.dir(rootProject.layout.projectDirectory.dir("conformance/contracts"))
}

registerEngineTest("testSimClient", simClientTest) {
    systemProperty("kotest.tags", "SimClientTag")
    systemProperty("kotest.framework.parallelism", (project.findProperty("kotestParallelism") as String? ?: "1"))
}

testIntegration.configure { mustRunAfter(testGate) }
testIntegrationStrict.configure { mustRunAfter(testGate) }

val simclient =
    tasks.register<JavaExec>("simclient") {
        group = "simclient"
        (project.findProperty("jfrFile") as String?)?.let { jvmArgs("-XX:StartFlightRecording=filename=$it,settings=profile") }
        description = "Run standalone simclient deck/puzzle matrices"
        dependsOn(tasks.named("harnessClasses"))
        classpath = sourceSets["harness"].runtimeClasspath
        mainClass.set("leyline.tooling.simclient.SimClientToolKt")
        workingDir = rootProject.projectDir
        args((project.findProperty("simclientArgs") as String?)?.split(" ")?.filter { it.isNotBlank() }.orEmpty())
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
    }

tasks.register<JavaExec>("offerDiffPool") {
    group = "simclient"
    description = "Compare offered plays with Forge's ability enumeration over a list of cards"
    dependsOn(tasks.named("harnessClasses"))
    classpath = sourceSets["harness"].runtimeClasspath
    mainClass.set("leyline.tooling.offerdiff.CardPoolOfferDiffToolKt")
    workingDir = rootProject.projectDir
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
}

tasks.register<JavaExec>("playProbe") {
    group = "simclient"
    description = "Take every offered play of each card-pool state to resolution, answering prompts from the request alone"
    dependsOn(tasks.named("harnessClasses"))
    classpath = sourceSets["harness"].runtimeClasspath
    mainClass.set("leyline.tooling.offerdiff.CardPoolPlayProbeToolKt")
    workingDir = rootProject.projectDir
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
}

// Catalog-load parity: the same fixed-seed games after the desktop-model load and
// the core-only load, each in its own JVM (both loads are JVM-wide), then a
// byte-for-byte comparison of each game's frames. See leyline.tooling.parity.CatalogParityTool.
val catalogParityDir = layout.buildDirectory.dir("catalog-parity")

fun registerCatalogParity(
    name: String,
    vararg command: String,
    configure: JavaExec.() -> Unit = {},
) = tasks.register<JavaExec>(name) {
    group = "verification"
    dependsOn(tasks.named("harnessClasses"))
    classpath = sourceSets["harness"].runtimeClasspath
    mainClass.set("leyline.tooling.parity.CatalogParityToolKt")
    workingDir = rootProject.projectDir
    val dir = catalogParityDir.get().asFile
    // A fresh Forge profile, so neither load reads this machine's Forge preferences.
    systemProperty("user.home", dir.resolve("home").absolutePath)
    jvmArgs("--add-opens", "java.base/java.lang=ALL-UNNAMED")
    args(command.map { it.replace("{dir}", dir.absolutePath) })
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    configure()
}

val catalogParityIndex = registerCatalogParity("catalogParityIndex", "index", "{dir}/catalog-index.json")
val catalogParityDesktop =
    registerCatalogParity("catalogParityDesktop", "play", "desktop", "{dir}/catalog-index.json", "{dir}/desktop") {
        dependsOn(catalogParityIndex)
    }
// A second desktop-model run, in reversed game order, shows what differs between two runs
// of the same load, including any game that depends on the games its JVM played before it.
val catalogParityDesktopRepeat =
    registerCatalogParity("catalogParityDesktopRepeat", "play", "desktop", "{dir}/catalog-index.json", "{dir}/desktop-repeat", "reversed") {
        dependsOn(catalogParityIndex)
        mustRunAfter(catalogParityDesktop)
    }
val catalogParityCore =
    registerCatalogParity("catalogParityCore", "play", "core", "{dir}/catalog-index.json", "{dir}/core") {
        dependsOn(catalogParityIndex)
        mustRunAfter(catalogParityDesktopRepeat)
    }
registerCatalogParity("catalogParity", "compare", "{dir}/desktop", "{dir}/desktop-repeat", "{dir}/core") {
    description = "Play fixed-seed games after each catalog load and compare their frame streams"
    dependsOn(catalogParityDesktop, catalogParityDesktopRepeat, catalogParityCore)
}
