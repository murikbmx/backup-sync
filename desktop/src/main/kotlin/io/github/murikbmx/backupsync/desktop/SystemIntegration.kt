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

    // -------------------- autostart --------------------

    private const val RUN_KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    private val desktopFile = File(System.getProperty("user.home"), ".config/autostart/backup-sync.desktop")

    fun setAutostart(on: Boolean) {
        val exe = launcher ?: return
        if (isWindows) {
            if (on) run("reg", "add", RUN_KEY, "/v", "BackupSync", "/t", "REG_SZ", "/d", "\"$exe\" --minimized", "/f")
            else run("reg", "delete", RUN_KEY, "/v", "BackupSync", "/f")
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
