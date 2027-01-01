package app.polarbear

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import rikka.shizuku.Shizuku
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Zero-copy Android app windows inside the Linux desktop.
 *
 * Splits in two:
 *  - Native `src/android/android_apps.rs` + [AndroidAppsBridge] (this process,
 *    `untrusted_app`): native `AImageReader` produces dma-bufs inside Portal's
 *    own SELinux domain, handles dma-buf `sync_file` import/export, caches
 *    `HardwareBuffer` IDs, and sends frames over `SCM_RIGHTS` with zero JNI.
 *  - [AndroidAppsUserService] (Shizuku user service, uid 2000 `shell`): creates
 *    the `VirtualDisplay` (content of other apps needs the shell uid, exactly
 *    like scrcpy), launches the requested app onto it, and injects pointer,
 *    touch, scroll and key input.
 *
 * The binder protocol is a single `exec(code, args)` call so no AIDL compiler
 * is needed (xbuild does not run one); [IAndroidAppsUserService] below is a
 * hand-written equivalent of the generated Stub/Proxy.
 */
internal object AndroidAppsBridge {
    private const val TAG = "AndroidAppsBridge"

    // openSession status codes surfaced to the guest (negative = failure).
    const val ERR_SHIZUKU_DEAD = -100
    const val ERR_SHIZUKU_DENIED = -101
    const val ERR_OPEN_FAILED = -102

    private val safePackageRegex = Regex("^[A-Za-z0-9._-]+$")
    private val watcherRunning = AtomicBoolean(false)
    private val activeSessions = ConcurrentHashMap.newKeySet<Int>()
    private val focusedAppSessions = ConcurrentHashMap.newKeySet<Int>()
    @Volatile private var captureRawMouseWatch = false

    @Volatile private var service: IAndroidAppsUserService? = null
    @Volatile private var serviceFailed = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val bound = if (binder.pingBinder()) IAndroidAppsUserService.Stub.asInterface(binder) else null
            service = bound
            serviceFailed = false
            // Clear any orphaned VirtualDisplays left by a previous Portal PID.
            if (bound != null && activeSessions.isEmpty()) {
                Thread({
                    try {
                        bound.exec(ACTION_CLEAR_ALL, Bundle())
                    } catch (error: Throwable) {
                        android.util.Log.w(TAG, "ACTION_CLEAR_ALL on connect failed", error)
                    }
                }, "portal-aapp-clear").apply { isDaemon = true }.start()
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName("app.polarbear", AndroidAppsUserService::class.java.name))
            .daemon(false)
            .processNameSuffix("android-apps")
            .debuggable(true)
            .version(7)
    }

    external fun nativeSessionClosed(sessionId: Int)

    external fun nativeSessionTitle(sessionId: Int, title: String)

    private fun ensureWatcherRunning() {
        if (activeSessions.isEmpty() || !watcherRunning.compareAndSet(false, true)) return
        Thread({
            try {
                while (activeSessions.isNotEmpty()) {
                    try {
                        Thread.sleep(500L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    if (activeSessions.isEmpty()) break
                    val bound = service ?: continue
                    val reply = try {
                        bound.exec(ACTION_POLL_SESSIONS, Bundle())
                    } catch (error: RemoteException) {
                        if (service === bound || service?.asBinder()?.isBinderAlive == false) {
                            service = null
                        }
                        null
                    } ?: continue
                    reply.getIntArray("closedIds")?.forEach { id ->
                        if (activeSessions.contains(id)) {
                            android.util.Log.i(TAG, "session $id app exited; closing window")
                            try {
                                nativeSessionClosed(id)
                            } catch (error: Throwable) {
                                android.util.Log.w(TAG, "nativeSessionClosed($id) failed", error)
                            }
                        }
                    }
                    reply.getBundle("titles")?.let { titles ->
                        for (key in titles.keySet()) {
                            val id = key.toIntOrNull() ?: continue
                            val title = titles.getString(key) ?: continue
                            if (activeSessions.contains(id)) {
                                try {
                                    nativeSessionTitle(id, title)
                                } catch (error: Throwable) {
                                    android.util.Log.w(TAG, "nativeSessionTitle($id) failed", error)
                                }
                            }
                        }
                    }
                }
            } finally {
                watcherRunning.set(false)
                if (activeSessions.isNotEmpty()) {
                    ensureWatcherRunning()
                }
            }
        }, "portal-aapp-watch").apply { isDaemon = true }.start()
    }

    /** 0 when the Shizuku user service is usable, a negative status otherwise. */
    private fun ensureService(): Int {
        service?.takeIf { it.asBinder().isBinderAlive }?.let { return 0 }
        service = null
        return try {
            if (!ensureShizukuBinder()) {
                android.util.Log.w(TAG, "ensureService: shizuku binder unavailable")
                return ERR_SHIZUKU_DEAD
            }
            if (Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                android.util.Log.w(TAG, "ensureService: requesting shizuku permission")
                Shizuku.requestPermission(7001)
                return ERR_SHIZUKU_DENIED
            }
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
            ERR_SHIZUKU_DEAD // Connected asynchronously; awaitService() waits for it.
        } catch (error: Throwable) {
            android.util.Log.w(TAG, "Shizuku unavailable", error)
            ERR_SHIZUKU_DEAD
        }
    }

    private fun awaitService(timeoutMs: Long = 2000L): Pair<IAndroidAppsUserService?, Int> {
        service?.takeIf { it.asBinder().isBinderAlive }?.let { return it to 0 }
        val rc = ensureService()
        service?.takeIf { it.asBinder().isBinderAlive }?.let { return it to 0 }
        if (rc == ERR_SHIZUKU_DEAD && ensureShizukuBinder() &&
            try {
                Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
            } catch (_: Throwable) {
                false
            }
        ) {
            var waited = 0L
            while (waited < timeoutMs) {
                try {
                    Thread.sleep(25)
                } catch (_: InterruptedException) {
                    break
                }
                waited += 25
                service?.takeIf { it.asBinder().isBinderAlive }?.let { return it to 0 }
            }
        }
        return null to rc
    }

    fun shutdown() {
        val bound = service
        service = null
        if (bound != null) {
            runCatching { bound.exec(ACTION_CLEAR_ALL, Bundle()) }
        }
        runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
    }

    private fun ensureShizukuBinder(): Boolean {
        if (Shizuku.pingBinder()) return true
        // The client API only sees the server after the binder listener ran;
        // the sticky listener fires synchronously when the server is alive.
        return try {
            Shizuku.addBinderReceivedListenerSticky { }
            val alive = Shizuku.pingBinder()
            android.util.Log.i(TAG, "ensureShizukuBinder: sticky listener, pingBinder=$alive")
            alive
        } catch (error: Throwable) {
            android.util.Log.w(TAG, "Shizuku binder not received", error)
            false
        }
    }

    /** Launchable Android apps as JSON for the guest: [{package,label,activity}]. */
    @JvmStatic fun listAppsJson(): String {
        // The shell service sees every package (the app's own PackageManager
        // is filtered by package visibility and needs a <queries> manifest
        // entry); fall back to the app context if Shizuku is unavailable.
        val (bound, _) = awaitService()
        android.util.Log.i(TAG, "listAppsJson: bound service=${bound != null}")
        if (bound != null) {
            try {
                bound.exec(ACTION_LIST, Bundle()).getString("json")?.let { return it }
            } catch (error: RemoteException) {
                android.util.Log.w(TAG, "listAppsJson: exec failed", error)
                if (service === bound || service?.asBinder()?.isBinderAlive == false) {
                    service = null
                }
            }
        }
        val fallback = queryAppsJson(appContext())
        android.util.Log.i(TAG, "listAppsJson: service unavailable, local fallback len=${fallback.length}")
        return fallback
    }

/** Launchable apps as JSON: [{package,label,activity}]. Runs in either process. */
internal fun queryAppsJson(context: Context?): String {
    val entries = StringBuilder("[")
    try {
        val manager = context?.packageManager ?: return "[]"
        val intent = android.content.Intent(android.content.Intent.ACTION_MAIN)
            .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        val activities = manager.queryIntentActivities(intent, 0)
        val seen = HashSet<String>()
        var first = true
        for (info in activities) {
            val pkg = info.activityInfo.packageName
            if (pkg == "app.polarbear" || !seen.add(pkg)) continue
            val label = try {
                info.loadLabel(manager).toString()
            } catch (error: Throwable) {
                pkg
            }
            if (!first) entries.append(',')
            first = false
            entries
                .append("{\"package\":")
                .append(jsonString(pkg))
                .append(",\"label\":")
                .append(jsonString(label))
                .append(",\"activity\":")
                .append(jsonString(ComponentName(pkg, info.activityInfo.name).flattenToString()))
                .append('}')
        }
    } catch (error: Throwable) {
        android.util.Log.w("AndroidAppsBridge", "queryAppsJson failed", error)
    }
    return entries.append(']').toString()
}

internal fun jsonString(value: String): String {
        val out = StringBuilder("\"")
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (ch.code < 0x20) out.append("\\u%04x".format(ch.code)) else out.append(ch)
            }
        }
        return out.append('"').toString()
    }

    private fun appContext(): Context? = try {
        val activityThread = Class.forName("android.app.ActivityThread")
        val current = activityThread.getMethod("currentActivityThread").invoke(null)
        activityThread.getMethod("getApplication").invoke(current) as? Context
    } catch (error: Throwable) {
        null
    }

    @JvmStatic fun openSessionWithSurface(
        sessionId: Int,
        width: Int,
        height: Int,
        dpi: Int,
        pkg: String,
        surface: Surface,
    ): Int {
        return try {
            val (bound, rc) = awaitService()
            if (bound == null) return rc
            val (component, label) = resolveAppInfo(bound, pkg)
            android.util.Log.i(TAG, "openSessionWithSurface($pkg): component=$component label=$label")
            val args = Bundle()
            args.putInt("sessionId", sessionId)
            args.putInt("width", width)
            args.putInt("height", height)
            args.putInt("dpi", dpi)
            args.putString("pkg", pkg)
            args.putString("component", component)
            args.putParcelable("surface", surface)
            val reply = try {
                bound.exec(ACTION_OPEN, args)
            } catch (error: RemoteException) {
                android.util.Log.w(TAG, "open exec failed", error)
                return ERR_OPEN_FAILED
            }
            val status = reply.getInt("status", ERR_OPEN_FAILED)
            if (status != 0) return status
            activeSessions.add(sessionId)
            if (!label.isNullOrEmpty()) {
                try {
                    nativeSessionTitle(sessionId, label)
                } catch (_: Throwable) {
                }
            }
            ensureWatcherRunning()
            reply.getInt("displayId", 0)
        } finally {
            try {
                surface.release()
            } catch (_: Throwable) {
            }
        }
    }

    @JvmStatic fun resizeSessionWithSurface(
        sessionId: Int,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
    ): Boolean {
        return try {
            val bound = service ?: return false
            val args = Bundle()
            args.putInt("sessionId", sessionId)
            args.putInt("width", width)
            args.putInt("height", height)
            args.putInt("dpi", dpi)
            args.putParcelable("surface", surface)
            val reply = try {
                bound.exec(ACTION_RESIZE, args)
            } catch (error: RemoteException) {
                android.util.Log.w(TAG, "resize exec failed", error)
                null
            }
            val ok = reply != null && reply.getInt("status", -1) == 0
            if (ok) {
                android.util.Log.i(TAG, "resizeSessionWithSurface($sessionId): ${width}x$height @$dpi dpi")
            } else {
                android.util.Log.w(TAG, "resizeSessionWithSurface($sessionId) failed")
            }
            ok
        } finally {
            try {
                surface.release()
            } catch (_: Throwable) {
            }
        }
    }

    @JvmStatic fun closeSession(sessionId: Int) {
        activeSessions.remove(sessionId)
        focusedAppSessions.remove(sessionId)
        val args = Bundle()
        args.putInt("sessionId", sessionId)
        try {
            service?.exec(ACTION_CLOSE, args)
        } catch (error: RemoteException) {
            // The service going away tears the displays down with it.
        }
    }

    private inline fun sendEvent(code: Int, fill: Bundle.() -> Unit = {}) {
        execQuiet(code, Bundle().apply(fill))
    }

    @JvmStatic fun pointerEvent(sessionId: Int, action: Int, x: Float, y: Float, button: Int, buttons: Int) =
        sendEvent(ACTION_POINTER) {
            putInt("sessionId", sessionId)
            putInt("action", action)
            putFloat("x", x)
            putFloat("y", y)
            putInt("button", button)
            putInt("buttons", buttons)
        }

    @JvmStatic fun scrollEvent(sessionId: Int, x: Float, y: Float, hscroll: Float, vscroll: Float) =
        sendEvent(ACTION_SCROLL) {
            putInt("sessionId", sessionId)
            putFloat("x", x)
            putFloat("y", y)
            putFloat("hscroll", hscroll)
            putFloat("vscroll", vscroll)
        }

    @JvmStatic fun touchEvent(sessionId: Int, action: Int, pointerId: Int, x: Float, y: Float) =
        sendEvent(ACTION_TOUCH) {
            putInt("sessionId", sessionId)
            putInt("action", action)
            putInt("pointerId", pointerId)
            putFloat("x", x)
            putFloat("y", y)
        }

    @JvmStatic fun keyEvent(sessionId: Int, evdevCode: Int, pressed: Boolean, metaState: Int) =
        sendEvent(ACTION_KEY) {
            putInt("sessionId", sessionId)
            putInt("evdevCode", evdevCode)
            putInt("pressed", if (pressed) 1 else 0)
            putInt("metaState", metaState)
        }

    @JvmStatic fun navBack(sessionId: Int) = sendEvent(ACTION_BACK) { putInt("sessionId", sessionId) }

    @JvmStatic fun fingerScrollEvent(sessionId: Int, phase: Int, x: Float, y: Float, dx: Float, dy: Float) =
        sendEvent(ACTION_FINGER_SCROLL) {
            putInt("sessionId", sessionId)
            putInt("phase", phase)
            putFloat("x", x)
            putFloat("y", y)
            putFloat("dx", dx)
            putFloat("dy", dy)
        }

    @JvmStatic fun pinchEvent(sessionId: Int, phase: Int, x: Float, y: Float, scale: Float) =
        sendEvent(ACTION_PINCH) {
            putInt("sessionId", sessionId)
            putInt("phase", phase)
            putFloat("x", x)
            putFloat("y", y)
            putFloat("scale", scale)
        }

    @JvmStatic fun textEvent(sessionId: Int, text: String) =
        sendEvent(ACTION_TEXT) {
            putInt("sessionId", sessionId)
            putString("text", text)
        }

    @JvmStatic fun focusEvent(sessionId: Int, focused: Boolean) {
        if (focused) focusedAppSessions.add(sessionId) else focusedAppSessions.remove(sessionId)
        sendEvent(ACTION_FOCUS) {
            putInt("sessionId", sessionId)
            putInt("focused", if (focused) 1 else 0)
        }
        syncRawMouseWatch()
    }

    @JvmStatic fun appWindowFocused(): Boolean = focusedAppSessions.isNotEmpty()

    /** Give Portal display 0 back after an Android-app window took top focus. */
    @JvmStatic fun restorePortalFocus() = sendEvent(ACTION_RESTORE_PORTAL)

    /**
     * After Chrome takes top focus, Portal stops receiving mouse events.
     * The shell helper watches the touchpad/mouse nodes so a later move can
     * restore display 0 without a tablet touch.
     */
    @JvmStatic fun setCaptureRawMouseWatch(enabled: Boolean) {
        captureRawMouseWatch = enabled
        syncRawMouseWatch()
    }

    private fun syncRawMouseWatch() = sendEvent(ACTION_RAW_MOUSE_WATCH) {
        putInt("enabled", if (captureRawMouseWatch || focusedAppSessions.isNotEmpty()) 1 else 0)
    }

    @JvmStatic fun syncAppsAndIconsJson(iconsDir: String): String {
        val (bound, _) = awaitService()
        if (bound == null) return queryAppsJson(appContext())
        val json = try {
            bound.exec(ACTION_LIST, Bundle()).getString("json") ?: "[]"
        } catch (error: RemoteException) {
            android.util.Log.w(TAG, "syncAppsAndIconsJson: list failed", error)
            if (service === bound || service?.asBinder()?.isBinderAlive == false) {
                service = null
            }
            return queryAppsJson(appContext())
        }
        try {
            val dir = java.io.File(iconsDir)
            dir.mkdirs()
            val array = org.json.JSONArray(json)
            var exported = 0
            for (index in 0 until array.length()) {
                val pkg = array.getJSONObject(index).optString("package")
                if (pkg.isEmpty() || pkg.contains("..") || !safePackageRegex.matches(pkg)) continue
                val target = java.io.File(dir, "$pkg.png")
                if (target.isFile && target.length() > 0L) continue
                val png = try {
                    bound.exec(ACTION_GET_ICON, Bundle().apply { putString("pkg", pkg) }).getByteArray("png")
                } catch (_: Throwable) {
                    null
                } ?: continue
                if (png.isEmpty()) continue
                val tmp = java.io.File(dir, "$pkg.png.tmp")
                try {
                    tmp.writeBytes(png)
                    if (!tmp.renameTo(target)) {
                        target.delete()
                        tmp.renameTo(target)
                    }
                    exported++
                } catch (_: Throwable) {
                    tmp.delete()
                }
            }
            android.util.Log.i(TAG, "syncAppsAndIconsJson: ${array.length()} apps, exported $exported new icons")
        } catch (error: Throwable) {
            android.util.Log.w(TAG, "syncAppsAndIconsJson: icon sync failed", error)
        }
        return json
    }

    private fun execQuiet(code: Int, args: Bundle) {
        try {
            service?.execOneWay(code, args)
        } catch (error: RemoteException) {
            if (service?.asBinder()?.isBinderAlive == false) {
                service = null
            }
        }
    }

    /**
     * Resolves launcher activity component and friendly label for `pkg`
     * through the shell service, which sees every package.
     */
    private fun resolveAppInfo(bound: IAndroidAppsUserService, pkg: String): Pair<String?, String?> {
        return try {
            val apps = bound.exec(ACTION_LIST, Bundle()).getString("json") ?: return null to null
            val array = org.json.JSONArray(apps)
            for (index in 0 until array.length()) {
                val entry = array.getJSONObject(index)
                if (entry.optString("package") == pkg) {
                    val component = entry.optString("activity").takeIf { it.isNotEmpty() }
                    val label = entry.optString("label").takeIf { it.isNotEmpty() }
                    return component to label
                }
            }
            android.util.Log.i(TAG, "resolveAppInfo($pkg): no match in ${array.length()} entries")
            null to null
        } catch (error: Throwable) {
            android.util.Log.w(TAG, "resolveAppInfo($pkg) failed", error)
            null to null
        }
    }
}

// ---- Wire codes shared by the bridge object and the shell service ----

internal const val ACTION_OPEN = 1
internal const val ACTION_RESIZE = 2
internal const val ACTION_CLOSE = 3
internal const val ACTION_POINTER = 4
internal const val ACTION_SCROLL = 5
internal const val ACTION_TOUCH = 6
internal const val ACTION_KEY = 7
internal const val ACTION_BACK = 8
internal const val ACTION_LIST = 9
internal const val ACTION_FINGER_SCROLL = 10
internal const val ACTION_PINCH = 11
internal const val ACTION_GET_ICON = 12
internal const val ACTION_POLL_SESSIONS = 13
internal const val ACTION_TEXT = 14
internal const val ACTION_CLEAR_ALL = 15
internal const val ACTION_FOCUS = 16
internal const val ACTION_RESTORE_PORTAL = 17
internal const val ACTION_RAW_MOUSE_WATCH = 18
private const val TRANSACTION_EXEC = IBinder.FIRST_CALL_TRANSACTION + 1
private const val TRANSACTION_EXEC_ONEWAY = IBinder.FIRST_CALL_TRANSACTION + 2
private const val TRANSACTION_DESTROY = 16777114 // Reserved by the Shizuku server.

/**
 * Hand-written AIDL equivalent: one `exec` method carrying a [Bundle], plus
 * fire-and-forget `execOneWay` for high-frequency input events.
 * `Surface`, `HardwareBuffer` and other parcelables ride inside the Bundle.
 */
internal interface IAndroidAppsUserService : android.os.IInterface {
    @Throws(RemoteException::class)
    fun exec(code: Int, args: Bundle): Bundle

    @Throws(RemoteException::class)
    fun execOneWay(code: Int, args: Bundle)

    companion object {
        const val DESCRIPTOR = "app.polarbear.IAndroidAppsUserService"
    }

    abstract class Stub : Binder(), IAndroidAppsUserService {
        init {
            attachInterface(this, DESCRIPTOR)
        }

        override fun asBinder(): IBinder = this

        override fun execOneWay(code: Int, args: Bundle) {
            exec(code, args)
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == TRANSACTION_DESTROY) {
                destroy()
                reply?.writeNoException()
                return true
            }
            if (code == TRANSACTION_EXEC_ONEWAY) {
                data.enforceInterface(DESCRIPTOR)
                val execCode = data.readInt()
                val args = data.readBundle(javaClass.classLoader) ?: Bundle()
                try {
                    exec(execCode, args)
                } catch (error: Throwable) {
                    android.util.Log.w("AndroidAppsUserService", "oneway exec($execCode) failed", error)
                }
                return true
            }
            if (code != TRANSACTION_EXEC) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(DESCRIPTOR)
            val execCode = data.readInt()
            val args = data.readBundle(javaClass.classLoader) ?: Bundle()
            var outcome = Bundle()
            var failure: String? = null
            try {
                outcome = exec(execCode, args) ?: Bundle()
            } catch (error: Throwable) {
                failure = error.message ?: "exec failed"
            }
            reply?.writeNoException()
            if (failure != null) {
                // AIDL restricts transacted exceptions to a fixed set.
                reply?.writeException(IllegalStateException(failure))
            } else {
                reply?.writeBundle(outcome)
            }
            return true
        }

        fun destroy() {
            exit()
        }

        abstract fun exit()

        companion object {
            fun asInterface(binder: IBinder): IAndroidAppsUserService =
                binder.queryLocalInterface(DESCRIPTOR) as? IAndroidAppsUserService
                    ?: Proxy(binder)
        }
    }

    private class Proxy(private val remote: IBinder) : IAndroidAppsUserService {
        override fun asBinder(): IBinder = remote

        override fun exec(code: Int, args: Bundle): Bundle {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            return try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeInt(code)
                data.writeBundle(args)
                remote.transact(TRANSACTION_EXEC, data, reply, 0)
                reply.readException()
                reply.readBundle(javaClass.classLoader) ?: Bundle()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        override fun execOneWay(code: Int, args: Bundle) {
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeInt(code)
                data.writeBundle(args)
                remote.transact(TRANSACTION_EXEC_ONEWAY, data, null, IBinder.FLAG_ONEWAY)
            } finally {
                data.recycle()
            }
        }
    }
}

/**
 * Runs as uid 2000 (`shell`) inside the Shizuku user service process. Other
 * apps' content on a VirtualDisplay and input injection into it need exactly
 * the privileges this uid has (this is scrcpy's model, minus the video encode).
 */
internal class AndroidAppsUserService : IAndroidAppsUserService.Stub {
    private class FingerScrollState(var downTime: Long, var x: Float, var y: Float)
    private class PinchState(var downTime: Long, var cx: Float, var cy: Float, var lastScale: Float)
    private class WatchState(
        val openedAtMs: Long,
        var seenVisible: Boolean = false,
        var emptyChecks: Int = 0,
        var lastPkg: String? = null,
    )

    private val context: Context?
    private val displays = ConcurrentHashMap<Int, VirtualDisplay>()
    private val watchStates = ConcurrentHashMap<Int, WatchState>()
    private val labelCache = ConcurrentHashMap<String, String>()
    private val pointerDownTimes = ConcurrentHashMap<Int, Long>()
    private val pointerHovering = ConcurrentHashMap<Int, Boolean>()
    private val touchDownTimes = ConcurrentHashMap<Int, Long>()
    private val touchPointers = ConcurrentHashMap<Int, LinkedHashMap<Int, Pair<Float, Float>>>()
    private val fingerScrolls = ConcurrentHashMap<Int, FingerScrollState>()
    private val pinches = ConcurrentHashMap<Int, PinchState>()
    private val cachedShellContext: Context by lazy {
        val base = context ?: throw IllegalStateException("UserService context missing")
        try {
            base.createPackageContext(
                "com.android.shell",
                Context.CONTEXT_IGNORE_SECURITY,
            )
        } catch (error: Throwable) {
            android.util.Log.w("AndroidAppsUserService", "shell package context failed", error)
            base
        }
    }
    private val cachedDisplayManager: DisplayManager by lazy {
        cachedShellContext.getSystemService(DisplayManager::class.java)
    }
    private val cachedInputManager: android.hardware.input.InputManager by lazy {
        cachedShellContext.getSystemService(android.hardware.input.InputManager::class.java)
    }
    private val virtualKcm: android.view.KeyCharacterMap by lazy {
        android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD)
    }
    @Volatile private var atmService: Any? = null
    @Volatile private var atmQueryFailed = false
    private val restoreThread = HandlerThread("portal-focus-restore").also { it.start() }
    private val restoreHandler = Handler(restoreThread.looper)
    private val restorePortalFocus = Runnable { moveDisplayToTop(Display.DEFAULT_DISPLAY) }
    @Volatile private var rawMouseWatch = false
    private val rawMouseStreams = mutableListOf<FileInputStream>()
    private var lastRawMouseRestoreMs = 0L
    private var rawMouseArmAtMs = 0L
    private var rawMouseWatchThread: Thread? = null

    private companion object {
        const val AXIS_GESTURE_SCROLL_X_DISTANCE = 50
        const val AXIS_GESTURE_SCROLL_Y_DISTANCE = 51
        const val AXIS_GESTURE_PINCH_SCALE_FACTOR = 52
        const val AXIS_GESTURE_SWIPE_FINGER_COUNT = 53
        const val CLASSIFICATION_TWO_FINGER_SWIPE = 3
        const val CLASSIFICATION_PINCH = 5
        const val PINCH_INITIAL_HALF_SPAN = 250f

        val setDisplayIdMethod: java.lang.reflect.Method? by lazy {
            try {
                InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
            } catch (error: Throwable) {
                android.util.Log.w("AndroidAppsUserService", "InputEvent.setDisplayId unavailable", error)
                null
            }
        }

        val injectInputEventMethod: java.lang.reflect.Method? by lazy {
            try {
                android.hardware.input.InputManager::class.java.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType,
                )
            } catch (error: Throwable) {
                android.util.Log.w("AndroidAppsUserService", "InputManager.injectInputEvent unavailable", error)
                null
            }
        }

        val setActionButtonMethod: java.lang.reflect.Method? by lazy {
            try {
                MotionEvent::class.java.getMethod("setActionButton", Int::class.javaPrimitiveType)
            } catch (error: Throwable) {
                android.util.Log.w("AndroidAppsUserService", "MotionEvent.setActionButton unavailable", error)
                null
            }
        }

        val obtainClassifiedMethod: java.lang.reflect.Method? by lazy {
            try {
                MotionEvent::class.java.getMethod(
                    "obtain",
                    java.lang.Long.TYPE,
                    java.lang.Long.TYPE,
                    Integer.TYPE,
                    Integer.TYPE,
                    Array<MotionEvent.PointerProperties>::class.java,
                    Array<MotionEvent.PointerCoords>::class.java,
                    Integer.TYPE,
                    Integer.TYPE,
                    java.lang.Float.TYPE,
                    java.lang.Float.TYPE,
                    Integer.TYPE,
                    Integer.TYPE,
                    Integer.TYPE,
                    Integer.TYPE,
                    Integer.TYPE,
                    Integer.TYPE,
                )
            } catch (error: Throwable) {
                android.util.Log.w("AndroidAppsUserService", "16-arg MotionEvent.obtain unavailable", error)
                null
            }
        }
    }

    constructor() {
        context = null
        reapOrphanUserServices()
    }

    constructor(context: Context) {
        this.context = context
        reapOrphanUserServices()
    }

    override fun exit() {
        setRawMouseWatch(false)
        displays.values.forEach { runCatching { it.release() } }
        displays.clear()
        System.exit(0)
    }

    @Synchronized
    private fun setRawMouseWatch(enabled: Boolean) {
        if (enabled == rawMouseWatch) return
        rawMouseWatch = enabled
        rawMouseArmAtMs = if (enabled) SystemClock.uptimeMillis() + 400L else 0L
        if (!enabled) {
            rawMouseStreams.forEach { runCatching { it.close() } }
            rawMouseStreams.clear()
            rawMouseWatchThread?.interrupt()
            rawMouseWatchThread = null
            return
        }
        rawMouseWatchThread = Thread({
            while (rawMouseWatch) {
                val devices = pointerInputDevices()
                val readers = devices.mapNotNull { path ->
                    runCatching { FileInputStream(path) }.getOrNull()
                }
                synchronized(this) {
                    rawMouseStreams.clear()
                    rawMouseStreams.addAll(readers)
                }
                if (readers.isEmpty()) {
                    try {
                        Thread.sleep(500)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                android.util.Log.i("AndroidAppsUserService", "raw mouse watch devices=$devices")
                val threads = readers.mapIndexed { index, stream ->
                    Thread({ readRawMouse(stream) }, "portal-raw-mouse-$index").also { it.start() }
                }
                threads.forEach { runCatching { it.join() } }
            }
        }, "portal-raw-mouse").also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun pointerInputDevices(): List<String> {
        return try {
            val proc = ProcessBuilder("getevent", "-pl").redirectErrorStream(true).start()
            val text = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            val devices = mutableListOf<String>()
            var path: String? = null
            var name = ""
            var relative = false
            fun consider() {
                val current = path ?: return
                val lower = name.lowercase()
                if (lower.contains("touchscreen") || lower.contains("pen")) return
                if (relative || lower.contains("touchpad") || lower.contains("mouse") || lower.contains("trackpad")) {
                    devices += current
                }
            }
            for (line in text.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("add device") && trimmed.contains("/dev/input/event")) {
                    consider()
                    path = trimmed.substringAfter(": ").trim()
                    name = ""
                    relative = false
                } else if (trimmed.startsWith("name:")) {
                    name = trimmed.substringAfter("name:").trim().trim('"')
                } else if (trimmed.contains("REL_X") || trimmed.contains("REL_Y")) {
                    relative = true
                }
            }
            consider()
            devices
        } catch (error: Throwable) {
            android.util.Log.w("AndroidAppsUserService", "raw mouse scan failed", error)
            listOf("/dev/input/event8")
        }
    }

    private fun readRawMouse(stream: FileInputStream) {
        val packet = ByteArray(24)
        val buffer = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        var lastX = Int.MIN_VALUE
        var lastY = Int.MIN_VALUE
        try {
            while (rawMouseWatch) {
                var read = 0
                while (read < packet.size) {
                    val n = stream.read(packet, read, packet.size - read)
                    if (n < 0) return
                    read += n
                }
                buffer.clear()
                buffer.position(16)
                val type = buffer.short.toInt() and 0xffff
                val code = buffer.short.toInt() and 0xffff
                val value = buffer.int
                val moved = when {
                    type == 2 && (code == 0 || code == 1) && value != 0 -> true // REL_X/REL_Y
                    type == 3 && (code == 0 || code == 0x35) -> {
                        val movedX = lastX != Int.MIN_VALUE && abs(value - lastX) >= 2
                        lastX = value
                        movedX
                    }
                    type == 3 && (code == 1 || code == 0x36) -> {
                        val movedY = lastY != Int.MIN_VALUE && abs(value - lastY) >= 2
                        lastY = value
                        movedY
                    }
                    type == 1 && value != 0 && (code == 0x110 || code == 0x111 || code == 0x14a) -> true
                    else -> false
                }
                if (moved) onRawMouseActivity()
            }
        } catch (_: Throwable) {
            // Stream closed when the watch stops or the device disappears.
        }
    }

    @Synchronized
    private fun onRawMouseActivity() {
        if (!rawMouseWatch) return
        val now = SystemClock.uptimeMillis()
        // The click that dropped capture is still on the touchpad. Ignore that
        // press so Chrome can keep top-resumed while the user types.
        if (now < rawMouseArmAtMs) return
        if (now - lastRawMouseRestoreMs < 150L) return
        lastRawMouseRestoreMs = now
        android.util.Log.i("AndroidAppsUserService", "raw mouse restore Portal")
        restoreHandler.removeCallbacks(restorePortalFocus)
        restoreHandler.post(restorePortalFocus)
    }

    /** Previous Portal PIDs can leave Shizuku helpers alive, with their VirtualDisplays. */
    private fun reapOrphanUserServices() {
        val self = android.os.Process.myPid()
        try {
            val proc = ProcessBuilder("pidof", "app.polarbear:android-apps")
                .redirectErrorStream(true)
                .start()
            val text = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            text.trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }
                .filter { it > 0 && it != self }
                .forEach { pid ->
                    try {
                        android.system.Os.kill(pid, android.system.OsConstants.SIGKILL)
                        android.util.Log.i("AndroidAppsUserService", "killed orphan android-apps pid=$pid")
                    } catch (error: Throwable) {
                        android.util.Log.w("AndroidAppsUserService", "could not kill orphan pid=$pid", error)
                    }
                }
        } catch (error: Throwable) {
            android.util.Log.w("AndroidAppsUserService", "orphan reap failed", error)
        }
    }

    /**
     * A context owned by uid 2000 (`com.android.shell`). DisplayManagerService
     * rejects `createVirtualDisplay` when the package name does not belong to
     * the calling uid, and the Shizuku-provided context carries Portal's
     * package — this is what scrcpy's FakeContext works around.
     */
    private fun shellContext(): Context = cachedShellContext

    private fun displayManager(): DisplayManager = cachedDisplayManager

    private fun inputManager(): android.hardware.input.InputManager = cachedInputManager

    // scrcpy's flag set for a trusted, self-contained display (see
    // scrcpy NewDisplayCapture.startNew), minus ROTATES_WITH_CONTENT so
    // orientation-locked apps do not rotate inside an unrotated ImageReader,
    // plus DESTROY_CONTENT_ON_REMOVAL so tasks are torn down on close.
    // OWN_FOCUS lets the app keep a focused window on its VirtualDisplay.
    // Top-focus stealing stays enabled so Chrome can become top-resumed and
    // show omnibox suggestions. Portal takes display 0 back when the Linux
    // desktop is used again, which also restores pointer capture.
    private val baseFlags =
        DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
            (1 shl 6) or // SUPPORTS_TOUCH
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            (1 shl 8) or // DESTROY_CONTENT_ON_REMOVAL
            (1 shl 10) or // TRUSTED
            (1 shl 11) or // OWN_DISPLAY_GROUP
            (1 shl 12) or // ALWAYS_UNLOCKED
            (1 shl 13) or // TOUCH_FEEDBACK_DISABLED
            (1 shl 14) // OWN_FOCUS

    private val trustedOnlyFlags =
        (1 shl 10) or // TRUSTED
            (1 shl 11) or // OWN_DISPLAY_GROUP
            (1 shl 12) or // ALWAYS_UNLOCKED
            (1 shl 13) or // TOUCH_FEEDBACK_DISABLED
            (1 shl 14) // OWN_FOCUS

    private val minimalDisplayFlags =
        DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY

    private val flags = baseFlags

    override fun exec(code: Int, args: Bundle): Bundle {
        val out = Bundle()
        when (code) {
            ACTION_CLEAR_ALL -> {
                reapOrphanUserServices()
                val count = displays.size
                displays.values.forEach { runCatching { it.release() } }
                displays.clear()
                watchStates.clear()
                pointerDownTimes.clear()
                pointerHovering.clear()
                touchDownTimes.clear()
                touchPointers.clear()
                fingerScrolls.clear()
                pinches.clear()
                setRawMouseWatch(false)
                if (count > 0) {
                    android.util.Log.i("AndroidAppsUserService", "cleared $count orphaned virtual display(s)")
                }
                moveDisplayToTop(Display.DEFAULT_DISPLAY)
                out.putInt("status", 0)
            }
            ACTION_OPEN -> {
                val sessionId = args.getInt("sessionId")
                displays.remove(sessionId)?.let { runCatching { it.release() } }
                android.util.Log.i("AndroidAppsUserService", "open: session=$sessionId size=${args.getInt("width")}x${args.getInt("height")} dpi=${args.getInt("dpi")} component=${args.getString("component")}")
                val width = args.getInt("width")
                val height = args.getInt("height")
                val dpi = args.getInt("dpi")
                val pkg = args.getString("pkg") ?: return out.also { it.putInt("status", -1) }
                @Suppress("DEPRECATION")
                val surface = args.getParcelable<android.view.Surface>("surface")
                if (surface == null || width <= 0 || height <= 0) {
                    return out.also { it.putInt("status", -2) }
                }
                try {
                    val manager = displayManager()
                    val name = "portal-aapp-$sessionId"
                    val display = createDisplay(manager, name, width, height, dpi, surface, flags)
                        ?: return out.also { it.putInt("status", -3) }
                    displays[sessionId] = display
                    val displayId = display.display.displayId
                    out.putInt("displayId", displayId)
                    val component = args.getString("component")
                        ?.takeIf { it.isNotEmpty() }
                        ?: resolveComponent(pkg)
                    if (component != null && launch(component, displayId)) {
                        watchStates[sessionId] = WatchState(SystemClock.uptimeMillis(), lastPkg = pkg)
                        // Launching onto a trusted display can move it above
                        // display 0 and drop pointer capture. Give Portal
                        // display 0 back until the Wayland window takes
                        // keyboard focus, which raises the app for Chrome.
                        scheduleRestorePortalFocus()
                        out.putInt("status", 0)
                    } else {
                        displays.remove(sessionId)?.release()
                        out.putInt("status", -4)
                    }
                } catch (error: Throwable) {
                    android.util.Log.w("AndroidAppsUserService", "open failed", error)
                    displays.remove(sessionId)?.release()
                    watchStates.remove(sessionId)
                    out.putInt("status", -5)
                }
            }
            ACTION_RESIZE -> {
                val display = displays[args.getInt("sessionId")]
                if (display == null) {
                    out.putInt("status", -1)
                } else {
                    try {
                        val width = args.getInt("width")
                        val height = args.getInt("height")
                        val dpi = args.getInt("dpi")
                        @Suppress("DEPRECATION")
                        val newSurface = args.getParcelable<android.view.Surface>("surface")
                        display.resize(width, height, dpi)
                        if (newSurface != null) {
                            display.setSurface(newSurface)
                        }
                        out.putInt("status", 0)
                    } catch (error: Throwable) {
                        android.util.Log.w("AndroidAppsUserService", "resize failed", error)
                        out.putInt("status", -2)
                    }
                }
            }
            ACTION_CLOSE -> {
                val sessionId = args.getInt("sessionId")
                displays.remove(sessionId)?.release()
                watchStates.remove(sessionId)
                pointerDownTimes.remove(sessionId)
                pointerHovering.remove(sessionId)
                touchDownTimes.remove(sessionId)
                touchPointers.remove(sessionId)
                fingerScrolls.remove(sessionId)
                pinches.remove(sessionId)
                moveDisplayToTop(Display.DEFAULT_DISPLAY)
                out.putInt("status", 0)
            }
            ACTION_POINTER -> {
                val sessionId = args.getInt("sessionId")
                val displayId = displayIdFor(sessionId) ?: return out
                val action = args.getInt("action")
                val x = args.getFloat("x")
                val y = args.getFloat("y")
                val button = args.getInt("button")
                val buttons = args.getInt("buttons")
                val now = SystemClock.uptimeMillis()
                // Chromium WebContents (EventForwarder) ignores mouse clicks
                // unless ACTION_BUTTON_PRESS/RELEASE with setActionButton bracket
                // the press/release, and hover state stays paired with ENTER/EXIT.
                when (action) {
                    MotionEvent.ACTION_DOWN -> {
                        if (pointerHovering.remove(sessionId) == true) {
                            injectMouseEvent(displayId, now, now, MotionEvent.ACTION_HOVER_EXIT, x, y, 0)
                        }
                        pointerDownTimes[sessionId] = now
                        val actionBtn = if (button != 0) button else buttons
                        injectMouseEvent(displayId, now, now, MotionEvent.ACTION_DOWN, x, y, buttons)
                        injectMouseEvent(displayId, now, now, MotionEvent.ACTION_BUTTON_PRESS, x, y, buttons, actionBtn)
                    }
                    MotionEvent.ACTION_BUTTON_PRESS -> {
                        val downTime = pointerDownTimes[sessionId] ?: now
                        val actionBtn = if (button != 0) button else buttons
                        injectMouseEvent(displayId, downTime, now, MotionEvent.ACTION_BUTTON_PRESS, x, y, buttons, actionBtn)
                    }
                    MotionEvent.ACTION_BUTTON_RELEASE -> {
                        val downTime = pointerDownTimes[sessionId] ?: now
                        injectMouseEvent(displayId, downTime, now, MotionEvent.ACTION_BUTTON_RELEASE, x, y, buttons, button)
                    }
                    MotionEvent.ACTION_UP -> {
                        val downTime = pointerDownTimes.remove(sessionId) ?: now
                        val actionBtn = if (button != 0) button else MotionEvent.BUTTON_PRIMARY
                        injectMouseEvent(displayId, downTime, now, MotionEvent.ACTION_BUTTON_RELEASE, x, y, 0, actionBtn)
                        injectMouseEvent(displayId, downTime, now, MotionEvent.ACTION_UP, x, y, 0)
                        injectMouseEvent(displayId, now, now, MotionEvent.ACTION_HOVER_ENTER, x, y, 0)
                        pointerHovering[sessionId] = true
                    }
                    MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_MOVE -> {
                        if (buttons != 0) {
                            val downTime = pointerDownTimes[sessionId] ?: now
                            injectMouseEvent(displayId, downTime, now, MotionEvent.ACTION_MOVE, x, y, buttons)
                        } else {
                            if (pointerHovering.put(sessionId, true) != true) {
                                injectMouseEvent(displayId, now, now, MotionEvent.ACTION_HOVER_ENTER, x, y, 0)
                            }
                            injectMouseEvent(displayId, now, now, MotionEvent.ACTION_HOVER_MOVE, x, y, 0)
                        }
                    }
                    MotionEvent.ACTION_HOVER_EXIT -> {
                        if (pointerHovering.remove(sessionId) == true) {
                            injectMouseEvent(displayId, now, now, MotionEvent.ACTION_HOVER_EXIT, x, y, 0)
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        val downTime = pointerDownTimes.remove(sessionId) ?: now
                        injectMouseEvent(displayId, downTime, now, MotionEvent.ACTION_CANCEL, x, y, 0)
                    }
                }
                // Do not restore Portal on the click that focuses the app.
                // Chrome needs to stay top-resumed for omnibox suggestions;
                // the Linux desktop takes focus back on the next desktop input.
            }
            ACTION_SCROLL -> {
                val displayId = displayIdFor(args.getInt("sessionId")) ?: return out
                val coords = MotionEvent.PointerCoords().apply {
                    x = args.getFloat("x")
                    y = args.getFloat("y")
                    setAxisValue(MotionEvent.AXIS_HSCROLL, args.getFloat("hscroll"))
                    setAxisValue(MotionEvent.AXIS_VSCROLL, args.getFloat("vscroll"))
                }
                val properties = MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_MOUSE
                }
                val now = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(
                    now,
                    now,
                    MotionEvent.ACTION_SCROLL,
                    1,
                    arrayOf(properties),
                    arrayOf(coords),
                    0,
                    0,
                    1f,
                    1f,
                    0,
                    0,
                    InputDevice.SOURCE_MOUSE,
                    0,
                )
                inject(event, displayId)
                event.recycle()
            }
            ACTION_TOUCH -> {
                val sessionId = args.getInt("sessionId")
                val displayId = displayIdFor(sessionId) ?: return out
                val action = args.getInt("action")
                val pointerId = args.getInt("pointerId")
                val x = args.getFloat("x")
                val y = args.getFloat("y")
                val now = SystemClock.uptimeMillis()
                val pointers = touchPointers.getOrPut(sessionId) { LinkedHashMap() }
                synchronized(pointers) {
                    when (action) {
                        MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                            if (action == MotionEvent.ACTION_DOWN || pointers.isEmpty()) {
                                pointers.clear()
                                touchDownTimes[sessionId] = now
                            }
                            pointers[pointerId] = x to y
                            val idx = pointers.keys.indexOf(pointerId).coerceAtLeast(0)
                            val resolved = if (pointers.size == 1) {
                                MotionEvent.ACTION_DOWN
                            } else {
                                MotionEvent.ACTION_POINTER_DOWN or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                            }
                            val downTime = touchDownTimes[sessionId] ?: now
                            injectTouchPointers(pointers, downTime, now, resolved, displayId)
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (pointers.isEmpty()) return out
                            pointers[pointerId] = x to y
                            val downTime = touchDownTimes[sessionId] ?: now
                            injectTouchPointers(pointers, downTime, now, MotionEvent.ACTION_MOVE, displayId)
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                            if (!pointers.containsKey(pointerId)) return out
                            pointers[pointerId] = x to y
                            val idx = pointers.keys.indexOf(pointerId).coerceAtLeast(0)
                            val resolved = if (pointers.size == 1) {
                                MotionEvent.ACTION_UP
                            } else {
                                MotionEvent.ACTION_POINTER_UP or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                            }
                            val downTime = touchDownTimes[sessionId] ?: now
                            injectTouchPointers(pointers, downTime, now, resolved, displayId)
                            pointers.remove(pointerId)
                            if (pointers.isEmpty()) {
                                touchDownTimes.remove(sessionId)
                            }
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            if (pointers.isNotEmpty()) {
                                val downTime = touchDownTimes[sessionId] ?: now
                                injectTouchPointers(pointers, downTime, now, MotionEvent.ACTION_CANCEL, displayId)
                                pointers.clear()
                            }
                            touchDownTimes.remove(sessionId)
                        }
                    }
                }
            }
            ACTION_KEY -> {
                val displayId = displayIdFor(args.getInt("sessionId")) ?: return out
                val keyCode = EvdevKeycodes.toAndroid(args.getInt("evdevCode"))
                if (keyCode == 0) return out
                val now = SystemClock.uptimeMillis()
                val event = KeyEvent(
                    now,
                    now,
                    if (args.getInt("pressed") != 0) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP,
                    keyCode,
                    0,
                    args.getInt("metaState"),
                )
                event.source = InputDevice.SOURCE_KEYBOARD
                inject(event, displayId)
            }
            ACTION_BACK -> {
                val displayId = displayIdFor(args.getInt("sessionId")) ?: return out
                val now = SystemClock.uptimeMillis()
                val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0)
                down.source = InputDevice.SOURCE_KEYBOARD
                inject(down, displayId)
                val up = KeyEvent(
                    now,
                    SystemClock.uptimeMillis(),
                    KeyEvent.ACTION_UP,
                    KeyEvent.KEYCODE_BACK,
                    0,
                )
                up.source = InputDevice.SOURCE_KEYBOARD
                inject(up, displayId)
            }
            ACTION_LIST -> {
                // Shell uid sees every package; the app side falls back to its
                // own filtered PackageManager when this is unavailable.
                out.putString("json", AndroidAppsBridge.queryAppsJson(context))
            }
            ACTION_GET_ICON -> {
                val pkg = args.getString("pkg") ?: return out
                extractAppIconPng(pkg)?.let { out.putByteArray("png", it) }
            }
            ACTION_POLL_SESSIONS -> {
                val closedIds = ArrayList<Int>()
                val titles = Bundle()
                val now = SystemClock.uptimeMillis()
                for ((sessionId, display) in displays) {
                    val state = watchStates[sessionId] ?: continue
                    val displayId = try {
                        display.display.displayId
                    } catch (_: Throwable) {
                        continue
                    }
                    val topPkg = visibleTopPackageOnDisplay(displayId)
                    if (topPkg != null) {
                        state.seenVisible = true
                        state.emptyChecks = 0
                        if (topPkg != state.lastPkg) {
                            state.lastPkg = topPkg
                            titles.putString(sessionId.toString(), appLabelFor(topPkg))
                        }
                    } else if (state.seenVisible || (now - state.openedAtMs > 6000L)) {
                        state.emptyChecks++
                        if (state.emptyChecks >= 2) {
                            closedIds.add(sessionId)
                        }
                    }
                }
                if (closedIds.isNotEmpty()) {
                    out.putIntArray("closedIds", closedIds.toIntArray())
                }
                if (!titles.isEmpty) {
                    out.putBundle("titles", titles)
                }
            }
            ACTION_TEXT -> {
                val displayId = displayIdFor(args.getInt("sessionId")) ?: return out
                val text = args.getString("text") ?: return out
                if (text.isNotEmpty()) {
                    injectUnicodeText(text, displayId)
                }
            }
            ACTION_FOCUS -> {
                val sessionId = args.getInt("sessionId")
                val focused = args.getInt("focused") != 0
                val displayId = displayIdFor(sessionId)
                if (focused && displayId != null) {
                    // Chrome gates omnibox suggestions on top-resumed. Focus
                    // the app display while its Wayland window has keyboard.
                    restoreHandler.removeCallbacks(restorePortalFocus)
                    moveDisplayToTop(displayId)
                } else {
                    scheduleRestorePortalFocus()
                }
            }
            ACTION_RESTORE_PORTAL -> {
                scheduleRestorePortalFocus()
                out.putInt("status", 0)
            }
            ACTION_RAW_MOUSE_WATCH -> {
                setRawMouseWatch(args.getInt("enabled") != 0)
                out.putInt("status", 0)
            }
            ACTION_FINGER_SCROLL -> {
                val sessionId = args.getInt("sessionId")
                val displayId = displayIdFor(sessionId) ?: return out
                val phase = args.getInt("phase")
                val cursorX = args.getFloat("x")
                val cursorY = args.getFloat("y")
                val dx = args.getFloat("dx")
                val dy = args.getFloat("dy")
                val now = SystemClock.uptimeMillis()
                when (phase) {
                    0 -> {
                        var state = fingerScrolls[sessionId]
                        if (state == null) {
                            val downTime = (now - 1L).coerceAtLeast(0L)
                            state = FingerScrollState(downTime = downTime, x = cursorX, y = cursorY)
                            fingerScrolls[sessionId] = state
                            injectFingerScrollEvent(
                                downTime,
                                downTime,
                                MotionEvent.ACTION_DOWN,
                                state.x,
                                state.y,
                                0f,
                                0f,
                                displayId,
                            )
                        }
                        state.x -= dx
                        state.y -= dy
                        injectFingerScrollEvent(
                            state.downTime,
                            now,
                            MotionEvent.ACTION_MOVE,
                            state.x,
                            state.y,
                            dx,
                            dy,
                            displayId,
                        )
                    }
                    1 -> {
                        val state = fingerScrolls.remove(sessionId) ?: return out
                        injectFingerScrollEvent(
                            state.downTime,
                            now,
                            MotionEvent.ACTION_UP,
                            state.x,
                            state.y,
                            0f,
                            0f,
                            displayId,
                        )
                    }
                    2 -> {
                        val state = fingerScrolls.remove(sessionId) ?: return out
                        injectFingerScrollEvent(
                            state.downTime,
                            now,
                            MotionEvent.ACTION_CANCEL,
                            state.x,
                            state.y,
                            0f,
                            0f,
                            displayId,
                        )
                    }
                }
            }
            ACTION_PINCH -> {
                val sessionId = args.getInt("sessionId")
                val displayId = displayIdFor(sessionId) ?: return out
                val phase = args.getInt("phase")
                val x = args.getFloat("x")
                val y = args.getFloat("y")
                val scale = args.getFloat("scale")
                val now = SystemClock.uptimeMillis()
                when (phase) {
                    0 -> {
                        val downTime = (now - 1L).coerceAtLeast(0L)
                        val state = PinchState(downTime = downTime, cx = x, cy = y, lastScale = 1f)
                        pinches[sessionId] = state
                        injectPinchEventsBegin(state, displayId)
                    }
                    1 -> {
                        var state = pinches[sessionId]
                        if (state == null) {
                            val downTime = (now - 1L).coerceAtLeast(0L)
                            state = PinchState(downTime = downTime, cx = x, cy = y, lastScale = 1f)
                            pinches[sessionId] = state
                            injectPinchEventsBegin(state, displayId)
                        }
                        val safeScale = scale.coerceIn(0.05f, 20f)
                        val stepFactor = (safeScale / state.lastScale).coerceIn(0.2f, 5f)
                        state.lastScale = safeScale
                        val halfSpan = (PINCH_INITIAL_HALF_SPAN * safeScale).coerceIn(10f, 1200f)
                        injectPinchTwoPointers(
                            state.downTime,
                            now,
                            MotionEvent.ACTION_MOVE,
                            state.cx,
                            state.cy,
                            halfSpan,
                            stepFactor,
                            displayId,
                        )
                    }
                    2 -> {
                        val state = pinches.remove(sessionId) ?: return out
                        val halfSpan = (PINCH_INITIAL_HALF_SPAN * state.lastScale).coerceIn(10f, 1200f)
                        injectPinchTwoPointers(
                            state.downTime,
                            now,
                            MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                            state.cx,
                            state.cy,
                            halfSpan,
                            1f,
                            displayId,
                        )
                        injectPinchOnePointer(
                            state.downTime,
                            now,
                            MotionEvent.ACTION_UP,
                            state.cx - halfSpan,
                            state.cy,
                            1f,
                            displayId,
                        )
                    }
                    3 -> {
                        val state = pinches.remove(sessionId) ?: return out
                        val halfSpan = (PINCH_INITIAL_HALF_SPAN * state.lastScale).coerceIn(10f, 1200f)
                        injectPinchTwoPointers(
                            state.downTime,
                            now,
                            MotionEvent.ACTION_CANCEL,
                            state.cx,
                            state.cy,
                            halfSpan,
                            1f,
                            displayId,
                        )
                    }
                }
            }
        }
        return out
    }

    private fun displayIdFor(sessionId: Int): Int? = displays[sessionId]?.display?.displayId

    private fun systemService(serviceName: String, stubClass: String): Any? = try {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, serviceName) as android.os.IBinder
        Class.forName(stubClass)
            .getMethod("asInterface", android.os.IBinder::class.java)
            .invoke(null, binder)
    } catch (error: Throwable) {
        android.util.Log.w("AndroidAppsUserService", "$stubClass unavailable", error)
        null
    }

    private fun systemMethod(className: String, name: String, vararg args: Class<*>): java.lang.reflect.Method? = try {
        Class.forName(className).getMethod(name, *args)
    } catch (_: NoSuchMethodException) {
        android.util.Log.i("AndroidAppsUserService", "$name not present on API ${android.os.Build.VERSION.SDK_INT}")
        null
    } catch (error: Throwable) {
        android.util.Log.w("AndroidAppsUserService", "$name unavailable", error)
        null
    }

    private val windowManagerService: Any? by lazy { systemService("window", "android.view.IWindowManager\$Stub") }
    private val activityTaskManager: Any? by lazy { systemService("activity_task", "android.app.IActivityTaskManager\$Stub") }
    private val moveDisplayToTopMethod by lazy { systemMethod("android.view.IWindowManager", "moveDisplayToTopIfAllowed", Integer.TYPE) }
    private val getFocusedDisplayIdMethod by lazy { systemMethod("android.view.IWindowManager", "getFocusedDisplayId") }
    private val focusTopTaskMethod by lazy { systemMethod("android.app.IActivityTaskManager", "focusTopTask", Integer.TYPE) }
    private val setFocusedTaskMethod by lazy { systemMethod("android.app.IActivityTaskManager", "setFocusedTask", Integer.TYPE) }
    private val getFocusedRootTaskInfoMethod by lazy { systemMethod("android.app.IActivityTaskManager", "getFocusedRootTaskInfo") }

    private fun scheduleRestorePortalFocus() {
        restoreHandler.removeCallbacks(restorePortalFocus)
        restoreHandler.post(restorePortalFocus)
        restoreHandler.postDelayed(restorePortalFocus, 250)
        restoreHandler.postDelayed(restorePortalFocus, 700)
    }

    private fun moveDisplayToTop(displayId: Int) {
        try {
            val atm = activityTaskManager
            val focus = focusTopTaskMethod
            if (atm != null && focus != null) {
                focus.invoke(atm, displayId)
                android.util.Log.i("AndroidAppsUserService", "focusTopTask($displayId)")
            }
        } catch (error: Throwable) {
            android.util.Log.w(
                "AndroidAppsUserService",
                "focusTopTask($displayId) failed",
                error.cause ?: error,
            )
        }
        try {
            val wm = windowManagerService
            val moveMethod = moveDisplayToTopMethod
            if (wm != null && moveMethod != null) {
                moveMethod.invoke(wm, displayId)
                android.util.Log.i("AndroidAppsUserService", "moveDisplayToTop($displayId)")
            }
        } catch (error: Throwable) {
            android.util.Log.w(
                "AndroidAppsUserService",
                "moveDisplayToTop($displayId) failed",
                error.cause ?: error,
            )
        }
        if (displayId == Display.DEFAULT_DISPLAY) {
            focusPortalTask()
        }
        val getFocused = getFocusedDisplayIdMethod
        if (getFocused != null) {
            try {
                val wm = windowManagerService
                val focused = if (wm != null) getFocused.invoke(wm) as? Int else null
                if (focused != null) {
                    android.util.Log.i(
                        "AndroidAppsUserService",
                        "focusedDisplay=$focused after moving $displayId",
                    )
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun focusPortalTask() {
        try {
            val atm = activityTaskManager ?: return
            val info = getFocusedRootTaskInfoMethod?.invoke(atm) ?: return
            val taskId = info.javaClass.getField("taskId").getInt(info)
            val displayId = try {
                info.javaClass.getField("displayId").getInt(info)
            } catch (_: Throwable) {
                Display.DEFAULT_DISPLAY
            }
            if (displayId != Display.DEFAULT_DISPLAY) return
            setFocusedTaskMethod?.invoke(atm, taskId)
            android.util.Log.i("AndroidAppsUserService", "setFocusedTask($taskId)")
        } catch (error: Throwable) {
            android.util.Log.w(
                "AndroidAppsUserService",
                "setFocusedTask for Portal failed",
                error.cause ?: error,
            )
        }
    }

    /** `am start` needs a component; resolves the launcher activity as shell. */
    private fun resolveComponent(pkg: String): String? = try {
        val manager = shellContext().packageManager
        manager.getLaunchIntentForPackage(pkg)?.component?.flattenToString() ?: manager
            .queryIntentActivities(
                android.content.Intent(android.content.Intent.ACTION_MAIN)
                    .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                    .setPackage(pkg),
                0,
            )
            .firstOrNull()
            ?.let { ComponentName(pkg, it.activityInfo.name).flattenToString() }
    } catch (error: Throwable) {
        android.util.Log.w("AndroidAppsUserService", "resolveComponent($pkg) failed", error)
        null
    }

    private fun launch(component: String, displayId: Int): Boolean {
        return try {
            val process = Runtime.getRuntime().exec(
                arrayOf("am", "start", "--display", displayId.toString(), "-n", component),
            )
            val exit = process.waitFor()
            val output = process.inputStream.readBytes().decodeToString()
            android.util.Log.i("AndroidAppsUserService", "am start $component on $displayId: exit=$exit $output")
            exit == 0
        } catch (error: Throwable) {
            android.util.Log.w("AndroidAppsUserService", "am start failed for $component", error)
            false
        }
    }

    private fun injectMouseEvent(
        displayId: Int,
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float,
        buttons: Int,
        actionButton: Int = 0,
    ) {
        val properties = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        }
        val coords = MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = if (buttons != 0 || action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_BUTTON_PRESS) 1f else 0f
        }
        val event = MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            1,
            arrayOf(properties),
            arrayOf(coords),
            0,
            buttons,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_MOUSE,
            0,
        )
        if ((action == MotionEvent.ACTION_BUTTON_PRESS || action == MotionEvent.ACTION_BUTTON_RELEASE) && actionButton != 0) {
            try {
                setActionButtonMethod?.invoke(event, actionButton)
            } catch (error: Throwable) {
                android.util.Log.w("AndroidAppsUserService", "setActionButton($actionButton) failed", error)
            }
        }
        inject(event, displayId)
        event.recycle()
    }

    private fun inject(event: InputEvent, displayId: Int) {
        try {
            setDisplayIdMethod?.invoke(event, displayId)
        } catch (error: Throwable) {
            android.util.Log.w("AndroidAppsUserService", "setDisplayId failed", error)
        }
        try {
            injectInputEventMethod?.invoke(cachedInputManager, event, 0) // INJECT_INPUT_EVENT_MODE_ASYNC
        } catch (error: Throwable) {
            android.util.Log.w("AndroidAppsUserService", "injectInputEvent failed", error)
        }
    }

    private fun injectTouchPointers(
        pointers: LinkedHashMap<Int, Pair<Float, Float>>,
        downTime: Long,
        eventTime: Long,
        action: Int,
        displayId: Int,
    ) {
        val count = pointers.size
        val properties = Array(count) { MotionEvent.PointerProperties() }
        val coords = Array(count) { MotionEvent.PointerCoords() }
        var i = 0
        for ((id, pos) in pointers) {
            properties[i].id = id
            properties[i].toolType = MotionEvent.TOOL_TYPE_FINGER
            coords[i].x = pos.first
            coords[i].y = pos.second
            coords[i].pressure = 1f
            coords[i].size = 1f
            i++
        }
        val event = MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            count,
            properties,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0,
        )
        inject(event, displayId)
        event.recycle()
    }

    private fun obtainAndInjectClassified(
        downTime: Long,
        eventTime: Long,
        action: Int,
        pointerCount: Int,
        properties: Array<MotionEvent.PointerProperties>,
        coords: Array<MotionEvent.PointerCoords>,
        source: Int,
        displayId: Int,
        classification: Int,
    ) {
        val event = try {
            obtainClassifiedMethod?.invoke(
                null,
                downTime,
                eventTime,
                action,
                pointerCount,
                properties,
                coords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                source,
                displayId,
                0,
                classification,
            ) as? MotionEvent
        } catch (error: Throwable) {
            android.util.Log.w("AndroidAppsUserService", "obtainClassified failed", error)
            null
        } ?: MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            pointerCount,
            properties,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            source,
            0,
        )
        inject(event, displayId)
        event.recycle()
    }

    private fun injectFingerScrollEvent(
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float,
        dx: Float,
        dy: Float,
        displayId: Int,
    ) {
        val properties = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val coords = MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = 1f
            size = 1f
            setAxisValue(AXIS_GESTURE_SCROLL_X_DISTANCE, dx)
            setAxisValue(AXIS_GESTURE_SCROLL_Y_DISTANCE, dy)
            setAxisValue(AXIS_GESTURE_SWIPE_FINGER_COUNT, 2f)
        }
        obtainAndInjectClassified(
            downTime,
            eventTime,
            action,
            1,
            arrayOf(properties),
            arrayOf(coords),
            InputDevice.SOURCE_MOUSE,
            displayId,
            CLASSIFICATION_TWO_FINGER_SWIPE,
        )
    }

    private fun injectPinchEventsBegin(state: PinchState, displayId: Int) {
        injectPinchOnePointer(
            state.downTime,
            state.downTime,
            MotionEvent.ACTION_DOWN,
            state.cx - PINCH_INITIAL_HALF_SPAN,
            state.cy,
            1f,
            displayId,
        )
        injectPinchTwoPointers(
            state.downTime,
            state.downTime,
            MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            state.cx,
            state.cy,
            PINCH_INITIAL_HALF_SPAN,
            1f,
            displayId,
        )
    }

    private fun injectPinchOnePointer(
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float,
        scaleFactor: Float,
        displayId: Int,
    ) {
        val properties = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val coords = MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = 1f
            size = 1f
            setAxisValue(AXIS_GESTURE_PINCH_SCALE_FACTOR, scaleFactor)
        }
        obtainAndInjectClassified(
            downTime,
            eventTime,
            action,
            1,
            arrayOf(properties),
            arrayOf(coords),
            InputDevice.SOURCE_MOUSE,
            displayId,
            CLASSIFICATION_PINCH,
        )
    }

    private fun injectPinchTwoPointers(
        downTime: Long,
        eventTime: Long,
        action: Int,
        cx: Float,
        cy: Float,
        halfSpan: Float,
        scaleFactor: Float,
        displayId: Int,
    ) {
        val p0 = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val p1 = MotionEvent.PointerProperties().apply {
            id = 1
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val c0 = MotionEvent.PointerCoords().apply {
            x = cx - halfSpan
            y = cy
            pressure = 1f
            size = 1f
            setAxisValue(AXIS_GESTURE_PINCH_SCALE_FACTOR, scaleFactor)
        }
        val c1 = MotionEvent.PointerCoords().apply {
            x = cx + halfSpan
            y = cy
            pressure = 1f
            size = 1f
        }
        obtainAndInjectClassified(
            downTime,
            eventTime,
            action,
            2,
            arrayOf(p0, p1),
            arrayOf(c0, c1),
            InputDevice.SOURCE_MOUSE,
            displayId,
            CLASSIFICATION_PINCH,
        )
    }

    private fun preferredRefreshRate(): Float {
        return try {
            val modes = displayManager().getDisplay(android.view.Display.DEFAULT_DISPLAY)?.supportedModes
                ?: return 60f
            when {
                modes.any { it.refreshRate >= 119f } -> 120f
                modes.any { it.refreshRate >= 89f } -> 90f
                else -> 60f
            }
        } catch (_: Throwable) {
            60f
        }
    }

    private fun createDisplay(
        manager: DisplayManager,
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: android.view.Surface,
        displayFlags: Int,
    ): VirtualDisplay? {
        val candidates = listOf(displayFlags, displayFlags and trustedOnlyFlags.inv(), minimalDisplayFlags).distinct()
        val refresh = if (android.os.Build.VERSION.SDK_INT >= 34) preferredRefreshRate() else 0f
        for ((idx, candidateFlags) in candidates.withIndex()) {
            try {
                val vd = if (android.os.Build.VERSION.SDK_INT >= 34) {
                    try {
                        val config = android.hardware.display.VirtualDisplayConfig.Builder(name, width, height, dpi)
                            .setSurface(surface)
                            .setFlags(candidateFlags)
                            .setRequestedRefreshRate(refresh)
                            .build()
                        manager.createVirtualDisplay(config)
                    } catch (error: SecurityException) {
                        throw error
                    } catch (error: IllegalArgumentException) {
                        throw error
                    } catch (error: Throwable) {
                        android.util.Log.w("AndroidAppsUserService", "VirtualDisplayConfig failed; falling back to legacy", error)
                        manager.createVirtualDisplay(name, width, height, dpi, surface, candidateFlags)
                    }
                } else {
                    manager.createVirtualDisplay(name, width, height, dpi, surface, candidateFlags)
                }
                if (vd != null) {
                    android.util.Log.i(
                        "AndroidAppsUserService",
                        "created $name ${width}x$height @$dpi dpi req=${refresh}Hz flags=0x${candidateFlags.toString(16)} trusted=${(candidateFlags and (1 shl 10)) != 0}",
                    )
                    return vd
                }
            } catch (error: RuntimeException) {
                if (error !is SecurityException && error !is IllegalArgumentException) throw error
                if (idx + 1 >= candidates.size) throw error
                android.util.Log.w(
                    "AndroidAppsUserService",
                    "createDisplay flags=0x${candidateFlags.toString(16)} rejected (${error.message}); retrying fallback",
                )
            }
        }
        return null
    }

    private fun appLabelFor(pkg: String): String = labelCache.getOrPut(pkg) {
        try {
            val pm = shellContext().packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().ifEmpty { pkg }
        } catch (_: Throwable) {
            pkg
        }
    }

    private fun extractAppIconPng(pkg: String): ByteArray? = try {
        val pm = shellContext().packageManager
        val drawable = pm.getLaunchIntentForPackage(pkg)?.let {
            try {
                pm.getActivityIcon(it)
            } catch (_: Throwable) {
                null
            }
        } ?: pm.getApplicationIcon(pkg)
        val size = 96
        val bitmap = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        val stream = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream)
        bitmap.recycle()
        stream.toByteArray()
    } catch (error: Throwable) {
        android.util.Log.w("AndroidAppsUserService", "extractAppIconPng($pkg) failed", error)
        null
    }

    private fun visibleTopPackageOnDisplay(displayId: Int): String? {
        if (!atmQueryFailed) {
            try {
                val svc = atmService ?: Class.forName("android.app.ActivityTaskManager")
                    .getMethod("getService")
                    .invoke(null)
                    ?.also { atmService = it }
                if (svc != null) {
                    val infos = try {
                        svc.javaClass
                            .getMethod("getAllRootTaskInfosOnDisplay", Integer.TYPE)
                            .invoke(svc, displayId) as? List<*>
                    } catch (_: NoSuchMethodException) {
                        svc.javaClass.getMethod("getAllRootTaskInfos").invoke(svc) as? List<*>
                    }
                    if (infos != null) {
                        for (item in infos) {
                            item ?: continue
                            val cls = item.javaClass
                            val dId = try {
                                cls.getField("displayId").getInt(item)
                            } catch (_: Throwable) {
                                displayId
                            }
                            if (dId != displayId) continue
                            val visible = try {
                                cls.getField("visible").getBoolean(item)
                            } catch (_: Throwable) {
                                false
                            }
                            if (!visible) continue
                            val topActivity = try {
                                cls.getField("topActivity").get(item) as? ComponentName
                            } catch (_: Throwable) {
                                null
                            } ?: continue
                            return topActivity.packageName
                        }
                        return null
                    }
                }
            } catch (error: Throwable) {
                android.util.Log.w("AndroidAppsUserService", "ATM query failed; falling back to am stack list", error)
                atmQueryFailed = true
            }
        }
        return visibleTopPackageViaAm(displayId)
    }

    private fun visibleTopPackageViaAm(displayId: Int): String? {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("am", "stack", "list"))
            val output = process.inputStream.readBytes().decodeToString()
            process.waitFor()
            var inDisplay = false
            for (line in output.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("RootTask ")) {
                    inDisplay = trimmed.contains("displayId=$displayId ") || trimmed.endsWith("displayId=$displayId")
                } else if (inDisplay && trimmed.startsWith("taskId=") && trimmed.contains("visible=true")) {
                    val marker = "topActivity=ComponentInfo{"
                    val idx = trimmed.indexOf(marker)
                    if (idx >= 0) {
                        val rest = trimmed.substring(idx + marker.length)
                        val slash = rest.indexOf('/')
                        if (slash > 0) return rest.substring(0, slash)
                    }
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun injectUnicodeText(text: String, displayId: Int) {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val chStr = text.substring(i, i + charCount)
            i += charCount
            val now = SystemClock.uptimeMillis()
            var events: Array<KeyEvent>? = null
            if (charCount == 1) {
                val ch = chStr[0]
                events = try {
                    virtualKcm.getEvents(charArrayOf(ch))
                } catch (_: Throwable) {
                    null
                }
                if (events == null) {
                    val nfd = java.text.Normalizer.normalize(chStr, java.text.Normalizer.Form.NFD)
                    if (nfd.length == 2 && nfd[1] in charArrayOf('\u0300', '\u0301', '\u0302', '\u0303', '\u0308')) {
                        events = try {
                            virtualKcm.getEvents(charArrayOf(nfd[1], nfd[0]))
                        } catch (_: Throwable) {
                            null
                        }
                    }
                }
            }
            if (events != null) {
                for (ev in events) {
                    val fresh = KeyEvent(
                        now,
                        now,
                        ev.action,
                        ev.keyCode,
                        ev.repeatCount,
                        ev.metaState,
                        ev.deviceId,
                        ev.scanCode,
                        ev.flags,
                        InputDevice.SOURCE_KEYBOARD,
                    )
                    inject(fresh, displayId)
                }
            } else {
                @Suppress("DEPRECATION")
                val multi = KeyEvent(now, chStr, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0)
                multi.source = InputDevice.SOURCE_KEYBOARD
                inject(multi, displayId)
            }
        }
    }

    private fun displays(): ConcurrentHashMap<Int, VirtualDisplay> = displays
}

/**
 * Linux evdev key codes -> Android `KeyEvent` key codes. Only the codes the
 * Wayland client actually forwards matter; anything unknown is dropped.
 */
internal object EvdevKeycodes {
    private val map = hashMapOf(
        1 to KeyEvent.KEYCODE_ESCAPE,
        2 to KeyEvent.KEYCODE_1,
        3 to KeyEvent.KEYCODE_2,
        4 to KeyEvent.KEYCODE_3,
        5 to KeyEvent.KEYCODE_4,
        6 to KeyEvent.KEYCODE_5,
        7 to KeyEvent.KEYCODE_6,
        8 to KeyEvent.KEYCODE_7,
        9 to KeyEvent.KEYCODE_8,
        10 to KeyEvent.KEYCODE_9,
        11 to KeyEvent.KEYCODE_0,
        12 to KeyEvent.KEYCODE_MINUS,
        13 to KeyEvent.KEYCODE_EQUALS,
        14 to KeyEvent.KEYCODE_DEL, // backspace
        15 to KeyEvent.KEYCODE_TAB,
        16 to KeyEvent.KEYCODE_Q,
        17 to KeyEvent.KEYCODE_W,
        18 to KeyEvent.KEYCODE_E,
        19 to KeyEvent.KEYCODE_R,
        20 to KeyEvent.KEYCODE_T,
        21 to KeyEvent.KEYCODE_Y,
        22 to KeyEvent.KEYCODE_U,
        23 to KeyEvent.KEYCODE_I,
        24 to KeyEvent.KEYCODE_O,
        25 to KeyEvent.KEYCODE_P,
        26 to KeyEvent.KEYCODE_LEFT_BRACKET,
        27 to KeyEvent.KEYCODE_RIGHT_BRACKET,
        28 to KeyEvent.KEYCODE_ENTER,
        29 to KeyEvent.KEYCODE_CTRL_LEFT,
        30 to KeyEvent.KEYCODE_A,
        31 to KeyEvent.KEYCODE_S,
        32 to KeyEvent.KEYCODE_D,
        33 to KeyEvent.KEYCODE_F,
        34 to KeyEvent.KEYCODE_G,
        35 to KeyEvent.KEYCODE_H,
        36 to KeyEvent.KEYCODE_J,
        37 to KeyEvent.KEYCODE_K,
        38 to KeyEvent.KEYCODE_L,
        39 to KeyEvent.KEYCODE_SEMICOLON,
        40 to KeyEvent.KEYCODE_APOSTROPHE,
        41 to KeyEvent.KEYCODE_GRAVE,
        42 to KeyEvent.KEYCODE_SHIFT_LEFT,
        43 to KeyEvent.KEYCODE_BACKSLASH,
        44 to KeyEvent.KEYCODE_Z,
        45 to KeyEvent.KEYCODE_X,
        46 to KeyEvent.KEYCODE_C,
        47 to KeyEvent.KEYCODE_V,
        48 to KeyEvent.KEYCODE_B,
        49 to KeyEvent.KEYCODE_N,
        50 to KeyEvent.KEYCODE_M,
        51 to KeyEvent.KEYCODE_COMMA,
        52 to KeyEvent.KEYCODE_PERIOD,
        53 to KeyEvent.KEYCODE_SLASH,
        54 to KeyEvent.KEYCODE_SHIFT_RIGHT,
        55 to KeyEvent.KEYCODE_NUMPAD_MULTIPLY,
        56 to KeyEvent.KEYCODE_ALT_LEFT,
        57 to KeyEvent.KEYCODE_SPACE,
        58 to KeyEvent.KEYCODE_CAPS_LOCK,
        59 to KeyEvent.KEYCODE_F1,
        60 to KeyEvent.KEYCODE_F2,
        61 to KeyEvent.KEYCODE_F3,
        62 to KeyEvent.KEYCODE_F4,
        63 to KeyEvent.KEYCODE_F5,
        64 to KeyEvent.KEYCODE_F6,
        65 to KeyEvent.KEYCODE_F7,
        66 to KeyEvent.KEYCODE_F8,
        67 to KeyEvent.KEYCODE_F9,
        68 to KeyEvent.KEYCODE_F10,
        69 to KeyEvent.KEYCODE_NUM_LOCK,
        70 to KeyEvent.KEYCODE_SCROLL_LOCK,
        71 to KeyEvent.KEYCODE_NUMPAD_7,
        72 to KeyEvent.KEYCODE_NUMPAD_8,
        73 to KeyEvent.KEYCODE_NUMPAD_9,
        74 to KeyEvent.KEYCODE_NUMPAD_SUBTRACT,
        75 to KeyEvent.KEYCODE_NUMPAD_4,
        76 to KeyEvent.KEYCODE_NUMPAD_5,
        77 to KeyEvent.KEYCODE_NUMPAD_6,
        78 to KeyEvent.KEYCODE_NUMPAD_ADD,
        79 to KeyEvent.KEYCODE_NUMPAD_1,
        80 to KeyEvent.KEYCODE_NUMPAD_2,
        81 to KeyEvent.KEYCODE_NUMPAD_3,
        82 to KeyEvent.KEYCODE_NUMPAD_0,
        83 to KeyEvent.KEYCODE_NUMPAD_DOT,
        86 to KeyEvent.KEYCODE_BACKSLASH, // ISO 102nd key
        87 to KeyEvent.KEYCODE_F11,
        88 to KeyEvent.KEYCODE_F12,
        96 to KeyEvent.KEYCODE_NUMPAD_ENTER,
        97 to KeyEvent.KEYCODE_CTRL_RIGHT,
        98 to KeyEvent.KEYCODE_NUMPAD_DIVIDE,
        100 to KeyEvent.KEYCODE_ALT_RIGHT,
        102 to KeyEvent.KEYCODE_MOVE_HOME,
        103 to KeyEvent.KEYCODE_DPAD_UP,
        104 to KeyEvent.KEYCODE_PAGE_UP,
        105 to KeyEvent.KEYCODE_DPAD_LEFT,
        106 to KeyEvent.KEYCODE_DPAD_RIGHT,
        107 to KeyEvent.KEYCODE_MOVE_END,
        108 to KeyEvent.KEYCODE_DPAD_DOWN,
        109 to KeyEvent.KEYCODE_PAGE_DOWN,
        110 to KeyEvent.KEYCODE_INSERT,
        111 to KeyEvent.KEYCODE_FORWARD_DEL,
        113 to KeyEvent.KEYCODE_VOLUME_MUTE,
        114 to KeyEvent.KEYCODE_VOLUME_DOWN,
        115 to KeyEvent.KEYCODE_VOLUME_UP,
        116 to KeyEvent.KEYCODE_POWER,
        117 to KeyEvent.KEYCODE_NUMPAD_EQUALS,
        119 to KeyEvent.KEYCODE_BREAK,
        125 to KeyEvent.KEYCODE_META_LEFT,
        126 to KeyEvent.KEYCODE_META_RIGHT,
        128 to KeyEvent.KEYCODE_MEDIA_STOP,
        131 to KeyEvent.KEYCODE_F13,
        132 to KeyEvent.KEYCODE_F14,
        133 to KeyEvent.KEYCODE_F15,
        134 to KeyEvent.KEYCODE_F16,
        135 to KeyEvent.KEYCODE_F17,
        136 to KeyEvent.KEYCODE_F18,
        137 to KeyEvent.KEYCODE_F19,
        138 to KeyEvent.KEYCODE_F20,
        158 to KeyEvent.KEYCODE_BACK,
        164 to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        165 to KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        163 to KeyEvent.KEYCODE_MEDIA_NEXT,
        172 to KeyEvent.KEYCODE_HOME,
        155 to KeyEvent.KEYCODE_ENVELOPE,
        150 to KeyEvent.KEYCODE_EXPLORER,
    )

    fun toAndroid(evdev: Int): Int = map[evdev] ?: 0
}
