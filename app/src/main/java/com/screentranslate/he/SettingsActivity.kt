package com.screentranslate.he

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat

/**
 * Settings: automatic translation on or off (with the state of the accessibility service it needs),
 * which apps it works in, and help.
 */
class SettingsActivity : ComponentActivity() {

    private lateinit var autoSwitch: Switch
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var appsRow: View
    private lateinit var appsSummary: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        findViewById<TextView>(R.id.appBarTitle).text = "הגדרות"
        findViewById<View>(R.id.backButton).setOnClickListener { finish() }

        autoSwitch = findViewById(R.id.autoSwitch)
        statusDot = findViewById(R.id.statusDot)
        statusText = findViewById(R.id.statusText)
        appsRow = findViewById(R.id.appsRow)
        appsSummary = findViewById(R.id.appsSummary)

        autoSwitch.setOnClickListener { onAutoSwitch(autoSwitch.isChecked) }
        appsRow.setOnClickListener { startActivity(Intent(this, AppPickerActivity::class.java)) }
        findViewById<View>(R.id.helpRow).setOnClickListener { startActivity(Intent(this, HelpActivity::class.java)) }
        Linkify.addLinks(findViewById<TextView>(R.id.creditText), Linkify.EMAIL_ADDRESSES)
        findViewById<TextView>(R.id.versionText).text = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull().orEmpty()
    }

    override fun onResume() {
        super.onResume()
        refresh() // the service is turned on in Android's settings, so this runs again on return
    }

    private fun refresh() {
        val connected = AutoTranslateService.isConnected
        val on = connected && Prefs.autoMode(this)
        autoSwitch.isChecked = on

        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (connected) 0xFF1E8E3E.toInt() else ContextCompat.getColor(this@SettingsActivity, R.color.hint))
        }
        val link = "הגדרות נגישות"
        val text = SpannableString("שירות הנגישות: ${if (connected) "פועל" else "כבוי"} · $link")
        val start = text.length - link.length
        text.setSpan(object : ClickableSpan() {
            override fun onClick(widget: View) = openAccessibilitySettings()
        }, start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(
            ForegroundColorSpan(ContextCompat.getColor(this, R.color.accent)),
            start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        statusText.text = text
        statusText.movementMethod = LinkMovementMethod.getInstance()
        statusText.highlightColor = Color.TRANSPARENT

        // Which apps only matters while automatic translation is on.
        appsRow.isEnabled = on
        appsRow.alpha = if (on) 1f else 0.45f
        appsSummary.text = if (on) Prefs.appSummary(this) else "לא פעיל כל עוד התרגום האוטומטי כבוי"
    }

    private fun openAccessibilitySettings() = startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))

    private fun onAutoSwitch(want: Boolean) {
        if (!want) {
            Prefs.setAutoMode(this, false)
            refresh()
            return
        }
        if (AutoTranslateService.isConnected) {
            Prefs.setAutoMode(this, true)
            refresh()
            return
        }
        autoSwitch.isChecked = false
        AlertDialog.Builder(this)
            .setTitle("הפעלת שירות הנגישות")
            .setMessage(
                "כדי לתרגם את הטקסט שבאפליקציות, \"תרגום\" צריך לקרוא את הטקסט שעל המסך. אנדרואיד דורש לשם כך להפעיל שירות נגישות, פעם אחת:\n\n" +
                    "1. לחץ \"פתח הגדרות\" ובחר \"תרגום\" (בהתקנות או בשירותים מותקנים).\n" +
                    "2. הפעל אותו ואשר.\n\n" +
                    "הטקסט מתורגם במכשיר. תמונות וסרטונים לא נקראים.\n\n" +
                    "אם האפשרות אפורה: הגדרות ← אפליקציות ← תרגום ← ⋮ ← \"אפשר הגדרות מוגבלות\", וחזור."
            )
            .setPositiveButton("פתח הגדרות") { _, _ ->
                Prefs.setAutoMode(this, true) // starts by itself as soon as the service is on
                openAccessibilitySettings()
            }
            .setNegativeButton("ביטול", null)
            .show()
    }
}
