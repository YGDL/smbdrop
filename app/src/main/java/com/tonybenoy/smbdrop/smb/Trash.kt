package com.tonybenoy.smbdrop.smb

import com.tonybenoy.smbdrop.data.Destination

private const val DAY_MS = 86_400_000L

/** One deleted item inside the server's hidden .smbdrop-trash/<deletedAt>/ folder. */
data class TrashItem(
    val dest: Destination,
    val batch: Long,
    val name: String,
    val path: String,
    val origin: String,
    val isDir: Boolean,
    val size: Long,
    val modified: Long,
) {
    val originPath get() = listOf(origin, name).filter { it.isNotEmpty() }.joinToString("/")
    val expiresAt get() = batch + TRASH_DAYS * DAY_MS
    val daysLeft get() = ((expiresAt - System.currentTimeMillis()) / DAY_MS).coerceAtLeast(0)
}

/** Remove trash batches older than 30 days. */
fun cleanExpiredTrash(c: SmbConn) {
    if (!c.exists(TRASH)) return
    val cutoff = System.currentTimeMillis() - TRASH_DAYS * DAY_MS
    c.list(TRASH).filter { (it.name.toLongOrNull() ?: Long.MAX_VALUE) < cutoff }
        .forEach { runCatching { c.delete(it.path, true) } }
}

fun listTrash(c: SmbConn, d: Destination): List<TrashItem> {
    if (!c.exists(TRASH)) return emptyList()
    val out = ArrayList<TrashItem>()
    for (b in c.list(TRASH)) {
        val batch = b.name.toLongOrNull() ?: continue
        val origin = runCatching { c.readText("$TRASH/${b.name}/$TRASH_ORIGIN").trim() }.getOrDefault("")
        c.list(b.path).filter { it.name != TRASH_ORIGIN }.forEach { e ->
            out += TrashItem(d, batch, e.name, e.path, origin, e.isDir, e.size, e.modified)
        }
    }
    return out.sortedByDescending { it.batch }
}
