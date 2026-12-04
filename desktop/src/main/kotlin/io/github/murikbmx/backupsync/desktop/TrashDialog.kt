package io.github.murikbmx.backupsync.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.RestoreFromTrash
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.murikbmx.backupsync.core.SyncEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The trash of the storage: what was deleted on any device, for 30 days. Each row restores (and downloads) a file
 * or deletes it for good; "Empty the trash" deletes everything in it, after asking.
 */
@Composable
internal fun TrashDialog(onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<SyncEngine.TrashItem>?>(null) }
    var working by remember { mutableStateOf(true) }
    var reloads by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }

    LaunchedEffect(reloads) {
        working = true
        withContext(Dispatchers.IO) {
            runCatching { AppState.trash() }
                .onSuccess { items = it }
                .onFailure { message = errorText(it); failed = true }
        }
        working = false
    }

    fun act(block: () -> String) {
        working = true
        message = null
        scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { block() } }
            result.onSuccess { message = it; failed = false; AppState.add(it) }.onFailure { message = errorText(it); failed = true }
            reloads++
        }
    }

    val dateFormat = remember { SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()) }
    val list = items

    AlertDialog(
        onDismissRequest = onClose,
        icon = { Icon(Icons.Outlined.DeleteOutline, null) },
        title = { Text(s("trash")) },
        text = {
            Column(Modifier.width(480.dp)) {
                Text(s("trash_hint"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                message?.let {
                    Spacer(Modifier.padding(top = 8.dp))
                    Text(it, color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                }
                Spacer(Modifier.padding(top = 8.dp))
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (list != null && list.isEmpty()) {
                    Text(s("trash_empty"), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 16.dp))
                }
                LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    items(list.orEmpty(), key = { it.id }) { item ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val where = item.path.substringBeforeLast('/', "").ifEmpty { "BackupSync" }
                                Text(
                                    "$where · ${sizeText(maxOf(0L, item.size))} · " + s("trash_deleted_at", dateFormat.format(Date(item.deleted))),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(onClick = { act { AppState.restore(listOf(item.id)); s("trash_restored", item.path) } }, enabled = !working) {
                                Icon(Icons.Outlined.RestoreFromTrash, s("trash_restore"))
                            }
                            IconButton(onClick = {
                                confirm = s("trash_clear_text", 1) to { act { AppState.purge(listOf(item.id)); s("trash_gone", item.path) } }
                            }, enabled = !working) {
                                Icon(Icons.Outlined.DeleteForever, s("trash_delete"))
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(s("close")) } },
        dismissButton = {
            TextButton(onClick = {
                confirm = s("trash_clear_text", list?.size ?: 0) to { act { AppState.purge(null); s("trash_cleared") } }
            }, enabled = !working && !list.isNullOrEmpty()) { Text(s("trash_clear")) }
        },
    )

    confirm?.let { (text, go) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            icon = { Icon(Icons.Outlined.DeleteForever, null) },
            title = { Text(s("trash_delete") + "?") },
            text = { Text(text) },
            confirmButton = { TextButton(onClick = { confirm = null; go() }) { Text(s("trash_delete")) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(s("cancel")) } },
        )
    }
}
