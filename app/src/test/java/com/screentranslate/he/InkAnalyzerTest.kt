package com.screentranslate.he

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class InkAnalyzerTest {

    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF202020.toInt()

    /** A [w]x[h] box of [bg] with filled rectangles standing in for lines of letters. */
    private fun box(w: Int, h: Int, bg: Int, vararg rects: IntArray): IntArray {
        val px = IntArray(w * h) { bg }
        for (r in rects) for (y in r[1] until r[3]) for (x in r[0] until r[2]) px[y * w + x] = black
        return px
    }

    @Test
    fun oneLineAtTheLeft() {
        val ink = InkAnalyzer.measure(box(200, 40, white, intArrayOf(10, 12, 80, 28)), 200, 40, white, white)
        assertNotNull(ink)
        assertEquals(10, ink!!.left); assertEquals(80, ink.right)
        assertEquals(12, ink.top); assertEquals(28, ink.bottom)
        assertEquals(1, ink.lines); assertEquals(16, ink.lineInk)
    }

    @Test
    fun centeredAndRightTextAreTold() {
        val centered = InkAnalyzer.measure(box(200, 40, white, intArrayOf(70, 12, 130, 28)), 200, 40, white, white)!!
        assertEquals(70, centered.left); assertEquals(70, 200 - centered.right)
        val right = InkAnalyzer.measure(box(200, 40, white, intArrayOf(140, 12, 195, 28)), 200, 40, white, white)!!
        assertEquals(140, right.left); assertEquals(5, 200 - right.right)
    }

    @Test
    fun threeLinesAreCounted() {
        val rects = arrayOf(intArrayOf(5, 10, 150, 22), intArrayOf(5, 30, 140, 42), intArrayOf(5, 50, 90, 62))
        val ink = InkAnalyzer.measure(box(200, 80, white, *rects), 200, 80, white, white)!!
        assertEquals(3, ink.lines); assertEquals(12, ink.lineInk)
        assertEquals(10, ink.top); assertEquals(62, ink.bottom)
    }

    @Test
    fun theDotOfAnIDoesNotSplitALine() {
        // Letter body rows 12..28, a dot 1 row above with a 1 row gap
        val rects = arrayOf(intArrayOf(10, 12, 60, 28), intArrayOf(30, 9, 33, 11))
        val ink = InkAnalyzer.measure(box(100, 40, white, *rects), 100, 40, white, white)!!
        assertEquals(1, ink.lines)
        assertEquals(9, ink.top)
    }

    @Test
    fun lightTextOnADarkButton() {
        val blue = 0xFF0B57D0.toInt()
        val px = IntArray(160 * 48) { blue }
        for (y in 16 until 32) for (x in 50 until 110) px[y * 160 + x] = 0xFFFFFFFF.toInt()
        val ink = InkAnalyzer.measure(px, 160, 48, blue, blue)!!
        assertEquals(50, ink.left); assertEquals(110, ink.right)
    }

    @Test
    fun gradientBackgroundIsNotInk() {
        val top = 0xFFFFFFFF.toInt(); val bottom = 0xFFB0B0B0.toInt()
        val w = 120; val h = 40
        val px = IntArray(w * h)
        for (y in 0 until h) {
            val g = 255 - (255 - 0xB0) * y / h
            for (x in 0 until w) px[y * w + x] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }
        for (y in 15 until 27) for (x in 20 until 70) px[y * w + x] = black
        val ink = InkAnalyzer.measure(px, w, h, top, bottom)!!
        assertEquals(20, ink.left); assertEquals(70, ink.right)
        assertEquals(15, ink.top); assertEquals(27, ink.bottom)
    }

    @Test
    fun emptyOrBusyBoxesGiveNothing() {
        assertNull(InkAnalyzer.measure(box(100, 30, white), 100, 30, white, white)) // no letters
        val busy = IntArray(100 * 30) { if (it % 10 < 7) black else white } // mostly covered, like a photo
        assertNull(InkAnalyzer.measure(busy, 100, 30, white, white))
    }
}
