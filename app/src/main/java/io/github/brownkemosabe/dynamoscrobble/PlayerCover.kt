package io.github.brownkemosabe.dynamoscrobble

import android.graphics.Bitmap

/** Rules for keeping the cover a player shows. Pure where it can be, so it is tested without a phone. */
object PlayerCover {
    /** Album covers are square. A video frame, a banner or a tiny icon is not kept. */
    fun usable(width: Int, height: Int): Boolean = minOf(width, height) >= 120 && kotlin.math.abs(width - height) * 20 <= maxOf(width, height)

    /** Video apps show a frame of the video; stations show a logo. Neither is the album's cover. */
    fun mayKeep(source: ScrobbleSource): Boolean = source != ScrobbleSource.YOUTUBE_MUSIC && source != ScrobbleSource.TUNEIN_RADIO

    /** A coarse sample of the picture: enough to tell two covers apart. */
    fun fingerprint(b: Bitmap): Int {
        var h = 31 * b.width + b.height
        for (y in 0 until 8) for (x in 0 until 8) h = 31 * h + b.getPixel(x * (b.width - 1) / 7, y * (b.height - 1) / 7)
        return h
    }
}
