package app.polarbear

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.Window
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Dual-monitor extended desktop (`ANLAND-2`) presented on an external display
 * while [PortalActivity]'s main `SurfaceView` stays live as `ANLAND-1`.
 *
 * The secondary [DesktopPresentation] uses `FLAG_NOT_FOCUSABLE`, so
 * [PortalActivity] keeps window focus and pointer capture.
 */
internal class ExtendedDesktop(private val host: PortalActivity) {
    @Volatile var presentation: DesktopPresentation? = null
        private set

    var displayId by mutableStateOf<Int?>(null)
        private set

    var pointerCapture = false
        private set

    @Volatile private var refreshHz = 60f
    private var recaptureAttempts = 0
    private var mouseX = Float.NaN
    private var mouseY = Float.NaN
    private var lastPortalFocusRestoreMs = 0L

    private val surfaceCallback = object : SurfaceHolder.Callback2 {
        override fun surfaceCreated(holder: SurfaceHolder) {
            host.secondarySurfaceCreated(holder.surface, refreshHz)
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            host.secondarySurfaceChanged(holder.surface, width, height, refreshHz)
        }

        override fun surfaceRedrawNeeded(holder: SurfaceHolder) = Unit

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            host.secondarySurfaceDestroyed()
        }
    }

    private val recapturePointer = object : Runnable {
        override fun run() {
            val view = host.desktopWindow.decorView
            if (view.hasPointerCapture()) return
            if (!host.wantsPointerCapture() || SessionControls.blocksDesktopInput()) return
            if (!host.hasWindowFocus() && !AndroidAppsBridge.appWindowFocused()) {
                // Keep Chrome top-resumed while its Wayland window owns keyboard focus.
                AndroidAppsBridge.restorePortalFocus()
                runCatching {
                    (host.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                        .appTasks.firstOrNull()?.moveToFront()
                }
                view.requestFocus()
            }
            host.applyPointerCapture()
            recaptureAttempts++
            if (!view.hasPointerCapture()) {
                host.refreshHandler.postDelayed(this, if (recaptureAttempts < 60) 50 else 250)
            }
        }
    }

    private val gestures =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            RoutedDesktopPointer(
                motion = { dx, dy -> host.dispatchCapturedMotion(dx, dy) },
                button = host::dispatchCapturedButton,
                wheel = host::dispatchCapturedWheel,
                fingerScroll = { h, v, finished ->
                    DesktopControlActivity.nativeControlFingerScroll(h, v, finished, host.capturedTimeNs)
                },
                pinch = { phase, scale ->
                    DesktopControlActivity.nativeControlPinch(phase.ordinal, scale, host.capturedTimeNs)
                },
                land = { DesktopControlActivity.nativeTouchpadLanded(host.capturedTimeNs) },
            )
        } else {
            null
        }

    fun window(): Window? = presentation?.window

    fun extend(display: Display): Boolean {
        if (host.presentation != null) host.endPresentation()
        val previous = presentation
        if (previous?.display?.displayId == display.displayId) return true
        if (previous != null) end()
        refreshHz = display.mode.refreshRate
        val shown = DesktopPresentation(
            host,
            display,
            surfaceCallback,
            keepHostFocus = true,
            driveSecondaryVsync = true,
        ) { ended ->
            if (presentation === ended) {
                Log.i(TAG, "Extended desktop on display ${ended.display.displayId} ended")
                end()
            }
        }
        try {
            shown.show()
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not extend desktop to display ${display.displayId}", error)
            return false
        }
        presentation = shown
        displayId = display.displayId
        pointerCapture = true
        Log.i(TAG, "Extending desktop to display ${display.displayId} (${display.name})")
        host.applyScreenTimeout()
        host.applyPointerCapture()
        host.applyDesktopPointerIcon()
        host.desktopDisplayChanged()
        return true
    }

    fun end() {
        val ending = presentation
        presentation = null
        displayId = null
        pointerCapture = false
        gestures?.reset()
        resetMousePos()
        cancelRecapture()
        if (ending != null) {
            try {
                ending.dismiss()
            } catch (error: RuntimeException) {
                Log.w(TAG, "Extended presentation was already gone", error)
            }
        }
        host.secondarySurfaceDestroyed()
        host.applyScreenTimeout()
        host.applyPointerCapture()
        host.desktopDisplayChanged()
    }

    fun onKeyEvent(event: KeyEvent): Boolean {
        if (presentation == null || !pointerCapture ||
            event.action != KeyEvent.ACTION_DOWN ||
            !event.isCtrlPressed || !event.isAltPressed
        ) {
            return false
        }
        pointerCapture = false
        host.applyPointerCapture()
        Log.i(TAG, "Extended desktop pointer capture released via Ctrl+Alt")
        return true
    }

    fun onTouchDown(event: MotionEvent) {
        if (presentation != null && !pointerCapture &&
            event.actionMasked == MotionEvent.ACTION_DOWN &&
            !SessionControls.blocksDesktopInput()
        ) {
            pointerCapture = true
            host.applyPointerCapture()
        }
    }

    fun hasPhysicalTouchpad(): Boolean = InputDevice.getDeviceIds().any { id ->
        val device = InputDevice.getDevice(id) ?: return@any false
        !device.isVirtual && device.isEnabled && device.supportsSource(InputDevice.SOURCE_TOUCHPAD)
    }

    /**
     * API 37 relative capture drops Android's touchpad pinch and finger-scroll
     * gestures; dual-monitor still gets relative motion from `AXIS_RELATIVE_*`.
     */
    fun needsAndroidCapture(): Boolean =
        pointerCapture && (Build.VERSION.SDK_INT < 37 || !hasPhysicalTouchpad())

    fun cancelRecapture() = host.refreshHandler.removeCallbacks(recapturePointer)

    fun onPointerCaptureChanged(hasCapture: Boolean) {
        cancelRecapture()
        val watch = !hasCapture && host.wantsPointerCapture() && !SessionControls.blocksDesktopInput()
        AndroidAppsBridge.setCaptureRawMouseWatch(watch)
        if (watch) {
            recaptureAttempts = 0
            host.refreshHandler.post(recapturePointer)
        }
    }

    /**
     * Reclaim Portal focus on the next desktop mouse event or touch press if
     * capture was dropped while extending.
     */
    fun reclaimDesktopPointer(event: MotionEvent) {
        if (host.presentation != null || SessionControls.blocksDesktopInput()) return
        if (!host.wantsPointerCapture()) return
        val mouse = event.isFromSource(InputDevice.SOURCE_MOUSE) ||
            event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)
        val touch = event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) &&
            event.actionMasked == MotionEvent.ACTION_DOWN
        if (!mouse && !touch) return
        if (AndroidAppsBridge.appWindowFocused() &&
            event.actionMasked != MotionEvent.ACTION_DOWN &&
            event.actionMasked != MotionEvent.ACTION_BUTTON_PRESS
        ) {
            return
        }
        if (host.desktopWindow.decorView.hasPointerCapture() && host.hasWindowFocus()) return
        val now = SystemClock.uptimeMillis()
        if (now - lastPortalFocusRestoreMs >= 50L) {
            lastPortalFocusRestoreMs = now
            AndroidAppsBridge.restorePortalFocus()
            host.desktopWindow.decorView.requestFocus()
        }
        host.applyPointerCapture()
    }

    /**
     * Keep relative mouse motion alive while extend wants capture and Android
     * has dropped it, so tablet-absolute coordinates cannot warp back to ANLAND-1.
     */
    fun dispatchPointer(event: MotionEvent): Boolean {
        if (presentation == null || host.presentation != null) return false
        if (!pointerCapture) pointerCapture = true
        if (DisplaySetup.isShowing() || SessionControls.blocksDesktopInput()) return false
        if (!event.isFromSource(InputDevice.SOURCE_MOUSE) &&
            !event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE) &&
            !event.isFromSource(InputDevice.SOURCE_TOUCHPAD)
        ) {
            return false
        }
        if (host.wantsPointerCapture()) {
            host.applyPointerCapture()
            if (host.desktopWindow.decorView.hasPointerCapture()) return host.dispatchCaptured(event)
            cancelRecapture()
            recaptureAttempts = 0
            host.refreshHandler.post(recapturePointer)
        }
        return host.withCapturedTime(event) { dispatchUncapturedMouse(event) }
    }

    private fun dispatchUncapturedMouse(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val activeGestures = gestures
        if (activeGestures != null) {
            activeGestures.dispatch(event)
            val classified = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                (event.classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE ||
                    event.classification == MotionEvent.CLASSIFICATION_PINCH)
            if (!classified && (action == MotionEvent.ACTION_HOVER_MOVE || action == MotionEvent.ACTION_MOVE)) {
                updateMousePos(event, sendRelativeAxis = false)
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) resetMousePos()
            return true
        }
        when (action) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_MOVE ->
                updateMousePos(event, sendRelativeAxis = true)
            MotionEvent.ACTION_SCROLL -> host.dispatchCapturedWheel(
                event.getAxisValue(MotionEvent.AXIS_HSCROLL),
                event.getAxisValue(MotionEvent.AXIS_VSCROLL),
            )
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                val code = desktopButton(event.actionButton) ?: return true
                host.dispatchCapturedButton(code, action == MotionEvent.ACTION_BUTTON_PRESS)
            }
            MotionEvent.ACTION_DOWN -> {
                mouseX = event.x
                mouseY = event.y
                host.dispatchCapturedButton(0x110, true)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                host.dispatchCapturedButton(0x110, false)
                resetMousePos()
            }
        }
        return true
    }

    private fun updateMousePos(event: MotionEvent, sendRelativeAxis: Boolean) {
        var dx = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
        var dy = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
        if (dx == 0f && dy == 0f && !mouseX.isNaN()) {
            dx = event.x - mouseX
            dy = event.y - mouseY
        } else if (!sendRelativeAxis) {
            dx = 0f
            dy = 0f
        }
        mouseX = event.x
        mouseY = event.y
        if (dx != 0f || dy != 0f) host.dispatchCapturedMotion(dx, dy)
    }

    private fun resetMousePos() {
        mouseX = Float.NaN
        mouseY = Float.NaN
    }

    companion object {
        private const val TAG = "PortalActivity"
    }
}
