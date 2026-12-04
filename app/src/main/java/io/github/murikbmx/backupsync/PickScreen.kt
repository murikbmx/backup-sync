package io.github.murikbmx.backupsync

import android.content.Context
import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.os.Environment
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** The sections of the picker: two are folders to walk, two are lists of the whole phone from its media index */
private enum class Section(val label: Int) {
    DOWNLOADS(R.string.pick_downloads), MEDIA(R.string.pick_media), DOCS(R.string.pick_docs), ALL(R.string.pick_all);

    /** The folder a walking section starts in; null for the lists */
    val root: File?
        get() = when (this) {
            DOWNLOADS -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            ALL -> Environment.getExternalStorageDirectory()
            else -> null
        }
}

private class Item(val file: File, val folder: Boolean, val size: Long, val modified: Long, val count: Int = 0) {
    val path: String get() = file.path
}

private val IMAGE = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp", "dng")
private val VIDEO = setOf("mp4", "mkv", "webm", "3gp", "mov", "avi", "m4v")
private fun File.isImage() = extension.lowercase() in IMAGE
private fun File.isVideo() = extension.lowercase() in VIDEO

/** Files the picker never offers: the backup folder itself (it would copy into itself) and hidden ones */
private fun offered(f: File): Boolean {
    if (f.name.startsWith(".")) return false
    val backup = Sync.dir.absolutePath
    return f.absolutePath != backup && !f.absolutePath.startsWith("$backup/")
}

/**
 * Our own file picker for the "+" of the Cloud screen: a tap marks a file, the marks stay while moving between the
 * sections, and the bar at the bottom adds them all. "Other apps…" opens the system picker (Drive and the like).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PickScreen(target: String, onClose: () -> Unit, onOther: () -> Unit, onAdd: (List<File>) -> Unit) {
    val context = LocalContext.current
    var section by remember { mutableStateOf(Section.DOWNLOADS) }
    var dir by remember { mutableStateOf(Section.DOWNLOADS.root) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    // path → size, in the order marked
    val selected = remember { mutableStateMapOf<String, Long>() }

    fun open(s: Section) {
        section = s; dir = s.root; searching = false; query = ""
    }

    val root = section.root
    val atRoot = root == null || dir == null || dir?.absolutePath == root.absolutePath
    BackHandler {
        when {
            searching -> { searching = false; query = "" }
            !atRoot -> dir = dir?.parentFile
            else -> onClose()
        }
    }

    val q = query.trim()
    val state by produceState<List<Item>?>(null, section, dir, q) {
        value = null
        if (q.isNotEmpty()) delay(300) // typing: one search for the last letters
        value = withContext(Dispatchers.IO) {
            runCatching {
                when {
                    section == Section.MEDIA -> mediaItems(context, q)
                    section == Section.DOCS -> docItems(context, q)
                    q.isNotEmpty() -> searchFolder(dir ?: root!!, q)
                    else -> folderItems(dir ?: root!!)
                }
            }.getOrDefault(emptyList())
        }
    }
    val list = state
    val files = list?.filter { !it.folder }.orEmpty()
    val allMarked = files.isNotEmpty() && files.all { it.path in selected }

    fun toggle(it: Item) {
        if (it.path in selected) selected.remove(it.path) else selected[it.path] = it.size
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        val sub = if (root != null && !atRoot) dir?.name else null
                        Text(sub ?: str(R.string.pick_title), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            str(R.string.pick_into, target), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { if (atRoot || searching) onClose() else dir = dir?.parentFile }) {
                        Icon(Icons.Outlined.Close, str(R.string.close))
                    }
                },
                actions = {
                    IconButton(onClick = { searching = !searching; query = "" }) { Icon(Icons.Outlined.Search, str(R.string.cloud_search)) }
                    if (files.isNotEmpty()) {
                        IconButton(onClick = {
                            if (allMarked) files.forEach { selected.remove(it.path) } else files.forEach { selected[it.path] = it.size }
                        }) { Icon(Icons.Outlined.SelectAll, str(R.string.pick_select_all)) }
                    }
                },
            )
        },
        bottomBar = {
            if (selected.isNotEmpty()) {
                Surface(tonalElevation = 3.dp, shadowElevation = 6.dp) {
                    Row(
                        Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            str(R.string.pick_selected, selected.size, cloudSizeText(selected.values.sum())),
                            Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
                        )
                        TextButton(onClick = { selected.clear() }) { Text(str(R.string.pick_clear)) }
                        Spacer(Modifier.size(8.dp))
                        Button(onClick = { onAdd(selected.keys.map { File(it) }) }) { Text(str(R.string.pick_add)) }
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Section.entries.forEach { s ->
                    FilterChip(selected = s == section, onClick = { open(s) }, label = { Text(str(s.label)) })
                }
                AssistChip(onClick = onOther, label = { Text(str(R.string.pick_other)) }, leadingIcon = { Icon(Icons.Outlined.Apps, null) })
            }
            if (searching) {
                OutlinedTextField(
                    query, { query = it }, singleLine = true,
                    placeholder = { Text(str(R.string.cloud_search)) },
                    leadingIcon = { Icon(Icons.Outlined.Search, null) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            when {
                list == null -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
                list.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(str(R.string.pick_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                section == Section.MEDIA -> LazyVerticalGrid(
                    GridCells.Adaptive(104.dp),
                    contentPadding = PaddingValues(4.dp),
                ) {
                    items(list, key = { it.path }) { MediaCell(it, it.path in selected) { toggle(it) } }
                }
                else -> LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
                    items(list, key = { it.path }) { item ->
                        val where = if (q.isNotEmpty() || section == Section.DOCS) item.file.parentFile?.name?.let { "$it · " } ?: "" else ""
                        if (item.folder) {
                            ListItem(
                                modifier = Modifier.clickable { dir = item.file; searching = false; query = "" },
                                leadingContent = { Icon(Icons.Outlined.Folder, null) },
                                headlineContent = { Text(item.file.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                supportingContent = { Text(where + str(R.string.pick_items, item.count)) },
                            )
                        } else {
                            val marked = item.path in selected
                            ListItem(
                                modifier = Modifier.clickable { toggle(item) },
                                leadingContent = { FileThumb(item.file, 40) },
                                headlineContent = { Text(item.file.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                supportingContent = { Text(where + cloudSizeText(item.size) + " · " + dateText(item.modified)) },
                                trailingContent = { Checkbox(marked, { toggle(item) }) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MediaCell(item: Item, marked: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier.padding(2.dp).aspectRatio(1f).clip(shape)
            .then(if (marked) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, shape) else Modifier)
            .clickable(onClick = onClick),
    ) {
        FileThumb(item.file, null)
        if (item.file.isVideo()) {
            Icon(Icons.Outlined.PlayCircle, null, tint = Color.White, modifier = Modifier.align(Alignment.BottomStart).padding(4.dp).size(20.dp))
        }
        if (marked) {
            Icon(
                Icons.Outlined.CheckCircle, null, tint = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(24.dp)
                    .background(MaterialTheme.colorScheme.primary, CircleShape),
            )
        }
    }
}

/** Small pictures of photos and videos, kept while the app runs */
private val thumbs = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap) = value.byteCount
}

/** A picture of a photo or video (a square cell when [dp] is null), an icon for other files */
@Composable
private fun FileThumb(file: File, dp: Int?) {
    val modifier = if (dp == null) Modifier.fillMaxSize() else Modifier.size(dp.dp).clip(RoundedCornerShape(6.dp))
    if (!file.isImage() && !file.isVideo()) {
        Icon(Icons.Outlined.Description, null, modifier = if (dp == null) Modifier.fillMaxSize().padding(24.dp) else Modifier)
        return
    }
    val key = file.path + ":" + file.lastModified()
    val bitmap by produceState<Bitmap?>(thumbs.get(key), key) {
        if (value != null) return@produceState
        value = withContext(Dispatchers.IO) {
            runCatching {
                val size = Size(256, 256)
                if (file.isVideo()) ThumbnailUtils.createVideoThumbnail(file, size, null) else ThumbnailUtils.createImageThumbnail(file, size, null)
            }.getOrNull()?.also { thumbs.put(key, it) }
        }
    }
    val b = bitmap
    if (b != null) {
        Image(b.asImageBitmap(), null, modifier, contentScale = ContentScale.Crop)
    } else {
        Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant))
    }
}

private fun dateText(ms: Long): String {
    val then = Calendar.getInstance().apply { timeInMillis = ms }
    val sameYear = then.get(Calendar.YEAR) == Calendar.getInstance().get(Calendar.YEAR)
    return SimpleDateFormat(if (sameYear) "d MMM, HH:mm" else "d MMM yyyy", Locale.getDefault()).format(Date(ms))
}

/** A folder: subfolders by name, then files, the newest first */
private fun folderItems(dir: File): List<Item> {
    val all = dir.listFiles()?.filter(::offered).orEmpty()
    val folders = all.filter { it.isDirectory }.sortedBy { it.name.lowercase() }
        .map { f -> Item(f, true, 0, f.lastModified(), f.list()?.count { !it.startsWith(".") } ?: 0) }
    val files = all.filter { it.isFile }.sortedByDescending { it.lastModified() }.map { Item(it, false, it.length(), it.lastModified()) }
    return folders + files
}

/** Files with [q] in the name anywhere under [dir] */
private fun searchFolder(dir: File, q: String): List<Item> =
    dir.walkTopDown().onEnter(::offered).filter { it.isFile && offered(it) && it.name.contains(q, ignoreCase = true) }
        .take(500).map { Item(it, false, it.length(), it.lastModified()) }.toList().sortedByDescending { it.modified }

/** Rows of the media index of the phone, the newest first (all-files access lets the paths be read as files) */
private fun query(context: Context, selection: String, args: Array<String>, q: String, limit: Int): List<Item> {
    val cols = arrayOf(MediaStore.Files.FileColumns.DATA, MediaStore.Files.FileColumns.SIZE, MediaStore.Files.FileColumns.DATE_MODIFIED)
    var sel = selection
    var a = args
    if (q.isNotEmpty()) {
        sel = "($sel) AND ${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?"
        a = args + "%$q%"
    }
    val out = ArrayList<Item>()
    context.contentResolver.query(
        MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), cols, sel, a,
        "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC",
    )?.use { c ->
        while (c.moveToNext() && out.size < limit) {
            val path = c.getString(0) ?: continue
            val f = File(path)
            if (!offered(f) || f.parentFile?.let(::offered) == false || !f.isFile) continue
            out += Item(f, false, c.getLong(1).takeIf { it > 0 } ?: f.length(), c.getLong(2) * 1000)
        }
    }
    return out.distinctBy { it.path } // a list needs each row once
}

private fun mediaItems(context: Context, q: String) = query(
    context, "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (?, ?)",
    arrayOf(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(), MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString()), q, 3000,
)

private fun docItems(context: Context, q: String) = query(
    context,
    "(${MediaStore.Files.FileColumns.MIME_TYPE} LIKE ? OR ${MediaStore.Files.FileColumns.MIME_TYPE} LIKE ?) AND " +
        "${MediaStore.Files.FileColumns.MIME_TYPE} != ?",
    arrayOf("application/%", "text/%", "application/vnd.android.package-archive"), q, 2000,
)
