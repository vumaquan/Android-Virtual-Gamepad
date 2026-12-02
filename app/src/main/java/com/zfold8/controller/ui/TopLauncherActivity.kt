package com.zfold8.controller.ui

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Ultra-lightweight Top-Half Landscape Game & App Launcher for Z Fold 8 Split-Screen.
 *
 * Why this exists:
 *  - Samsung One UI Home cannot stay inside a Split-Screen pane (opening Home exits Split-Screen).
 *  - TopLauncherActivity IS a resizable Activity that lives INSIDE the TOP 50% Split-Screen window,
 *    giving a full-fit landscape app/game launcher.
 *  - Tapping any game (Eden, PPSSPP, NetherSX2, RetroArch, Android games...) launches it DIRECTLY
 *    inside this exact TOP 50% window so the game fits 100% unclipped above the controller!
 *  - Built with pure native Views (no Compose) so memory & idle CPU overhead while gaming is near zero.
 */
class TopLauncherActivity : ComponentActivity() {

    private data class AppEntry(
        val label: String,
        val packageName: String,
        val isGameOrEmulator: Boolean,
        val icon: Drawable
    )

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val allApps = mutableListOf<AppEntry>()
    private val displayedApps = mutableListOf<AppEntry>()
    private var showGamesOnly = true
    private var searchQuery = ""

    private lateinit var gridAdapter: AppGridAdapter
    private lateinit var btnGames: TextView
    private lateinit var btnAll: TextView
    private lateinit var emptyLabel: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = 0xFF0A0C12.toInt()
        window.navigationBarColor = 0xFF0A0C12.toInt()

        setContentView(buildRootView())
        loadInstalledAppsAsync()
    }

    override fun onDestroy() {
        bgExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun buildRootView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0A0C12.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(6))
        }

        // Compact landscape top bar (Filter Tabs + Search)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        btnGames = makeTabChip("Game & Giả lập", active = true) {
            showGamesOnly = true
            updateTabVisuals()
            applyFilter()
        }
        btnAll = makeTabChip("Tất cả App", active = false) {
            showGamesOnly = false
            updateTabVisuals()
            applyFilter()
        }

        val searchBox = EditText(this).apply {
            hint = "Tìm game / ứng dụng..."
            setHintTextColor(0xFF64748B.toInt())
            setTextColor(Color.WHITE)
            textSize = 13f
            isSingleLine = true
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(0xFF141824.toInt())
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), 0xFF252D40.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                marginStart = dp(10)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString()?.trim().orEmpty()
                    applyFilter()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }

        topBar.addView(btnGames)
        topBar.addView(btnAll)
        topBar.addView(searchBox)
        root.addView(topBar)

        emptyLabel = TextView(this).apply {
            text = "Đang tải danh sách ứng dụng..."
            setTextColor(0xFF94A3B8.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, dp(24))
        }
        root.addView(emptyLabel)

        gridAdapter = AppGridAdapter()
        val grid = GridView(this).apply {
            numColumns = 5
            horizontalSpacing = dp(8)
            verticalSpacing = dp(10)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            isVerticalScrollBarEnabled = false
            adapter = gridAdapter
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setOnItemClickListener { _, _, position, _ ->
                val item = displayedApps.getOrNull(position) ?: return@setOnItemClickListener
                launchInTopSplit(item.packageName)
            }
        }
        root.addView(grid)

        return root
    }

    private fun makeTabChip(label: String, active: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(7), dp(12), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            styleTabChip(this, active)
            setOnClickListener { onClick() }
        }
    }

    private fun styleTabChip(tv: TextView, active: Boolean) {
        tv.setTextColor(if (active) 0xFF041016.toInt() else 0xFFCBD5E1.toInt())
        tv.background = GradientDrawable().apply {
            setColor(if (active) 0xFF00E5FF.toInt() else 0xFF161B29.toInt())
            cornerRadius = dp(16).toFloat()
            if (!active) setStroke(dp(1), 0xFF283248.toInt())
        }
    }

    private fun updateTabVisuals() {
        styleTabChip(btnGames, showGamesOnly)
        styleTabChip(btnAll, !showGamesOnly)
    }

    private fun loadInstalledAppsAsync() {
        bgExecutor.execute {
            val pm = packageManager
            val queryIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val resolveList = pm.queryIntentActivities(queryIntent, 0)
            val loaded = resolveList
                .filter { it.activityInfo.packageName != packageName }
                .distinctBy { it.activityInfo.packageName }
                .mapNotNull { info ->
                    runCatching {
                        val pkg = info.activityInfo.packageName
                        val appInfo = info.activityInfo.applicationInfo
                        val label = info.loadLabel(pm).toString()
                        val icon = info.loadIcon(pm)
                        AppEntry(
                            label = label,
                            packageName = pkg,
                            isGameOrEmulator = detectGameOrEmulator(appInfo, pkg, label),
                            icon = icon
                        )
                    }.getOrNull()
                }
                .sortedWith(compareByDescending<AppEntry> { it.isGameOrEmulator }.thenBy { it.label.lowercase(Locale.getDefault()) })

            runOnUiThread {
                allApps.clear()
                allApps.addAll(loaded)
                // If user has no detected games yet, default automatically to All Apps
                if (allApps.none { it.isGameOrEmulator }) {
                    showGamesOnly = false
                    updateTabVisuals()
                }
                applyFilter()
            }
        }
    }

    private fun detectGameOrEmulator(appInfo: ApplicationInfo, pkg: String, label: String): Boolean {
        if (appInfo.category == ApplicationInfo.CATEGORY_GAME) return true
        val lowerPkg = pkg.lowercase(Locale.ROOT)
        val lowerName = label.lowercase(Locale.ROOT)
        return KNOWN_EMULATOR_KEYWORDS.any { kw -> lowerPkg.contains(kw) || lowerName.contains(kw) }
    }

    private fun applyFilter() {
        val q = searchQuery.lowercase(Locale.getDefault())
        displayedApps.clear()
        for (app in allApps) {
            if (showGamesOnly && !app.isGameOrEmulator) continue
            if (q.isNotEmpty() && !app.label.lowercase(Locale.getDefault()).contains(q)) continue
            displayedApps.add(app)
        }
        emptyLabel.visibility = if (displayedApps.isEmpty()) View.VISIBLE else View.GONE
        if (displayedApps.isEmpty()) {
            emptyLabel.text = if (showGamesOnly) {
                "Không tìm thấy game. Chạm \"Tất cả App\" để mở bất kỳ ứng dụng nào."
            } else {
                "Không tìm thấy ứng dụng phù hợp."
            }
        }
        gridAdapter.notifyDataSetChanged()
    }

    private fun launchInTopSplit(targetPackage: String) {
        val launchIntent = packageManager.getLaunchIntentForPackage(targetPackage)
        if (launchIntent == null) {
            Toast.makeText(this, "Không thể mở ứng dụng này", Toast.LENGTH_SHORT).show()
            return
        }
        // Clear NEW_TASK when possible so Android opens the game directly inside THIS top split-screen window!
        launchIntent.flags = launchIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK.inv()
        runCatching {
            startActivity(launchIntent)
        }.onFailure {
            // Fallback for singleTask apps: launch normally inside the current split stage
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { startActivity(launchIntent) }
        }
    }

    private inner class AppGridAdapter : BaseAdapter() {
        override fun getCount(): Int = displayedApps.size
        override fun getItem(position: Int): Any = displayedApps[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val container: LinearLayout
            val iconView: ImageView
            val nameView: TextView

            if (convertView == null) {
                container = LinearLayout(this@TopLauncherActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(4), dp(6), dp(4), dp(6))
                }
                iconView = ImageView(this@TopLauncherActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                nameView = TextView(this@TopLauncherActivity).apply {
                    setTextColor(0xFFE2E8F0.toInt())
                    textSize = 11f
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(4) }
                }
                container.addView(iconView)
                container.addView(nameView)
                container.tag = Pair(iconView, nameView)
            } else {
                container = convertView as LinearLayout
                @Suppress("UNCHECKED_CAST")
                val pair = container.tag as Pair<ImageView, TextView>
                iconView = pair.first
                nameView = pair.second
            }

            val item = displayedApps[position]
            iconView.setImageDrawable(item.icon)
            nameView.text = item.label
            return container
        }
    }

    companion object {
        private val KNOWN_EMULATOR_KEYWORDS = listOf(
            "eden", "yuzu", "citron", "sudachi", "suyu", "ryujinx",
            "ppsspp", "retroarch", "dolphin", "nethersx2", "aethersx2",
            "duckstation", "drastic", "melonds", "citra", "lime3ds", "azahar",
            "vita3k", "winlator", "flycast", "pizzaboy", "myboy", "m64plus",
            "gaminghub", "gamehome", "moonlight", "steamlink", "xbox", "psplay", "chiaki"
        )
    }
}
