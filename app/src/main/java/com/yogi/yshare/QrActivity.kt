@file:Suppress("DEPRECATION")

package com.yogi.yshare

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.hardware.Camera
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Built-in QR code scanner: live camera (Android's own camera API) + ZXing's open-source decoder.
 * Also reads a QR code from a photo or screenshot. Returns the text as "SCAN_RESULT".
 */
class QrActivity : Activity(), SurfaceHolder.Callback {
    private var camera: Camera? = null
    private lateinit var surface: SurfaceView
    private lateinit var frame: FrameLayout
    private lateinit var torchBtn: android.widget.TextView
    private var torch = false
    private var previewW = 0
    private var previewH = 0
    private val busy = AtomicBoolean(false)
    private val done = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var worker: Thread? = null

    private val reader = MultiFormatReader().apply {
        val h = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java)
        h[DecodeHintType.POSSIBLE_FORMATS] = listOf(BarcodeFormat.QR_CODE)
        setHints(h)
    }

    private val hardReader = MultiFormatReader().apply {
        val h = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java)
        h[DecodeHintType.POSSIBLE_FORMATS] = listOf(BarcodeFormat.QR_CODE)
        h[DecodeHintType.TRY_HARDER] = true
        setHints(h)
    }

    /** The dim overlay with a clear square and corner marks. */
    private inner class Overlay : View(this@QrActivity) {
        private val dim = Paint().apply { color = 0x88000000.toInt() }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = C.ACCENT; style = Paint.Style.STROKE; strokeWidth = dpf(5f); strokeCap = Paint.Cap.ROUND }
        override fun onDraw(c: Canvas) {
            val s = minOf(width, height) * 0.7f
            val l = (width - s) / 2; val t = (height - s) / 2.4f
            c.drawRect(0f, 0f, width.toFloat(), t, dim)
            c.drawRect(0f, t + s, width.toFloat(), height.toFloat(), dim)
            c.drawRect(0f, t, l, t + s, dim)
            c.drawRect(l + s, t, width.toFloat(), t + s, dim)
            val k = s * 0.14f
            val r = RectF(l, t, l + s, t + s)
            for ((x, y, dx, dy) in listOf(floatArrayOf(r.left, r.top, 1f, 1f), floatArrayOf(r.right, r.top, -1f, 1f), floatArrayOf(r.left, r.bottom, 1f, -1f), floatArrayOf(r.right, r.bottom, -1f, -1f))) {
                c.drawLine(x, y, x + k * dx, y, line)
                c.drawLine(x, y, x, y + k * dy, line)
            }
        }
    }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.BLACK
        frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surface = SurfaceView(this)
        surface.holder.addCallback(this)
        frame.addView(surface, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
        frame.addView(Overlay(), FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(label("Point the camera at the QR code on the other phone", 18f, Color.WHITE, true).apply { gravity = Gravity.CENTER; setPadding(dp(16), dp(28), dp(16), 0) },
            FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(12), dp(12), dp(12), dp(24)); gravity = Gravity.CENTER }
        fun btn(s: String, f: () -> Unit) = label(s, 17f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER; background = rounded(0x55FFFFFF, dpf(26f)); setPadding(dp(10), dp(14), dp(10), dp(14)); setOnClickListener { f() }
        }
        torchBtn = btn("🔦 Light") { toggleTorch() }
        bar.addView(torchBtn.lin(0, WRAP, 1f, r = dp(6)))
        bar.addView(btn("🖼 From photo") { pickPhoto() }.lin(0, WRAP, 1f, l = dp(6), r = dp(6)))
        bar.addView(btn("✕ Close") { finish() }.lin(0, WRAP, 1f, l = dp(6)))
        frame.addView(bar, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        setContentView(frame)
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) startCamera()
        else toast("Camera permission is needed to scan. You can still scan a QR code from a photo.")
    }

    private fun hasCam() = Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun surfaceCreated(holder: SurfaceHolder) { if (hasCam()) startCamera() }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
    override fun surfaceDestroyed(holder: SurfaceHolder) { stopCamera() }

    override fun onPause() { super.onPause(); stopCamera() }
    override fun onResume() { super.onResume(); if (surface.holder.surface?.isValid == true && hasCam()) startCamera() }

    private fun startCamera() {
        if (camera != null) return
        val cam = try { Camera.open() } catch (_: Exception) { null }
        if (cam == null) { toast("Couldn't open the camera"); return }
        camera = cam
        try {
            val info = Camera.CameraInfo()
            Camera.getCameraInfo(0, info)
            val rot = when (windowManager.defaultDisplay.rotation) { Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0 }
            cam.setDisplayOrientation((info.orientation - rot + 360) % 360)
            val p = cam.parameters
            val best = p.supportedPreviewSizes.minByOrNull { abs(it.width * it.height - 1280 * 720) + if (it.width < 640) 10_000_000 else 0 }
            if (best != null) { p.setPreviewSize(best.width, best.height); previewW = best.width; previewH = best.height }
            if (Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE in p.supportedFocusModes) p.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
            else if (Camera.Parameters.FOCUS_MODE_AUTO in p.supportedFocusModes) p.focusMode = Camera.Parameters.FOCUS_MODE_AUTO
            cam.parameters = p
            fitSurface(info.orientation - rot)
            cam.setPreviewDisplay(surface.holder)
            cam.startPreview()
            if (p.focusMode == Camera.Parameters.FOCUS_MODE_AUTO) refocus()
            nextFrame()
        } catch (_: Exception) { toast("Couldn't start the camera"); stopCamera() }
    }

    /** Sizes the preview so it fills the screen without stretching (edges are cropped). */
    private fun fitSurface(turn: Int) {
        if (previewW == 0) return
        frame.post {
            val sideways = ((turn % 180) + 180) % 180 != 0
            val pw = if (sideways) previewH else previewW
            val ph = if (sideways) previewW else previewH
            val sw = frame.width; val sh = frame.height
            if (sw == 0 || sh == 0) return@post
            val scale = maxOf(sw.toFloat() / pw, sh.toFloat() / ph)
            surface.layoutParams = FrameLayout.LayoutParams((pw * scale).toInt(), (ph * scale).toInt(), Gravity.CENTER)
        }
    }

    private fun refocus() {
        main.postDelayed({
            val c = camera ?: return@postDelayed
            try { c.autoFocus { _, _ -> } } catch (_: Exception) {}
            refocus()
        }, 2000)
    }

    private fun nextFrame() {
        val c = camera ?: return
        if (done.get()) return
        try {
            c.setOneShotPreviewCallback { data, _ ->
                if (data == null || busy.getAndSet(true)) { nextFrame(); return@setOneShotPreviewCallback }
                val w = previewW; val h = previewH
                val t = Thread {
                    val text = decode(PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false), false)
                    busy.set(false)
                    main.post { if (text != null) found(text) else nextFrame() }
                }
                worker = t
                t.start()
            }
        } catch (_: Exception) {}
    }

    private fun decode(src: LuminanceSource, hard: Boolean): String? {
        val r = if (hard) hardReader else reader
        for (bin in listOf(HybridBinarizer(src), GlobalHistogramBinarizer(src))) {
            try { return r.decodeWithState(BinaryBitmap(bin)).text } catch (_: Exception) {} finally { r.reset() }
            if (!hard) break
        }
        return null
    }

    private fun found(text: String) {
        if (done.getAndSet(true)) return
        try {
            val v = getSystemService(VIBRATOR_SERVICE) as Vibrator
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE)) else v.vibrate(60)
        } catch (_: Exception) {}
        setResult(RESULT_OK, Intent().putExtra("SCAN_RESULT", text))
        finish()
    }

    private fun toggleTorch() {
        val c = camera ?: return
        try {
            val p = c.parameters
            if (p.supportedFlashModes?.contains(Camera.Parameters.FLASH_MODE_TORCH) != true) { toast("No flashlight on this camera"); return }
            torch = !torch
            p.flashMode = if (torch) Camera.Parameters.FLASH_MODE_TORCH else Camera.Parameters.FLASH_MODE_OFF
            c.parameters = p
            torchBtn.text = if (torch) "🔦 Light off" else "🔦 Light"
        } catch (_: Exception) {}
    }

    private fun stopCamera() {
        val c = camera ?: return
        camera = null
        try { c.setPreviewCallback(null); c.stopPreview() } catch (_: Exception) {}
        try { c.release() } catch (_: Exception) {}
        torch = false
        if (::torchBtn.isInitialized) torchBtn.text = "🔦 Light"
    }

    // ------------------------------------------------------------ from a photo or screenshot

    private fun pickPhoto() {
        try { startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), 2) }
        catch (_: Exception) { toast("No photo picker found") }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != 2 || resultCode != RESULT_OK || uri == null) return
        toast("Reading the photo…")
        Thread {
            val text = try {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
                var sample = 1
                while (o.outWidth / sample > 1600 || o.outHeight / sample > 1600) sample *= 2
                val bmp: Bitmap? = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
                if (bmp == null) null else {
                    val px = IntArray(bmp.width * bmp.height)
                    bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                    decode(RGBLuminanceSource(bmp.width, bmp.height, px), true)
                }
            } catch (_: Exception) { null }
            main.post { if (text != null) found(text) else toast("No QR code found in that picture") }
        }.start()
    }
}
