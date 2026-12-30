package com.screentranslate.he

import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity

/** How to use the app (it used to be a dialog behind the question-mark button). */
class HelpActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_help)
        findViewById<TextView>(R.id.appBarTitle).text = "עזרה"
        findViewById<View>(R.id.backButton).setOnClickListener { finish() }

        val points = listOf(
            "שפת המקור נבחרת בכפתור השפה וקובעת בכל מקום.",
            "תרגום מסך: באישור של אנדרואיד בחר \"כל המסך\".",
            "כפתור צף: הקשה – כל המסך · לחיצה ארוכה – אזור, חי, כיבוי.",
            "תרגום אוטומטי: הגדרות ← תרגום אוטומטי. מתרגם מעצמו את הטקסט של האפליקציות שבחרת, בלי תמונות וסרטונים.",
            "בכל אפליקציה: בסימון או בשיתוף טקסט אפשר לבחור ← \"תרגם לעברית\".",
            "גם בשיתוף תמונה (מהגלריה, מצילום מסך) אפשר לבחור ← \"תרגם לעברית\".",
        )
        findViewById<TextView>(R.id.helpBody).text = points.joinToString("\n\n") { "• $it" }
    }
}
