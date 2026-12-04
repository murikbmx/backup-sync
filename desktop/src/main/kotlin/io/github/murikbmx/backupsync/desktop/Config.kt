package io.github.murikbmx.backupsync.desktop

import java.io.File
import java.util.Properties

/** Settings in ~/.config/backupsync (Linux) or %APPDATA%\BackupSync (Windows), readable only by the user */
object Config {
    val dir: File = run {
        val appData = System.getenv("APPDATA")
        val xdg = System.getenv("XDG_CONFIG_HOME")
        when {
            System.getProperty("os.name").startsWith("Windows") && !appData.isNullOrBlank() -> File(appData, "BackupSync")
            !xdg.isNullOrBlank() -> File(xdg, "backupsync")
            else -> File(System.getProperty("user.home"), ".config/backupsync")
        }
    }
    private val file = File(dir, "settings.properties")
    private val props = Properties().apply { runCatching { file.inputStream().use { load(it) } } }

    private fun get(key: String, def: String) = props.getProperty(key, def)
    private fun set(key: String, value: String) {
        props.setProperty(key, value)
        dir.mkdirs()
        val existed = file.exists()
        file.outputStream().use { props.store(it, "Backup Sync") }
        if (!existed) {
            // the token and the password are in here
            file.setReadable(false, false); file.setReadable(true, true)
            file.setWritable(false, false); file.setWritable(true, true)
        }
    }

    var token: String
        get() = get("token", "")
        set(v) = set("token", v.trim())
    var repo: String
        get() = get("repo", "")
        set(v) = set("repo", v.trim().removePrefix("https://github.com/").trim('/'))
    var password: String
        get() = get("password", "")
        set(v) = set("password", v)
    var folder: File
        get() = File(get("folder", File(System.getProperty("user.home"), "BackupSync").path))
        set(v) = set("folder", v.path)
    var autoSync: Boolean
        get() = get("auto", "false").toBoolean()
        set(v) = set("auto", v.toString())
    /** minutes, 0: right after a change */
    var interval: Int
        get() = get("interval", "0").toIntOrNull() ?: 0
        set(v) = set("interval", v.toString())
    var lastSync: String
        get() = get("last", "")
        set(v) = set("last", v)

    /** Windows: the letter of the drive (subst) the first versions showed the backup folder as, "" for none */
    var oldDriveLetter: String
        get() = get("drive", "")
        set(v) = set("drive", v)
    /** Windows: the backup folder shows up in Explorer; on by default for those who had a drive letter */
    var explorer: Boolean
        get() = get("explorer", (oldDriveLetter.isNotEmpty()).toString()).toBoolean()
        set(v) = set("explorer", v.toString())
    var autostart: Boolean
        get() = get("autostart", "false").toBoolean()
        set(v) = set("autostart", v.toString())

    /** "github" or "mega" */
    var storage: String
        get() = get("storage", "github")
        set(v) = set("storage", v)
    /** MEGA session (sid + master key), not the password */
    var megaSession: String
        get() = get("mega", "")
        set(v) = set("mega", v)

    val configured
        get() = if (storage == "mega") io.github.murikbmx.backupsync.core.Mega.Session.decode(megaSession) != null
        else token.isNotBlank() && repo.contains('/')
}
