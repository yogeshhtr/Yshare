package com.yogi.yshare

import android.app.Activity
import android.app.AlertDialog
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView

/** Everything other phones have sent to this one. */
class FilesActivity : Activity() {
    private var files: List<Msg> = emptyList()
    private lateinit var adapter: BaseAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Db.init(this)
        val root = vbox().apply { setBackgroundColor(C.BG) }
        val top = hbox().apply { setPadding(dp(6), dp(12), dp(10), dp(12)); setBackgroundColor(C.CARD) }
        top.addView(label("←", 30f, C.TEXT, true).apply { setPadding(dp(10), 0, dp(12), 0); setOnClickListener { finish() } })
        val tv = vbox()
        tv.addView(label("Received files", 24f, C.TEXT, true))
        tv.addView(label(if (Build.VERSION.SDK_INT >= 29) "Saved in Download › YShare" else "Saved in Download › YShare (or in YShare's own folder)", 15f, C.SUB))
        top.addView(tv.lin(0, WRAP, 1f))
        root.addView(top)

        val lv = ListView(this).apply { divider = null; setPadding(dp(10), dp(6), dp(10), dp(6)); clipToPadding = false }
        adapter = object : BaseAdapter() {
            override fun getCount() = files.size
            override fun getItem(p: Int) = files[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, convertView: View?, parent: ViewGroup?): View = row(files[p])
        }
        lv.adapter = adapter
        root.addView(lv, LinearLayout.LayoutParams(MATCH, 0, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        files = Db.receivedFiles()
        adapter.notifyDataSetChanged()
        if (files.isEmpty()) toast("Nothing received yet")
    }

    private fun row(m: Msg): View {
        val r = hbox().apply {
            background = rounded(C.CARD, dpf(16f)); setPadding(dp(10), dp(10), dp(12), dp(10))
        }
        val px = dp(64)
        if (isImage(m.name) || isVideo(m.name)) {
            val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(C.CARD2) }
            r.addView(iv, LinearLayout.LayoutParams(px, px))
            Thumbs.load(this, m.uri, m.name, iv, px * 2)
        } else r.addView(label(fileEmoji(m.name), 36f).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(px, px))
        val t = vbox()
        t.addView(label(m.name, 19f, C.TEXT, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.MIDDLE })
        t.addView(label("From ${Db.nameOf(m.from)} · ${humanSize(m.size)} · ${timeText(m.time)}", 15f, C.SUB).apply { maxLines = 2 })
        r.addView(t.lin(0, WRAP, 1f, l = dp(12)))
        r.setOnClickListener { openFile(m.uri, m.name) }
        r.setOnLongClickListener {
            AlertDialog.Builder(this).setTitle(m.name).setItems(arrayOf("Open", "Share to another app", "Delete from phone")) { _, w ->
                when (w) {
                    0 -> openFile(m.uri, m.name)
                    1 -> shareFile(m.uri, m.name)
                    2 -> AlertDialog.Builder(this).setMessage("Delete ${m.name} from this phone?").setPositiveButton("Delete") { _, _ ->
                        removeFile(m.uri); Db.deleteMsg(m); files = Db.receivedFiles(); adapter.notifyDataSetChanged()
                    }.setNegativeButton("Cancel", null).show()
                }
            }.show()
            true
        }
        return LinearLayout(this).apply { setPadding(0, dp(5), 0, dp(5)); addView(r, LinearLayout.LayoutParams(MATCH, WRAP)) }
    }
}
