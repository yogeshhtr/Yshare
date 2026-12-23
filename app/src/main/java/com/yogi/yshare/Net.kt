@file:Suppress("DEPRECATION")

package com.yogi.yshare

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** One open connection to another phone, over Wi-Fi (TCP) or Bluetooth (RFCOMM). Same protocol on both. */
class Conn(val i: DataInputStream, val o: DataOutputStream, private val closer: Closeable, val bt: Boolean, private val sock: Socket? = null) : Closeable {
    fun timeout(ms: Int) { try { sock?.soTimeout = ms } catch (_: Exception) {} }
    override fun close() { try { o.flush() } catch (_: Exception) {}; try { closer.close() } catch (_: Exception) {} }
}

fun DataOutputStream.json(o: JSONObject) {
    val b = o.toString().toByteArray(Charsets.UTF_8)
    writeInt(b.size); write(b); flush()
}

fun DataInputStream.json(): JSONObject {
    val n = readInt()
    if (n < 0 || n > 4_000_000) throw IOException("bad header")
    val b = ByteArray(n); readFully(b)
    return JSONObject(String(b, Charsets.UTF_8))
}

/** A file picked to send. */
class Pick(val uri: Uri, val name: String, val size: Long, val rel: String = "")

object Net {
    const val TCP_PORT = 47320
    const val UDP_PORT = 47321
    const val NSD_TYPE = "_yshare._tcp."
    private const val MAGIC = "YSHARE1\n"

    lateinit var app: Context
    @Volatile var port = 0
    @Volatile var running = false
    private var server: ServerSocket? = null
    private var udp: DatagramSocket? = null

    /** bytes done per transfer, key = chat/id */
    val progress = ConcurrentHashMap<String, Long>()
    val cancelled: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    val active: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private val textExec = Executors.newCachedThreadPool()
    private val fileExec = Executors.newFixedThreadPool(2)

    // ------------------------------------------------------------ change listeners (always called on the main thread)

    /** full = something besides progress changed (new message, new phone…). */
    val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private val pendingFull = AtomicBoolean(false)
    private val pendingAny = AtomicBoolean(false)

    fun changed(full: Boolean = true) {
        if (full) pendingFull.set(true)
        if (pendingAny.getAndSet(true)) return
        mainHandler.postDelayed({
            pendingAny.set(false)
            val f = pendingFull.getAndSet(false)
            for (l in listeners) try { l(f) } catch (_: Exception) {}
        }, if (full) 120L else 400L)
    }

    fun key(m: Msg) = m.chat + "/" + m.id

    // ------------------------------------------------------------ start / stop

    @Synchronized fun start(c: Context) {
        if (running) return
        app = c.applicationContext
        Db.init(app)
        running = true
        thread(name = "yshare-server") { serverLoop() }
        thread(name = "yshare-udp") { udpLoop() }
        thread(name = "yshare-beacon") { beaconLoop() }
        mainHandler.postDelayed({ startNsd() }, 1500)
        if (Me.p.getBoolean("webOn", false)) Web.start()
    }

    @Synchronized fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) {}
        try { udp?.close() } catch (_: Exception) {}
        stopNsd()
        Bt.stopServer()
        val webWasOn = Me.p.getBoolean("webOn", false)
        Web.stop()
        Me.p.edit().putBoolean("webOn", webWasOn).apply()
    }

    fun meJson(t: String): JSONObject = JSONObject().put("t", t).put("v", 1).put("id", Me.id).put("name", Me.name).put("av", Me.av).put("port", port)

    fun blocked(id: String) = Me.p.getStringSet("blocked", emptySet())!!.contains(id)
    fun setBlocked(id: String, b: Boolean) {
        val s = HashSet(Me.p.getStringSet("blocked", emptySet())!!)
        if (b) s.add(id) else s.remove(id)
        Me.p.edit().putStringSet("blocked", s).apply()
    }

    /** Update what we know about a phone from anything it sent us. */
    fun learn(h: JSONObject, ip: String?, bt: String?): Peer? {
        val id = h.optString("id")
        if (id.isEmpty() || id == Me.id) return null
        val old = Db.peers[id]
        val p = old ?: Peer(id, "", "")
        val wasOnline = p.onWifi || (System.currentTimeMillis() - p.btSeen < 60_000)
        var dirty = old == null
        val name = h.optString("name").take(40)
        val av = h.optString("av").take(8)
        if (name.isNotEmpty() && name != p.name) { p.name = name; dirty = true }
        if (av.isNotEmpty() && av != p.av) { p.av = av; dirty = true }
        if (ip != null) {
            val port = h.optInt("port", 0)
            val cleanIp = ip.removePrefix("/").removePrefix("::ffff:")
            if (cleanIp != p.ip || (port > 0 && port != p.port)) { p.ip = cleanIp; if (port > 0) p.port = port; dirty = true }
            p.seen = System.currentTimeMillis()
        }
        if (bt != null) {
            if (bt != p.bt) { p.bt = bt; dirty = true }
            p.btSeen = System.currentTimeMillis()
        }
        if (dirty) Db.savePeer(p) else Db.peers[id] = p
        if (!wasOnline || dirty) {
            changed()
            if (!wasOnline && old != null) retryFailed(p)
        }
        return p
    }

    // ------------------------------------------------------------ server side

    private fun serverLoop() {
        while (running) {
            val ss = try {
                ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(TCP_PORT)) }
            } catch (_: Exception) {
                try { ServerSocket(0) } catch (_: Exception) { null }
            }
            if (ss == null) { Thread.sleep(3000); continue }
            server = ss
            port = ss.localPort
            changed()
            try {
                while (running) {
                    val s = ss.accept()
                    thread(name = "yshare-in") { handle(s) }
                }
            } catch (_: Exception) {}
            try { ss.close() } catch (_: Exception) {}
            if (running) Thread.sleep(1000)
        }
    }

    private fun handle(s: Socket) {
        try {
            s.soTimeout = 30_000
            s.tcpNoDelay = true
            val ip = s.inetAddress.hostAddress ?: ""
            val i = DataInputStream(BufferedInputStream(s.getInputStream(), 65536))
            val o = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 65536))
            serve(Conn(i, o, s, false, s), ip, null)
        } catch (_: Exception) {
        } finally { try { s.close() } catch (_: Exception) {} }
    }

    /** Handles one request from another phone (Wi-Fi or Bluetooth). */
    fun serve(c: Conn, ip: String?, bt: String?) {
        val h = c.i.json()
        if (blocked(h.optString("id"))) return
        val p = learn(h, ip, bt) ?: return
        when (h.optString("t")) {
            "hello" -> c.o.json(meJson("hello"))
            "msg" -> { receiveText(p, h); c.o.json(JSONObject().put("ok", true)) }
            "file" -> receiveFile(p, h, c)
            "call" -> { c.o.json(JSONObject().put("ok", true)); Calls.onSignal(p, h, ip) }
        }
    }

    /** Which chat an incoming message belongs to; creates the group if it is new to us. */
    private fun chatFor(p: Peer, h: JSONObject): String {
        val g = h.optString("g")
        if (g.isEmpty()) return p.id
        val gm = h.optJSONArray("gm") ?: JSONArray()
        val members = ArrayList<String>()
        for (k in 0 until gm.length()) {
            val o = gm.optJSONObject(k) ?: continue
            val id = o.optString("id")
            if (id.isEmpty() || id == Me.id) continue
            members.add(id)
            if (Db.peers[id] == null) Db.savePeer(Peer(id, o.optString("name").take(40), o.optString("av").take(8)))
        }
        if (!members.contains(p.id)) members.add(p.id)
        val name = h.optString("gn").ifEmpty { "Group" }.take(40)
        val old = Db.groups[g]
        if (old == null || old.name != name || old.members.toSet() != members.toSet()) Db.saveGroup(Group(g, name, members))
        return g
    }

    private fun receiveText(p: Peer, h: JSONObject) {
        val chat = chatFor(p, h)
        val mid = h.optString("mid").ifEmpty { newId() }
        if (Db.msg(mid, chat) != null) return
        val m = Msg(mid, chat, p.id, false, "text", text = h.optString("text").take(20_000), state = Msg.RECEIVED, seen = Me.openChat == chat)
        Db.saveMsg(m)
        NetService.notifyMsg(m)
        changed()
    }

    private fun safeName(s: String): String {
        val n = s.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\u0000-\\u001f:*?\"<>|]"), "_").trim().take(120)
        return if (n.isEmpty() || n == "." || n == "..") "file" else n
    }

    private fun safeRel(s: String): String =
        s.split('/', '\\').map { it.replace(Regex("[\\u0000-\\u001f:*?\"<>|]"), "_").trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }.take(8).joinToString("/")

    fun partsDir(): File = (app.getExternalFilesDir("parts") ?: File(app.filesDir, "parts")).apply { mkdirs() }

    private fun receiveFile(p: Peer, h: JSONObject, c: Conn) {
        val chat = chatFor(p, h)
        val mid = h.optString("mid")
        val name = safeName(h.optString("name"))
        val size = h.optLong("size", -1)
        val rel = safeRel(h.optString("rel"))
        if (mid.isEmpty() || size < 0) return
        var m = Db.msg(mid, chat)
        if (m != null && m.state == Msg.RECEIVED) { c.o.json(JSONObject().put("have", true)); return }
        val part = File(partsDir(), "$mid.part")
        if (m == null) {
            m = Msg(mid, chat, p.id, false, "file", text = rel, name = name, size = size, state = Msg.RECEIVING, seen = Me.openChat == chat)
            Db.saveMsg(m)
            NetService.notifyMsg(m)
        } else Db.setState(m, Msg.RECEIVING)
        val k = key(m)
        cancelled.remove(k)
        var off = if (part.exists() && part.length() <= size) part.length() else { part.delete(); 0L }
        if (partsDir().usableSpace < size - off + 20L * 1024 * 1024) {
            c.o.json(JSONObject().put("offset", -1).put("err", "full"))
            Db.setState(m, Msg.FAILED)
            NetService.notifyText("Phone is full", "Not enough space for $name (${humanSize(size)})")
            changed(); return
        }
        c.o.json(JSONObject().put("offset", off))
        active.add(k)
        progress[k] = off
        changed()
        try {
            FileOutputStream(part, true).use { fo ->
                val buf = ByteArray(128 * 1024)
                var lastUi = 0L
                while (off < size) {
                    if (k in cancelled) throw IOException("cancelled")
                    val n = c.i.read(buf, 0, minOf(buf.size.toLong(), size - off).toInt())
                    if (n < 0) throw IOException("cut")
                    fo.write(buf, 0, n)
                    off += n
                    progress[k] = off
                    val now = System.currentTimeMillis()
                    if (now - lastUi > 300) { lastUi = now; changed(false) }
                }
            }
            val uri = publish(part, name, rel)
            Db.setState(m, Msg.RECEIVED, uri)
            try { c.o.json(JSONObject().put("ok", true)) } catch (_: Exception) {}
        } catch (e: Exception) {
            Db.setState(m, Msg.FAILED)
        } finally {
            active.remove(k)
            progress.remove(k)
            changed()
        }
    }

    /** Moves a finished file into Download/YShare so the gallery and file manager can see it. Returns its uri. */
    fun publish(part: File, name: String, rel: String): String {
        val sub = if (rel.isNotEmpty()) "YShare/$rel" else "YShare"
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val cr = app.contentResolver
                val mime = mimeOf(name).let { if (it == "*/*") "application/octet-stream" else it }
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + sub)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw IOException("no uri")
                try {
                    (cr.openOutputStream(uri) ?: throw IOException("no stream")).use { os -> part.inputStream().use { it.copyTo(os, 256 * 1024) } }
                } catch (e: Exception) { try { cr.delete(uri, null, null) } catch (_: Exception) {}; throw e }
                cv.clear(); cv.put(MediaStore.MediaColumns.IS_PENDING, 0)
                cr.update(uri, cv, null, null)
                part.delete()
                return uri.toString()
            } catch (_: Exception) { /* fall back to the app's own folder below */ }
        }
        var dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), sub)
        if (Build.VERSION.SDK_INT >= 29 || !(dir.mkdirs() || dir.isDirectory) || !dir.canWrite())
            dir = File(app.getExternalFilesDir(null) ?: app.filesDir, "Received/" + rel).apply { mkdirs() }
        var dest = File(dir, name)
        var n = 1
        val base = name.substringBeforeLast('.', name); val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        while (dest.exists()) { dest = File(dir, "$base ($n)$ext"); n++ }
        if (!part.renameTo(dest)) { part.inputStream().use { i -> FileOutputStream(dest).use { i.copyTo(it, 256 * 1024) } }; part.delete() }
        try { MediaScannerConnection.scanFile(app, arrayOf(dest.path), null, null) } catch (_: Exception) {}
        return Uri.fromFile(dest).toString()
    }

    // ------------------------------------------------------------ client side

    /** Opens a connection to a phone: Wi-Fi first, Bluetooth if that is all we have. */
    fun open(p: Peer, allowBt: Boolean = true): Conn {
        var err: Exception? = null
        if (p.ip.isNotEmpty() && p.port > 0 && (p.onWifi || !allowBt || p.bt.isEmpty())) {
            try { return tcp(p.ip, p.port) } catch (e: Exception) { err = e }
        }
        if (allowBt && p.bt.isNotEmpty() && Bt.usable()) {
            try { return Bt.connect(p.bt) } catch (e: Exception) { err = e }
        }
        if (p.ip.isNotEmpty() && p.port > 0 && !p.onWifi && p.bt.isNotEmpty()) {
            try { return tcp(p.ip, p.port) } catch (e: Exception) { err = e }
        }
        throw err ?: IOException("not nearby")
    }

    fun tcp(ip: String, port: Int, timeout: Int = 3500): Conn {
        val s = Socket()
        try {
            s.connect(InetSocketAddress(ip, port), timeout)
            s.soTimeout = 30_000
            s.tcpNoDelay = true
            s.sendBufferSize = 512 * 1024
        } catch (e: Exception) { try { s.close() } catch (_: Exception) {}; throw e }
        return Conn(DataInputStream(BufferedInputStream(s.getInputStream(), 65536)), DataOutputStream(BufferedOutputStream(s.getOutputStream(), 128 * 1024)), s, false, s)
    }

    /** Asks a phone at an address who it is. Used by QR code, typed address and NSD. */
    fun hello(ip: String, port: Int): Peer? = try {
        tcp(ip, port).use { c ->
            c.o.json(meJson("hello"))
            learn(c.i.json(), ip, null)
        }
    } catch (_: Exception) { null }

    /** People a message to [chat] must reach. */
    fun targets(chat: String): List<String> = Db.groups[chat]?.members ?: listOf(chat)

    private fun header(t: String, m: Msg): JSONObject {
        val h = meJson(t).put("mid", m.id)
        val g = Db.groups[m.chat]
        if (g != null) {
            val gm = JSONArray()
            gm.put(JSONObject().put("id", Me.id).put("name", Me.name).put("av", Me.av))
            for (id in g.members) { val p = Db.peers[id]; gm.put(JSONObject().put("id", id).put("name", p?.name ?: "").put("av", p?.av ?: "")) }
            h.put("g", g.id).put("gn", g.name).put("gm", gm)
        }
        return h
    }

    fun sendText(chat: String, text: String) {
        val m = Msg(newId(), chat, Me.id, true, "text", text = text, state = if (chat == Web.ID) Msg.SENT else Msg.SENDING)
        Db.saveMsg(m)
        changed()
        if (chat == Web.ID) return   // the laptop's browser picks it up
        textExec.execute { deliverText(m) }
    }

    private fun deliverText(m: Msg) {
        var ok = 0
        for (pid in targets(m.chat)) {
            val p = Db.peers[pid] ?: continue
            try {
                open(p).use { c -> c.o.json(header("msg", m).put("text", m.text)); c.i.json(); ok++ }
            } catch (_: Exception) {}
        }
        Db.setState(m, if (ok > 0) Msg.SENT else Msg.FAILED)
        changed()
    }

    fun sendFiles(chat: String, picks: List<Pick>) {
        for (pk in picks) {
            val m = Msg(newId(), chat, Me.id, true, "file", text = pk.rel, name = pk.name, size = pk.size, uri = pk.uri.toString(), state = if (chat == Web.ID) Msg.SENT else Msg.SENDING)
            Db.saveMsg(m)
            if (chat == Web.ID) continue   // the laptop downloads it from the page
            progress[key(m)] = 0L
            fileExec.execute { deliverFile(m) }
        }
        changed()
    }

    fun retry(m: Msg) {
        if (!m.mine || key(m) in active || m.chat == Web.ID) return
        cancelled.remove(key(m))
        Db.setState(m, Msg.SENDING)
        changed()
        if (m.kind == "file") fileExec.execute { deliverFile(m) } else textExec.execute { deliverText(m) }
    }

    fun cancel(m: Msg) { cancelled.add(key(m)) }

    private fun retryFailed(p: Peer) {
        for (m in Db.msgs(p.id, 50)) if (m.mine && m.state == Msg.FAILED && m.kind != "call") retry(m)
    }

    @Volatile var lastError = ""

    private fun deliverFile(m: Msg) {
        val k = key(m)
        active.add(k)
        val ts = targets(m.chat)
        var ok = 0
        try {
            ts.forEachIndexed { idx, pid ->
                val p = Db.peers[pid] ?: return@forEachIndexed
                if (k in cancelled) return@forEachIndexed
                try {
                    if (sendFileTo(p, m) { done -> progress[k] = (idx * m.size + done) / ts.size }) ok++
                } catch (e: Exception) { lastError = e.message ?: "" }
            }
        } finally {
            active.remove(k)
            progress.remove(k)
        }
        Db.setState(m, if (ok > 0 && k !in cancelled) Msg.SENT else Msg.FAILED)
        changed()
    }

    /** Opens a picked file, starting [off] bytes in. */
    private fun openSource(uri: Uri, off: Long): InputStream {
        val cr = app.contentResolver
        try {
            val pfd = cr.openFileDescriptor(uri, "r")
            if (pfd != null) {
                val f = ParcelFileDescriptor.AutoCloseInputStream(pfd)
                try { if (off > 0) f.channel.position(off); return f } catch (_: Exception) { try { f.close() } catch (_: Exception) {} }
            }
        } catch (_: Exception) {}
        val s = cr.openInputStream(uri) ?: throw IOException("cannot open")
        var left = off
        while (left > 0) {
            val k = s.skip(left)
            if (k > 0) left -= k else { if (s.read() < 0) break; left-- }
        }
        return s
    }

    private fun sendFileTo(p: Peer, m: Msg, onBytes: (Long) -> Unit): Boolean {
        val k = key(m)
        open(p).use { c ->
            if (c.bt && m.size > Bt.MAX) throw IOException("Too big for Bluetooth")
            c.o.json(header("file", m).put("name", m.name).put("size", m.size).put("rel", m.text))
            val r = c.i.json()
            if (r.optBoolean("have")) { onBytes(m.size); return true }
            val off = r.optLong("offset", 0)
            if (off < 0) throw IOException(if (r.optString("err") == "full") "Their phone is full" else "Refused")
            var done = off
            onBytes(done)
            openSource(Uri.parse(m.uri), off).use { ins ->
                val buf = ByteArray(128 * 1024)
                var lastUi = 0L
                while (done < m.size) {
                    if (k in cancelled) throw IOException("cancelled")
                    val n = ins.read(buf, 0, minOf(buf.size.toLong(), m.size - done).toInt())
                    if (n < 0) throw IOException("file shorter than expected")
                    c.o.write(buf, 0, n)
                    done += n
                    onBytes(done)
                    val now = System.currentTimeMillis()
                    if (now - lastUi > 300) { lastUi = now; changed(false) }
                }
            }
            c.o.flush()
            c.timeout(10 * 60_000)   // the other phone may need a moment to save a big file
            return c.i.json().optBoolean("ok")
        }
    }

    // ------------------------------------------------------------ discovery: UDP broadcast

    private fun udpLoop() {
        while (running) {
            try {
                val s = DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(UDP_PORT)) }
                udp = s
                val buf = ByteArray(4096)
                while (running) {
                    val pk = DatagramPacket(buf, buf.size)
                    s.receive(pk)
                    val txt = String(pk.data, pk.offset, pk.length, Charsets.UTF_8)
                    if (!txt.startsWith(MAGIC)) continue
                    try {
                        val h = JSONObject(txt.substring(MAGIC.length))
                        val id = h.optString("id")
                        if (id == Me.id || blocked(id)) continue
                        val before = Db.peers[id]?.onWifi == true
                        learn(h, pk.address.hostAddress, null)
                        if (!before) beaconTo(pk.address)   // answer right away so they see us too
                    } catch (_: Exception) {}
                }
            } catch (_: Exception) {}
            try { udp?.close() } catch (_: Exception) {}
            if (running) Thread.sleep(2000)
        }
    }

    private fun beaconBytes(): ByteArray = (MAGIC + meJson("beacon").toString()).toByteArray(Charsets.UTF_8)

    private fun beaconTo(a: InetAddress) {
        try {
            val b = beaconBytes()
            val s = udp ?: return
            s.send(DatagramPacket(b, b.size, a, UDP_PORT))
        } catch (_: Exception) {}
    }

    private fun beaconLoop() {
        var tick = 0
        while (running) {
            if (port > 0) {
                val targets = LinkedHashSet<InetAddress>()
                try { targets.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) {}
                try {
                    for (ni in NetworkInterface.getNetworkInterfaces()) {
                        if (!ni.isUp || ni.isLoopback) continue
                        for (ia in ni.interfaceAddresses) ia.broadcast?.let { targets.add(it) }
                    }
                } catch (_: Exception) {}
                for (a in targets) beaconTo(a)
                // phones we knew on this network: ask them directly too (broadcast is blocked on some routers)
                if (tick % 5 == 0) for (p in Db.peers.values) if (!p.onWifi && p.ip.isNotEmpty() && isLocal(p.ip)) try { beaconTo(InetAddress.getByName(p.ip)) } catch (_: Exception) {}
            }
            if (tick % 3 == 0) { Bt.ensureServer(); changed() }
            tick++
            Thread.sleep(3000)
        }
    }

    private fun isLocal(ip: String) = ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")

    /** This phone's addresses on Wi-Fi / hotspot. */
    fun myIps(): List<String> {
        val out = ArrayList<String>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                val n = ni.name.lowercase()
                if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("dummy") || n.startsWith("tun")) continue
                for (a in ni.inetAddresses) if (a is Inet4Address && !a.isLoopbackAddress) a.hostAddress?.let { out.add(it) }
            }
        } catch (_: Exception) {}
        return out.sortedBy { if (it.startsWith("192.168.")) 0 else 1 }
    }

    fun qrText(): String = "YSHARE:1|${Me.id}|$port|${myIps().joinToString(",")}"

    /** Reads a scanned QR code; returns the phone if we could reach it. */
    fun connectQr(text: String): Peer? {
        val t = text.trim()
        if (t.startsWith("YSHARE:1|")) {
            val parts = t.split('|')
            val port = parts.getOrNull(2)?.toIntOrNull() ?: TCP_PORT
            for (ip in parts.getOrNull(3)?.split(',').orEmpty()) if (ip.isNotBlank()) hello(ip.trim(), port)?.let { return it }
            return null
        }
        // a typed address like 192.168.1.5 or 192.168.1.5:47320
        val ip = t.substringBefore(':')
        val port = t.substringAfter(':', "").toIntOrNull() ?: TCP_PORT
        return if (ip.isNotEmpty()) hello(ip, port) else null
    }

    // ------------------------------------------------------------ discovery: NSD (mDNS), helps where broadcast is filtered

    private var nsd: NsdManager? = null
    private var regListener: NsdManager.RegistrationListener? = null
    private var discListener: NsdManager.DiscoveryListener? = null
    private val resolveQueue = ArrayList<NsdServiceInfo>()
    private var resolving = false

    private fun startNsd() {
        if (!running) return
        if (port == 0) { mainHandler.postDelayed({ startNsd() }, 1000); return }
        try {
            val m = app.getSystemService(Context.NSD_SERVICE) as NsdManager
            nsd = m
            val myPort = port
            val info = NsdServiceInfo().apply { serviceName = "YShare-" + Me.id; serviceType = NSD_TYPE; setPort(myPort) }
            val rl = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(si: NsdServiceInfo) {}
                override fun onRegistrationFailed(si: NsdServiceInfo, code: Int) {}
                override fun onServiceUnregistered(si: NsdServiceInfo) {}
                override fun onUnregistrationFailed(si: NsdServiceInfo, code: Int) {}
            }
            m.registerService(info, NsdManager.PROTOCOL_DNS_SD, rl)
            regListener = rl
            val dl = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(t: String) {}
                override fun onDiscoveryStopped(t: String) {}
                override fun onStartDiscoveryFailed(t: String, code: Int) {}
                override fun onStopDiscoveryFailed(t: String, code: Int) {}
                override fun onServiceLost(si: NsdServiceInfo) {}
                override fun onServiceFound(si: NsdServiceInfo) {
                    val n = si.serviceName ?: return
                    if (!n.startsWith("YShare-") || n == "YShare-" + Me.id) return
                    val id = n.removePrefix("YShare-")
                    if (Db.peers[id]?.onWifi == true) return
                    synchronized(resolveQueue) { resolveQueue.add(si) }
                    nextResolve()
                }
            }
            m.discoverServices(NSD_TYPE, NsdManager.PROTOCOL_DNS_SD, dl)
            discListener = dl
        } catch (_: Exception) {}
    }

    private fun nextResolve() {
        val m = nsd ?: return
        val si = synchronized(resolveQueue) {
            if (resolving || resolveQueue.isEmpty()) return
            resolving = true
            resolveQueue.removeAt(0)
        }
        try {
            m.resolveService(si, object : NsdManager.ResolveListener {
                override fun onResolveFailed(s: NsdServiceInfo, code: Int) { synchronized(resolveQueue) { resolving = false }; nextResolve() }
                override fun onServiceResolved(s: NsdServiceInfo) {
                    synchronized(resolveQueue) { resolving = false }
                    val host = s.host?.hostAddress
                    if (host != null) thread { hello(host, s.port) }
                    nextResolve()
                }
            })
        } catch (_: Exception) { synchronized(resolveQueue) { resolving = false } }
    }

    private fun stopNsd() {
        val m = nsd ?: return
        try { regListener?.let { m.unregisterService(it) } } catch (_: Exception) {}
        try { discListener?.let { m.stopServiceDiscovery(it) } } catch (_: Exception) {}
        regListener = null; discListener = null; nsd = null
    }

    // ------------------------------------------------------------ helpers for picked files

    fun pickOf(uri: Uri, rel: String = ""): Pick? {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: return null)
            return if (f.isFile) Pick(uri, f.name, f.length(), rel) else null
        }
        var name = ""; var size = -1L
        try {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { q ->
                if (q.moveToFirst()) {
                    name = q.getString(0) ?: ""
                    if (!q.isNull(1)) size = q.getLong(1)
                }
            }
        } catch (_: Exception) {}
        if (size < 0) try { app.contentResolver.openFileDescriptor(uri, "r")?.use { size = it.statSize } } catch (_: Exception) {}
        if (name.isEmpty()) name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        if (size < 0) {
            // size unknown: keep a copy so we know exactly how much to send
            try {
                val f = File(app.cacheDir, "send/" + newId() + "/" + safeName(name)).apply { parentFile?.mkdirs() }
                app.contentResolver.openInputStream(uri)?.use { i -> FileOutputStream(f).use { i.copyTo(it) } } ?: return null
                return Pick(Uri.fromFile(f), f.name, f.length(), rel)
            } catch (_: Exception) { return null }
        }
        return Pick(uri, name, size, rel)
    }
}
