package com.pano360.viewer

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class PanoActivity : Activity() {

    companion object {
        const val EXTRA_PATH = "path"
    }

    private var glView: PanoGLView? = null
    private var status: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra(EXTRA_PATH)
        if (path == null) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) {
            val wlp = window.attributes
            wlp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = wlp
        }

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)

        val gl = PanoGLView(this, path) { text -> showStatus(text) }
        glView = gl
        root.addView(gl, FrameLayout.LayoutParams(MATCH, MATCH))

        val tv = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(dp(12f), dp(5f), dp(12f), dp(5f))
            background = GradientDrawable().apply {
                cornerRadius = dp(14f).toFloat()
                setColor(0x99000000.toInt())
            }
            alpha = 0f
        }
        status = tv
        val lp = FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        lp.bottomMargin = dp(28f)
        root.addView(tv, lp)

        setContentView(root)
    }

    private fun showStatus(text: String?) {
        runOnUiThread {
            val tv = status ?: return@runOnUiThread
            if (text == null) {
                tv.animate().alpha(0f).setDuration(400).start()
            } else {
                tv.text = text
                tv.animate().cancel()
                tv.alpha = 1f
            }
        }
    }

    private fun hideBars() {
        val c = WindowInsetsControllerCompat(window, window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onResume() {
        super.onResume()
        glView?.onResume()
        hideBars()
    }

    override fun onPause() {
        glView?.onPause()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }
}
