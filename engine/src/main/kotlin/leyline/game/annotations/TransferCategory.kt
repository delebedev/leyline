package leyline.game.annotations

/**
 * Zone transfer categories for client protocol annotations.
 *
 * When a card moves between zones, the annotation carries a `category` string
 * that the client uses to pick the right animation and log text.
 * These are the known protocol values.
 *
 * [label] is the exact string written into the protobuf `KeyValuePairInfo`.
 */
enum class TransferCategory(
    val label: String,
) {
    PlayLand("PlayLand"),
    CastSpell("CastSpell"),
    Resolve("Resolve"),
    Destroy("Destroy"),
    Sacrifice("Sacrifice"),
    Countered("Countered"),
    Bounce("Bounce"),
    Draw("Draw"),
    Discard("Discard"),
    Mill("Mill"),
    Exile("Exile"),
    Return("Return"),
    Search("Search"),
    Put("Put"),
    Surveil("Surveil"),
    Foretell("Foretell"),
    Warp("Warp"),
    SbaDamage("SBA_Damage"),
    SbaZeroToughness("SBA_ZeroToughness"),
    SbaDeathtouch("SBA_Deathtouch"),
    SbaLegendRule("SBA_LegendRule"),
    SbaUnattachedAura("SBA_UnattachedAura"),
    ZoneTransfer("ZoneTransfer"),
}
