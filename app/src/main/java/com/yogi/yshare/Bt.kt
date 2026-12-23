@file:Suppress("DEPRECATION")

package com.yogi.yshare

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Bluetooth fallback: chat and small files with phones that are already paired.
 * Slow (about 100–200 KB a second), so files are limited to [MAX]. No calls over Bluetooth.
 */
@SuppressLint("MissingPermission")
object Bt {
    val SERVICE: UUID = UUID.fromString("6b1f3e2a-9c5d-4f7e-8a21-5d3c9e7b1a40")
    const val MAX = 25L * 1024 * 1024
    @Volatile private var server: BluetoothServerSocket? = null

    fun adapter(): BluetoothAdapter? = try {
        (Net.app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    } catch (_: Exception) { null }

    fun allowed(): Boolean = Build.VERSION.SDK_INT < 31 ||
        Net.app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun usable(): Boolean = allowed() && try { adapter()?.isEnabled == true } catch (_: Exception) { false }

    fun bonded(): List<BluetoothDevice> = try {
        if (usable()) adapter()?.bondedDevices?.toList().orEmpty() else emptyList()
    } catch (_: Exception) { emptyList() }

    fun deviceName(d: BluetoothDevice): String = try { d.name ?: d.address } catch (_: Exception) { d.address }

    @Synchronized fun ensureServer() {
        if (server != null || !Net.running || !usable()) return
        val a = adapter() ?: return
        val ss = try { a.listenUsingInsecureRfcommWithServiceRecord("YShare", SERVICE) } catch (_: Exception) { null } ?: return
        server = ss
        thread(name = "yshare-bt") {
            try {
                while (Net.running) {
                    val s = ss.accept() ?: break
                    thread(name = "yshare-bt-in") {
                        try {
                            val c = Conn(DataInputStream(BufferedInputStream(s.inputStream, 16384)), DataOutputStream(BufferedOutputStream(s.outputStream, 16384)), s, true)
                            Net.serve(c, null, s.remoteDevice.address)
                        } catch (_: Exception) {
                        } finally { try { s.close() } catch (_: Exception) {} }
                    }
                }
            } catch (_: Exception) {}
            synchronized(this) { if (server === ss) server = null }
            try { ss.close() } catch (_: Exception) {}
        }
    }

    @Synchronized fun stopServer() {
        try { server?.close() } catch (_: Exception) {}
        server = null
    }

    fun connect(mac: String): Conn {
        val a = adapter() ?: throw java.io.IOException("no bluetooth")
        if (Build.VERSION.SDK_INT < 31) try { a.cancelDiscovery() } catch (_: Exception) {}
        val s = a.getRemoteDevice(mac).createInsecureRfcommSocketToServiceRecord(SERVICE)
        try { s.connect() } catch (e: Exception) { try { s.close() } catch (_: Exception) {}; throw e }
        return Conn(DataInputStream(BufferedInputStream(s.inputStream, 16384)), DataOutputStream(BufferedOutputStream(s.outputStream, 16384)), s, true)
    }

    /** Says hello to a paired phone over Bluetooth. */
    fun hello(mac: String): Peer? = try {
        connect(mac).use { c ->
            c.o.json(Net.meJson("hello"))
            Net.learn(c.i.json(), null, mac)
        }
    } catch (_: Exception) { null }
}
