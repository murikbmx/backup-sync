package io.github.murikbmx.backupsync.desktop

import androidx.compose.runtime.mutableIntStateOf
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Only one copy of the app runs: a second start (the shortcut clicked again) asks the running one to show its
 * window and quits. Two copies would sync the same folder and write the same settings at once.
 */
object SingleInstance {
    private val lockFile get() = File(Config.dir, "app.lock")
    private val portFile get() = File(Config.dir, "app.port")
    private var channel: FileChannel? = null
    private var lock: FileLock? = null
    private var server: ServerSocket? = null

    /** Grows each time another start asks to show the window */
    val showRequests = mutableIntStateOf(0)

    /** True: this is the only copy, go on. False: the running copy was asked to show itself, quit. */
    fun acquire(): Boolean {
        Config.dir.mkdirs()
        // a copy that is just quitting (an update restarts the app) may still hold the lock for a moment
        repeat(10) {
            if (tryLock()) {
                listen()
                return true
            }
            if (askToShow()) return false
            Thread.sleep(500)
        }
        // a copy holds the lock but does not answer: better a second copy than none at all
        return true
    }

    private fun tryLock(): Boolean {
        val ch = runCatching {
            FileChannel.open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        }.getOrNull() ?: return false
        val l = runCatching { ch.tryLock() }.getOrNull()
        if (l == null) {
            ch.close()
            return false
        }
        channel = ch
        lock = l
        return true
    }

    private fun askToShow(): Boolean = runCatching {
        val port = portFile.readText().trim().toInt()
        Socket().use { s ->
            s.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 2_000)
            s.soTimeout = 2_000
            s.getOutputStream().write("show\n".toByteArray())
            s.getOutputStream().flush()
            s.getInputStream().read() // the running copy answers when it got it
        }
        true
    }.getOrDefault(false)

    private fun listen() {
        val ss = runCatching { ServerSocket(0, 5, InetAddress.getLoopbackAddress()) }.getOrNull() ?: return
        server = ss
        runCatching { portFile.writeText(ss.localPort.toString()) }
        Thread({
            while (!ss.isClosed) {
                val s = runCatching { ss.accept() }.getOrNull() ?: break
                runCatching {
                    s.use {
                        it.soTimeout = 2_000
                        val line = it.getInputStream().bufferedReader().readLine()
                        if (line == "show") {
                            javax.swing.SwingUtilities.invokeLater { showRequests.intValue++ }
                            it.getOutputStream().write(1)
                            it.getOutputStream().flush()
                        }
                    }
                }
            }
        }, "single-instance").apply { isDaemon = true }.start()
    }

    /** Before starting a new version: let it take over */
    fun release() {
        runCatching { server?.close() }
        runCatching { lock?.release() }
        runCatching { channel?.close() }
        server = null
        lock = null
        channel = null
    }
}

/**
 * An error the app cannot go on after: written to error.log in the settings folder and shown in a small window,
 * so the app never just vanishes without a word.
 */
object CrashLog {
    val file get() = File(Config.dir, "error.log")

    fun write(where: String, e: Throwable) {
        runCatching {
            Config.dir.mkdirs()
            // keep it small: the newest errors are what matters
            if (file.length() > 512_000) file.delete()
            val trace = StringWriter().also { e.printStackTrace(PrintWriter(it)) }.toString()
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())
            val version = System.getProperty("jpackage.app-version") ?: "?"
            file.appendText(
                "---- $stamp  version $version  ${System.getProperty("os.name")} ${System.getProperty("os.version")}  ($where)\n$trace\n"
            )
        }
    }

    fun show(e: Throwable) {
        runCatching {
            // not through the translations: they may be what failed
            val ru = Locale.getDefault().language == "ru"
            val text = (if (ru) "Backup Sync не смог запуститься или остановился с ошибкой." else "Backup Sync could not start or stopped with an error.") +
                "\n\n${e.javaClass.simpleName}: ${e.message ?: ""}\n\n" +
                (if (ru) "Подробности: " else "Details: ") + file.absolutePath
            javax.swing.JOptionPane.showMessageDialog(null, text, "Backup Sync", javax.swing.JOptionPane.ERROR_MESSAGE)
        }
    }

    /** Errors on the main or the window thread end the app: they are logged and shown; others only logged */
    fun install() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            write(t.name, e)
            if (t.name == "main" || t.name.startsWith("AWT-EventQueue")) {
                show(e)
                Runtime.getRuntime().halt(1)
            }
            previous?.uncaughtException(t, e)
        }
    }
}
