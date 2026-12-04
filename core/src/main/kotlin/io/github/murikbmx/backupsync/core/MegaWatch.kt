package io.github.murikbmx.backupsync.core

/**
 * Calls [onChange] right after anything changes in the MEGA account, so placeholders show up at once
 * instead of at the next periodic check. One background thread holding a request open at the server;
 * after an error (no network, expired session) it waits and starts again.
 */
class MegaWatch(private val session: Mega.Session, private val onChange: () -> Unit) {
    @Volatile private var running = true
    private val thread = Thread({ loop() }, "mega-watch").apply { isDaemon = true }

    fun start() = thread.start()

    fun stop() {
        running = false
        thread.interrupt()
    }

    private fun loop() {
        var sn: String? = null
        var missed = false
        var backoff = 5_000L
        while (running) {
            try {
                val mega = Mega(session)
                val from = sn ?: mega.sequence().also {
                    // after a pause changes may have been missed: check once
                    if (missed && running) onChange()
                    missed = false
                }
                sn = mega.waitForChange(from)
                backoff = 5_000L
                if (running) onChange()
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                sn = null // start from a fresh point after the pause
                missed = true
                try {
                    Thread.sleep(backoff)
                } catch (e: InterruptedException) {
                    return
                }
                backoff = minOf(backoff * 2, 5 * 60_000L)
            }
        }
    }
}
