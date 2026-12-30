package com.tonybenoy.smbdrop.ui

import android.content.Intent
import android.graphics.BitmapFactory
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tonybenoy.smbdrop.data.Destination
import com.tonybenoy.smbdrop.provider.Thumbs
import com.tonybenoy.smbdrop.routing.Names
import com.tonybenoy.smbdrop.smb.RemoteEntry
import com.tonybenoy.smbdrop.smb.toSmbError
import com.tonybenoy.smbdrop.transfer.Enqueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val imageExt = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic")

@Composable
fun BrowseScreen(vm: AppVm, openQueue: () -> Unit, openSettings: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val dests by vm.destinations.collectAsState(); val favs by vm.favourites.collectAsState(); val online by vm.online.collectAsState()
    var dest by object {
        operator fun getValue(t: Any?, p: kotlin.reflect.KProperty<*>): Destination? = dests.firstOrNull { it.id == vm.browseDestId }
        operator fun setValue(t: Any?, p: kotlin.reflect.KProperty<*>, v: Destination?) { vm.browseDestId = v?.id }
    }
    var path by object {
        operator fun getValue(t: Any?, p: kotlin.reflect.KProperty<*>): String = vm.browsePath
        operator fun setValue(t: Any?, p: kotlin.reflect.KProperty<*>, v: String) { vm.browsePath = v }
    }
    var entries by remember { mutableStateOf<List<RemoteEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var grid by remember { mutableStateOf(false) }
    var sort by remember { mutableStateOf("name") }
    var desc by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var globalQuery by remember { mutableStateOf("") }
    var typeFilter by remember { mutableStateOf("all") }
    var menu by remember { mutableStateOf(false) }
    var moreMenu by remember { mutableStateOf(false) }
    var movePick by remember { mutableStateOf(false) }
    val recentPrefs = remember { ctx.getSharedPreferences("search", android.content.Context.MODE_PRIVATE) }
    var recents by remember { mutableStateOf(recentPrefs.getString("recent", "")!!.split('\n').filter { it.isNotBlank() }) }
    fun saveRecent(q: String) {
        val n = (listOf(q.trim()) + recents.filter { !it.equals(q.trim(), true) }).take(5)
        recents = n; recentPrefs.edit().putString("recent", n.joinToString("\n")).apply()
    }
    val openCount = vm.open.collectAsState().value.count { it.destinationId == vm.browseDestId }
    var lastOpen by remember { mutableIntStateOf(0) }
    val hits by vm.searchHits.collectAsState(); val busy by vm.searchBusy.collectAsState(); val failed by vm.searchFailed.collectAsState()
    LaunchedEffect(globalQuery) { vm.searchAll(globalQuery) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    LaunchedEffect(vm.browseDestId, vm.browsePath) { selected = emptySet() }   // a selection belongs to the folder it was made in
    var dialog by remember { mutableStateOf<String?>(null) }   // mkdir | rename | delete | move
    var infoEntry by remember { mutableStateOf<RemoteEntry?>(null) }
    var text by remember { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(openCount) { if (openCount < lastOpen) reload++; lastOpen = openCount }   // a transfer finished: show the new file
    var offlineOpen by remember { mutableStateOf(false) }
    var binOpen by remember { mutableStateOf(false) }
    val offlineItems by vm.app.db.offline().all().collectAsState(emptyList())
    var copyStep by remember { mutableStateOf<String?>(null) }   // null | "dest" | "folder"
    var copyDest by remember { mutableStateOf<Destination?>(null) }
    val snack = remember { SnackbarHostState() }

    LaunchedEffect(dest?.id, path, reload) {
        val d = dest ?: return@LaunchedEffect
        loading = true; error = null
        withContext(Dispatchers.IO) {
            try { entries = vm.app.pool.use(d) { it.list(path) } } catch (e: Exception) { error = tr(e.toSmbError().userMessage); entries = emptyList() }
        }
        loading = false
    }
    LaunchedEffect(dest?.id) {
        val d = dest ?: return@LaunchedEffect
        withContext(Dispatchers.IO) {
            runCatching {
                vm.app.pool.use(d) { c ->
                    com.tonybenoy.smbdrop.smb.cleanExpiredTrash(c)
                }
            }
        }
    }
    BackHandler(dest != null) {
        if (selected.isNotEmpty()) selected = emptySet()
        else if (path.isNotEmpty()) path = path.substringBeforeLast('/', "") else dest = null
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        val d = dest ?: return@rememberLauncherForActivityResult
        if (uris.isNotEmpty()) scope.launch {
            val files = withContext(Dispatchers.IO) { uris.map { Enqueue.describe(ctx, it) } }
            Enqueue.upload(ctx, files, d.id, path, trf("Upload to %1\$s", d.nickname), "browse")
        }
    }

    fun docUri(d: Destination, p: String) = DocumentsContract.buildDocumentUri("com.tonybenoy.smbdrop.documents", "${d.id}:$p")

    if (offlineOpen) { OfflineScreen(vm) { offlineOpen = false }; return }
    if (binOpen) { RecycleBinScreen(vm) { binOpen = false }; return }
    if (dest == null) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item { ScreenTitle(tr("Browse")) }
            if (dests.isNotEmpty()) item { Box(Modifier.padding(horizontal = 20.dp)) {
                OutlinedTextField(globalQuery, { globalQuery = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), placeholder = { Text(tr("Search all servers")) },
                    leadingIcon = { Icon(Icons.Filled.Search, null) },
                    trailingIcon = { if (globalQuery.isNotEmpty()) IconButton({ globalQuery = "" }) { Icon(Icons.Filled.Close, tr("Clear")) } })
            } }
            if (globalQuery.trim().length < 2 && recents.isNotEmpty() && dests.isNotEmpty()) {
                item { Box(Modifier.padding(horizontal = 20.dp)) { SectionLabel(tr("Recent searches")) } }
                items(recents, key = { "r$it" }) { r -> Text("   $r", Modifier.fillMaxWidth().clickable { globalQuery = r }.padding(horizontal = 20.dp, vertical = 12.dp)) }
            }
            if (globalQuery.trim().length >= 2) {
                item { Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("all" to "All", "folders" to "Folders", "images" to "Images", "videos" to "Videos", "docs" to "Documents").forEach { (k, l) -> FilterChip(typeFilter == k, { typeFilter = k }, { Text(tr(l)) }) }
                } }
                if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) }
                if (failed > 0) item { Text(trf("%1\$d server(s) couldn't be searched", failed), Modifier.padding(horizontal = 20.dp), color = danger(), style = MaterialTheme.typography.bodySmall) }
                val docExt = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "odt", "ods", "csv", "md", "rtf")
                val filtered = hits.filter { h -> when (typeFilter) {
                    "folders" -> h.entry.isDir
                    "images" -> !h.entry.isDir && Thumbs.kind(h.entry.name) == "image"
                    "videos" -> !h.entry.isDir && Thumbs.kind(h.entry.name) == "video"
                    "docs" -> !h.entry.isDir && Names.ext(h.entry.name) in docExt
                    else -> true } }
                if (!busy && filtered.isEmpty()) item { EmptyState("🔎", tr("No matches"), hint = tr("Nothing here matches your search")) }
                else if (filtered.isNotEmpty()) item { Text(trf("%1\$d results", filtered.size), Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                items(filtered, key = { "s${it.dest.id}:${it.entry.path}" }) { h ->
                    Row(Modifier.fillMaxWidth().clickable {
                        saveRecent(globalQuery); dest = h.dest; path = if (h.entry.isDir) h.entry.path else h.entry.path.substringBeforeLast('/', ""); globalQuery = ""
                    }.padding(horizontal = 20.dp, vertical = 8.dp).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(if (h.entry.isDir) Icons.Filled.Folder else Icons.Filled.InsertDriveFile, null, tint = if (h.entry.isDir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        Column(Modifier.weight(1f)) {
                            Text(h.entry.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${h.dest.nickname} › ${h.entry.path.substringBeforeLast('/', "").ifEmpty { "/" }}" + if (h.entry.isDir) "" else " · ${fmtBytes(h.entry.size)}",
                                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            } else {
            item { Box(Modifier.padding(horizontal = 20.dp)) { Card28(onClick = { binOpen = true }) {
                Text("🗑 " + tr("Recycle bin"), style = MaterialTheme.typography.titleSmall)
                Text(tr("Items in the recycle bin are permanently removed after 30 days."), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) } } }
            if (offlineItems.isNotEmpty()) item { Box(Modifier.padding(horizontal = 20.dp)) { Card28(onClick = { offlineOpen = true }) {
                Text("📥 " + tr("Available offline"), style = MaterialTheme.typography.titleSmall)
                Text(if (offlineItems.size == 1) tr("1 item saved on this phone") else trf("%1\$d items saved on this phone", offlineItems.size), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) } } }
            if (dests.isEmpty()) item { EmptyState("🔎", tr("Let's find your NAS or PC"), tr("Add a server")) { openSettings() } }
            items(dests, key = { "d${it.id}" }) { d ->
                Box(Modifier.padding(horizontal = 20.dp)) {
                    Card28(onClick = { dest = d; path = "" }) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            DestChip(d)
                            Column(Modifier.weight(1f)) { Text("${d.host}/${d.share}", style = MaterialTheme.typography.bodyMedium) }
                            StatusDot(online[d.id])
                            Text(when (online[d.id]) { true -> tr("Online"); false -> tr("Offline"); else -> "…" }, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            if (favs.isNotEmpty()) {
                item { Box(Modifier.padding(horizontal = 20.dp)) { SectionLabel(tr("Favourites")) } }
                items(favs, key = { "f${it.id}" }) { f ->
                    val d = dests.firstOrNull { it.id == f.destinationId } ?: return@items
                    Text("★ ${d.nickname} › ${f.path.ifEmpty { "/" }}", Modifier.fillMaxWidth().clickable { dest = d; path = f.path }.padding(horizontal = 20.dp, vertical = 12.dp))
                }
            }
            }
        }
        return
    }
    val d = dest!!
    val shown = entries.filter { query.isBlank() || it.name.contains(query, true) }
        .sortedWith(compareByDescending<RemoteEntry> { it.isDir }.thenComparator { a, b ->
            val cmp = when (sort) { "date" -> a.modified.compareTo(b.modified); "size" -> a.size.compareTo(b.size); else -> a.name.compareTo(b.name, true) }
            if (desc) -cmp else cmp
        })
    val isFav = favs.any { it.destinationId == d.id && it.path == path }

    // Faithful Compose port of afollestad/drag-select-recyclerview's DragSelectTouchListener
    // (the Google Photos / Android Files gesture): long-press activates at an index, dragging
    // selects initial..current with shrink-back, and 56dp top/bottom hotspots auto-scroll with
    // velocity proportional to penetration depth. All gesture state lives in a stable object so
    // the long-lived pointerInput lambda never reads stale composition locals.
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    val shownState = rememberUpdatedState(shown)
    val hotspotPx = with(LocalDensity.current) { 56.dp.toPx() }
    val drag = remember { DragSelect() }
    var autoScrollVelocity by remember { mutableIntStateOf(0) }
    var lastDragY by remember { mutableFloatStateOf(0f) }
    val touchSlop = LocalViewConfiguration.current.touchSlop
    fun boundsList() = listState.layoutInfo.visibleItemsInfo.map { Triple(it.index, it.offset, it.offset + it.size) }
    fun boundsGrid() = gridState.layoutInfo.visibleItemsInfo.map { Triple(it.index, it.offset.y, it.offset.y + it.size.height) }
    fun indexAt(y: Float, bounds: List<Triple<Int, Int, Int>>): Int {
        if (bounds.isEmpty()) return -1
        val hit = bounds.firstOrNull { y >= it.second && y < it.third }
        return when {
            hit != null -> hit.first
            y < bounds.first().second -> bounds.first().first
            else -> bounds.last().first
        }
    }
    /** DragSelectTouchListener.selectRange(): select from..to, unselect anything reached earlier outside that range. */
    fun selectRange(to: Int) {
        val list = shownState.value
        if (list.isEmpty()) return
        val from = drag.initialSelection
        val t = to.coerceIn(0, list.lastIndex)
        val min = drag.minReached.coerceIn(0, list.lastIndex)
        val max = drag.maxReached.coerceIn(0, list.lastIndex)
        val out = selected.toMutableSet()
        fun mark(i: Int, on: Boolean) {
            val p = list.getOrNull(i)?.path ?: return
            if (on) out += p else out -= p
        }
        if (t == from) {
            for (i in min..max) if (i != from) mark(i, false)
        } else if (t < from) {
            for (i in t..from) mark(i, true)
            if (min in 0 until t) for (i in min until t) if (i != from) mark(i, false)
            if (max >= from) for (i in from + 1..max) mark(i, false)
        } else {
            for (i in from..t) mark(i, true)
            if (max > t) for (i in t + 1..max) if (i != from) mark(i, false)
            if (min >= 0) for (i in min until from) mark(i, false)
        }
        selected = drag.base + out
    }
    fun updateRangeAt(y: Float, bounds: List<Triple<Int, Int, Int>>) {
        val item = indexAt(y, bounds)
        if (item >= 0 && item != drag.lastDraggedIndex) {
            drag.lastDraggedIndex = item
            if (drag.minReached == -1) { drag.minReached = item; drag.maxReached = item }
            if (item > drag.maxReached) drag.maxReached = item
            if (item < drag.minReached) drag.minReached = item
            selectRange(item)
            if (drag.initialSelection == item) { drag.minReached = item; drag.maxReached = item }
        }
    }
    fun activateDrag(index: Int) {
        drag.active = true
        drag.initialSelection = index
        drag.lastDraggedIndex = index
        drag.minReached = -1
        drag.maxReached = -1
        drag.base = if (selected.isEmpty()) emptySet() else selected
        shownState.value.getOrNull(index)?.path?.let { selected = drag.base + it }
    }
    fun stopDrag() {
        drag.active = false
        drag.minReached = -1; drag.maxReached = -1
        autoScrollVelocity = 0
    }
    // One auto-scroll runnable at 25 ms, matching DragSelectTouchListener's Handler cadence.
    LaunchedEffect(autoScrollVelocity) {
        if (autoScrollVelocity == 0) return@LaunchedEffect
        while (true) {
            if (grid) gridState.scrollBy(autoScrollVelocity.toFloat()) else listState.scrollBy(autoScrollVelocity.toFloat())
            updateRangeAt(lastDragY, if (grid) boundsGrid() else boundsList())
            delay(25)
        }
    }
    fun Modifier.dragSelectArea(
        state: Any, bounds: () -> List<Triple<Int, Int, Int>>,
    ): Modifier = pointerInput(state, touchSlop) {
        var pid = -1L; var down = Offset.Zero; var moved = false
        awaitPointerEventScope {
            while (true) {
                val ev = awaitPointerEvent(PointerEventPass.Initial)
                val ch = (if (pid >= 0) ev.changes.firstOrNull { it.id.value == pid } else null)
                    ?: ev.changes.firstOrNull { it.pressed } ?: continue
                when (ev.type) {
                    PointerEventType.Press -> { pid = ch.id.value; down = ch.position; moved = false }
                    PointerEventType.Move -> {
                        if (ch.id.value != pid) continue
                        if (!moved && (ch.position - down).getDistance() > touchSlop) moved = true
                        if (drag.active && moved) {
                            val y = ch.position.y
                            lastDragY = y
                            val topEnd = hotspotPx
                            val bottomStart = size.height - hotspotPx
                            autoScrollVelocity = when {
                                y in 0f..topEnd -> -((topEnd - y) / 2f).toInt().coerceAtLeast(2)
                                y in bottomStart..size.height.toFloat() -> ((y - bottomStart) / 2f).toInt().coerceAtLeast(2)
                                else -> 0
                            }
                            updateRangeAt(y, bounds())
                        }
                    }
                    PointerEventType.Release -> if (ch.id.value == pid) { stopDrag(); pid = -1 }
                    else -> {}
                }
            }
        }
    }
    /** Soft-delete into a hidden folder on the server with 5 s undo, always (any selection size).
     * All phases use 8-way concurrency + per-item retries so 300+ files finish quickly. */
    suspend fun deleteSelected() {
        val pick = selected.map { p ->
            entries.firstOrNull { it.path == p } ?: RemoteEntry(p.substringAfterLast('/'), p, false, 0, 0)
        }
        val stamp = System.currentTimeMillis().toString()
        val trash = "${com.tonybenoy.smbdrop.smb.TRASH}/$stamp"
        val gate = Semaphore(8)
        val moved = java.util.Collections.synchronizedList(mutableListOf<RemoteEntry>())
        val failed = java.util.Collections.synchronizedList(mutableListOf<String>())
        runCatching { vm.app.pool.use(d) { it.mkdirs(trash); it.writeText("$trash/${com.tonybenoy.smbdrop.smb.TRASH_ORIGIN}", path) } }
        coroutineScope {
            pick.map { e -> launch(Dispatchers.IO) {
                gate.withPermit {
                    val tp = "$trash/${e.name}"
                    var ok = false
                    repeat(8) {
                        if (ok) return@repeat
                        ok = runCatching { vm.app.pool.use(d) { it.rename(e.path, tp, e.isDir) } }.isSuccess
                        if (!ok) { vm.app.pool.drop(d.id); delay(minOf(200L * (1 shl it), 5000L)) }
                    }
                    if (ok) moved += e else failed += e.name
                }
            } }.joinAll()
        }
        // Keep the old list until the 5 s undo window ends (or undo finishes), then reload once.
        val msg = (if (moved.size == 1) trf("Deleted %1\$s", moved[0].name)
        else trf("Deleted %1\$d items", moved.size)) +
            (if (failed.isNotEmpty()) " · " + trf("%1\$d failed", failed.size) else "")
        val r = withTimeoutOrNull(5000) {
            snack.showSnackbar(msg, if (moved.isEmpty()) null else tr("Undo"), duration = SnackbarDuration.Indefinite)
        }
        val undoFailed = java.util.Collections.synchronizedList(mutableListOf<String>())
        withContext(Dispatchers.IO) {
            if (r == SnackbarResult.ActionPerformed) {
                coroutineScope {
                    moved.map { e -> launch(Dispatchers.IO) {
                        gate.withPermit {
                            var ok = false
                            repeat(8) {
                                if (ok) return@repeat
                                ok = runCatching { vm.app.pool.use(d) { it.rename("$trash/${e.name}", e.path, e.isDir) } }.isSuccess
                                if (!ok) { vm.app.pool.drop(d.id); delay(minOf(200L * (1 shl it), 5000L)) }
                            }
                            if (!ok) undoFailed += e.name
                        }
                    } }.joinAll()
                }
            }
            // Never destroy the trash folder while any file failed to restore.
            if (undoFailed.isEmpty()) {
                if (r != SnackbarResult.ActionPerformed) coroutineScope {
                    moved.map { e -> launch(Dispatchers.IO) {
                        gate.withPermit {
                            repeat(3) {
                                if (runCatching { vm.app.pool.use(d) { it.delete("$trash/${e.name}", e.isDir) } }.isSuccess) return@repeat
                                vm.app.pool.drop(d.id); delay(300L * (it + 1))
                            }
                        }
                    } }.joinAll()
                }
                runCatching { vm.app.pool.use(d) { it.delete(trash, false) } }
            }
        }
        if (undoFailed.isNotEmpty()) snack.showSnackbar(tr("Some files could not be restored and were kept in the trash"))
        reload++
    }

    suspend fun offerUndo(msg: String, moved: List<Triple<String, String, Boolean>>) {
        val r = withTimeoutOrNull(6000) { snack.showSnackbar(msg, tr("Undo"), duration = SnackbarDuration.Indefinite) }
        if (r == SnackbarResult.ActionPerformed) {
            withContext(Dispatchers.IO) { runCatching { vm.app.pool.use(d) { c -> moved.reversed().forEach { (from, to, dir) -> c.rename(to, from, dir) } } } }
            reload++
        }
    }
    fun startDownload() {
        val picked = selected.mapNotNull { p -> entries.firstOrNull { it.path == p } }; selected = emptySet()
        scope.launch {
            val files = withContext(Dispatchers.IO) {
                val out = mutableListOf<Pair<String, RemoteEntry>>()
                runCatching { vm.app.pool.use(d) { c ->
                    for (top in picked) {
                        if (!top.isDir) { out += top.name to top; continue }
                        val q = ArrayDeque(listOf(top.path))
                        while (q.isNotEmpty() && out.size < 2000) c.list(q.removeFirst()).forEach { if (it.isDir) q.add(it.path) else out += "${top.name} - ${it.name}" to it }
                    }
                } }
                out
            }
            files.forEach { (label, e) -> Enqueue.download(ctx, d.id, e.path, label, e.size) }
            snack.showSnackbar(if (files.isEmpty()) tr("Nothing to download") else trf("Downloading %1\$d file(s)", files.size))
        }
    }
    fun doMove(folder: String) {
        val picked = selected.mapNotNull { p -> entries.firstOrNull { it.path == p } }; selected = emptySet()
        val target = Names.sanitizePath(folder)
        val bad = picked.filter { it.isDir && (target == it.path || target.startsWith(it.path + "/")) }
        val movable = picked - bad.toSet()
        scope.launch {
            val moved = withContext(Dispatchers.IO) {
                try { vm.app.pool.use(d) { c ->
                    if (target.isNotEmpty()) c.mkdirs(target)
                    movable.mapNotNull { e -> val to = listOf(target, e.name).filter { it.isNotEmpty() }.joinToString("/"); if (to == e.path) null else { c.rename(e.path, to, e.isDir); Triple(e.path, to, e.isDir) } }
                } } catch (ex: Exception) { error = tr(ex.toSmbError().userMessage); emptyList() }
            }
            reload++
            if (bad.isNotEmpty()) snack.showSnackbar(tr("Can't move a folder into itself"))
            if (moved.isNotEmpty()) offerUndo(trf("Moved %1\$d item(s)", moved.size), moved)
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            // glass top bar with breadcrumb
            Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).statusBarsPadding().padding(horizontal = 8.dp, vertical = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ if (path.isNotEmpty()) path = path.substringBeforeLast('/', "") else dest = null }) { Icon(Icons.Filled.ArrowBack, tr("Back")) }
                    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        Text(d.nickname, Modifier.clickable { path = "" }.padding(4.dp), fontWeight = FontWeight.SemiBold)
                        var acc = ""
                        path.split('/').filter { it.isNotEmpty() }.forEach { seg ->
                            acc = if (acc.isEmpty()) seg else "$acc/$seg"; val target = acc
                            Text(" › "); Text(seg, Modifier.clickable { path = target }.padding(4.dp))
                        }
                    }
                    IconButton({ searching = !searching; if (!searching) query = "" }) { Icon(Icons.Filled.Search, tr("Search")) }
                    IconButton({ vm.toggleFav(d.id, path) }) { Icon(Icons.Filled.Star, tr("Favourite"), tint = if (isFav) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline) }
                    Box {
                        IconButton({ menu = true }) { Icon(Icons.Filled.MoreVert, tr("More")) }
                        DropdownMenu(menu, { menu = false }) {
                            listOf("name", "date", "size").forEach { k -> DropdownMenuItem({ Text((if (sort == k) "✓  " else "     ") + tr(k.replaceFirstChar { it.uppercase() })) }, { sort = k; desc = k != "name"; menu = false }) }
                            DropdownMenuItem({ Text("     " + tr(if (desc) "Descending ↓" else "Ascending ↑")) }, { desc = !desc; menu = false })
                            HorizontalDivider()
                            DropdownMenuItem({ Text(if (grid) tr("List") else tr("Grid")) }, { grid = !grid; menu = false })
                            DropdownMenuItem({ Text(tr("New folder")) }, { text = ""; dialog = "mkdir"; menu = false })
                        }
                    }
                }
                if (searching) OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text(tr("Search this folder")) }, modifier = Modifier.fillMaxWidth())
                if (selected.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ selected = emptySet() }) { Icon(Icons.Filled.Close, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text(tr("Cancel selection")) }
                    Text(trf("%1\$d selected", selected.size), Modifier.weight(1f), fontWeight = FontWeight.Medium)
                    TextButton({ selected = shown.map { it.path }.toSet() }) { Text(tr("Select all")) }
                }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (openCount > 0) Text(trf("%1\$d transferring · View queue", openCount), Modifier.fillMaxWidth().clickable { openQueue() }.padding(horizontal = 20.dp, vertical = 10.dp),
                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            error?.let { Box(Modifier.padding(16.dp)) { StatusCard(tr("Couldn't open folder"), it, danger(), tr("Retry")) { reload++ } } }
            if (!loading && error == null && shown.isEmpty()) {
                if (query.isNotBlank() && entries.isNotEmpty()) EmptyState("🔎", tr("No matches"), hint = tr("Nothing here matches your search"))
                else EmptyState("📂", tr("This folder is empty"), tr("Upload here")) { picker.launch("*/*") }
            }

            fun click(e: RemoteEntry) {
                if (selected.isNotEmpty()) { selected = if (e.path in selected) selected - e.path else selected + e.path; return }
                if (e.isDir) { path = e.path; query = ""; searching = false } else {
                    val ext = Names.ext(e.name)
                    val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
                    val isVideo = mime.startsWith("video/") || ext in setOf("mp4", "mkv", "mov", "avi", "webm", "m4v", "3gp", "ts")
                    // Videos open immediately via the streaming/seekable DocumentsProvider URI so the player
                    // appears at once and fetches from the server while watching (no full pre-download).
                    if (isVideo) {
                        val streamUri = docUri(d, e.path)
                        val view = Intent(Intent.ACTION_VIEW).setDataAndType(streamUri, mime)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        view.clipData = android.content.ClipData.newRawUri("", streamUri)
                        try { ctx.startActivity(view) } catch (ex: Exception) { scope.launch { snack.showSnackbar(tr("No app can open this file")) } }
                        return
                    }
                    scope.launch {
                        // Some gallery apps can't open a document-provider URI; small non-video files are
                        // cached and shared via FileProvider, big ones stream through the provider.
                        val cached = try {
                            if (e.size in 0..(100L shl 20)) withContext(Dispatchers.IO) {
                                val f = java.io.File(ctx.cacheDir, "open/${d.id}/${e.name}").also { it.parentFile?.mkdirs() }
                                if (!f.exists() || f.length() != e.size) vm.app.pool.use(d) { c -> c.openRead(e.path).use { r -> f.outputStream().use { o -> val buf = ByteArray(1 shl 20); var pos = 0L; while (pos < e.size) { val n = r.read(buf, pos, 0, minOf(buf.size.toLong(), e.size - pos).toInt()); if (n <= 0) break; o.write(buf, 0, n); pos += n } } } }
                                androidx.core.content.FileProvider.getUriForFile(ctx, "com.tonybenoy.smbdrop.files", f)
                            } else docUri(d, e.path)
                        } catch (ex: Exception) { snack.showSnackbar(tr(ex.toSmbError().userMessage)); return@launch }
                        // Plain VIEW: the user's default app wins; Android shows its own picker only when none is set.
                        val view = Intent(Intent.ACTION_VIEW).setDataAndType(cached, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        view.clipData = android.content.ClipData.newRawUri("", cached)
                        try { ctx.startActivity(view) } catch (ex: Exception) { snack.showSnackbar(tr("No app can open this file")) }
                    }
                }
            }
            if (grid) LazyVerticalGrid(GridCells.Adaptive(110.dp), state = gridState,
                modifier = Modifier.fillMaxSize().dragSelectArea(gridState,
                    bounds = { gridState.layoutInfo.visibleItemsInfo.map { Triple(it.index, it.offset.y, it.offset.y + it.size.height) } }),
                contentPadding = PaddingValues(12.dp, 8.dp, 12.dp, 96.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), userScrollEnabled = !drag.active) {
                gridItemsIndexed(shown, key = { _, it -> it.path }) { idx, e ->
                    val sel = e.path in selected
                    Column(Modifier.clip(Shapes28).background(if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer)
                        .combinedClickable(enabled = !drag.active, onClick = { click(e) }, onLongClick = { activateDrag(idx) }).padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.size(90.dp).clip(RoundedCornerShapeSmall), contentAlignment = Alignment.Center) {
                            FileThumb(vm, d, e, 90)
                            if (selected.isNotEmpty()) Icon(
                                if (sel) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked, null,
                                Modifier.align(Alignment.TopStart).padding(4.dp).size(22.dp),
                                tint = if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                            )
                        }
                        Text(e.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
                    }
                }
            } else LazyColumn(state = listState,
                modifier = Modifier.fillMaxSize().dragSelectArea(listState,
                    bounds = { listState.layoutInfo.visibleItemsInfo.map { Triple(it.index, it.offset, it.offset + it.size) } }),
                contentPadding = PaddingValues(bottom = 96.dp), userScrollEnabled = !drag.active) {
                itemsIndexed(shown, key = { _, it -> it.path }) { idx, e ->
                    val sel = e.path in selected
                    Row(Modifier.fillMaxWidth().background(if (sel) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                        .combinedClickable(enabled = !drag.active, onClick = { click(e) }, onLongClick = { activateDrag(idx) })
                        .padding(horizontal = 16.dp, vertical = 8.dp).heightIn(min = 56.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (selected.isNotEmpty()) Icon(
                            if (sel) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked, null,
                            Modifier.size(22.dp),
                            tint = if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                        )
                        Box(Modifier.size(44.dp).clip(RoundedCornerShapeSmall), contentAlignment = Alignment.Center) { FileThumb(vm, d, e, 44) }
                        Column(Modifier.weight(1f)) {
                            Text(e.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(if (e.isDir) tr("Folder") else "${fmtBytes(e.size)} · ${java.text.DateFormat.getDateInstance().format(java.util.Date(e.modified))}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).padding(bottom = 84.dp))
        if (selected.isEmpty()) ExtendedFloatingActionButton({ picker.launch("*/*") }, Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 16.dp)) {
            Icon(Icons.Filled.Add, null); Spacer(Modifier.width(6.dp)); Text(tr("Upload"))
        } else Surface(Modifier.align(Alignment.BottomCenter).padding(horizontal = 12.dp).padding(bottom = 12.dp).fillMaxWidth(), shape = Shapes28, color = MaterialTheme.colorScheme.surfaceContainerHigh, tonalElevation = 6.dp, shadowElevation = 6.dp) {
            Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                TextButton({ startDownload() }) { Text(tr("Download")) }
                IconButton({
                    val uris = selected.mapNotNull { p -> entries.firstOrNull { it.path == p && !it.isDir }?.let { docUri(d, it.path) } }
                    if (uris.isNotEmpty()) ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
                        .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
                }) { Icon(Icons.Filled.Share, tr("Share")) }
                IconButton({ dialog = "delete" }) { Icon(Icons.Filled.Delete, tr("Delete"), tint = danger()) }
                Box {
                    IconButton({ moreMenu = true }) { Icon(Icons.Filled.MoreVert, tr("More")) }
                    DropdownMenu(moreMenu, { moreMenu = false }) {
                        if (selected.size == 1) DropdownMenuItem({ Text(tr("Details")) }, { moreMenu = false; infoEntry = entries.firstOrNull { it.path == selected.first() } })
                        if (selected.size == 1) DropdownMenuItem({ Text(tr("Rename")) }, { moreMenu = false; text = entries.first { it.path == selected.first() }.name; dialog = "rename" })
                        DropdownMenuItem({ Text(tr("Move")) }, { moreMenu = false; movePick = true })
                        DropdownMenuItem({ Text(tr("Copy to…")) }, { moreMenu = false; copyStep = "dest" })
                        DropdownMenuItem({ Text(tr("Keep offline")) }, { moreMenu = false
                            val picked = selected.mapNotNull { p -> entries.firstOrNull { it.path == p } }
                            selected = emptySet()
                            scope.launch {
                                picked.forEach { e -> if (vm.app.db.offline().find(d.id, e.path) == null) vm.app.db.offline().insert(com.tonybenoy.smbdrop.data.OfflineItem(destinationId = d.id, path = e.path, isDir = e.isDir, name = e.name)) }
                                com.tonybenoy.smbdrop.transfer.OfflineWorker.syncNow(ctx)
                                snack.showSnackbar(trf("Keeping %1\$d item(s) offline", picked.size))
                            }
                        })
                    }
                }
            }
        }
    }

    if (movePick) FolderPickerSheet(d, path, { folder -> movePick = false; doMove(folder) }, { movePick = false })
    if (copyStep == "dest") GlassSheet({ copyStep = null }) {
        Text(tr("Copy to which server?"), style = MaterialTheme.typography.titleLarge)
        dests.forEach { x -> DestChip(x, Modifier.fillMaxWidth().padding(vertical = 4.dp)) { copyDest = x; copyStep = "folder" } }
    }
    if (copyStep == "folder") copyDest?.let { target ->
        FolderPickerSheet(target, "", { folder ->
            val picked = selected.mapNotNull { p -> entries.firstOrNull { it.path == p } }
            copyStep = null; selected = emptySet()
            scope.launch { Enqueue.copy(ctx, d, picked, target.id, folder, trf("Copy to %1\$s", target.nickname)) }
        }, { copyStep = null })
    }
    dialog?.let { which ->
        AlertDialog(onDismissRequest = { dialog = null },
            title = { Text(when (which) { "mkdir" -> tr("New folder"); "rename" -> tr("Rename"); else -> trf("Delete %1\$d item(s)?", selected.size) }) },
            text = { if (which == "delete") Text(tr("They are removed from the server. You can undo for 5 seconds.")) else OutlinedTextField(text, { text = it }, singleLine = true, label = { Text(tr("Name")) }) },
            confirmButton = {
                TextButton(enabled = which == "delete" || text.isNotBlank(), onClick = {
                    val what = which; dialog = null
                    scope.launch(Dispatchers.IO) {
                        if (what == "delete") {
                            deleteSelected()
                        } else {
                            var renamed: Triple<String, String, Boolean>? = null
                            try {
                                vm.app.pool.use(d) { c ->
                                    when (what) {
                                        "mkdir" -> c.mkdirs(listOf(path, Names.sanitize(text)).filter { it.isNotEmpty() }.joinToString("/"))
                                        "rename" -> entries.firstOrNull { it.path == selected.first() }?.let { e -> val np = listOf(path, Names.sanitize(text)).filter { it.isNotEmpty() }.joinToString("/"); c.rename(e.path, np, e.isDir); renamed = Triple(e.path, np, e.isDir) }
                                    }
                                }
                            } catch (e: Exception) { error = tr(e.toSmbError().userMessage) }
                            renamed?.let { r -> launch { offerUndo(tr("Renamed"), listOf(r)) } }
                        }
                        selected = emptySet(); reload++
                    }
                }) { Text(if (which == "delete") tr("Delete") else tr("OK"), color = if (which == "delete") danger() else MaterialTheme.colorScheme.primary) }
            },
            dismissButton = { TextButton({ dialog = null }) { Text(tr("Cancel")) } })
    }
    infoEntry?.let { e ->
        AlertDialog(onDismissRequest = { infoEntry = null },
            title = { Text(tr("Details")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    @Composable fun Row(label: String, value: String) {
                        Column {
                            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(value, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    Row(tr("Name"), e.name)
                    Row(tr("Folder"), e.path.substringBeforeLast('/', "").ifEmpty { "/" })
                    Row(tr("Size"), if (e.isDir) tr("Folder") else fmtBytes(e.size))
                    Row(tr("Date"), java.text.DateFormat.getDateTimeInstance().format(java.util.Date(e.modified)))
                    Row(tr("Servers"), "${d.nickname} (${d.host}/${d.share})")
                    if (!e.isDir) Row(tr("File type"), Names.ext(e.name).uppercase())
                }
            },
            confirmButton = { TextButton({ infoEntry = null }) { Text(tr("Close")) } })
    }
}

/** Mutable state for the long-press drag-select gesture (mirrors DragSelectTouchListener). */
private class DragSelect {
    var active = false
    var initialSelection = -1
    var lastDraggedIndex = -1
    var minReached = -1
    var maxReached = -1
    var base = emptySet<String>()
}

private val RoundedCornerShapeSmall = androidx.compose.foundation.shape.RoundedCornerShape(12.dp)

private val thumbMem = object : android.util.LruCache<String, androidx.compose.ui.graphics.ImageBitmap>(80) {}

@Composable
private fun FileThumb(vm: AppVm, d: Destination, e: RemoteEntry, px: Int) {
    val ctx = LocalContext.current
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    if (e.isDir) { Icon(Icons.Filled.Folder, null, Modifier.size((px * 0.7f).dp), tint = MaterialTheme.colorScheme.primary); return }
    val kind = Thumbs.kind(e.name)
    if (kind == null) { Icon(Icons.Filled.InsertDriveFile, null, Modifier.size((px * 0.6f).dp), tint = tint); return }
    var bmp by remember(e.path) { mutableStateOf(thumbMem.get(e.path)) }
    LaunchedEffect(e.path) {
        if (bmp != null) return@LaunchedEffect
        // Permit is taken inside the coroutine, so rows scrolled past before their turn are cancelled without ever loading.
        bmp = Thumbs.gate.withPermit {
            withContext(Dispatchers.IO) {
                try {
                    Thumbs.get(ctx, vm.app, d, e.path, 256)?.let { f ->
                        val o = BitmapFactory.Options().apply { inPreferredConfig = android.graphics.Bitmap.Config.RGB_565 }
                        BitmapFactory.decodeFile(f.path, o)?.asImageBitmap()
                    }
                } catch (t: OutOfMemoryError) { thumbMem.evictAll(); null }
            }
        }?.also { thumbMem.put(e.path, it) }
    }
    val b = bmp
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (b != null) Image(b, e.name, Modifier.fillMaxSize(), contentScale = if (kind == "pdf") ContentScale.Fit else ContentScale.Crop)
        else Icon(when (kind) { "video" -> Icons.Filled.Videocam; "pdf" -> Icons.Filled.PictureAsPdf; else -> Icons.Filled.Image }, null, Modifier.size((px * 0.6f).dp), tint = tint)
        if (kind == "video") Text("▶", Modifier.align(Alignment.BottomStart).padding(3.dp).background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.55f), androidx.compose.foundation.shape.RoundedCornerShape(6.dp)).padding(horizontal = 4.dp),
            color = androidx.compose.ui.graphics.Color.White, fontSize = (px / 5).coerceAtLeast(9).sp)
    }
}
