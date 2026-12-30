package com.tonybenoy.smbdrop.transfer

import android.content.Context
import android.media.ExifInterface
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.tonybenoy.smbdrop.routing.Names
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** EXIF creation time is the only source used for the server file's modified time. */
object Dates {
    private val MIN_MS = 946684800000L   // 2000-01-01
    private val MAX_MS = 4102444800000L  // 2100-01-01
    private val exifFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)
    private val imageExt = setOf("jpg", "jpeg", "png", "heic", "webp", "tif", "tiff")

    fun sane(ms: Long): Long = if (ms in MIN_MS..MAX_MS) ms else 0L

    fun fromExif(s: String?): Long {
        if (s.isNullOrBlank()) return 0L
        val raw = s.trim().trim('\u0000')
        if (raw.length < 19) return 0L
        val clean = raw.substring(0, 10).replace(':', '-') + raw.substring(10)
        val ms = runCatching {
            LocalDateTime.parse(clean, exifFmt).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrDefault(0L)
        return sane(ms)
    }

    private val exifTags = listOf(
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_DATETIME,
    )

    private fun ExifInterface.creationMillis(): Long =
        exifTags.firstNotNullOfOrNull { tag -> fromExif(getAttribute(tag)) } ?: 0L

    /** Reads the EXIF creation timestamp right before upload, without loading the whole file into memory.
     * FileDescriptor goes through RandomAccessFile (only the EXIF segment is read); InputStream is a fallback. */
    fun exifCreationTime(c: Context, uri: Uri, name: String, mime: String?): Long {
        if (!(mime ?: "").startsWith("image/") && Names.ext(name) !in imageExt) return 0L
        val fd = runCatching { c.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
        if (fd != null) return fd.use { pfd ->
            runCatching { ExifInterface(pfd.fileDescriptor).creationMillis() }.getOrDefault(0L)
        }
        return runCatching { c.contentResolver.openInputStream(uri)?.use { ExifInterface(it).creationMillis() } ?: 0L }
            .getOrDefault(0L)
    }

    /** Cheap timestamp for routing templates; never reads full file bytes (2000-file shares would ANR/OOM).
     * The server upload reads EXIF creation time separately on Dispatchers.IO. */
    fun fromUri(c: Context, uri: Uri, name: String, mime: String?): Long {
        var ms = 0L
        runCatching {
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
