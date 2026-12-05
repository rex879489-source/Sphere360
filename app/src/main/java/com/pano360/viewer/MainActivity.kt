package com.pano360.viewer

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences

    private lateinit var root: FrameLayout
    private lateinit var recycler: RecyclerView
    private lateinit var grid: GridLayoutManager
    private lateinit var galleryAdapter: GalleryAdapter
    private lateinit var bar: LinearLayout
    private lateinit var countText: TextView
    private lateinit var sortText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var emptyText: TextView
    private lateinit var permView: LinearLayout

    private var sortMode = SortMode.DATE_DESC
    private var items: List<PanoItem> = emptyList()
    private var scanning = false
    private var scannedOnce = false
    private var permissionOk = false
    private var cancel = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        if (Build.VERSION.SDK_INT >= 28) {
            val wlp = window.attributes
            wlp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = wlp
        }
        val ic = WindowInsetsControllerCompat(window, window.decorView)
        ic.isAppearanceLightStatusBars = false
        ic.isAppearanceLightNavigationBars = false

        prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        sortMode = SortMode.values().getOrNull(prefs.getInt("sort", 0)) ?: SortMode.DATE_DESC

        buildUi()
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
    }

    override fun onResume() {
        super.onResume()
        permissionOk = hasAllFiles()
        if (permissionOk) {
            permView.visibility = View.GONE
            recycler.visibility = View.VISIBLE
            bar.visibility = View.VISIBLE
            if (!scannedOnce) {
                scannedOnce = true
                startScan()
            }
        } else {
            permView.visibility = View.VISIBLE
            recycler.visibility = View.GONE
            bar.visibility = View.GONE
            emptyText.visibility = View.GONE
        }
    }

    override fun onDestroy() {
        cancel.set(true)
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        grid.spanCount = spanFor()
        galleryAdapter.notifyDataSetChanged()
    }

    // ---------------------------------------------------------------- UI

    private fun spanFor(): Int = maxOf(2, resources.configuration.screenWidthDp / 190)

    private fun textButton(label: String, onClick: (View) -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(0xCCFFFFFF.toInt())
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        setOnClickListener { v -> onClick(v) }
    }

    private fun buildUi() {
        root = FrameLayout(this)
        root.setBackgroundColor(0xFF0A0A0B.toInt())

        grid = GridLayoutManager(this, spanFor())
        galleryAdapter = GalleryAdapter(
            onClick = { openPano(it) },
            targetWidth = { resources.displayMetrics.widthPixels / grid.spanCount }
        )
        recycler = RecyclerView(this).apply {
            layoutManager = grid
            adapter = galleryAdapter
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            itemAnimator = null
            setPadding(0, dp(42f), 0, 0)
        }
        root.addView(recycler, FrameLayout.LayoutParams(MATCH, MATCH))

        // slim translucent top bar
        bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xEE000000.toInt(), 0x00000000)
            )
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), 0, dp(2f), 0)
        }
        val title = TextView(this).apply {
            text = "360"
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.08f
        }
        countText = TextView(this).apply {
            setTextColor(0x99FFFFFF.toInt())
            textSize = 12f
            setPadding(dp(10f), 0, 0, 0)
        }
        val spacer = View(this)
        val refresh = textButton("\u21BB") { rescan() }
        sortText = textButton("") { v -> showSortMenu(v) }
        updateSortLabel()
        row.addView(title)
        row.addView(countText)
        row.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))
        row.addView(refresh)
        row.addView(sortText)
        bar.addView(row, LinearLayout.LayoutParams(MATCH, dp(40f)))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
            visibility = View.GONE
        }
        bar.addView(progress, LinearLayout.LayoutParams(MATCH, dp(2f)))
        root.addView(bar, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))

        emptyText = TextView(this).apply {
            text = "No photospheres found"
            setTextColor(0x88FFFFFF.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        root.addView(emptyText, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))

        permView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setBackgroundColor(0xFF0A0A0B.toInt())
            setPadding(dp(32f), 0, dp(32f), 0)
        }
        val pTitle = TextView(this).apply {
            text = "Sphere 360"
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
        }
        val pBody = TextView(this).apply {
            text = "Allow access to all files so photospheres can be found everywhere on the device, including hidden folders."
            setTextColor(0xAAFFFFFF.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(12f), 0, dp(24f))
        }
        val pBtn = TextView(this).apply {
            text = "Allow access to all files"
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(24f), dp(12f), dp(24f), dp(12f))
            background = GradientDrawable().apply {
                cornerRadius = dp(24f).toFloat()
                setColor(0xFF2D6BFF.toInt())
            }
            setOnClickListener { requestAllFiles() }
        }
        permView.addView(pTitle)
        permView.addView(pBody)
        permView.addView(pBtn, LinearLayout.LayoutParams(WRAP, WRAP))
        root.addView(permView, FrameLayout.LayoutParams(MATCH, MATCH))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val b = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            bar.setPadding(b.left, b.top, b.right, 0)
            recycler.setPadding(b.left, b.top + dp(42f), b.right, b.bottom)
            permView.setPadding(b.left + dp(32f), b.top, b.right + dp(32f), b.bottom)
            insets
        }
    }

    private fun updateSortLabel() {
        sortText.text = "${sortMode.label} \u25BE"
    }

    private fun showSortMenu(anchor: View) {
        val pm = PopupMenu(this, anchor)
        SortMode.values().forEachIndexed { i, m -> pm.menu.add(0, i, i, m.label) }
        pm.setOnMenuItemClickListener { mi ->
            sortMode = SortMode.values()[mi.itemId]
            prefs.edit().putInt("sort", mi.itemId).apply()
            updateSortLabel()
            applyItems()
            recycler.scrollToPosition(0)
            true
        }
        pm.show()
    }

    private fun applyItems() {
        val sorted = items.sortedWith(sortMode.comparator())
        galleryAdapter.submit(sorted)
        countText.text = if (sorted.isEmpty()) "" else "${sorted.size}"
        emptyText.visibility =
            if (sorted.isEmpty() && !scanning && permissionOk) View.VISIBLE else View.GONE
    }

    private fun openPano(item: PanoItem) {
        startActivity(Intent(this, PanoActivity::class.java).putExtra(PanoActivity.EXTRA_PATH, item.path))
    }

    // ---------------------------------------------------------------- permission

    private fun hasAllFiles(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

    private fun requestAllFiles() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
                )
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 1)
        }
    }

    // ---------------------------------------------------------------- scanning

    private fun rescan() {
        cancel.set(true)
        scanning = false
        startScan()
    }

    private fun startScan() {
        if (scanning) return
        scanning = true
        val token = AtomicBoolean(false)
        cancel = token
        progress.visibility = View.VISIBLE
        Thread({
            try {
                PanoScanner(applicationContext).scan(token) { list, done ->
                    main.post {
                        if (!token.get()) {
                            items = list
                            if (done) {
                                scanning = false
                                progress.visibility = View.GONE
                            }
                            applyItems()
                        }
                    }
                }
            } catch (t: Throwable) {
                main.post {
                    if (!token.get()) {
                        scanning = false
                        progress.visibility = View.GONE
                        applyItems()
                    }
                }
            }
        }, "pano-scan").start()
    }
}
