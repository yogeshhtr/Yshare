@file:Suppress("DEPRECATION")

package com.yogi.yshare

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.FileProvider
import java.io.File
import kotlin.concurrent.thread

class ChatActivity : Activity() {
    private lateinit var chat: String
    private var msgs: List<Msg> = emptyList()
    private lateinit var listView: ListView
    private lateinit var adapter: BaseAdapter
    private lateinit var titleTv: TextView
    private lateinit var sub: TextView
    private lateinit var avBox: LinearLayout
    private lateinit var callBtn: TextView
    private lateinit var input: EditText
    private lateinit var panel: LinearLayout
    private var cameraFile: File? = null
    private var recorder: MediaRecorder? = null
    private var recFile: File? = null

    private val isGroup get() = chat.startsWith("g_")
    private val peer get() = Db.peers[chat]

    private val listener: (Boolean) -> Unit = { full -> if (full) reload() else adapter.notifyDataSetChanged() }
    private val tick = object : Runnable { override fun run() { header(); mainHandler.postDelayed(this, 4000) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Db.init(this)
        NetService.start(this)
        chat = intent.getStringExtra("chat") ?: run { finish(); return }
        if (Db.groups[chat] == null && Db.peers[chat] == null) { finish(); return }

        val root = vbox().apply { setBackgroundColor(C.BG) }

        // top bar
        val top = hbox().apply { setPadding(dp(6), dp(10), dp(10), dp(10)); setBackgroundColor(C.CARD) }
        top.addView(label("←", 30f, C.TEXT, true).apply { setPadding(dp(10), 0, dp(12), 0); setOnClickListener { finish() } })
        avBox = hbox()
        top.addView(avBox)
        val tv = vbox()
        titleTv = label("", 22f, C.TEXT, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        sub = label("", 15f, C.SUB).apply { maxLines = 2 }
        tv.addView(titleTv); tv.addView(sub)
        top.addView(tv.lin(0, WRAP, 1f, l = dp(10)))
        callBtn = label("📞", 28f).apply {
            gravity = Gravity.CENTER; background = rounded(C.GREEN, dpf(26f))
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)); setOnClickListener { call() }
        }
        if (!isGroup) top.addView(callBtn)
        top.addView(label("⋮", 30f, C.TEXT, true).apply { setPadding(dp(14), 0, dp(6), 0); setOnClickListener { menu() } })
        root.addView(top)

        listView = ListView(this).apply {
            divider = null; dividerHeight = 0; transcriptMode = AbsListView.TRANSCRIPT_MODE_NORMAL; isStackFromBottom = true
            setPadding(dp(8), dp(6), dp(8), dp(6)); clipToPadding = false; selector = android.graphics.drawable.ColorDrawable(0)
        }
        adapter = object : BaseAdapter() {
            override fun getCount() = msgs.size
            override fun getItem(p: Int) = msgs[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, convertView: View?, parent: ViewGroup?): View = msgView(msgs[p])
        }
        listView.adapter = adapter
        root.addView(listView, LinearLayout.LayoutParams(MATCH, 0, 1f))

        // attach panel
        panel = vbox().apply { setPadding(dp(10), dp(8), dp(10), dp(4)); visibility = View.GONE; setBackgroundColor(C.CARD) }
        panel.addView(attachRow(tileBtn("🖼", "Photos\n& videos") { pickMedia() }, tileBtn("📷", "Camera") { camera() }, tileBtn("🎤", "Voice\nmessage") { voice() }))
        panel.addView(attachRow(tileBtn("📎", "Any file") { pickFiles() }, tileBtn("📁", "Whole\nfolder") { pickFolder() }, tileBtn("📦", "An app") { pickApp() }))
        root.addView(panel)

        // input bar
        val bar = hbox().apply { setPadding(dp(8), dp(8), dp(8), dp(10)); setBackgroundColor(C.CARD) }
        bar.addView(label("＋", 30f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER; background = rounded(C.BLUE, dpf(28f))
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
            setOnClickListener { panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        })
        input = EditText(this).apply {
            hint = "Write a message"; setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f); setTextColor(C.TEXT); setHintTextColor(C.SUB)
            maxLines = 5; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = rounded(C.BG, dpf(24f)); setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        bar.addView(input.lin(0, WRAP, 1f, l = dp(8), r = dp(8)))
        bar.addView(label("➤", 26f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER; background = rounded(C.ACCENT, dpf(28f))
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)); setOnClickListener { sendTyped() }
        })
        root.addView(bar)
        setContentView(root)

        header()
        reload()
        handleShare(intent)
    }

    private fun handleShare(i: Intent) {
        val uris: ArrayList<Uri>? = i.getParcelableArrayListExtra("share")
        if (!uris.isNullOrEmpty()) sendUris(uris)
        i.getStringExtra("shareText")?.let { if (it.isNotBlank()) Net.sendText(chat, it) }
        i.removeExtra("share"); i.removeExtra("shareText")
    }

    override fun onResume() {
        super.onResume()
        Me.openChat = chat
        NetService.cancelChat(chat)
        Net.listeners.add(listener)
        reload()
        mainHandler.removeCallbacks(tick); tick.run()
    }

    override fun onPause() {
        super.onPause()
        Me.openChat = ""
        Net.listeners.remove(listener)
        mainHandler.removeCallbacks(tick)
    }

    private fun reload() {
        msgs = Db.msgs(chat)
        Db.markSeen(chat)
        adapter.notifyDataSetChanged()
        header()
    }

    private fun header() {
        val g = Db.groups[chat]
        avBox.removeAllViews()
        if (g != null) {
            avBox.addView(avatar("👥", g.id, 46))
            titleTv.text = g.name
            val near = g.members.count { Db.peers[it]?.onWifi == true }
            sub.text = "${g.members.size + 1} people · $near nearby now"
        } else {
            val p = peer ?: return
            avBox.addView(avatar(p.av, p.id, 46))
            titleTv.text = p.name
            if (p.id == Web.ID) {
                sub.text = if (Web.on) "💻 Open the link on your computer (YShare › Use on a laptop)" else "💻 Laptop mode is off. Turn it on from the home screen."
                callBtn.visibility = View.GONE
                return
            }
            val bt = System.currentTimeMillis() - p.btSeen < 60_000 || (p.bt.isNotEmpty() && !p.onWifi)
            sub.text = when {
                p.onWifi -> "🟢 Nearby on Wi-Fi"
                bt -> "🔵 Bluetooth — chat and small files only"
                else -> "⚪ Not nearby now. Messages will go when they are back."
            }
            callBtn.alpha = if (p.onWifi) 1f else 0.4f
        }
    }

    // ------------------------------------------------------------ message rows

    private fun stateText(m: Msg): String {
        val k = Net.key(m)
        val done = Net.progress[k]
        if (done != null && (m.state == Msg.SENDING || m.state == Msg.RECEIVING) && m.size > 0) {
            val pct = (done * 100 / m.size).toInt()
            return (if (m.mine) "Sending" else "Receiving") + " $pct% · ${humanSize(done)} of ${humanSize(m.size)}"
        }
        return when (m.state) {
            Msg.SENDING -> if (m.kind == "file") "Waiting to send…" else "Sending…"
            Msg.SENT -> if (m.kind == "call") "" else "✓ Sent"
            Msg.FAILED -> if (m.mine) "⚠ Not sent — tap to try again" else "⚠ Stopped — ask them to send again"
            Msg.RECEIVING -> "Receiving…"
            else -> if (m.kind == "file") "Tap to open" else ""
        }
    }

    private fun msgView(m: Msg): View {
        val row = hbox().apply { setPadding(0, dp(4), 0, dp(4)) }
        val w = resources.displayMetrics.widthPixels
        if (m.kind == "call") {
            row.gravity = Gravity.CENTER
            row.addView(label(m.text + "  ·  " + timeText(m.time), 16f, C.SUB).apply {
                background = rounded(C.CARD, dpf(14f)); setPadding(dp(14), dp(8), dp(14), dp(8))
            })
            return row
        }
        row.gravity = if (m.mine) Gravity.END else Gravity.START
        val b = vbox().apply {
            background = rounded(if (m.mine) C.MINE else C.THEIRS, dpf(18f))
            setPadding(dp(14), dp(10), dp(14), dp(8))
        }
        if (isGroup && !m.mine) b.addView(label(Db.nameOf(m.from), 15f, C.AVATAR[m.from.hashCode().mod(C.AVATAR.size)], true))
        if (m.kind == "file") {
            val media = isImage(m.name) || isVideo(m.name)
            val haveFile = m.mine || m.state == Msg.RECEIVED
            if (media && haveFile) {
                val px = (w * 0.62f).toInt()
                val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; adjustViewBounds = false; setBackgroundColor(0x22000000) }
                b.addView(iv, LinearLayout.LayoutParams(px, (px * 0.75f).toInt()))
                Thumbs.load(this, m.uri, m.name, iv, px)
                if (isVideo(m.name)) b.addView(label("▶ Video · " + m.name, 17f, C.TEXT, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.MIDDLE }.lin(t = dp(6)))
            } else {
                val r = hbox()
                r.addView(label(fileEmoji(m.name), 38f))
                val t = vbox()
                t.addView(label(m.name, 18f, C.TEXT, true).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.MIDDLE })
                t.addView(label(humanSize(m.size) + if (m.text.isNotEmpty()) "  ·  📁 ${m.text}" else "", 15f, C.SUB).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.START })
                r.addView(t.lin(0, WRAP, 1f, l = dp(10)))
                b.addView(r)
            }
            val done = Net.progress[Net.key(m)]
            if (done != null && m.size > 0) {
                b.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 1000; progress = (done * 1000 / m.size).toInt()
                }, LinearLayout.LayoutParams(MATCH, dp(14)).apply { topMargin = dp(8) })
            }
        } else {
            b.addView(label(m.text, 21f, C.TEXT).apply { setTextIsSelectable(false) })
        }
        val st = stateText(m)
        b.addView(label(timeText(m.time) + if (st.isNotEmpty()) "   $st" else "", 14f, if (m.state == Msg.FAILED) C.ORANGE else C.SUB).lin(t = dp(4)))
        b.isClickable = true
        b.setOnClickListener { tap(m) }
        b.setOnLongClickListener { longPress(m); true }
        row.addView(b, LinearLayout.LayoutParams(WRAP, WRAP).apply { if (m.mine) leftMargin = w / 7 else rightMargin = w / 7 })
        return row
    }

    private fun tap(m: Msg) {
        when {
            m.mine && m.state == Msg.FAILED -> { Net.retry(m); toast("Trying again…") }
            m.kind == "file" && (m.mine || m.state == Msg.RECEIVED) && m.uri.isNotEmpty() -> openFile(m.uri, m.name)
            m.kind == "file" && m.state == Msg.RECEIVING -> toast("Still receiving. Please wait.")
        }
    }

    private fun longPress(m: Msg) {
        val opts = ArrayList<Pair<String, () -> Unit>>()
        val busy = Net.key(m) in Net.active
        if (m.kind == "file" && (m.mine || m.state == Msg.RECEIVED)) {
            opts.add("Open" to { openFile(m.uri, m.name) })
            opts.add("Share to another app" to { shareFile(m.uri, m.name) })
        }
        if (m.kind == "text") opts.add("Copy text" to {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("YShare", m.text)); toast("Copied")
        })
        if (m.mine && m.state == Msg.FAILED) opts.add("Try again" to { Net.retry(m) })
        if (m.mine && m.state == Msg.SENT) opts.add("Send again" to { Net.retry(m) })
        if (busy) opts.add("Stop" to { Net.cancel(m) })
        if (!busy) opts.add("Delete from this chat" to { Db.deleteMsg(m); reload() })
        AlertDialog.Builder(this).setItems(opts.map { it.first }.toTypedArray()) { _, w -> opts[w].second() }.show()
    }

    // ------------------------------------------------------------ sending

    private fun sendTyped() {
        val t = input.text.toString().trim()
        if (t.isEmpty()) return
        input.setText("")
        Net.sendText(chat, t)
    }

    private fun tileBtn(emoji: String, text: String, f: () -> Unit): View = vbox().apply {
        gravity = Gravity.CENTER; background = rounded(C.CARD2, dpf(16f)); setPadding(dp(4), dp(10), dp(4), dp(10))
        addView(label(emoji, 28f).apply { gravity = Gravity.CENTER })
        addView(label(text, 16f, C.TEXT, true).apply { gravity = Gravity.CENTER })
        isClickable = true
        setOnClickListener { panel.visibility = View.GONE; f() }
    }

    private fun attachRow(vararg v: View): LinearLayout = hbox().apply {
        for (x in v) addView(x.lin(0, WRAP, 1f, l = dp(4), r = dp(4), b = dp(8)))
    }

    private fun sendUris(uris: List<Uri>, rel: String = "") {
        if (uris.isEmpty()) return
        thread {
            val picks = uris.mapNotNull { Net.pickOf(it, rel) }
            ui {
                if (picks.isEmpty()) toast("Could not read that file")
                else sendPicks(picks)
            }
        }
    }

    private fun sendPicks(picks: List<Pick>) {
        val p = peer
        val viaBt = p != null && !p.onWifi && p.bt.isNotEmpty()
        if (viaBt) {
            val big = picks.filter { it.size > Bt.MAX }
            if (big.isNotEmpty()) toast("${big.size} file(s) are too big for Bluetooth (over 25 MB). Use Wi-Fi or hotspot for those.")
            val ok = picks.filter { it.size <= Bt.MAX }
            if (ok.isNotEmpty()) Net.sendFiles(chat, ok)
        } else Net.sendFiles(chat, picks)
    }

    private fun urisFrom(data: Intent?): List<Uri> {
        val out = ArrayList<Uri>()
        val clip = data?.clipData
        if (clip != null) for (k in 0 until clip.itemCount) clip.getItemAt(k).uri?.let { out.add(it) }
        else data?.data?.let { out.add(it) }
        return out
    }

    private fun pickMedia() {
        val i = Intent(Intent.ACTION_GET_CONTENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*")).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try { startActivityForResult(i, 11) } catch (_: Exception) { pickFiles() }
    }

    private fun pickFiles() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try { startActivityForResult(i, 12) } catch (_: Exception) {
            try { startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 12) }
            catch (_: Exception) { toast("No file picker on this phone") }
        }
    }

    private fun pickFolder() {
        try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 13) } catch (_: Exception) { toast("This phone cannot pick a folder") }
    }

    /** Send an installed app (its APK) to the other phone. */
    private fun pickApp() {
        val pm = packageManager
        val apps = pm.getInstalledApplications(0)
            .filter { (it.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0 || it.packageName == packageName }
            .map { it to (pm.getApplicationLabel(it).toString()) }
            .sortedBy { it.second.lowercase() }
        if (apps.isEmpty()) { toast("No apps found"); return }
        AlertDialog.Builder(this).setTitle("Send which app?").setItems(apps.map { it.second }.toTypedArray()) { _, w ->
            val (info, name) = apps[w]
            val f = File(info.sourceDir)
            if (!f.canRead()) { toast("Cannot read that app"); return@setItems }
            thread {
                try {
                    val out = File(cacheDir, "apps/${name.replace(Regex("[^A-Za-z0-9 ._-]"), "_")}.apk").apply { parentFile?.mkdirs() }
                    f.inputStream().use { i -> out.outputStream().use { i.copyTo(it) } }
                    ui { sendPicks(listOf(Pick(Uri.fromFile(out), out.name, out.length()))) }
                } catch (_: Exception) { toast("Could not copy that app") }
            }
        }.show()
    }

    private fun need(perm: String, code: Int): Boolean {
        if (Build.VERSION.SDK_INT < 23 || checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) return true
        requestPermissions(arrayOf(perm), code)
        return false
    }

    private fun camera() {
        if (!need(Manifest.permission.CAMERA, 31)) return
        try {
            val f = File(filesDir, "camera/YShare_${System.currentTimeMillis()}.jpg").apply { parentFile?.mkdirs() }
            cameraFile = f
            val u = FileProvider.getUriForFile(this, "$packageName.files", f)
            val i = Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, u)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            i.clipData = ClipData.newRawUri("photo", u)
            startActivityForResult(i, 14)
        } catch (_: Exception) { toast("No camera app found") }
    }

    private fun voice() {
        if (!need(Manifest.permission.RECORD_AUDIO, 32)) return
        val f = File(filesDir, "voice/Voice_${System.currentTimeMillis()}.m4a").apply { parentFile?.mkdirs() }
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(44100)
            r.setAudioEncodingBitRate(64000)
            r.setOutputFile(f.path)
            r.prepare()
            r.start()
        } catch (_: Exception) { try { r.release() } catch (_: Exception) {}; toast("Could not start recording"); return }
        recorder = r; recFile = f
        val started = System.currentTimeMillis()
        val tv = label("🔴 Recording… 0:00", 26f, C.TEXT, true).apply { gravity = Gravity.CENTER; setPadding(dp(20), dp(30), dp(20), dp(20)) }
        val t = object : Runnable {
            override fun run() {
                if (recorder == null) return
                val s = (System.currentTimeMillis() - started) / 1000
                tv.text = "🔴 Recording… ${s / 60}:${String.format("%02d", s % 60)}"
                mainHandler.postDelayed(this, 500)
            }
        }
        t.run()
        AlertDialog.Builder(this).setView(tv).setCancelable(false)
            .setPositiveButton("Stop and send") { _, _ -> stopVoice(true) }
            .setNegativeButton("Cancel") { _, _ -> stopVoice(false) }.show()
    }

    private fun stopVoice(send: Boolean) {
        val r = recorder ?: return
        recorder = null
        var ok = true
        try { r.stop() } catch (_: Exception) { ok = false }
        try { r.release() } catch (_: Exception) {}
        val f = recFile ?: return
        if (send && ok && f.length() > 0) sendPicks(listOf(Pick(Uri.fromFile(f), f.name, f.length())))
        else f.delete()
    }

    override fun onDestroy() {
        if (recorder != null) stopVoice(false)
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            11 -> sendUris(urisFrom(data))
            12 -> {
                val u = urisFrom(data)
                for (x in u) try { contentResolver.takePersistableUriPermission(x, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
                sendUris(u)
            }
            13 -> {
                val tree = data?.data ?: return
                try { contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
                toast("Looking inside the folder…")
                thread {
                    val picks = try { walkTree(tree) } catch (_: Exception) { emptyList() }
                    ui {
                        if (picks.isEmpty()) { toast("That folder is empty"); return@ui }
                        val total = picks.sumOf { it.size }
                        AlertDialog.Builder(this).setMessage("Send the folder ${picks.first().rel.substringBefore('/')}?\n\n${picks.size} files, ${humanSize(total)}")
                            .setPositiveButton("Send") { _, _ -> sendPicks(picks) }.setNegativeButton("Cancel", null).show()
                    }
                }
            }
            14 -> {
                val f = cameraFile ?: return
                if (f.length() > 0) sendPicks(listOf(Pick(Uri.fromFile(f), f.name, f.length())))
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val ok = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (!ok) { toast("YShare needs that permission for this"); return }
        when (requestCode) { 31 -> camera(); 32 -> voice(); 33 -> call() }
    }

    // ------------------------------------------------------------ calls and menu

    private fun call() {
        val p = peer ?: return
        if (!p.onWifi) { toast("Calls need both phones on the same Wi-Fi or hotspot."); return }
        if (!need(Manifest.permission.RECORD_AUDIO, 33)) return
        val st = Calls.start(p)
        if (st == null) { toast("Already on a call"); startActivity(Intent(this, CallActivity::class.java)); return }
        startActivity(Intent(this, CallActivity::class.java))
    }

    private fun menu() {
        val g = Db.groups[chat]
        if (g != null) {
            AlertDialog.Builder(this).setTitle(g.name).setItems(arrayOf("Who is in this group", "Rename group", "Delete group from this phone")) { _, w ->
                when (w) {
                    0 -> AlertDialog.Builder(this).setTitle("Members")
                        .setMessage((listOf("${Me.av} ${Me.name} (you)") + g.members.map { id -> Db.peers[id]?.let { "${it.av} ${it.name}" } ?: "Someone" }).joinToString("\n"))
                        .setPositiveButton("OK", null).show()
                    1 -> ask("Group name", g.name) { n -> if (n.isNotEmpty()) { g.name = n.take(40); Db.saveGroup(g); header(); Net.sendText(chat, "✏ I renamed the group to “${g.name}”") } }
                    2 -> AlertDialog.Builder(this).setMessage("Delete this group and its messages from this phone?")
                        .setPositiveButton("Delete") { _, _ -> Db.deleteGroup(chat); finish() }.setNegativeButton("Cancel", null).show()
                }
            }.show()
            return
        }
        val p = peer ?: return
        val opts = arrayOf("Connect by Bluetooth", if (Net.blocked(p.id)) "Unblock" else "Block this phone", "Clear this chat")
        AlertDialog.Builder(this).setTitle(p.name).setItems(opts) { _, w ->
            when (w) {
                0 -> if (p.bt.isEmpty()) toast("Use the Bluetooth button on the home screen to connect a paired phone first.") else {
                    toast("Connecting by Bluetooth…")
                    thread { val ok = Bt.hello(p.bt) != null; ui { toast(if (ok) "Connected by Bluetooth" else "Could not connect by Bluetooth"); header() } }
                }
                1 -> { Net.setBlocked(p.id, !Net.blocked(p.id)); toast(if (Net.blocked(p.id)) "Blocked" else "Unblocked") }
                2 -> AlertDialog.Builder(this).setMessage("Clear all messages with ${p.name}? (Files stay in Download › YShare.)")
                    .setPositiveButton("Clear") { _, _ -> for (m in Db.msgs(chat, 100000)) Db.deleteMsg(m); reload() }.setNegativeButton("Cancel", null).show()
            }
        }.show()
    }
}
