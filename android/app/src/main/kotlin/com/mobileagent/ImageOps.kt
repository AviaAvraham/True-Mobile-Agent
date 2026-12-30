// Kotlin - ImageOps.kt - decode, orient, downscale and base64-encode images
package com.mobileagent

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.Base64
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

object ImageOps {

    fun encodeBytes(bytes: ByteArray, maxPx: Int, quality: Int): Map<String, Any?> {
        val limit = maxPx.coerceAtLeast(64)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) throw IllegalArgumentException("Not a readable image file.")

        var sample = 1
        while (srcW / (sample * 2) >= limit || srcH / (sample * 2) >= limit) sample *= 2

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            ?: throw IllegalArgumentException("Could not decode image.")
        val oriented = applyOrientation(bytes, decoded)
        return try {
            encodeBitmap(oriented, limit, quality)
        } finally {
            oriented.recycle()
        }
    }

    fun encodeStream(stream: InputStream, maxPx: Int, quality: Int): Map<String, Any?> {
        val bytes = stream.use { it.readBytes() }
        return encodeBytes(bytes, maxPx, quality)
    }

    /**
     * Phone cameras store the pixels sideways and put the rotation in EXIF.
     * Without this the vision model reads every portrait photo on its side.
     */
    private fun applyOrientation(bytes: ByteArray, bitmap: Bitmap): Bitmap {
        return try {
            val exif = ExifInterface(ByteArrayInputStream(bytes))
            val orientation = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.postRotate(90f)
                    matrix.postScale(-1f, 1f)
                }

                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.postRotate(270f)
                    matrix.postScale(-1f, 1f)
                }

                else -> return bitmap
            }
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated !== bitmap) bitmap.recycle()
            rotated
        } catch (_: Throwable) {
            bitmap
        }
    }

    fun encodeBitmap(bitmap: Bitmap, maxPx: Int, quality: Int): Map<String, Any?> {
        val limit = maxPx.coerceAtLeast(64)
        val w = bitmap.width
        val h = bitmap.height
        val scale = minOf(1f, limit.toFloat() / maxOf(w, h).toFloat())
        val out = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                bitmap,
                (w * scale).toInt().coerceAtLeast(1),
                (h * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            bitmap
        }
        val buf = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 95), buf)
        val base64 = Base64.encodeToString(buf.toByteArray(), Base64.NO_WRAP)
        val outW = out.width
        val outH = out.height
        if (out !== bitmap) out.recycle()
        return mapOf(
            "base64" to base64,
            "mime" to "image/jpeg",
            "width" to w,
            "height" to h,
            "scaledWidth" to outW,
            "scaledHeight" to outH,
            "bytes" to buf.size(),
        )
    }
}
