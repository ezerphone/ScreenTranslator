package com.screentranslate.he

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.util.DisplayMetrics
import android.util.Patterns
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Automatic mode: translates the text of whatever app is open, by itself.
 *
 * It reads the text of the screen from the app's own views (Android's accessibility tree), so it
 * works on interface text only: images and video have no text in that tree and are left alone, and
 * nothing is captured or OCR'd. The translation is drawn over the original text in a window that
 * lets every touch through. Needs the user to turn the service on in Android's accessibility
 * settings once.
 *
 * While the screen scrolls or changes page the translations are removed at once; a moment after
 * it settles, the new text is read and translated.
 */
class AutoTranslateService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AutoTranslateService? = null
            private set

        val isConnected get() = instance != null

        /** Called when the setting is switched, from the main screen or the tile. */
        fun onModeChanged() {
            instance?.modeChanged()
        }

        private const val DEBOUNCE_MS = 250L // wait for events to calm down
        private const val MAX_WAIT_MS = 1500L // ...but never longer than this on a busy screen
        private const val SCREENSHOT_SETTLE_MS = 90L
        private const val MAX_TEXTS = 120
        private const val ERROR_GAP_MS = 30_000L
        private const val SYSTEM_UI = "com.android.systemui"
    }

    private class Found(val text: String, val rect: Rect)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var pendingSince = 0L
    private var lastErrorAt = 0L
    private lateinit var windowManager: WindowManager
    private var overlay: AutoTranslationView? = null

    /** Colors of text already seen, so scrolling back does not need another screenshot. */
    private val styleCache = object : LinkedHashMap<String, TextStyle>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TextStyle>?) = size > 400
    }

    private val density get() = resources.displayMetrics.density

    // ---------------------------------------------------------------- service lifecycle

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WindowManager::class.java)
        updateTile()
        if (Prefs.autoMode(this)) schedule(0)
    }

    override fun onInterrupt() {
        clearOverlay()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        shutDown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutDown()
        super.onDestroy()
    }

    private fun shutDown() {
        if (instance === this) instance = null
        job?.cancel()
        clearOverlay()
        scope.cancel()
        updateTile()
    }

    private fun updateTile() {
        runCatching {
            TileService.requestListeningState(this, ComponentName(this, AutoTranslateTileService::class.java))
        }
    }

    private fun modeChanged() {
        if (Prefs.autoMode(this)) {
            schedule(0)
        } else {
            job?.cancel()
            clearOverlay()
        }
        updateTile()
    }

    // ---------------------------------------------------------------- events

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (!Prefs.autoMode(this)) return
        val pkg = event.packageName?.toString()
        if (pkg == packageName || pkg == SYSTEM_UI) return
        when (event.eventType) {
            // The text moved or a new page came: what is drawn no longer matches.
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                clearOverlay()
                schedule(DEBOUNCE_MS)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> schedule(DEBOUNCE_MS)
        }
    }

    private fun schedule(delayMs: Long) {
        val now = SystemClock.uptimeMillis()
        if (pendingSince == 0L) pendingSince = now
        val wait = if (now - pendingSince >= MAX_WAIT_MS) 0L else delayMs
        job?.cancel()
        job = scope.launch {
            delay(wait)
            pendingSince = 0L
            try {
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            }
        }
    }

    // ---------------------------------------------------------------- read, translate, show

    private suspend fun refresh() {
        if (!Prefs.autoMode(this)) return
        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString()
        if (root == null || pkg == packageName || pkg == SYSTEM_UI) {
            clearOverlay()
            return
        }

        val screen = screenRect()
        val code = Prefs.language(this).code
        val found = ArrayList<Found>()
        collect(root, found, code, screen, 0)
        @Suppress("DEPRECATION") root.recycle()
        if (found.isEmpty()) {
            clearOverlay()
            return
        }
        found.sortWith(compareBy({ it.rect.top }, { it.rect.left }))

        // Translate (cached sentences make a revisited screen instant).
        val translated = ArrayList<String>(found.size)
        for (f in found) translated += TranslationEngine.translateText(this, f.text)

        // Colors of the original text: from a screenshot taken with our overlay out of the way.
        val missing = found.indices.filter { styleKey(found[it]) !in styleCache }
        if (missing.isNotEmpty()) {
            val shot = screenshotWithoutOverlay()
            if (shot != null) {
                for (i in missing) styleCache[styleKey(found[i])] = TextColors.sample(shot, found[i].rect)
                shot.recycle()
            }
        }
        val fallback = fallbackStyle()

        val blocks = ArrayList<TranslatedBlock>()
        for (i in found.indices) {
            val f = found[i]
            val t = translated[i]
            if (t.isBlank() || t.trim() == f.text.trim()) continue
            val lines = estimateLines(f)
            blocks += TranslatedBlock(
                rect = f.rect,
                lineCount = lines,
                original = f.text,
                translated = t,
                style = styleCache[styleKey(f)] ?: fallback,
                // One line of text in a taller box (a button, a toolbar): do not fill the box.
                maxTextPx = if (lines == 1) (f.rect.height() * 0.4f).coerceIn(12 * density, 20 * density) else null,
            )
        }
        if (blocks.isEmpty()) clearOverlay() else showOverlay(blocks)
    }

    /** Collects visible, non-editable text of [code]'s writing system; a node with text is a leaf. */
    private fun collect(node: AccessibilityNodeInfo?, out: MutableList<Found>, code: String, screen: Rect, depth: Int) {
        if (node == null || depth > 60 || out.size >= MAX_TEXTS) return
        if (!node.isVisibleToUser) return

        val text = node.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) {
            if (!node.isPassword && !node.isEditable && Scripts.detect(text).code() == code && !looksTechnical(text)) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                // A big container that happens to carry text is not a label.
                val tooBig = rect.width().toLong() * rect.height() > screen.width().toLong() * screen.height() / 2
                if (!tooBig && rect.intersect(screen) && rect.width() >= 8 * density && rect.height() >= 8 * density) {
                    out += Found(text, rect)
                }
            }
            return
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collect(child, out, code, screen, depth + 1)
            @Suppress("DEPRECATION") child.recycle()
        }
    }

    private fun looksTechnical(text: String): Boolean =
        Patterns.WEB_URL.matcher(text).matches() || Patterns.EMAIL_ADDRESS.matcher(text).matches()

    /** How many lines of text fit the box: guessed from the amount of text and the box size. */
    private fun estimateLines(f: Found): Int {
        val byText = ceil(f.text.length * 7.8f * density / max(1, f.rect.width())).toInt()
        val byHeight = (f.rect.height() / (18 * density)).toInt()
        return byText.coerceAtMost(max(1, byHeight)).coerceAtLeast(1)
    }

    private fun styleKey(f: Found) = "${f.text}|${f.rect.width()}x${f.rect.height()}"

    private fun fallbackStyle(): TextStyle {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return if (night) TextStyle(0xFF121212.toInt(), 0xFF121212.toInt(), 0xFFE3E3E3.toInt(), false) else TextStyle.DEFAULT
    }

    private fun screenRect(): Rect {
        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            return Rect(0, 0, bounds.width(), bounds.height())
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        return Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
    }

    private fun reportError(e: Exception) {
        val now = SystemClock.uptimeMillis()
        if (now - lastErrorAt < ERROR_GAP_MS) return
        lastErrorAt = now
        Toast.makeText(applicationContext, "תרגום אוטומטי: ${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
    }

    // ---------------------------------------------------------------- screenshot (colors only)

    private suspend fun screenshotWithoutOverlay(): Bitmap? {
        if (Build.VERSION.SDK_INT < 30) return null
        overlay?.visibility = View.INVISIBLE
        try {
            delay(SCREENSHOT_SETTLE_MS)
            return takeShot()
        } finally {
            overlay?.visibility = View.VISIBLE
        }
    }

    private suspend fun takeShot(): Bitmap? = suspendCancellableCoroutine { cont ->
        if (Build.VERSION.SDK_INT < 30) {
            cont.resume(null)
            return@suspendCancellableCoroutine
        }
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(screenshot: ScreenshotResult) {
                val buffer = screenshot.hardwareBuffer
                val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                val soft = hardware?.copy(Bitmap.Config.ARGB_8888, false) // pixels must be readable
                hardware?.recycle()
                buffer.close()
                cont.resume(soft)
            }

            override fun onFailure(errorCode: Int) {
                cont.resume(null) // e.g. asked again too soon: the fallback colors are used this round
            }
        })
    }

    // ---------------------------------------------------------------- overlay window

    private fun showOverlay(blocks: List<TranslatedBlock>) {
        val old = overlay
        val view = AutoTranslationView(this, blocks)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or // every touch reaches the app below
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            if (Build.VERSION.SDK_INT >= 30) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        windowManager.addView(view, params)
        overlay = view
        // The new one is up before the old one goes, so nothing blinks.
        old?.let { runCatching { windowManager.removeView(it) } }
    }

    private fun clearOverlay() {
        overlay?.let { runCatching { windowManager.removeView(it) } }
        overlay = null
    }
}
