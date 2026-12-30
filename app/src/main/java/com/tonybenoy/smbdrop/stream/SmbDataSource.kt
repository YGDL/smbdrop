package com.tonybenoy.smbdrop.stream

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.hierynomus.smbj.share.File
import com.tonybenoy.smbdrop.data.Destination
import com.tonybenoy.smbdrop.smb.SmbConn
import kotlin.math.min

/**
 * ExoPlayer DataSource reading arbitrary byte ranges directly from an SMB share.
 * Uses a single reused SMB connection and a 512 KB..1 MB read-ahead window so small
 * ExoPlayer reads don't turn into one SMB round-trip per 8 KB.
 */
@UnstableApi
class SmbDataSource(private val conn: SmbConn, private val path: String) : BaseDataSource(true) {
    private var file: File? = null
    private var spec: DataSpec? = null
    private var pos = 0L
    private var remaining = 0L
    private var winStart = -1L
    private var winBuf = ByteArray(0)
    private var opened = false
    private var statBytes = 0L
    private var statStart = System.currentTimeMillis()

    override fun open(dataSpec: DataSpec): Long {
        close()
        val size = conn.size(path)
        val start = dataSpec.position.coerceIn(0L, size)
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) size - start
                    else min(dataSpec.length, size - start)
        file = conn.openRead(path)
        pos = start
        winStart = -1L
        winBuf = ByteArray(0)
        spec = dataSpec
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (remaining <= 0L || length <= 0) return C.RESULT_END_OF_INPUT
        val want = min(length.toLong(), remaining).toInt()
        if (pos < winStart || pos >= winStart + winBuf.size) {
            if (!fillWindow(want)) return C.RESULT_END_OF_INPUT
        }
        val from = (pos - winStart).toInt()
        val n = min(want, winBuf.size - from)
        if (n <= 0) return C.RESULT_END_OF_INPUT
        System.arraycopy(winBuf, from, buffer, offset, n)
        pos += n
        remaining -= n
        bytesTransferred(n)
        return n
    }

    /** Fetch a large SMB block once and serve subsequent small ExoPlayer reads from memory. */
    private fun fillWindow(want: Int): Boolean {
        val chunk = maxOf(512 shl 10, want * 4).coerceAtMost(1 shl 20)
        val toFetch = min(chunk.toLong(), remaining).toInt()
        val b = ByteArray(toFetch)
        var got = 0
        // Retry once on a dropped SMB session; disk() reconnects transparently.
        repeat(2) { attempt ->
            if (got > 0) return@repeat
            val f = runCatching { file ?: conn.openRead(path).also { file = it } }.getOrNull() ?: return@repeat
            try {
                while (got < toFetch) {
                    val n = f.read(b, pos + got, got, min(256 shl 10, toFetch - got))
                    if (n <= 0) break
                    got += n
                }
            } catch (e: Exception) {
                android.util.Log.w("SmbVideo", "SMB read failed at $pos (attempt $attempt)", e)
                runCatching { f.close() }
                file = null
                got = 0
            }
        }
        if (got <= 0) return false
        statBytes += got
        if (statBytes >= (2L shl 20)) {
            val sec = (System.currentTimeMillis() - statStart) / 1000f
            if (sec > 0f) android.util.Log.d("SmbVideo", "throughput=%.2f MB/s pos=%d".format(statBytes / sec / (1024f * 1024f), pos))
            statBytes = 0L; statStart = System.currentTimeMillis()
        }
        winBuf = b.copyOf(got)
        winStart = pos
        return true
    }

    override fun getUri(): Uri? = spec?.uri

    override fun close() {
        if (opened) transferEnded()
        opened = false
        runCatching { file?.close() }; file = null
    }
}

@UnstableApi
class SmbDataSourceFactory(private val dest: Destination, private val path: String) : DataSource.Factory {
    private val conn = SmbConn(dest, soTimeoutSeconds = 10)
    override fun createDataSource(): DataSource = SmbDataSource(conn, path)
    fun close() = runCatching { conn.close() }
    /** Force a fresh SMB session on the next read without changing the ExoPlayer instance. */
    fun reconnect() = runCatching { conn.close() }
}
