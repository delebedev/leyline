package leyline.game.data

import forge.StaticData
import forge.game.ability.AbilityFactory
import forge.game.card.Card

/**
 * The descriptions Forge writes while it builds a spell or activated ability line that has
 * none in its script (Adapt, Monstrosity, Bolster, Support, Populate), by the line's ability
 * identity key. Each line is built on a card with no game for its printing.
 *
 * Called only when the catalog index is written ([ForgeCardRepository.writeCatalogIndex]),
 * on the JVM: the index carries the result to every host. Keep it out of anything a browser
 * host reaches when it opens the catalog: with an `AbilityFactory` call in reach, the WasmGC
 * build no longer keeps the reflective constructors of `forge.ai.ability` classes, and the
 * browser AI cannot decide anything (#1268).
 */
internal object ForgeAbilityDescriptions {
    private val ABILITY_KEY = Regex("""^(.+?):face:\d+:ability:\d+:((?:AB|SP)\$.*)$""", RegexOption.DOT_MATCHES_ALL)

    fun describe(identityKeys: Collection<String>): Map<String, String> {
        val hosts = mutableMapOf<String, Card?>()
        return identityKeys
            .mapNotNull { key -> ABILITY_KEY.matchEntire(key)?.destructured?.let { (name, raw) -> Triple(key, name, raw) } }
            .filter { (_, _, raw) -> needsComposedText(parseParams(raw)) }
            .mapNotNull { (key, name, raw) ->
                hosts.getOrPut(name) { host(name) }?.let { description(raw, it) }?.let { key to it }
            }.toMap()
    }

    private fun host(name: String): Card? =
        try {
            Card.fromPaperCard(StaticData.instance().commonCards.getCard(name), null)
        } catch (_: Exception) {
            null
        }

    private fun description(
        raw: String,
        host: Card,
    ): String? =
        try {
            AbilityFactory.getAbility(raw, host).getParam("SpellDescription")
        } catch (_: Exception) {
            null
        }
}
