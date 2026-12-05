package com.pano360.viewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.util.concurrent.Executors

/** Tiny thumbnail loader: sampled JPEG decode, memory cache, cancels when cells are recycled. */
object Thumbs {
    private class Job(val key: String) {
        @Volatile
        var cancelled = false
    }

    private val cache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8L).toInt().coerceAtLeast(8 * 1024 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())

    fun load(view: ImageView, path: String, mtime: Long, targetW: Int) {
        (view.tag as? Job)?.cancelled = true
        view.animate().cancel()
        view.alpha = 1f
        val key = "$path|$mtime|$targetW"
        val hit = cache.get(key)
        if (hit != null) {
            view.tag = null
            view.setImageBitmap(hit)
            return
        }
        view.setImageDrawable(null)
        val job = Job(key)
        view.tag = job
        pool.execute {
            if (job.cancelled) return@execute
            val bmp = decode(path, targetW) ?: return@execute
            cache.put(key, bmp)
            main.post {
                if (!job.cancelled) {
                    view.alpha = 0f
                    view.setImageBitmap(bmp)
                    view.animate().alpha(1f).setDuration(140).start()
                }
            }
        }
    }

    private fun decode(path: String, targetW: Int): Bitmap? = try {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, b)
        if (b.outWidth <= 0 || b.outHeight <= 0) {
            null
        } else {
            var s = 1
            while (b.outWidth / (s * 2) >= targetW) s *= 2
            val o = BitmapFactory.Options().apply {
                inSampleSize = s
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(path, o)
        }
    } catch (t: Throwable) {
        null
    }
}
