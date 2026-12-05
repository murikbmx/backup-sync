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
import androidx.compose.material.icons.outlined.SystemUpdate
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
import io.github.murikbmx.backupsync.core.MegaWatch
import io.github.murikbmx.backupsync.core.Storage
import io.github.murikbmx.backupsync.core.SyncEngine
import io.github.murikbmx.backupsync.core.Updates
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

    private fun engine() = SyncEngine(folder.value, platform, Config.dir) { add(it) }.apply {
        // a big file: its percentage in the status line
        progress = { what, done, total -> busy.value = if (done >= total) null else "$what  ${done * 100 / total}%" }
        // a cancelled upload: the file goes to the Recycle Bin (Windows) or the trash (Linux), not away for good
        discard = { toSystemTrash(it) }
    }

    /** Moves [file] to the trash of the system; deletes it only if the system has no trash */
    private fun toSystemTrash(file: File) {
        val desktop = runCatching { Desktop.getDesktop() }.getOrNull()
        if (desktop != null && desktop.isSupported(Desktop.Action.MOVE_TO_TRASH) && desktop.moveToTrash(file)) return
        if (platform == "Linux") {
            val ok = runCatching { ProcessBuilder("gio", "trash", file.absolutePath).start().waitFor() == 0 }.getOrDefault(false)
            if (ok && !file.exists()) return
        }
        if (file.exists() && !file.delete()) throw java.io.IOException(s("cant_write", file.path))
    }

    /** Stops the upload shown in the status line; the file goes to the trash of the system */
    fun cancelUpload() {
        val path = SyncEngine.sendingNow ?: return
        SyncEngine.cancelUpload(path)
    }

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
            if (engine().nothingToUpload()) {
                if (!auto) add(s("folder_empty", folder.value.path))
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

    /** Placeholders for the other systems' files, updates of downloaded ones */
    fun refresh(): Int = engine().refresh(storage(), Config.password)

    /** The backup path ("Android/a.txt") of a placeholder or a downloaded file of another system; null for others */
    fun cloudPath(file: File): String? = engine().cloudPath(file)

    fun info(path: String): SyncEngine.CloudFile? = engine().info(storage(), path)

    fun fetch(path: String): File = engine().fetch(storage(), Config.password, path)

    fun freeUp(path: String) = engine().freeUp(storage(), path)

    fun delete(path: String) = engine().delete(storage(), path, "Deleted on $host: $path")

    fun folderInfo(path: String): SyncEngine.FolderInfo = engine().folderInfo(storage(), path)

    fun fetchFolder(path: String): Int = engine().fetchFolder(storage(), Config.password, path)

    fun freeUpFolder(path: String): Pair<Int, Int> = engine().freeUpFolder(storage(), path)

    fun deleteFolder(path: String) = engine().deleteFolder(storage(), path, "Deleted on $host: $path/")

    fun emptyFolders(): Set<String> = engine().emptyFolders()

    fun trash(): List<SyncEngine.TrashItem> = engine().trash(storage())

    /** Puts files of the trash back where they were and downloads them */
    fun restore(ids: Collection<String>): Int = engine().restore(storage(), Config.password, ids, "Restored on $host")

    /** Deletes files of the trash for good; all of it if [ids] is null */
    fun purge(ids: Collection<String>?): Int = engine().purge(storage(), ids, "Trash emptied on $host")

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

    // -------------------- new versions --------------------

    /** The installed version (set by jpackage); null when run from Gradle */
    val version: String? = System.getProperty("jpackage.app-version")

    /** A newer release than this one, once found */
    val update = mutableStateOf<Updates.Release?>(null)

    /** Looks for a new version now and then (every hour) */
    fun watchUpdates(scope: CoroutineScope) {
        version ?: return
        scope.launch(Dispatchers.IO) {
            while (true) {
                checkUpdate()
                delay(60 * 60_000L)
            }
        }
    }

    /** Looks for a new version now; returns what to tell when there is none (the button), null when one is found */
    fun checkUpdate(): String? {
        val current = version ?: return null
        val r = Updates.latest(installerEnding()) ?: return s("update_check_failed")
        if (!Updates.newer(r.version, current)) return s("update_latest", current)
        if (update.value?.version != r.version) {
            update.value = r
            add(s("update_available", r.version))
        }
        return null
    }

    /** The end of this system's installer name in a release */
    private fun installerEnding() = when {
        SystemIntegration.isWindows -> "-windows-x64.msi"
        File("/usr/bin/apt-get").exists() -> "-linux-amd64.deb"
        else -> "-linux-x86_64.rpm"
    }

    /**
     * Downloads the new version and starts its installer: Linux asks for the password (pkexec) and installs the
     * package, which closes this app and starts the new one; Windows opens the msi, which does the same.
     */
    fun installUpdate(r: Updates.Release): String {
        val windows = SystemIntegration.isWindows
        val (name, url) = r.file(installerEnding()) ?: throw java.io.IOException(s("update_no_file"))
        val file = File(System.getProperty("java.io.tmpdir"), name)
        val title = s("update_downloading", r.version)
        busy.value = title
        try {
            Updates.download(url, file) { done, total -> busy.value = if (total > 0) "$title  ${done * 100 / total}%" else title }
        } finally {
            busy.value = null
        }
        val discard = ProcessBuilder.Redirect.DISCARD
        if (windows) {
            // the app quits first, so the installer finds none of its files in use
            if (SystemIntegration.installMsiThenRestart(file)) {
                SingleInstance.release()
                kotlin.system.exitProcess(0)
            }
            ProcessBuilder("msiexec", "/i", file.absolutePath).redirectOutput(discard).redirectError(discard).start()
            return s("update_started", r.version)
        }
        val cmd = if (File("/usr/bin/apt-get").exists()) listOf("pkexec", "apt-get", "install", "-y", file.absolutePath)
        else listOf("pkexec", "rpm", "-U", file.absolutePath)
        val ok = runCatching { ProcessBuilder(cmd).redirectOutput(discard).redirectError(discard).start().waitFor() == 0 }.getOrDefault(false)
        if (!ok) {
            // no pkexec, or the password window was closed: the system installer then
            runCatching { ProcessBuilder("xdg-open", file.absolutePath).redirectOutput(discard).redirectError(discard).start() }
        }
        return s("update_started", r.version)
    }
}

/**
 * Always on while a storage is set: the own subfolder is checked every second and a change goes to the
 * storage once the folder has been quiet for 2 s; the files of the other systems show up as placeholders
 * (checked every minute: the storage cannot tell the computer about changes by itself).
 */
object AutoSync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: kotlinx.coroutines.Job? = null
    @Volatile private var refreshWanted = true

    /** Files of the own subfolder with size and time, and its empty folders: a change means an upload */
    private fun snapshot(): Map<String, Pair<Long, Long>> =
        AppState.localFiles().mapValues { (_, f) -> f.length() to f.lastModified() } +
            AppState.emptyFolders().associateWith { 0L to 0L }

    /** Checks the other systems' files at once (the window was opened, the settings changed) */
    fun refreshNow() {
        refreshWanted = true
    }

    private var watch: MegaWatch? = null

    fun restart() {
        job?.cancel()
        refreshWanted = true
        // MEGA tells about changes at once; GitHub is asked every 20 s (unchanged answers cost nothing)
        watch?.stop()
        watch = null
        val mega = if (Config.storage == "mega") Mega.Session.decode(Config.megaSession) else null
        if (mega != null) watch = MegaWatch(mega) { refreshNow() }.also { it.start() }
        val refreshEvery = if (mega != null) 5 * 60_000L else 20_000L
        job = scope.launch {
            var last = emptyMap<String, Pair<Long, Long>>()
            var pending = false
            var changedAt = 0L
            var retryAt = 0L
            var refreshedAt = 0L
            while (true) {
                if (Config.configured) {
                    val now = System.currentTimeMillis()
                    val snap = runCatching { snapshot() }.getOrDefault(last)
                    if (snap != last) {
                        last = snap
                        pending = true
                        changedAt = now
                    }
                    if (pending && now - changedAt >= QUIET_MS && now >= retryAt) {
                        if (upload()) pending = false else retryAt = now + RETRY_MS
                    }
                    if (refreshWanted || now - refreshedAt >= refreshEvery) {
                        refreshWanted = false
                        refreshedAt = now
                        refresh()
                    }
                }
                delay(1_000)
            }
        }
    }

    /** False on an error (retried later) */
    private fun upload(): Boolean = try {
        val n = AppState.upload(auto = true)
        if (n > 0) AppState.add(s("auto_uploaded", n))
        true
    } catch (e: Exception) {
        fail(e)
        false
    }

    private fun refresh() {
        try {
            AppState.refresh()
        } catch (e: Exception) {
            fail(e)
        }
    }

    private fun fail(e: Exception) {
        val msg = if (e is WrongPasswordException) s("password_mismatch") else e.message ?: e.javaClass.simpleName
        AppState.add(s("auto_error", msg))
    }

    private const val QUIET_MS = 2_000L
    private const val RETRY_MS = 60_000L
}

val INTERVALS = listOf(0, 15, 30, 60, 180, 360, 720, 1440)

fun intervalText(minutes: Int): String = when {
    minutes == 0 -> s("interval_now")
    minutes < 60 -> s("interval_min", minutes)
    minutes == 60 -> s("interval_hour")
    minutes == 1440 -> s("interval_day")
    else -> s("interval_hours", minutes / 60)
}

internal fun sizeText(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> s("size_gb", bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024L * 1024 -> s("size_mb", bytes / 1024.0 / 1024)
    bytes >= 1024 -> s("size_kb", bytes / 1024.0)
    else -> s("size_b", bytes)
}

internal fun errorText(e: Throwable): String = when (e) {
    is WrongPasswordException -> s("wrong_password")
    else -> s("error", e.message ?: e.javaClass.simpleName)
}

private fun openFolder(dir: File) {
    dir.mkdirs()
    runCatching { Desktop.getDesktop().open(dir) }
        .onFailure { runCatching { ProcessBuilder("xdg-open", dir.path).start() } }
}

private val Blue = Color(0xFF1F6FEB)

fun colors(dark: Boolean): ColorScheme = if (dark) {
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

/** Whether the main window is on screen: a restart after an update keeps it so */
@Volatile var windowShown = false

/** False on GNOME without the AppIndicator extension: no tray icon, no tray menu */
val hasTray: Boolean by lazy { runCatching { java.awt.SystemTray.isSupported() }.getOrDefault(false) }

fun main(args: Array<String>) {
    CrashLog.install()
    try {
        start(args)
    } catch (e: Throwable) {
        CrashLog.write("start", e)
        CrashLog.show(e)
        kotlin.system.exitProcess(1)
    }
}

private fun start(args: Array<String>) {
    Texts.provider = { key, args2 -> Strings.get(key, *args2) }
    // a placeholder opened in Explorer or the file manager, or an action from its right-click menu
    if (CloudWindow.handle(args)) return
    // already running: its window comes up instead
    if (!SingleInstance.acquire()) return
    AutoSync.restart()
    SystemIntegration.restartAfterUpdate { windowShown }
    AppState.watchUpdates(CoroutineScope(SupervisorJob() + Dispatchers.IO))
    Thread {
        runCatching { SystemIntegration.registerCloudFiles(Config.folder, listOf("")) }
    }.start()
    if (SystemIntegration.isWindows) {
        Thread {
            // the drive letter of the first versions gives way to the item in Explorer
            val old = Config.oldDriveLetter
            if (old.isNotEmpty()) {
                Config.explorer = true
                SystemIntegration.removeOldDrive(old)
                Config.oldDriveLetter = ""
            }
            // the item follows the folder and the installed app
            if (Config.explorer) SystemIntegration.addToExplorer(Config.folder)
        }.start()
    }
    // started with the system: only the tray icon
    val minimized = "--minimized" in args
    application {
        // no tray (GNOME without the AppIndicator extension): the window goes to the taskbar instead,
        // otherwise it could not be opened again
        val tray = hasTray
        var visible by remember { mutableStateOf(!minimized || !tray) }
        val windowState = rememberWindowState(size = DpSize(560.dp, 860.dp))
        LaunchedEffect(Unit) { if (minimized && !tray) windowState.isMinimized = true }
        // the shortcut clicked while the app runs
        val showRequests = SingleInstance.showRequests.intValue
        LaunchedEffect(showRequests) {
            if (showRequests > 0) {
                visible = true
                windowState.isMinimized = false
            }
        }
        windowShown = visible && !windowState.isMinimized
        val trayScope = rememberCoroutineScope()
        val icon = painterResource("icon.png")
        Tray(
            icon = icon,
            tooltip = "Backup Sync" + (AppState.version?.let { " $it" } ?: ""),
            onAction = { visible = true },
            menu = {
                Item(s("tray_open"), onClick = { visible = true })
                Separator()
                Item(s("tray_quit"), onClick = ::exitApplication)
            },
        )
        Window(
            onCloseRequest = {
                // sync keeps running in the tray (or, without one, in the taskbar)
                if (tray) visible = false else windowState.isMinimized = true
            },
            visible = visible,
            title = "Backup Sync" + (AppState.version?.let { " $it" } ?: ""),
            icon = icon,
            state = windowState,
        ) {
            LaunchedEffect(showRequests) {
                if (showRequests > 0) {
                    window.toFront()
                    window.requestFocus()
                }
            }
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
    var token by remember { mutableStateOf(Config.token) }
    var repo by remember { mutableStateOf(Config.repo) }
    var password by remember { mutableStateOf(Config.password) }
    var showToken by remember { mutableStateOf(false) }
    var showPassword by remember { mutableStateOf(false) }
    var explorer by remember { mutableStateOf(Config.explorer) }
    var autostart by remember { mutableStateOf(Config.autostart) }
    var working by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var trashOpen by remember { mutableStateOf(false) }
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
            scope.launch(Dispatchers.IO) {
                runCatching { SystemIntegration.registerCloudFiles(chooser.selectedFile, listOf("")) }
            }
            if (explorer) {
                scope.launch(Dispatchers.IO) { SystemIntegration.addToExplorer(chooser.selectedFile)?.let { AppState.add(it) } }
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

    if (trashOpen) TrashDialog { trashOpen = false }

    if (askCode) {
        CodeDialog(onDismiss = { askCode = false }, onConfirm = { c -> askCode = false; megaLogin(c) })
    }


    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.Bottom) {
                Text("Backup Sync", style = MaterialTheme.typography.headlineLarge)
                // the installed version, to see at a glance which one this is
                AppState.version?.let {
                    Text(it, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 10.dp, bottom = 6.dp))
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = {
                        if (!checking) {
                            checking = true
                            scope.launch {
                                val text = withContext(Dispatchers.IO) { AppState.checkUpdate() }
                                checking = false
                                if (text != null) snackbar.showSnackbar(text)
                            }
                        }
                    }, enabled = !checking) {
                        Icon(Icons.Outlined.SystemUpdate, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(s("update_check"))
                    }
                }
            }

            AppState.update.value?.let { r ->
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                ) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(s("update_available", r.version), Modifier.weight(1f), color = MaterialTheme.colorScheme.onTertiaryContainer)
                        Button(onClick = { run { AppState.installUpdate(r) } }, enabled = !working) { Text(s("update_install")) }
                    }
                }
            }

            AnimatedVisibility(visible = busy != null || working) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(busy ?: s("connecting"), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        // a file going up with its percentage: it can be stopped
                        if (busy?.startsWith("↑ ") == true && SyncEngine.sendingNow != null) {
                            TextButton(onClick = { AppState.cancelUpload() }) { Text(s("upload_cancel")) }
                        }
                    }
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
                            Text(folder.path, style = MaterialTheme.typography.titleMedium, color = on, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(s("folder_stats", Strings.plural("files", fileCount), sizeText(folderSize)), style = MaterialTheme.typography.bodyMedium, color = on)
                        }
                        if (password.isNotEmpty()) Icon(Icons.Outlined.Lock, s("encryption"), tint = on)
                    }
                    if (lastSync.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text(s("last_sync", lastSync), style = MaterialTheme.typography.bodySmall, color = on)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(s("folders_hint_desktop", folder.path), style = MaterialTheme.typography.bodySmall, color = on)
                    Text(s(if (hasTray) "tray_hint" else "no_tray_hint"), style = MaterialTheme.typography.bodySmall, color = on)
                    Row {
                        TextButton(onClick = { openFolder(folder) }) { Text(s("open_folder")) }
                        TextButton(onClick = { chooseFolder() }) { Text(s("change_folder")) }
                        TextButton(onClick = { trashOpen = true }, enabled = configured) { Text(s("trash")) }
                        // without a tray there is no menu with "Quit"
                        if (!hasTray) TextButton(onClick = { kotlin.system.exitProcess(0) }) { Text(s("quit")) }
                    }
                    if (!configured) {
                        Spacer(Modifier.height(10.dp))
                        Text(s("set_repo"), style = MaterialTheme.typography.bodySmall, color = on)
                    }
                }
            }

            // system: the item in Explorer (Windows), start with the system
            Section(Icons.Outlined.Computer, s("system")) {
                if (SystemIntegration.isWindows) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(s("explorer"), style = MaterialTheme.typography.bodyLarge)
                            Text(s("explorer_hint"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(checked = explorer, onCheckedChange = { on ->
                            scope.launch {
                                val error = withContext(Dispatchers.IO) {
                                    if (on) SystemIntegration.addToExplorer(folder)
                                    else SystemIntegration.removeFromExplorer().let { null }
                                }
                                if (error == null) {
                                    explorer = on
                                    Config.explorer = on
                                } else {
                                    withContext(Dispatchers.IO) { SystemIntegration.removeFromExplorer() }
                                    snackbar.showSnackbar(error)
                                }
                            }
                        })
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
