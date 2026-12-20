package com.screentranslate.he

import android.content.Context

/** Writing system of a text: decides the OCR joiner and is the fallback when detection is unsure. */
enum class SourceLang { ENGLISH, CHINESE, ARABIC, HEBREW, OTHER, NONE }

/** Which text recognizer reads screens and photos. */
enum class OcrMode {
    /** ML Kit Chinese model: reads Chinese and Latin (English) text. */
    LATIN_CHINESE,

    /** Tesseract: reads Arabic. */
    ARABIC,
}

/**
 * The source language, chosen once on the home screen and used everywhere: the screen button,
 * area and live translation, the camera, pictures and typed or shared text.
 */
enum class Language(val code: String, val label: String, val ocr: OcrMode) {
    ENGLISH("en", "אנגלית", OcrMode.LATIN_CHINESE),
    CHINESE("zh", "סינית", OcrMode.LATIN_CHINESE),
    ARABIC("ar", "ערבית", OcrMode.ARABIC),
}

/** The language code for a writing system ("en", "zh", "ar", "he"), or null when unclear. */
fun SourceLang.code(): String? = when (this) {
    SourceLang.ENGLISH -> "en"
    SourceLang.CHINESE -> "zh"
    SourceLang.ARABIC -> "ar"
    SourceLang.HEBREW -> "he"
    SourceLang.OTHER, SourceLang.NONE -> null
}

object Scripts {
    /** The language of [text], decided by which writing system most of its letters use. */
    fun detect(text: CharSequence): SourceLang {
        var han = 0
        var arabic = 0
        var hebrew = 0
        var latin = 0
        var other = 0
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            i += Character.charCount(cp)
            if (!Character.isLetter(cp)) continue
            when (Character.UnicodeScript.of(cp)) {
                Character.UnicodeScript.HAN -> han++
                Character.UnicodeScript.ARABIC -> arabic++
                Character.UnicodeScript.HEBREW -> hebrew++
                Character.UnicodeScript.LATIN -> latin++
                else -> other++
            }
        }
        // A Chinese character carries about as much as a short English word.
        val scores = listOf(
            SourceLang.CHINESE to han * 3,
            SourceLang.ARABIC to arabic,
            SourceLang.HEBREW to hebrew,
            SourceLang.ENGLISH to latin,
            SourceLang.OTHER to other,
        )
        val best = scores.maxByOrNull { it.second } ?: return SourceLang.NONE
        return if (best.second < 2) SourceLang.NONE else best.first
    }

    fun isMostlyChinese(text: CharSequence) = detect(text) == SourceLang.CHINESE
}

object Prefs {
    private const val FILE = "settings"
    private const val KEY_LANGUAGE = "source_language"
    private const val KEY_OLD_OCR = "ocr_mode" // before v6: LATIN_CHINESE or ARABIC
    private const val KEY_AUTO = "auto_translate"

    fun language(context: Context): Language {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_LANGUAGE, null)
        Language.entries.firstOrNull { it.name == saved }?.let { return it }
        return if (prefs.getString(KEY_OLD_OCR, null) == "ARABIC") Language.ARABIC else Language.ENGLISH
    }

    fun setLanguage(context: Context, language: Language) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_LANGUAGE, language.name).apply()
    }

    /** Automatic mode: the text of every app screen is translated by itself ([AutoTranslateService]). */
    fun autoMode(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_AUTO, false)

    fun setAutoMode(context: Context, on: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTO, on).apply()
        AutoTranslateService.onModeChanged()
    }

    // ------------------------------------------------------------ which apps automatic mode translates

    private const val KEY_APP_MODE = "auto_app_mode"
    private const val KEY_APPS_OFF = "auto_apps_off" // mode ALL_EXCEPT: the apps that are switched off
    private const val KEY_APPS_ON = "auto_apps_on" // mode ONLY: the apps that are switched on

    private fun prefs(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun appMode(context: Context): AppMode =
        if (prefs(context).getString(KEY_APP_MODE, null) == AppMode.ONLY.name) AppMode.ONLY else AppMode.ALL_EXCEPT

    private fun packages(context: Context, key: String): Set<String> =
        prefs(context).getStringSet(key, null) ?: emptySet()

    /** Whether automatic mode translates [pkg]. New apps follow the mode: on in ALL_EXCEPT, off in ONLY. */
    fun isAppEnabled(context: Context, pkg: String): Boolean = when (appMode(context)) {
        AppMode.ALL_EXCEPT -> pkg !in packages(context, KEY_APPS_OFF)
        AppMode.ONLY -> pkg in packages(context, KEY_APPS_ON)
    }

    fun setAppEnabled(context: Context, pkg: String, enabled: Boolean) {
        val key = if (appMode(context) == AppMode.ALL_EXCEPT) KEY_APPS_OFF else KEY_APPS_ON
        // What is listed is "on" in ONLY and "off" in ALL_EXCEPT.
        val listed = if (key == KEY_APPS_ON) enabled else !enabled
        val set = HashSet(packages(context, key)) // the stored set must not be modified in place
        if (listed) set.add(pkg) else set.remove(pkg)
        prefs(context).edit().putStringSet(key, set).apply()
        AutoTranslateService.onModeChanged()
    }

    /**
     * Switches the mode without changing what any of [allPackages] does right now: the apps that
     * are on stay on and the ones that are off stay off; only apps installed later differ.
     */
    fun setAppMode(context: Context, mode: AppMode, allPackages: Collection<String>) {
        if (mode == appMode(context)) return
        val edit = prefs(context).edit().putString(KEY_APP_MODE, mode.name)
        when (mode) {
            AppMode.ONLY -> edit.putStringSet(KEY_APPS_ON, allPackages.filter { isAppEnabled(context, it) }.toSet())
            AppMode.ALL_EXCEPT -> edit.putStringSet(KEY_APPS_OFF, allPackages.filterNot { isAppEnabled(context, it) }.toSet())
        }
        edit.apply()
        AutoTranslateService.onModeChanged()
    }

    /** One line for the settings screen: which apps are translated. */
    fun appSummary(context: Context): String {
        val pm = context.packageManager
        fun installed(pkg: String) = try {
            pm.getApplicationInfo(pkg, 0)
            true
        } catch (e: Exception) {
            false
        }
        return when (appMode(context)) {
            AppMode.ALL_EXCEPT -> {
                val off = packages(context, KEY_APPS_OFF).count { installed(it) }
                if (off == 0) "כל האפליקציות · בחירה לפי אפליקציה" else "כל האפליקציות חוץ מ-$off · בחירה לפי אפליקציה"
            }
            AppMode.ONLY -> {
                val on = packages(context, KEY_APPS_ON).count { installed(it) }
                if (on == 0) "אף אפליקציה עוד לא נבחרה" else "רק $on אפליקציות · בחירה לפי אפליקציה"
            }
        }
    }
}

/** How the list of apps is read: everything unless switched off, or nothing unless switched on. */
enum class AppMode { ALL_EXCEPT, ONLY }
