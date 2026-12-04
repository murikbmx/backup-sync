package io.github.murikbmx.backupsync.desktop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.CloudUpload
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
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import io.github.murikbmx.backupsync.core.GitHubException
import io.github.murikbmx.backupsync.core.GitHubStorage
import io.github.murikbmx.backupsync.core.Mega
import io.github.murikbmx.backupsync.core.MegaException
import io.github.murikbmx.backupsync.core.MegaStorage
import io.github.murikbmx.backupsync.core.Storage
import io.github.murikbmx.backupsync.core.SyncEngine
import io.github.murikbmx.backupsync.core.Texts
import io.github.murikbmx.backupsync.core.WrongPasswordException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.io.File
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.swing.JFileChooser

/** State shared by the window, the tray and the auto sync loop */
object AppState {
    val log = mutableStateListOf<String>()
    val busy = mutableStateOf<String?>(null)
    val lastSync = mutableStateOf(Config.lastSync)
    val folder = mutableStateOf(Config.folder)

    fun add(line: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        javax.swing.SwingUtilities.invokeLater {
            log.add(0, "$stamp  $line")
            if (log.size > 200) log.removeRange(200, log.size)
        }
    }

    private fun now(): String = SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(Date())
    /** The subfolder this computer uploads: Windows or Linux */
    val platform = if (System.getProperty("os.name").startsWith("Windows")) "Windows" else "Linux"

    private fun engine() = SyncEngine(folder.value, platform, Config.dir) { add(it) }

    fun prepare() = engine().prepare()
    private fun storage(): Storage {
        if (!Config.configured) throw GitHubException(s("no_repo"))
        if (Config.storage == "mega") {
            val session = Mega.Session.decode(Config.megaSession)!!
            return MegaStorage(Mega(session), session.email)
        }
        return GitHubStorage(Config.token, Config.repo)
    }

    /** Throws a MegaException with code -26 when the 2FA code is needed */
    fun megaLogin(email: String, password: String, code: String?) {
        busy.value = s("signing_in")
        try {
            Config.megaSession = Mega().login(email, password, code).encode()
        } finally {
            busy.value = null
        }
    }
    private val host = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("PC")

    fun localFiles(): Map<String, File> = engine().localFiles()

    fun upload(auto: Boolean = false): Int {
        busy.value = s(if (auto) "auto_sync" else "uploading")
        try {
            if (localFiles().isEmpty()) {
                if (!auto) add(s("folder_empty", File(folder.value, platform).path))
                return 0
            }
            val n = engine().upload(storage(), Config.password, "Backup from $host, ${now()}")
            finish("↑ ${now()}")
            return n
        } finally {
            busy.value = null
        }
    }

    fun isEncrypted() = engine().isEncrypted(storage())

    fun download(password: String?, platforms: Set<String>): Int {
        busy.value = s("importing")
        try {
            val n = engine().download(storage(), password, platforms)
            finish("↓ ${now()}")
            return n
        } finally {
            busy.value = null
        }
    }

    private fun finish(text: String) {
        Config.lastSync = text
        lastSync.value = text
    }
}

/** Auto sync while the app runs: polls the folder every 10 s ("right after a change") or uploads every N minutes */
object AutoSync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: kotlinx.coroutines.Job? = null

    private fun snapshot(): Map<String, Pair<Long, Long>> =
        AppState.localFiles().mapValues { (_, f) -> f.length() to f.lastModified() }

    fun restart() {
        job?.cancel()
        job = null
        if (!Config.autoSync) return
        val interval = Config.interval
        job = scope.launch {
            if (interval == 0) {
                var last = runCatching { snapshot() }.getOrDefault(emptyMap())
                var lastFull = 0L
                var pending = true // catch up with what changed while the app was closed
                var retryAt = 0L
                while (true) {
                    delay(10_000)
                    val now = System.currentTimeMillis()
                    val snap = runCatching { snapshot() }.getOrDefault(last)
                    val changed = snap != last
                    last = snap
                    if (changed) { pending = true; continue } // wait until the folder is quiet for 10 s
                    if (now - lastFull > 60 * 60_000L) pending = true
                    if (pending && now >= retryAt) {
                        retryAt = if (run()) 0L else now + 5 * 60_000L
                        if (retryAt == 0L) { pending = false; lastFull = now }
                    }
                }
            } else {
                while (true) {
                    if (!run()) {
                        delay(5 * 60_000L)
                        continue
                    }
                    delay(interval * 60_000L)
                }
            }
        }
    }

    /** One upload; false on an error (retried later) */
    private fun run(): Boolean {
        if (!Config.configured) return true
        return try {
            val n = AppState.upload(auto = true)
            if (n > 0) AppState.add(s("auto_uploaded", n))
            true
        } catch (e: Exception) {
            val msg = if (e is WrongPasswordException) s("password_mismatch") else e.message ?: e.javaClass.simpleName
            AppState.add(s("auto_error", msg))
            false
        }
    }
}

val INTERVALS = listOf(0, 15, 30, 60, 180, 360, 720, 1440)

fun intervalText(minutes: Int): String = when {
    minutes == 0 -> s("interval_now")
    minutes < 60 -> s("interval_min", minutes)
    minutes == 60 -> s("interval_hour")
    minutes == 1440 -> s("interval_day")
    else -> s("interval_hours", minutes / 60)
}

private fun sizeText(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> s("size_gb", bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024L * 1024 -> s("size_mb", bytes / 1024.0 / 1024)
    bytes >= 1024 -> s("size_kb", bytes / 1024.0)
    else -> s("size_b", bytes)
}

private fun errorText(e: Throwable): String = when (e) {
    is WrongPasswordException -> s("wrong_password")
    else -> s("error", e.message ?: e.javaClass.simpleName)
}

private fun openFolder(dir: File) {
    dir.mkdirs()
    runCatching { Desktop.getDesktop().open(dir) }
        .onFailure { runCatching { ProcessBuilder("xdg-open", dir.path).start() } }
}

private val Blue = Color(0xFF1F6FEB)

private fun colors(dark: Boolean): ColorScheme = if (dark) {
    darkColorScheme(
        primary = Color(0xFFA8C7FF), onPrimary = Color(0xFF002F65),
        primaryContainer = Color(0xFF00458E), onPrimaryContainer = Color(0xFFD6E3FF),
        secondaryContainer = Color(0xFF3E4759), onSecondaryContainer = Color(0xFFDAE2F9),
    )
} else {
    lightColorScheme(
        primary = Blue, onPrimary = Color.White,
        primaryContainer = Color(0xFFD6E3FF), onPrimaryContainer = Color(0xFF001B3E),
        secondaryContainer = Color(0xFFDAE2F9), onSecondaryContainer = Color(0xFF131C2B),
    )
}

fun main(args: Array<String>) {
    Texts.provider = { key, args2 -> Strings.get(key, *args2) }
    AutoSync.restart()
    // the drive letter is gone after a reboot: set it again on every start
    if (SystemIntegration.isWindows && Config.driveLetter.isNotEmpty()) {
        Thread { SystemIntegration.mapDrive(Config.driveLetter, Config.folder) }.start()
    }
    // started with the system: only the tray icon
    val minimized = "--minimized" in args
    application {
        var visible by remember { mutableStateOf(!minimized) }
        val trayScope = rememberCoroutineScope()
        val icon = painterResource("icon.png")
        Tray(
            icon = icon,
            tooltip = "Backup Sync",
            onAction = { visible = true },
            menu = {
                Item(s("tray_open"), onClick = { visible = true })
                Item(s("tray_export"), onClick = {
                    trayScope.launch(Dispatchers.IO) {
                        runCatching { AppState.upload() }
                            .onSuccess { n -> AppState.add(if (n == 0) s("github_up_to_date") else s("uploaded_n", n)) }
                            .onFailure { AppState.add(errorText(it)) }
                    }
                })
                Separator()
                Item(s("tray_quit"), onClick = ::exitApplication)
            },
        )
        Window(
            onCloseRequest = {
                // with auto sync on, closing the window keeps the app in the tray
                if (Config.autoSync) visible = false else exitApplication()
            },
            visible = visible,
            title = "Backup Sync",
            icon = icon,
            state = rememberWindowState(size = DpSize(560.dp, 860.dp)),
        ) {
            MaterialTheme(colorScheme = colors(isSystemInDarkTheme())) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    App()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun App() {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val busy by AppState.busy
    val lastSync by AppState.lastSync
    var folder by AppState.folder
    var fileCount by remember { mutableIntStateOf(0) }
    var folderSize by remember { mutableLongStateOf(0L) }
    var autoSync by remember { mutableStateOf(Config.autoSync) }
    var interval by remember { mutableIntStateOf(Config.interval) }
    var token by remember { mutableStateOf(Config.token) }
    var repo by remember { mutableStateOf(Config.repo) }
    var password by remember { mutableStateOf(Config.password) }
    var showToken by remember { mutableStateOf(false) }
    var showPassword by remember { mutableStateOf(false) }
    var driveLetter by remember { mutableStateOf(Config.driveLetter) }
    var autostart by remember { mutableStateOf(Config.autostart) }
    var askImport by remember { mutableStateOf(false) }
    var importEncrypted by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var storage by remember { mutableStateOf(Config.storage) }
    var megaSession by remember { mutableStateOf(Mega.Session.decode(Config.megaSession)) }
    var megaEmail by remember { mutableStateOf(megaSession?.email ?: "") }
    var megaPassword by remember { mutableStateOf("") }
    var showMegaPassword by remember { mutableStateOf(false) }
    var askCode by remember { mutableStateOf(false) }
    val configured = if (storage == "mega") megaSession != null else token.isNotBlank() && repo.contains('/')

    suspend fun refresh() {
        val files = withContext(Dispatchers.IO) { AppState.prepare(); AppState.localFiles().values.toList() }
        fileCount = files.size
        folderSize = files.sumOf { it.length() }
    }
    LaunchedEffect(folder, lastSync) {
        while (true) {
            refresh()
            delay(5_000)
        }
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
            AppState.add(result)
            working = false
            refresh()
            snackbar.showSnackbar(result)
        }
    }

    fun upload() = run {
        val n = AppState.upload()
        if (n == 0) s("github_up_to_date") else s("uploaded_n", n)
    }

    fun download(pass: String?, platforms: Set<String>) = run {
        val n = AppState.download(pass, platforms)
        if (n == 0) s("folder_up_to_date") else s("downloaded_n", n)
    }

    fun startImport() {
        if (working) return
        working = true
        scope.launch {
            val encrypted = try {
                withContext(Dispatchers.IO) { AppState.isEncrypted() }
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

    fun chooseFolder() {
        val chooser = JFileChooser(folder.parentFile).apply {
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            dialogTitle = s("choose_folder")
            selectedFile = folder
        }
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
            folder = chooser.selectedFile
            Config.folder = chooser.selectedFile
            AutoSync.restart()
            if (driveLetter.isNotEmpty()) {
                val letter = driveLetter
                scope.launch(Dispatchers.IO) { SystemIntegration.mapDrive(letter, chooser.selectedFile)?.let { AppState.add(it) } }
            }
        }
    }

    fun megaLogin(code: String?) {
        if (working) return
        working = true
        scope.launch {
            val error = try {
                withContext(Dispatchers.IO) { AppState.megaLogin(megaEmail, megaPassword, code) }
                null
            } catch (e: MegaException) {
                if (e.code == -26) "2fa" else e.message
            } catch (e: Exception) {
                errorText(e)
            }
            working = false
            when (error) {
                null -> {
                    megaSession = Mega.Session.decode(Config.megaSession)
                    megaPassword = ""
                    AppState.add(s("mega_logged_in", megaEmail))
                    AutoSync.restart()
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
            own = AppState.platform, encrypted = importEncrypted,
            onDismiss = { askImport = false },
            onConfirm = { platforms, pass -> askImport = false; download(pass, platforms) },
        )
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Backup Sync", style = MaterialTheme.typography.headlineLarge, modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))

            AnimatedVisibility(visible = busy != null || working) {
                Column {
                    Text(busy ?: s("connecting"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }

            // folder + main actions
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
                            Text(File(folder, AppState.platform).path, style = MaterialTheme.typography.titleMedium, color = on, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(s("folder_stats", Strings.plural("files", fileCount), sizeText(folderSize)), style = MaterialTheme.typography.bodyMedium, color = on)
                        }
                        if (password.isNotEmpty()) Icon(Icons.Outlined.Lock, s("encryption"), tint = on)
                    }
                    if (lastSync.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text(s("last_sync", lastSync), style = MaterialTheme.typography.bodySmall, color = on)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(s("folders_hint", AppState.platform), style = MaterialTheme.typography.bodySmall, color = on)
                    Row {
                        TextButton(onClick = { openFolder(folder) }) { Text(s("open_folder")) }
                        TextButton(onClick = { chooseFolder() }) { Text(s("change_folder")) }
                    }
                    Spacer(Modifier.height(8.dp))
                    val enabled = configured && busy == null && !working
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        BigAction(s("export"), Icons.Outlined.CloudUpload, enabled, Modifier.weight(1f)) { upload() }
                        BigAction(s("import_"), Icons.Outlined.CloudDownload, enabled, Modifier.weight(1f), tonal = true) { startImport() }
                    }
                    if (!configured) {
                        Spacer(Modifier.height(10.dp))
                        Text(s("set_repo"), style = MaterialTheme.typography.bodySmall, color = on)
                    }
                }
            }

            // auto sync
            Section(Icons.Outlined.Sync, s("auto_sync")) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(s("auto_title"), style = MaterialTheme.typography.bodyLarge)
                        Text(s("auto_hint"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(s("tray_hint"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = autoSync, enabled = configured, onCheckedChange = {
                        autoSync = it
                        Config.autoSync = it
                        AutoSync.restart()
                    })
                }
                AnimatedVisibility(visible = autoSync) {
                    Column {
                        Spacer(Modifier.height(12.dp))
                        IntervalPicker(interval) { m ->
                            interval = m
                            Config.interval = m
                            AutoSync.restart()
                        }
                    }
                }
            }

            // system: drive letter (Windows), start with the system
            Section(Icons.Outlined.Computer, s("system")) {
                if (SystemIntegration.isWindows) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(s("drive_letter"), style = MaterialTheme.typography.bodyLarge)
                            if (driveLetter.isNotEmpty()) {
                                Text(s("drive_hint", driveLetter), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(checked = driveLetter.isNotEmpty(), onCheckedChange = { on ->
                            val old = driveLetter
                            scope.launch {
                                // letter to use (or "" when turned off) and an error
                                val (letter, error) = withContext(Dispatchers.IO) {
                                    if (on) {
                                        val l = SystemIntegration.freeLetters(folder).let { if ("B" in it) "B" else it.lastOrNull() }
                                        when {
                                            l == null -> old to s("drive_busy", "?")
                                            else -> SystemIntegration.mapDrive(l, folder)?.let { old to it } ?: (l to null)
                                        }
                                    } else {
                                        SystemIntegration.unmapDrive(old)
                                        "" to null
                                    }
                                }
                                driveLetter = letter
                                Config.driveLetter = letter
                                if (error != null) snackbar.showSnackbar(error)
                            }
                        })
                    }
                    if (driveLetter.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        LetterPicker(driveLetter, folder) { letter ->
                            val old = driveLetter
                            scope.launch {
                                val error = withContext(Dispatchers.IO) {
                                    SystemIntegration.unmapDrive(old)
                                    SystemIntegration.mapDrive(letter, folder)
                                }
                                if (error == null) {
                                    driveLetter = letter
                                } else {
                                    withContext(Dispatchers.IO) { SystemIntegration.mapDrive(old, folder) }
                                    snackbar.showSnackbar(error)
                                }
                                Config.driveLetter = driveLetter
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(s("autostart"), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            if (SystemIntegration.canAutostart) s("autostart_hint") else s("autostart_unavailable"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = autostart, enabled = SystemIntegration.canAutostart, onCheckedChange = { on ->
                        autostart = on
                        Config.autostart = on
                        scope.launch(Dispatchers.IO) { SystemIntegration.setAutostart(on) }
                    })
                }
            }

            // storage: GitHub or MEGA, and the backup password
            Section(Icons.Outlined.Cloud, s("storage")) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf("github" to "storage_github", "mega" to "storage_mega").forEachIndexed { i, (id, label) ->
                        SegmentedButton(
                            selected = storage == id,
                            onClick = { storage = id; Config.storage = id; AutoSync.restart() },
                            shape = SegmentedButtonDefaults.itemShape(i, 2),
                        ) { Text(s(label)) }
                    }
                }
                Spacer(Modifier.height(16.dp))
                if (storage == "github") {
                    OutlinedTextField(
                        value = repo, onValueChange = { repo = it; Config.repo = it },
                        label = { Text(s("repo")) }, placeholder = { Text("user/backups") },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                        supportingText = { Text(s("repo_hint")) },
                    )
                    Spacer(Modifier.height(4.dp))
                    SecretField(token, { token = it; Config.token = it }, s("token"), Icons.Outlined.Key, showToken, { showToken = !showToken }, s("token_hint"))
                    TextButton(onClick = {
                        runCatching { Desktop.getDesktop().browse(java.net.URI("https://github.com/settings/personal-access-tokens/new")) }
                    }) { Text(s("create_token")) }
                } else {
                    val session = megaSession
                    if (session != null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(s("mega_logged_in", session.email), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                            TextButton(onClick = { Config.megaSession = ""; megaSession = null }) { Text(s("mega_logout")) }
                        }
                    } else {
                        OutlinedTextField(
                            value = megaEmail, onValueChange = { megaEmail = it },
                            label = { Text(s("mega_email")) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        SecretField(megaPassword, { megaPassword = it }, s("mega_password"), Icons.Outlined.Key, showMegaPassword, { showMegaPassword = !showMegaPassword }, "")
                        Button(
                            onClick = { megaLogin(null) },
                            enabled = megaEmail.contains('@') && megaPassword.isNotEmpty() && !working,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(s("mega_login")) }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(s("mega_hint"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(Modifier.height(12.dp))
                SecretField(
                    password, { password = it; Config.password = it }, s("password"), Icons.Outlined.Password, showPassword,
                    { showPassword = !showPassword }, if (password.isEmpty()) s("password_empty") else s("password_set"),
                )
                Spacer(Modifier.height(8.dp))
                Text(s("desktop_contacts_hint"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(4.dp))
                Text(s("config_hint", Config.dir.path), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            // activity log
            if (AppState.log.isNotEmpty()) {
                Section(null, s("log")) {
                    AppState.log.take(30).forEachIndexed { i, line ->
                        if (i > 0) HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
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
                    Text(s("interval"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                    Text(intervalText(minutes), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSecondaryContainer)
                }
                Icon(Icons.Outlined.ExpandMore, null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (m in INTERVALS) {
                DropdownMenuItem(text = { Text(intervalText(m)) }, onClick = { open = false; onPick(m) })
            }
        }
    }
}

@Composable
private fun LetterPicker(letter: String, folder: File, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var letters by remember { mutableStateOf(listOf<String>()) }
    Box {
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
            modifier = Modifier.fillMaxWidth().clickable {
                letters = SystemIntegration.freeLetters(folder)
                open = true
            },
        ) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(s("drive_letter"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                    Text("$letter:", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSecondaryContainer)
                }
                Icon(Icons.Outlined.ExpandMore, null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (l in letters) {
                DropdownMenuItem(text = { Text("$l:") }, onClick = { open = false; if (l != letter) onPick(l) })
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
                Icon(if (shown) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, s("show"))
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
        title = { Text(s("import_title")) },
        text = {
            Column {
                Text(s("import_choose"))
                Spacer(Modifier.height(8.dp))
                for (p in SyncEngine.PLATFORMS) {
                    Row(
                        Modifier.fillMaxWidth().clickable { chosen = if (p in chosen) chosen - p else chosen + p },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = p in chosen, onCheckedChange = { chosen = if (it) chosen + p else chosen - p })
                        Text(if (p == own) "$p (${s("import_own")})" else p)
                    }
                }
                if (encrypted) {
                    Spacer(Modifier.height(12.dp))
                    Text(s("encrypted_text"))
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = value, onValueChange = { value = it }, label = { Text(s("password")) }, singleLine = true,
                        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { shown = !shown }) {
                                Icon(if (shown) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, s("show"))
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
            ) { Text(s("import_")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(s("cancel")) } },
    )
}

@Composable
private fun CodeDialog(onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var value by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.Lock, null) },
        title = { Text(s("mega_2fa_title")) },
        text = {
            Column {
                Text(s("mega_2fa_text"))
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = value, onValueChange = { v -> value = v.filter { it.isDigit() }.take(6) },
                    label = { Text(s("mega_code")) }, singleLine = true,
                )
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(value) }, enabled = value.length == 6) { Text(s("mega_login")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(s("cancel")) } },
    )
}

@Composable
private fun BigAction(text: String, icon: ImageVector, enabled: Boolean, modifier: Modifier = Modifier, tonal: Boolean = false, onClick: () -> Unit) {
    val content: @Composable () -> Unit = {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, Modifier.size(28.dp))
            Spacer(Modifier.height(6.dp))
            Text(text, style = MaterialTheme.typography.titleMedium)
        }
    }
    val m = modifier.height(96.dp)
    val shape = RoundedCornerShape(24.dp)
    if (tonal) FilledTonalButton(onClick = onClick, enabled = enabled, modifier = m, shape = shape) { content() }
    else Button(onClick = onClick, enabled = enabled, modifier = m, shape = shape) { content() }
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
