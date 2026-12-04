package io.github.murikbmx.backupsync.desktop

import java.io.File

/** The backup folder in Explorer (Windows) and starting with the system (Windows and Linux) */
object SystemIntegration {
    val isWindows = System.getProperty("os.name").startsWith("Windows")

    /** The installed launcher (set by jpackage); null when run from the IDE or Gradle */
    private val launcher: String? = System.getProperty("jpackage.app-path")?.takeIf { File(it).exists() }

    val canAutostart get() = launcher != null

    private fun run(vararg cmd: String): Pair<Int, String> = runCatching {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader(Charsets.UTF_8).readText()
        p.waitFor() to out
    }.getOrElse { -1 to (it.message ?: "") }

    // -------------------- Explorer --------------------

    /** Our item in This PC and in the navigation pane of Explorer, the way cloud storage apps add theirs */
    private const val CLSID = "{CBA7AE33-0C49-4DDD-B884-4AD1D5622602}"
    private const val CLASS_KEY = "HKCU\\Software\\Classes\\CLSID\\$CLSID"
    private const val EXPLORER = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Explorer"
    private val NAMESPACES = listOf("$EXPLORER\\Desktop\\NameSpace\\$CLSID", "$EXPLORER\\MyComputer\\NameSpace\\$CLSID")
    private const val HIDE_ON_DESKTOP = "$EXPLORER\\HideDesktopIcons\\NewStartPanel"

    private fun reg(key: String, value: String?, type: String, data: String): Boolean {
        val name = if (value == null) arrayOf("/ve") else arrayOf("/v", value)
        return run("reg", "add", key, *name, "/t", type, "/d", data, "/f").first == 0
    }

    /** Shows [folder] in Explorer as "Backup Sync" with the app icon; null on success, else the reason */
    fun addToExplorer(folder: File): String? {
        if (!isWindows) return null
        folder.mkdirs()
        val icon = launcher?.let { "\"$it\",0" } ?: "%SystemRoot%\\system32\\imageres.dll,-3"
        val ok = listOf(
            reg(CLASS_KEY, null, "REG_SZ", "Backup Sync"),
            reg(CLASS_KEY, "System.IsPinnedToNameSpaceTree", "REG_DWORD", "1"),
            reg(CLASS_KEY, "SortOrderIndex", "REG_DWORD", "66"),
            reg("$CLASS_KEY\\DefaultIcon", null, "REG_EXPAND_SZ", icon),
            reg("$CLASS_KEY\\InProcServer32", null, "REG_EXPAND_SZ", "%SystemRoot%\\system32\\shell32.dll"),
            // a shell folder that shows a folder of the disk
            reg("$CLASS_KEY\\Instance", "CLSID", "REG_SZ", "{0E5AAE11-A475-4c5b-AB00-C66DE400274E}"),
            reg("$CLASS_KEY\\Instance\\InitPropertyBag", "Attributes", "REG_DWORD", "17"),
            reg("$CLASS_KEY\\Instance\\InitPropertyBag", "TargetFolderPath", "REG_EXPAND_SZ", folder.absolutePath),
            reg("$CLASS_KEY\\ShellFolder", "FolderValueFlags", "REG_DWORD", "40"),
            reg("$CLASS_KEY\\ShellFolder", "Attributes", "REG_DWORD", "0xF080004D"),
        ).all { it } && NAMESPACES.all { reg(it, null, "REG_SZ", "Backup Sync") } &&
            reg(HIDE_ON_DESKTOP, CLSID, "REG_DWORD", "1")
        return if (ok) null else s("explorer_failed")
    }

    fun removeFromExplorer() {
        if (!isWindows) return
        NAMESPACES.forEach { run("reg", "delete", it, "/f") }
        run("reg", "delete", HIDE_ON_DESKTOP, "/v", CLSID, "/f")
        run("reg", "delete", CLASS_KEY, "/f")
    }

    /** The first versions showed the folder as a drive letter (subst): Explorer labelled it like the disk it is on */
    fun removeOldDrive(letter: String) {
        if (!isWindows || letter.isEmpty()) return
        val mapped = run("subst").second.lines().any { it.startsWith("$letter:", ignoreCase = true) }
        if (mapped) run("subst", "$letter:", "/D")
        run("reg", "delete", "HKCU\\Software\\Classes\\Applications\\Explorer.exe\\Drives\\$letter", "/f")
    }

    // -------------------- placeholders of the other systems' files --------------------

    /**
     * Placeholders ("<name>.cloud") open the small window of the app; the right-click menu gets its actions.
     * Windows: a file type of the user (HKCU) that hides the ".cloud" ending, plus "Backup Sync…" and
     * "Free up space" on the files of the subfolders. Linux: a MIME type, the app as
     * its handler, and menu entries for Dolphin, Nemo and Nautilus. Done again on every start, so that the
     * entries follow the installed app and the folder.
     */
    fun registerCloudFiles(folder: File, subfolders: List<String>) {
        val exe = launcher ?: return
        if (isWindows) registerWindows(exe, folder, subfolders) else registerLinux(exe)
    }

    /** A .reg file is imported in one go: quotes in the commands pass through intact */
    private fun regImport(entries: List<Triple<String, String?, String>>): Boolean {
        fun esc(v: String) = v.replace("\\", "\\\\").replace("\"", "\\\"")
        val text = StringBuilder("Windows Registry Editor Version 5.00\r\n")
        for ((key, keyEntries) in entries.groupBy { it.first }) {
            text.append("\r\n[").append(key).append("]\r\n")
            for ((_, name, value) in keyEntries) {
                text.append(if (name == null) "@" else "\"${esc(name)}\"").append("=\"").append(esc(value)).append("\"\r\n")
            }
        }
        val file = File.createTempFile("backupsync", ".reg")
        return try {
            file.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toString().toByteArray(Charsets.UTF_16LE))
            run("reg", "import", file.path).first == 0
        } finally {
            file.delete()
        }
    }

    private fun registerWindows(exe: String, folder: File, subfolders: List<String>) {
        val classes = "HKEY_CURRENT_USER\\Software\\Classes"
        val type = "$classes\\BackupSync.Cloud"
        val icon = "\"$exe\",0"
        fun cmd(action: String?) = "\"$exe\" " + (action?.let { "--cloud $it " } ?: "") + "\"%1\""
        val e = ArrayList<Triple<String, String?, String>>()
        e += Triple("$classes\\.cloud", null, "BackupSync.Cloud")
        e += Triple(type, null, s("cloud_type"))
        e += Triple(type, "NeverShowExt", "")
        e += Triple("$type\\DefaultIcon", null, icon)
        e += Triple("$type\\shell", null, "open")
        e += Triple("$type\\shell\\open", null, s("cloud_menu_open"))
        e += Triple("$type\\shell\\open\\command", null, cmd(null))
        for ((verb, label) in listOf("download" to "cloud_download", "info" to "cloud_info", "delete" to "cloud_delete")) {
            e += Triple("$type\\shell\\$verb", "MUIVerb", s(label))
            e += Triple("$type\\shell\\$verb", "Icon", icon)
            e += Triple("$type\\shell\\$verb\\command", null, cmd(verb))
        }
        // downloaded files: only in the subfolders of the backup folder
        val where = subfolders.joinToString(" OR ") { "System.ItemFolderPathDisplay:~<\"${File(folder, it).absolutePath}\"" }
        for ((verb, label, action) in listOf(Triple("BackupSync.Menu", "cloud_menu_more", "open"), Triple("BackupSync.Free", "cloud_free_up", "free"))) {
            val key = "$classes\\*\\shell\\$verb"
            e += Triple(key, "MUIVerb", s(label))
            e += Triple(key, "Icon", icon)
            e += Triple(key, "AppliesTo", where)
            e += Triple("$key\\command", null, cmd(action))
        }
        // folders of the backup: the same small window, for everything in the folder
        val dirKey = "$classes\\Directory\\shell\\BackupSync.Menu"
        e += Triple(dirKey, "MUIVerb", s("cloud_menu_more"))
        e += Triple(dirKey, "Icon", icon)
        e += Triple(dirKey, "AppliesTo", where)
        e += Triple("$dirKey\\command", null, cmd("info"))
        regImport(e)
        run("ie4uinit.exe", "-show") // icons of the new file type
        writeStarter(exe, Config.autostart)
    }

    private fun registerLinux(exe: String) {
        val home = System.getProperty("user.home")
        val data = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() } ?: "$home/.local/share"
        val mime = "application/x-backupsync-cloud"
        val icon = File(File(exe).parentFile.parentFile, "lib/backup-sync.png").takeIf { it.isFile }?.path ?: "folder-cloud"
        fun write(path: String, text: String, executable: Boolean = false) {
            val f = File(path)
            f.parentFile.mkdirs()
            if (!f.isFile || f.readText() != text) f.writeText(text)
            if (executable) f.setExecutable(true, true)
        }
        val q = "\"$exe\""
        val actions = listOf("download" to "cloud_download", "info" to "cloud_info", "delete" to "cloud_delete")

        write(
            "$data/mime/packages/backup-sync-cloud.xml",
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <mime-info xmlns="http://www.freedesktop.org/standards/shared-mime-info">
              <mime-type type="$mime">
                <comment>${s("cloud_type")}</comment>
                <icon name="folder-cloud"/>
                <glob pattern="*.cloud" weight="90"/>
              </mime-type>
            </mime-info>
            """.trimIndent() + "\n",
        )
        run("update-mime-database", "$data/mime")

        write(
            "$data/applications/backup-sync-cloud.desktop",
            buildString {
                append("[Desktop Entry]\nType=Application\nName=Backup Sync\nNoDisplay=true\n")
                append("Icon=$icon\nExec=$q %f\nMimeType=$mime;\n")
                append("Actions=").append(actions.joinToString("") { it.first + ";" }).append("\n")
                for ((a, label) in actions) append("\n[Desktop Action $a]\nName=${s(label)}\nExec=$q --cloud $a %f\n")
            },
        )
        run("update-desktop-database", "$data/applications")
        run("xdg-mime", "default", "backup-sync-cloud.desktop", mime)

        // Dolphin (KDE): a submenu on placeholders
        write(
            "$data/kio/servicemenus/backup-sync-cloud.desktop",
            buildString {
                append("[Desktop Entry]\nType=Service\nMimeType=$mime;\nX-KDE-Submenu=Backup Sync\n")
                append("Actions=").append(actions.joinToString("") { it.first + ";" }).append("\n")
                for ((a, label) in actions) append("\n[Desktop Action $a]\nName=${s(label)}\nIcon=$icon\nExec=$q --cloud $a %f\n")
            },
            executable = true,
        )
        // Dolphin: the small window for a folder of the backup (other folders get a "not in the backup" note)
        write(
            "$data/kio/servicemenus/backup-sync-folder.desktop",
            "[Desktop Entry]\nType=Service\nMimeType=inode/directory;\nActions=folder;\n\n" +
                "[Desktop Action folder]\nName=${s("cloud_menu_more")}\nIcon=$icon\nExec=$q --cloud info %f\n",
            executable = true,
        )
        write(
            "$data/nemo/actions/backup-sync-folder.nemo_action",
            "[Nemo Action]\nName=${s("cloud_menu_more")}\nComment=Backup Sync\nExec=$q --cloud info %F\n" +
                "Icon-Name=folder-cloud\nSelection=s\nMimetypes=inode/directory;\n",
        )
        // Nemo (Cinnamon): entries on placeholders
        for ((a, label) in actions) {
            write(
                "$data/nemo/actions/backup-sync-$a.nemo_action",
                "[Nemo Action]\nName=${s(label)}\nComment=Backup Sync\nExec=$q --cloud $a %F\n" +
                    "Icon-Name=folder-cloud\nSelection=s\nExtensions=cloud;\n",
            )
        }
        // Nautilus (GNOME): Scripts → Backup Sync, for placeholders and downloaded files
        val scripts = "$data/nautilus/scripts/Backup Sync"
        for ((a, label) in actions + ("free" to "cloud_free_up")) {
            write(
                "$scripts/${s(label)}",
                "#!/bin/sh\nIFS='\n'\nfor f in \$NAUTILUS_SCRIPT_SELECTED_FILE_PATHS; do exec $q --cloud $a \"\$f\"; done\n",
                executable = true,
            )
        }
    }

    // -------------------- restart after an update --------------------

    /**
     * Files of the folders that hold the jars of the running app, with their size and time. Folders, not the
     * jars themselves: a new version brings jars of other names (their names carry a hash) and removes the old.
     */
    private fun appFiles(): Map<String, Pair<Long, Long>> =
        System.getProperty("java.class.path").orEmpty().split(File.pathSeparatorChar)
            .filter { it.endsWith(".jar") }
            .mapNotNull { File(it).absoluteFile.parentFile }
            .distinct()
            .flatMap { dir -> dir.listFiles().orEmpty().filter { it.isFile }.toList() }
            .associate { f -> f.path to (f.length() to f.lastModified()) }

    /**
     * Installing a new version over the running one replaces its files, but the running copy keeps the old
     * code. This notices the new files and starts the new version (in the tray), then the old one quits.
     */
    /** The part of kernel32 used here */
    private interface Kernel32 : com.sun.jna.Library {
        fun RegisterApplicationRestart(commandLine: com.sun.jna.WString, flags: Int): Int
    }

    /**
     * Windows: the installer of a new version closes the running app (its files are in use) through the
     * Restart Manager, which starts again the apps that asked for it, as this does
     */
    private fun registerRestartWindows() {
        runCatching {
            com.sun.jna.Native.load("kernel32", Kernel32::class.java).RegisterApplicationRestart(com.sun.jna.WString("--minimized"), 0)
        }
    }

    fun restartAfterUpdate(visible: () -> Boolean) {
        if (isWindows) registerRestartWindows()
        val exe = launcher ?: return
        val start = appFiles()
        if (start.isEmpty()) return
        Thread({
            while (true) {
                Thread.sleep(30_000)
                if (appFiles() == start) continue
                // let the installer finish: wait until the files stay the same for 10 s
                var last = appFiles()
                while (true) {
                    Thread.sleep(10_000)
                    val now = appFiles()
                    if (now == last && now.isNotEmpty()) break
                    last = now
                }
                val args = if (visible()) listOf(exe) else listOf(exe, "--minimized")
                // the new copy must not hang on pipes of this one, which quits now; it takes over the lock
                SingleInstance.release()
                val started = runCatching {
                    ProcessBuilder(args).redirectInput(ProcessBuilder.Redirect.from(File(if (isWindows) "NUL" else "/dev/null")))
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
                }.isSuccess
                if (started) kotlin.system.exitProcess(0)
                SingleInstance.acquire()
                return@Thread
            }
        }, "update-watch").apply { isDaemon = true }.start()
    }

    /**
     * Windows: installs a new version with the app closed. Opening the msi over the running app made the
     * installer find its files in use and put the update off until a restart, which could leave old and new
     * files mixed so the app no longer started. So a small script waits for this app to quit, closes any of its
     * windows still open (a placeholder's), installs the msi with only a progress bar and starts the app again.
     * True when the script was started: the caller quits at once.
     */
    fun installMsiThenRestart(msi: File): Boolean {
        val exe = launcher ?: return false
        fun q(text: String) = text.replace("\"", "\"\"")
        val pid = ProcessHandle.current().pid()
        val exeName = File(exe).name
        val log = File(Config.dir, "update.log")
        val text = buildString {
            append("' Backup Sync: installs a new version once the app has quit, then starts it again\r\n")
            append("Set fso = CreateObject(\"Scripting.FileSystemObject\")\r\n")
            append("Set sh = CreateObject(\"WScript.Shell\")\r\n")
            append("Set wmi = GetObject(\"winmgmts:\\\\.\\root\\cimv2\")\r\n")
            append("exe = \"${q(exe)}\"\r\n")
            append("For i = 1 To 120\r\n")
            append("  If wmi.ExecQuery(\"SELECT ProcessId FROM Win32_Process WHERE ProcessId=$pid\").Count = 0 Then Exit For\r\n")
            append("  WScript.Sleep 500\r\n")
            append("Next\r\n")
            append("sh.Run \"taskkill /F /IM \"\"${q(exeName)}\"\"\", 0, True\r\n")
            append("WScript.Sleep 1000\r\n")
            append("sh.Run \"msiexec /i \"\"${q(msi.absolutePath)}\"\" /passive /norestart /l*v \"\"${q(log.absolutePath)}\"\"\", 1, True\r\n")
            append("If fso.FileExists(exe) Then sh.Run \"\"\"\" & exe & \"\"\"\", 1, False\r\n")
            append("fso.DeleteFile WScript.ScriptFullName\r\n")
        }
        val vbs = File(System.getProperty("java.io.tmpdir"), "backupsync-update.vbs")
        return runCatching {
            Config.dir.mkdirs()
            vbs.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE))
            val discard = ProcessBuilder.Redirect.DISCARD
            ProcessBuilder("wscript.exe", "//B", "//Nologo", vbs.absolutePath)
                .redirectInput(ProcessBuilder.Redirect.from(File("NUL"))).redirectOutput(discard).redirectError(discard).start()
        }.isSuccess
    }

    // -------------------- autostart --------------------

    private const val RUN_KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"

    /**
     * Windows: what runs at sign-in is a small script in the settings folder, not the app itself. If the app is
     * there, it starts it (when starting with the system is on). If the app was uninstalled (the msi cannot remove
     * what the app added for the user), it removes the Explorer item, the placeholder file type, the right-click
     * entries and itself, so nothing dead is left behind.
     */
    private fun writeStarter(exe: String, autostart: Boolean) {
        val vbs = File(Config.dir, "start.vbs")
        fun q(text: String) = text.replace("\"", "\"\"") // a quote inside a VBScript string
        val classes = "HKCU\\Software\\Classes"
        val keys = NAMESPACES + CLASS_KEY + listOf(
            "$classes\\.cloud", "$classes\\BackupSync.Cloud",
            "$classes\\*\\shell\\BackupSync.Menu", "$classes\\*\\shell\\BackupSync.Free",
            "$classes\\Directory\\shell\\BackupSync.Menu",
        )
        val text = buildString {
            append("' Backup Sync: starts the app at sign-in, or cleans up after it was uninstalled\r\n")
            append("Set fso = CreateObject(\"Scripting.FileSystemObject\")\r\n")
            append("Set sh = CreateObject(\"WScript.Shell\")\r\n")
            append("exe = \"${q(exe)}\"\r\n")
            append("If fso.FileExists(exe) Then\r\n")
            if (autostart) append("  sh.Run \"\"\"\" & exe & \"\"\" --minimized\", 1, False\r\n")
            append("Else\r\n")
            for (k in keys) append("  sh.Run \"reg delete \"\"${q(k)}\"\" /f\", 0, True\r\n")
            append("  sh.Run \"reg delete \"\"${q(HIDE_ON_DESKTOP)}\"\" /v $CLSID /f\", 0, True\r\n")
            append("  sh.Run \"reg delete \"\"${q(RUN_KEY)}\"\" /v BackupSync /f\", 0, True\r\n")
            append("  fso.DeleteFile WScript.ScriptFullName\r\n")
            append("End If\r\n")
        }
        Config.dir.mkdirs()
        // UTF-16 with a BOM: the path of the app may have letters of any language
        vbs.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE))
        run("reg", "add", RUN_KEY, "/v", "BackupSync", "/t", "REG_SZ", "/d", "wscript.exe //B //Nologo \"${vbs.absolutePath}\"", "/f")
    }
    private val desktopFile = File(System.getProperty("user.home"), ".config/autostart/backup-sync.desktop")

    fun setAutostart(on: Boolean) {
        val exe = launcher ?: return
        if (isWindows) {
            writeStarter(exe, on)
        } else {
            if (on) {
                desktopFile.parentFile.mkdirs()
                desktopFile.writeText(
                    """
                    [Desktop Entry]
                    Type=Application
                    Name=Backup Sync
                    Exec="$exe" --minimized
                    X-GNOME-Autostart-enabled=true
                    """.trimIndent() + "\n"
                )
            } else {
                desktopFile.delete()
            }
        }
    }
}
