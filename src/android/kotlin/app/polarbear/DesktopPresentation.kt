package app.polarbear

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * The desktop on a monitor Portal's activity can't move to.
 *
 * Phones mirror a monitor and keep activities off it unless Android's desktop
 * mode is on (OxygenOS forces mirroring and reports the display as unable to
 * host tasks), but any app may show a Presentation there. The activity stays
 * on the phone as the touchpad, and the desktop's native window is this
 * window's surface: [PortalActivity] routes GameActivity's surface callbacks
 * to it, so the renderers see an ordinary new window of the monitor's size.
 */
internal class DesktopPresentation(
    private val host: PortalActivity,
    display: Display,
    private val callback: SurfaceHolder.Callback2,
    private val keepHostFocus: Boolean = false,
    private val driveSecondaryVsync: Boolean = false,
    private val ended: (DesktopPresentation) -> Unit,
) : Presentation(host, display) {
    private val surfaceView = object : SurfaceView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            setMeasuredDimension(desktopSurfaceSide(measuredWidth), desktopSurfaceSide(measuredHeight))
        }
    }

    val holder: SurfaceHolder get() = surfaceView.holder

    /** The view the desktop's cursor and size are measured against. */
    val desktopView: SurfaceView get() = surfaceView

    val densityDpi: Int get() = context.resources.displayMetrics.densityDpi

    private var vsyncPosted = false
    private val vsyncTick = object : Runnable {
        override fun run() {
            if (!vsyncPosted) return
            host.noteSecondaryVsync(System.nanoTime())
            window?.decorView?.postOnAnimation(this) ?: surfaceView.postOnAnimation(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val active = display.mode
        val preferred = display.supportedModes.asSequence()
            .filter { it.physicalWidth == active.physicalWidth && it.physicalHeight == active.physicalHeight }
            .maxByOrNull { it.refreshRate } ?: active
        window?.let { presentationWindow ->
            presentationWindow.setFormat(PixelFormat.OPAQUE)
            presentationWindow.attributes = presentationWindow.attributes.apply {
                preferredDisplayModeId = preferred.modeId
                preferredRefreshRate = preferred.refreshRate
                format = PixelFormat.OPAQUE
                if (keepHostFocus) {
                    flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                }
            }
        }
        surfaceView.holder.setFormat(PixelFormat.OPAQUE)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback2 {
            override fun surfaceCreated(holder: SurfaceHolder) {
                callback.surfaceCreated(holder)
                voteSurfaceFrameRate(holder.surface, preferred.refreshRate)
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                callback.surfaceChanged(holder, format, width, height)
                voteSurfaceFrameRate(holder.surface, preferred.refreshRate)
            }
            override fun surfaceRedrawNeeded(holder: SurfaceHolder) = callback.surfaceRedrawNeeded(holder)
            override fun surfaceDestroyed(holder: SurfaceHolder) = callback.surfaceDestroyed(holder)
        })
        setContentView(
            ArrowShield(context).apply {
                setBackgroundColor(Color.BLACK)
                addView(surfaceView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            },
        )
        if (driveSecondaryVsync) {
            vsyncPosted = true
            window?.decorView?.postOnAnimation(vsyncTick) ?: surfaceView.postOnAnimation(vsyncTick)
        }
        // Also when Android removes the monitor or cancels the window.
        setOnDismissListener {
            vsyncPosted = false
            window?.decorView?.removeCallbacks(vsyncTick)
            surfaceView.removeCallbacks(vsyncTick)
            ended(this)
        }
    }

    private fun voteSurfaceFrameRate(surface: Surface?, refreshHz: Float) {
        if (surface == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            surface.setFrameRate(
                refreshHz,
                Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
            )
        }
    }

    /**
     * Android may keep its own arrow on this monitor (OxygenOS puts it on the
     * first external display). While the desktop holds the mouse, KWin draws
     * the only cursor here: this window shows Android's empty icon, and while
     * [AndroidCursorShield] arms, the mouse events Android delivers here are
     * the shield's.
     */
    private inner class ArrowShield(context: Context) : ArrowHidingFrame(context) {
        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
            offer(event) || super.dispatchGenericMotionEvent(event)

        override fun dispatchTouchEvent(event: MotionEvent): Boolean =
            offer(event) || super.dispatchTouchEvent(event)

        override fun dispatchTrackballEvent(event: MotionEvent): Boolean =
            host.dispatchExtendedPointer(event) || super.dispatchTrackballEvent(event)

        private fun offer(event: MotionEvent): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                event.isFromSource(android.view.InputDevice.SOURCE_MOUSE) && hidesArrow() &&
                AndroidCursorShield.offerToActive(event, "the desktop on display ${display?.displayId}")
            ) {
                return true
            }
            return host.dispatchExtendedPointer(event)
        }
    }
}
