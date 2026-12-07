package com.poco.procam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.ExifInterface
import android.media.Image
import android.net.Uri
import android.provider.MediaStore
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object PhotoSaver {

    class Params(
        val captureW: Int,
        val captureH: Int,
        val outW: Int,
        val outH: Int,
        val sensorOrientation: Int,
        val mirror: Boolean,
        val quality: Int,
        val hdrMerge: Boolean,
        val portrait: Boolean,
    )

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    private fun insert(ctx: Context, name: String, mime: String): Uri {
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Vcam")
        }
        return ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
            ?: throw IllegalStateException("MediaStore menolak")
    }

    private fun write(ctx: Context, bytes: ByteArray): Uri {
        val uri = insert(ctx, "VCAM_${stamp()}.jpg", "image/jpeg")
        ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
        return uri
    }

    /** Proses hasil tangkapan lalu simpan. Dipanggil di thread latar. Mengembalikan pesan status. */
    fun process(ctx: Context, parts: List<ByteArray>, p: Params): Pair<Uri?, String> {
        val cropNeeded = p.outW < p.captureW || p.outH < p.captureH
        val needBitmap = p.hdrMerge || p.portrait || p.mirror
        var note = ""
        try {
            if (!needBitmap && !cropNeeded) {
                return write(ctx, parts[0]) to "Foto tersimpan di DCIM/Vcam"
            }
            val cropRect = Rect(
                (p.captureW - p.outW) / 2, (p.captureH - p.outH) / 2,
                (p.captureW - p.outW) / 2 + p.outW, (p.captureH - p.outH) / 2 + p.outH,
            )
            var bmp: Bitmap
            var cropped = false
            if (p.hdrMerge && parts.size == 3) {
                bmp = try {
                    mergeHdr(parts)
                } catch (_: Throwable) {
                    note = " (HDR gagal, memakai satu frame)"
                    BitmapFactory.decodeByteArray(parts[1], 0, parts[1].size)
                }
            } else if (!p.portrait && cropNeeded) {
                val dec = BitmapRegionDecoder.newInstance(parts[0], 0, parts[0].size, false)!!
                bmp = dec.decodeRegion(cropRect, null)!!
                dec.recycle()
                cropped = true
            } else {
                bmp = BitmapFactory.decodeByteArray(parts[0], 0, parts[0].size)
            }
            if (cropNeeded && !cropped) {
                val r = Rect(cropRect).apply {
                    // sesuaikan jika ukuran decode berbeda dari ukuran capture
                    right = min(right, bmp.width); bottom = min(bottom, bmp.height)
                }
                bmp = Bitmap.createBitmap(bmp, r.left, r.top, r.width(), r.height())
            }
            bmp = rotateMirror(bmp, p.sensorOrientation, p.mirror)
            if (p.portrait) {
                val b = try { bokeh(bmp) } catch (_: Throwable) { null }
                if (b != null) bmp = b else note = " (subjek tidak terdeteksi, tanpa blur)"
            }
            val bos = ByteArrayOutputStream(2 shl 20)
            bmp.compress(Bitmap.CompressFormat.JPEG, p.quality, bos)
            bmp.recycle()
            return write(ctx, bos.toByteArray()) to "Foto tersimpan di DCIM/Vcam$note"
        } catch (e: Throwable) {
            // Gagal memproses (mis. memori): simpan JPEG asli.
            return try {
                write(ctx, parts[min(1, parts.size - 1)]) to "Foto asli disimpan (${e.javaClass.simpleName})"
            } catch (e2: Throwable) {
                null to "Gagal menyimpan foto: ${e2.message}"
            }
        }
    }

    private fun rotateMirror(src: Bitmap, degrees: Int, mirror: Boolean): Bitmap {
        if (degrees % 360 == 0 && !mirror) return src
        val m = Matrix()
        m.postRotate(degrees.toFloat())
        if (mirror) m.postScale(-1f, 1f)
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (out !== src) src.recycle()
        return out
    }

    // ------------------------------------------------------------------ DNG

    fun saveDng(
        ctx: Context,
        chars: CameraCharacteristics,
        result: TotalCaptureResult,
        image: Image,
        sensorOrientation: Int,
    ): String {
        return try {
            val uri = insert(ctx, "VCAM_${stamp()}.dng", "image/x-adobe-dng")
            val dng = DngCreator(chars, result)
            try {
                dng.setOrientation(
                    when (sensorOrientation) {
                        90 -> ExifInterface.ORIENTATION_ROTATE_90
                        180 -> ExifInterface.ORIENTATION_ROTATE_180
                        270 -> ExifInterface.ORIENTATION_ROTATE_270
                        else -> ExifInterface.ORIENTATION_NORMAL
                    }
                )
                ctx.contentResolver.openOutputStream(uri)?.use { dng.writeImage(it, image) }
            } finally {
                dng.close()
            }
            "RAW (DNG) tersimpan di DCIM/Vcam"
        } catch (e: Throwable) {
            "Gagal menyimpan DNG: ${e.message}"
        }
    }

    // ------------------------------------------------------------------ HDR (fusi eksposur)

    private fun boxBlur(a: FloatArray, w: Int, h: Int, r: Int) {
        val tmp = FloatArray(a.size)
        val inv = 1f / (2 * r + 1)
        for (y in 0 until h) {
            val off = y * w
            var sum = 0f
            for (x in -r..r) sum += a[off + x.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[off + x] = sum * inv
                sum += a[off + min(w - 1, x + r + 1)] - a[off + max(0, x - r)]
            }
        }
        for (x in 0 until w) {
            var sum = 0f
            for (y in -r..r) sum += tmp[y.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                a[y * w + x] = sum * inv
                sum += tmp[min(h - 1, y + r + 1) * w + x] - tmp[max(0, y - r) * w + x]
            }
        }
    }

    /** parts: [gelap, normal, terang]. Bobot dihitung di resolusi rendah lalu di-interpolasi. */
    private fun mergeHdr(parts: List<ByteArray>): Bitmap {
        val src = parts.map { BitmapFactory.decodeByteArray(it, 0, it.size) }
        val w = src[0].width
        val h = src[0].height
        val sw = max(2, w / 4)
        val sh = max(2, h / 4)
        val wts = Array(3) { FloatArray(sw * sh) }
        for (k in 0..2) {
            val small = Bitmap.createScaledBitmap(src[k], sw, sh, true)
            val px = IntArray(sw * sh)
            small.getPixels(px, 0, sw, 0, 0, sw, sh)
            small.recycle()
            for (i in px.indices) {
                val c = px[i]
                val r = (c shr 16) and 255
                val g = (c shr 8) and 255
                val b = c and 255
                val lum = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
                val sat = (max(r, max(g, b)) - min(r, min(g, b))) / 255f
                val d = lum - 0.5f
                wts[k][i] = exp(-(d * d) / 0.08f) * (0.3f + sat) + 1e-4f
            }
            boxBlur(wts[k], sw, sh, 3)
            boxBlur(wts[k], sw, sh, 3)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val rows = Array(3) { IntArray(w) }
        val outRow = IntArray(w)
        val xi0 = IntArray(w)
        val xt = FloatArray(w)
        for (x in 0 until w) {
            val fx = x * (sw - 1f) / (w - 1)
            xi0[x] = min(sw - 2, fx.toInt())
            xt[x] = fx - xi0[x]
        }
        for (y in 0 until h) {
            for (k in 0..2) src[k].getPixels(rows[k], 0, w, 0, y, w, 1)
            val fy = y * (sh - 1f) / (h - 1)
            val y0 = min(sh - 2, fy.toInt())
            val ty = fy - y0
            for (x in 0 until w) {
                val i00 = y0 * sw + xi0[x]
                val tx = xt[x]
                var wr = 0f; var wg = 0f; var wb = 0f; var ws = 0f
                for (k in 0..2) {
                    val a = wts[k]
                    val top = a[i00] + (a[i00 + 1] - a[i00]) * tx
                    val bot = a[i00 + sw] + (a[i00 + sw + 1] - a[i00 + sw]) * tx
                    val wk = top + (bot - top) * ty
                    val c = rows[k][x]
                    wr += wk * ((c shr 16) and 255)
                    wg += wk * ((c shr 8) and 255)
                    wb += wk * (c and 255)
                    ws += wk
                }
                val r = (wr / ws).roundToInt().coerceIn(0, 255)
                val g = (wg / ws).roundToInt().coerceIn(0, 255)
                val b = (wb / ws).roundToInt().coerceIn(0, 255)
                outRow[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            out.setPixels(outRow, 0, w, 0, y, w, 1)
        }
        src.forEach { it.recycle() }
        return out
    }

    // ------------------------------------------------------------------ Potret (blur latar)

    /** Mengembalikan null jika tidak ada subjek orang yang terdeteksi. */
    private fun bokeh(src: Bitmap): Bitmap? {
        val w = src.width
        val h = src.height
        val scale = 512f / max(w, h)
        val small = Bitmap.createScaledBitmap(
            src, (w * scale).roundToInt().coerceAtLeast(2), (h * scale).roundToInt().coerceAtLeast(2), true
        )
        val segmenter = Segmentation.getClient(
            SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                .build()
        )
        val mw: Int
        val mh: Int
        val mask: FloatArray
        try {
            val res = Tasks.await(segmenter.process(InputImage.fromBitmap(small, 0)), 10, TimeUnit.SECONDS)
            mw = res.width
            mh = res.height
            mask = FloatArray(mw * mh)
            val buf = res.buffer
            buf.rewind()
            for (i in mask.indices) mask[i] = buf.getFloat()
        } finally {
            segmenter.close()
            small.recycle()
        }
        if (mask.average() < 0.03) return null
        boxBlur(mask, mw, mh, 2)

        // Latar buram: perkecil, blur per kanal, perbesar kembali.
        val bw = max(2, w / 8)
        val bh = max(2, h / 8)
        val bs = Bitmap.createScaledBitmap(src, bw, bh, true)
        val bp = IntArray(bw * bh)
        bs.getPixels(bp, 0, bw, 0, 0, bw, bh)
        val ch = Array(3) { FloatArray(bw * bh) }
        for (i in bp.indices) {
            ch[0][i] = ((bp[i] shr 16) and 255).toFloat()
            ch[1][i] = ((bp[i] shr 8) and 255).toFloat()
            ch[2][i] = (bp[i] and 255).toFloat()
        }
        val rad = max(3, bw / 70)
        for (c in ch) { boxBlur(c, bw, bh, rad); boxBlur(c, bw, bh, rad) }
        for (i in bp.indices) {
            bp[i] = (0xFF shl 24) or
                (ch[0][i].roundToInt().coerceIn(0, 255) shl 16) or
                (ch[1][i].roundToInt().coerceIn(0, 255) shl 8) or
                ch[2][i].roundToInt().coerceIn(0, 255)
        }
        bs.setPixels(bp, 0, bw, 0, 0, bw, bh)
        val blur = Bitmap.createScaledBitmap(bs, w, h, true)
        bs.recycle()

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val a = IntArray(w)
        val b = IntArray(w)
        val o = IntArray(w)
        for (y in 0 until h) {
            src.getPixels(a, 0, w, 0, y, w, 1)
            blur.getPixels(b, 0, w, 0, y, w, 1)
            val fy = y * (mh - 1f) / (h - 1)
            val y0 = min(mh - 2, fy.toInt())
            val ty = fy - y0
            for (x in 0 until w) {
                val fx = x * (mw - 1f) / (w - 1)
                val x0 = min(mw - 2, fx.toInt())
                val tx = fx - x0
                val i = y0 * mw + x0
                val top = mask[i] + (mask[i + 1] - mask[i]) * tx
                val bot = mask[i + mw] + (mask[i + mw + 1] - mask[i + mw]) * tx
                var m = ((top + (bot - top) * ty) - 0.3f) / 0.5f
                m = m.coerceIn(0f, 1f)
                m = m * m * (3f - 2f * m)
                val inv = 1f - m
                val ca = a[x]
                val cb = b[x]
                val r = (((ca shr 16) and 255) * m + ((cb shr 16) and 255) * inv).toInt()
                val g = (((ca shr 8) and 255) * m + ((cb shr 8) and 255) * inv).toInt()
                val bl = ((ca and 255) * m + (cb and 255) * inv).toInt()
                o[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
            }
            out.setPixels(o, 0, w, 0, y, w, 1)
        }
        blur.recycle()
        src.recycle()
        return out
    }
}
