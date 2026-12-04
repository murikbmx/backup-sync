package io.github.murikbmx.backupsync

import io.github.murikbmx.backupsync.core.Mega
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
    var withContacts by remember { mutableStateOf(prefs.withContacts) }
    var autoSync by remember { mutableStateOf(prefs.autoSync) }
    var interval by remember { mutableIntStateOf(prefs.interval) }
    var token by remember { mutableStateOf(prefs.token) }
    var repo by remember { mutableStateOf(prefs.repo) }
    var password by remember { mutableStateOf(prefs.password) }
    var showToken by remember { mutableStateOf(false) }
    var showPassword by remember { mutableStateOf(false) }
    var askImport by remember { mutableStateOf(false) }
    var importEncrypted by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var storage by remember { mutableStateOf(prefs.storage) }
    var megaSession by remember { mutableStateOf(Mega.Session.decode(prefs.megaSession)) }
    var megaEmail by remember { mutableStateOf(megaSession?.email ?: "") }
    var megaPassword by remember { mutableStateOf("") }
    var showMegaPassword by remember { mutableStateOf(false) }
    var askCode by remember { mutableStateOf(false) }
    val configured = if (storage == "mega") megaSession != null else token.isNotBlank() && repo.contains('/')

    LaunchedEffect(Unit) { if (SyncLog.lastSync.value.isEmpty()) SyncLog.setLast(prefs.lastSync) }

    fun refresh() {
        filesAccess = Sync.hasFilesAccess()
        if (filesAccess) {
            Sync.prepareFolder()
            val files = Sync.localFiles().values
            fileCount = files.size
            folderSize = files.sumOf { it.length() }
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh() }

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

    fun upload() = run {
        val n = Sync.upload(context)
        if (n == 0) str(R.string.github_up_to_date) else str(R.string.uploaded_n, n)
    }

    fun download(pass: String?, platforms: Set<String>) = run {
        val n = Sync.download(context, pass, platforms)
        if (n == 0) str(R.string.folder_up_to_date) else str(R.string.downloaded_n, n)
    }

    // an encrypted backup asks for the password on every import
    fun startImport() {
        if (working) return
        working = true
        scope.launch {
            val encrypted = try {
                withContext(Dispatchers.IO) { Sync.isEncrypted(context) }
            } catch (e: Exception) {
                working = false
                snackbar.showSnackbar(errorText(e))
                return@launch
            }
            working = false
            importEncrypted = encrypted
            askImport = true
        }
    }

    val contactsPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && prefs.autoSync) SyncService.restart(context)
        if (!granted) {
            withContacts = false
            prefs.withContacts = false
            scope.launch { snackbar.showSnackbar(str(R.string.contacts_denied)) }
        }
    }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    fun setAuto(on: Boolean) {
        autoSync = on
        prefs.autoSync = on
        if (on) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            SyncService.start(context)
        } else {
            SyncService.stop(context)
        }
    }

    // contacts already on the phone are skipped, the rest goes to the import of the Contacts app
    fun restoreContacts() {
        val file = File(Sync.ownDir, Contacts.FILE_NAME)
        if (!file.isFile) {
            scope.launch { snackbar.showSnackbar(str(R.string.no_vcf, Contacts.FILE_NAME)) }
            return
        }
        if (working) return
        working = true
        scope.launch {
            val result = try {
                withContext<Pair<File?, Int>>(Dispatchers.IO) {
                    val vcards = file.readText()
                    val canRead = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
                    val filtered = if (canRead) DuplicateFilter.filter(context.contentResolver, vcards) else null
                    if (filtered != null && filtered.imported == 0) return@withContext null to filtered.skipped
                    val out = File(context.cacheDir, "restore.vcf")
                    out.writeText(filtered?.vcards ?: vcards)
                    out to (filtered?.skipped ?: 0)
                }
            } catch (e: Exception) {
                working = false
                snackbar.showSnackbar(errorText(e))
                return@launch
            }
            working = false
            val (out, skipped) = result
            if (out == null) {
                snackbar.showSnackbar(str(R.string.all_contacts_exist))
                return@launch
            }
            if (skipped > 0) SyncLog.add(plural(R.plurals.contacts_skipped, skipped))
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", out)
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "text/x-vcard")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            runCatching { context.startActivity(intent) }
                .onFailure { snackbar.showSnackbar(str(R.string.no_contacts_app)) }
            if (skipped > 0) snackbar.showSnackbar(plural(R.plurals.contacts_skipped, skipped))
        }
    }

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
                    if (prefs.autoSync) SyncService.restart(context)
                }
                "2fa" -> askCode = true
                else -> snackbar.showSnackbar(error)
            }
        }
    }

    if (askCode) {
        CodeDialog(onDismiss = { askCode = false }, onConfirm = { c -> askCode = false; megaLogin(c) })
    }

    if (askImport) {
        ImportDialog(
            own = Sync.PLATFORM, encrypted = importEncrypted,
            onDismiss = { askImport = false },
            onConfirm = { platforms, pass -> askImport = false; download(pass, platforms) },
        )
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = { LargeTopAppBar(title = { Text("Backup Sync") }, scrollBehavior = scroll) },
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
                        Text(busy ?: str(R.string.connecting), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(Modifier.fillMaxWidth())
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
                                Text(str(R.string.folder_title, "${Sync.FOLDER}/${Sync.PLATFORM}"), style = MaterialTheme.typography.titleMedium, color = on)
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
                            str(R.string.folders_hint, "${Sync.FOLDER}/${Sync.PLATFORM}"),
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
                        } else {
                            val enabled = configured && busy == null && !working
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                BigAction(str(R.string.export), Icons.Outlined.CloudUpload, enabled, Modifier.weight(1f)) { upload() }
                                BigAction(str(R.string.import_), Icons.Outlined.CloudDownload, enabled, Modifier.weight(1f), tonal = true) { startImport() }
                            }
                            if (!configured) {
                                Spacer(Modifier.height(10.dp))
                                Text(str(R.string.set_repo), style = MaterialTheme.typography.bodySmall, color = on)
                            }
                        }
                    }
                }
            }

            // auto sync
            item {
                Section(Icons.Outlined.Sync, str(R.string.auto_sync)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(str(R.string.auto_title), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                str(R.string.auto_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(checked = autoSync, enabled = configured && filesAccess, onCheckedChange = { setAuto(it) })
                    }
                    AnimatedVisibility(visible = autoSync) {
                        Column {
                            Spacer(Modifier.height(12.dp))
                            IntervalPicker(interval) { m ->
                                interval = m
                                prefs.interval = m
                                if (autoSync) SyncService.restart(context)
                            }
                        }
                    }
                }
            }

            // contacts
            item {
                Section(Icons.Outlined.Contacts, str(R.string.contacts)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(str(R.string.contacts_title), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                str(R.string.contacts_hint, Contacts.FILE_NAME, "${Sync.FOLDER}/${Sync.PLATFORM}"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = withContacts, onCheckedChange = { on ->
                            withContacts = on
                            prefs.withContacts = on
                            if (autoSync) SyncService.restart(context) // start or stop watching the contacts
                            if (on && ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                                contactsPermission.launch(Manifest.permission.READ_CONTACTS)
                            }
                        })
                    }
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(onClick = { restoreContacts() }, modifier = Modifier.fillMaxWidth()) {
                        Text(str(R.string.restore_contacts))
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
                                    if (prefs.autoSync) SyncService.restart(context)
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

    LaunchedEffect(Unit) {
        if (withContacts && ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            contactsPermission.launch(Manifest.permission.READ_CONTACTS)
        }
        if (prefs.autoSync) SyncService.start(context)
    }
}

@Composable
private fun IntervalPicker(minutes: Int, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
            modifier = Modifier.fillMaxWidth().clickable { open = true },
        ) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(str(R.string.interval), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                    Text(SyncService.intervalText(minutes), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSecondaryContainer)
                }
                Icon(Icons.Outlined.ExpandMore, null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (m in SyncService.INTERVALS) {
                DropdownMenuItem(
                    text = { Text(SyncService.intervalText(m)) },
                    onClick = {
                        open = false
                        onPick(m)
                    },
                )
            }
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
private fun ImportDialog(own: String, encrypted: Boolean, onDismiss: () -> Unit, onConfirm: (Set<String>, String?) -> Unit) {
    var chosen by remember { mutableStateOf(setOf(own)) }
    var value by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.CloudDownload, null) },
        title = { Text(str(R.string.import_title)) },
        text = {
            Column {
                Text(str(R.string.import_choose))
                Spacer(Modifier.height(8.dp))
                for (p in SyncEngine.PLATFORMS) {
                    Row(
                        Modifier.fillMaxWidth().clickable { chosen = if (p in chosen) chosen - p else chosen + p },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = p in chosen, onCheckedChange = { chosen = if (it) chosen + p else chosen - p })
                        Text(if (p == own) "$p (${str(R.string.import_own)})" else p)
                    }
                }
                if (encrypted) {
                    Spacer(Modifier.height(12.dp))
                    Text(str(R.string.encrypted_text))
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = value, onValueChange = { value = it }, label = { Text(str(R.string.password)) }, singleLine = true,
                        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { shown = !shown }) {
                                Icon(if (shown) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, str(R.string.show))
                            }
                        },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(chosen, if (encrypted) value else null) },
                enabled = chosen.isNotEmpty() && (!encrypted || value.isNotEmpty()),
            ) { Text(str(R.string.import_)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(str(R.string.cancel)) } },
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
private fun BigAction(
    text: String, icon: ImageVector, enabled: Boolean, modifier: Modifier = Modifier,
    tonal: Boolean = false, onClick: () -> Unit,
) {
    val content: @Composable () -> Unit = {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, Modifier.size(28.dp))
            Spacer(Modifier.height(6.dp))
            Text(text, style = MaterialTheme.typography.titleMedium)
        }
    }
    val m = modifier.height(96.dp)
    val shape = RoundedCornerShape(24.dp)
    if (tonal) {
        FilledTonalButton(onClick = onClick, enabled = enabled, modifier = m, shape = shape) { content() }
    } else {
        Button(onClick = onClick, enabled = enabled, modifier = m, shape = shape) { content() }
    }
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
