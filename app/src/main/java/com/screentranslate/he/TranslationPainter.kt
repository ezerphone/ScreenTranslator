package com.screentranslate.he

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Draws translations over a picture the way Google Lens does — the one routine used by the screen
 * overlay, the photo/shared-image view and the saved image:
 *
 *  - The original text is erased with the background color read around it ([TextStyle]),
 *    as a gradient when the color above and below it differ.
 *  - The Hebrew is written in the original text's color and weight, inside the original's box.
 *  - The size follows the room: as large as fits (it grows when the Hebrew is shorter, shrinks
 *    when it is longer), without splitting a word in the middle. Only when even the smallest
 *    allowed size ([minTextPx]) does not fit does the patch grow downwards.
 *
 * Two kinds of boxes: OCR boxes hug the text, so the box is the text. Boxes of a view (automatic
 * mode) are bigger than the text and carry a measurement of the real letters ([TextStyle.ink]):
 * the Hebrew then sits on the same side as the original (left, centre or right), at the size of
 * the original letters, and only the original letters are erased.
 *
 * [unit] is the size of 1dp in the target's pixels.
 */
class TranslationPainter(private val unit: Float, private val minTextPx: Float) {

    class Placed(
        val block: TranslatedBlock,
        val box: RectF,
        val layout: StaticLayout,
        val textLeft: Float,
        val textTop: Float,
        val clip: RectF?,
        val radius: Float,
    )

    private enum class Anchor { LEFT, CENTER, RIGHT }

    /** Where and how big the text may be. */
    private class Geo(
        val left: Float,
        val top: Float,
        val width: Float,
        val height: Float,
        val lines: Int,
        val lineHeight: Float,
        val maxSize: Float,
        val minSize: Float,
        /** Null: the original rules (a single line centred, several lines from the reading side). */
        val anchor: Anchor?,
        /** The original letters, when measured. */
        val inkBox: RectF?,
    )

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun typeface(bold: Boolean): Typeface =
        if (Build.VERSION.SDK_INT >= 28) {
            Typeface.create(Typeface.SANS_SERIF, if (bold) 700 else 500, false)
        } else {
            Typeface.create(Typeface.SANS_SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
        }

    private fun rectGeometry(block: TranslatedBlock, scale: Float, dx: Float, dy: Float): Geo {
        val r = block.rect
        val lines = max(block.lineCount, 1)
        val left = r.left * scale + dx
        val top = r.top * scale + dy
        val width = max(r.width() * scale, 4 * unit)
        val height = max(r.height() * scale, 4 * unit)
        val lineHeight = height / lines
        // From the original letter size upwards when there is room, downwards when there is not.
        val maxSize = min(min(height * 0.82f, lineHeight * 1.15f), block.maxTextPx ?: Float.MAX_VALUE)
            .coerceAtLeast(minTextPx)
        return Geo(left, top, width, height, lines, lineHeight, maxSize, min(minTextPx, maxSize), null, null)
    }

    private fun inkGeometry(block: TranslatedBlock, ink: Ink, scale: Float, dx: Float, dy: Float, targetWidth: Float): Geo {
        val r = block.rect
        val inkBox = RectF(
            (r.left + ink.left) * scale + dx, (r.top + ink.top) * scale + dy,
            (r.left + ink.right) * scale + dx, (r.top + ink.bottom) * scale + dy
        )
        val nodeLeft = r.left * scale + dx
        val nodeRight = r.right * scale + dx
        val lines = max(1, ink.lines)
        val inkLine = max(ink.lineInk * scale, 4 * unit) // height of the letters of one line
        val lineHeight = inkLine * 1.4f

        // The side the original sits on decides the side of the translation.
        val leftGap = inkBox.left - nodeLeft
        val rightGap = nodeRight - inkBox.right
        val tolerance = max(6 * unit, (nodeRight - nodeLeft) * 0.12f)
        val anchor = when {
            abs(leftGap - rightGap) <= tolerance -> Anchor.CENTER
            leftGap < rightGap -> Anchor.LEFT
            else -> Anchor.RIGHT
        }
        // Room: from the original's edge to the far edge of its view, never off the screen.
        var left = when (anchor) { Anchor.LEFT -> inkBox.left; else -> nodeLeft }
        var right = when (anchor) { Anchor.RIGHT -> inkBox.right; else -> nodeRight }
        left = max(0f, left)
        right = min(targetWidth, right)
        if (right - left < 4 * unit) {
            left = inkBox.left
            right = max(inkBox.right, left + 4 * unit)
        }
        val height = lines * lineHeight
        val top = inkBox.centerY() - height / 2f
        // Letters measure about four fifths of the font size (no ascenders in "acct", descenders in "Apex").
        val maxSize = (inkLine * 1.25f).coerceAtLeast(minTextPx)
        // Smaller than half the original is unreadable; better to let the box grow a little.
        val minSize = max(min(minTextPx, maxSize), maxSize * 0.55f)
        return Geo(left, top, right - left, height, lines, lineHeight, maxSize, minSize, anchor, inkBox)
    }

    /**
     * Places [blocks] (image coordinates) on a target where image point p maps to p * scale + d.
     * [targetWidth] keeps the patches inside the target.
     */
    fun place(
        blocks: List<TranslatedBlock>,
        scale: Float,
        dx: Float,
        dy: Float,
        targetWidth: Float,
    ): List<Placed> = blocks.map { block ->
        val ink = block.style.ink
        val g = if (ink != null) inkGeometry(block, ink, scale, dx, dy, targetWidth) else rectGeometry(block, scale, dx, dy)
        val anchor = g.anchor

        // The patch covers a little more than the original, so no edge of it shows.
        val cover = (g.lineHeight * 0.14f).coerceIn(1f * unit, 6f * unit)
        val textWidth = max(1, g.width.toInt())
        val available = g.height + cover

        val base = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = block.style.foreground
            typeface = typeface(block.style.bold)
        }
        val align = if (anchor == Anchor.CENTER || (anchor == null && g.lines == 1)) {
            Layout.Alignment.ALIGN_CENTER
        } else {
            Layout.Alignment.ALIGN_NORMAL
        }
        val text = block.translated
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }

        fun fits(layout: StaticLayout, size: Float, wholeWords: Boolean): Boolean {
            if (layout.height > available) return false
            if (!wholeWords) return true
            val paint = TextPaint(base).apply { textSize = size }
            return words.all { paint.measureText(it) <= textWidth }
        }

        fun largest(wholeWords: Boolean): StaticLayout? {
            var lo = g.minSize
            var hi = g.maxSize
            var best: StaticLayout? = null
            build(text, base, g.maxSize, textWidth, align, anchor).let { if (fits(it, g.maxSize, wholeWords)) return it }
            repeat(10) {
                val mid = (lo + hi) / 2
                val candidate = build(text, base, mid, textWidth, align, anchor)
                if (fits(candidate, mid, wholeWords)) {
                    best = candidate
                    lo = mid
                } else {
                    hi = mid
                }
            }
            if (best == null) {
                val smallest = build(text, base, g.minSize, textWidth, align, anchor)
                if (fits(smallest, g.minSize, wholeWords)) best = smallest
            }
            return best
        }

        val layout = largest(wholeWords = true)
            ?: largest(wholeWords = false) // a single word wider than the box
            ?: build(text, base, g.minSize, textWidth, align, anchor) // last resort: the patch grows

        val textTop = if (layout.height <= g.height) g.top + (g.height - layout.height) / 2f else g.top
        val box: RectF
        val inkBox = g.inkBox
        if (inkBox != null) {
            // Over the original letters and over wherever the Hebrew lands, nothing else.
            var textLeft = Float.MAX_VALUE
            var textRight = -Float.MAX_VALUE
            for (i in 0 until layout.lineCount) {
                textLeft = min(textLeft, g.left + layout.getLineLeft(i))
                textRight = max(textRight, g.left + layout.getLineRight(i))
            }
            box = RectF(
                max(0f, min(inkBox.left, textLeft) - cover),
                min(inkBox.top, textTop) - cover,
                min(targetWidth, max(inkBox.right, textRight) + cover),
                max(inkBox.bottom, textTop + layout.height) + cover
            )
        } else {
            var boxLeft = g.left - cover
            var boxRight = g.left + g.width + cover
            if (boxRight > targetWidth) boxRight = targetWidth
            if (boxLeft < 0f) boxLeft = 0f
            val boxBottom = max(g.top + g.height + cover, g.top + layout.height + cover)
            box = RectF(boxLeft, g.top - cover, boxRight, boxBottom)
        }
        val clip = block.clip?.let {
            RectF(it.left * scale + dx, it.top * scale + dy, it.right * scale + dx, it.bottom * scale + dy)
        }
        val radius = if (inkBox != null) min(2 * unit, box.height() * 0.25f) else min(4 * unit, box.height() * 0.25f)
        Placed(block, box, layout, g.left, textTop, clip, radius)
    }

    private fun build(
        text: String,
        base: TextPaint,
        size: Float,
        width: Int,
        align: Layout.Alignment,
        anchor: Anchor?,
    ): StaticLayout {
        val paint = TextPaint(base).apply { textSize = size }
        fun make(alignment: Layout.Alignment) = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(alignment)
            .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_RTL)
            .setIncludePad(false)
            .setLineSpacing(0f, 1f)
            .setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
            .build()

        val first = make(align)
        if (anchor != Anchor.LEFT && anchor != Anchor.RIGHT) return first
        // ALIGN_NORMAL is the right edge for Hebrew and the left edge for Latin text; the original's
        // side is what matters, so flip it when it points to the other one.
        val normalIsRight = first.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT
        return if (normalIsRight == (anchor == Anchor.RIGHT)) first else make(Layout.Alignment.ALIGN_OPPOSITE)
    }

    fun draw(canvas: Canvas, placed: List<Placed>) {
        for (p in placed) {
            val style = p.block.style
            canvas.save()
            p.clip?.let { canvas.clipRect(it) } // a row cut off by its list is cut off here too
            if (style.backgroundTop == style.backgroundBottom) {
                fill.shader = null
                fill.color = style.backgroundTop
            } else {
                fill.shader = LinearGradient(
                    0f, p.box.top, 0f, p.box.bottom,
                    style.backgroundTop, style.backgroundBottom, Shader.TileMode.CLAMP
                )
            }
            canvas.drawRoundRect(p.box, p.radius, p.radius, fill)
            canvas.save()
            canvas.translate(p.textLeft, p.textTop)
            p.layout.draw(canvas)
            canvas.restore()
            canvas.restore()
        }
    }

    companion object {
        /** A new image: [source] with the translations drawn on it (for saving). */
        fun render(source: Bitmap, blocks: List<TranslatedBlock>): Bitmap {
            val out = source.copy(Bitmap.Config.ARGB_8888, true)
            // Treat the image as if shown 360dp wide, so it looks like it does on screen.
            val unit = out.width / 360f
            val painter = TranslationPainter(unit, 5.5f * unit)
            painter.draw(Canvas(out), painter.place(blocks, 1f, 0f, 0f, out.width.toFloat()))
            return out
        }
    }
}
