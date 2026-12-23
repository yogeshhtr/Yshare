package com.yogi.yshare

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * Laptop mode: a small web page served by the phone on the local network.
 * Any browser on the same Wi-Fi or hotspot can chat with the phone, send it files and download files from it.
 * The link carries a secret code, so other people on the same Wi-Fi cannot get in. Nothing goes over the internet.
 */
object Web {
    const val ID = "laptop"
    const val PORT = 47323
    @Volatile private var ss: ServerSocket? = null
    @Volatile var port = 0
    val on get() = ss != null

    var token: String
        get() {
            var t = Me.p.getString("webToken", "")!!
            if (t.isEmpty()) { t = newToken(); Me.p.edit().putString("webToken", t).apply() }
            return t
        }
        set(v) { Me.p.edit().putString("webToken", v).apply() }

    private fun newToken(): String {
        val abc = "abcdefghjkmnpqrstuvwxyz23456789"
        val r = SecureRandom()
        return (1..8).map { abc[r.nextInt(abc.length)] }.joinToString("")
    }

    fun newCode() { token = newToken() }

    fun links(): List<String> = Net.myIps().map { "http://$it:$port/?k=$token" }

    @Synchronized fun start() {
        if (ss != null) return
        if (Db.peers[ID] == null) Db.savePeer(Peer(ID, "Laptop / computer", "💻"))
        val s = try { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PORT)) } }
        catch (_: Exception) { try { ServerSocket(0) } catch (_: Exception) { return } }
        ss = s
        port = s.localPort
        Me.p.edit().putBoolean("webOn", true).apply()
        thread(name = "yshare-laptop") {
            try { while (true) { val k = s.accept(); thread { handle(k) } } } catch (_: Exception) {}
        }
        Net.changed()
    }

    @Synchronized fun stop() {
        try { ss?.close() } catch (_: Exception) {}
        ss = null; port = 0
        Me.p.edit().putBoolean("webOn", false).apply()
        Net.changed()
    }

    // ------------------------------------------------------------ tiny HTTP

    private class Req(val method: String, val path: String, val q: Map<String, String>, val headers: Map<String, String>, val body: InputStream) {
        val length: Long get() = headers["content-length"]?.toLongOrNull() ?: -1L
    }

    private fun readHead(i: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 16384) {
            val b = i.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            sb.append(b.toChar())
            if (sb.endsWith("\r\n\r\n")) return sb.toString()
        }
        return null
    }

    private fun dec(s: String) = try { URLDecoder.decode(s, "UTF-8") } catch (_: Exception) { s }

    private fun handle(s: Socket) {
        try {
            s.soTimeout = 60_000
            val inp = BufferedInputStream(s.getInputStream(), 65536)
            val out = BufferedOutputStream(s.getOutputStream(), 65536)
            val head = readHead(inp) ?: return
            val lines = head.split("\r\n")
            val first = lines[0].split(' ')
            if (first.size < 2) return
            val target = first[1]
            val path = target.substringBefore('?')
            val q = HashMap<String, String>()
            target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.forEach { q[dec(it.substringBefore('='))] = dec(it.substringAfter('=', "")) }
            val h = HashMap<String, String>()
            for (l in lines.drop(1)) if (l.contains(':')) h[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim()
            val r = Req(first[0], path, q, h, inp)
            if (path == "/favicon.ico") { send(out, 404, "text/plain", "no".toByteArray()); return }
            if (q["k"] != token) { send(out, 403, "text/html; charset=utf-8", wrongPage().toByteArray(Charsets.UTF_8)); return }
            when (path) {
                "/" -> send(out, 200, "text/html; charset=utf-8", page().toByteArray(Charsets.UTF_8))
                "/api/state" -> send(out, 200, "application/json; charset=utf-8", state(q["since"]?.toLongOrNull() ?: 0L).toByteArray(Charsets.UTF_8))
                "/api/send" -> { sendText(r); send(out, 200, "application/json", "{\"ok\":true}".toByteArray()) }
                "/api/up" -> { upload(r); send(out, 200, "application/json", "{\"ok\":true}".toByteArray()) }
                "/f" -> download(out, q["c"] ?: "", q["id"] ?: "")
                else -> send(out, 404, "text/plain", "not found".toByteArray())
            }
        } catch (_: Exception) {
        } finally { try { s.close() } catch (_: Exception) {} }
    }

    private fun send(o: OutputStream, code: Int, type: String, body: ByteArray) {
        val msg = when (code) { 200 -> "OK"; 403 -> "Forbidden"; 404 -> "Not Found"; else -> "Error" }
        o.write("HTTP/1.1 $code $msg\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
        o.write(body); o.flush()
    }

    // ------------------------------------------------------------ the API

    private fun fileUrl(m: Msg) = "/f?k=$token&c=${URLEncoder.encode(m.chat, "UTF-8")}&id=${URLEncoder.encode(m.id, "UTF-8")}"

    private fun state(since: Long): String {
        val msgs = JSONArray()
        for (m in Db.msgs(ID, 300)) {
            val haveFile = m.kind == "file" && (m.mine || m.state == Msg.RECEIVED)
            val o = JSONObject().put("id", m.id).put("fromPhone", m.mine).put("kind", m.kind).put("text", m.text)
                .put("name", m.name).put("size", m.size).put("time", m.time).put("state", m.state)
            val done = Net.progress[Net.key(m)]
            if (done != null && m.size > 0) o.put("pct", (done * 100 / m.size).toInt())
            if (haveFile) o.put("url", fileUrl(m))
            msgs.put(o)
        }
        val files = JSONArray()
        for (m in Db.receivedFiles().take(300)) {
            if (m.chat == ID) continue
            files.put(JSONObject().put("name", m.name).put("size", m.size).put("time", m.time).put("from", Db.nameOf(m.from)).put("url", fileUrl(m)))
        }
        return JSONObject().put("phone", "${Me.av} ${Me.name}").put("msgs", msgs).put("files", files).put("since", since).toString()
    }

    private fun readBody(r: Req, max: Int): String {
        val n = r.length
        if (n < 0 || n > max) throw IOException("bad body")
        val b = ByteArray(n.toInt())
        var got = 0
        while (got < b.size) { val k = r.body.read(b, got, b.size - got); if (k < 0) break; got += k }
        return String(b, 0, got, Charsets.UTF_8)
    }

    private fun sendText(r: Req) {
        val text = readBody(r, 100_000).trim()
        if (text.isEmpty()) return
        val m = Msg(newId(), ID, ID, false, "text", text = text, state = Msg.RECEIVED, seen = Me.openChat == ID)
        Db.saveMsg(m)
        NetService.notifyMsg(m)
        Net.changed()
    }

    private fun upload(r: Req) {
        val size = r.length
        if (size < 0) throw IOException("no length")
        val name = r.q["name"].orEmpty().substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\u0000-\\u001f:*?\"<>|]"), "_").trim().ifEmpty { "file" }.take(120)
        val m = Msg(newId(), ID, ID, false, "file", name = name, size = size, state = Msg.RECEIVING, seen = Me.openChat == ID)
        Db.saveMsg(m)
        val k = Net.key(m)
        val part = File(Net.partsDir(), m.id + ".part")
        Net.active.add(k); Net.progress[k] = 0L
        Net.changed()
        try {
            if (Net.partsDir().usableSpace < size + 20L * 1024 * 1024) throw IOException("full")
            var done = 0L
            FileOutputStream(part).use { fo ->
                val buf = ByteArray(128 * 1024)
                var last = 0L
                while (done < size) {
                    val n = r.body.read(buf, 0, minOf(buf.size.toLong(), size - done).toInt())
                    if (n < 0) throw IOException("cut")
                    fo.write(buf, 0, n); done += n
                    Net.progress[k] = done
                    val now = System.currentTimeMillis()
                    if (now - last > 300) { last = now; Net.changed(false) }
                }
            }
            Db.setState(m, Msg.RECEIVED, Net.publish(part, name, "Laptop"))
            NetService.notifyMsg(m)
        } catch (e: Exception) {
            part.delete()
            Db.setState(m, Msg.FAILED)
            throw e
        } finally {
            Net.active.remove(k); Net.progress.remove(k)
            Net.changed()
        }
    }

    private fun download(o: OutputStream, chat: String, id: String) {
        val m = Db.msg(id, chat)
        if (m == null || m.kind != "file" || m.uri.isEmpty() || !(m.mine || m.state == Msg.RECEIVED)) { send(o, 404, "text/plain", "gone".toByteArray()); return }
        val ins = try { Net.app.contentResolver.openInputStream(Uri.parse(m.uri)) } catch (_: Exception) { null }
        if (ins == null) { send(o, 404, "text/plain", "That file is no longer on the phone".toByteArray()); return }
        ins.use {
            val enc = URLEncoder.encode(m.name, "UTF-8").replace("+", "%20")
            val ascii = m.name.replace(Regex("[^A-Za-z0-9 ._()-]"), "_")
            o.write(("HTTP/1.1 200 OK\r\nContent-Type: ${mimeOf(m.name).let { t -> if (t == "*/*") "application/octet-stream" else t }}\r\n" +
                (if (m.size > 0) "Content-Length: ${m.size}\r\n" else "") +
                "Content-Disposition: attachment; filename=\"$ascii\"; filename*=UTF-8''$enc\r\nConnection: close\r\n\r\n").toByteArray())
            it.copyTo(o, 128 * 1024)
            o.flush()
        }
    }

    // ------------------------------------------------------------ pages (no "dollar" signs inside: Kotlin strings)

    private fun wrongPage() = """<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>YShare</title></head>
<body style="font-family:sans-serif;background:#0E1621;color:#fff;padding:30px;font-size:22px">
<h1>YShare</h1><p>This link is old or wrong.</p><p>On the phone open <b>YShare › Use on a laptop</b> and open the link shown there.</p></body></html>"""

    private fun page(): String = """<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>YShare</title><style>
*{box-sizing:border-box}body{margin:0;font-family:system-ui,sans-serif;background:#0E1621;color:#fff;font-size:19px}
header{background:#182533;padding:14px 20px;display:flex;align-items:center;gap:14px}header h1{margin:0;font-size:26px}
#phone{color:#AAB8C6}main{display:flex;height:calc(100vh - 64px)}#chat{flex:2;display:flex;flex-direction:column;min-width:0}
#list{flex:1;overflow-y:auto;padding:16px}#side{flex:1;background:#131d29;overflow-y:auto;padding:16px;border-left:1px solid #22344A}
.m{max-width:75%;padding:10px 14px;border-radius:16px;margin:6px 0;word-wrap:break-word;white-space:pre-wrap}
.me{background:#1F6F5C;margin-left:auto}.ph{background:#22344A}.t{font-size:13px;color:#AAB8C6;margin-top:4px}
.call{text-align:center;color:#AAB8C6;font-size:15px}a{color:#7ff0cd}
#bar{display:flex;gap:10px;padding:12px;background:#182533}#txt{flex:1;font-size:19px;padding:12px 16px;border-radius:22px;border:0;background:#0E1621;color:#fff}
button,.btn{font-size:18px;font-weight:bold;border:0;border-radius:22px;padding:12px 20px;color:#fff;background:#2FC2A0;cursor:pointer}
.blue{background:#3D8BFF}#drop{border:3px dashed #3D8BFF;border-radius:18px;padding:22px;text-align:center;margin-bottom:16px;color:#AAB8C6}
#drop.over{background:#1d3150}.f{padding:8px 0;border-bottom:1px solid #22344A}.f small{color:#AAB8C6}
progress{width:100%;height:12px}#up{margin:8px 0}h2{font-size:20px;color:#2FC2A0;margin:8px 0}
@media(max-width:800px){main{flex-direction:column;height:auto}#list{height:60vh}#side{border:0}}
</style></head><body>
<header><h1>YShare</h1><span id="phone"></span></header>
<main><section id="chat"><div id="list"></div>
<div id="bar"><input id="txt" placeholder="Write a message to the phone" autocomplete="off">
<button onclick="sendText()">Send</button><label class="btn blue">Send files<input type="file" id="pick" multiple hidden></label></div></section>
<aside id="side"><div id="drop">Drop files here to send them to the phone</div><div id="up"></div>
<h2>Files on the phone</h2><div id="files"><small>Files the phone received from other phones show here.</small></div></aside></main>
<script>
var K=new URLSearchParams(location.search).get('k');var shown='';
function esc(s){return String(s).replace(/[&<>"]/g,function(c){return{'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]})}
function size(b){if(b<1024)return b+' B';if(b<1048576)return Math.round(b/1024)+' KB';if(b<1073741824)return (b/1048576).toFixed(1)+' MB';return (b/1073741824).toFixed(2)+' GB'}
function when(t){var d=new Date(t);return d.toLocaleString([], {day:'numeric',month:'short',hour:'numeric',minute:'2-digit'})}
function load(){fetch('/api/state?k='+K).then(function(r){if(r.status==403){document.body.innerHTML='<h1 style="padding:30px">This link is old. Open YShare on the phone for the new link.</h1>';throw 0}return r.json()}).then(function(s){
 document.getElementById('phone').textContent='connected to '+s.phone;
 var h='';s.msgs.forEach(function(m){
  if(m.kind=='call'){h+='<div class="call">'+esc(m.text)+'</div>';return}
  var body=m.kind=='file'?('📎 '+(m.url?'<a href="'+m.url+'">'+esc(m.name)+'</a>':esc(m.name))+' <small>('+size(m.size)+')</small>'+(m.pct!=null?'<progress max="100" value="'+m.pct+'"></progress>':'')+(m.state==2?' <small>⚠ stopped</small>':'')):esc(m.text);
  h+='<div class="m '+(m.fromPhone?'ph':'me')+'">'+body+'<div class="t">'+(m.fromPhone?'Phone':'This computer')+' · '+when(m.time)+'</div></div>'});
 if(h!=shown){var l=document.getElementById('list');var atEnd=l.scrollTop+l.clientHeight>=l.scrollHeight-40;l.innerHTML=h||'<p style="color:#AAB8C6">No messages yet. Write something, or send files.</p>';shown=h;if(atEnd)l.scrollTop=l.scrollHeight}
 var f='';s.files.forEach(function(x){f+='<div class="f"><a href="'+x.url+'">'+esc(x.name)+'</a><br><small>from '+esc(x.from)+' · '+size(x.size)+' · '+when(x.time)+'</small></div>'});
 if(f)document.getElementById('files').innerHTML=f;
}).catch(function(){})}
function sendText(){var t=document.getElementById('txt');var v=t.value.trim();if(!v)return;t.value='';fetch('/api/send?k='+K,{method:'POST',body:v}).then(load)}
document.getElementById('txt').addEventListener('keydown',function(e){if(e.key=='Enter')sendText()});
var queue=[],busy=false;
function addFiles(list){for(var i=0;i<list.length;i++)queue.push(list[i]);next()}
function next(){if(busy||!queue.length)return;busy=true;var file=queue.shift();var up=document.getElementById('up');
 up.innerHTML='Sending '+esc(file.name)+'… <progress id="pg" max="100" value="0"></progress>';
 var x=new XMLHttpRequest();x.open('POST','/api/up?k='+K+'&name='+encodeURIComponent(file.name));
 x.upload.onprogress=function(e){if(e.lengthComputable)document.getElementById('pg').value=e.loaded*100/e.total};
 x.onload=function(){up.innerHTML=x.status==200?'✓ Sent '+esc(file.name):'⚠ Could not send '+esc(file.name)+' (phone full?)';busy=false;load();next()};
 x.onerror=function(){up.innerHTML='⚠ Could not send '+esc(file.name);busy=false;next()};x.send(file)}
document.getElementById('pick').addEventListener('change',function(e){addFiles(e.target.files);e.target.value=''});
var d=document.getElementById('drop');
['dragover','dragenter'].forEach(function(n){document.addEventListener(n,function(e){e.preventDefault();d.classList.add('over')})});
['dragleave','drop'].forEach(function(n){document.addEventListener(n,function(e){e.preventDefault();d.classList.remove('over')})});
document.addEventListener('drop',function(e){if(e.dataTransfer&&e.dataTransfer.files.length)addFiles(e.dataTransfer.files)});
load();setInterval(load,1500);
</script></body></html>"""
}
