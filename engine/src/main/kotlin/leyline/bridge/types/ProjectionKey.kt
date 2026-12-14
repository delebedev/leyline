package leyline.bridge.types

/** A key in the client instance registry. Stack ability keys are distinct from Forge card IDs. */
sealed interface ProjectionKey

/** Stack abilities have their own lifetimes, independent of the source card and other projected objects. */
sealed interface StackAbilityKey : ProjectionKey {
    /** Forge allocates SpellAbility IDs across games. */
    data class FromAbility(
        val forgeAbilityId: Int,
    ) : StackAbilityKey

    /** Fallback for a projected stack entry without a Forge SpellAbility ID. */
    data class FromCard(
        val source: ForgeCardId,
    ) : StackAbilityKey

    companion object {
        fun of(
            forgeAbilityId: Int,
            source: ForgeCardId,
        ): StackAbilityKey = if (forgeAbilityId == 0) FromCard(source) else FromAbility(forgeAbilityId)
    }
}
