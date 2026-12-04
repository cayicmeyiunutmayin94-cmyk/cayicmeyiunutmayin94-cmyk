package com.aethercore.forgepad

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Android BluetoothHidDevice (API 28+) sarmalayıcısı.
 * Telefonu "AetherPad" adıyla standart HID Gamepad olarak yayınlar.
 *
 * Rapor (Report ID 1, 9 bayt):
 *  [0..1] 16 buton (bit0=A, 1=B, 3=X, 4=Y, 6=L1, 7=R1, 8=L2, 9=R2, 10=Select, 11=Start, 12=Home, 13=L3, 14=R3)
 *  [2]    Hat switch (0=nötr, 1=K, 2=KD, 3=D, 4=GD, 5=G, 6=GB, 7=B, 8=KB)
 *  [3..6] X, Y, Z, Rz  (işaretli -127..127)
 *  [7..8] Rx, Ry       (L2 / R2 analog, 0..255)
 */
@SuppressLint("MissingPermission")
class HidGamepadManager(
    private val context: Context,
    private val emit: (state: String, info: String) -> Unit
) {
    companion object {
        const val DEVICE_NAME = "AetherPad"
        private const val PREFS = "forgepad_bt"
        private const val KEY_ORIG_NAME = "orig_name"

        private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

        val DESCRIPTOR: ByteArray = b(
            0x05, 0x01,             // Usage Page (Generic Desktop)
            0x09, 0x05,             // Usage (Game Pad)
            0xA1, 0x01,             // Collection (Application)
            0x85, 0x01,             //   Report ID (1)
            // 16 buton
            0x05, 0x09,             //   Usage Page (Button)
            0x19, 0x01,             //   Usage Minimum (1)
            0x29, 0x10,             //   Usage Maximum (16)
            0x15, 0x00,             //   Logical Minimum (0)
            0x25, 0x01,             //   Logical Maximum (1)
            0x75, 0x01,             //   Report Size (1)
            0x95, 0x10,             //   Report Count (16)
            0x81, 0x02,             //   Input (Data,Var,Abs)
            // Hat switch
            0x05, 0x01,             //   Usage Page (Generic Desktop)
            0x09, 0x39,             //   Usage (Hat switch)
            0x15, 0x01,             //   Logical Minimum (1)
            0x25, 0x08,             //   Logical Maximum (8)
            0x35, 0x00,             //   Physical Minimum (0)
            0x46, 0x3B, 0x01,       //   Physical Maximum (315)
            0x65, 0x14,             //   Unit (Degrees)
            0x75, 0x04,             //   Report Size (4)
            0x95, 0x01,             //   Report Count (1)
            0x81, 0x42,             //   Input (Data,Var,Abs,Null State)
            0x65, 0x00,             //   Unit (None)
            0x35, 0x00,             //   Physical Minimum (0)
            0x45, 0x00,             //   Physical Maximum (0)
            0x75, 0x04,             //   Report Size (4)  -> dolgu
            0x95, 0x01,             //   Report Count (1)
            0x81, 0x03,             //   Input (Const,Var,Abs)
            // 4 analog eksen (sol stick X/Y, sağ stick X/Y)
            0x05, 0x01,             //   Usage Page (Generic Desktop)
            0x09, 0x30,             //   Usage (X)
            0x09, 0x31,             //   Usage (Y)
            0x09, 0x32,             //   Usage (Z)
            0x09, 0x35,             //   Usage (Rz)
            0x15, 0x81,             //   Logical Minimum (-127)
            0x25, 0x7F,             //   Logical Maximum (127)
            0x75, 0x08,             //   Report Size (8)
            0x95, 0x04,             //   Report Count (4)
            0x81, 0x02,             //   Input (Data,Var,Abs)
            // 2 analog tetik (L2 / R2)
            0x09, 0x33,             //   Usage (Rx)
            0x09, 0x34,             //   Usage (Ry)
            0x15, 0x00,             //   Logical Minimum (0)
            0x26, 0xFF, 0x00,       //   Logical Maximum (255)
            0x75, 0x08,             //   Report Size (8)
            0x95, 0x02,             //   Report Count (2)
            0x81, 0x02,             //   Input (Data,Var,Abs)
            0xC0                    // End Collection
        )
    }

    private val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    val adapter: BluetoothAdapter? = manager?.adapter

    private val executor = Executors.newSingleThreadExecutor()
    private var hid: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    @Volatile private var registered = false
    @Volatile private var lastReport = ByteArray(9)

    private val serviceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile == BluetoothProfile.HID_DEVICE) {
                hid = proxy as BluetoothHidDevice
                register()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HID_DEVICE) {
                hid = null
                registered = false
                host = null
                emit("idle", "")
            }
        }
    }

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            this@HidGamepadManager.registered = registered
            if (registered) {
                val connected = hid
                    ?.getDevicesMatchingConnectionStates(intArrayOf(BluetoothProfile.STATE_CONNECTED))
                    ?.firstOrNull()
                if (connected != null) {
                    host = connected
                    emit("connected", nameOf(connected))
                } else {
                    emit("waiting", "")
                }
            } else {
                host = null
                emit("idle", "")
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
            if (device == null) return
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    host = device
                    emit("connected", nameOf(device))
                }
                BluetoothProfile.STATE_CONNECTING -> emit("connecting", nameOf(device))
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (host == null || host == device) host = null
                    emit(if (registered) "waiting" else "idle", "")
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
            if (device == null) return
            if (type == BluetoothHidDevice.REPORT_TYPE_INPUT) {
                hid?.replyReport(device, type, id, lastReport)
            } else {
                hid?.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
            }
        }

        override fun onSetReport(device: BluetoothDevice?, type: Byte, id: Byte, data: ByteArray?) {
            if (device == null) return
            hid?.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
        }

        override fun onVirtualCableUnplug(device: BluetoothDevice?) {
            host = null
            emit("waiting", "")
        }
    }

    private fun nameOf(d: BluetoothDevice): String =
        try { d.name ?: d.address } catch (_: Throwable) { d.address }

    private fun register() {
        val h = hid ?: return
        if (registered) {
            emit(if (host != null) "connected" else "waiting", host?.let { nameOf(it) } ?: "")
            return
        }
        val sdp = BluetoothHidDeviceAppSdpSettings(
            DEVICE_NAME,
            "AetherCore Bluetooth Gamepad",
            "AetherCore",
            0x08.toByte(), // CoD minor: Gamepad
            DESCRIPTOR
        )
        val ok = try {
            h.registerApp(sdp, null, null, executor, callback)
        } catch (_: Throwable) {
            false
        }
        if (!ok) emit("unsupported", "")
    }

    private fun applyName() {
        val a = adapter ?: return
        try {
            val cur = a.name
            if (cur != null && cur != DEVICE_NAME) {
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_ORIG_NAME, cur).apply()
                a.setName(DEVICE_NAME)
            }
        } catch (_: Throwable) {
        }
    }

    fun restoreName() {
        val a = adapter ?: return
        try {
            val orig = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_ORIG_NAME, null)
            if (orig != null && a.name == DEVICE_NAME) a.setName(orig)
        } catch (_: Throwable) {
        }
    }

    /** HID servisini başlatır ve uygulamayı HID cihazı olarak kaydeder. */
    fun start(): Boolean {
        val a = adapter ?: return false
        applyName()
        if (hid != null) {
            register()
            return true
        }
        return a.getProfileProxy(context, serviceListener, BluetoothProfile.HID_DEVICE)
    }

    fun sendReport(buttons: Int, hat: Int, lx: Int, ly: Int, rx: Int, ry: Int, l2: Int, r2: Int) {
        val r = ByteArray(9)
        r[0] = (buttons and 0xFF).toByte()
        r[1] = ((buttons shr 8) and 0xFF).toByte()
        r[2] = (hat and 0x0F).toByte()
        r[3] = lx.coerceIn(-127, 127).toByte()
        r[4] = ly.coerceIn(-127, 127).toByte()
        r[5] = rx.coerceIn(-127, 127).toByte()
        r[6] = ry.coerceIn(-127, 127).toByte()
        r[7] = l2.coerceIn(0, 255).toByte()
        r[8] = r2.coerceIn(0, 255).toByte()
        lastReport = r
        val h = hid
        val d = host
        if (h != null && d != null) {
            try {
                h.sendReport(d, 1, r)
            } catch (_: Throwable) {
            }
        }
    }

    fun bondedJson(): String {
        val arr = JSONArray()
        try {
            adapter?.bondedDevices?.forEach {
                arr.put(JSONObject().put("name", nameOf(it)).put("address", it.address))
            }
        } catch (_: Throwable) {
        }
        return arr.toString()
    }

    fun connect(address: String) {
        val d = try { adapter?.getRemoteDevice(address) } catch (_: Throwable) { null } ?: return
        val h = hid ?: return
        emit("connecting", nameOf(d))
        if (!h.connect(d)) emit(if (registered) "waiting" else "idle", "")
    }

    fun disconnect() {
        val d = host ?: return
        try {
            hid?.disconnect(d)
        } catch (_: Throwable) {
        }
    }

    fun stop() {
        try {
            hid?.unregisterApp()
        } catch (_: Throwable) {
        }
        try {
            adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid)
        } catch (_: Throwable) {
        }
        hid = null
        registered = false
        host = null
        restoreName()
    }
}
