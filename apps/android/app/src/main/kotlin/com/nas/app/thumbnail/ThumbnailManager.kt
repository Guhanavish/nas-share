package com.nas.app.thumbnail

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

class ThumbnailManager(
    private val cacheDir: File,
    private val maxCacheBytes: Long = 50 * 1024 * 1024L // 50MB
) {
    init {
        cacheDir.mkdirs()
    }

    @Synchronized
    fun getOrGenerateThumbnail(sourceFile: File): ByteArray? {
        if (!sourceFile.exists() || !sourceFile.isFile) return null

        // 1. Bound source file size: skip files > 50MB to prevent allocation exhaustion
        if (sourceFile.length() > 50 * 1024 * 1024L) return null

        val mtime = sourceFile.lastModified()
        val canonPath = try {
            sourceFile.canonicalPath
        } catch (_: Exception) {
            sourceFile.absolutePath
        }

        // 2. Cache key: sha256(canonical_path + mtime)
        val md = MessageDigest.getInstance("SHA-256")
        md.update(canonPath.toByteArray(Charsets.UTF_8))
        md.update(mtime.toString().toByteArray(Charsets.UTF_8))
        val cacheKey = md.digest().joinToString("") { "%02x".format(it) }
        val cacheFile = File(cacheDir, "$cacheKey.jpg")

        // 3. Cache hit check
        if (cacheFile.exists()) {
            try {
                cacheFile.setLastModified(System.currentTimeMillis())
                return cacheFile.readBytes()
            } catch (_: Exception) {}
        }

        // 4. Verify extension
        val ext = sourceFile.extension.lowercase()
        when (ext) {
            "jpg", "jpeg", "png", "webp" -> {}
            else -> return null
        }

        // 5. Decompression bomb prevention: read dimensions first without allocating pixels
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(sourceFile.absolutePath, boundsOpts)

        val width = boundsOpts.outWidth
        val height = boundsOpts.outHeight
        if (width <= 0 || height <= 0 || width > 8192 || height > 8192 || (width.toLong() * height.toLong() > 67108864L)) {
            return null
        }

        // 6. Calculate inSampleSize (power of 2)
        var sampleSize = 1
        while (width / (sampleSize * 2) >= 200 && height / (sampleSize * 2) >= 200) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = BitmapFactory.decodeFile(sourceFile.absolutePath, decodeOpts) ?: return null

        // 7. Scale down to fit 200x200 preserving aspect ratio
        val ratio = minOf(200f / decoded.width.toFloat(), 200f / decoded.height.toFloat())
        val targetW = (decoded.width * ratio).toInt().coerceAtLeast(1)
        val targetH = (decoded.height * ratio).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)

        val stream = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 80, stream)
        if (scaled != decoded) {
            scaled.recycle()
        }
        decoded.recycle()

        val bytes = stream.toByteArray()

        // 8. Cache write and LRU eviction
        try {
            cacheFile.writeBytes(bytes)
            evictIfNeeded()
        } catch (_: Exception) {}

        return bytes
    }

    private fun evictIfNeeded() {
        val files = cacheDir.listFiles() ?: return
        var totalSize = files.sumOf { it.length() }
        if (totalSize > maxCacheBytes) {
            val sorted = files.sortedBy { it.lastModified() }
            for (f in sorted) {
                val len = f.length()
                if (f.delete()) {
                    totalSize -= len
                    if (totalSize <= (maxCacheBytes * 8 / 10)) {
                        break
                    }
                }
            }
        }
    }
}
