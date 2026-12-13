package leyline.game.state

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.ProjectionKey

/** Projection-owned client identity values and their private compile-time editor. */
object InstanceIdRegistry {
    data class State(
        val nextInstanceId: Int,
        val keyToInstanceId: Map<ProjectionKey, InstanceId>,
        val instanceIdToKey: Map<InstanceId, ProjectionKey>,
    )

    data class IdReallocation(
        val old: InstanceId,
        val new: InstanceId,
    )

    class Planner internal constructor(
        initial: State,
    ) : ProjectionIdentityWorkspace {
        private var nextInstanceId = initial.nextInstanceId
        private val forward = initial.keyToInstanceId.toMutableMap()
        private val reverse = initial.instanceIdToKey.toMutableMap()

        fun peek(key: ProjectionKey): InstanceId? = forward[key]

        override fun getOrAlloc(key: ProjectionKey): InstanceId =
            forward[key] ?: InstanceId(nextInstanceId++).also { id ->
                forward[key] = id
                reverse[id] = key
            }

        fun reserve(): InstanceId = InstanceId(nextInstanceId++)

        fun bind(
            forgeCardId: ForgeCardId,
            instanceId: InstanceId,
        ) {
            nextInstanceId = maxOf(nextInstanceId, instanceId.value + 1)
            val displaced = reverse[instanceId]
            if (displaced != null && displaced != forgeCardId) {
                val fresh = reserve()
                forward[displaced] = fresh
                reverse[fresh] = displaced
            }
            forward[forgeCardId]?.let { old ->
                if (old != instanceId) reverse.remove(old)
            }
            forward[forgeCardId] = instanceId
            reverse[instanceId] = forgeCardId
        }

        fun alias(
            existingKey: ProjectionKey,
            aliasKey: ProjectionKey,
        ): InstanceId {
            val instanceId = getOrAlloc(existingKey)
            val occupied = forward[aliasKey]
            check(occupied == null || occupied == instanceId) { "Projection identity alias already has a different instance id" }
            forward[aliasKey] = instanceId
            reverse[instanceId] = aliasKey
            return instanceId
        }

        fun realloc(forgeCardId: ForgeCardId): IdReallocation {
            if (forgeCardId !in forward) return getOrAlloc(forgeCardId).let { IdReallocation(it, it) }
            return reallocTo(forgeCardId, reserve())
        }

        /**
         * Ends the lifetime of [instanceIds] for every forward key [isReleasable] accepts,
         * so the next lookup of such a key allocates a new instance. Reverse lookup keeps
         * naming the ended instances for rows that still refer to them.
         */
        fun release(
            instanceIds: Set<InstanceId>,
            isReleasable: (ProjectionKey) -> Boolean,
        ) {
            if (instanceIds.isEmpty()) return
            forward.entries.removeIf { (key, id) -> id in instanceIds && isReleasable(key) }
        }

        fun retire(forgeCardIds: Set<ForgeCardId>): List<InstanceId> {
            val retired = forgeCardIds.mapNotNull(forward::remove).toSet()
            retired.forEach(reverse::remove)
            return retired.toList()
        }

        fun reallocTo(
            forgeCardId: ForgeCardId,
            new: InstanceId,
        ): IdReallocation {
            val old = getOrAlloc(forgeCardId)
            check(reverse[new] == null || reverse[new] == forgeCardId) { "Reserved instance id belongs to another card" }
            nextInstanceId = maxOf(nextInstanceId, new.value + 1)
            // Aliases identify one lifetime; advancing only one key leaves staging on a retired identity.
            forward.replaceAll { _, current -> if (current == old) new else current }
            reverse[new] = forgeCardId
            return IdReallocation(old, new)
        }

        fun getForgeCardId(instanceId: InstanceId): ForgeCardId? = reverse[instanceId] as? ForgeCardId

        fun keyOf(instanceId: InstanceId): ProjectionKey? = reverse[instanceId]

        fun replace(state: State) {
            nextInstanceId = state.nextInstanceId
            forward.clear()
            forward.putAll(state.keyToInstanceId)
            reverse.clear()
            reverse.putAll(state.instanceIdToKey)
        }

        fun freeze(): State = State(nextInstanceId, forward.toMap(), reverse.toMap())
    }

    fun initialState(startId: Int = 100): State = State(startId, emptyMap(), emptyMap())
}

/** Private mutable identity operation owned by one tentative projection edit. */
fun interface ProjectionIdentityWorkspace {
    fun getOrAlloc(key: ProjectionKey): InstanceId
}
