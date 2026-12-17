package org.jellyfin.mobile.webapp

import android.content.Context
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject

/**
 * Crow's Nest: input bridge for the Jellyfin Games plugin's pages (URLs containing `/Games/Web/`).
 *
 * The page calls `CrowsNestGames.setCapture(true)`. From then on, and only while that same page is showing,
 * - every remote/keyboard key (including Back) goes to `window.cnestGamesKey(code, down, repeat)` and is consumed,
 *   so the app never navigates away on its own (the page shows its own quit menu);
 * - gamepad keys and sticks are reported to `window.cnestGamesPad(...)` (fallback when the WebView has no
 *   Gamepad API) and still passed on to the WebView so the Gamepad API keeps working;
 * - controllers being connected/disconnected are reported as `device` events.
 * Without capture, Back on a Games page goes back in the page's history instead of the web client's router.
 */
class GamesBridge(private val webView: WebView) {
    private val main = Handler(Looper.getMainLooper())
    private val inputManager = webView.context.getSystemService(Context.INPUT_SERVICE) as InputManager
    private var capture = false
    private var captureUrl: String? = null
    private val lastAxes = HashMap<Long, Float>()
    private var listening = false
    private val padNames = HashMap<Int, String>()

    private val deviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            val device = InputDevice.getDevice(deviceId)?.takeIf { !it.isVirtual && it.isGameController() } ?: return
            padNames[deviceId] = device.name
            pad(deviceId, "device", "added", 1f, device.name)
        }

        override fun onInputDeviceRemoved(deviceId: Int) {
            val name = padNames.remove(deviceId) ?: return
            pad(deviceId, "device", "removed", 0f, name)
        }

        override fun onInputDeviceChanged(deviceId: Int) = Unit
    }

    @JavascriptInterface
    fun setCapture(enabled: Boolean) {
        main.post {
            val url = webView.url
            capture = enabled && url != null && isGamesUrl(url)
            captureUrl = if (capture) url else null
            if (capture && !listening) {
                inputManager.registerInputDeviceListener(deviceListener, main)
                listening = true
                InputDevice.getDeviceIds().forEach { deviceListener.onInputDeviceAdded(it) }
            } else if (!capture && listening) {
                inputManager.unregisterInputDeviceListener(deviceListener)
                listening = false
            }
        }
    }

    private fun isActive(): Boolean {
        val url = webView.url ?: return false
        val active = capture && url == captureUrl && isGamesUrl(url)
        if (!active && listening) {
            // the page navigated away without releasing the capture
            capture = false
            captureUrl = null
            inputManager.unregisterInputDeviceListener(deviceListener)
            listening = false
        }
        return active
    }

    /** Called from MainActivity.dispatchKeyEvent (UI thread). Returns true when the event was consumed. */
    fun onKeyEvent(event: KeyEvent): Boolean {
        val url = webView.url ?: return false
        if (!isGamesUrl(url) || !webView.isAttachedToWindow) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false

        if (!isActive()) {
            // A Games page that did not ask for keys: Back = the page's own history, never the web client's router
            if (event.keyCode != KeyEvent.KEYCODE_BACK) return false
            if (!down) webView.evaluateJavascript("history.back();", null)
            return true
        }

        val device = event.device
        val fromPad = device != null && !device.isVirtual && device.isGameController() &&
            (KeyEvent.isGamepadButton(event.keyCode) || event.source and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
                event.source and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK)
        if (fromPad) {
            // Android turns an unhandled gamepad B into a fallback Back: already reported as B, never navigate
            if (event.flags and KeyEvent.FLAG_FALLBACK != 0) return true
            if (event.repeatCount == 0) {
                pad(device!!.id, "key", KeyEvent.keyCodeToString(event.keyCode), if (down) 1f else 0f, device.name)
            }
            // Back / Home on a controller must not leave the page; everything else also reaches the Gamepad API
            return event.keyCode == KeyEvent.KEYCODE_BACK
        }

        // Physical keyboards keep typing into the page (EmulatorJS' keyboard controls); Back still goes to the page
        if (device != null && !device.isVirtual && device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC &&
            event.keyCode != KeyEvent.KEYCODE_BACK
        ) {
            return false
        }

        val code = JSONObject.quote(KeyEvent.keyCodeToString(event.keyCode))
        webView.evaluateJavascript("window.cnestGamesKey&&window.cnestGamesKey($code,$down,${event.repeatCount});", null)
        return true
    }

    /** Called from MainActivity.dispatchGenericMotionEvent (UI thread). Never consumes the event. */
    fun onMotionEvent(event: MotionEvent) {
        if (event.source and InputDevice.SOURCE_JOYSTICK != InputDevice.SOURCE_JOYSTICK) return
        if (event.action != MotionEvent.ACTION_MOVE || !isActive()) return
        val device = event.device ?: return
        for (axis in AXES) {
            val raw = event.getAxisValue(axis)
            val value = if (kotlin.math.abs(raw) < 0.2f) 0f else Math.round(raw * 10f) / 10f
            val key = device.id.toLong() shl 8 or axis.toLong()
            if (lastAxes[key] == value) continue
            lastAxes[key] = value
            pad(device.id, "axis", MotionEvent.axisToString(axis), value, device.name)
        }
    }

    private fun pad(deviceId: Int, kind: String, name: String, value: Float, deviceName: String?) {
        val js = "window.cnestGamesPad&&window.cnestGamesPad($deviceId,${JSONObject.quote(kind)},${JSONObject.quote(name)}," +
            "${if (kind == "key" || kind == "device") (if (value != 0f) "true" else "false") else value.toString()}," +
            "${JSONObject.quote(deviceName ?: "Controller")});"
        webView.evaluateJavascript(js, null)
    }

    private fun InputDevice.isGameController(): Boolean =
        sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
            sources and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK

    companion object {
        const val JS_NAME = "CrowsNestGames"

        private val AXES = intArrayOf(
            MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ,
            MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y, MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_RTRIGGER,
            MotionEvent.AXIS_BRAKE, MotionEvent.AXIS_GAS,
        )

        fun isGamesUrl(url: String): Boolean = url.contains("/Games/Web/")
    }
}
