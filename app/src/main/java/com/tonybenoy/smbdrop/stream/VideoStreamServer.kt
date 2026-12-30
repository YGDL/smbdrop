package com.tonybenoy.smbdrop.stream

import android.net.Uri
import com.tonybenoy.smbdrop.App
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/** Loopback HTTP streaming proxy with Range support so any video player can stream directly from SMB. */
object VideoStreamServer {
    private val token = java.util.UUID.randomUUID().toString().replace("-", "")
    private var server: ServerSocket? = null
    @Volatile private var port = -1

    @Synchronized fun ensureStarted(app: App) {
        if (server != null) return
        val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        server = ss
        port = ss.localPort
        Thread({
            while (!ss.isClosed) {
                try {
                    val s = ss.accept()
                    app.scope.launch(Dispatchers.IO) { handle(app, s) }
                } catch (_: Exception) { break }
            }
        }, "smb-http-stream").apply { isDaemon = true; start() }
    }

    fun url(destId: Long, path: String, mime: String): String =
        "http://127.0.0.1:$port/video?t=$token&d=$destId&p=${Uri.encode(path)}&m=${Uri.encode(mime)}"

    private fun send(out: OutputStream, status: String, extra: String = "") {
        out.write("HTTP/1.1 $status\r\n${extra}Connection: close\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private suspend fun handle(app: App, socket: Socket) {
        socket.use { s ->
            try {
                val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val line = reader.readLine() ?: return
                val parts = line.split(' ')
                if (parts.size < 2) return
                val method = parts[0]
                if (method != "GET" && method != "HEAD") { send(s.getOutputStream(), "405 Method Not Allowed"); return }
                val u = Uri.parse(parts[1])
                if (u.getQueryParameter("t") != token) { send(s.getOutputStream(), "403 Forbidden"); return }
                val destId = u.getQueryParameter("d")?.toLongOrNull() ?: return
                val path = u.getQueryParameter("p") ?: return
                val mime = u.getQueryParameter("m") ?: "video/mp4"
                var range: String? = null
                while (true) {
                    val h = reader.readLine() ?: break
                    if (h.isEmpty()) break
                    if (h.startsWith("Range:", ignoreCase = true)) range = h.substringAfter(':').trim()
                }
                val dest = app.db.destinations().get(destId) ?: return
                val out = s.getOutputStream()
                app.pool.use(dest) { conn ->
                    conn.openRead(path).use { f ->
                        val size = f.fileInformation.standardInformation.endOfFile
                        var start = 0L
                        var end = size - 1
                        var status = "200 OK"
                        if (range != null && range.startsWith("bytes=", ignoreCase = true)) {
                            val spec = range.substringAfter('=')
                            val dash = spec.indexOf('-')
                            if (dash >= 0) {
                                val a = spec.substring(0, dash).toLongOrNull()
                                val b = spec.substring(dash + 1).toLongOrNull()
                                start = when {
                                    a != null -> a.coerceIn(0, maxOf(size - 1, 0))
                                    b != null -> maxOf(0, size - b)
                                    else -> 0L
                                }
                                if (b != null) end = minOf(b, size - 1)
                                status = "206 Partial Content"
                            }
                        }
                        if (start >= size || end < start) {
                            send(out, "416 Range Not Satisfiable", "Content-Range: bytes */$size\r\n")
                            return@use
                        }
                        val len = end - start + 1
                        android.util.Log.d("SmbStream", "$method $status range=$range bytes=$start-$end/$size path=$path")
                        out.write(buildString {
                            append("HTTP/1.1 $status\r\n")
                            append("Content-Type: $mime\r\n")
                            append("Accept-Ranges: bytes\r\n")
                            append("Content-Length: $len\r\n")
                            append("Cache-Control: no-store\r\n")
                            append("Connection: close\r\n")
                            if (status.startsWith("206")) append("Content-Range: bytes $start-$end/$size\r\n")
                            append("\r\n")
                        }.toByteArray(Charsets.ISO_8859_1))
                        out.flush()
                        if (method == "HEAD") return@use
                        val buf = ByteArray(64 shl 10)
                        var pos = start
                        var sent = 0L
                        while (pos <= end && !s.isClosed && !s.isOutputShutdown) {
                            val want = minOf(buf.size.toLong(), end - pos + 1).toInt()
                            var got = 0
                            while (got < want) {
                                val n = f.read(buf, pos + got, got, minOf(64 shl 10, want - got))
                                if (n <= 0) break
                                got += n
                            }
                            if (got <= 0) break
                            out.write(buf, 0, got)
                            out.flush()
                            pos += got; sent += got
                        }
                        android.util.Log.d("SmbStream", "sent=$sent/$len path=$path")
                    }
                }
            } catch (e: Exception) { android.util.Log.w("SmbStream", "stream failed", e); runCatching { s.close() } }
        }
    }
}
