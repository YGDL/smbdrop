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

/** ExoPlayer DataSource that reads arbitrary byte ranges directly from an SMB share. */
@UnstableApi
class SmbDataSource(private val dest: Destination, private val path: String) : BaseDataSource(true) {
    private var conn: SmbConn? = null
    private var file: File? = null
    private var spec: DataSpec? = null
    private var pos = 0L
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        val c = SmbConn(dest)
        conn = c
        val size = c.size(path)
        val start = dataSpec.position.coerceIn(0L, size)
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) size - start
                    else min(dataSpec.length, size - start)
        file = c.openRead(path)
        pos = start
        spec = dataSpec
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (remaining <= 0L) return C.RESULT_END_OF_INPUT
        val want = min(length.toLong(), remaining).toInt()
        val n = file?.read(buffer, pos, offset, want) ?: return C.RESULT_END_OF_INPUT
        if (n <= 0) return C.RESULT_END_OF_INPUT
        pos += n
        remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = spec?.uri

    override fun close() {
        if (opened) transferEnded()
        opened = false
        runCatching { file?.close() }; file = null
        runCatching { conn?.close() }; conn = null
    }
}

@UnstableApi
class SmbDataSourceFactory(private val dest: Destination, private val path: String) : DataSource.Factory {
    override fun createDataSource(): DataSource = SmbDataSource(dest, path)
}
