package com.screentranslate.he

import android.content.Context
import android.graphics.Canvas
import android.util.TypedValue
import android.view.View

/**
 * The overlay of automatic mode: the translations drawn over the original text, like
 * [TranslationOverlayView] but with no buttons and no touch handling. Its window is created
 * with FLAG_NOT_TOUCHABLE, so every touch goes through to the app underneath.
 */
class AutoTranslationView(
    context: Context,
    private val blocks: List<TranslatedBlock>,
) : View(context) {

    private val painter = TranslationPainter(
        resources.displayMetrics.density,
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 5.5f, resources.displayMetrics)
    )
    private var placed: List<TranslationPainter.Placed> = emptyList()
    private val screenLocation = IntArray(2)

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // The boxes are in screen coordinates; shift them into this window.
        getLocationOnScreen(screenLocation)
        placed = painter.place(
            blocks, 1f, -screenLocation[0].toFloat(), -screenLocation[1].toFloat(), width.toFloat()
        )
        invalidate()
    }

    override fun onDraw(canvas: Canvas) = painter.draw(canvas, placed)
}
