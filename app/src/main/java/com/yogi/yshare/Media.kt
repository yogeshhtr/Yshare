package com.yogi.yshare

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.util.LruCache
import android.widget.ImageView
import androidx.core.content.FileProvider
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors

/** A uri other apps may read: our own files go through the FileProvider. */
fun Context.shareableUri(s: String): Uri {
    val u = Uri.parse(s)
    return if (u.scheme == "file") FileProvider.getUriForFile(this, "$packageName.files", File(u.path!!)) else u
}

fun Context.openFile(uri: String, name: String) {
    try {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(shareableUri(uri), mimeOf(name))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(i)
    } catch (_: Exception) { toast("No app on this phone can open $name") }
}

fun Context.shareFile(uri: String, name: String) {
    try {
        val i = Intent(Intent.ACTION_SEND).setType(mimeOf(name)).putExtra(Intent.EXTRA_STREAM, shareableUri(uri))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(i, "Share $name"))
    } catch (_: Exception) { toast("Could not share this file") }
}

/** Deletes a received file from the phone. */
fun Context.removeFile(uri: String): Boolean = try {
    val u = Uri.parse(uri)
    if (u.scheme == "file") File(u.path!!).delete() else contentResolver.delete(u, null, null) > 0
} catch (_: Exception) { false }

/** Small pictures for photos and videos, loaded in the background. */
object Thumbs {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val failed: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val exec = Executors.newFixedThreadPool(2)

    fun load(c: Context, uri: String, name: String, into: ImageView, px: Int) {
        into.tag = uri
        val hit = cache.get(uri)
        if (hit != null) { into.setImageBitmap(hit); return }
        into.setImageDrawable(null)
        if (uri.isEmpty() || uri in failed) return
        val app = c.applicationContext
        exec.execute {
            val b = try { if (isVideo(name)) video(app, uri, px) else image(app, uri, px) } catch (_: Throwable) { null }
            if (b == null) { failed.add(uri); return@execute }
            cache.put(uri, b)
            ui { if (into.tag == uri) into.setImageBitmap(b) }
        }
    }

    private fun image(c: Context, uri: String, px: Int): Bitmap? {
        val u = Uri.parse(uri)
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        c.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth <= 0) return null
        var s = 1
        while (o.outWidth / (s * 2) >= px && o.outHeight / (s * 2) >= px) s *= 2
        return c.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = s }) }
    }

    private fun video(c: Context, uri: String, px: Int): Bitmap? {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(c, Uri.parse(uri))
            val f = r.getFrameAtTime(1_000_000) ?: return null
            val sc = px.toFloat() / maxOf(f.width, f.height)
            return if (sc < 1f) Bitmap.createScaledBitmap(f, (f.width * sc).toInt().coerceAtLeast(1), (f.height * sc).toInt().coerceAtLeast(1), true) else f
        } finally { try { r.release() } catch (_: Exception) {} }
    }
}

/** Lists every file inside a folder picked with the system folder picker. */
fun Context.walkTree(tree: Uri, limit: Int = 3000): List<Pick> {
    val out = ArrayList<Pick>()
    val rootId = DocumentsContract.getTreeDocumentId(tree)
    var rootName = "Folder"
    try {
        contentResolver.query(DocumentsContract.buildDocumentUriUsingTree(tree, rootId), arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) rootName = it.getString(0) ?: rootName
        }
    } catch (_: Exception) {}
    fun walk(docId: String, rel: String, depth: Int) {
        if (out.size >= limit || depth > 8) return
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE)
        val dirs = ArrayList<Pair<String, String>>()
        try {
            contentResolver.query(kids, cols, null, null, null)?.use { q ->
                while (q.moveToNext() && out.size < limit) {
                    val id = q.getString(0) ?: continue
                    val name = q.getString(1) ?: "file"
                    if (q.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) dirs.add(id to name)
                    else if (!name.startsWith(".")) out.add(Pick(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, if (q.isNull(3)) 0L else q.getLong(3), rel))
                }
            }
        } catch (_: Exception) {}
        for ((id, name) in dirs) walk(id, "$rel/$name", depth + 1)
    }
    walk(rootId, rootName, 0)
    return out
}
