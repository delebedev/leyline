package leyline.game.annotations

import wotc.mtgo.gre.external.messaging.Messages.GroupingContext

/** Library arrangements with a MultistepEffect protocol bracket. */
enum class LibraryArrangementKind(
    val subCategory: Int,
    private val context: GroupingContext,
) {
    Scry(15, GroupingContext.Scry_a0f6),
    Surveil(11, GroupingContext.Surveil),
    ;

    companion object {
        fun of(context: GroupingContext): LibraryArrangementKind? = entries.firstOrNull { it.context == context }
    }
}
