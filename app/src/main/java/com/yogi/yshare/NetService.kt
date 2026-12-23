@file:Suppress("DEPRECATION")

package com.yogi.yshare

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/** Keeps YShare ready to receive while the app is closed. */
class NetService : Service() {
    companion object {
        @Volatile var inst: NetService? = null
        private const val RUN_ID = 1
        private const val CALL_ID = 2
        private var ringtone: Ringtone? = null
        private var ringing: CallState? = null

        fun start(c: Context) {
            try { ContextCompat.startForegroundService(c, Intent(c, NetService::class.java)) } catch (_: Exception) {}
            Net.start(c)
        }

        fun stop(c: Context) {
            c.stopService(Intent(c, NetService::class.java))
            Net.stop()
        }

        private fun nm(): NotificationManager = Net.app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        fun channels(c: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val m = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            m.createNotificationChannel(NotificationChannel("run", "Ready to receive", NotificationManager.IMPORTANCE_MIN))
            m.createNotificationChannel(NotificationChannel("msg", "Messages and files", NotificationManager.IMPORTANCE_HIGH))
            m.createNotificationChannel(NotificationChannel("call", "Calls", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        }

        private fun pi(c: Context, code: Int, i: Intent) = PendingIntent.getActivity(c, code, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        fun notifyText(title: String, text: String) {
            try {
                val c = Net.app
                channels(c)
                val n = NotificationCompat.Builder(c, "msg").setSmallIcon(R.drawable.ic_stat).setContentTitle(title).setContentText(text)
                    .setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setContentIntent(pi(c, 3, Intent(c, MainActivity::class.java))).build()
                nm().notify(3, n)
            } catch (_: Exception) {}
        }

        fun notifyMsg(m: Msg) {
            if (Me.openChat == m.chat) return
            try {
                val c = Net.app
                channels(c)
                val who = Db.nameOf(m.from)
                val title = Db.groups[m.chat]?.let { "$who · ${it.name}" } ?: who
                val text = when (m.kind) {
                    "file" -> "${fileEmoji(m.name)} ${m.name} (${humanSize(m.size)})"
                    else -> m.text
                }
                val open = Intent(c, ChatActivity::class.java).putExtra("chat", m.chat).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val n = NotificationCompat.Builder(c, "msg").setSmallIcon(R.drawable.ic_stat).setContentTitle(title).setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL)
                    .setContentIntent(pi(c, m.chat.hashCode(), open)).build()
                nm().notify(m.chat.hashCode(), n)
            } catch (_: Exception) {}
        }

        fun cancelChat(chat: String) { try { nm().cancel(chat.hashCode()) } catch (_: Exception) {} }

        /** Someone is calling: ring, vibrate, and show the call screen. */
        fun ring(st: CallState) {
            val c = Net.app
            ringing = st
            channels(c)
            val show = Intent(c, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val answer = Intent(c, CallActivity::class.java).putExtra("answer", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val decline = PendingIntent.getBroadcast(c, 21, Intent(c, ActionReceiver::class.java).setAction("decline"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            try {
                val n = NotificationCompat.Builder(c, "call").setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle("${st.peer.name} is calling").setContentText("YShare voice call")
                    .setPriority(NotificationCompat.PRIORITY_MAX).setCategory(NotificationCompat.CATEGORY_CALL).setOngoing(true)
                    .setFullScreenIntent(pi(c, 20, show), true).setContentIntent(pi(c, 20, show))
                    .addAction(0, "Decline", decline).addAction(0, "Answer", pi(c, 22, answer)).build()
                nm().notify(CALL_ID, n)
            } catch (_: Exception) {}
            try { c.startActivity(show) } catch (_: Exception) {}
            try {
                val pm = c.getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "yshare:ring").acquire(5000)
            } catch (_: Exception) {}
            try {
                val r = RingtoneManager.getRingtone(c, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
                if (Build.VERSION.SDK_INT >= 28) r?.isLooping = true
                r?.play()
                ringtone = r
            } catch (_: Exception) {}
            keepRinging(st)
        }

        private fun keepRinging(st: CallState) {
            if (ringing !== st || st.state != "ringing") return
            try {
                val v = Net.app.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(800, VibrationEffect.DEFAULT_AMPLITUDE)) else v.vibrate(800)
            } catch (_: Exception) {}
            if (ringtone?.isPlaying == false) try { ringtone?.play() } catch (_: Exception) {}
            mainHandler.postDelayed({ keepRinging(st) }, 2000)
        }

        fun stopRing() {
            ringing = null
            try { ringtone?.stop() } catch (_: Exception) {}
            ringtone = null
            try { nm().cancel(CALL_ID) } catch (_: Exception) {}
        }

        /** During a call the service also holds the microphone, so the call keeps going if you leave the screen. */
        fun callActive(on: Boolean) { ui { inst?.foreground(on) } }
    }

    private var wifiLock: WifiManager.WifiLock? = null
    private var mcLock: WifiManager.MulticastLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        inst = this
        channels(this)
        foreground(false)
        Net.start(this)
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "yshare").apply { setReferenceCounted(false); acquire() }
            mcLock = wm.createMulticastLock("yshare").apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {}
    }

    private fun foreground(call: Boolean) {
        val open = PendingIntent.getActivity(this, 0, Intent(this, if (call) CallActivity::class.java else MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getBroadcast(this, 1, Intent(this, ActionReceiver::class.java).setAction("stop"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(this, if (call) "call" else "run").setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(if (call) "On a YShare call" else "YShare is ready to receive")
            .setContentText(if (call) "Tap to go back to the call" else "Nearby phones can send you files and messages")
            .setOngoing(true).setContentIntent(open).setPriority(NotificationCompat.PRIORITY_MIN)
        if (!call) b.addAction(0, "Turn off", stop)
        var type = 0
        if (Build.VERSION.SDK_INT >= 29) type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        if (call && Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        try { ServiceCompat.startForeground(this, RUN_ID, b.build(), type) }
        catch (_: Exception) { try { ServiceCompat.startForeground(this, RUN_ID, b.build(), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0) } catch (_: Exception) {} }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        inst = null
        try { wifiLock?.release() } catch (_: Exception) {}
        try { mcLock?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}

class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.action) {
            "decline" -> Calls.decline()
            "stop" -> NetService.stop(c)
        }
    }
}
