package leyline.copilot

import leyline.bridge.types.SeatId
import leyline.game.codes.DetailKeys
import leyline.game.state.GameBridge
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ManaInfo
import wotc.mtgo.gre.external.messaging.Messages.ManaSpecType
import wotc.mtgo.gre.external.messaging.Messages.SuperType

/** The mana each player has floating, as puzzle lines and in the fidelity report. */
internal object SnapshotManaPool {
    private val puzzleSymbols =
        mapOf(
            ManaColor.White_afc9 to "W",
            ManaColor.Blue_afc9 to "U",
            ManaColor.Black_afc9 to "B",
            ManaColor.Red_afc9 to "R",
            ManaColor.Green_afc9 to "G",
            ManaColor.Colorless_afc9 to "C",
        )

    fun lines(
        gsm: GameStateMessage,
        prefix: (Int) -> String,
    ): List<String> =
        gsm.playersList.flatMap { player ->
            val (lasting, emptying) = player.manaPoolList.partition { it.lasts(gsm) }
            listOfNotNull(
                line("${prefix(player.systemSeatNumber)}manapool", emptying),
                line("${prefix(player.systemSeatNumber)}persistentmana", lasting),
            )
        }

    private fun line(
        key: String,
        mana: List<ManaInfo>,
    ): String? =
        mana
            .flatMap { entry -> List(entry.amount()) { puzzleSymbols[entry.color] }.filterNotNull() }
            .takeIf { it.isNotEmpty() }
            ?.joinToString(" ", prefix = "$key=")

    /** An entry is at least one mana, also without a stated count. */
    private fun ManaInfo.amount(): Int = count.coerceAtLeast(1)

    private fun ManaInfo.lasts(gsm: GameStateMessage): Boolean =
        specsList.any { it.type == ManaSpecType.DoesNotEmpty } ||
            DetailKeys.MANA_SPEC_TYPE_DOES_NOT_EMPTY in riders(gsm)

    /** The detail keys of the `ManaDetails` rows that name this entry. */
    private fun ManaInfo.riders(gsm: GameStateMessage): List<String> =
        gsm.persistentAnnotationsList
            .filter { AnnotationType.ManaDetails in it.typeList && manaId in it.affectedIdsList }
            .flatMap { row -> row.detailsList.map { it.key } }

    /** Whether [this] is snow mana or has a rider, in its specs or its `ManaDetails` row, that the rebuilt mana lacks. */
    private fun ManaInfo.losesProperties(gsm: GameStateMessage): Boolean =
        specsList.any { it.type != ManaSpecType.DoesNotEmpty } ||
            gsm.gameObjectsList.any { it.instanceId == srcInstanceId && SuperType.Snow_a672 in it.superTypesList } ||
            riders(gsm).any { it != DetailKeys.MANA_SPEC_TYPE_DOES_NOT_EMPTY }

    /** Mana absent from a rebuilt pool is `missing`; mana whose other properties are lost is `approximated`. */
    fun fidelity(
        gsm: GameStateMessage,
        bridge: GameBridge,
    ): SnapshotFidelityFeature {
        val expected = gsm.playersList.associate { player -> player.systemSeatNumber to player.manaPoolList.sumOf { it.amount() } }
        val lost = expected.entries.sumOf { (seat, count) -> count - (bridge.getPlayer(SeatId(seat))?.manaPool?.totalMana() ?: 0) }
        val special = gsm.playersList.flatMap { it.manaPoolList }.any { it.losesProperties(gsm) }
        val (status, detail) =
            when {
                lost != 0 -> "missing" to "$lost floating mana not rebuilt"
                special -> "approximated" to "floating mana loses its special properties"
                else -> "carried" to null
            }
        return SnapshotFidelityFeature("mana_pool", status, expected.values.sum(), detail)
    }
}
