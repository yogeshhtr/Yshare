package com.yogi.yshare

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView

/** Use YShare from a laptop or computer: open a link in any browser on the same Wi-Fi or hotspot. */
class LaptopActivity : Activity() {
    private lateinit var box: LinearLayout
    private var shown = ""
    private val tick = object : Runnable { override fun run() { build(); mainHandler.postDelayed(this, 4000) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Db.init(this)
        NetService.start(this)
        val root = vbox().apply { setBackgroundColor(C.BG) }
        val top = hbox().apply { setPadding(dp(6), dp(12), dp(10), dp(12)); setBackgroundColor(C.CARD) }
        top.addView(label("←", 30f, C.TEXT, true).apply { setPadding(dp(10), 0, dp(12), 0); setOnClickListener { finish() } })
        top.addView(label("Use on a laptop", 22f, C.TEXT, true))
        root.addView(top)
        box = vbox().apply { setPadding(dp(16), dp(12), dp(16), dp(30)) }
        root.addView(ScrollView(this).apply { addView(box) }, LinearLayout.LayoutParams(MATCH, 0, 1f))
        setContentView(root)
    }

    override fun onResume() { super.onResume(); shown = "-"; mainHandler.removeCallbacks(tick); tick.run() }
    override fun onPause() { super.onPause(); mainHandler.removeCallbacks(tick) }

    private fun build() {
        val ips = Net.myIps()
        val key = "${Web.on}|${Web.port}|${Web.token}|" + ips.joinToString()
        if (key == shown) return
        shown = key
        box.removeAllViews()
        box.addView(label("Chat and send files between this phone and a laptop or computer. It works in any browser, with no app to install and no internet.", 19f, C.SUB))

        if (!Web.on) {
            box.addView(bigButton("💻  Turn on laptop mode", C.ACCENT) { Web.start(); build() }.lin(t = dp(20)))
            return
        }
        if (ips.isEmpty()) {
            box.addView(label("⚠ This phone is not on Wi-Fi or hotspot. Join the same Wi-Fi as the laptop, or turn on your hotspot and connect the laptop to it.", 19f, C.ORANGE).lin(t = dp(16)))
        } else {
            val link = Web.links().first()
            box.addView(label("1. Connect the laptop to the same Wi-Fi as this phone (or to this phone's hotspot).\n2. On the laptop, open a browser and type this link:", 19f, C.TEXT).lin(t = dp(16)))
            box.addView(label(link, 24f, C.ACCENT, true).apply {
                gravity = Gravity.CENTER; setTextIsSelectable(true)
                background = rounded(C.CARD, dpf(16f)); setPadding(dp(12), dp(16), dp(12), dp(16))
            }.lin(t = dp(12)))
            box.addView(label("Or scan this with the laptop's or tablet's camera:", 17f, C.SUB).lin(t = dp(14)))
            val size = minOf(resources.displayMetrics.widthPixels - dp(100), dp(260))
            box.addView(ImageView(this).apply { setImageBitmap(qrBitmap(link, size)); setBackgroundColor(Color.WHITE); setPadding(dp(10), dp(10), dp(10), dp(10)) },
                LinearLayout.LayoutParams(size, size).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(8) })
            if (ips.size > 1) box.addView(label("If that link does not open, try: " + Web.links().drop(1).joinToString("  "), 15f, C.SUB).apply { setTextIsSelectable(true) }.lin(t = dp(10)))
            box.addView(label("🔒 The last part of the link (k=${Web.token}) is a secret code. Only someone with this link can get in. Don't share it.", 16f, C.SUB).lin(t = dp(14)))
        }
        box.addView(bigButton("💬  Open the laptop chat", C.BLUE) {
            startActivity(Intent(this, ChatActivity::class.java).putExtra("chat", Web.ID))
        }.lin(t = dp(18)))
        box.addView(label("Files from the laptop are saved in Download › YShare › Laptop. To send files to the laptop, open the laptop chat and tap ＋.", 16f, C.SUB).lin(t = dp(8)))
        box.addView(bigButton("🔑  Make a new secret code", C.CARD2) {
            AlertDialog.Builder(this).setMessage("Make a new link? The old link will stop working.")
                .setPositiveButton("Yes") { _, _ -> Web.newCode(); build() }.setNegativeButton("No", null).show()
        }.lin(t = dp(18)))
        box.addView(bigButton("Turn off laptop mode", C.RED) { Web.stop(); build() }.lin(t = dp(12)))
    }
}
