package com.tonybenoy.smbdrop.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.tonybenoy.smbdrop.routing.Names
import com.tonybenoy.smbdrop.smb.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat

/** Files deleted from Browse, kept on the server for 30 days with manual restore / permanent delete. */
@Composable
fun RecycleBinScreen(vm: AppVm, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<TrashItem>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var confirmEmpty by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    val dests by vm.destinations.collectAsState()

    fun refresh() = scope.launch {
        items = withContext(Dispatchers.IO) {
            val out = ArrayList<TrashItem>()
            for (d in vm.app.db.destinations().list()) {
                runCatching { vm.app.pool.use(d) { c -> cleanExpiredTrash(c); out += listTrash(c, d) } }
            }
            out.sortedByDescending { it.batch }
        }
        loaded = true
    }
    LaunchedEffect(reload) { refresh() }
    BackHandler(onBack = onClose)

    fun removeBatchIfEmpty(c: SmbConn, trashPath: String) {
        runCatching {
            if (c.list(trashPath).none { it.name != TRASH_ORIGIN }) {
                runCatching { c.delete("$trashPath/$TRASH_ORIGIN", false) }
                c.delete(trashPath, false)
            }
        }
    }
    suspend fun restore(item: TrashItem) = withContext(Dispatchers.IO) {
        runCatching {
            vm.app.pool.use(item.dest) { c ->
                val dir = item.origin
                if (dir.isNotEmpty()) c.mkdirs(dir)
                var target = item.originPath
                if (c.exists(target)) {
                    var n = 2
                    val base = if (dir.isEmpty()) "" else "$dir/"
                    while (c.exists(base + Names.numbered(item.name, n))) n++
                    target = base + Names.numbered(item.name, n)
                }
                c.rename(item.path, target, item.isDir)
                removeBatchIfEmpty(c, item.path.substringBeforeLast('/'))
            }
        }
    }
    suspend fun purge(item: TrashItem) = withContext(Dispatchers.IO) {
        runCatching {
            vm.app.pool.use(item.dest) { c ->
                c.delete(item.path, item.isDir)
                removeBatchIfEmpty(c, item.path.substringBeforeLast('/'))
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.statusBarsPadding().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClose) { Icon(Icons.Filled.ArrowBack, tr("Back")) }
            Text(tr("Recycle bin"), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
            if (items.isNotEmpty()) TextButton({ confirmEmpty = true }) { Text(tr("Empty recycle bin"), color = danger()) }
        }
        if (loaded && items.isEmpty()) EmptyState("🗑", tr("No deleted files"), hint = tr("Items in the recycle bin are permanently removed after 30 days."))
        LazyColumn(contentPadding = PaddingValues(20.dp, 0.dp, 20.dp, 140.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(items, key = { "${it.dest.id}:${it.path}" }) { e ->
                Card28 {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (e.isDir) "📁" else "📄"); Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(e.name, style = MaterialTheme.typography.titleSmall)
                            Text(buildString {
                                append(dests.firstOrNull { it.id == e.dest.id }?.nickname ?: e.dest.nickname)
                                append(" › "); append(e.origin.ifEmpty { "/" }); append(" · ")
                                append(trf("%1\$d days left", e.daysLeft.toInt())); append(" · ")
                                append(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(java.util.Date(e.batch)))
                                append(if (e.isDir) "" else " · ${fmtBytes(e.size)}")
                            }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton({ scope.launch { restore(e); reload++ } }) { Text(tr("Restore")) }
                        TextButton({ scope.launch { purge(e); reload++ } }) { Text(tr("Delete permanently"), color = danger()) }
                    }
                }
            }
        }
    }
    if (confirmEmpty) AlertDialog(onDismissRequest = { confirmEmpty = false },
        title = { Text(tr("Empty recycle bin")) },
        text = { Text(tr("Items in the recycle bin are permanently removed after 30 days.")) },
        confirmButton = { TextButton({
            confirmEmpty = false
            scope.launch {
                withContext(Dispatchers.IO) {
                    for (d in vm.app.db.destinations().list()) runCatching {
                        vm.app.pool.use(d) { c ->
                            if (c.exists(TRASH)) c.list(TRASH).forEach { runCatching { c.delete(it.path, true) } }
                        }
                    }
                }
                reload++
            }
        }) { Text(tr("Delete permanently"), color = danger()) } },
        dismissButton = { TextButton({ confirmEmpty = false }) { Text(tr("Cancel")) } })
}
