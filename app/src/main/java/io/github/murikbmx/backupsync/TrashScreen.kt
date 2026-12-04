package io.github.murikbmx.backupsync

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.RestoreFromTrash
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.platform.LocalContext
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
 * The trash of the storage: what was deleted on any device, for 30 days. A row's ⋮ restores it or deletes it
 * for good; the button at the top empties the trash.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TrashScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<SyncEngine.TrashItem>?>(null) }
    var loading by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var reloads by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<SyncEngine.TrashItem?>(null) }

    BackHandler { onClose() }

    LaunchedEffect(reloads) {
        loading = true
        withContext(Dispatchers.IO) {
            runCatching { Sync.trash(context) }
                .onSuccess { items = it }
                .onFailure { message = cloudErrorText(it); failed = true }
        }
        loading = false
    }

    fun act(block: () -> String?) {
        working = true
        message = null
        scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { block() } }
            working = false
            result.onSuccess { message = it; failed = false }.onFailure { message = cloudErrorText(it); failed = true }
            reloads++
        }
    }

    val dateFormat = remember { SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()) }
    val list = items

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(str(R.string.trash)) },
                navigationIcon = {
                    IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, str(R.string.back)) }
                },
                actions = {
                    IconButton(onClick = { clearing = true }, enabled = !working && !list.isNullOrEmpty()) {
                        Icon(Icons.Outlined.DeleteSweep, str(R.string.trash_clear))
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (loading || working) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(
                str(R.string.trash_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
            message?.let {
                Text(
                    it, style = MaterialTheme.typography.bodyMedium,
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
            if (list != null && list.isEmpty() && !loading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(str(R.string.trash_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                return@Column
            }
            LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                items(list.orEmpty(), key = { it.id }) { item ->
                    var menu by remember { mutableStateOf(false) }
                    ListItem(
                        leadingContent = { Icon(Icons.Outlined.Description, null) },
                        headlineContent = { Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = {
                            val where = item.path.substringBeforeLast('/', "").let { if (it.isEmpty()) Sync.FOLDER else it }
                            Text("$where · ${cloudSizeText(item.size)} · " + str(R.string.trash_deleted_at, dateFormat.format(Date(item.deleted))))
                        },
                        trailingContent = {
                            Box {
                                IconButton(onClick = { menu = true }, enabled = !working) { Icon(Icons.Outlined.MoreVert, null) }
                                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                    DropdownMenuItem(
                                        text = { Text(str(R.string.trash_restore)) },
                                        leadingIcon = { Icon(Icons.Outlined.RestoreFromTrash, null) },
                                        onClick = {
                                            menu = false
                                            act {
                                                Sync.restore(context, listOf(item.id))
                                                str(R.string.trash_restored, item.path).also { SyncLog.add(it) }
                                            }
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(str(R.string.trash_delete)) },
                                        leadingIcon = { Icon(Icons.Outlined.DeleteForever, null) },
                                        onClick = { menu = false; deleting = item },
                                    )
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    deleting?.let { item ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            icon = { Icon(Icons.Outlined.DeleteForever, null) },
            title = { Text(str(R.string.cloud_delete_title, item.name)) },
            text = { Text(str(R.string.trash_clear_text, 1)) },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    act {
                        Sync.purge(context, listOf(item.id))
                        str(R.string.trash_gone, item.path).also { SyncLog.add(it) }
                    }
                }) { Text(str(R.string.trash_delete)) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(str(R.string.cancel)) } },
        )
    }
    if (clearing) {
        AlertDialog(
            onDismissRequest = { clearing = false },
            icon = { Icon(Icons.Outlined.DeleteSweep, null) },
            title = { Text(str(R.string.trash_clear) + "?") },
            text = { Text(str(R.string.trash_clear_text, list?.size ?: 0)) },
            confirmButton = {
                TextButton(onClick = {
                    clearing = false
                    act {
                        Sync.purge(context, null)
                        str(R.string.trash_cleared).also { SyncLog.add(it) }
                    }
                }) { Text(str(R.string.trash_clear)) }
            },
            dismissButton = { TextButton(onClick = { clearing = false }) { Text(str(R.string.cancel)) } },
        )
    }
}
