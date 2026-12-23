@file:Suppress("DEPRECATION")

package com.yogi.yshare

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

class CallActivity : Activity() {
    private var st: CallState? = null
    private lateinit var statusTv: TextView
    private lateinit var buttons: LinearLayout
    private var shownState = ""
    private var prox: PowerManager.WakeLock? = null

    private val listener: (Boolean) -> Unit = { refresh() }
    private val tick = object : Runnable { override fun run() { refresh(); mainHandler.postDelayed(this, 1000) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Db.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        st = Calls.cur
        val s = st ?: run { finish(); return }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setBackgroundColor(C.BG)
            setPadding(dp(20), dp(60), dp(20), dp(40))
        }
        root.addView(avatar(s.peer.av, s.peer.id, 130))
        root.addView(label(s.peer.name, 32f, C.TEXT, true).apply { gravity = Gravity.CENTER }.lin(t = dp(20)))
        statusTv = label("", 22f, C.SUB).apply { gravity = Gravity.CENTER }
        root.addView(statusTv.lin(t = dp(10)))
        root.addView(android.view.View(this), LinearLayout.LayoutParams(MATCH, 0, 1f))
        buttons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(buttons)
        setContentView(root)

        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK))
                prox = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "yshare:prox").apply { setReferenceCounted(false) }
        } catch (_: Exception) {}

        if (intent.getBooleanExtra("answer", false)) answer()
        refresh()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("answer", false)) answer()
    }

    override fun onResume() {
        super.onResume()
        Net.listeners.add(listener)
        mainHandler.removeCallbacks(tick); tick.run()
    }

    override fun onPause() {
        super.onPause()
        Net.listeners.remove(listener)
        mainHandler.removeCallbacks(tick)
    }

    override fun onDestroy() {
        try { prox?.release() } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun answer() {
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return
        }
        NetService.stopRing()
        Calls.answer()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) answer()
        else toast("YShare needs the microphone for calls")
    }

    private fun big(text: String, color: Int, f: () -> Unit) = bigButton(text, color, Color.WHITE, 24f, f).apply { minHeight = dp(76) }

    private fun refresh() {
        val s = st ?: return
        val state = s.state + "|" + s.muted + "|" + s.speaker
        statusTv.text = when (s.state) {
            "ringing" -> if (s.outgoing) "Calling…" else "is calling you"
            "active" -> { val t = (System.currentTimeMillis() - s.started) / 1000; "🟢 ${t / 60}:${String.format("%02d", t % 60)}" }
            else -> s.endReason
        }
        if (state == shownState) return
        shownState = state
        buttons.removeAllViews()
        when {
            s.state == "ringing" && !s.outgoing -> {
                buttons.addView(big("📞  Answer", C.GREEN) { answer() }.lin(b = dp(16)))
                buttons.addView(big("✖  Decline", C.RED) { Calls.decline() })
            }
            s.state == "ended" -> {
                try { prox?.release() } catch (_: Exception) {}
                buttons.addView(big("Close", C.CARD2) { finish() })
                mainHandler.postDelayed({ if (!isFinishing) finish() }, 2500)
            }
            else -> {
                val r = hbox()
                r.addView(big(if (s.muted) "🎤 Unmute" else "🔇 Mute", if (s.muted) C.ORANGE else C.CARD2) {
                    s.muted = !s.muted; refresh()
                }.lin(0, WRAP, 1f, r = dp(8)))
                r.addView(big(if (s.speaker) "🔈 Phone" else "🔊 Speaker", if (s.speaker) C.BLUE else C.CARD2) {
                    val on = !s.speaker
                    s.speaker = on
                    s.audio?.setSpeaker(on)
                    refresh()
                }.lin(0, WRAP, 1f, l = dp(8)))
                buttons.addView(r.lin(b = dp(16)))
                buttons.addView(big("End call", C.RED) { Calls.hangup() })
                // screen goes dark at the ear, unless on speaker
                try { if (s.state == "active" && !s.speaker) prox?.acquire(60 * 60 * 1000L) else prox?.release() } catch (_: Exception) {}
            }
        }
    }
}
