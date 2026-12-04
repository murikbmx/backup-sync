package io.github.murikbmx.backupsync.desktop

import java.io.File

/** A drive letter for the backup folder (Windows) and starting with the system (Windows and Linux) */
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

    // -------------------- drive letter (subst) --------------------

    /** letter -> folder of the current subst drives */
    private fun substs(): Map<String, String> =
        run("subst").second.lines().mapNotNull { line ->
            // "B:\: => C:\Users\me\BackupSync"
            val i = line.indexOf("=>")
            if (i < 2) null else line.substring(0, 1).uppercase() to line.substring(i + 2).trim()
        }.toMap()

    /** Letters that can be used: not taken by a disk; a subst drive of this folder counts as free */
    fun freeLetters(folder: File): List<String> {
        val subst = substs()
        val used = File.listRoots().map { it.path.substring(0, 1).uppercase() }.toSet()
        return (listOf('B') + ('D'..'Z')).map { it.toString() }
            .filter { it !in used || subst[it]?.equals(folder.path, ignoreCase = true) == true }
    }

    /** Shows [folder] as drive [letter]:, labelled "Backup Sync"; null on success, else the reason */
    fun mapDrive(letter: String, folder: File): String? {
        if (!isWindows) return null
        folder.mkdirs()
        val current = substs()[letter]
        if (current != null) {
            if (current.equals(folder.path, ignoreCase = true)) {
                label(letter)
                return null
            }
            run("subst", "$letter:", "/D")
        } else if (File("$letter:\\").exists()) {
            return s("drive_busy", letter)
        }
        val (code, out) = run("subst", "$letter:", folder.path)
        if (code != 0) return out.trim().ifEmpty { s("drive_busy", letter) }
        label(letter)
        return null
    }

    fun unmapDrive(letter: String) {
        if (!isWindows || letter.isEmpty()) return
        if (substs().containsKey(letter)) run("subst", "$letter:", "/D")
        run("reg", "delete", driveKey(letter), "/f")
    }

    private fun driveKey(letter: String) = "HKCU\\Software\\Classes\\Applications\\Explorer.exe\\Drives\\$letter"

    /** Name and icon of the drive in Explorer, for the current user */
    private fun label(letter: String) {
        run("reg", "add", "${driveKey(letter)}\\DefaultLabel", "/ve", "/d", "Backup Sync", "/f")
        launcher?.let { run("reg", "add", "${driveKey(letter)}\\DefaultIcon", "/ve", "/d", "\"$it\",0", "/f") }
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
