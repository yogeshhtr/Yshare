package com.yogi.yshare

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import java.util.UUID

/** A phone running YShare. ip/port when on the same Wi-Fi or hotspot, bt when reachable by Bluetooth. */
class Peer(
    val id: String,
    var name: String,
    var av: String,
    var ip: String = "",
    var port: Int = 0,
    var bt: String = "",
    var seen: Long = 0L,      // last time heard on Wi-Fi
    var btSeen: Long = 0L,    // last time talked over Bluetooth
) {
    val onWifi get() = ip.isNotEmpty() && port > 0 && System.currentTimeMillis() - seen < 15_000
}

class Group(val id: String, var name: String, var members: List<String>)

/** One chat message. kind = "text", "file" or "call". chat = peer id, or group id (starts with "g_"). */
class Msg(
    val id: String,
    val chat: String,
    val from: String,
    val mine: Boolean,
    val kind: String,
    var text: String = "",
    var name: String = "",
    var size: Long = 0L,
    var uri: String = "",
    var state: Int = 0,
    val time: Long = System.currentTimeMillis(),
    var seen: Boolean = true,
) {
    companion object {
        const val SENDING = 0; const val SENT = 1; const val FAILED = 2; const val RECEIVING = 3; const val RECEIVED = 4
    }
}

object Me {
    lateinit var p: SharedPreferences
    fun init(c: Context) {
        if (::p.isInitialized) return
        p = c.applicationContext.getSharedPreferences("yshare", Context.MODE_PRIVATE)
        if (p.getString("id", "").isNullOrEmpty()) p.edit().putString("id", UUID.randomUUID().toString().replace("-", "").take(16)).apply()
    }
    val id: String get() = p.getString("id", "")!!
    var name: String
        get() = p.getString("name", "")!!
        set(v) { p.edit().putString("name", v).apply() }
    var av: String
        get() = p.getString("av", "🙂")!!
        set(v) { p.edit().putString("av", v).apply() }
    var openChat: String = ""   // the chat on screen right now (no notification for it)
}

object Db {
    private lateinit var h: SQLiteOpenHelper
    private val db: SQLiteDatabase get() = h.writableDatabase
    val peers = java.util.concurrent.ConcurrentHashMap<String, Peer>()
    val groups = java.util.concurrent.ConcurrentHashMap<String, Group>()

    fun init(c: Context) {
        if (::h.isInitialized) return
        Me.init(c)
        h = object : SQLiteOpenHelper(c.applicationContext, "yshare.db", null, 1) {
            override fun onCreate(d: SQLiteDatabase) {
                d.execSQL("CREATE TABLE peers(id TEXT PRIMARY KEY, name TEXT, av TEXT, ip TEXT, port INTEGER, bt TEXT, seen INTEGER)")
                d.execSQL("CREATE TABLE groups(id TEXT PRIMARY KEY, name TEXT, members TEXT)")
                d.execSQL("CREATE TABLE msgs(id TEXT, chat TEXT, sender TEXT, mine INTEGER, kind TEXT, text TEXT, name TEXT, size INTEGER, uri TEXT, state INTEGER, time INTEGER, seen INTEGER, PRIMARY KEY(id, chat))")
                d.execSQL("CREATE INDEX msgs_chat ON msgs(chat, time)")
            }
            override fun onUpgrade(d: SQLiteDatabase, o: Int, n: Int) {}
        }
        synchronized(this) {
            db.rawQuery("SELECT id,name,av,ip,port,bt,seen FROM peers", null).use { q ->
                while (q.moveToNext()) peers[q.getString(0)] = Peer(q.getString(0), q.getString(1), q.getString(2), q.getString(3), q.getInt(4), q.getString(5), 0L)
            }
            db.rawQuery("SELECT id,name,members FROM groups", null).use { q ->
                while (q.moveToNext()) groups[q.getString(0)] = Group(q.getString(0), q.getString(1), jsonList(q.getString(2)))
            }
            // transfers that were cut when the app stopped
            db.execSQL("UPDATE msgs SET state=${Msg.FAILED} WHERE state=${Msg.SENDING} OR state=${Msg.RECEIVING}")
        }
    }

    private fun jsonList(s: String): List<String> = try {
        val a = JSONArray(s); List(a.length()) { a.getString(it) }
    } catch (_: Exception) { emptyList() }

    @Synchronized fun savePeer(p: Peer) {
        peers[p.id] = p
        db.insertWithOnConflict("peers", null, ContentValues().apply {
            put("id", p.id); put("name", p.name); put("av", p.av); put("ip", p.ip); put("port", p.port); put("bt", p.bt); put("seen", p.seen)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized fun deletePeer(id: String) {
        peers.remove(id)
        db.delete("peers", "id=?", arrayOf(id))
        db.delete("msgs", "chat=?", arrayOf(id))
    }

    @Synchronized fun saveGroup(g: Group) {
        groups[g.id] = g
        db.insertWithOnConflict("groups", null, ContentValues().apply {
            put("id", g.id); put("name", g.name); put("members", JSONArray(g.members).toString())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized fun deleteGroup(id: String) {
        groups.remove(id)
        db.delete("groups", "id=?", arrayOf(id))
        db.delete("msgs", "chat=?", arrayOf(id))
    }

    @Synchronized fun saveMsg(m: Msg) {
        db.insertWithOnConflict("msgs", null, ContentValues().apply {
            put("id", m.id); put("chat", m.chat); put("sender", m.from); put("mine", if (m.mine) 1 else 0); put("kind", m.kind)
            put("text", m.text); put("name", m.name); put("size", m.size); put("uri", m.uri); put("state", m.state)
            put("time", m.time); put("seen", if (m.seen) 1 else 0)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized fun setState(m: Msg, state: Int, uri: String? = null) {
        m.state = state
        if (uri != null) m.uri = uri
        db.update("msgs", ContentValues().apply { put("state", state); put("uri", m.uri) }, "id=? AND chat=?", arrayOf(m.id, m.chat))
    }

    @Synchronized fun deleteMsg(m: Msg) { db.delete("msgs", "id=? AND chat=?", arrayOf(m.id, m.chat)) }

    private fun row(q: Cursor) = Msg(q.getString(0), q.getString(1), q.getString(2), q.getInt(3) == 1, q.getString(4), q.getString(5) ?: "",
        q.getString(6) ?: "", q.getLong(7), q.getString(8) ?: "", q.getInt(9), q.getLong(10), q.getInt(11) == 1)

    private const val COLS = "id,chat,sender,mine,kind,text,name,size,uri,state,time,seen"

    @Synchronized fun msgs(chat: String, limit: Int = 500): List<Msg> {
        val out = ArrayList<Msg>()
        db.rawQuery("SELECT $COLS FROM (SELECT * FROM msgs WHERE chat=? ORDER BY time DESC LIMIT $limit) ORDER BY time ASC", arrayOf(chat)).use { q ->
            while (q.moveToNext()) out.add(row(q))
        }
        return out
    }

    @Synchronized fun msg(id: String, chat: String): Msg? =
        db.rawQuery("SELECT $COLS FROM msgs WHERE id=? AND chat=?", arrayOf(id, chat)).use { q -> if (q.moveToFirst()) row(q) else null }

    @Synchronized fun lastMsg(chat: String): Msg? =
        db.rawQuery("SELECT $COLS FROM msgs WHERE chat=? ORDER BY time DESC LIMIT 1", arrayOf(chat)).use { q -> if (q.moveToFirst()) row(q) else null }

    @Synchronized fun unread(chat: String): Int =
        db.rawQuery("SELECT COUNT(*) FROM msgs WHERE chat=? AND seen=0", arrayOf(chat)).use { q -> if (q.moveToFirst()) q.getInt(0) else 0 }

    @Synchronized fun markSeen(chat: String) {
        db.update("msgs", ContentValues().apply { put("seen", 1) }, "chat=? AND seen=0", arrayOf(chat))
    }

    @Synchronized fun receivedFiles(): List<Msg> {
        val out = ArrayList<Msg>()
        db.rawQuery("SELECT $COLS FROM msgs WHERE kind='file' AND mine=0 AND state=${Msg.RECEIVED} ORDER BY time DESC", null).use { q ->
            while (q.moveToNext()) out.add(row(q))
        }
        return out
    }

    fun nameOf(id: String): String = when {
        id == Me.id -> "Me"
        groups[id] != null -> groups[id]!!.name
        else -> peers[id]?.name ?: "Someone"
    }
}

fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(20)
