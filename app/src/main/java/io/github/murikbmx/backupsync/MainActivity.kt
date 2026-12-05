package io.github.murikbmx.backupsync

import io.github.murikbmx.backupsync.core.Mega
import io.github.murikbmx.backupsync.core.Updates
import io.github.murikbmx.backupsync.core.MegaException
import io.github.murikbmx.backupsync.core.SyncEngine
import io.github.murikbmx.backupsync.core.WrongPasswordException
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Password
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)) {
                App()
            }
        }
    }
}

private fun sizeText(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> str(R.string.size_gb, bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024L * 1024 -> str(R.string.size_mb, bytes / 1024.0 / 1024)
    bytes >= 1024 -> str(R.string.size_kb, bytes / 1024.0)
    else -> str(R.string.size_b, bytes)
}

private fun errorText(e: Throwable): String = when (e) {
    is WrongPasswordException -> str(R.string.wrong_password)
    else -> str(R.string.error, e.message ?: e.javaClass.simpleName)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun App() {
    val context = LocalContext.current
    val prefs = remember { Prefs(context) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    var filesAccess by remember { mutableStateOf(Sync.hasFilesAccess()) }
    var fileCount by remember { mutableIntStateOf(0) }
    var folderSize by remember { mutableLongStateOf(0L) }
    val busy by SyncLog.busy
    val lastSync by SyncLog.lastSync
    var token by remember { mutableStateOf(prefs.token) }
    var repo by remember { mutableStateOf(prefs.repo) }
    var password by remember { mutableStateOf(prefs.password) }
    var showToken by remember { mutableStateOf(false) }
    var showPassword by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var storage by remember { mutableStateOf(prefs.storage) }
    var megaSession by remember { mutableStateOf(Mega.Session.decode(prefs.megaSession)) }
    var megaEmail by remember { mutableStateOf(megaSession?.email ?: "") }
    var megaPassword by remember { mutableStateOf("") }
    var showMegaPassword by remember { mutableStateOf(false) }
    var askCode by remember { mutableStateOf(false) }
    val configured = if (storage == "mega") megaSession != null else token.isNotBlank() && repo.contains('/')

    LaunchedEffect(Unit) { if (SyncLog.lastSync.value.isEmpty()) SyncLog.setLast(prefs.lastSync) }

    // a newer release on GitHub: a card at the top, one tap downloads the apk and opens the installer
    var update by remember { mutableStateOf<Updates.Release?>(null) }
    var checking by remember { mutableStateOf(false) }
    val current = remember { runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() }
    /** Looks for a newer release; [tell] shows the answer when there is none (the button, not the quiet checks) */
    fun checkUpdate(tell: Boolean) {
        if (current == null || checking) return
        checking = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { Updates.latest(".apk") }
            checking = false
            if (r != null && Updates.newer(r.version, current)) update = r
            else if (tell) snackbar.showSnackbar(if (r == null) str(R.string.update_check_failed) else str(R.string.update_latest, current))
        }
    }
    fun installUpdate(r: Updates.Release) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
            scope.launch { snackbar.showSnackbar(str(R.string.update_allow)) }
            return
        }
        working = true
        scope.launch {
            val apk = try {
                withContext(Dispatchers.IO) {
                    val (_, url) = r.file(".apk") ?: throw java.io.IOException(str(R.string.update_no_file))
                    val f = File(context.cacheDir, "update.apk")
                    val title = str(R.string.update_downloading, r.version)
                    SyncLog.setBusy(title)
                    try {
                        Updates.download(url, f) { done, total -> SyncLog.setBusy(if (total > 0) "$title  ${done * 100 / total}%" else title) }
                    } finally {
                        SyncLog.setBusy(null)
                    }
                    f
                }
            } catch (e: Exception) {
                snackbar.showSnackbar(errorText(e))
                null
            }
            working = false
            if (apk != null) {
                val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.files", apk)
                context.startActivity(
                    Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    fun refresh() {
        filesAccess = Sync.hasFilesAccess()
        if (filesAccess) {
            Sync.prepareFolder()
            val files = Sync.localFiles().values
            fileCount = files.size
            folderSize = files.sumOf { it.length() }
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        refresh()
        checkUpdate(false) // every time the app comes back, not only when it starts
        SyncService.refreshNow(context) // the computers' files, as they are now
    }

    fun run(block: () -> String) {
        if (working) return
        working = true
        scope.launch {
            val result = try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: Exception) {
                errorText(e)
            }
            SyncLog.add(result)
            working = false
            refresh()
            snackbar.showSnackbar(result)
        }
    }

    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    fun megaLogin(code: String?) {
        if (working) return
        working = true
        scope.launch {
            val error = try {
                withContext(Dispatchers.IO) { Sync.megaLogin(context, megaEmail, megaPassword, code) }
                null
            } catch (e: MegaException) {
                if (e.code == -26) "2fa" else e.message
            } catch (e: Exception) {
                errorText(e)
            }
            working = false
            when (error) {
                null -> {
                    megaSession = Mega.Session.decode(prefs.megaSession)
                    megaPassword = ""
                    SyncLog.add(str(R.string.mega_logged_in, megaEmail))
                    SyncService.restart(context)
                }
                "2fa" -> askCode = true
                else -> snackbar.showSnackbar(error)
            }
        }
    }

    if (askCode) {
        CodeDialog(onDismiss = { askCode = false }, onConfirm = { c -> askCode = false; megaLogin(c) })
    }


    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            // the installed version beside the name, to see at a glance which one this is
            val version = current
            LargeTopAppBar(
                actions = {
                    IconButton(onClick = { checkUpdate(true) }, enabled = !checking && !working) {
                        Icon(Icons.Outlined.SystemUpdate, str(R.string.update_check))
                    }
                },
                title = {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text("Backup Sync")
                        if (version != null) Text(
                            version, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 8.dp, bottom = 4.dp),
                        )
                    }
                },
                scrollBehavior = scroll,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = padding.calculateTopPadding() + 4.dp,
                bottom = padding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                AnimatedVisibility(visible = busy != null || working) {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(busy ?: str(R.string.connecting), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            // a file going up with its percentage: it can be stopped
                            val sendingPath = SyncEngine.sendingNow
                            if (busy?.startsWith("↑ ") == true && sendingPath != null) {
                                TextButton(onClick = { Sync.cancelUpload(sendingPath) }) { Text(str(R.string.upload_cancel)) }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            }

            update?.let { r ->
                item {
                    Card(
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                    ) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(str(R.string.update_available, r.version), Modifier.weight(1f), color = MaterialTheme.colorScheme.onTertiaryContainer)
                            Button(onClick = { installUpdate(r) }, enabled = !working) { Text(str(R.string.update_install)) }
                        }
                    }
                }
            }

            // folder + main actions
            item {
                Card(
                    shape = RoundedCornerShape(28.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                ) {
                    val on = MaterialTheme.colorScheme.onPrimaryContainer
                    Column(Modifier.padding(20.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.Folder, null, tint = on)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(str(R.string.folder_title, Sync.FOLDER), style = MaterialTheme.typography.titleMedium, color = on)
                                Text(
                                    if (filesAccess) str(R.string.folder_stats, plural(R.plurals.files, fileCount), sizeText(folderSize)) else str(R.string.no_storage_access),
                                    style = MaterialTheme.typography.bodyMedium, color = on,
                                )
                            }
                            if (password.isNotEmpty()) Icon(Icons.Outlined.Lock, str(R.string.encryption), tint = on)
                        }
                        if (lastSync.isNotEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            Text(str(R.string.last_sync, lastSync), style = MaterialTheme.typography.bodySmall, color = on)
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            str(R.string.folders_hint, Sync.FOLDER),
                            style = MaterialTheme.typography.bodySmall, color = on,
                        )
                        Spacer(Modifier.height(20.dp))
                        if (!filesAccess) {
                            Button(
                                onClick = {
                                    context.startActivity(
                                        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))
                                    )
                                },
                                modifier = Modifier.fillMaxWidth().height(56.dp),
                            ) { Text(str(R.string.grant_files)) }
                        } else if (!configured) {
                            Text(str(R.string.set_repo), style = MaterialTheme.typography.bodySmall, color = on)
                        } else {
                            Button(
                                onClick = { context.startActivity(Intent(context, CloudActivity::class.java)) },
                                modifier = Modifier.fillMaxWidth().height(56.dp),
                            ) {
                                Icon(Icons.Outlined.Cloud, null)
                                Spacer(Modifier.width(8.dp))
                                Text(str(R.string.open_cloud))
                            }
                        }
                    }
                }
            }

            // storage: GitHub or MEGA, and the backup password
            item {
                Section(Icons.Outlined.Cloud, str(R.string.storage)) {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        listOf("github" to R.string.storage_github, "mega" to R.string.storage_mega).forEachIndexed { i, (id, label) ->
                            SegmentedButton(
                                selected = storage == id,
                                onClick = {
                                    storage = id
                                    prefs.storage = id
                                    SyncService.restart(context)
                                },
                                shape = SegmentedButtonDefaults.itemShape(i, 2),
                            ) { Text(str(label)) }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    if (storage == "github") {
                        OutlinedTextField(
                            value = repo, onValueChange = { repo = it; prefs.repo = it },
                            label = { Text(str(R.string.repo)) }, placeholder = { Text("user/backups") },
                            singleLine = true, modifier = Modifier.fillMaxWidth(),
                            supportingText = { Text(str(R.string.repo_hint)) },
                        )
                        Spacer(Modifier.height(4.dp))
                        SecretField(
                            value = token, onChange = { token = it; prefs.token = it }, label = str(R.string.token),
                            icon = Icons.Outlined.Key, shown = showToken, onToggle = { showToken = !showToken },
                            hint = str(R.string.token_hint),
                        )
                        TextButton(onClick = {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/settings/personal-access-tokens/new")))
                        }) { Text(str(R.string.create_token)) }
                    } else {
                        val session = megaSession
                        if (session != null) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(str(R.string.mega_logged_in, session.email), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                                TextButton(onClick = {
                                    prefs.megaSession = ""
                                    megaSession = null
                                }) { Text(str(R.string.mega_logout)) }
                            }
                        } else {
                            OutlinedTextField(
                                value = megaEmail, onValueChange = { megaEmail = it },
                                label = { Text(str(R.string.mega_email)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                            )
                            Spacer(Modifier.height(8.dp))
                            SecretField(
                                value = megaPassword, onChange = { megaPassword = it }, label = str(R.string.mega_password),
                                icon = Icons.Outlined.Key, shown = showMegaPassword, onToggle = { showMegaPassword = !showMegaPassword },
                                hint = "",
                            )
                            Button(
                                onClick = { megaLogin(null) },
                                enabled = megaEmail.contains('@') && megaPassword.isNotEmpty() && !working,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(str(R.string.mega_login)) }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(str(R.string.mega_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider()
                    Spacer(Modifier.height(12.dp))
                    SecretField(
                        value = password, onChange = { password = it; prefs.password = it }, label = str(R.string.password),
                        icon = Icons.Outlined.Password, shown = showPassword, onToggle = { showPassword = !showPassword },
                        hint = if (password.isEmpty()) str(R.string.password_empty)
                        else str(R.string.password_set),
                    )
                }
            }

            // activity log
            if (SyncLog.lines.isNotEmpty()) {
                item {
                    Section(null, str(R.string.log)) {
                        SyncLog.lines.take(30).forEachIndexed { i, line ->
                            if (i > 0) HorizontalDivider(Modifier.padding(vertical = 6.dp))
                            Text(
                                line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }

    LaunchedEffect(configured, filesAccess) {
        if (configured && filesAccess) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            SyncService.start(context)
        }
    }
}

@Composable
private fun SecretField(
    value: String, onChange: (String) -> Unit, label: String, icon: ImageVector,
    shown: Boolean, onToggle: () -> Unit, hint: String,
) {
    OutlinedTextField(
        value = value, onValueChange = onChange,
        label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        leadingIcon = { Icon(icon, null) },
        trailingIcon = {
            IconButton(onClick = onToggle) {
                Icon(if (shown) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, str(R.string.show))
            }
        },
        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        supportingText = { Text(hint) },
    )
}

@Composable
private fun CodeDialog(onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var value by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.Lock, null) },
        title = { Text(str(R.string.mega_2fa_title)) },
        text = {
            Column {
                Text(str(R.string.mega_2fa_text))
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = value, onValueChange = { v -> value = v.filter { it.isDigit() }.take(6) },
                    label = { Text(str(R.string.mega_code)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(value) }, enabled = value.length == 6) { Text(str(R.string.mega_login)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(str(R.string.cancel)) } },
    )
}

@Composable
private fun Section(icon: ImageVector?, title: String, content: @Composable () -> Unit) {
    Card(
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (icon != null) {
                    Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(12.dp))
                }
                Text(title, style = MaterialTheme.typography.titleMedium)
            }
            Spacer(Modifier.height(16.dp))
            content()
        }
    }
}
