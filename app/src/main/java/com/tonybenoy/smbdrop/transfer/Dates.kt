package com.tonybenoy.smbdrop.transfer

import android.content.Context
import android.media.ExifInterface
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.tonybenoy.smbdrop.routing.Names
import java.io.InputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Capture-time helpers shared by uploads and the "Fix dates" action in Browse. */
object Dates {
    private val MIN_MS = 946684800000L   // 2000-01-01
    private val MAX_MS = 4102444800000L  // 2100-01-01
    private val exifFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)
    private val datePatterns = listOf(
        Regex("(?:^|[^0-9])((?:19|20)\\d{2})[-_.]?(\\d{2})[-_.]?(\\d{2})[ T_-](\\d{2})[-_:.]?(\\d{2})[-_:.]?(\\d{2})"),
        Regex("(?:^|[^0-9])(?:IMG|VID|PXL|DSC|DSCN|MOV|PHOTO|Screenshot|SVID)[_-]?((?:19|20)\\d{2})(\\d{2})(\\d{2})[_-]?(\\d{2})(\\d{2})(\\d{2})", RegexOption.IGNORE_CASE),
        Regex("(?:^|[^0-9])((?:19|20)\\d{2})(\\d{2})(\\d{2})[_-]?(\\d{2})(\\d{2})(\\d{2})"),
        Regex("(?:^|[^0-9])((?:19|20)\\d{2})[-_.]?(\\d{2})[-_.]?(\\d{2})(?:[^0-9]|$)"),
    )

    fun sane(ms: Long): Long = if (ms in MIN_MS..MAX_MS) ms else 0L

    private val epochPattern = Regex("(?:^|[^0-9])(1[5-9]\\d{11})(?:[^0-9]|$)")

    fun fromFileName(name: String): Long {
        epochPattern.find(name)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { sane(it) }?.takeIf { it > 0 }?.let { return it }
        for (p in datePatterns) {
            val m = p.find(name) ?: continue
            val g = m.groupValues
            val y = g[1].toIntOrNull() ?: continue
            val mo = g[2].toIntOrNull() ?: continue
            val d = g[3].toIntOrNull() ?: continue
            val h = if (g.size > 4) g[4].toIntOrNull() ?: 0 else 0
            val mi = if (g.size > 5) g[5].toIntOrNull() ?: 0 else 0
            val s = if (g.size > 6) g[6].toIntOrNull() ?: 0 else 0
            val ms = runCatching {
                LocalDateTime.of(y, mo, d, h, mi, s).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            }.getOrDefault(0L)
            if (ms > 0) return sane(ms)
        }
        return 0L
    }

    fun fromExif(s: String?): Long {
        if (s.isNullOrBlank()) return 0L
        val raw = s.trim()
        if (raw.length < 19) return 0L
        val clean = raw.substring(0, 10).replace(':', '-') + raw.substring(10)
        val ms = runCatching {
            LocalDateTime.parse(clean, exifFmt).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrDefault(0L)
        return sane(ms)
    }

    private fun exifTime(input: InputStream): Long = runCatching {
        val ex = ExifInterface(input)
        listOf(ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_DATETIME)
            .firstNotNullOfOrNull { tag -> fromExif(ex.getAttribute(tag)) } ?: 0L
    }.getOrDefault(0L)

    /** Best-effort capture time: date-stamped filename (camera-generated) is more trustworthy than MediaStore,
     * which can be overwritten on import/copy. MediaStore DATE_TAKEN is already ms; DATE_MODIFIED is seconds. */
    fun fromUri(c: Context, uri: Uri, name: String, mime: String?): Long {
        var ms = fromFileName(name)
        val ext = Names.ext(name)
        if (ms <= 0L && (mime?.startsWith("image/") == true || ext in setOf("jpg", "jpeg", "png", "heic", "webp", "tif", "tiff"))) {
            runCatching { c.contentResolver.openInputStream(uri)?.use { ms = exifTime(it) } }
        }
        if (ms <= 0L) runCatching {
            c.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED),
                null, null, null)?.use { cur ->
                if (cur.moveToFirst()) {
                    val taken = if (cur.isNull(0)) 0L else sane(cur.getLong(0))
                    val mod = if (cur.isNull(1)) 0L else sane(cur.getLong(1) * 1000)
                    ms = if (taken > 0) taken else mod
                }
            }
        }
        if (ms <= 0L) runCatching {
            c.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { cur ->
                if (cur.moveToFirst() && !cur.isNull(0)) ms = sane(cur.getLong(0))
            }
        }
        if (ms <= 0L && uri.scheme == "file") ms = runCatching { sane(java.io.File(uri.path!!).lastModified()) }.getOrDefault(0L)
        return ms
    }
}
