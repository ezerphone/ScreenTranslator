package com.screentranslate.he

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Collator
import java.util.Locale

/**
 * Which apps automatic translation works in. Every app that has an icon on the home screen is
 * listed, with its real icon; the system's own screens and the home screen are never translated and
 * are not listed. System apps are hidden until asked for.
 */
class AppPickerActivity : ComponentActivity() {

    private class AppItem(val pkg: String, val label: String, val icon: Drawable, val system: Boolean)

    private var all: List<AppItem> = emptyList()
    private var shown: List<AppItem> = emptyList()
    private var loaded = false
    private var query = ""
    private var showSystem = false

    private lateinit var segAll: TextView
    private lateinit var segOnly: TextView
    private lateinit var listStatus: TextView
    private lateinit var list: ListView
    private val adapter = Adapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_apps)
        findViewById<TextView>(R.id.appBarTitle).text = "באילו אפליקציות לתרגם"
        findViewById<View>(R.id.backButton).setOnClickListener { finish() }

        segAll = findViewById(R.id.segAll)
        segOnly = findViewById(R.id.segOnly)
        listStatus = findViewById(R.id.listStatus)
        list = findViewById(R.id.appList)
        list.adapter = adapter

        segAll.setOnClickListener { chooseMode(AppMode.ALL_EXCEPT) }
        segOnly.setOnClickListener { chooseMode(AppMode.ONLY) }
        refreshSegments()

        findViewById<android.widget.EditText>(R.id.search).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim().orEmpty()
                applyFilter()
            }
        })
        findViewById<Switch>(R.id.systemSwitch).setOnCheckedChangeListener { _, checked ->
            showSystem = checked
            applyFilter()
        }

        lifecycleScope.launch {
            all = withContext(Dispatchers.Default) { queryApps() }
            loaded = true
            applyFilter()
        }
    }

    @Suppress("DEPRECATION")
    private fun queryApps(): List<AppItem> {
        val pm = packageManager
        val homes = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0
        ).map { it.activityInfo.packageName }.toSet()
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val collator = Collator.getInstance(Locale("he"))
        return pm.queryIntentActivities(launcher, 0).mapNotNull { resolved ->
            val info = resolved.activityInfo.applicationInfo
            if (info.packageName == packageName || info.packageName in homes) return@mapNotNull null
            // A system app the user can update (Chrome, Gmail, YouTube) is an ordinary app to them.
            val system = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            AppItem(info.packageName, info.loadLabel(pm).toString(), info.loadIcon(pm), system)
        }.distinctBy { it.pkg }.sortedWith { a, b -> collator.compare(a.label, b.label) }
    }

    private fun applyFilter() {
        shown = all.filter { (showSystem || !it.system) && (query.isEmpty() || it.label.contains(query, ignoreCase = true)) }
        adapter.notifyDataSetChanged()
        listStatus.visibility = if (!loaded || shown.isEmpty()) View.VISIBLE else View.GONE
        listStatus.text = when {
            !loaded -> "טוען אפליקציות…"
            else -> "לא נמצאו אפליקציות"
        }
    }

    private fun chooseMode(mode: AppMode) {
        if (!loaded) return // the switch of the mode needs the whole list
        Prefs.setAppMode(this, mode, all.map { it.pkg })
        refreshSegments()
        adapter.notifyDataSetChanged()
    }

    private fun refreshSegments() {
        val only = Prefs.appMode(this) == AppMode.ONLY
        segAll.setBackgroundResource(if (only) 0 else R.drawable.bg_segment_selected)
        segOnly.setBackgroundResource(if (only) R.drawable.bg_segment_selected else 0)
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: LayoutInflater.from(this@AppPickerActivity).inflate(R.layout.item_app, parent, false)
            val item = shown[position]
            row.findViewById<ImageView>(R.id.appIcon).setImageDrawable(item.icon)
            row.findViewById<TextView>(R.id.appName).text = item.label
            val toggle = row.findViewById<Switch>(R.id.appSwitch)
            toggle.setOnCheckedChangeListener(null) // a recycled row must not report the old app's change
            toggle.isChecked = Prefs.isAppEnabled(this@AppPickerActivity, item.pkg)
            toggle.setOnCheckedChangeListener { _, checked -> Prefs.setAppEnabled(this@AppPickerActivity, item.pkg, checked) }
            row.setOnClickListener { toggle.toggle() }
            return row
        }
    }
}
