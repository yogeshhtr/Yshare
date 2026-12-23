package com.yogi.yshare

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

/** Colours: dark, high contrast, easy on old eyes. */
object C {
    const val BG = 0xFF0E1621.toInt()
    const val CARD = 0xFF182533.toInt()
    const val CARD2 = 0xFF22344A.toInt()
    const val TEXT = 0xFFFFFFFF.toInt()
    const val SUB = 0xFFAAB8C6.toInt()
    const val ACCENT = 0xFF2FC2A0.toInt()
    const val BLUE = 0xFF3D8BFF.toInt()
    const val RED = 0xFFE5484D.toInt()
    const val GREEN = 0xFF30A46C.toInt()
    const val ORANGE = 0xFFF5A524.toInt()
    const val MINE = 0xFF1F6F5C.toInt()
    const val THEIRS = 0xFF22344A.toInt()
    val AVATAR = intArrayOf(0xFF3D8BFF.toInt(), 0xFFE5484D.toInt(), 0xFF30A46C.toInt(), 0xFFF5A524.toInt(),
        0xFF8E4EC6.toInt(), 0xFF12A594.toInt(), 0xFFD6409F.toInt(), 0xFF0091FF.toInt())
}

val mainHandler = Handler(Looper.getMainLooper())
fun ui(f: () -> Unit) { if (Looper.myLooper() == Looper.getMainLooper()) f() else mainHandler.post(f) }

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
fun Context.dpf(v: Float): Float = v * resources.displayMetrics.density
fun View.dp(v: Int): Int = context.dp(v)

fun Context.toast(s: String) = ui { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }

fun rounded(color: Int, radius: Float, strokeW: Int = 0, strokeColor: Int = 0): GradientDrawable =
    GradientDrawable().apply {
        setColor(color); cornerRadius = radius
        if (strokeW > 0) setStroke(strokeW, strokeColor)
    }

fun Context.label(s: CharSequence, size: Float = 20f, color: Int = C.TEXT, bold: Boolean = false): TextView =
    TextView(this).apply {
        text = s; setTextColor(color); setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

/** A big, finger-friendly button. */
fun Context.bigButton(s: String, color: Int = C.ACCENT, textColor: Int = Color.WHITE, size: Float = 20f, f: () -> Unit): TextView =
    label(s, size, textColor, true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(60)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = rounded(color, dpf(18f))
        isClickable = true
        setOnClickListener { f() }
    }

fun <T : View> T.lin(w: Int = MATCH, h: Int = WRAP, weight: Float = 0f, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0): T {
    layoutParams = LinearLayout.LayoutParams(w, h, weight).apply { setMargins(l, t, r, b) }
    return this
}

fun Context.vbox(): LinearLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
fun Context.hbox(): LinearLayout = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

/** Round avatar with an emoji. */
fun Context.avatar(emoji: String, id: String, sizeDp: Int = 56): TextView =
    label(emoji.ifEmpty { "🙂" }, sizeDp * 0.45f).apply {
        gravity = Gravity.CENTER
        val c = C.AVATAR[id.hashCode().mod(C.AVATAR.size)]
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c) }
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

fun humanSize(b: Long): String = when {
    b < 1024 -> "$b B"
    b < 1024 * 1024 -> String.format(Locale.US, "%.0f KB", b / 1024.0)
    b < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", b / 1048576.0)
    else -> String.format(Locale.US, "%.2f GB", b / 1073741824.0)
}

fun timeText(t: Long): String {
    val now = System.currentTimeMillis()
    val day = SimpleDateFormat("yyyyMMdd", Locale.US)
    return if (day.format(Date(t)) == day.format(Date(now))) SimpleDateFormat("h:mm a", Locale.US).format(Date(t))
    else SimpleDateFormat("d MMM, h:mm a", Locale.US).format(Date(t))
}

fun Activity.ask(title: String, initial: String = "", hint: String = "", number: Boolean = false, ok: (String) -> Unit) {
    val e = EditText(this).apply {
        setText(initial); this.hint = hint; setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        inputType = if (number) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        setSelection(text.length)
    }
    val box = vbox().apply { setPadding(dp(20), dp(8), dp(20), 0); addView(e) }
    AlertDialog.Builder(this).setTitle(title).setView(box)
        .setPositiveButton("OK") { _, _ -> ok(e.text.toString().trim()) }
        .setNegativeButton("Cancel", null).show()
}

fun qrBitmap(text: String, size: Int): Bitmap {
    val hints = mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.CHARACTER_SET to "UTF-8")
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
    val px = IntArray(m.width * m.height)
    for (y in 0 until m.height) for (x in 0 until m.width) px[y * m.width + x] = if (m.get(x, y)) Color.BLACK else Color.WHITE
    return Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888)
}

val AVATARS = listOf("🙂", "😀", "👵", "👴", "👩", "👨", "👧", "👦", "🧒", "👶", "🐯", "🐶", "🐱", "🦁", "🐼", "🐘",
    "🌸", "🌻", "⭐", "🌙", "☀️", "🏔️", "🙏", "❤️", "🎵", "⚽", "📚", "🚗")

fun fileEmoji(name: String): String {
    val n = name.lowercase(Locale.US)
    return when {
        isImage(n) -> "🖼"
        isVideo(n) -> "🎬"
        isAudio(n) -> "🎵"
        n.endsWith(".apk") -> "📦"
        n.endsWith(".pdf") -> "📕"
        n.endsWith(".zip") || n.endsWith(".rar") || n.endsWith(".7z") -> "🗜"
        n.endsWith(".doc") || n.endsWith(".docx") || n.endsWith(".txt") -> "📄"
        n.endsWith(".xls") || n.endsWith(".xlsx") || n.endsWith(".csv") -> "📊"
        else -> "📁"
    }
}
fun isImage(n: String) = n.lowercase(Locale.US).let { it.endsWith(".jpg") || it.endsWith(".jpeg") || it.endsWith(".png") || it.endsWith(".webp") || it.endsWith(".gif") || it.endsWith(".heic") || it.endsWith(".bmp") }
fun isVideo(n: String) = n.lowercase(Locale.US).let { it.endsWith(".mp4") || it.endsWith(".mkv") || it.endsWith(".3gp") || it.endsWith(".webm") || it.endsWith(".mov") || it.endsWith(".avi") }
fun isAudio(n: String) = n.lowercase(Locale.US).let { it.endsWith(".mp3") || it.endsWith(".m4a") || it.endsWith(".aac") || it.endsWith(".ogg") || it.endsWith(".wav") || it.endsWith(".opus") || it.endsWith(".amr") }

fun mimeOf(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
    if (ext == "apk") return "application/vnd.android.package-archive"
    return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
}
