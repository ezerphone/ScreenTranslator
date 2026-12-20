package com.screentranslate.he

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * Translates the text of whatever app is open, by itself ("automatic mode"), and also reads the
 * screen for the floating button's one-off translation ([translateNow]).
 *
 * It reads the text of the screen from the app's own views (Android's accessibility tree), so it
 * works on interface text only: images and video have no text in that tree and are left alone.
 * The translation is drawn over the original text in a window that lets every touch through.
 * Needs the user to turn the service on in Android's accessibility settings once.
 *
 * What keeps the picture honest while the screen moves:
 *  - Scrolling removes the translations at once, and nothing is drawn until the scrolling stops.
 *  - Before anything is drawn, the screen is read again: if any text moved meanwhile, the result
 *    is thrown away and the reading starts over.
 *  - While translations are shown, the screen is checked every fraction of a second; the moment
 *    any translated text is not where it was, they are removed.
 *  - Text already translated before (scrolling back, the next row of a list) is shown at once,
 *    without waiting for the new text to finish translating.
 */
class AutoTranslateService : AccessibilityService() {

    /** What [translateNow] found: the translations, and whether the screen had any text at all. */
    class ScreenRead(val blocks: List<TranslatedBlock>, val sawText: Boolean)

    companion object {
        @Volatile
        var instance: AutoTranslateService? = null
            private set

        val isConnected get() = instance != null

        /** Called when the setting is switched, from the main screen or the tile. */
        fun onModeChanged() {
            instance?.modeChanged()
        }

        /**
         * The floating button's translation of the whole screen, read from the app's views.
         * Null when the service is off or the screen cannot be read (then the caller uses OCR).
         */
        suspend fun translateNow(): ScreenRead? = instance?.translateNowInternal()

        private const val DEBOUNCE_MS = 120L // wait for events to calm down
        private const val SCROLL_SETTLE_MS = 160L // ...and longer after scrolling, which comes in bursts
        private const val MAX_WAIT_MS = 1200L // never wait longer than this on a busy screen
        private const val WATCHDOG_MS = 250L // how often shown translations are checked against the screen
        private const val SCREENSHOT_SETTLE_MS = 70L
        private const val MAX_TEXTS = 120
        private const val ERROR_GAP_MS = 30_000L
        private const val SYSTEM_UI = "com.android.systemui"
        private const val HOME_CACHE_MS = 30_000L
    }

    /** A text on screen: its view's box, and the part of it that is not cut off. */
    private class Found(val text: String, val rect: Rect, val clip: Rect)

    private class Reading(val found: List<Found>, val sawText: Boolean)

    private sealed class Outcome {
        object Unreadable : Outcome()
        object Stale : Outcome()
        class Done(val blocks: List<TranslatedBlock>, val found: List<Found>, val sawText: Boolean) : Outcome()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var watchdog: Job? = null
    private var pendingSince = 0L
    private var lastScrollAt = 0L
    private var lastErrorAt = 0L
    private lateinit var windowManager: WindowManager
    private var overlay: AutoTranslationView? = null

    private var homePackages: Set<String> = emptySet()
    private var homeCheckedAt = 0L

    /** Colors and letter positions of text already seen, so scrolling back needs no new screenshot. */
    private val styleCache = object : LinkedHashMap<String, TextStyle>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TextStyle>?) = size > 600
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

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        styleCache.clear() // light/dark or a new screen size: the colors seen before may be wrong
        clearOverlay()
        if (Prefs.autoMode(this)) schedule(DEBOUNCE_MS)
    }

    override fun onUnbind(intent: Intent?): Boolean {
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
        val pkg = event.packageName?.toString()
        if (pkg == null) return
        if (!Prefs.autoMode(this) || isExcluded(pkg, automatic = true)) {
            // Left for the home screen, the system's screens or an app that is switched off:
            // whatever is still drawn belongs to the screen we just left, so take it down at once.
            if (pkg != packageName && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                job?.cancel()
                watchdog?.cancel()
                clearOverlay()
            }
            return
        }
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                // The text is moving: what is drawn no longer matches, and nothing new until it stops.
                lastScrollAt = SystemClock.uptimeMillis()
                clearOverlay()
                schedule(SCROLL_SETTLE_MS)
            }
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
            // Scrolling comes in bursts: wait until it has really stopped.
            val sinceScroll = SystemClock.uptimeMillis() - lastScrollAt
            if (sinceScroll < SCROLL_SETTLE_MS) delay(SCROLL_SETTLE_MS - sinceScroll)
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

    private suspend fun refresh() {
        if (!Prefs.autoMode(this)) return
        when (val outcome = translateScreen(progressive = true)) {
            Outcome.Unreadable -> clearOverlay()
            Outcome.Stale -> schedule(DEBOUNCE_MS) // the screen moved while translating: start over
            is Outcome.Done -> if (outcome.blocks.isEmpty()) clearOverlay() else showOverlay(outcome.blocks, outcome.found)
        }
    }

    // ---------------------------------------------------------------- the floating button

    private suspend fun translateNowInternal(): ScreenRead? {
        repeat(3) {
            when (val outcome = translateScreen(progressive = false)) {
                Outcome.Unreadable -> return null
                Outcome.Stale -> delay(150) // the screen was still moving
                is Outcome.Done -> return ScreenRead(outcome.blocks, outcome.sawText)
            }
        }
        return null
    }

    // ---------------------------------------------------------------- read, translate, style

    /**
     * Reads the screen and translates it. Several things run at the same time: the translation of
     * texts not seen before (on the translation thread), a screenshot for the colors of texts not
     * seen before, and, meanwhile, what was already translated is shown ([progressive]).
     */
    private suspend fun translateScreen(progressive: Boolean): Outcome = coroutineScope {
        val reading = readScreen(automatic = progressive) ?: return@coroutineScope Outcome.Unreadable
        val found = reading.found
        if (found.isEmpty()) return@coroutineScope Outcome.Done(emptyList(), found, reading.sawText)

        val translations = arrayOfNulls<String>(found.size)
        for (i in found.indices) translations[i] = TranslationEngine.cachedTranslation(this@AutoTranslateService, found[i].text)
        val pending = found.indices.filter { translations[it] == null }
        val missingStyle = found.indices.filter { styleKey(found[it]) !in styleCache }

        val shot = if (missingStyle.isNotEmpty()) async { screenshotWithoutOverlay() } else null
        val translating = async {
            for (i in pending) translations[i] = TranslationEngine.translateText(this@AutoTranslateService, found[i].text)
        }

        val bitmap = shot?.await()
        if (bitmap != null) {
            // Measuring letters is pixel work: off the main thread.
            val styles = withContext(Dispatchers.Default) {
                missingStyle.map { styleKey(found[it]) to TextColors.sample(bitmap, found[it].rect, boxIsView = true) }
            }
            bitmap.recycle()
            for ((key, style) in styles) styleCache[key] = style
        }

        if (progressive && pending.isNotEmpty()) {
            val early = blocksFor(found, translations)
            if (early.isNotEmpty() && verify(found, progressive)) showOverlay(early, found)
        }

        translating.await()
        val blocks = blocksFor(found, translations)
        // The last look before drawing: anything moved while translating, and it is all out of date.
        if (!verify(found, progressive)) return@coroutineScope Outcome.Stale
        Outcome.Done(blocks, found, reading.sawText)
    }

    private fun blocksFor(found: List<Found>, translations: Array<String?>): List<TranslatedBlock> {
        val fallback = fallbackStyle()
        val blocks = ArrayList<TranslatedBlock>()
        for (i in found.indices) {
            val f = found[i]
            val t = translations[i] ?: continue
            if (t.isBlank() || t.trim() == f.text.trim()) continue
            val style = styleCache[styleKey(f)] ?: fallback
            val lines = estimateLines(f)
            blocks += TranslatedBlock(
                rect = f.rect,
                lineCount = lines,
                original = f.text,
                translated = t,
                style = style,
                // Without a measurement of the letters (no screenshot, Android 10): one line of text
                // in a taller box (a button, a toolbar) must not fill the box.
                maxTextPx = if (style.ink == null && lines == 1) {
                    (f.rect.height() * 0.4f).coerceIn(12 * density, 20 * density)
                } else {
                    null
                },
                clip = f.clip,
            )
        }
        return blocks
    }

    // ---------------------------------------------------------------- reading the screen

    /**
     * The system's own screens and the home screen are never translated. In automatic mode the
     * apps the user switched off are left alone too; the floating button translates any app.
     */
    private fun isExcluded(pkg: String, automatic: Boolean): Boolean =
        pkg == packageName || pkg == SYSTEM_UI || pkg in homePackages() ||
            (automatic && !Prefs.isAppEnabled(this, pkg))

    /** The home screen apps: the launcher is the phone's own screen, not an app to translate. */
    private fun homePackages(): Set<String> {
        val now = SystemClock.uptimeMillis()
        if (homeCheckedAt == 0L || now - homeCheckedAt > HOME_CACHE_MS) {
            homeCheckedAt = now
            homePackages = runCatching {
                val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                packageManager.queryIntentActivities(home, PackageManager.MATCH_DEFAULT_ONLY)
                    .map { it.activityInfo.packageName }.toSet()
            }.getOrDefault(emptySet())
        }
        return homePackages
    }

    private class ReadState {
        var sawText = false
    }

    /** The visible texts of the open app, or null when there is nothing readable (our own windows, the system's). */
    private fun readScreen(automatic: Boolean): Reading? {
        val root = rootInActiveWindow ?: return null
        try {
            val pkg = root.packageName?.toString()
            if (pkg == null || isExcluded(pkg, automatic)) return null
            val screen = screenRect()
            val found = ArrayList<Found>()
            val state = ReadState()
            collect(root, found, Prefs.language(this).code, screen, Rect(screen), 0, state)
            found.sortWith(compareBy({ it.rect.top }, { it.rect.left }))
            return Reading(found, state.sawText)
        } finally {
            @Suppress("DEPRECATION") root.recycle()
        }
    }

    /**
     * Collects visible, non-editable text of [code]'s writing system; a node with text is a leaf.
     * [parentClip] is what the node's parents leave visible, so a row half scrolled out of its list
     * is known to be half hidden.
     */
    private fun collect(
        node: AccessibilityNodeInfo?,
        out: MutableList<Found>,
        code: String,
        screen: Rect,
        parentClip: Rect,
        depth: Int,
        state: ReadState,
    ) {
        if (node == null || depth > 60 || out.size >= MAX_TEXTS) return
        if (!node.isVisibleToUser) return
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val clip = Rect(parentClip)
        if (!clip.intersect(bounds)) return

        val text = node.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) {
            state.sawText = true
            if (!node.isPassword && !node.isEditable && Scripts.detect(text).code() == code && !looksTechnical(text)) {
                val area = bounds.width().toLong() * bounds.height()
                val visible = clip.width().toLong() * clip.height()
                val rect = Rect(bounds)
                // A big container that carries text is not a label; a row mostly cut off is left alone.
                val tooBig = area > screen.width().toLong() * screen.height() / 2
                if (!tooBig && visible * 10 >= area * 6 && rect.intersect(screen) &&
                    rect.width() >= 8 * density && rect.height() >= 8 * density
                ) {
                    out += Found(text, rect, clip)
                }
            }
            return
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collect(child, out, code, screen, clip, depth + 1, state)
            @Suppress("DEPRECATION") child.recycle()
        }
    }

    private fun looksTechnical(text: String): Boolean =
        Patterns.WEB_URL.matcher(text).matches() || Patterns.EMAIL_ADDRESS.matcher(text).matches()

    /** How many lines of text fit the box: a guess from the amount of text and the box size. */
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

    // ---------------------------------------------------------------- is the picture still true?

    /** The screen is read again, and every text in [found] is where it was. */
    private fun verify(found: List<Found>, automatic: Boolean): Boolean {
        val now = readScreen(automatic)?.found ?: return false
        return sameLayout(found, now)
    }

    private fun sameLayout(expected: List<Found>, now: List<Found>): Boolean {
        val byText = HashMap<String, MutableList<Rect>>()
        for (n in now) byText.getOrPut(n.text) { ArrayList() } += n.rect
        val tolerance = max(2, (1.5f * density).toInt())
        return expected.all { e ->
            byText[e.text]?.any {
                abs(it.left - e.rect.left) <= tolerance && abs(it.top - e.rect.top) <= tolerance &&
                    abs(it.right - e.rect.right) <= tolerance && abs(it.bottom - e.rect.bottom) <= tolerance
            } == true
        }
    }

    /** While translations are shown: the moment the screen no longer matches them, they go. */
    private fun startWatchdog(expected: List<Found>) {
        watchdog?.cancel()
        watchdog = scope.launch {
            while (true) {
                delay(WATCHDOG_MS)
                val now = readScreen(automatic = true)?.found
                if (now == null || !sameLayout(expected, now)) {
                    clearOverlay()
                    schedule(DEBOUNCE_MS)
                    return@launch
                }
            }
        }
    }

    private fun reportError(e: Exception) {
        val now = SystemClock.uptimeMillis()
        if (now - lastErrorAt < ERROR_GAP_MS) return
        lastErrorAt = now
        Toast.makeText(applicationContext, "תרגום אוטומטי: ${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
    }

    // ---------------------------------------------------------------- screenshot (colors and letters only)

    private suspend fun screenshotWithoutOverlay(): Bitmap? {
        if (Build.VERSION.SDK_INT < 30) return null
        val shown = overlay
        shown?.visibility = View.INVISIBLE
        try {
            if (shown != null) delay(SCREENSHOT_SETTLE_MS) // our own windows must be gone from the picture
            return takeShot()
        } finally {
            shown?.visibility = View.VISIBLE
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

    private fun showOverlay(blocks: List<TranslatedBlock>, found: List<Found>) {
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
        startWatchdog(found)
    }

    private fun clearOverlay() {
        watchdog?.cancel()
        watchdog = null
        overlay?.let { runCatching { windowManager.removeView(it) } }
        overlay = null
    }
}
