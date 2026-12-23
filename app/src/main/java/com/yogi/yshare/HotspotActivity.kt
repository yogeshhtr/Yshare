@file:Suppress("DEPRECATION")

package com.yogi.yshare

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView

/** Holds the quick hotspot while YShare runs. */
object Hotspot {
    var res: Any? = null      // WifiManager.LocalOnlyHotspotReservation (API 26+)
    var ssid = ""
    var pass = ""
    fun stop() {
        if (Build.VERSION.SDK_INT >= 26) try { (res as? WifiManager.LocalOnlyHotspotReservation)?.close() } catch (_: Exception) {}
        res = null; ssid = ""; pass = ""
    }
}

/** For when there is no Wi-Fi router: one phone makes a hotspot, the other joins it. */
class HotspotActivity : Activity() {
    private lateinit var box: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Db.init(this)
        val root = vbox().apply { setBackgroundColor(C.BG) }
        val top = hbox().apply { setPadding(dp(6), dp(12), dp(10), dp(12)); setBackgroundColor(C.CARD) }
        top.addView(label("←", 30f, C.TEXT, true).apply { setPadding(dp(10), 0, dp(12), 0); setOnClickListener { finish() } })
        top.addView(label("No Wi-Fi? Use a hotspot", 22f, C.TEXT, true))
        root.addView(top)
        box = vbox().apply { setPadding(dp(16), dp(10), dp(16), dp(30)) }
        root.addView(ScrollView(this).apply { addView(box) }, LinearLayout.LayoutParams(MATCH, 0, 1f))
        setContentView(root)
        build()
    }

    private fun para(s: String, size: Float = 19f, color: Int = C.TEXT) = label(s, size, color).lin(t = dp(10))

    private fun build() {
        box.removeAllViews()
        box.addView(label("YShare does not need the internet. It only needs both phones on one network.", 19f, C.SUB))

        box.addView(label("Way 1: Your normal hotspot", 21f, C.ACCENT, true).lin(t = dp(20)))
        box.addView(para("1. On one phone, turn on Hotspot (in quick settings, or Settings › Hotspot).\n2. On the other phone, join that Wi-Fi.\n3. Open YShare on both. They will find each other.\n\nYShare does not use mobile data, but other apps might, so you can turn mobile data off."))
        box.addView(bigButton("Open hotspot settings", C.BLUE) { openTether() }.lin(t = dp(12)))

        if (Build.VERSION.SDK_INT >= 26) {
            box.addView(label("Way 2: YShare quick hotspot", 21f, C.ACCENT, true).lin(t = dp(28)))
            if (Hotspot.res == null) {
                box.addView(para("This phone makes a private Wi-Fi for sharing, with a QR code the other phone can scan to join. (Location may need to be on.)"))
                box.addView(bigButton("Start quick hotspot", C.ACCENT) { startQuick() }.lin(t = dp(12)))
            } else {
                val qr = "WIFI:T:WPA;S:${esc(Hotspot.ssid)};P:${esc(Hotspot.pass)};;"
                val size = minOf(resources.displayMetrics.widthPixels - dp(80), dp(300))
                box.addView(para("On the other phone: open Wi-Fi settings, tap the QR icon (or use its camera) and scan this:"))
                box.addView(ImageView(this).apply { setImageBitmap(qrBitmap(qr, size)); setBackgroundColor(Color.WHITE); setPadding(dp(10), dp(10), dp(10), dp(10)) },
                    LinearLayout.LayoutParams(size, size).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(12) })
                box.addView(label("Wi-Fi name:  ${Hotspot.ssid}\nPassword:  ${Hotspot.pass}", 22f, C.TEXT, true).apply { setTextIsSelectable(true) }.lin(t = dp(14)))
                box.addView(para("Then open YShare on that phone.", 18f, C.SUB))
                box.addView(bigButton("Stop quick hotspot", C.RED) { Hotspot.stop(); build() }.lin(t = dp(16)))
            }
        }
    }

    private fun esc(s: String) = s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace(":", "\\:").replace("\"", "\\\"")

    private fun openTether() {
        val tries = listOf(
            Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.TetherSettings")),
            Intent("android.settings.TETHER_SETTINGS"),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS))
        for (i in tries) try { startActivity(i); return } catch (_: Exception) {}
    }

    private fun perm(): String = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION

    @SuppressLint("MissingPermission", "NewApi")
    private fun startQuick() {
        if (Build.VERSION.SDK_INT < 26) return
        if (checkSelfPermission(perm()) != PackageManager.PERMISSION_GRANTED) { requestPermissions(arrayOf(perm()), 1); return }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        toast("Starting hotspot…")
        try {
            wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                    Hotspot.res = r
                    if (Build.VERSION.SDK_INT >= 30) {
                        val c = r.softApConfiguration
                        Hotspot.ssid = c.ssid ?: ""
                        Hotspot.pass = c.passphrase ?: ""
                    } else {
                        val c = r.wifiConfiguration
                        Hotspot.ssid = c?.SSID ?: ""
                        Hotspot.pass = c?.preSharedKey ?: ""
                    }
                    ui { build() }
                }
                override fun onStopped() { Hotspot.res = null; ui { build() } }
                override fun onFailed(reason: Int) {
                    toast(if (reason == ERROR_INCOMPATIBLE_MODE) "Turn off your normal hotspot first, then try again."
                    else "Could not start. Turn on Location and try again, or use Way 1.")
                }
            }, mainHandler)
        } catch (_: Exception) { toast("This phone cannot start a quick hotspot. Use Way 1.") }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) startQuick()
        else toast("YShare needs that permission to start a hotspot. You can use Way 1 instead.")
    }
}
