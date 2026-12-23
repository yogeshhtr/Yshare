@file:Suppress("DEPRECATION")

package com.yogi.yshare

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

/** One voice call. */
class CallState(val cid: String, val peer: Peer, val outgoing: Boolean) {
    @Volatile var state = "ringing"     // ringing, active, ended
    @Volatile var remoteIp = ""
    @Volatile var remotePort = 0
    @Volatile var muted = false
    @Volatile var speaker = false
    @Volatile var started = 0L
    @Volatile var endReason = ""
    val sock = DatagramSocket(0)
    var audio: Audio? = null
}

object Calls {
    @Volatile var cur: CallState? = null

    fun start(p: Peer): CallState? {
        if (cur != null) return null
        val st = try { CallState(newId(), p, true) } catch (_: Exception) { return null }
        st.remoteIp = p.ip
        cur = st
        Net.changed()
        thread {
            try { signal(st, "ring") } catch (_: Exception) { end(st, "Could not reach ${p.name}. Are you on the same Wi-Fi?"); return@thread }
        }
        mainHandler.postDelayed({ if (st.state == "ringing") { thread { try { signal(st, "end") } catch (_: Exception) {} }; end(st, "No answer") } }, 45_000)
        return st
    }

    private fun signal(st: CallState, a: String) {
        Net.open(st.peer, allowBt = false).use { c ->
            c.o.json(Net.meJson("call").put("a", a).put("cid", st.cid).put("up", st.sock.localPort))
            c.i.json()
        }
    }

    /** A call message arrived from another phone. */
    fun onSignal(p: Peer, h: JSONObject, ip: String?) {
        val a = h.optString("a"); val cid = h.optString("cid"); val up = h.optInt("up")
        val c = cur
        when (a) {
            "ring" -> {
                if (c != null) {
                    if (c.cid != cid) thread {
                        try {
                            Net.open(p, allowBt = false).use { k -> k.o.json(Net.meJson("call").put("a", "busy").put("cid", cid).put("up", 0)); k.i.json() }
                        } catch (_: Exception) {}
                    }
                    return
                }
                val st = try { CallState(cid, p, false) } catch (_: Exception) { return }
                st.remoteIp = ip ?: p.ip; st.remotePort = up
                cur = st
                NetService.ring(st)
                Net.changed()
                mainHandler.postDelayed({ if (st.state == "ringing") end(st, "Missed call") }, 45_000)
            }
            "accept" -> if (c != null && c.cid == cid && c.outgoing && c.state == "ringing") {
                if (ip != null) c.remoteIp = ip
                c.remotePort = up
                begin(c)
            }
            "reject" -> if (c != null && c.cid == cid) end(c, "${p.name} is busy right now")
            "busy" -> if (c != null && c.cid == cid) end(c, "${p.name} is on another call")
            "end" -> if (c != null && c.cid == cid) end(c, if (c.state == "ringing" && !c.outgoing) "Missed call" else "Call ended")
        }
    }

    fun answer() {
        val c = cur ?: return
        if (c.outgoing || c.state != "ringing") return
        NetService.stopRing()
        thread {
            try { signal(c, "accept"); begin(c) } catch (_: Exception) { end(c, "Connection lost") }
        }
    }

    fun decline() {
        val c = cur ?: return
        thread { try { signal(c, "reject") } catch (_: Exception) {} }
        end(c, "Declined")
    }

    fun hangup() {
        val c = cur ?: return
        thread { try { signal(c, "end") } catch (_: Exception) {} }
        end(c, "Call ended")
    }

    private fun begin(c: CallState) {
        if (c.state != "ringing") return
        c.state = "active"
        c.started = System.currentTimeMillis()
        NetService.stopRing()
        NetService.callActive(true)
        c.audio = Audio(c).also { it.start() }
        Net.changed()
    }

    fun end(c: CallState, reason: String) {
        synchronized(this) {
            if (c.state == "ended") return
            val wasActive = c.state == "active"
            c.state = "ended"
            c.endReason = reason
            if (cur === c) cur = null
            c.audio?.stop()
            try { c.sock.close() } catch (_: Exception) {}
            NetService.stopRing()
            NetService.callActive(false)
            val secs = if (wasActive) (System.currentTimeMillis() - c.started) / 1000 else 0
            val text = when {
                wasActive -> "📞 Call · ${secs / 60}:${String.format("%02d", secs % 60)}"
                c.outgoing -> "📞 Call — $reason"
                else -> "📞 Missed call"
            }
            val m = Msg(c.cid, c.peer.id, if (c.outgoing) Me.id else c.peer.id, c.outgoing, "call", text = text, state = Msg.SENT,
                seen = c.outgoing || wasActive || Me.openChat == c.peer.id)
            Db.saveMsg(m)
            if (!c.outgoing && !wasActive) NetService.notifyMsg(m)
        }
        Net.changed()
    }
}

/** Sends and plays 16 kHz mono voice over UDP, 20 ms per packet, with the phone's echo canceller if it has one. */
class Audio(private val c: CallState) {
    private val rate = 16000
    private val frame = 640    // 20 ms of 16-bit samples
    @Volatile private var on = true
    private var am: AudioManager? = null

    fun start() {
        am = Net.app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try { am?.mode = AudioManager.MODE_IN_COMMUNICATION; am?.isSpeakerphoneOn = c.speaker } catch (_: Exception) {}
        thread(name = "call-send", priority = Thread.MAX_PRIORITY) { send() }
        thread(name = "call-play", priority = Thread.MAX_PRIORITY) { play() }
    }

    fun setSpeaker(b: Boolean) { c.speaker = b; try { am?.isSpeakerphoneOn = b } catch (_: Exception) {} }

    fun stop() {
        on = false
        try { am?.isSpeakerphoneOn = false; am?.mode = AudioManager.MODE_NORMAL } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    private fun send() {
        var rec: AudioRecord? = null
        try {
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, frame * 8))
            val sid = rec.audioSessionId
            try { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sid)?.enabled = true } catch (_: Exception) {}
            try { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sid)?.enabled = true } catch (_: Exception) {}
            try { if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(sid)?.enabled = true } catch (_: Exception) {}
            rec.startRecording()
            val buf = ByteArray(4 + frame)
            var seq = 0
            while (on) {
                var got = 0
                while (got < frame && on) { val n = rec.read(buf, 4 + got, frame - got); if (n <= 0) break; got += n }
                if (got < frame) { Thread.sleep(5); continue }
                if (c.muted) java.util.Arrays.fill(buf, 4, buf.size, 0)
                seq++
                buf[0] = (seq shr 24).toByte(); buf[1] = (seq shr 16).toByte(); buf[2] = (seq shr 8).toByte(); buf[3] = seq.toByte()
                val port = c.remotePort
                if (port > 0) try { c.sock.send(DatagramPacket(buf, buf.size, InetSocketAddress(c.remoteIp, port))) } catch (_: Exception) {}
            }
        } catch (_: Exception) {
            if (on) Calls.end(c, "Microphone is not available")
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            try { rec?.release() } catch (_: Exception) {}
        }
    }

    private fun play() {
        var track: AudioTrack? = null
        try {
            val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            track = AudioTrack(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
                AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
                maxOf(min, frame * 4), AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
            track.play()
            // a small kernel buffer drops late packets instead of building up delay
            try { c.sock.receiveBufferSize = 8 * 1024 } catch (_: Exception) {}
            c.sock.soTimeout = 1000
            val buf = ByteArray(4 + frame * 2)
            var last = -1
            var lastRx = System.currentTimeMillis()
            while (on) {
                val pk = DatagramPacket(buf, buf.size)
                try { c.sock.receive(pk) } catch (_: SocketTimeoutException) {
                    if (System.currentTimeMillis() - lastRx > 20_000) { Calls.end(c, "Connection lost"); break }
                    continue
                }
                if (pk.length <= 4) continue
                lastRx = System.currentTimeMillis()
                val seq = ((buf[0].toInt() and 255) shl 24) or ((buf[1].toInt() and 255) shl 16) or ((buf[2].toInt() and 255) shl 8) or (buf[3].toInt() and 255)
                if (seq <= last && last - seq < 1000) continue   // late or repeated packet
                last = seq
                track.write(buf, 4, pk.length - 4)
            }
        } catch (_: Exception) {
        } finally {
            try { track?.stop() } catch (_: Exception) {}
            try { track?.release() } catch (_: Exception) {}
        }
    }
}
