package com.pano360.viewer

import android.content.Context
import android.opengl.GLSurfaceView
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector

/** Swipe = look around, pinch = zoom, double-tap = quick zoom toggle. */
class PanoGLView(
    context: Context,
    path: String,
    onStatus: (String?) -> Unit
) : GLSurfaceView(context) {

    private val renderer: PanoRenderer
    private val scaleDetector: ScaleGestureDetector
    private val gestureDetector: GestureDetector

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 0, 0, 0)
        setPreserveEGLContextOnPause(true)
        renderer = PanoRenderer(
            context.applicationContext, path,
            { requestRender() },
            { r -> queueEvent(r) },
            onStatus
        )
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY

        scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                renderer.zoomBy(detector.scaleFactor)
                requestRender()
                return true
            }
        })
        scaleDetector.isQuickScaleEnabled = false

        gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                if (scaleDetector.isInProgress) return false
                renderer.dragBy(distanceX, distanceY)
                requestRender()
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (scaleDetector.isInProgress) return false
                renderer.flingBy(velocityX, velocityY)
                requestRender()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                renderer.toggleZoom()
                requestRender()
                return true
            }
        })
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) renderer.stopMotion()
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        return true
    }
}
