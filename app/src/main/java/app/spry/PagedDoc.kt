package app.spry

import android.graphics.Canvas
import android.graphics.RectF

/** A document drawn by the app's own code as fixed pages: slides, or laid-out Word pages. */
interface PagedDoc {
    val count: Int
    /** How many points one of this document's units is. */
    val pointsPerUnit: Float
    fun pageWidth(index: Int): Float
    fun pageHeight(index: Int): Float
    /** Draws page [index] with its top-left at the canvas origin, [scale] pixels per unit. */
    fun draw(c: Canvas, index: Int, scale: Float)
    /** The page's text in reading order, with boxes in units. */
    fun text(index: Int): List<Pair<RectF, String>>
}
