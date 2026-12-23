package com.yogi.yshare

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.content.FileProvider
import java.io.BufferedOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * A tiny web server that hands out YShare itself, so a phone WITHOUT YShare can get it with no internet:
 * it joins your Wi-Fi or hotspot, scans the QR code with its camera, and the browser downloads the app.
 * Runs only while the "Give YShare" screen is open.
 */
object AppServer {
    const val PORT = 47322
    @Volatile private var ss: ServerSocket? = null
    @Volatile var port = 0

    @Synchronized fun start(c: Context) {
        if (ss != null) return
        val apk = File(c.applicationInfo.sourceDir)
        val s = try { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PORT)) } }
        catch (_: Exception) { try { ServerSocket(0) } catch (_: Exception) { return } }
        ss = s
        port = s.localPort
        thread(name = "yshare-web") {
            try { while (true) { val k = s.accept(); thread { serve(k, apk) } } } catch (_: Exception) {}
        }
    }

    @Synchronized fun stop() {
        try { ss?.close() } catch (_: Exception) {}
        ss = null; port = 0
    }

    private fun serve(s: Socket, apk: File) {
        try {
            s.soTimeout = 15_000
            val inp = s.getInputStream()
            val head = StringBuilder()
            while (head.length < 8192 && !head.endsWith("\r\n\r\n") && !head.endsWith("\n\n")) {
                val b = inp.read(); if (b < 0) break; head.append(b.toChar())
            }
            val path = head.lineSequence().firstOrNull()?.split(' ')?.getOrNull(1) ?: "/"
            val out = BufferedOutputStream(s.getOutputStream(), 65536)
            if (path.startsWith("/YShare.apk")) {
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.android.package-archive\r\nContent-Length: ${apk.length()}\r\n" +
                    "Content-Disposition: attachment; filename=\"YShare.apk\"\r\nConnection: close\r\n\r\n").toByteArray())
                apk.inputStream().use { it.copyTo(out, 65536) }
            } else {
                val html = """<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Get YShare</title><style>body{font-family:sans-serif;background:#0E1621;color:#fff;padding:24px;font-size:20px;line-height:1.5}
a.b{display:block;background:#2FC2A0;color:#fff;text-align:center;padding:22px;border-radius:18px;font-size:26px;font-weight:bold;text-decoration:none;margin:24px 0}
.s{color:#AAB8C6;font-size:18px}</style></head><body>
<h1>YShare</h1><p>Send files, chat and call with nearby phones. No internet needed.</p>
<a class="b" href="/YShare.apk">⬇ Download YShare</a>
<p class="s">1. Tap the button. If the phone warns about the file, tap <b>Download anyway</b>.<br>
2. Open <b>YShare.apk</b> from the notification or the Downloads folder.<br>
3. If asked, allow installing apps from this browser, then tap <b>Install</b>.</p>
<p class="s">Size: ${humanSize(apk.length())}</p></body></html>"""
                val b = html.toByteArray(Charsets.UTF_8)
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(b)
            }
            out.flush()
        } catch (_: Exception) {
        } finally { try { s.close() } catch (_: Exception) {} }
    }
}

/** Give YShare to a phone that does not have it yet: QR link (offline), Bluetooth or any other app. */
class ShareAppActivity : Activity() {
    private lateinit var box: LinearLayout
    private val tick = object : Runnable { override fun run() { build(); mainHandler.postDelayed(this, 5000) } }
    private var lastIps = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Db.init(this)
        AppServer.start(this)
        val root = vbox().apply { setBackgroundColor(C.BG) }
        val top = hbox().apply { setPadding(dp(6), dp(12), dp(10), dp(12)); setBackgroundColor(C.CARD) }
        top.addView(label("←", 30f, C.TEXT, true).apply { setPadding(dp(10), 0, dp(12), 0); setOnClickListener { finish() } })
        top.addView(label("Give YShare to a phone", 22f, C.TEXT, true))
        root.addView(top)
        box = vbox().apply { setPadding(dp(16), dp(10), dp(16), dp(30)) }
        root.addView(ScrollView(this).apply { addView(box) }, LinearLayout.LayoutParams(MATCH, 0, 1f))
        setContentView(root)
    }

    override fun onResume() { super.onResume(); lastIps = "-"; mainHandler.removeCallbacks(tick); tick.run() }
    override fun onPause() { super.onPause(); mainHandler.removeCallbacks(tick) }
    override fun onDestroy() { AppServer.stop(); super.onDestroy() }

    private fun build() {
        val ips = Net.myIps()
        val key = ips.joinToString() + AppServer.port
        if (key == lastIps) return
        lastIps = key
        box.removeAllViews()

        box.addView(label("Way 1: QR code — no internet needed", 21f, C.ACCENT, true))
        if (ips.isEmpty() || AppServer.port == 0) {
            box.addView(label("⚠ This phone is not on Wi-Fi or hotspot yet.\n\nTurn on your hotspot (or join a Wi-Fi), then come back here.", 19f, C.ORANGE).lin(t = dp(10)))
            box.addView(bigButton("Hotspot help", C.BLUE) { startActivity(Intent(this, HotspotActivity::class.java)) }.lin(t = dp(12)))
        } else {
            val link = "http://${ips.first()}:${AppServer.port}/"
            box.addView(label("1. The other phone joins the same Wi-Fi, or your hotspot.\n2. It opens its camera and scans this code (or types the link in its browser).\n3. It taps Download, then Install.", 19f, C.TEXT).lin(t = dp(10)))
            val size = minOf(resources.displayMetrics.widthPixels - dp(80), dp(300))
            box.addView(ImageView(this).apply { setImageBitmap(qrBitmap(link, size)); setBackgroundColor(Color.WHITE); setPadding(dp(10), dp(10), dp(10), dp(10)) },
                LinearLayout.LayoutParams(size, size).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(14) })
            box.addView(label(link, 22f, C.TEXT, true).apply { gravity = Gravity.CENTER; setTextIsSelectable(true) }.lin(t = dp(10)))
            if (ips.size > 1) box.addView(label("Other links: " + ips.drop(1).joinToString("  ") { "http://$it:${AppServer.port}/" }, 15f, C.SUB).lin(t = dp(6)))
            box.addView(label("Keep this screen open until the download finishes.", 17f, C.SUB).lin(t = dp(8)))
        }

        box.addView(label("Way 2: Bluetooth or another app", 21f, C.ACCENT, true).lin(t = dp(28)))
        box.addView(label("Sends the YShare app file. Pick Bluetooth (works with no internet), or WhatsApp, Gmail and so on. Some phones refuse app files over Bluetooth — then use Way 1.", 18f, C.TEXT).lin(t = dp(8)))
        box.addView(bigButton("📤  Send the YShare app", C.BLUE) { sendApk() }.lin(t = dp(12)))
    }

    private fun sendApk() {
        try {
            val out = File(cacheDir, "share/YShare.apk").apply { parentFile?.mkdirs() }
            File(applicationInfo.sourceDir).inputStream().use { i -> out.outputStream().use { i.copyTo(it) } }
            val u = FileProvider.getUriForFile(this, "$packageName.files", out)
            val i = Intent(Intent.ACTION_SEND).setType("application/vnd.android.package-archive").putExtra(Intent.EXTRA_STREAM, u)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(i, "Send YShare with"))
        } catch (_: Exception) { toast("Could not prepare the app file") }
    }
}
