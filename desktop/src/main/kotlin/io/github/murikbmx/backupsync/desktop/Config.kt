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

    private val windows = System.getProperty("os.name").startsWith("Windows")
    private const val DPAPI = "dpapi:"
    private val secrets = HashMap<String, String>()

    /**
     * The token, the password and the MEGA session. Windows: sealed with DPAPI, so only this Windows user can read
     * them (values of older versions are sealed on first read). Linux: as they are, in a file only the user can read
     * (a keyring can still be locked when the app starts with the system).
     */
    private fun getSecret(key: String): String = synchronized(secrets) {
        secrets[key]?.let { return it }
        val raw = get(key, "")
        val plain = if (raw.startsWith(DPAPI)) {
            runCatching {
                String(com.sun.jna.platform.win32.Crypt32Util.cryptUnprotectData(java.util.Base64.getDecoder().decode(raw.removePrefix(DPAPI))), Charsets.UTF_8)
            }.getOrElse { return "" }
        } else raw
        if (windows && raw.isNotEmpty() && !raw.startsWith(DPAPI)) setSecret(key, plain)
        secrets[key] = plain
        plain
    }

    private fun setSecret(key: String, value: String) = synchronized(secrets) {
        secrets[key] = value
        val stored = if (windows && value.isNotEmpty()) {
            runCatching {
                DPAPI + java.util.Base64.getEncoder().encodeToString(com.sun.jna.platform.win32.Crypt32Util.cryptProtectData(value.toByteArray(Charsets.UTF_8)))
            }.getOrDefault(value)
        } else value
        set(key, stored)
    }
    private fun set(key: String, value: String) = synchronized(props) {
        props.setProperty(key, value)
        dir.mkdirs()
        // through a temporary file: a crash in the middle of writing never leaves a broken settings file
        val tmp = File(dir, "settings.properties.tmp")
        tmp.delete()
        tmp.createNewFile()
        // the token and the password are in here
        tmp.setReadable(false, false); tmp.setReadable(true, true)
        tmp.setWritable(false, false); tmp.setWritable(true, true)
        tmp.outputStream().use { props.store(it, "Backup Sync") }
        runCatching {
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }.onFailure {
            file.outputStream().use { props.store(it, "Backup Sync") }
            tmp.delete()
        }
        Unit
    }

    var token: String
        get() = getSecret("token")
        set(v) = setSecret("token", v.trim())
    var repo: String
        get() = get("repo", "")
        set(v) = set("repo", v.trim().removePrefix("https://github.com/").trim('/'))
    var password: String
        get() = getSecret("password")
        set(v) = setSecret("password", v)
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
        get() = getSecret("mega")
        set(v) = setSecret("mega", v)

    val configured
        get() = if (storage == "mega") io.github.murikbmx.backupsync.core.Mega.Session.decode(megaSession) != null
        else token.isNotBlank() && repo.contains('/')
}
