package com.aethercore.forgepad

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Surface
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

class MainActivity : Activity(), SensorEventListener {

    private lateinit var web: WebView
    private lateinit var hid: HidGamepadManager
    private var sensorManager: SensorManager? = null
    private var gyroOn = false
    private var filtered = 0f
    private var vibrator: Vibrator? = null

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.BLACK))
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.also {
                it.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        hid = HidGamepadManager(this) { state, info -> emitBt(state, info) }
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        vibrator = if (Build.VERSION.SDK_INT >= 31) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }

        web = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            isLongClickable = false
            isHapticFeedbackEnabled = false
            setOnLongClickListener { true }
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
            addJavascriptInterface(Bridge(), "AndroidBridge")
        }
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
        immersive()
    }

    // ---------------------------------------------------------------- UI

    @Suppress("DEPRECATION")
    private fun immersive() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
        if (gyroOn) startGyro()
    }

    override fun onPause() {
        stopGyroSensor()
        web.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        stopGyroSensor()
        hid.stop()
        web.removeJavascriptInterface("AndroidBridge")
        web.destroy()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- JS yardımcıları

    private fun js(code: String) {
        runOnUiThread { if (::web.isInitialized) web.evaluateJavascript(code, null) }
    }

    private fun emitBt(state: String, info: String = "") {
        js("window.__bt&&window.__bt(${JSONObject.quote(state)},${JSONObject.quote(info)})")
    }

    // ---------------------------------------------------------------- Bluetooth akışı

    private fun missingPermissions(): Array<String> {
        if (Build.VERSION.SDK_INT < 31) return emptyArray()
        return arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            .toTypedArray()
    }

    private fun startPairing() {
        val missing = missingPermissions()
        if (missing.isNotEmpty()) {
            requestPermissions(missing, 77)
            return
        }
        proceedPairing()
    }

    private fun proceedPairing() {
        val ad = hid.adapter
        if (ad == null || Build.VERSION.SDK_INT < 28) {
            emitBt("unsupported")
            return
        }
        if (!ad.isEnabled) {
            emitBt("bt_off")
            try {
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: Throwable) {
            }
            return
        }
        emitBt("registering")
        if (!hid.start()) {
            emitBt("unsupported")
            return
        }
        try {
            startActivity(
                Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                    .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
            )
        } catch (_: Throwable) {
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 77) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                proceedPairing()
            } else {
                emitBt("permission")
            }
        }
    }

    // ---------------------------------------------------------------- Jiroskop (eğim) direksiyon

    private fun startGyro() {
        val sm = sensorManager ?: return
        val s = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        sm.unregisterListener(this)
        sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
    }

    private fun stopGyroSensor() {
        sensorManager?.unregisterListener(this)
    }

    @Suppress("DEPRECATION")
    override fun onSensorChanged(e: SensorEvent) {
        val ax = e.values[0]
        val ay = e.values[1]
        val raw = when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> ay
            Surface.ROTATION_270 -> -ay
            Surface.ROTATION_180 -> ax
            else -> -ax
        }
        val v = (raw / 9.81f / 0.643f).coerceIn(-1f, 1f) // ±40° = tam direksiyon
        filtered += 0.3f * (v - filtered)
        js("window.__tilt&&window.__tilt($filtered)")
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ---------------------------------------------------------------- Titreşim

    private fun doVibrate(ms: Int, amp: Int) {
        val v = vibrator ?: return
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                v.vibrate(VibrationEffect.createOneShot(ms.toLong().coerceAtLeast(1), amp.coerceIn(1, 255)))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(ms.toLong())
            }
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- JS köprüsü

    inner class Bridge {
        @JavascriptInterface
        fun isAvailable(): Boolean = true

        @JavascriptInterface
        fun makeDiscoverable() {
            runOnUiThread { startPairing() }
        }

        @JavascriptInterface
        fun sendReport(buttons: Int, hat: Int, lx: Int, ly: Int, rx: Int, ry: Int, l2: Int, r2: Int) {
            hid.sendReport(buttons, hat, lx, ly, rx, ry, l2, r2)
        }

        @JavascriptInterface
        fun getBonded(): String =
            if (missingPermissions().isEmpty()) hid.bondedJson() else "[]"

        @JavascriptInterface
        fun connect(address: String) {
            if (missingPermissions().isEmpty()) hid.connect(address)
        }

        @JavascriptInterface
        fun disconnect() {
            hid.disconnect()
        }

        @JavascriptInterface
        fun vibrate(ms: Int, amp: Int) {
            doVibrate(ms, amp)
        }

        @JavascriptInterface
        fun setGyro(on: Boolean) {
            gyroOn = on
            runOnUiThread { if (on) startGyro() else stopGyroSensor() }
        }

        @JavascriptInterface
        fun loadConfig(): String =
            getSharedPreferences("forgepad_cfg", Context.MODE_PRIVATE).getString("cfg", "") ?: ""

        @JavascriptInterface
        fun saveConfig(json: String) {
            getSharedPreferences("forgepad_cfg", Context.MODE_PRIVATE)
                .edit().putString("cfg", json).apply()
        }
    }
}
