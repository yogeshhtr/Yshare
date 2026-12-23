@file:Suppress("DEPRECATION")

package com.yogi.yshare

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var content: LinearLayout
    private lateinit var status: TextView
    private lateinit var meAvatar: LinearLayout
    private lateinit var banner: TextView
    private var share: ArrayList<Uri>? = null
    private var shareText: String? = null

    private val listener: (Boolean) -> Unit = { full -> if (full) rebuild() }
    private val tick = object : Runnable {
        override fun run() { rebuild(); mainHandler.postDelayed(this, 5000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Db.init(this)
        NetService.start(this)

        val root = vbox().apply { setBackgroundColor(C.BG) }
        val top = hbox().apply { setPadding(dp(16), dp(14), dp(16), dp(10)) }
        meAvatar = hbox()
        top.addView(meAvatar)
        val tv = vbox()
        tv.addView(label("YShare", 28f, C.TEXT, true))
        status = label("", 16f, C.SUB)
        tv.addView(status)
        top.addView(tv.lin(0, WRAP, 1f, l = dp(12)))
        top.addView(label("⚙", 26f, C.SUB).apply {
            setPadding(dp(10), dp(6), dp(4), dp(6)); setOnClickListener { settingsMenu() }
        })
        root.addView(top)

        banner = label("", 19f, Color.BLACK, true).apply {
            setBackgroundColor(C.ORANGE); setPadding(dp(16), dp(14), dp(16), dp(14)); visibility = View.GONE
            setOnClickListener { share = null; shareText = null; visibility = View.GONE }
        }
        root.addView(banner)

        content = vbox().apply { setPadding(dp(14), dp(4), dp(14), dp(30)) }
        root.addView(ScrollView(this).apply { addView(content); isFillViewport = true }, LinearLayout.LayoutParams(MATCH, 0, 1f))
        setContentView(root)

        handleIntent(intent)
        askStartPermissions()
        if (Me.name.isEmpty()) profileDialog(true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        i ?: return
        val uris = ArrayList<Uri>()
        when (i.action) {
            Intent.ACTION_SEND -> {
                (i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { uris.add(it) }
                if (uris.isEmpty()) shareText = i.getStringExtra(Intent.EXTRA_TEXT)
            }
            Intent.ACTION_SEND_MULTIPLE -> i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
            else -> return
        }
        if (uris.isNotEmpty()) share = uris
        if (share != null || shareText != null) {
            banner.text = if (share != null) "Tap a person or group to send ${share!!.size} item(s) to.   ✕" else "Tap a person or group to send this text to.   ✕"
            banner.visibility = View.VISIBLE
        }
    }

    private fun askStartPermissions() {
        if (Build.VERSION.SDK_INT < 23) return
        val want = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) want.add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT <= 28) want.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val missing = want.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onResume() {
        super.onResume()
        Net.listeners.add(listener)
        mainHandler.removeCallbacks(tick)
        tick.run()
    }

    override fun onPause() {
        super.onPause()
        Net.listeners.remove(listener)
        mainHandler.removeCallbacks(tick)
    }

    // ------------------------------------------------------------ the home screen

    private fun tile(emoji: String, text: String, color: Int, f: () -> Unit): LinearLayout = vbox().apply {
        gravity = Gravity.CENTER
        background = rounded(color, dpf(20f))
        setPadding(dp(8), dp(12), dp(8), dp(12))
        minimumHeight = dp(104)
        addView(label(emoji, 32f).apply { gravity = Gravity.CENTER })
        addView(label(text, 18f, C.TEXT, true).apply { gravity = Gravity.CENTER })
        isClickable = true
        setOnClickListener { f() }
    }

    private fun row(a: View, b: View): LinearLayout = hbox().apply {
        addView(a.lin(0, WRAP, 1f, r = dp(6)))
        addView(b.lin(0, WRAP, 1f, l = dp(6)))
    }.lin(t = dp(12))

    private fun section(s: String) = label(s, 18f, C.SUB, true).lin(t = dp(22), b = dp(6), l = dp(4))

    private fun rebuild() {
        meAvatar.removeAllViews()
        meAvatar.addView(avatar(Me.av, Me.id, 58).apply { setOnClickListener { profileDialog(false) } })
        val ips = Net.myIps()
        status.text = when {
            ips.isEmpty() -> "⚠ Not on Wi-Fi. Turn on Wi-Fi or hotspot."
            Net.port == 0 -> "Starting…"
            else -> "✅ Ready, ${Me.name.ifEmpty { "friend" }}"
        }

        content.removeAllViews()
        content.addView(row(tile("📷", "Scan QR", C.BLUE) { scan() }, tile("🔳", "My QR code", C.CARD2) { myQr() }))
        content.addView(row(tile("👥", "New group", C.CARD2) { newGroup() }, tile("📂", "Received files", C.CARD2) { startActivity(Intent(this, FilesActivity::class.java)) }))
        content.addView(row(tile("📶", "No Wi-Fi?\nHotspot", C.CARD2) { startActivity(Intent(this, HotspotActivity::class.java)) }, tile("🔵", "Bluetooth", C.CARD2) { bluetooth() }))
        content.addView(row(tile("💻", if (Web.on) "Laptop\n(on)" else "Use on a\nlaptop", if (Web.on) C.MINE else C.CARD2) { startActivity(Intent(this, LaptopActivity::class.java)) },
            tile("📲", "Give YShare\nto a phone", C.CARD2) { startActivity(Intent(this, ShareAppActivity::class.java)) }))

        val now = System.currentTimeMillis()
        val nearby = Db.peers.values.filter { it.id != Web.ID && !Net.blocked(it.id) && (it.onWifi || now - it.btSeen < 60_000) }.sortedBy { it.name.lowercase() }
        content.addView(section("NEARBY NOW"))
        if (nearby.isEmpty()) {
            content.addView(label("Nobody yet.\n\nOpen YShare on the other phone too. Both phones must be on the same Wi-Fi, or one phone joins the other's hotspot.\n\nStill not showing? Tap Scan QR and scan the other phone's QR code.", 18f, C.SUB).apply {
                background = rounded(C.CARD, dpf(18f)); setPadding(dp(16), dp(16), dp(16), dp(16))
            })
        } else for (p in nearby) content.addView(peerCard(p))

        // all chats: groups and people we have talked to
        data class Item(val id: String, val time: Long)
        val nearIds = nearby.map { it.id }.toSet()
        val items = ArrayList<Item>()
        for (g in Db.groups.values) items.add(Item(g.id, Db.lastMsg(g.id)?.time ?: 0L))
        for (p in Db.peers.values) if (p.id !in nearIds && !Net.blocked(p.id)) {
            val last = Db.lastMsg(p.id) ?: continue
            items.add(Item(p.id, last.time))
        }
        if (items.isNotEmpty()) {
            content.addView(section("CHATS"))
            for (item in items.sortedByDescending { it.time }) {
                val g = Db.groups[item.id]
                if (g != null) content.addView(groupCard(g)) else Db.peers[item.id]?.let { p -> content.addView(peerCard(p)) }
            }
        }
    }

    private fun card(av: View, name: String, sub: String, unread: Int, dot: String, open: () -> Unit, long: () -> Unit): View {
        val c = hbox().apply {
            background = rounded(C.CARD, dpf(18f)); setPadding(dp(12), dp(12), dp(12), dp(12))
            isClickable = true; setOnClickListener { open() }; setOnLongClickListener { long(); true }
        }
        c.addView(av)
        val v = vbox()
        v.addView(label((if (dot.isNotEmpty()) "$dot " else "") + name, 21f, C.TEXT, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        if (sub.isNotEmpty()) v.addView(label(sub, 16f, C.SUB).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        c.addView(v.lin(0, WRAP, 1f, l = dp(12)))
        if (unread > 0) c.addView(label(if (unread > 99) "99+" else "$unread", 16f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER; minWidth = dp(32); setPadding(dp(8), dp(4), dp(8), dp(4))
            background = rounded(C.RED, dpf(16f))
        })
        return c.lin(t = dp(8))
    }

    private fun preview(chat: String): String {
        val m = Db.lastMsg(chat) ?: return ""
        val who = if (m.mine) "You: " else if (chat.startsWith("g_")) Db.nameOf(m.from) + ": " else ""
        return who + when (m.kind) { "file" -> fileEmoji(m.name) + " " + m.name; else -> m.text }
    }

    private fun peerCard(p: Peer): View {
        val now = System.currentTimeMillis()
        val dot = when { p.onWifi -> "🟢"; now - p.btSeen < 60_000 -> "🔵"; else -> "" }
        val sub = preview(p.id).ifEmpty { if (p.onWifi) "On Wi-Fi — tap to chat or send" else if (dot == "🔵") "On Bluetooth (slow)" else "" }
        return card(avatar(p.av, p.id), p.name.ifEmpty { "Phone" }, sub, Db.unread(p.id), dot, { openChat(p.id) }, { peerMenu(p) })
    }

    private fun groupCard(g: Group): View {
        val av = avatar("👥", g.id)
        return card(av, g.name, preview(g.id).ifEmpty { "${g.members.size + 1} people" }, Db.unread(g.id), "", { openChat(g.id) }, { groupMenu(g) })
    }

    private fun openChat(id: String) {
        val i = Intent(this, ChatActivity::class.java).putExtra("chat", id)
        share?.let { i.putParcelableArrayListExtra("share", it); i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        shareText?.let { i.putExtra("shareText", it) }
        share = null; shareText = null; banner.visibility = View.GONE
        startActivity(i)
    }

    private fun peerMenu(p: Peer) {
        val opts = arrayOf("Open chat", if (Net.blocked(p.id)) "Unblock" else "Block this phone", "Delete chat and contact")
        AlertDialog.Builder(this).setTitle(p.name).setItems(opts) { _, w ->
            when (w) {
                0 -> openChat(p.id)
                1 -> { Net.setBlocked(p.id, !Net.blocked(p.id)); rebuild() }
                2 -> confirm("Delete the chat with ${p.name}?") { Db.deletePeer(p.id); rebuild() }
            }
        }.show()
    }

    private fun groupMenu(g: Group) {
        AlertDialog.Builder(this).setTitle(g.name).setItems(arrayOf("Open chat", "Delete group")) { _, w ->
            if (w == 0) openChat(g.id) else confirm("Delete the group ${g.name} from this phone?") { Db.deleteGroup(g.id); rebuild() }
        }.show()
    }

    private fun confirm(q: String, f: () -> Unit) {
        AlertDialog.Builder(this).setMessage(q).setPositiveButton("Yes") { _, _ -> f() }.setNegativeButton("No", null).show()
    }

    private fun settingsMenu() {
        val opts = arrayOf("Change my name and picture", "How YShare works", "Turn off YShare (stop receiving)")
        AlertDialog.Builder(this).setItems(opts) { _, w ->
            when (w) {
                0 -> profileDialog(false)
                1 -> help()
                2 -> { NetService.stop(this); finishAffinity() }
            }
        }.show()
    }

    private fun help() {
        AlertDialog.Builder(this).setTitle("How YShare works").setMessage(
            "• No internet and no account needed.\n\n" +
            "• Wi-Fi or hotspot: both phones on the same Wi-Fi, or one phone turns on its hotspot and the other joins it. " +
            "Then you can chat, make groups, send any file (photos, videos, apps, documents, whole folders) and make voice calls. Big files are fast, and a cut transfer carries on where it stopped when you tap it again.\n\n" +
            "• Bluetooth: only for phones that are already paired. Slow: chat and small files (up to 25 MB). No calls.\n\n" +
            "• Files you receive are saved in Download › YShare.\n\n" +
            "• Your chats stay on this phone only."
        ).setPositiveButton("OK", null).show()
    }

    // ------------------------------------------------------------ name and picture

    private fun profileDialog(first: Boolean) {
        val box = vbox().apply { setPadding(dp(20), dp(10), dp(20), 0) }
        box.addView(label("Your name (others will see it)", 18f, C.SUB))
        val e = EditText(this).apply { setText(Me.name); setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f); hint = "Name" }
        box.addView(e)
        box.addView(label("Your picture", 18f, C.SUB).lin(t = dp(12)))
        var chosen = Me.av
        val views = ArrayList<TextView>()
        var rowV: LinearLayout? = null
        AVATARS.forEachIndexed { k, a ->
            if (k % 7 == 0) { rowV = hbox(); box.addView(rowV) }
            val t = label(a, 26f).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(6), 0, dp(6))
                background = if (a == chosen) rounded(0x332FC2A0, dpf(10f), dp(2), C.ACCENT) else null
            }
            t.setOnClickListener {
                chosen = a
                for (v in views) v.background = if (v.text.toString() == a) rounded(0x332FC2A0, dpf(10f), dp(2), C.ACCENT) else null
            }
            views.add(t)
            rowV!!.addView(t.lin(0, WRAP, 1f))
        }
        val d = AlertDialog.Builder(this).setTitle(if (first) "Welcome to YShare" else "Me").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                Me.name = e.text.toString().trim().ifEmpty { Build.MODEL ?: "Phone" }.take(40)
                Me.av = chosen
                rebuild(); Net.changed()
            }
        if (!first) d.setNegativeButton("Cancel", null) else d.setCancelable(false)
        d.show()
    }

    // ------------------------------------------------------------ QR, groups, Bluetooth

    private fun scan() { startActivityForResult(Intent(this, QrActivity::class.java), 5) }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 5 && resultCode == RESULT_OK) {
            val text = data?.getStringExtra("SCAN_RESULT") ?: return
            connect(text)
        }
        if (requestCode == 7) mainHandler.postDelayed({ bluetooth() }, 500)
    }

    private fun connect(text: String) {
        if (text.startsWith("http")) { toast("That is a download link, not a YShare code. Scan the code from 'My QR code' on the other phone."); return }
        toast("Connecting…")
        thread {
            val p = Net.connectQr(text)
            ui {
                if (p != null) { toast("Connected to ${p.name}"); openChat(p.id) }
                else toast("Could not reach that phone. Both phones must be on the same Wi-Fi or hotspot, with YShare open.")
            }
        }
    }

    private fun myQr() {
        val box = vbox().apply { setPadding(dp(16), dp(10), dp(16), dp(6)); gravity = Gravity.CENTER_HORIZONTAL }
        val ips = Net.myIps()
        if (ips.isEmpty()) box.addView(label("⚠ This phone is not on Wi-Fi or hotspot yet.", 18f, C.RED, true).lin(b = dp(8)))
        val size = minOf(resources.displayMetrics.widthPixels - dp(100), dp(300))
        box.addView(ImageView(this).apply { setImageBitmap(qrBitmap(Net.qrText(), size)); setBackgroundColor(Color.WHITE); setPadding(dp(10), dp(10), dp(10), dp(10)) }, LinearLayout.LayoutParams(size, size))
        box.addView(label("${Me.av} ${Me.name}", 24f, C.TEXT, true).apply { gravity = Gravity.CENTER }.lin(t = dp(10)))
        box.addView(label("On the other phone: open YShare, tap Scan QR, and point it here.", 17f, C.SUB).apply { gravity = Gravity.CENTER }.lin(t = dp(6)))
        if (ips.isNotEmpty()) box.addView(label("Address: ${ips.first()}:${Net.port}", 16f, C.SUB).apply { gravity = Gravity.CENTER }.lin(t = dp(6)))
        AlertDialog.Builder(this).setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Done", null)
            .setNeutralButton("Type an address") { _, _ -> ask("Other phone's address", hint = "192.168.1.5", number = true) { if (it.isNotEmpty()) connect(it) } }
            .show()
    }

    private fun newGroup() {
        val people = Db.peers.values.filter { it.id != Web.ID && !Net.blocked(it.id) }.sortedBy { it.name.lowercase() }
        if (people.isEmpty()) { toast("First connect with the people you want in the group."); return }
        val box = vbox().apply { setPadding(dp(20), dp(10), dp(20), 0) }
        val e = EditText(this).apply { hint = "Group name, e.g. Family"; setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f) }
        box.addView(e)
        box.addView(label("Who is in it?", 18f, C.SUB).lin(t = dp(10)))
        val checks = people.map { p -> CheckBox(this).apply { text = "${p.av} ${p.name}"; setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f); setPadding(dp(4), dp(8), 0, dp(8)) } }
        checks.forEach { box.addView(it) }
        AlertDialog.Builder(this).setTitle("New group").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Make group") { _, _ ->
                val members = people.filterIndexed { k, _ -> checks[k].isChecked }.map { it.id }
                if (members.isEmpty()) { toast("Choose at least one person"); return@setPositiveButton }
                val g = Group("g_" + newId(), e.text.toString().trim().ifEmpty { "Family" }.take(40), members)
                Db.saveGroup(g)
                Net.sendText(g.id, "👥 I made the group “${g.name}”")
                openChat(g.id)
            }.setNegativeButton("Cancel", null).show()
    }

    private fun bluetooth() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 6); return
        }
        val a = Bt.adapter()
        if (a == null) { toast("This phone has no Bluetooth"); return }
        if (!Bt.usable()) {
            try { startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 7) } catch (_: Exception) { toast("Please turn on Bluetooth") }
            return
        }
        Bt.ensureServer()
        val devs = Bt.bonded()
        val box = vbox().apply { setPadding(dp(20), dp(10), dp(20), dp(4)) }
        box.addView(label("Bluetooth is slow. Use it for chat and small files (up to 25 MB). Calls and big videos need Wi-Fi or hotspot.\n\nBoth phones must be paired first, and YShare must be open on the other phone.", 17f, C.SUB))
        var dlg: AlertDialog? = null
        if (devs.isEmpty()) box.addView(label("No paired phones yet.", 19f, C.TEXT, true).lin(t = dp(12)))
        for (d in devs) {
            box.addView(label("🔵  " + Bt.deviceName(d), 21f, C.TEXT, true).apply {
                setPadding(dp(8), dp(14), dp(8), dp(14))
                setOnClickListener {
                    dlg?.dismiss()
                    toast("Connecting by Bluetooth…")
                    val mac = d.address
                    thread {
                        val p = Bt.hello(mac)
                        ui { if (p != null) openChat(p.id) else toast("Could not connect. Open YShare on that phone, with Bluetooth on.") }
                    }
                }
            })
        }
        dlg = AlertDialog.Builder(this).setTitle("Bluetooth").setView(ScrollView(this).apply { addView(box) })
            .setNeutralButton("Pair a phone") { _, _ -> try { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) } catch (_: Exception) {} }
            .setPositiveButton("Close", null).show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 6) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) bluetooth()
            else toast("YShare needs the Nearby devices permission to use Bluetooth")
        }
    }
}
