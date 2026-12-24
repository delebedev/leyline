package leyline.architecture

import com.tngtech.archunit.core.domain.AccessTarget
import com.tngtech.archunit.core.domain.JavaAccess
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaCodeUnit
import com.tngtech.archunit.core.domain.JavaModifier
import com.tngtech.archunit.core.importer.ClassFileImporter
import forge.gamemodes.match.input.InputSynchronized

/**
 * Finds the ways Forge can open a desktop input, which waits for a click no Leyline client can send.
 *
 * It walks the calls in bytecode from every engine method and every Forge callback Leyline's controller
 * inherits, through Forge's `forge.player` and `forge.gamemodes.match` code. A call on the controller or the
 * cost decision goes to Leyline's override when there is one.
 */
internal object DesktopInputs {
    private val engine = EngineArchitecture.mainClasses

    private val classes: Map<String, JavaClass> =
        (ClassFileImporter().importPackages("forge.player", "forge.gamemodes.match") + engine).associateBy { it.name }

    /** Leyline's most derived class for each Forge type it extends, by the Forge type's name. */
    private val leylineClassOf: Map<String, JavaClass> =
        listOf("leyline.bridge.forge.PlayerController", "leyline.bridge.forge.CostDecision")
            .map { classes.getValue(it) }
            .flatMap { type -> type.allRawSuperclasses.filter { it.name.startsWith("forge.") }.map { it.name to type } }
            .toMap()

    private val callees = mutableMapOf<JavaCodeUnit, List<JavaCodeUnit>>()

    /** One path per entry method and input it reaches, by "entry -> input". */
    fun paths(): Map<String, List<String>> {
        val callbacks =
            leylineClassOf.values.distinct().flatMap { type ->
                (type.allRawSuperclasses + type.allRawInterfaces)
                    .filter { it.name.startsWith("forge.game.") }
                    .flatMap { it.codeUnits }
                    .mapNotNull { find(type, it.name, parameters(it)) }
            }
        val roots = (callbacks + engine.flatMap { it.codeUnits }).filterNot { '$' in it.name }.toSet()
        return roots.flatMap(::inputsReached).toMap()
    }

    private fun inputsReached(root: JavaCodeUnit): List<Pair<String, List<String>>> {
        val from = mutableMapOf<JavaCodeUnit, JavaCodeUnit?>(root to null)
        val queue = ArrayDeque(listOf(root))
        val found = mutableMapOf<String, List<String>>()
        while (queue.isNotEmpty()) {
            val unit = queue.removeFirst()
            for (input in inputsOpened(unit)) {
                found.getOrPut("${name(root)} -> $input") {
                    generateSequence(unit) { from[it] }.toList().asReversed().map(::name) + input
                }
            }
            for (next in callees.getOrPut(unit) { calls(unit).mapNotNull { resolve(unit, it) } }) {
                if (next !in from) {
                    from[next] = unit
                    queue += next
                }
            }
        }
        return found.toList()
    }

    private fun calls(unit: JavaCodeUnit) = unit.callsFromSelf + unit.codeUnitReferencesFromSelf

    /** An input's own wait calls the one it inherits, which would report the same input twice. */
    private fun inputsOpened(unit: JavaCodeUnit) =
        unit.methodCallsFromSelf
            .filter { unit.name !in WAITS && it.name in WAITS && it.targetOwner.isAssignableTo(InputSynchronized::class.java) }
            .map { it.targetOwner.simpleName }

    private fun resolve(
        caller: JavaCodeUnit,
        call: JavaAccess<*>,
    ): JavaCodeUnit? {
        val owner = call.targetOwner
        val superCall = caller.owner != owner && caller.owner.isAssignableTo(owner.name)
        val receiver = if (superCall) owner else leylineClassOf[owner.name] ?: owner
        val target = call.target as AccessTarget.CodeUnitAccessTarget
        return find(receiver, target.name, target.rawParameterTypes.map { it.name })
    }

    private fun hierarchy(type: JavaClass) = (listOf(type) + type.allRawSuperclasses).mapNotNull { classes[it.name] }

    private fun parameters(unit: JavaCodeUnit) = unit.rawParameterTypes.map { it.name }

    private fun find(
        type: JavaClass,
        method: String,
        parameters: List<String>,
    ): JavaCodeUnit? =
        hierarchy(type).firstNotNullOfOrNull { declaring ->
            declaring.codeUnits.firstOrNull { it.name == method && JavaModifier.BRIDGE !in it.modifiers && parameters(it) == parameters }
        }

    private fun name(unit: JavaCodeUnit) = "${unit.owner.simpleName}.${unit.name}(${unit.rawParameterTypes.joinToString { it.simpleName }})"

    private val WAITS = setOf("showAndWait", "awaitLatchRelease")
}
