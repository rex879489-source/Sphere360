package com.pano360.viewer

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ColorSpace
import android.graphics.Rect
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.util.Log
import java.io.File
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/**
 * Renders an equirectangular photosphere on the inside of a sphere.
 *
 * Quality strategy:
 *  - a fast base texture (<= 4096 px) appears first and stays underneath;
 *  - the full-resolution image is then streamed in as padded tiles (BitmapRegionDecoder), so
 *    images far larger than the GPU's max texture size are shown at native resolution;
 *  - every texture has mipmaps + trilinear + anisotropic filtering (no shimmer when zoomed out).
 */
class PanoRenderer(
    private val appContext: Context,
    private val path: String,
    private val requestRender: () -> Unit,
    private val runOnGl: (Runnable) -> Unit,
    private val onStatus: (String?) -> Unit
) : GLSurfaceView.Renderer {

    companion object {
        private const val TAG = "PanoRenderer"
        const val DEFAULT_FOV = 75f
        const val MAX_FOV = 110f
        private const val MAX_PITCH = 89f
        private const val TILE_PAD = 8
        private const val MAX_CELL_DEG = 2.0

        private const val VERT_SRC =
            "#version 300 es\n" +
                "layout(location = 0) in vec3 aPos;\n" +
                "layout(location = 1) in vec2 aUV;\n" +
                "uniform mat4 uMvp;\n" +
                "out vec2 vUV;\n" +
                "void main() {\n" +
                "  vUV = aUV;\n" +
                "  gl_Position = uMvp * vec4(aPos, 1.0);\n" +
                "}\n"

        private const val FRAG_SRC =
            "#version 300 es\n" +
                "precision highp float;\n" +
                "uniform sampler2D uTex;\n" +
                "in vec2 vUV;\n" +
                "out vec4 outColor;\n" +
                "void main() {\n" +
                "  outColor = texture(uTex, vUV);\n" +
                "}\n"
    }

    private class MeshData(val vertices: FloatArray, val indices: IntArray)
    private class GlMesh(val vbo: Int, val ibo: Int, val count: Int, val tex: Int)

    // ---- camera (touched from UI thread and GL thread)
    @Volatile private var yaw = 0f
    @Volatile private var pitch = 0f
    @Volatile private var fov = DEFAULT_FOV          // degrees, VERTICAL field of view
    @Volatile private var fovTarget = DEFAULT_FOV
    @Volatile private var minFov = 12f
    @Volatile private var yawVel = 0f
    @Volatile private var pitchVel = 0f
    @Volatile private var viewW = 1
    @Volatile private var viewH = 1
    @Volatile private var pxPerDegImg = 0.0          // image pixels per degree (set when image is known)
    @Volatile private var lastUploadFailed = false
    private var lastNanos = 0L

    // ---- GL state (GL thread only)
    private var program = 0
    private var uMvp = 0
    private var uTex = 0
    private var maxTex = 2048
    private var maxAniso = 1f
    private var baseMesh: GlMesh? = null
    private val tiles = ArrayList<GlMesh>()
    private val proj = FloatArray(16)
    private val view = FloatArray(16)
    private val mvp = FloatArray(16)

    private val generation = AtomicInteger(0)

    // =============================================================== input API (UI thread)

    private fun degPerPixel(): Float {
        val h = max(1, viewH).toFloat()
        val rad = 2.0 * tan(Math.toRadians(fov.toDouble() / 2.0)) / h
        return Math.toDegrees(rad).toFloat()
    }

    /** Zoom-in limit: ~3 screen pixels per image pixel, computed once view size + image size are known. */
    private fun updateMinFov() {
        val ppd = pxPerDegImg
        if (ppd <= 0.0) return
        minFov = (max(1, viewH) / (3.0 * ppd)).toFloat().coerceIn(4f, 30f)
        if (fov < minFov) fov = minFov
        if (fovTarget < minFov) fovTarget = minFov
    }

    private fun wrapYaw(v: Float): Float {
        var y = v % 360f
        if (y > 180f) y -= 360f
        if (y <= -180f) y += 360f
        return y
    }

    fun dragBy(dx: Float, dy: Float) {
        val dpp = degPerPixel()
        yaw = wrapYaw(yaw + dx * dpp)
        pitch = (pitch - dy * dpp).coerceIn(-MAX_PITCH, MAX_PITCH)
        yawVel = 0f
        pitchVel = 0f
    }

    fun flingBy(vx: Float, vy: Float) {
        val dpp = degPerPixel()
        yawVel = (-vx * dpp).coerceIn(-300f, 300f)
        pitchVel = (vy * dpp).coerceIn(-300f, 300f)
    }

    fun zoomBy(scale: Float) {
        if (scale <= 0f) return
        fov = (fov / scale).coerceIn(minFov, MAX_FOV)
        fovTarget = fov
    }

    fun toggleZoom() {
        fovTarget = if (fov > 55f) max(minFov, 35f) else DEFAULT_FOV
    }

    fun stopMotion() {
        yawVel = 0f
        pitchVel = 0f
        fovTarget = fov
    }

    // =============================================================== GLSurfaceView.Renderer

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val myGen = generation.incrementAndGet() // cancels any previous loader
        tiles.clear()
        baseMesh = null

        program = buildProgram()
        uMvp = GLES30.glGetUniformLocation(program, "uMvp")
        uTex = GLES30.glGetUniformLocation(program, "uTex")

        val tmp = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, tmp, 0)
        maxTex = tmp[0].coerceAtLeast(2048)

        maxAniso = 1f
        val ext = GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: ""
        if (ext.contains("GL_EXT_texture_filter_anisotropic")) {
            val f = FloatArray(1)
            GLES30.glGetFloatv(GLES11Ext.GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT, f, 0)
            maxAniso = f[0].coerceIn(1f, 16f)
        }

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glClearColor(0f, 0f, 0f, 1f)

        startLoader(myGen)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewW = max(1, width)
        viewH = max(1, height)
        updateMinFov()
        GLES30.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        // ---- animation (inertia + smooth zoom)
        val now = System.nanoTime()
        var dt = if (lastNanos == 0L) 0f else (now - lastNanos) / 1e9f
        lastNanos = now
        dt = dt.coerceIn(0f, 0.05f)
        var animating = false

        if (abs(yawVel) > 0.5f || abs(pitchVel) > 0.5f) {
            yaw = wrapYaw(yaw + yawVel * dt)
            pitch = (pitch + pitchVel * dt).coerceIn(-MAX_PITCH, MAX_PITCH)
            val decay = exp(-3.2f * dt)
            yawVel *= decay
            pitchVel *= decay
            if (abs(pitch) >= MAX_PITCH) pitchVel = 0f
            animating = true
        } else {
            yawVel = 0f
            pitchVel = 0f
        }
        val ft = fovTarget.coerceIn(minFov, MAX_FOV)
        if (abs(ft - fov) > 0.05f) {
            fov += (ft - fov) * min(1f, dt * 12f)
            animating = true
        } else if (ft != fov) {
            fov = ft
        }

        // ---- draw
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        val base = baseMesh
        if (base != null) {
            val aspect = viewW.toFloat() / viewH.toFloat()
            Matrix.perspectiveM(proj, 0, fov, aspect, 0.05f, 10f)
            val yr = Math.toRadians(yaw.toDouble())
            val pr = Math.toRadians(pitch.toDouble())
            Matrix.setLookAtM(
                view, 0, 0f, 0f, 0f,
                (sin(yr) * cos(pr)).toFloat(), sin(pr).toFloat(), (-cos(yr) * cos(pr)).toFloat(),
                0f, 1f, 0f
            )
            Matrix.multiplyMM(mvp, 0, proj, 0, view, 0)

            GLES30.glUseProgram(program)
            GLES30.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glUniform1i(uTex, 0)
            drawMesh(base)
            for (t in tiles) drawMesh(t)
        }

        if (animating) requestRender() else lastNanos = 0L
    }

    private fun drawMesh(m: GlMesh) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, m.tex)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, m.vbo)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, m.ibo)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 20, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 20, 12)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, m.count, GLES30.GL_UNSIGNED_INT, 0)
    }

    // =============================================================== GL helpers

    private fun compile(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(s)
            GLES30.glDeleteShader(s)
            throw RuntimeException("Shader compile failed: $log")
        }
        return s
    }

    private fun buildProgram(): Int {
        val vs = compile(GLES30.GL_VERTEX_SHADER, VERT_SRC)
        val fs = compile(GLES30.GL_FRAGMENT_SHADER, FRAG_SRC)
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vs)
        GLES30.glAttachShader(p, fs)
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(p)
            throw RuntimeException("Program link failed: $log")
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return p
    }

    private fun uploadTexture(bmp: Bitmap): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        if (maxAniso > 1f) {
            GLES30.glTexParameterf(GLES30.GL_TEXTURE_2D, GLES11Ext.GL_TEXTURE_MAX_ANISOTROPY_EXT, maxAniso)
        }
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        return ids[0]
    }

    private fun uploadMesh(md: MeshData, tex: Int): GlMesh {
        val ids = IntArray(2)
        GLES30.glGenBuffers(2, ids, 0)

        val vb = ByteBuffer.allocateDirect(md.vertices.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        vb.put(md.vertices)
        (vb as Buffer).position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, ids[0])
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, md.vertices.size * 4, vb, GLES30.GL_STATIC_DRAW)

        val ib = ByteBuffer.allocateDirect(md.indices.size * 4).order(ByteOrder.nativeOrder()).asIntBuffer()
        ib.put(md.indices)
        (ib as Buffer).position(0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ids[1])
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, md.indices.size * 4, ib, GLES30.GL_STATIC_DRAW)

        return GlMesh(ids[0], ids[1], md.indices.size, tex)
    }

    // =============================================================== loader (background thread)

    private fun startLoader(myGen: Int) {
        val tileLimit = min(maxTex, 4096)
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        // ~15% of RAM for textures (RGBA + mipmaps = 5.4 bytes/px), clamped.
        val budgetPx = (mi.totalMem * 0.15 / 5.4).toLong().coerceIn(64_000_000L, 200_000_000L)
        val t = Thread({ loaderMain(myGen, tileLimit, budgetPx) }, "pano-loader")
        t.isDaemon = true
        t.priority = Thread.NORM_PRIORITY - 1
        t.start()
    }

    private fun loaderMain(myGen: Int, tileLimit: Int, budgetPx: Long) {
        fun cancelled() = generation.get() != myGen
        try {
            onStatus("Loading\u2026")
            val info = try { PanoMeta.read(File(path)) } catch (t: Throwable) { null }
            val geo = info?.geo() ?: PanoGeo.FULL

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) {
                onStatus("Cannot read image")
                return
            }

            // Don't allow zooming far beyond the real pixel density.
            pxPerDegImg = w / (360.0 * geo.w)
            updateMinFov()

            // ---- 1) base texture (single, <= tileLimit)
            var baseSample = 1
            while ((max(w, h) + baseSample - 1) / baseSample > tileLimit) baseSample *= 2
            var bs = baseSample
            var baseBmp: Bitmap? = null
            while (baseBmp == null && bs <= 128 && !cancelled()) {
                val b = try { decodeFull(bs) } catch (e: OutOfMemoryError) { null }
                if (b == null) bs *= 2 else baseBmp = b
            }
            if (cancelled()) {
                baseBmp?.recycle()
                return
            }
            if (baseBmp == null) {
                onStatus("Cannot decode image")
                return
            }
            val baseMd = buildMesh(geo, w, h, 0, 0, w, h, 0, 0, w, h)
            if (!uploadSync(myGen, baseBmp, baseMd, true)) return

            // ---- 2) full-resolution tiles
            val totalPx = w.toLong() * h
            var hiS = 1
            while (totalPx / (hiS.toLong() * hiS) > budgetPx) hiS *= 2
            if (bs <= 1 || hiS >= bs) {
                onStatus(null)
                return
            }

            val padSrc = TILE_PAD * hiS
            val maxInnerSrc = (tileLimit - 2 * TILE_PAD) * hiS
            val cols = (w + maxInnerSrc - 1) / maxInnerSrc
            val rows = (h + maxInnerSrc - 1) / maxInnerSrc
            val innerW = roundUp((w + cols - 1) / cols, hiS)
            val innerH = roundUp((h + rows - 1) / rows, hiS)

            val order = ArrayList<IntArray>()
            for (r in 0 until rows) for (c in 0 until cols) order.add(intArrayOf(c, r))
            val cx = (cols - 1) / 2.0
            val cy = (rows - 1) / 2.0
            order.sortBy {
                val dx = it[0] - cx
                val dy = it[1] - cy
                dx * dx + dy * dy
            }

            @Suppress("DEPRECATION")
            val decoder = try { BitmapRegionDecoder.newInstance(path, false) } catch (t: Throwable) { null }
            if (decoder == null) {
                onStatus(null)
                return
            }
            try {
                var n = 0
                var failed = 0
                for (t in order) {
                    if (cancelled()) return
                    val ix0 = t[0] * innerW
                    val iy0 = t[1] * innerH
                    if (ix0 >= w || iy0 >= h) continue
                    val ix1 = min(w, ix0 + innerW)
                    val iy1 = min(h, iy0 + innerH)
                    val rx0 = max(0, ix0 - padSrc)
                    val ry0 = max(0, iy0 - padSrc)
                    val rx1 = min(w, ix1 + padSrc)
                    val ry1 = min(h, iy1 + padSrc)
                    n++
                    onStatus("HD $n/${order.size}")
                    val bmp = try {
                        decodeRegion(decoder, Rect(rx0, ry0, rx1, ry1), hiS)
                    } catch (e: OutOfMemoryError) {
                        null
                    }
                    if (bmp != null) {
                        val md = buildMesh(geo, w, h, ix0, iy0, ix1, iy1, rx0, ry0, rx1, ry1)
                        lastUploadFailed = false
                        if (!uploadSync(myGen, bmp, md, false)) return
                        if (lastUploadFailed) failed++
                    } else {
                        failed++
                    }
                }
                onStatus(if (failed > 0) "HD incomplete: $failed tile(s) failed" else null)
            } finally {
                decoder.recycle()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "load failed", t)
            onStatus("Failed to load image")
        }
    }

    private fun roundUp(v: Int, m: Int): Int = ((v + m - 1) / m) * m

    private fun options(sample: Int): BitmapFactory.Options = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
    }

    private fun decodeFull(sample: Int): Bitmap? = BitmapFactory.decodeFile(path, options(sample))

    private fun decodeRegion(decoder: BitmapRegionDecoder, r: Rect, sample: Int): Bitmap? =
        decoder.decodeRegion(r, options(sample))

    /** Posts the bitmap + mesh to the GL thread and waits (back-pressure keeps memory low). */
    private fun uploadSync(myGen: Int, bmp: Bitmap, md: MeshData, isBase: Boolean): Boolean {
        val latch = CountDownLatch(1)
        runOnGl(Runnable {
            try {
                if (generation.get() == myGen) {
                    val tex = uploadTexture(bmp)
                    val mesh = uploadMesh(md, tex)
                    if (isBase) baseMesh = mesh else tiles.add(mesh)
                    requestRender()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "upload failed", t)
                lastUploadFailed = true
            } finally {
                bmp.recycle()
                latch.countDown()
            }
        })
        while (!latch.await(250, TimeUnit.MILLISECONDS)) {
            if (generation.get() != myGen) return false
        }
        return generation.get() == myGen
    }

    /**
     * Sphere patch for the image rectangle [ix0,ix1]x[iy0,iy1] (source pixels).
     * Texture covers the region [rx0,rx1]x[ry0,ry1] (inner rect + padding to avoid tile seams).
     */
    private fun buildMesh(
        geo: PanoGeo, imgW: Int, imgH: Int,
        ix0: Int, iy0: Int, ix1: Int, iy1: Int,
        rx0: Int, ry0: Int, rx1: Int, ry1: Int
    ): MeshData {
        val lonSpan = (ix1 - ix0).toDouble() / imgW * geo.w * 360.0
        val latSpan = (iy1 - iy0).toDouble() / imgH * geo.h * 180.0
        val cols = ceil(lonSpan / MAX_CELL_DEG).toInt().coerceIn(1, 720)
        val rows = ceil(latSpan / MAX_CELL_DEG).toInt().coerceIn(1, 360)
        val rw = (rx1 - rx0).toDouble()
        val rh = (ry1 - ry0).toDouble()

        val v = FloatArray((cols + 1) * (rows + 1) * 5)
        var p = 0
        for (r in 0..rows) {
            val tr = r.toDouble() / rows
            val y = iy0 * (1.0 - tr) + iy1 * tr
            val fullV = geo.top + y / imgH * geo.h
            val lat = (0.5 - fullV) * Math.PI
            val cl = cos(lat)
            val sl = sin(lat)
            val vv = ((y - ry0) / rh).toFloat()
            for (c in 0..cols) {
                val tc = c.toDouble() / cols
                val x = ix0 * (1.0 - tc) + ix1 * tc
                val fullU = geo.left + x / imgW * geo.w
                val lon = (fullU - 0.5) * 2.0 * Math.PI
                v[p++] = (cl * sin(lon)).toFloat()
                v[p++] = sl.toFloat()
                v[p++] = (-cl * cos(lon)).toFloat()
                v[p++] = ((x - rx0) / rw).toFloat()
                v[p++] = vv
            }
        }
        val idx = IntArray(cols * rows * 6)
        var q = 0
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val a = r * (cols + 1) + c
                val b = a + 1
                val d = a + cols + 1
                val e = d + 1
                idx[q++] = a; idx[q++] = d; idx[q++] = b
                idx[q++] = b; idx[q++] = d; idx[q++] = e
            }
        }
        return MeshData(v, idx)
    }
}
