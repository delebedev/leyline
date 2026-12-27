package leyline.architecture

import com.tngtech.archunit.core.domain.JavaFieldAccess
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.fields
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.architecture.EngineArchitecture.kotlinName
import leyline.architecture.EngineArchitecture.named
import java.nio.file.Files

/**
 * Enforces the runtime boundary direction defined by ADR 0015: match
 * orchestration may depend on immutable engine-facing values, but direct Forge
 * dependencies stay behind the engine boundary under ADR 0014's retained
 * confinement rationale. Alongside it, the single-owner rules for cut
 * installation, command arbitration, and the action window lifecycle.
 *
 * Per-prompt-family ownership lives in [PromptRouteBoundaryTest]; projection
 * value boundaries live in [ValueProjectionBoundaryTest].
 */
class RuntimeBoundaryTest :
    FunSpec({

        tags(UnitTag)

        val classes = EngineArchitecture.mainClasses

        test("match Forge dependencies stay within the allowlist") {
            // An upper bound, not an expected-equality snapshot: a listed class may
            // shed its Forge dependency without editing this test, while any new
            // Forge-touching class in leyline.match fails. Remove names only after
            // their dependencies are gone.
            noClasses()
                .that()
                .resideInAPackage("leyline.match..")
                .and()
                .haveNameNotMatching(named(forgeCoupledMatchClasses))
                .should()
                .dependOnClassesThat()
                .resideInAPackage("forge..")
                .because("ADR 0014's retained confinement rule keeps direct Forge coupling behind the engine boundary")
                .check(classes)
        }

        test("one exchange owns iterative command arbitration") {
            // Targeting and mana-source payment have different domains but one
            // cross-thread handshake. A second command queue in this package means
            // the deadline/delivery race has to be fixed twice again.
            noClasses()
                .that()
                .resideInAPackage("leyline.bridge.coord..")
                .and()
                .haveNameNotMatching(named("leyline.bridge.coord.InteractiveCommandExchange"))
                .should()
                .dependOnClassesThat()
                .haveFullyQualifiedName("java.util.concurrent.LinkedBlockingQueue")
                .because("iterative command arbitration stays centralized in one exchange")
                .check(classes)
        }

        test("the cut installer is the only production projection commit caller") {
            val callers =
                classes
                    .flatMap { it.methodCallsFromSelf }
                    .filter {
                        it.targetOwner.name == "leyline.game.state.GameBridge" &&
                            kotlinName(it.target.name) == "commitProjection" &&
                            it.originOwner.name.substringBefore('$') != "leyline.game.state.GameBridge"
                    }.map { it.originOwner.name.substringBefore('$') }
                    .toSet()

            callers shouldBe setOf("leyline.bridge.coord.CoordinatorCutInstaller")
        }

        test("projection state field writers match the publication and engine-shell inventory") {
            val bridge = classes.single { it.name == "leyline.game.state.GameBridge" }
            val writers =
                bridge.fieldAccessesFromSelf
                    .filter { it.target.name == "projectionState" && it.accessType == JavaFieldAccess.AccessType.SET }
                    .map { kotlinName(it.origin.name) }
                    .toSet()

            writers shouldBe
                setOf(
                    "<init>",
                    "getOrAllocInstanceId",
                    "installProjection",
                    "replaceProjectionStateForTest",
                    "resetForPuzzle",
                    "updateProjection",
                )
        }

        // Whether the projection argument is null is not visible in ArchUnit. Review new single-feed
        // state publications for viewer isolation; confirmations without a projection need no exception.
        test("only reviewed seat-scoped paths publish state to a single feed") {
            val root = EngineArchitecture.sourceRoot.resolve("leyline/bridge/coord")
            // A different transition at the same install site can advance other viewers' cursors.
            // Bytecode call counts cannot tell which projection was passed.
            val publications = mutableMapOf<String, List<String>>()
            Files.walk(root).use { files ->
                files.filter { it.toString().endsWith(".kt") }.forEach { file ->
                    val calls =
                        preparedCutCalls(Files.readString(file))
                            .filterNot(nullProjection::containsMatchIn)
                            .map {
                                it
                                    .substringAfter("PreparedCut.prepare(")
                                    .dropLast(1)
                                    .filterNot(Char::isWhitespace)
                                    .removeSuffix(",")
                            }
                    if (calls.isNotEmpty()) publications[file.fileName.toString()] = calls.sorted()
                }
            }
            val bundle = "prior,planner,prepared.bundle.messages,prepared.transition,prepared.closesPlaybackFrame"
            publications shouldBe
                mapOf(
                    "MatchActionWindowRuntime.kt" to listOf("prior,planner,messages,prepared.transition,prepared.closesPlaybackFrame"),
                    "MatchBlockingInteractionRuntime.kt" to listOf(bundle, bundle),
                    "MatchLifecycleRuntime.kt" to
                        listOf(
                            "prior,planner,messages,full.transition,closesPlaybackFrame=false",
                            "prior,planner,prepared.messages,prepared.transition,closesPlaybackFrame=false",
                        ),
                    "MatchReconnectRuntime.kt" to listOf("prior,planner,messages,transition,closesPlaybackFrame=false"),
                    "MatchTargetingInteractionRuntime.kt" to listOf(bundle),
                )
        }

        test("mulligan handling leaves identity reset to the redraw transaction") {
            val handler = classes.single { it.name == "leyline.match.MulliganHandler" }
            classes
                .filter { it.name.substringBefore('$') == handler.name }
                .flatMap { it.methodCallsFromSelf }
                .filter { kotlinName(it.target.name) == "resetInstanceIds" }
                .shouldBeEmpty()
        }

        test("pending actions read visibility and prompt correlation from the window runtime") {
            val bridge = "leyline.bridge.handoff.GameActionBridge"
            val pending = classes.get("$bridge\$PendingAction")
            val runtime = "$bridge\$ActionWindowRuntime"

            fun callsToRuntime(owner: String) =
                classes
                    .get(owner)
                    .methodCallsFromSelf
                    .filter { it.targetOwner.name == runtime }
                    .map { kotlinName(it.target.name) }

            assertSoftly {
                pending.fields.filter { it.name in setOf("published", "claimed", "promptGameStateId") }.shouldBeEmpty()
                callsToRuntime(pending.name) shouldContain "promptGameStateId"
                callsToRuntime(bridge) shouldContain "isVisible"
            }
        }

        test("only the continuation waits for a seat horizon in the match layer") {
            val callers =
                classes
                    .filter { it.packageName == "leyline.match" }
                    .flatMap { it.methodCallsFromSelf }
                    .filter { kotlinName(it.target.name) == "awaitSeatHorizonWithTimeout" }
                    .map { it.originOwner.name.substringBefore('$') }
                    .toSet()
            callers shouldBe setOf("leyline.match.MatchRuntimeContinuation")
        }

        test("delivery observes committed output without making gameplay decisions") {
            val observer = classes.get("leyline.match.MatchRuntimeDeliveryObserver")
            val continuation = classes.get("leyline.match.MatchRuntimeContinuation")
            val calls = listOf(observer, continuation, classes.get("leyline.match.MatchSession")).flatMap { it.methodCallsFromSelf }
            assertSoftly {
                observer.methodCallsFromSelf.map { kotlinName(it.target.name) } shouldContainAll
                    listOf("getDeliverySignal", "deliverRuntimeHorizon")
                observer.methodCallsFromSelf
                    .filter { kotlinName(it.target.name) in setOf("submitGREMessage", "awaitPriority", "getPrioritySignal") }
                    .shouldBeEmpty()
                continuation.methodCallsFromSelf.map { kotlinName(it.target.name) } shouldContainAll
                    listOf("drainCoordinatorBarrier", "committedGameOverOutcome")
                calls
                    .filter { kotlinName(it.target.name) in setOf("getOutcome", "gameIsOver", "submitRuntimeToken", "shouldAutoPass") }
                    .shouldBeEmpty()
            }
        }

        test("transport, session and playback leave sequence allocation to the engine") {
            val clients =
                classes.filter {
                    it.packageName.startsWith("leyline.match") ||
                        it.packageName.startsWith("leyline.infra") ||
                        it.name.substringBefore('$') == "leyline.game.GamePlayback"
                }
            val allocators = setOf("nextGsId", "nextMsgId", "setGsId", "setMsgId", "allocateOutputOrdinal")
            assertSoftly {
                clients
                    .flatMap { it.directDependenciesFromSelf }
                    .filter { it.targetClass.simpleName in setOf("MessageCounter", "LogicalSequencePlanner") }
                    .shouldBeEmpty()
                clients.flatMap { it.methodCallsFromSelf }.filter { kotlinName(it.target.name) in allocators }.shouldBeEmpty()
            }
        }

        test("settled prompt families share a lifecycle owner") {
            val runtime = classes.single { it.name == "leyline.bridge.coord.MatchPromptRuntimeSet" }
            assertSoftly {
                runtime.constructorCallsFromSelf.count { it.targetOwner.simpleName == "SettledPromptOwner" } shouldBe 1
                runtime.methodCallsFromSelf.count { kotlinName(it.target.name) == "own" } shouldBe 4
            }
            classes
                .filter { !it.isInterface && it.isAssignableTo("leyline.bridge.coord.PromptLifecycle") }
                .map { it.simpleName }
                .toSet() shouldBe
                setOf(
                    "SettledPromptOwner",
                    "MatchBlockingInteractionRuntime",
                    "MatchTargetingInteractionRuntime",
                    "MatchManaSourcePaymentRuntime",
                )
        }

        test("accumulated settings state has one runtime owner") {
            // Inspect declared fields rather than all dependencies: protocol
            // heads and builders may handle immutable SettingsMessage values,
            // but only the runtime may retain one across requests.
            fields()
                .that()
                .haveRawType("wotc.mtgo.gre.external.messaging.Messages\$SettingsMessage")
                .should()
                .beDeclaredInClassesThat()
                .haveFullyQualifiedName("leyline.bridge.coord.PriorityPolicyRuntime")
                .because("only the priority runtime may retain accumulated client settings")
                .check(classes)
        }

        test("response handlers do not reconstruct Forge identities") {
            val handlers =
                setOf(
                    "ActionPerformer",
                    "CombatHandler",
                    "DeferredCastCostInteractionHandler",
                    "ManaSourcePaymentHandler",
                    "TargetingHandler",
                )
            val identityReads = setOf("getForgeCardId", "getInstanceIdMap", "getPlayer", "getPlayers", "findCard")
            val deferred = classes.get("leyline.match.DeferredCastCostInteractionHandler")
            val claimOperations =
                setOf("currentDeferredCastPrompt", "completeActionClaim", "failActionClaim", "sendBundledGRE", "commitProjection")
            assertSoftly {
                classes
                    .filter { it.packageName == "leyline.match" && it.name.substringAfterLast('.').substringBefore('$') in handlers }
                    .flatMap { it.methodCallsFromSelf }
                    .filter { kotlinName(it.target.name) in identityReads }
                    .shouldBeEmpty()
                deferred.methodCallsFromSelf.filter { kotlinName(it.target.name) in claimOperations }.shouldBeEmpty()
                deferred.directDependenciesFromSelf
                    .filter { it.targetClass.simpleName in setOf("DeferredCastPrompt", "BundleBuilder") }
                    .shouldBeEmpty()
                classes
                    .get("leyline.match.CombatHandler")
                    .directDependenciesFromSelf
                    .filter { it.targetClass.simpleName == "DamageAssignmentValue" }
                    .shouldBeEmpty()
            }
        }
    })

/**
 * Match-layer classes that still hold a direct Forge dependency. Every other
 * class under `leyline.match` reaches Forge only through the engine boundary.
 */
private val forgeCoupledMatchClasses =
    listOf(
        "leyline.match.ActionPerformer",
        "leyline.match.CombatHandler",
        "leyline.match.MatchSession",
        "leyline.match.MatchSessionKt",
        "leyline.match.MulliganHandler",
        "leyline.match.PuzzleHandler",
        "leyline.match.SessionContext",
        "leyline.match.SpectatorSession",
        "leyline.match.TargetingHandler",
    )

private val nullProjection = Regex("""\bprojection\s*=\s*null\b""")

private fun preparedCutCalls(source: String): List<String> {
    val marker = "PreparedCut.prepare("
    val calls = mutableListOf<String>()
    var searchFrom = 0
    while (true) {
        val start = source.indexOf(marker, searchFrom)
        if (start < 0) return calls
        var depth = 1
        var cursor = start + marker.length
        while (cursor < source.length && depth > 0) {
            when (source[cursor]) {
                '(' -> depth++
                ')' -> depth--
            }
            cursor++
        }
        check(depth == 0) { "Unclosed PreparedCut.prepare call" }
        calls += source.substring(start, cursor)
        searchFrom = cursor
    }
}
