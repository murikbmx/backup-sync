package io.github.murikbmx.backupsync

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The backup folder in the root of the shared storage */
val backupDir: File get() = File(Environment.getExternalStorageDirectory(), "Backups")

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

private class Prefs(context: Context) {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    var token: String
        get() = p.getString("token", "") ?: ""
        set(v) = p.edit().putString("token", v.trim()).apply()
    var repo: String
        get() = p.getString("repo", "") ?: ""
        set(v) = p.edit().putString("repo", v.trim().removePrefix("https://github.com/").trim('/')).apply()
    var withContacts: Boolean
        get() = p.getBoolean("contacts", true)
        set(v) = p.edit().putBoolean("contacts", v).apply()
    var lastSync: String
        get() = p.getString("last", "") ?: ""
        set(v) = p.edit().putString("last", v).apply()
}

private fun hasFilesAccess() = Environment.isExternalStorageManager()

private fun now(): String = SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(Date())

private fun sizeText(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> "%.1f ГБ".format(bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024L * 1024 -> "%.1f МБ".format(bytes / 1024.0 / 1024)
    bytes >= 1024 -> "%.0f КБ".format(bytes / 1024.0)
    else -> "$bytes Б"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun App() {
    val context = LocalContext.current
    val prefs = remember { Prefs(context) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    var filesAccess by remember { mutableStateOf(hasFilesAccess()) }
    var fileCount by remember { mutableIntStateOf(0) }
    var folderSize by remember { mutableLongStateOf(0L) }
    var busy by remember { mutableStateOf<String?>(null) }
    var withContacts by remember { mutableStateOf(prefs.withContacts) }
    var lastSync by remember { mutableStateOf(prefs.lastSync) }
    var token by remember { mutableStateOf(prefs.token) }
    var repo by remember { mutableStateOf(prefs.repo) }
    var showToken by remember { mutableStateOf(false) }
    val log = remember { mutableStateListOf<String>() }
    val configured = token.isNotBlank() && repo.contains('/')

    fun refresh() {
        filesAccess = hasFilesAccess()
        if (filesAccess) {
            backupDir.mkdirs()
            val files = GitHub.localFiles(backupDir).values
            fileCount = files.size
            folderSize = files.sumOf { it.length() }
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh() }

    fun addLog(line: String) {
        scope.launch(Dispatchers.Main) {
            log.add(0, line)
            if (log.size > 200) log.removeRange(200, log.size)
        }
    }

    fun run(title: String, block: suspend () -> String) {
        if (busy != null) return
        busy = title
        scope.launch {
            val result = try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: Exception) {
                "Ошибка: ${e.message ?: e.javaClass.simpleName}"
            }
            addLog(result)
            busy = null
            refresh()
            snackbar.showSnackbar(result)
        }
    }

    fun upload() = run("Выгрузка на GitHub") {
        if (withContacts && ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            val n = Contacts.export(context, File(backupDir, Contacts.FILE_NAME))
            addLog("Контакты сохранены: $n")
        }
        val n = GitHub(prefs.token, prefs.repo).upload(backupDir, "Backup from ${Build.MODEL}, ${now()}", ::addLog)
        val t = now()
        prefs.lastSync = "↑ $t"
        withContext(Dispatchers.Main) { lastSync = prefs.lastSync }
        if (n == 0) "На GitHub уже всё актуально" else "Выгружено файлов: $n"
    }

    fun download() = run("Загрузка с GitHub") {
        backupDir.mkdirs()
        val n = GitHub(prefs.token, prefs.repo).download(backupDir, ::addLog)
        prefs.lastSync = "↓ ${now()}"
        withContext(Dispatchers.Main) { lastSync = prefs.lastSync }
        if (n == 0) "В папке уже всё актуально" else "Скачано файлов: $n"
    }

    val contactsPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) {
            withContacts = false
            prefs.withContacts = false
            scope.launch { snackbar.showSnackbar("Без доступа к контактам они не сохраняются") }
        }
    }

    fun restoreContacts() {
        val file = File(backupDir, Contacts.FILE_NAME)
        if (!file.isFile) {
            scope.launch { snackbar.showSnackbar("Нет файла ${Contacts.FILE_NAME}: сначала скачайте бэкап с GitHub") }
            return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "text/x-vcard")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { context.startActivity(intent) }
            .onFailure { scope.launch { snackbar.showSnackbar("Не найдено приложение для импорта контактов") } }
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text("Backup Sync") },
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
                AnimatedVisibility(visible = busy != null) {
                    Column {
                        Text(busy ?: "", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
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
                    Column(Modifier.padding(20.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.Folder, null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "Папка Backups", style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                                Text(
                                    if (filesAccess) "${fileCount} файлов · ${sizeText(folderSize)}" else "Нет доступа к памяти",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                        if (lastSync.isNotEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "Последняя синхронизация: $lastSync", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                        Spacer(Modifier.height(20.dp))
                        if (!filesAccess) {
                            Button(
                                onClick = {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                            Uri.parse("package:${context.packageName}"),
                                        )
                                    )
                                },
                                modifier = Modifier.fillMaxWidth().height(56.dp),
                            ) { Text("Дать доступ к файлам") }
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                BigAction(
                                    "Экспорт", Icons.Outlined.CloudUpload,
                                    enabled = configured && busy == null, modifier = Modifier.weight(1f),
                                ) { upload() }
                                BigAction(
                                    "Импорт", Icons.Outlined.CloudDownload,
                                    enabled = configured && busy == null, modifier = Modifier.weight(1f), tonal = true,
                                ) { download() }
                            }
                            if (!configured) {
                                Spacer(Modifier.height(10.dp))
                                Text(
                                    "Укажите репозиторий и токен ниже",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                    }
                }
            }

            // contacts
            item {
                Section(Icons.Outlined.Contacts, "Контакты") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Сохранять при экспорте", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "в ${Contacts.FILE_NAME} в папке Backups",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = withContacts, onCheckedChange = { on ->
                            withContacts = on
                            prefs.withContacts = on
                            if (on && ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                                contactsPermission.launch(Manifest.permission.READ_CONTACTS)
                            }
                        })
                    }
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(onClick = { restoreContacts() }, modifier = Modifier.fillMaxWidth()) {
                        Text("Восстановить контакты из файла")
                    }
                }
            }

            // GitHub settings
            item {
                Section(Icons.Outlined.Lock, "GitHub") {
                    OutlinedTextField(
                        value = repo, onValueChange = { repo = it; prefs.repo = it },
                        label = { Text("Репозиторий") }, placeholder = { Text("user/backups") },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                        supportingText = { Text("Лучше приватный: бэкапы видны всем, у кого есть доступ") },
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = token, onValueChange = { token = it; prefs.token = it },
                        label = { Text("Токен") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        leadingIcon = { Icon(Icons.Outlined.Key, null) },
                        trailingIcon = {
                            IconButton(onClick = { showToken = !showToken }) {
                                Icon(if (showToken) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, "Показать")
                            }
                        },
                        visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        supportingText = { Text("Fine-grained токен: только этот репозиторий, Contents — Read and write") },
                    )
                    TextButtonLink("Создать токен на GitHub") {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/settings/personal-access-tokens/new"))
                        )
                    }
                }
            }

            // activity log
            if (log.isNotEmpty()) {
                item {
                    Section(null, "Журнал") {
                        log.take(30).forEachIndexed { i, line ->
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
    }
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

@Composable
private fun TextButtonLink(text: String, onClick: () -> Unit) {
    androidx.compose.material3.TextButton(onClick = onClick, contentPadding = ButtonDefaults.TextButtonContentPadding) {
        Text(text)
    }
}
