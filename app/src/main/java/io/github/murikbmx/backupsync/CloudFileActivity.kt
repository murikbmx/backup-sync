package io.github.murikbmx.backupsync

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import io.github.murikbmx.backupsync.core.SyncEngine
import io.github.murikbmx.backupsync.core.WrongPasswordException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The small window for a file of another system: opened by tapping its placeholder ("<name>.cloud")
 * in a file manager, or by sharing it to Backup Sync. Download, free up space, delete, info.
 * Any other shared file can be put into the own subfolder, which uploads it.
 */
class CloudFileActivity : ComponentActivity() {
    @Suppress("DEPRECATION") // getParcelableExtra(String, Class) needs Android 13
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri: Uri? = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            else -> intent?.data
        }
        if (uri == null) {
            finish()
            return
        }
        val file = resolve(uri)
        val path = file?.let { Sync.cloudPath(it) }
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)) {
                if (path != null) CloudFileDialog(path) { finish() }
                else KeepDialog(uri, displayName(uri) ?: file?.name ?: "file") { finish() }
            }
        }
    }

    /** The file on the shared storage behind a uri from a file manager, if it can be found */
    private fun resolve(uri: Uri): File? {
        val storage = Environment.getExternalStorageDirectory()
        if (uri.scheme == "file") return uri.path?.let(::File)
        runCatching {
            if (DocumentsContract.isDocumentUri(this, uri) && uri.authority == "com.android.externalstorage.documents") {
                val id = DocumentsContract.getDocumentId(uri)
                if (id.startsWith("primary:")) return File(storage, id.removePrefix("primary:"))
            }
        }
        runCatching {
            contentResolver.query(uri, arrayOf("_data"), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { return File(it) }
            }
        }
        // a file manager with its own provider: look for a placeholder of that name
        val name = displayName(uri) ?: uri.lastPathSegment?.substringAfterLast('/') ?: return null
        if (!name.endsWith(SyncEngine.PLACEHOLDER)) return null
        return Sync.dir.walkTopDown().firstOrNull { it.isFile && it.name == name && Sync.cloudPath(it) != null }
    }

    private fun displayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()
}

internal fun cloudSizeText(bytes: Long): String = when {
    bytes < 0 -> "?"
    bytes >= 1024L * 1024 * 1024 -> str(R.string.size_gb, bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024L * 1024 -> str(R.string.size_mb, bytes / 1024.0 / 1024)
    bytes >= 1024 -> str(R.string.size_kb, bytes / 1024.0)
    else -> str(R.string.size_b, bytes)
}

internal fun cloudErrorText(e: Throwable): String = when (e) {
    is WrongPasswordException -> str(R.string.wrong_password)
    else -> str(R.string.error, e.message ?: e.javaClass.simpleName)
}

@Composable
internal fun CloudFileDialog(path: String, onClose: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val real = remember { File(Sync.dir, path) }
    var downloaded by remember { mutableStateOf(real.isFile) }
    var info by remember { mutableStateOf<SyncEngine.CloudFile?>(null) }
    var infoError by remember { mutableStateOf<String?>(null) }
    var showInfo by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val name = path.substringAfterLast('/')
    val system = path.substringBefore('/')

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            runCatching { Sync.info(context, path) }
                .onSuccess { info = it; if (it == null) infoError = str(R.string.cloud_gone, path) }
                .onFailure { infoError = cloudErrorText(it) }
        }
    }

    fun act(block: () -> String?) {
        working = true
        message = null
        scope.launch {
            val result = try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: Exception) {
                cloudErrorText(e)
            }
            working = false
            if (result == null) onClose() else message = result
        }
    }

    fun open(file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { context.startActivity(Intent.createChooser(intent, name)) }
        onClose()
    }

    /** A placeholder is downloaded first, then the file goes to the system share sheet */
    fun share() {
        working = true
        message = null
        scope.launch {
            val f = try {
                withContext(Dispatchers.IO) { if (real.isFile) real else Sync.fetch(context, path) }
            } catch (e: Exception) {
                message = cloudErrorText(e)
                null
            }
            working = false
            if (f == null) return@launch
            if (!downloaded) SyncLog.add(str(R.string.cloud_downloaded, path))
            downloaded = true
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", f)
            val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "application/octet-stream"
            val send = Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            runCatching { context.startActivity(Intent.createChooser(send, name)) }
            onClose()
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            icon = { Icon(Icons.Outlined.Delete, null) },
            title = { Text(str(R.string.cloud_delete_title, name)) },
            text = { Text(str(R.string.cloud_delete_text, system)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    act { Sync.delete(context, path); SyncLog.add(str(R.string.cloud_deleted, path)); null }
                }) { Text(str(R.string.cloud_delete)) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(str(R.string.cancel)) } },
        )
        return
    }

    AlertDialog(
        onDismissRequest = { if (!working) onClose() },
        icon = { Icon(if (downloaded) Icons.Outlined.OpenInNew else Icons.Outlined.CloudDownload, null) },
        title = { Text(name) },
        text = {
            Column {
                val size = info?.size?.let(::cloudSizeText) ?: "…"
                Text(str(if (downloaded) R.string.cloud_state_local else R.string.cloud_state_cloud, system, size))
                if (showInfo) {
                    Spacer(Modifier.height(12.dp))
                    val i = info
                    Text(str(R.string.cloud_info_path, "${Sync.FOLDER}/$path"), style = MaterialTheme.typography.bodySmall)
                    Text(str(R.string.cloud_info_storage, str(if (Prefs(context).storage == "mega") R.string.storage_mega else R.string.storage_github)), style = MaterialTheme.typography.bodySmall)
                    if (i != null) {
                        Text(str(R.string.cloud_info_size, cloudSizeText(i.size)), style = MaterialTheme.typography.bodySmall)
                        Text(str(if (i.encrypted) R.string.cloud_info_encrypted else R.string.cloud_info_plain), style = MaterialTheme.typography.bodySmall)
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
                    SyncLog.busy.value?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                Spacer(Modifier.height(16.dp))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (downloaded) {
                        Action(Icons.Outlined.OpenInNew, str(R.string.cloud_open), !working) { open(real) }
                        Action(Icons.Outlined.CloudOff, str(R.string.cloud_free_up), !working && info != null) {
                            act { Sync.freeUp(context, path); null }
                        }
                    } else {
                        Action(Icons.Outlined.CloudDownload, str(R.string.cloud_download), !working && info != null) {
                            working = true
                            message = null
                            scope.launch {
                                val f = try {
                                    withContext(Dispatchers.IO) { Sync.fetch(context, path) }
                                } catch (e: Exception) {
                                    message = cloudErrorText(e)
                                    null
                                }
                                working = false
                                if (f != null) {
                                    SyncLog.add(str(R.string.cloud_downloaded, path))
                                    downloaded = true
                                }
                            }
                        }
                    }
                    Action(Icons.Outlined.Share, str(R.string.cloud_share), !working && (downloaded || info != null)) { share() }
                    Action(Icons.Outlined.Delete, str(R.string.cloud_delete), !working && info != null) { confirmDelete = true }
                    Action(Icons.Outlined.Info, str(if (showInfo) R.string.cloud_info_hide else R.string.cloud_info), true) { showInfo = !showInfo }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose, enabled = !working) { Text(str(R.string.close)) } },
    )
}

@Composable
private fun Action(icon: ImageVector, text: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
            Icon(icon, null)
            Spacer(Modifier.padding(start = 12.dp))
            Text(text)
        }
    }
}

/** A shared file that is not from another system: copy it into the own subfolder, which uploads it */
@Composable
private fun KeepDialog(uri: Uri, name: String, onClose: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val target = "${Sync.FOLDER}/${Sync.PLATFORM}"
    AlertDialog(
        onDismissRequest = { if (!working) onClose() },
        icon = { Icon(Icons.Outlined.Upload, null) },
        title = { Text(name) },
        text = {
            Column {
                Text(str(R.string.keep_text, target))
                message?.let { Spacer(Modifier.height(12.dp)); Text(it, color = MaterialTheme.colorScheme.error) }
                if (working) { Spacer(Modifier.height(16.dp)); LinearProgressIndicator(Modifier.fillMaxWidth()) }
            }
        },
        confirmButton = {
            TextButton(enabled = !working && Sync.hasFilesAccess(), onClick = {
                working = true
                scope.launch {
                    val error = try {
                        withContext(Dispatchers.IO) {
                            Sync.prepareFolder()
                            var out = File(Sync.ownDir, name)
                            var i = 2
                            while (out.exists()) out = File(Sync.ownDir, "${name.substringBeforeLast('.')} ($i)" + name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }).also { i++ }
                            context.contentResolver.openInputStream(uri)!!.use { input -> out.outputStream().use { input.copyTo(it) } }
                            SyncLog.add(str(R.string.keep_done, out.name))
                        }
                        null
                    } catch (e: Exception) {
                        cloudErrorText(e)
                    }
                    working = false
                    if (error == null) onClose() else message = error
                }
            }) { Text(str(R.string.keep)) }
        },
        dismissButton = { TextButton(onClick = onClose, enabled = !working) { Text(str(R.string.cancel)) } },
    )
}
