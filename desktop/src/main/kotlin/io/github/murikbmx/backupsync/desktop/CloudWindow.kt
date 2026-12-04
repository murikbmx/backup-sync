package io.github.murikbmx.backupsync.desktop

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import io.github.murikbmx.backupsync.core.SyncEngine
import io.github.murikbmx.backupsync.core.WrongPasswordException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.io.File

/**
 * The small window for a file of another system, run as its own process: Explorer or the file manager
 * starts the app with the file when its placeholder ("<name>.cloud") is opened, or with an action from
 * the right-click menu ("--cloud download|delete|info|free <file>"). For a folder of the backup the same
 * actions apply to everything in it.
 */
object CloudWindow {
    val ACTIONS = listOf("download", "delete", "info", "free", "open")

    /** Handles the arguments if they name a file; false if the app should start as usual */
    fun handle(args: Array<String>): Boolean {
        val i = args.indexOf("--cloud")
        val action = if (i >= 0) args.getOrNull(i + 1)?.takeIf { it in ACTIONS } ?: "open" else "open"
        val path = args.filterIndexed { n, a -> !a.startsWith("--") && !(i >= 0 && n == i + 1) }.firstOrNull() ?: return false
        val file = File(path)
        val cloudPath = runCatching { AppState.cloudPath(file) }.getOrNull()
        application {
            Window(
                onCloseRequest = ::exitApplication,
                title = "Backup Sync",
                icon = painterResource("icon.png"),
                resizable = false,
                state = rememberWindowState(size = DpSize(440.dp, 480.dp), position = WindowPosition(Alignment.Center)),
            ) {
                MaterialTheme(colorScheme = colors(isSystemInDarkTheme())) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                        if (cloudPath == null) NotOurs(file, ::exitApplication)
                        else if (file.isDirectory) FolderPane(cloudPath, action, ::exitApplication)
                        else CloudFilePane(cloudPath, action, ::exitApplication)
                    }
                }
            }
        }
        return true
    }
}

private fun cloudSize(bytes: Long): String = when {
    bytes < 0 -> "?"
    bytes >= 1024L * 1024 * 1024 -> s("size_gb", bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024L * 1024 -> s("size_mb", bytes / 1024.0 / 1024)
    bytes >= 1024 -> s("size_kb", bytes / 1024.0)
    else -> s("size_b", bytes)
}

private fun cloudError(e: Throwable): String = when (e) {
    is WrongPasswordException -> s("wrong_password")
    else -> s("error", e.message ?: e.javaClass.simpleName)
}

private fun openFile(f: File) {
    runCatching { Desktop.getDesktop().open(f) }
        .onFailure { runCatching { ProcessBuilder("xdg-open", f.path).start() } }
}

private fun showInFolder(f: File) {
    if (SystemIntegration.isWindows) runCatching { ProcessBuilder("explorer", "/select,", f.path).start() }
    else runCatching { Desktop.getDesktop().open(f.parentFile) }.onFailure { runCatching { ProcessBuilder("xdg-open", f.parent).start() } }
}

@Composable
private fun NotOurs(file: File, onClose: () -> Unit) {
    Column(Modifier.padding(24.dp)) {
        Text(file.name, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(12.dp))
        Text(s("cloud_not_ours"))
        Spacer(Modifier.height(24.dp))
        TextButton(onClick = onClose) { Text(s("close")) }
    }
}

@Composable
private fun CloudFilePane(path: String, startAction: String, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val real = remember { File(Config.folder, path) }
    var downloaded by remember { mutableStateOf(real.isFile) }
    var info by remember { mutableStateOf<SyncEngine.CloudFile?>(null) }
    var infoError by remember { mutableStateOf<String?>(null) }
    var showInfo by remember { mutableStateOf(startAction == "info") }
    var confirmDelete by remember { mutableStateOf(startAction == "delete") }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val name = path.substringAfterLast('/')
    val system = path.substringBefore('/')

    fun act(close: Boolean, block: () -> Unit) {
        working = true
        message = null
        scope.launch {
            val error = try {
                withContext(Dispatchers.IO) { block() }
                null
            } catch (e: Exception) {
                cloudError(e)
            }
            working = false
            if (error != null) message = error else if (close) onClose()
        }
    }

    fun download(then: (File) -> Unit = {}) = act(false) {
        val f = AppState.fetch(path)
        downloaded = true
        then(f)
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            runCatching { AppState.info(path) }
                .onSuccess { info = it; if (it == null) infoError = s("cloud_gone", path) }
                .onFailure { infoError = cloudError(it) }
        }
        when (startAction) {
            "download" -> if (!downloaded) download()
            "free" -> if (downloaded && info != null) act(true) { AppState.freeUp(path) }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp)) {
        Text(name, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(6.dp))
        val size = info?.size?.let(::cloudSize) ?: "…"
        Text(
            s(if (downloaded) "cloud_state_local" else "cloud_state_cloud", system, size),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (showInfo) {
            Spacer(Modifier.height(12.dp))
            Text(s("cloud_info_path", real.path), style = MaterialTheme.typography.bodySmall)
            Text(s("cloud_info_storage", s(if (Config.storage == "mega") "storage_mega" else "storage_github")), style = MaterialTheme.typography.bodySmall)
            info?.let {
                Text(s("cloud_info_size", cloudSize(it.size)), style = MaterialTheme.typography.bodySmall)
                Text(s(if (it.encrypted) "cloud_info_encrypted" else "cloud_info_plain"), style = MaterialTheme.typography.bodySmall)
            }
            infoError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        }
        message?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, color = MaterialTheme.colorScheme.error)
        }
        if (working) {
            Spacer(Modifier.height(16.dp))
            LinearProgressIndicator(Modifier.fillMaxWidth())
            AppState.busy.value?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        Spacer(Modifier.height(20.dp))

        if (confirmDelete) {
            Text(s("cloud_delete_title", name), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text(s("cloud_delete_text", system), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { act(true) { AppState.delete(path) } },
                    enabled = !working && info != null,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text(s("cloud_delete")) }
                TextButton(onClick = { confirmDelete = false }, enabled = !working) { Text(s("cancel")) }
            }
            return@Column
        }

        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (downloaded) {
                PaneAction(Icons.Outlined.OpenInNew, s("cloud_open"), !working) { openFile(real); onClose() }
                PaneAction(Icons.Outlined.FolderOpen, s("cloud_show"), !working) { showInFolder(real) }
                PaneAction(Icons.Outlined.CloudOff, s("cloud_free_up"), !working && info != null) { act(true) { AppState.freeUp(path) } }
            } else {
                PaneAction(Icons.Outlined.CloudDownload, s("cloud_download"), !working && info != null) { download() }
                PaneAction(Icons.Outlined.OpenInNew, s("cloud_download_open"), !working && info != null) {
                    download { f -> openFile(f) }
                }
            }
            PaneAction(Icons.Outlined.Delete, s("cloud_delete"), !working && info != null) { confirmDelete = true }
            PaneAction(Icons.Outlined.Info, s(if (showInfo) "cloud_info_hide" else "cloud_info"), true) { showInfo = !showInfo }
        }
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = onClose, enabled = !working) { Text(s("close")) }
    }
}

@Composable
private fun PaneAction(icon: ImageVector, text: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null)
            Spacer(Modifier.width(12.dp))
            Text(text)
        }
    }
}

/** The small window for a folder of the backup: everything in it at once */
@Composable
private fun FolderPane(path: String, startAction: String, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val real = remember { File(Config.folder, path) }
    var info by remember { mutableStateOf<SyncEngine.FolderInfo?>(null) }
    var confirmDelete by remember { mutableStateOf(startAction == "delete") }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf(false) }
    val name = path.substringAfterLast('/')
    val system = path.substringBefore('/')

    fun reload() {
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { AppState.folderInfo(path) }
                    .onSuccess { info = it }
                    .onFailure { message = cloudError(it); error = true }
            }
        }
    }

    fun act(close: Boolean, block: () -> String?) {
        working = true
        message = null
        scope.launch {
            val result = try {
                Result.success(withContext(Dispatchers.IO) { block() })
            } catch (e: Exception) {
                Result.failure(e)
            }
            working = false
            result.onSuccess { text ->
                if (close) onClose() else { message = text; error = false; reload() }
            }.onFailure { message = cloudError(it); error = true }
        }
    }

    fun downloadAll() = act(false) { s("folder_downloaded", AppState.fetchFolder(path)) }
    fun freeAll() = act(false) {
        val (freed, kept) = AppState.freeUpFolder(path)
        s("folder_freed", freed) + if (kept > 0) "\n" + s("folder_kept", kept) else ""
    }

    LaunchedEffect(Unit) {
        reload()
        when (startAction) {
            "download" -> downloadAll()
            "free" -> freeAll()
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp)) {
        Text(name, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(6.dp))
        val i = info
        Text(
            if (i == null) "…" else s("folder_state", system, i.files, cloudSize(i.size), i.local),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        message?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        }
        if (working) {
            Spacer(Modifier.height(16.dp))
            LinearProgressIndicator(Modifier.fillMaxWidth())
            AppState.busy.value?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        Spacer(Modifier.height(20.dp))

        if (confirmDelete) {
            Text(s("folder_delete_title", name), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text(s("folder_delete_text", i?.files ?: 0), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { act(true) { AppState.deleteFolder(path); null } },
                    enabled = !working && i != null,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text(s("cloud_delete")) }
                TextButton(onClick = { confirmDelete = false }, enabled = !working) { Text(s("cancel")) }
            }
            return@Column
        }

        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            PaneAction(Icons.Outlined.FolderOpen, s("folder_open"), !working) { openFile(real); onClose() }
            PaneAction(Icons.Outlined.CloudDownload, s("folder_download"), !working && i != null && i.local < i.files) { downloadAll() }
            PaneAction(Icons.Outlined.CloudOff, s("cloud_free_up"), !working && i != null && i.local > 0) { freeAll() }
            PaneAction(Icons.Outlined.Delete, s("folder_delete"), !working && i != null) { confirmDelete = true }
        }
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = onClose, enabled = !working) { Text(s("close")) }
    }
}
