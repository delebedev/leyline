package leyline.bridge.bootstrap

import forge.StaticData
import forge.item.PaperCard

/** Fixed singleton scheme deck for the Archenemy Commander preview. Forge shuffles it at game start. */
internal object PreviewSchemes {
    val names =
        listOf(
            "A Premonition of Your Demise",
            "A Reckoning Approaches",
            "Because I Have Willed It",
            "Dark Wings Bring Your Downfall",
            "Delight in the Hunt",
            "Embrace My Diabolical Vision",
            "Every Dream a Nightmare",
            "I Call for Slaughter",
            "I Delight in Your Convulsions",
            "I Will Savor Your Agony",
            "Look Skyward and Despair",
            "My Followers Ascend",
            "My Forces Are Innumerable",
            "My Wealth Will Bury You",
            "Power Without Equal",
            "Realms Befitting My Majesty",
            "Roots of All Evil",
            "The Iron Guardian Stirs",
            "The Very Soil Shall Shake",
            "Your Mistake Is My Triumph",
        )

    fun deck(): List<PaperCard> = names.map(::card)

    fun card(name: String): PaperCard {
        val data = StaticData.instance()
        val card =
            data.variantCards.getCard(name) ?: run {
                data.attemptToLoadCard(name)
                data.variantCards.getCard(name)
            }
        return checkNotNull(card?.takeIf { it.rules.type.isScheme }) { "Missing scheme: $name" }
    }
}
