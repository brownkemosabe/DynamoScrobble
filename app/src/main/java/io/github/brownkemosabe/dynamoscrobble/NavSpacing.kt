package io.github.brownkemosabe.dynamoscrobble

/**
 * Spaces the tabs by what is seen: each icon with its name is one block, and the clear room before, between and after the blocks is the
 * same. Equal slots look uneven, because "Discover" fills its slot and "Now" does not.
 */
object NavSpacing {
    /**
     * How far each block moves from the middle of its equal slot. [widths] are the blocks' widths, [room] the width the slots share and
     * [edge] the bar's own padding at either end, which is part of the room seen before the first block and after the last.
     */
    fun shifts(widths: List<Float>, room: Float, edge: Float = 0f): List<Float> {
        if (widths.isEmpty() || room <= 0f) return widths.map { 0f }
        val gap = (room + 2f * edge - widths.sum()) / (widths.size + 1)
        if (gap < 0f) return widths.map { 0f } // very large text: the equal slots cope better
        val slot = room / widths.size
        var at = -edge
        return widths.mapIndexed { i, w -> at += gap; val middle = at + w / 2f; at += w; middle - slot * (i + 0.5f) }
    }
}
