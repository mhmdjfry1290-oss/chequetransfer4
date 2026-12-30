package ir.sazgaran.chequescanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File

/**
 * خواندن متن فارسی روی چک (ارقام فارسی ۰ تا ۹ در شناسه صیادی، شماره چک و مبلغ) با Tesseract.
 * مدل فارسی (fas.traineddata) داخل خود اپ است؛ بدون اینترنت کار می‌کند.
 * TessBaseAPI امن برای چند thread نیست؛ همه فراخوانی‌ها synchronized هستند.
 */
class TessReader(private val ctx: Context) {
    private var api: TessBaseAPI? = null
    @Volatile private var failed = false

    val available: Boolean get() = !failed

    /** تصویر آماده‌شده با prepare را می‌خواند (تصویر را آزاد نمی‌کند). */
    @Synchronized
    fun readPrepared(bmp: Bitmap): String? {
        if (failed) return null
        val t = api ?: init() ?: return null
        return try {
            t.setImage(bmp)
            t.getUTF8Text()
        } catch (e: Throwable) {
            null
        } finally {
            try { t.clear() } catch (e: Throwable) { }
        }
    }

    @Synchronized
    fun close() {
        try { api?.recycle() } catch (e: Throwable) { }
        api = null
    }

    private fun init(): TessBaseAPI? {
        return try {
            val base = File(ctx.filesDir, "tesseract")
            val dir = File(base, "tessdata")
            val file = File(dir, "fas.traineddata")
            if (!file.exists() || file.length() == 0L) {
                dir.mkdirs()
                ctx.assets.open("tessdata/fas.traineddata").use { inp ->
                    file.outputStream().use { out -> inp.copyTo(out) }
                }
            }
            val t = TessBaseAPI()
            if (!t.init(base.absolutePath, "fas")) {
                t.recycle()
                failed = true
                return null
            }
            t.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT)
            api = t
            t
        } catch (e: Throwable) {
            failed = true      // مدل داخل اپ نیست یا باز نشد: فقط QR و ارقام انگلیسی خوانده می‌شود
            null
        }
    }

    companion object {
    /** چرخاندن، بریدن ناحیه قاب اسکن، کوچک کردن و خاکستری با کنتراست بیشتر (برای چاپ کم‌رنگ). */
    fun prepare(src: Bitmap, rotation: Int): Bitmap {
        val m = Matrix().apply { postRotate(rotation.toFloat()) }
        val rotated = if (rotation != 0) Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true) else src
        val w = rotated.width
        val h = rotated.height
        val cx = (w * 0.03).toInt()
        val cy = (h * 0.12).toInt()
        val cw = (w * 0.94).toInt()
        val ch = (h * 0.62).toInt().coerceAtMost(h - cy)
        val cropped = Bitmap.createBitmap(rotated, cx, cy, cw, ch)
        val scale = if (cw > 1400) 1400f / cw else 1f
        val outW = (cw * scale).toInt()
        val outH = (ch * scale).toInt()
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val cm = ColorMatrix().apply { setSaturation(0f) }
        val contrast = 1.6f
        val shift = (-0.5f * contrast + 0.5f) * 255f
        cm.postConcat(ColorMatrix(floatArrayOf(
            contrast, 0f, 0f, 0f, shift,
            0f, contrast, 0f, 0f, shift,
            0f, 0f, contrast, 0f, shift,
            0f, 0f, 0f, 1f, 0f
        )))
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(cm) }
        Canvas(out).apply {
            scale(scale, scale)
            drawBitmap(cropped, 0f, 0f, paint)
        }
        if (cropped !== rotated) cropped.recycle()
        if (rotated !== src) rotated.recycle()
        return out
    }
    }
}
