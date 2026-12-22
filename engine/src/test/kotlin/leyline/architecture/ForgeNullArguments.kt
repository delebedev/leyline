package leyline.architecture

import com.sun.source.tree.CompilationUnitTree
import com.sun.source.tree.ConditionalExpressionTree
import com.sun.source.tree.ExpressionTree
import com.sun.source.tree.IdentifierTree
import com.sun.source.tree.MemberSelectTree
import com.sun.source.tree.MethodInvocationTree
import com.sun.source.tree.ParenthesizedTree
import com.sun.source.tree.Tree
import com.sun.source.tree.TypeCastTree
import com.sun.source.util.JavacTask
import com.sun.source.util.TreePathScanner
import com.sun.source.util.Trees
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.file.Path
import javax.lang.model.element.ExecutableElement
import javax.lang.model.element.TypeElement
import javax.lang.model.type.TypeKind
import javax.tools.ToolProvider
import kotlin.reflect.KParameter
import kotlin.reflect.jvm.kotlinFunction

/** A method by its declaring class and erased parameter types, so overloads stay apart. */
internal data class MethodKey(
    val owner: String,
    val name: String,
    val parameterTypes: List<String>,
)

/** A Kotlin method that overrides Forge's [forgeMethods]; [nonNull] maps a parameter's position to its name. */
internal data class ForgeOverride(
    val kotlinMethod: String,
    val forgeMethods: Set<MethodKey>,
    val nonNull: Map<Int, String>,
)

/** A call in Forge's Java that passes a literal `null` at [nullPositions]. */
internal data class NullCall(
    val method: MethodKey,
    val nullPositions: Set<Int>,
    val location: String,
)

/**
 * Finds the literal `null`s Forge's Java passes to a parameter that a Kotlin override declares non-null.
 *
 * Kotlin checks such a parameter before the method body runs, so the call throws and ends the game, and the
 * compiler cannot warn because Forge's signatures carry no nullability. The overrides come from the compiled
 * classes; the calls come from Forge's sources, resolved by the JDK's own compiler. A cast `null` and a
 * `null` branch of a conditional count; one that reaches the call through a variable is not seen.
 */
internal object ForgeNullArguments {
    private val forgeRoot: Path =
        EngineArchitecture.sourceRoot
            .resolve("../../../../forge")
            .normalize()

    private val sources: List<File> by lazy {
        listOf("forge-core", "forge-game", "forge-ai", "forge-gui").flatMap { module ->
            val root = forgeRoot.resolve("$module/src/main/java").toFile()
            root
                .walk()
                .filter { it.extension == "java" }
                .toList()
                .also { check(it.isNotEmpty()) { "No Forge sources in $root" } }
        }
    }

    /** Every Forge override declared by a Kotlin class in the engine's production and harness output. */
    fun engineOverrides(): List<ForgeOverride> =
        EngineArchitecture.productionAndHarnessClasses
            .filter { type -> (type.allRawSuperclasses + type.allRawInterfaces).any { it.name.startsWith(FORGE) } }
            .flatMap { overridesIn(it.reflect()) }

    fun overridesIn(type: Class<*>): List<ForgeOverride> {
        if (!type.isAnnotationPresent(Metadata::class.java)) return emptyList()
        return supertypes(type)
            .filter { it.name.startsWith(FORGE) }
            .flatMap { it.declaredMethods.asList() }
            .filterNot { it.isSynthetic || Modifier.isStatic(it.modifiers) || Modifier.isPrivate(it.modifiers) }
            .mapNotNull { forge -> implementation(type, forge)?.let { it to forge.key() } }
            .groupBy({ it.first }, { it.second })
            .map { (method, forgeMethods) ->
                ForgeOverride("${type.name}.${method.name}", forgeMethods.toSet(), nonNullParameters(method))
            }
    }

    /** The calls in Forge that pass a literal `null` to a method one of [overrides] implements. */
    fun nullCalls(overrides: List<ForgeOverride>): List<NullCall> {
        val forgeMethods = overrides.flatMap { it.forgeMethods }.toSet()
        val names = forgeMethods.map { it.name }.toSet()
        val anyName = Regex("\\b(${names.joinToString("|")})\\s*\\(")
        val candidates = sources.filter { file -> file.readText().let { "null" in it && anyName.containsMatchIn(it) } }

        val compiler = ToolProvider.getSystemJavaCompiler()
        return compiler.getStandardFileManager(null, null, null).use { files ->
            val options = listOf("-proc:none", "-classpath", System.getProperty("java.class.path"))
            // A call the compiler cannot resolve fails in NullCallScanner; other errors do not matter here.
            val task = compiler.getTask(null, files, {}, options, null, files.getJavaFileObjectsFromFiles(candidates)) as JavacTask
            val units = task.parse().toList()
            task.analyze()
            val scanner = NullCallScanner(task, names)
            units.forEach { scanner.scan(it, null) }
            scanner.calls.filter { it.method in forgeMethods }
        }
    }

    fun violations(
        overrides: List<ForgeOverride>,
        calls: List<NullCall>,
    ): List<String> =
        overrides.flatMap { override ->
            calls.filter { it.method in override.forgeMethods }.flatMap { call ->
                call.nullPositions.mapNotNull(override.nonNull::get).map { parameter ->
                    "${override.kotlinMethod} declares '$parameter' non-null, but Forge passes null at ${call.location}"
                }
            }
        }

    private fun supertypes(type: Class<*>): Set<Class<*>> =
        (listOfNotNull(type.superclass) + type.interfaces).flatMap { supertypes(it) + it }.toSet()

    /** The method [type] itself declares for [forge], looking through the bridge a generic supertype needs. */
    private fun implementation(
        type: Class<*>,
        forge: Method,
    ): Method? {
        val sameName = type.declaredMethods.filter { it.name == forge.name && it.parameterCount == forge.parameterCount }
        val declared = sameName.filter { it.parameterTypes.contentEquals(forge.parameterTypes) }
        if (declared.isEmpty()) return null
        return declared.firstOrNull { !it.isBridge }
            ?: sameName.single { method ->
                !method.isBridge && forge.parameterTypes.zip(method.parameterTypes).all { (general, own) -> general.isAssignableFrom(own) }
            }
    }

    private fun nonNullParameters(method: Method): Map<Int, String> {
        val function = checkNotNull(method.kotlinFunction) { "No Kotlin declaration for $method" }
        return function.parameters
            .filter { it.kind == KParameter.Kind.VALUE }
            .withIndex()
            .filterNot { (_, parameter) -> parameter.type.isMarkedNullable }
            .associate { (position, parameter) -> position to (parameter.name ?: "#$position") }
    }

    private fun Method.key() = MethodKey(declaringClass.name, name, parameterTypes.map { it.canonicalName })

    private class NullCallScanner(
        private val task: JavacTask,
        private val names: Set<String>,
    ) : TreePathScanner<Unit, Unit?>() {
        private val trees = Trees.instance(task)
        val calls = mutableListOf<NullCall>()

        override fun visitMethodInvocation(
            node: MethodInvocationTree,
            unused: Unit?,
        ) {
            val nulls = nullPositions(node, names)
            if (nulls.isNotEmpty()) record(node, nulls)
            super.visitMethodInvocation(node, unused)
        }

        private fun record(
            node: MethodInvocationTree,
            nulls: Set<Int>,
        ) {
            val unit = currentPath.compilationUnit
            val location = location(unit, node)
            val method = trees.getElement(currentPath) as? ExecutableElement
            val owner = method?.enclosingElement as? TypeElement
            check(method != null && owner != null && owner.asType().kind != TypeKind.ERROR) {
                "Cannot resolve the call at $location"
            }
            val ownerName = task.elements.getBinaryName(owner).toString()
            if (!ownerName.startsWith(FORGE)) return
            val key =
                MethodKey(ownerName, method.simpleName.toString(), method.parameters.map { task.types.erasure(it.asType()).toString() })
            // The key must be spelled as reflection spells it, or the call would silently match no override.
            check(Class.forName(ownerName, false, javaClass.classLoader).declaredMethods.any { it.key() == key }) {
                "No compiled method for $key, called at $location"
            }
            // Extra variable arguments are elements of the last parameter, not the parameter itself.
            val last = method.parameters.lastIndex
            val spread = method.isVarArgs && node.arguments.size > method.parameters.size
            val positions = nulls.filterTo(mutableSetOf()) { it < last || (it == last && !spread) }
            if (positions.isNotEmpty()) calls += NullCall(key, positions, location)
        }

        private fun location(
            unit: CompilationUnitTree,
            node: Tree,
        ): String {
            val line = unit.lineMap.getLineNumber(trees.sourcePositions.getStartPosition(unit, node))
            return "${forgeRoot.relativize(Path.of(unit.sourceFile.toUri()))}:$line"
        }
    }

    /** Where [call] passes a literal `null`; empty when it is no call an override of [names] could receive. */
    private fun nullPositions(
        call: MethodInvocationTree,
        names: Set<String>,
    ): Set<Int> {
        val select = call.methodSelect
        // `super.method(null)` runs Forge's own body, never the override.
        val superCall = select is MemberSelectTree && calledName(select.expression) == "super"
        if (superCall || calledName(select) !in names) return emptySet()
        return call.arguments.indices.filterTo(mutableSetOf()) { mayBeNull(call.arguments[it]) }
    }

    private fun calledName(select: ExpressionTree): String? =
        when (select) {
            is MemberSelectTree -> select.identifier.toString()
            is IdentifierTree -> select.name.toString()
            else -> null
        }

    private fun mayBeNull(argument: ExpressionTree): Boolean =
        when (argument) {
            is ParenthesizedTree -> mayBeNull(argument.expression)
            is TypeCastTree -> mayBeNull(argument.expression)
            is ConditionalExpressionTree -> mayBeNull(argument.trueExpression) || mayBeNull(argument.falseExpression)
            else -> argument.kind == Tree.Kind.NULL_LITERAL
        }

    private const val FORGE = "forge."
}
