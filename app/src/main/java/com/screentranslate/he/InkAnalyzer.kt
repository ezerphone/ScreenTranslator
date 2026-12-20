package com.screentranslate.he

import kotlin.math.abs
import kotlin.math.max

/**
 * Where the letters really are inside a box, in the box's own pixels ([right] and [bottom] are
 * exclusive), how many lines of text there are and how tall the letters of one line are.
 */
class Ink(val left: Int, val top: Int, val right: Int, val bottom: Int, val lines: Int, val lineInk: Int)

/**
 * Measures text on a picture of its box. Pure arithmetic on pixels (no Android classes), so it can
 * be tested on a computer.
 */
object InkAnalyzer {

    /** Distance (sum of the three channel differences) below which letters cannot be told apart. */
    private const val MIN_CONTRAST = 90

    /**
     * [pixels] are the box's ARGB pixels, row by row. The background is [bgTop] at the top and
     * [bgBottom] at the bottom (a gradient when they differ). Returns null when the letters cannot
     * be told from the background, or the box is mostly something else (a photo, a filled icon).
     */
    fun measure(pixels: IntArray, width: Int, height: Int, bgTop: Int, bgBottom: Int): Ink? {
        if (width < 6 || height < 6 || pixels.size < width * height) return null

        // The outermost pixel ring is skipped: borders and rounded corners of the view itself.
        val dist = IntArray(width * height)
        var farthest = 0
        for (y in 1 until height - 1) {
            val bg = blend(bgTop, bgBottom, y, height)
            for (x in 1 until width - 1) {
                val d = distance(pixels[y * width + x], bg)
                dist[y * width + x] = d
                if (d > farthest) farthest = d
            }
        }
        if (farthest < MIN_CONTRAST) return null
        val threshold = max(MIN_CONTRAST / 2, farthest * 3 / 10) // faint edges of letters count too

        val rowInk = IntArray(height)
        val colInk = IntArray(width)
        var total = 0
        for (y in 1 until height - 1) {
            for (x in 1 until width - 1) {
                if (dist[y * width + x] >= threshold) {
                    rowInk[y]++
                    colInk[x]++
                    total++
                }
            }
        }
        if (total == 0 || total > (width - 2) * (height - 2) * 55 / 100) return null

        var left = 1
        while (colInk[left] == 0) left++
        var right = width - 1
        while (colInk[right - 1] == 0) right--
        var top = 1
        while (rowInk[top] == 0) top++
        var bottom = height - 1
        while (rowInk[bottom - 1] == 0) bottom--

        // Lines: bands of rows with ink. Small gaps (the dot of an i, an accent) do not split a line.
        val runs = ArrayList<IntArray>()
        var y = top
        while (y < bottom) {
            if (rowInk[y] == 0) {
                y++
                continue
            }
            val start = y
            while (y < bottom && rowInk[y] > 0) y++
            runs += intArrayOf(start, y)
        }
        val tallest = runs.maxOf { it[1] - it[0] }
        val gapLimit = max(1, tallest * 12 / 100)
        val bands = ArrayList<IntArray>()
        for (run in runs) {
            val last = bands.lastOrNull()
            if (last != null && run[0] - last[1] <= gapLimit) last[1] = run[1] else bands += run.copyOf()
        }
        val heights = bands.map { it[1] - it[0] }.sorted()
        return Ink(left, top, right, bottom, bands.size, heights[heights.size / 2])
    }

    private fun blend(top: Int, bottom: Int, y: Int, height: Int): Int {
        if (top == bottom) return top
        val t = y * 256 / height
        fun ch(shift: Int): Int {
            val a = (top shr shift) and 0xFF
            val b = (bottom shr shift) and 0xFF
            return a + (b - a) * t / 256
        }
        return (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private fun distance(a: Int, b: Int): Int =
        abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) +
            abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) +
            abs((a and 0xFF) - (b and 0xFF))
}
