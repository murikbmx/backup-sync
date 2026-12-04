package io.github.murikbmx.backupsync

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.murikbmx.backupsync.core.SyncEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The Cloud screen: what the storage holds, of all three systems, folder by folder. Tap a file for its window
 * (download, open, share, delete), a folder to go in; the ⋮ of a row renames or deletes it. New folders and
 * adding files of the phone too. Kept simple on purpose.
 */
class CloudActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)) {
                CloudScreen { finish() }
            }
        }
    }
}

/** A row of the screen: a folder ("Windows/Docs") or a file */
private class Entry(val path: String, val folder: Boolean) {
    val name: String get() = path.substringAfterLast('/')
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CloudScreen(onClose: () -> Unit) {
    var trashOpen by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    if (trashOpen) {
        TrashScreen { trashOpen = false }
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var index by remember { mutableStateOf<SyncEngine.CloudIndex?>(null) }
    var loading by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var reloads by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var folder by remember { mutableStateOf("") } // "" = the three systems
    var openFile by remember { mutableStateOf<String?>(null) }
    var openFolder by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<String?>(null) }
    var newFolder by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    // files of the phone not in the storage yet (just added, or waiting for Wi-Fi): shown at once, marked
    var pending by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }

    // again when the service has sent or got something, so an added file loses its mark by itself
    LaunchedEffect(reloads, SyncLog.changes.intValue) {
        loading = true
        withContext(Dispatchers.IO) {
            runCatching { Sync.index(context) }
                .onSuccess { idx ->
                    index = idx
                    pending = runCatching {
                        Sync.localFiles().filterKeys { it !in idx.files && !it.startsWith(".") }.mapValues { it.value.length() }
                    }.getOrDefault(emptyMap())
                }
                .onFailure { message = cloudErrorText(it); failed = true }
        }
        loading = false
    }
    fun reload() { reloads++ }

    /** Runs [block] off the screen, then shows its text (or the error) and reloads */
    fun act(block: () -> String?) {
        working = true
        message = null
        scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { block() } }
            working = false
            result.onSuccess { message = it; failed = false }.onFailure { message = cloudErrorText(it); failed = true }
            reload()
        }
    }

    fun up() { folder = folder.substringBeforeLast('/', "") }
    BackHandler(enabled = folder.isNotEmpty() || searching) { if (searching) { searching = false; query = "" } else up() }
    // the list follows the storage: again whenever the screen comes back (after opening a file, say)
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) { reload() }

    // files of the phone: copied into the open folder of BackupSync, they go up from there.
    // The "+" opens our own picker; its "Other apps…" the system one (Drive and the like).
    fun addAll(n: Int, copy: (index: Int, dir: File) -> Unit) {
        val target = folder
        act {
            val dir = File(Sync.dir, target).apply { mkdirs() }
            try {
                for (i in 0 until n) {
                    if (n > 1) SyncLog.setBusy(str(R.string.pick_copying, i + 1, n))
                    copy(i, dir)
                }
            } finally {
                SyncLog.setBusy(null)
            }
            str(R.string.cloud_added, n, if (target.isEmpty()) Sync.FOLDER else "${Sync.FOLDER}/$target")
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) addAll(uris.size) { i, dir -> copyInto(context, uris[i], dir) }
    }
    if (picking) {
        PickScreen(
            target = if (folder.isEmpty()) Sync.FOLDER else "${Sync.FOLDER}/$folder",
            onClose = { picking = false },
            onOther = { picking = false; pick.launch(arrayOf("*/*")) },
        ) { files ->
            picking = false
            addAll(files.size) { i, dir -> copyFileInto(files[i], dir) }
        }
        return
    }

    val idx = index
    val prefix = if (folder.isEmpty()) "" else "$folder/"
    val q = query.trim()
    val allFiles: Set<String> = idx?.files?.keys.orEmpty() + pending.keys
    val allFolders: Set<String> = idx?.folders.orEmpty() + pending.keys.flatMap { p ->
        generateSequence(p.substringBeforeLast('/', "")) { it.substringBeforeLast('/', "") }.takeWhile { it.isNotEmpty() }.toList()
    }
    val entries: List<Entry> = if (idx == null) emptyList() else if (searching && q.isNotEmpty()) {
        // names that have it, anywhere in the cloud
        allFiles.filter { it.substringAfterLast('/').contains(q, ignoreCase = true) }.sortedBy { it.lowercase() }.map { Entry(it, false) }
    } else {
        val subfolders = allFolders.filter { it.startsWith(prefix) && it != folder && '/' !in it.removePrefix(prefix) }
            .sortedBy { it.lowercase() }
        val files = allFiles.filter { it.startsWith(prefix) && '/' !in it.removePrefix(prefix) }.sortedBy { it.lowercase() }
        subfolders.map { Entry(it, true) } + files.map { Entry(it, false) }
    }
    val folderSet = idx?.folders.orEmpty()

    Scaffold(
        floatingActionButton = {
            if (Sync.hasFilesAccess()) FloatingActionButton(onClick = { if (!working) picking = true }) {
                Icon(Icons.Outlined.Add, str(R.string.cloud_add))
            }
        },
        topBar = {
                TopAppBar(
                    title = { Text(if (folder.isEmpty()) str(R.string.cloud_title) else folder.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = { if (folder.isEmpty()) onClose() else up() }) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, str(R.string.back))
                        }
                    },
                    actions = {
                        IconButton(onClick = { searching = !searching; query = "" }) { Icon(Icons.Outlined.Search, str(R.string.cloud_search)) }
                        IconButton(onClick = { newFolder = true }, enabled = !working) { Icon(Icons.Outlined.CreateNewFolder, str(R.string.cloud_new_folder)) }
                        IconButton(onClick = { trashOpen = true }) { Icon(Icons.Outlined.DeleteOutline, str(R.string.trash)) }
                    },
                )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (searching) {
                OutlinedTextField(
                    query, { query = it }, singleLine = true,
                    placeholder = { Text(str(R.string.cloud_search)) },
                    leadingIcon = { Icon(Icons.Outlined.Search, null) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            if (loading || working) LinearProgressIndicator(Modifier.fillMaxWidth())
            SyncLog.busy.value?.let { if (working) Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
            message?.let {
                Text(
                    it, style = MaterialTheme.typography.bodyMedium,
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
            if (idx != null && entries.isEmpty() && !loading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(str(R.string.cloud_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                return@Column
            }

            LazyColumn(contentPadding = PaddingValues(bottom = 96.dp)) {
                items(entries, key = { (if (it.folder) "d:" else "f:") + it.path }) { e ->
                    val local = !e.folder && File(Sync.dir, e.path).isFile
                    val sending = !e.folder && e.path in pending
                    var menu by remember { mutableStateOf(false) }
                    ListItem(
                        modifier = Modifier.clickable(enabled = !sending) { if (e.folder) folder = e.path else openFile = e.path },
                        leadingContent = {
                            if (e.folder) Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { FolderIcon() }
                            else FileIcon(e.name, if (local) File(Sync.dir, e.path) else null, cloudOnly = !local)
                        },
                        headlineContent = { Text(e.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = {
                            if (e.folder) {
                                Text(str(R.string.cloud_folder_files, allFiles.count { it.startsWith("${e.path}/") }))
                            } else if (sending) {
                                val where = if (searching && q.isNotEmpty()) e.path.substringBeforeLast('/') + " · " else ""
                                Text(
                                    where + cloudSizeText(pending[e.path] ?: -1) + " · " +
                                        str(if (SyncLog.waitingWifi.value) R.string.cloud_wifi else R.string.cloud_sending),
                                )
                            } else {
                                val f = idx?.files?.get(e.path)
                                val where = if (searching && q.isNotEmpty()) e.path.substringBeforeLast('/') + " · " else ""
                                Text(where + cloudSizeText(f?.size ?: -1) + " · " + str(if (local) R.string.cloud_on_phone else R.string.cloud_only))
                            }
                        },
                        trailingContent = {
                            // stopped: the copy goes from the phone and nothing stays in the cloud
                            if (sending) IconButton(onClick = {
                                val path = e.path
                                pending = pending - path
                                scope.launch(Dispatchers.IO) { Sync.cancelUpload(path) }
                            }) { Icon(Icons.Outlined.Close, str(R.string.upload_cancel)) }
                            if (!sending) run {
                                Box {
                                    IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, str(R.string.cloud_folder_actions)) }
                                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                        if (e.folder) {
                                            MenuItem(Icons.Outlined.CloudDownload, str(R.string.folder_download)) { menu = false; openFolder = e.path }
                                        }
                                        MenuItem(Icons.Outlined.DriveFileRenameOutline, str(R.string.cloud_rename)) { menu = false; renaming = e.path }
                                        MenuItem(Icons.Outlined.Delete, str(R.string.cloud_delete)) { menu = false; deleting = e.path }
                                    }
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    openFile?.let { path -> CloudFileDialog(path) { openFile = null; reload() } }
    openFolder?.let { path -> FolderDialog(path, index) { changed -> openFolder = null; if (changed) reload() } }

    renaming?.let { path ->
        NameDialog(str(R.string.cloud_rename), path.substringAfterLast('/'), onDismiss = { renaming = null }) { name ->
            renaming = null
            act { Sync.move(context, path, if ('/' in path) path.substringBeforeLast('/') + "/" + name else name); null }
        }
    }
    if (newFolder) {
        NameDialog(str(R.string.cloud_new_folder), "", onDismiss = { newFolder = false }) { name ->
            newFolder = false
            act { Sync.createFolder(context, if (folder.isEmpty()) name else "$folder/$name"); null }
        }
    }
    deleting?.let { p ->
        val files = if (p in folderSet) idx?.files?.keys?.count { it.startsWith("$p/") } ?: 0 else 1
        AlertDialog(
            onDismissRequest = { deleting = null },
            icon = { Icon(Icons.Outlined.Delete, null) },
            title = { Text(str(R.string.folder_delete_title, p.substringAfterLast('/'))) },
            text = { Text(str(R.string.folder_delete_text, files)) },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    act {
                        if (p in folderSet) Sync.deleteFolder(context, p) else Sync.delete(context, p)
                        SyncLog.add(str(R.string.cloud_deleted, p))
                        null
                    }
                }) { Text(str(R.string.cloud_delete)) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(str(R.string.cancel)) } },
        )
    }
}

@Composable
private fun MenuItem(icon: ImageVector, text: String, onClick: () -> Unit) {
    DropdownMenuItem(text = { Text(text) }, leadingIcon = { Icon(icon, null) }, onClick = onClick)
}

/** Asks for a name (a new folder, a new name); names with "/" are refused */
@Composable
private fun NameDialog(title: String, initial: String, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    val ok = name.isNotBlank() && '/' !in name && name.trim() != initial && !name.endsWith(SyncEngine.PLACEHOLDER)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(name, { name = it }, singleLine = true, modifier = Modifier.fillMaxWidth()) },
        confirmButton = { TextButton(onClick = { onDone(name.trim()) }, enabled = ok) { Text(str(R.string.ok)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(str(R.string.cancel)) } },
    )
}

/** What can be done with a whole folder: download everything, free up space */
@Composable
private fun FolderDialog(path: String, idx: SyncEngine.CloudIndex?, onClose: (changed: Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var changed by remember { mutableStateOf(false) }
    val name = path.substringAfterLast('/')
    val files = idx?.files?.filterKeys { it.startsWith("$path/") }.orEmpty()
    var local by remember { mutableIntStateOf(files.keys.count { File(Sync.dir, it).isFile }) }
    val size = files.values.sumOf { maxOf(0L, it.size) }

    fun act(block: () -> String) {
        working = true
        message = null
        scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { block() } }
            working = false
            changed = true
            local = files.keys.count { File(Sync.dir, it).isFile }
            result.onSuccess { message = it; failed = false }.onFailure { message = cloudErrorText(it); failed = true }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!working) onClose(changed) },
        icon = { Icon(Icons.Outlined.Folder, null) },
        title = { Text(name) },
        text = {
            Column {
                Text(str(R.string.folder_state, path.substringBefore('/'), files.size, cloudSizeText(size), local))
                message?.let {
                    Spacer(Modifier.height(12.dp))
                    Text(it, color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                }
                if (working) {
                    Spacer(Modifier.height(16.dp)); LinearProgressIndicator(Modifier.fillMaxWidth())
                    SyncLog.busy.value?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                Spacer(Modifier.height(16.dp))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    FolderAction(Icons.Outlined.CloudDownload, str(R.string.folder_download), !working && local < files.size) {
                        act {
                            val n = Sync.fetchFolder(context, path)
                            if (n > 0) SyncLog.add(str(R.string.cloud_downloaded, "$path/ ($n)"))
                            str(R.string.folder_downloaded, n)
                        }
                    }
                    FolderAction(Icons.Outlined.CloudOff, str(R.string.cloud_free_up), !working && local > 0) {
                        act {
                            val (freed, kept) = Sync.freeUpFolder(context, path)
                            str(R.string.folder_freed, freed) + if (kept > 0) "\n" + str(R.string.folder_kept, kept) else ""
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onClose(changed) }, enabled = !working) { Text(str(R.string.close)) } },
    )
}

@Composable
private fun FolderAction(icon: ImageVector, text: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
            Icon(icon, null)
            Spacer(Modifier.padding(start = 12.dp))
            Text(text)
        }
    }
}

/** Copies a file picked in the system picker into [dir], keeping its name (with " (2)" and so on if taken) */
private fun copyInto(context: Context, uri: Uri, dir: File) {
    val name = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.replace('/', '_') ?: "file"
    writeInto(dir, name) { context.contentResolver.openInputStream(uri)!! }
}

/** Copies a file picked in our own picker into [dir]; its time is kept */
private fun copyFileInto(src: File, dir: File) {
    val out = writeInto(dir, src.name) { src.inputStream() }
    out.setLastModified(src.lastModified())
}

private fun writeInto(dir: File, name: String, open: () -> java.io.InputStream): File {
    val base = name.substringBeforeLast('.')
    val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
    var out = File(dir, name)
    var i = 2
    while (out.exists()) out = File(dir, "$base ($i)$ext").also { i++ }
    val tmp = File(out.path + ".part")
    try {
        open().use { input -> tmp.outputStream().use { input.copyTo(it, 256 * 1024) } }
    } catch (e: Exception) {
        tmp.delete(); throw e
    }
    if (!tmp.renameTo(out)) { tmp.delete(); throw java.io.IOException(str(R.string.cant_write, out.path)) }
    SyncLog.add(str(R.string.keep_done, out.name))
    return out
}
